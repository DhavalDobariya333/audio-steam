/**
 * chatSocket.ts — Dedicated Real-Time WebSocket Gateway for Standalone Chat Apps.
 *
 * Runs on /ws/chat (separate from /ws/device) so the audio recorder client APK
 * and the standalone minimal chat APKs (ChatAdmin + ChatClient) never collide.
 */

import http from 'http';
import { Duplex } from 'stream';
import crypto from 'crypto';
import url from 'url';
import { WebSocketServer, WebSocket } from 'ws';
import { v4 as uuidv4 } from 'uuid';
import * as db from './database';
import { AUTH_SECRET, CHAT_INVITE_CODE } from './config';
import { broadcastLiveEvent } from './websocket';

const ADMIN_TOKEN_MAX_AGE_MS = 30 * 24 * 60 * 60 * 1000; // 30 days
const STALE_SOCKET_MS = 95 * 1000;
const PROBE_AFTER_MS = 50 * 1000;
const SWEEP_INTERVAL_MS = 25 * 1000;
const INVITE_SETTING_KEY = 'invite_code';
const CALL_RING_TIMEOUT_MS = 35 * 1000;
const CALL_RECONNECT_GRACE_MS = 12 * 1000;

interface ActiveCallSession {
    callId: string;
    clientId: string;
    callerRole: 'admin' | 'client';
    callerName: string;
    status: 'ringing' | 'active';
    createdAtMs: number;
    answeredAtMs: number;
    answeredAdminMeta: ChatSocketMeta | null;
    ringTimer: ReturnType<typeof setTimeout> | null;
    graceTimer: ReturnType<typeof setTimeout> | null;
}

interface ChatSocketMeta {
    ws: WebSocket;
    role: 'admin' | 'client';
    clientId: string; // empty for admin
    displayName: string;
    connectedAt: number;
    lastActivityAt: number;
}

let chatWss: WebSocketServer | null = null;
const adminSockets = new Set<ChatSocketMeta>();
const clientSockets = new Map<string, Set<ChatSocketMeta>>();
const activeCalls = new Map<string, ActiveCallSession>();
let adminLastSeenAt = '';
let sweepTimer: ReturnType<typeof setInterval> | null = null;

// ── Auth Helpers ──

export function getCurrentInviteCode(): string {
    const saved = db.getChatSetting(INVITE_SETTING_KEY);
    return (saved && saved.trim()) ? saved.trim() : CHAT_INVITE_CODE;
}

export function setCurrentInviteCode(code: string): string {
    const clean = code.trim();
    db.setChatSetting(INVITE_SETTING_KEY, clean);
    return clean;
}

export function safeEqual(a: string, b: string): boolean {
    const bufA = Buffer.from(a, 'utf8');
    const bufB = Buffer.from(b, 'utf8');
    if (bufA.length !== bufB.length) return false;
    return crypto.timingSafeEqual(bufA, bufB);
}

export function createChatAdminToken(): string {
    const ts = Date.now().toString();
    const payload = `chatadmin:${ts}`;
    const sig = crypto.createHmac('sha256', AUTH_SECRET).update(payload).digest('hex');
    return `${payload}:${sig}`;
}

export function verifyChatAdminToken(token: string): boolean {
    if (!token || typeof token !== 'string') return false;
    const parts = token.split(':');
    if (parts.length !== 3) return false;
    const [prefix, tsStr, sig] = parts;
    if (prefix !== 'chatadmin') return false;
    const ts = parseInt(tsStr, 10);
    if (!Number.isFinite(ts) || Date.now() - ts > ADMIN_TOKEN_MAX_AGE_MS) return false;
    const expected = crypto.createHmac('sha256', AUTH_SECRET).update(`${prefix}:${tsStr}`).digest('hex');
    return safeEqual(sig, expected);
}

export function generateClientDeviceToken(): string {
    return crypto.randomBytes(24).toString('hex');
}

// ── Presence Helpers ──

export function isChatClientOnline(clientId: string): boolean {
    const set = clientSockets.get(clientId);
    if (!set) return false;
    for (const meta of set) {
        if (meta.ws.readyState === WebSocket.OPEN) return true;
    }
    return false;
}

export function getOnlineChatClientIds(): Set<string> {
    const out = new Set<string>();
    for (const [id, set] of clientSockets.entries()) {
        for (const meta of set) {
            if (meta.ws.readyState === WebSocket.OPEN) {
                out.add(id);
                break;
            }
        }
    }
    return out;
}

export function isChatAdminOnline(): boolean {
    for (const meta of adminSockets) {
        if (meta.ws.readyState === WebSocket.OPEN) return true;
    }
    return false;
}

export function getAdminLastSeenAt(): string {
    return adminLastSeenAt || db.getChatSetting('admin_last_seen_at') || '';
}

function recordAdminLastSeen(): string {
    const now = new Date().toISOString();
    adminLastSeenAt = now;
    try { db.setChatSetting('admin_last_seen_at', now); } catch { }
    return now;
}

// ── Safe Send & Broadcast Helpers ──

function sendJson(ws: WebSocket, payload: unknown): void {
    if (ws.readyState === WebSocket.OPEN) {
        try {
            ws.send(JSON.stringify(payload));
        } catch { /* ignore broken pipe */ }
    }
}

export function pushChatEventToAdmins(event: unknown): void {
    const raw = JSON.stringify(event);
    for (const meta of adminSockets) {
        if (meta.ws.readyState === WebSocket.OPEN) {
            try { meta.ws.send(raw); } catch { }
        }
    }
}

export function pushChatEventToClient(clientId: string, event: unknown): void {
    const set = clientSockets.get(clientId);
    if (!set) return;
    const raw = JSON.stringify(event);
    for (const meta of set) {
        if (meta.ws.readyState === WebSocket.OPEN) {
            try { meta.ws.send(raw); } catch { }
        }
    }
}

export function pushChatEventBoth(clientId: string, event: unknown): void {
    pushChatEventToAdmins(event);
    pushChatEventToClient(clientId, event);
}

/** Serialize a DB message into the wire format expected by ChatAdmin / ChatClient. */
export function formatChatMessage(msg: db.DeviceMessage) {
    let reactions: Record<string, string> = {};
    try {
        const parsed = JSON.parse(msg.reactions_json || '{}');
        if (parsed && typeof parsed === 'object') reactions = parsed;
    } catch { }
    let callMeta: Record<string, any> | null = null;
    if (msg.call_meta_json) {
        try {
            const parsed = JSON.parse(msg.call_meta_json);
            if (parsed && typeof parsed === 'object') callMeta = parsed;
        } catch { }
    }
    return {
        id: msg.id,
        message_id: msg.message_id,
        client_id: msg.client_id,
        direction: msg.direction,
        sender: msg.sender,
        text: msg.deleted_at ? '' : msg.text,
        created_at: msg.created_at,
        reply_to_id: msg.reply_to_id || '',
        reply_preview: msg.reply_preview || '',
        reactions,
        delivered_at: msg.delivered_at || '',
        read_at: msg.read_at || '',
        edited_at: msg.edited_at || '',
        deleted_at: msg.deleted_at || '',
        msg_type: msg.msg_type || 'text',
        ...(callMeta ? { call_meta: callMeta } : {}),
    };
}

export function pushNewChatMessage(msg: db.DeviceMessage, tempId?: string): void {
    const formatted = formatChatMessage(msg);
    pushChatEventBoth(msg.client_id, {
        type: 'new_message',
        message: formatted,
        ...(tempId ? { temp_id: tempId } : {}),
    });
    // Also mirror into legacy /ws/device dashboard broadcast so web dashboard stays synced
    try {
        broadcastLiveEvent({ type: 'chat_message', message: msg });
    } catch { }
}

// ── WebSocket Server Setup ──

export function initChatWebSocketServer(): WebSocketServer {
    if (chatWss) return chatWss;
    chatWss = new WebSocketServer({
        noServer: true,
        maxPayload: 512 * 1024,
    });

    chatWss.on('connection', (ws: WebSocket, req: http.IncomingMessage) => {
        const parsedUrl = url.parse(req.url || '', true);
        const role = String(parsedUrl.query.role || '').trim().toLowerCase();
        const token = String(parsedUrl.query.token || '').trim();

        let meta: ChatSocketMeta | null = null;

        if (role === 'admin') {
            if (!verifyChatAdminToken(token)) {
                sendJson(ws, { type: 'auth_error', message: 'Invalid or expired admin token' });
                ws.close(4001, 'Unauthorized');
                return;
            }
            const wasOnline = isChatAdminOnline();
            meta = {
                ws,
                role: 'admin',
                clientId: '',
                displayName: 'Support',
                connectedAt: Date.now(),
                lastActivityAt: Date.now(),
            };
            adminSockets.add(meta);
            sendJson(ws, {
                type: 'hello',
                role: 'admin',
                online_clients: Array.from(getOnlineChatClientIds()),
                server_time: new Date().toISOString(),
            });
            // Replay any still-ringing incoming call from a client
            for (const call of activeCalls.values()) {
                if (call.status === 'ringing' && call.callerRole === 'client') {
                    sendJson(ws, {
                        type: 'call_invite',
                        call_id: call.callId,
                        client_id: call.clientId,
                        caller_role: call.callerRole,
                        caller_name: call.callerName,
                        created_at_ms: call.createdAtMs,
                        replayed: true,
                    });
                } else if (call.status === 'active' && call.graceTimer) {
                    clearTimeout(call.graceTimer);
                    call.graceTimer = null;
                    call.answeredAdminMeta = meta;
                }
            }
            if (!wasOnline) {
                const lastSeen = recordAdminLastSeen();
                for (const [cid] of clientSockets.entries()) {
                    pushChatEventToClient(cid, {
                        type: 'admin_presence',
                        online: true,
                        last_seen_at: lastSeen,
                    });
                }
            }
        } else if (role === 'client') {
            const client = token ? db.getChatClientByToken(token) : undefined;
            if (!client) {
                sendJson(ws, { type: 'auth_error', message: 'Invalid client token' });
                ws.close(4001, 'Unauthorized');
                return;
            }
            const wasOnline = isChatClientOnline(client.client_id);
            meta = {
                ws,
                role: 'client',
                clientId: client.client_id,
                displayName: client.display_name,
                connectedAt: Date.now(),
                lastActivityAt: Date.now(),
            };
            let set = clientSockets.get(client.client_id);
            if (!set) {
                set = new Set();
                clientSockets.set(client.client_id, set);
            }
            set.add(meta);
            db.updateChatClientLastSeen(client.client_id);

            // Auto-mark any undelivered admin messages as delivered
            const deliveredCount = db.markChatMessagesDelivered(client.client_id, 'out');
            if (deliveredCount > 0) {
                pushChatEventToAdmins({
                    type: 'messages_delivered',
                    client_id: client.client_id,
                    delivered_at: new Date().toISOString(),
                });
            }

            sendJson(ws, {
                type: 'hello',
                role: 'client',
                client_id: client.client_id,
                display_name: client.display_name,
                admin_online: isChatAdminOnline(),
                admin_last_seen_at: getAdminLastSeenAt(),
                server_time: new Date().toISOString(),
            });
            // Replay any still-ringing incoming call from admin or cancel disconnect grace timer
            for (const call of activeCalls.values()) {
                if (call.clientId !== client.client_id) continue;
                if (call.status === 'ringing' && call.callerRole === 'admin') {
                    sendJson(ws, {
                        type: 'call_invite',
                        call_id: call.callId,
                        client_id: call.clientId,
                        caller_role: call.callerRole,
                        caller_name: call.callerName,
                        created_at_ms: call.createdAtMs,
                        replayed: true,
                    });
                } else if (call.status === 'active' && call.graceTimer) {
                    clearTimeout(call.graceTimer);
                    call.graceTimer = null;
                }
            }
            if (!wasOnline) {
                pushChatEventToAdmins({
                    type: 'presence',
                    client_id: client.client_id,
                    online: true,
                    last_seen_at: new Date().toISOString(),
                });
            }
        } else {
            ws.close(4000, 'Missing or invalid role');
            return;
        }

        const activeMeta = meta;

        ws.on('message', (data: Buffer | string) => {
            activeMeta.lastActivityAt = Date.now();
            let msg: any;
            try {
                msg = JSON.parse(data.toString());
            } catch {
                return;
            }
            if (!msg || typeof msg !== 'object') return;
            handleChatSocketMessage(activeMeta, msg);
        });

        ws.on('pong', () => {
            activeMeta.lastActivityAt = Date.now();
        });

        ws.on('close', () => {
            handleChatDisconnect(activeMeta);
        });

        ws.on('error', () => {
            handleChatDisconnect(activeMeta);
        });
    });

    if (sweepTimer) clearInterval(sweepTimer);
    sweepTimer = setInterval(() => {
        const now = Date.now();
        const checkMeta = (m: ChatSocketMeta) => {
            const idle = now - m.lastActivityAt;
            if (idle > STALE_SOCKET_MS) {
                try { m.ws.terminate(); } catch { }
                handleChatDisconnect(m);
            } else if (idle > PROBE_AFTER_MS) {
                try { m.ws.ping(); } catch { }
            }
        };
        for (const m of Array.from(adminSockets)) checkMeta(m);
        for (const set of Array.from(clientSockets.values())) {
            for (const m of Array.from(set)) checkMeta(m);
        }
    }, SWEEP_INTERVAL_MS);
    if (typeof sweepTimer.unref === 'function') sweepTimer.unref();

    console.log('[chat-ws] Chat WebSocket Gateway initialized on /ws/chat');
    return chatWss;
}

export function handleChatUpgrade(req: http.IncomingMessage, socket: Duplex, head: Buffer): void {
    const wss = initChatWebSocketServer();
    wss.handleUpgrade(req, socket, head, (ws) => {
        wss.emit('connection', ws, req);
    });
}

function handleChatDisconnect(meta: ChatSocketMeta): void {
    if (meta.role === 'admin') {
        if (!adminSockets.has(meta)) return;
        adminSockets.delete(meta);
        if (!isChatAdminOnline()) {
            const lastSeen = recordAdminLastSeen();
            for (const [cid] of clientSockets.entries()) {
                pushChatEventToClient(cid, {
                    type: 'admin_presence',
                    online: false,
                    last_seen_at: lastSeen,
                });
            }
            // Start grace timer for active calls involving admin
            for (const call of Array.from(activeCalls.values())) {
                scheduleCallDisconnectGrace(call, 'admin_disconnected');
            }
        }
    } else {
        const set = clientSockets.get(meta.clientId);
        if (!set || !set.has(meta)) return;
        set.delete(meta);
        if (set.size === 0) {
            clientSockets.delete(meta.clientId);
        }
        if (!isChatClientOnline(meta.clientId)) {
            const lastSeen = db.updateChatClientLastSeen(meta.clientId);
            pushChatEventToAdmins({
                type: 'presence',
                client_id: meta.clientId,
                online: false,
                last_seen_at: lastSeen,
            });
            for (const call of Array.from(activeCalls.values())) {
                if (call.clientId === meta.clientId) {
                    scheduleCallDisconnectGrace(call, 'client_disconnected');
                }
            }
        }
    }
}

function handleChatSocketMessage(meta: ChatSocketMeta, msg: any): void {
    switch (msg.type) {
        case 'ping': {
            sendJson(meta.ws, { type: 'pong', ts: Date.now() });
            break;
        }

        case 'typing': {
            const isTyping = !!msg.is_typing;
            if (meta.role === 'client') {
                pushChatEventToAdmins({
                    type: 'typing',
                    client_id: meta.clientId,
                    from: 'client',
                    is_typing: isTyping,
                });
            } else {
                const targetId = String(msg.client_id || '').trim();
                if (targetId) {
                    pushChatEventToClient(targetId, {
                        type: 'typing',
                        client_id: targetId,
                        from: 'admin',
                        is_typing: isTyping,
                    });
                }
            }
            break;
        }

        case 'send_message': {
            const text = typeof msg.text === 'string' ? msg.text.trim().slice(0, 2000) : '';
            const tempId = typeof msg.temp_id === 'string' ? msg.temp_id.trim() : '';
            if (!text) return;

            const clientId = meta.role === 'client'
                ? meta.clientId
                : String(msg.client_id || '').trim();
            if (!clientId) return;

            const direction: 'in' | 'out' = meta.role === 'client' ? 'in' : 'out';
            const sender = meta.role === 'client'
                ? meta.displayName
                : (typeof msg.sender === 'string' && msg.sender.trim() ? msg.sender.trim().slice(0, 60) : 'Support');

            let replyToId = '';
            let replyPreview = '';
            if (typeof msg.reply_to_id === 'string' && msg.reply_to_id.trim()) {
                const ref = db.getDeviceMessageById(msg.reply_to_id.trim());
                if (ref && ref.client_id === clientId) {
                    replyToId = ref.message_id;
                    replyPreview = ref.deleted_at ? 'Message deleted' : ref.text.slice(0, 120);
                }
            }

            const recipientOnline = direction === 'in' ? isChatAdminOnline() : isChatClientOnline(clientId);
            const messageId = `cmsg_${uuidv4()}`;
            const saved = db.saveDeviceMessage(messageId, clientId, direction, sender, text, {
                replyToId,
                replyPreview,
                deliveredAt: recipientOnline ? new Date().toISOString() : '',
            });

            if (meta.role === 'client') {
                db.updateChatClientLastSeen(clientId);
            } else {
                recordAdminLastSeen();
            }

            sendJson(meta.ws, {
                type: 'message_ack',
                temp_id: tempId,
                message: formatChatMessage(saved),
            });
            pushNewChatMessage(saved, tempId);
            break;
        }

        case 'mark_read': {
            const clientId = meta.role === 'client' ? meta.clientId : String(msg.client_id || '').trim();
            if (!clientId) return;
            const targetDirection: 'in' | 'out' = meta.role === 'client' ? 'out' : 'in';
            const readAt = db.markChatMessagesRead(clientId, targetDirection);
            pushChatEventBoth(clientId, {
                type: 'messages_read',
                client_id: clientId,
                by: meta.role,
                read_at: readAt,
            });
            break;
        }

        case 'edit_message': {
            const messageId = String(msg.message_id || '').trim();
            const newText = typeof msg.text === 'string' ? msg.text.trim().slice(0, 2000) : '';
            if (!messageId || !newText) return;
            const existing = db.getDeviceMessageById(messageId);
            if (!existing) return;
            const canEdit = meta.role === 'admin'
                ? existing.direction === 'out'
                : (existing.direction === 'in' && existing.client_id === meta.clientId);
            if (!canEdit) return;
            const updated = db.editChatMessage(messageId, newText);
            if (updated) {
                pushChatEventBoth(updated.client_id, {
                    type: 'message_edited',
                    message: formatChatMessage(updated),
                });
            }
            break;
        }

        case 'delete_message': {
            const messageId = String(msg.message_id || '').trim();
            if (!messageId) return;
            const existing = db.getDeviceMessageById(messageId);
            if (!existing) return;
            const canDelete = meta.role === 'admin'
                ? true
                : (existing.direction === 'in' && existing.client_id === meta.clientId);
            if (!canDelete) return;
            const updated = db.deleteChatMessage(messageId);
            if (updated) {
                pushChatEventBoth(updated.client_id, {
                    type: 'message_deleted',
                    client_id: updated.client_id,
                    message_id: updated.message_id,
                    deleted_at: updated.deleted_at || '',
                });
            }
            break;
        }

        case 'react_message': {
            const messageId = String(msg.message_id || '').trim();
            const emoji = typeof msg.emoji === 'string' ? msg.emoji.trim().slice(0, 8) : '';
            if (!messageId) return;
            const existing = db.getDeviceMessageById(messageId);
            if (!existing) return;
            if (meta.role === 'client' && existing.client_id !== meta.clientId) return;
            const actorKey = meta.role === 'admin' ? 'admin' : `client:${meta.clientId}`;
            const updated = db.toggleChatReaction(messageId, actorKey, emoji);
            if (updated) {
                pushChatEventBoth(updated.client_id, {
                    type: 'message_reaction',
                    message: formatChatMessage(updated),
                });
            }
            break;
        }

        // ── WebRTC Voice Call Signaling ──
        case 'call_invite':
        case 'call_ringing':
        case 'call_accept':
        case 'call_reject':
        case 'call_offer':
        case 'call_answer':
        case 'call_ice':
        case 'call_mute':
        case 'call_recording':
        case 'call_reaction':
        case 'call_end': {
            handleCallSignal(meta, msg);
            break;
        }
    }
}

// ── Call State Machine & Signaling Helpers ──

function findCallForClient(clientId: string): ActiveCallSession | undefined {
    for (const c of activeCalls.values()) {
        if (c.clientId === clientId) return c;
    }
    return undefined;
}

function findActiveCallForAdmin(): ActiveCallSession | undefined {
    for (const c of activeCalls.values()) {
        if (c.status === 'active' || c.status === 'ringing') return c;
    }
    return undefined;
}

function clearCallTimers(call: ActiveCallSession): void {
    if (call.ringTimer) { clearTimeout(call.ringTimer); call.ringTimer = null; }
    if (call.graceTimer) { clearTimeout(call.graceTimer); call.graceTimer = null; }
}

function formatDuration(sec: number): string {
    const s = Math.max(0, Math.floor(sec));
    const m = Math.floor(s / 60);
    const rem = s % 60;
    return `${m}:${String(rem).padStart(2, '0')}`;
}

function persistCallTimelineBubble(
    callId: string,
    clientId: string,
    callerRole: 'admin' | 'client',
    callerName: string,
    outcome: 'completed' | 'missed' | 'declined' | 'busy' | 'unavailable',
    durationSec: number
): void {
    try {
        const direction: 'in' | 'out' = callerRole === 'client' ? 'in' : 'out';
        const label = outcome === 'completed'
            ? `Voice call · ${formatDuration(durationSec)}`
            : outcome === 'declined'
                ? 'Call declined'
                : outcome === 'busy'
                    ? 'Line busy'
                    : 'Missed call';
        const meta = JSON.stringify({
            call_id: callId,
            status: outcome,
            duration_sec: Math.max(0, Math.floor(durationSec)),
            caller_role: callerRole,
            has_recording: false,
        });
        const saved = db.saveDeviceMessage(
            `call_${uuidv4()}`,
            clientId,
            direction,
            callerName || (callerRole === 'admin' ? 'Support' : clientId),
            label,
            { msgType: 'call', callMetaJson: meta }
        );
        pushNewChatMessage(saved);
    } catch (e) {
        console.error('[chat-ws] Failed persisting call bubble:', e);
    }
}

function finalizeCall(
    call: ActiveCallSession,
    outcome: 'completed' | 'missed' | 'declined' | 'busy' | 'unavailable',
    reason: string,
    notifyBoth = true
): void {
    if (!activeCalls.has(call.callId)) return;
    clearCallTimers(call);
    activeCalls.delete(call.callId);

    const durationSec = call.answeredAtMs > 0
        ? Math.max(0, Math.round((Date.now() - call.answeredAtMs) / 1000))
        : 0;

    if (notifyBoth) {
        pushChatEventBoth(call.clientId, {
            type: 'call_end',
            call_id: call.callId,
            client_id: call.clientId,
            reason,
            outcome,
            duration_sec: durationSec,
        });
    }
    persistCallTimelineBubble(call.callId, call.clientId, call.callerRole, call.callerName, outcome, durationSec);
}

function scheduleCallDisconnectGrace(call: ActiveCallSession, reason: string): void {
    if (call.graceTimer) return;
    call.graceTimer = setTimeout(() => {
        call.graceTimer = null;
        if (!activeCalls.has(call.callId)) return;
        const stillDisconnected = !isChatAdminOnline() || !isChatClientOnline(call.clientId);
        if (stillDisconnected) {
            finalizeCall(call, call.status === 'active' ? 'completed' : 'missed', reason);
        }
    }, CALL_RECONNECT_GRACE_MS);
    if (typeof call.graceTimer.unref === 'function') call.graceTimer.unref();
}

function sendToOtherAdmins(exclude: ChatSocketMeta, event: unknown): void {
    const raw = JSON.stringify(event);
    for (const m of adminSockets) {
        if (m !== exclude && m.ws.readyState === WebSocket.OPEN) {
            try { m.ws.send(raw); } catch { }
        }
    }
}

function forwardToPeer(meta: ChatSocketMeta, call: ActiveCallSession, payload: unknown): void {
    if (meta.role === 'admin') {
        pushChatEventToClient(call.clientId, payload);
    } else {
        // Send to the specific admin socket that answered, or all admins while ringing
        if (call.answeredAdminMeta && call.answeredAdminMeta.ws.readyState === WebSocket.OPEN) {
            sendJson(call.answeredAdminMeta.ws, payload);
        } else {
            pushChatEventToAdmins(payload);
        }
    }
}

function handleCallSignal(meta: ChatSocketMeta, msg: any): void {
    const type = String(msg.type || '');

    if (type === 'call_invite') {
        const clientId = meta.role === 'client' ? meta.clientId : String(msg.client_id || '').trim();
        if (!clientId) return;

        // Check peer availability
        const peerOnline = meta.role === 'admin' ? isChatClientOnline(clientId) : isChatAdminOnline();
        if (!peerOnline) {
            sendJson(meta.ws, {
                type: 'call_unavailable',
                client_id: clientId,
                reason: 'peer_offline',
            });
            persistCallTimelineBubble(String(msg.call_id || uuidv4()), clientId, meta.role, meta.displayName, 'unavailable', 0);
            return;
        }

        // Glare & busy check
        const existingClientCall = findCallForClient(clientId);
        if (existingClientCall) {
            // Deterministic glare tie-break: admin invite supersedes simultaneous client invite
            if (
                meta.role === 'admin' &&
                existingClientCall.status === 'ringing' &&
                existingClientCall.callerRole === 'client'
            ) {
                clearCallTimers(existingClientCall);
                activeCalls.delete(existingClientCall.callId);
                pushChatEventBoth(clientId, {
                    type: 'call_cancelled',
                    call_id: existingClientCall.callId,
                    reason: 'glare_admin_wins',
                });
            } else {
                sendJson(meta.ws, {
                    type: 'call_busy',
                    client_id: clientId,
                    call_id: String(msg.call_id || ''),
                });
                return;
            }
        } else if (meta.role === 'client' && findActiveCallForAdmin()) {
            sendJson(meta.ws, {
                type: 'call_busy',
                client_id: clientId,
                call_id: String(msg.call_id || ''),
            });
            return;
        }

        const callId = typeof msg.call_id === 'string' && msg.call_id.trim()
            ? msg.call_id.trim().slice(0, 80)
            : `call_${uuidv4().replace(/-/g, '').slice(0, 12)}`;
        const callerName = meta.role === 'client' ? meta.displayName : 'Support';

        const call: ActiveCallSession = {
            callId,
            clientId,
            callerRole: meta.role,
            callerName,
            status: 'ringing',
            createdAtMs: Date.now(),
            answeredAtMs: 0,
            answeredAdminMeta: meta.role === 'admin' ? meta : null,
            ringTimer: null,
            graceTimer: null,
        };

        call.ringTimer = setTimeout(() => {
            call.ringTimer = null;
            if (call.status === 'ringing') {
                finalizeCall(call, 'missed', 'ring_timeout');
            }
        }, CALL_RING_TIMEOUT_MS);
        if (typeof call.ringTimer.unref === 'function') call.ringTimer.unref();

        activeCalls.set(callId, call);

        sendJson(meta.ws, {
            type: 'call_created',
            call_id: callId,
            client_id: clientId,
            caller_role: meta.role,
        });

        const invitePayload = {
            type: 'call_invite',
            call_id: callId,
            client_id: clientId,
            caller_role: meta.role,
            caller_name: callerName,
            created_at_ms: call.createdAtMs,
        };
        if (meta.role === 'admin') {
            pushChatEventToClient(clientId, invitePayload);
        } else {
            pushChatEventToAdmins(invitePayload);
        }
        return;
    }

    const callId = String(msg.call_id || '').trim();
    const call = activeCalls.get(callId);
    if (!call) {
        if (type !== 'call_end' && type !== 'call_ice') {
            sendJson(meta.ws, { type: 'call_end', call_id: callId, reason: 'not_found' });
        }
        return;
    }

    // Security check: client can only signal their own calls
    if (meta.role === 'client' && call.clientId !== meta.clientId) return;

    switch (type) {
        case 'call_ringing': {
            forwardToPeer(meta, call, {
                type: 'call_ringing',
                call_id: call.callId,
                client_id: call.clientId,
            });
            break;
        }
        case 'call_accept': {
            if (call.status !== 'ringing') return;
            if (call.ringTimer) { clearTimeout(call.ringTimer); call.ringTimer = null; }
            call.status = 'active';
            call.answeredAtMs = Date.now();
            if (meta.role === 'admin') {
                call.answeredAdminMeta = meta;
                // Stop ringing on any other connected admin devices
                sendToOtherAdmins(meta, {
                    type: 'call_cancelled',
                    call_id: call.callId,
                    reason: 'answered_elsewhere',
                });
            }
            forwardToPeer(meta, call, {
                type: 'call_accept',
                call_id: call.callId,
                client_id: call.clientId,
                accepted_by: meta.role,
            });
            break;
        }
        case 'call_reject': {
            if (meta.role === 'admin') {
                sendToOtherAdmins(meta, {
                    type: 'call_cancelled',
                    call_id: call.callId,
                    reason: 'declined_elsewhere',
                });
            }
            const quickReplyText = typeof msg.quick_reply === 'string' ? msg.quick_reply.trim().slice(0, 300) : '';
            finalizeCall(call, 'declined', 'rejected');
            if (quickReplyText) {
                const dir: 'in' | 'out' = meta.role === 'client' ? 'in' : 'out';
                const saved = db.saveDeviceMessage(
                    `cmsg_${uuidv4()}`,
                    call.clientId,
                    dir,
                    meta.role === 'client' ? meta.displayName : 'Support',
                    quickReplyText
                );
                pushNewChatMessage(saved);
            }
            break;
        }
        case 'call_offer':
        case 'call_answer':
        case 'call_ice':
        case 'call_mute':
        case 'call_recording':
        case 'call_reaction': {
            forwardToPeer(meta, call, {
                ...msg,
                call_id: call.callId,
                client_id: call.clientId,
                from: meta.role,
            });
            break;
        }
        case 'call_end': {
            const outcome = call.status === 'active' ? 'completed' : 'missed';
            finalizeCall(call, outcome, String(msg.reason || 'hangup'));
            break;
        }
    }
}
