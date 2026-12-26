/**
 * routes/chat.ts — REST API for the standalone minimal Chat apps (ChatAdmin + ChatClient).
 *
 * Uses its own Bearer token auth (never exposes dashboard cookies or passwords to clients).
 */

import { Router, Request, Response, NextFunction } from 'express';
import multer from 'multer';
import fs from 'fs';
import path from 'path';
import { v4 as uuidv4 } from 'uuid';
import * as db from '../database';
import {
    CALL_RECORDINGS_ROOT,
    CHAT_ADMIN_PASSWORD,
    MAIN_PASSWORD,
    MAX_CALL_RECORDING_SIZE_MB,
    STEALTH_PASSWORD,
    STUN_URLS,
    TURN_URLS,
    TURN_USER,
    TURN_PASS,
} from '../config';
import {
    createChatAdminToken,
    formatChatMessage,
    generateClientDeviceToken,
    getAdminLastSeenAt,
    getCurrentInviteCode,
    getOnlineChatClientIds,
    isChatAdminOnline,
    isChatClientOnline,
    pushChatEventBoth,
    pushChatEventToAdmins,
    pushNewChatMessage,
    safeEqual,
    setCurrentInviteCode,
    verifyChatAdminToken,
} from '../chatSocket';

const router = Router();

const ALLOWED_CALL_REC_EXTS = new Set(['.m4a', '.aac', '.mp3', '.wav', '.ogg', '.mp4']);
const callRecordingUpload = multer({
    storage: multer.memoryStorage(),
    limits: { fileSize: MAX_CALL_RECORDING_SIZE_MB * 1024 * 1024 },
});

function sanitizeCallId(raw: string): string {
    return raw.trim().replace(/[^a-zA-Z0-9_-]/g, '').slice(0, 64);
}

export function streamCallRecordingFile(req: Request, res: Response, rec: db.CallRecording, forceDownload: boolean): void {
    const resolvedRoot = path.resolve(CALL_RECORDINGS_ROOT);
    const resolvedPath = path.resolve(rec.file_path);
    if (!resolvedPath.startsWith(`${resolvedRoot}${path.sep}`) || !fs.existsSync(resolvedPath)) {
        res.status(404).json({ status: 'error', message: 'Recording file not found on disk' });
        return;
    }
    const stat = fs.statSync(resolvedPath);
    const total = stat.size;
    res.setHeader('Content-Type', rec.mime_type || 'audio/mp4');
    res.setHeader('Accept-Ranges', 'bytes');
    res.setHeader(
        'Content-Disposition',
        `${forceDownload ? 'attachment' : 'inline'}; filename="${path.basename(rec.filename)}"`
    );

    const range = req.headers.range;
    if (range) {
        const match = range.match(/bytes=(\d*)-(\d*)/);
        if (match) {
            const start = match[1] ? parseInt(match[1], 10) : 0;
            const end = match[2] ? Math.min(parseInt(match[2], 10), total - 1) : total - 1;
            if (start >= total || start > end) {
                res.status(416).setHeader('Content-Range', `bytes */${total}`).end();
                return;
            }
            res.status(206);
            res.setHeader('Content-Range', `bytes ${start}-${end}/${total}`);
            res.setHeader('Content-Length', String(end - start + 1));
            fs.createReadStream(resolvedPath, { start, end }).pipe(res);
            return;
        }
    }
    res.setHeader('Content-Length', String(total));
    fs.createReadStream(resolvedPath).pipe(res);
}

type ChatAuth =
    | { role: 'admin' }
    | { role: 'client'; client: db.ChatClient };

declare global {
    namespace Express {
        interface Request {
            chatAuth?: ChatAuth;
        }
    }
}

function extractBearer(req: Request): string {
    const auth = req.headers.authorization || '';
    if (auth.toLowerCase().startsWith('bearer ')) {
        return auth.slice(7).trim();
    }
    return '';
}

function requireChatAuth(req: Request, res: Response, next: NextFunction): void {
    const token = extractBearer(req);
    if (!token) {
        res.status(401).json({ status: 'error', message: 'Missing auth token' });
        return;
    }
    if (verifyChatAdminToken(token)) {
        req.chatAuth = { role: 'admin' };
        next();
        return;
    }
    const client = db.getChatClientByToken(token);
    if (client) {
        req.chatAuth = { role: 'client', client };
        next();
        return;
    }
    res.status(401).json({ status: 'error', message: 'Invalid or expired token' });
}

function requireChatAdmin(req: Request, res: Response, next: NextFunction): void {
    requireChatAuth(req, res, () => {
        if (req.chatAuth?.role !== 'admin') {
            res.status(403).json({ status: 'error', message: 'Admin access required' });
            return;
        }
        next();
    });
}

// ── Public Health / Wakeup Ping ──
router.get('/status', (_req: Request, res: Response) => {
    res.json({ status: 'ok', service: 'chat', timestamp: new Date().toISOString() });
});

// ── Dynamic ICE / STUN / TURN Servers (Auth-protected, no rebuild needed to rotate TURN) ──
router.get('/ice-servers', requireChatAuth, (_req: Request, res: Response) => {
    const iceServers: Array<{ urls: string | string[]; username?: string; credential?: string }> = [];
    for (const stun of STUN_URLS) {
        iceServers.push({ urls: stun });
    }
    if (TURN_URLS.length > 0 && TURN_USER && TURN_PASS) {
        iceServers.push({
            urls: TURN_URLS,
            username: TURN_USER,
            credential: TURN_PASS,
        });
    }
    res.json({
        status: 'ok',
        ice_servers: iceServers,
        has_turn: TURN_URLS.length > 0 && !!TURN_USER && !!TURN_PASS,
    });
});

// ── Client Pairing (Name + Invite Code -> device_token) ──
router.post('/client/pair', (req: Request, res: Response) => {
    try {
        const displayName = typeof req.body?.name === 'string' ? req.body.name.trim().slice(0, 60) : '';
        const inviteCode = typeof req.body?.invite_code === 'string' ? req.body.invite_code.trim() : '';
        if (!displayName) {
            res.status(400).json({ status: 'error', message: 'Please enter your name' });
            return;
        }
        const expected = getCurrentInviteCode();
        if (!inviteCode || !safeEqual(inviteCode, expected)) {
            res.status(403).json({ status: 'error', message: 'Invalid invite code' });
            return;
        }
        const clientId = `chat_${uuidv4().replace(/-/g, '').slice(0, 12)}`;
        const deviceToken = generateClientDeviceToken();
        const client = db.createChatClient(clientId, displayName, deviceToken);
        pushChatEventToAdmins({
            type: 'client_joined',
            client_id: client.client_id,
            display_name: client.display_name,
            created_at: client.created_at,
        });
        res.json({
            status: 'ok',
            token: client.device_token,
            client_id: client.client_id,
            display_name: client.display_name,
            admin_online: isChatAdminOnline(),
            admin_last_seen_at: getAdminLastSeenAt(),
        });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ── Admin Login (Password -> HMAC token) ──
router.post('/admin/login', (req: Request, res: Response) => {
    const password = typeof req.body?.password === 'string' ? req.body.password : '';
    const valid =
        (CHAT_ADMIN_PASSWORD && safeEqual(password, CHAT_ADMIN_PASSWORD)) ||
        safeEqual(password, STEALTH_PASSWORD) ||
        safeEqual(password, MAIN_PASSWORD);
    if (!valid) {
        res.status(401).json({ status: 'error', message: 'Incorrect password' });
        return;
    }
    res.json({
        status: 'ok',
        token: createChatAdminToken(),
        role: 'admin',
    });
});

// ── Client Self-Check ──
router.get('/me', requireChatAuth, (req: Request, res: Response) => {
    if (req.chatAuth?.role === 'client') {
        const c = req.chatAuth.client;
        db.updateChatClientLastSeen(c.client_id);
        res.json({
            status: 'ok',
            role: 'client',
            client_id: c.client_id,
            display_name: c.display_name,
            admin_online: isChatAdminOnline(),
            admin_last_seen_at: getAdminLastSeenAt(),
        });
    } else {
        res.json({ status: 'ok', role: 'admin' });
    }
});

// ── Admin: Conversations Inbox ──
router.get('/conversations', requireChatAdmin, (_req: Request, res: Response) => {
    try {
        const online = getOnlineChatClientIds();
        const conversations = db.getChatConversations(online);
        res.json({ status: 'ok', conversations });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ── Admin: Update Conversation Prefs (Pin / Mute / Rename) ──
router.patch('/conversations/:clientId', requireChatAdmin, (req: Request, res: Response) => {
    try {
        const clientId = String(req.params.clientId || '').trim();
        const updated = db.updateChatClientPrefs(clientId, {
            isMuted: req.body?.is_muted !== undefined ? !!req.body.is_muted : undefined,
            isPinned: req.body?.is_pinned !== undefined ? !!req.body.is_pinned : undefined,
            displayName: typeof req.body?.display_name === 'string' ? req.body.display_name : undefined,
        });
        if (!updated) {
            res.status(404).json({ status: 'error', message: 'Client not found' });
            return;
        }
        res.json({ status: 'ok', client: updated });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ── Admin: Clear Conversation History ──
router.delete('/conversations/:clientId/messages', requireChatAdmin, (req: Request, res: Response) => {
    try {
        const clientId = String(req.params.clientId || '').trim();
        const deleted = db.clearChatHistory(clientId);
        pushChatEventBoth(clientId, { type: 'chat_cleared', client_id: clientId });
        res.json({ status: 'ok', deleted });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ── Admin: Invite Code View & Rotate ──
router.get('/admin/invite-code', requireChatAdmin, (_req: Request, res: Response) => {
    res.json({ status: 'ok', invite_code: getCurrentInviteCode() });
});

router.put('/admin/invite-code', requireChatAdmin, (req: Request, res: Response) => {
    const requested = typeof req.body?.invite_code === 'string' ? req.body.invite_code.trim() : '';
    const nextCode = requested
        ? requested.replace(/\s+/g, '').slice(0, 24)
        : String(Math.floor(100000 + Math.random() * 900000));
    if (nextCode.length < 4) {
        res.status(400).json({ status: 'error', message: 'Code must be at least 4 characters' });
        return;
    }
    res.json({ status: 'ok', invite_code: setCurrentInviteCode(nextCode) });
});

// ── Messages (Paginated History) ──
router.get('/messages', requireChatAuth, (req: Request, res: Response) => {
    try {
        const auth = req.chatAuth!;
        const clientId = auth.role === 'client'
            ? auth.client.client_id
            : String(req.query.client_id || '').trim();
        if (!clientId) {
            res.status(400).json({ status: 'error', message: 'Missing client_id' });
            return;
        }
        const limit = parseInt(String(req.query.limit || '60'), 10);
        const beforeId = req.query.before_id ? parseInt(String(req.query.before_id), 10) : undefined;
        const page = db.getChatMessagesPage(clientId, Number.isFinite(limit) ? limit : 60, beforeId);

        const peerOnline = auth.role === 'client' ? isChatAdminOnline() : isChatClientOnline(clientId);
        const peerLastSeen = auth.role === 'client'
            ? getAdminLastSeenAt()
            : (db.getChatClient(clientId)?.last_seen_at || '');

        res.json({
            status: 'ok',
            client_id: clientId,
            messages: page.messages.map(formatChatMessage),
            has_more: page.hasMore,
            peer_online: peerOnline,
            peer_last_seen_at: peerLastSeen,
        });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ── Send Message (REST fallback / offline queue flush) ──
router.post('/messages', requireChatAuth, (req: Request, res: Response) => {
    try {
        const auth = req.chatAuth!;
        const text = typeof req.body?.text === 'string' ? req.body.text.trim().slice(0, 2000) : '';
        const tempId = typeof req.body?.temp_id === 'string' ? req.body.temp_id.trim() : '';
        if (!text) {
            res.status(400).json({ status: 'error', message: 'Message text is required' });
            return;
        }
        const clientId = auth.role === 'client'
            ? auth.client.client_id
            : String(req.body?.client_id || '').trim();
        if (!clientId) {
            res.status(400).json({ status: 'error', message: 'Missing client_id' });
            return;
        }
        const direction: 'in' | 'out' = auth.role === 'client' ? 'in' : 'out';
        const sender = auth.role === 'client'
            ? auth.client.display_name
            : (typeof req.body?.sender === 'string' && req.body.sender.trim() ? req.body.sender.trim().slice(0, 60) : 'Support');

        let replyToId = '';
        let replyPreview = '';
        if (typeof req.body?.reply_to_id === 'string' && req.body.reply_to_id.trim()) {
            const ref = db.getDeviceMessageById(req.body.reply_to_id.trim());
            if (ref && ref.client_id === clientId) {
                replyToId = ref.message_id;
                replyPreview = ref.deleted_at ? 'Message deleted' : ref.text.slice(0, 120);
            }
        }

        const recipientOnline = direction === 'in' ? isChatAdminOnline() : isChatClientOnline(clientId);
        const messageId = typeof req.body?.message_id === 'string' && req.body.message_id.trim()
            ? req.body.message_id.trim().slice(0, 80)
            : `cmsg_${uuidv4()}`;

        const saved = db.saveDeviceMessage(messageId, clientId, direction, sender, text, {
            replyToId,
            replyPreview,
            deliveredAt: recipientOnline ? new Date().toISOString() : '',
        });
        if (auth.role === 'client') db.updateChatClientLastSeen(clientId);
        pushNewChatMessage(saved, tempId);

        res.json({
            status: 'ok',
            message: formatChatMessage(saved),
        });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ── Mark Read ──
router.post('/messages/read', requireChatAuth, (req: Request, res: Response) => {
    try {
        const auth = req.chatAuth!;
        const clientId = auth.role === 'client'
            ? auth.client.client_id
            : String(req.body?.client_id || '').trim();
        if (!clientId) {
            res.status(400).json({ status: 'error', message: 'Missing client_id' });
            return;
        }
        const targetDirection: 'in' | 'out' = auth.role === 'client' ? 'out' : 'in';
        const readAt = db.markChatMessagesRead(clientId, targetDirection);
        pushChatEventBoth(clientId, {
            type: 'messages_read',
            client_id: clientId,
            by: auth.role,
            read_at: readAt,
        });
        res.json({ status: 'ok', read_at: readAt });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ── Edit Message ──
router.patch('/messages/:messageId', requireChatAuth, (req: Request, res: Response) => {
    try {
        const auth = req.chatAuth!;
        const messageId = String(req.params.messageId || '').trim();
        const newText = typeof req.body?.text === 'string' ? req.body.text.trim().slice(0, 2000) : '';
        if (!newText) {
            res.status(400).json({ status: 'error', message: 'Text is required' });
            return;
        }
        const existing = db.getDeviceMessageById(messageId);
        if (!existing) {
            res.status(404).json({ status: 'error', message: 'Message not found' });
            return;
        }
        const canEdit = auth.role === 'admin'
            ? existing.direction === 'out'
            : (existing.direction === 'in' && existing.client_id === auth.client.client_id);
        if (!canEdit) {
            res.status(403).json({ status: 'error', message: 'Not allowed to edit this message' });
            return;
        }
        const updated = db.editChatMessage(messageId, newText);
        if (!updated) {
            res.status(400).json({ status: 'error', message: 'Cannot edit deleted message' });
            return;
        }
        const formatted = formatChatMessage(updated);
        pushChatEventBoth(updated.client_id, { type: 'message_edited', message: formatted });
        res.json({ status: 'ok', message: formatted });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ── Delete Message ──
router.delete('/messages/:messageId', requireChatAuth, (req: Request, res: Response) => {
    try {
        const auth = req.chatAuth!;
        const messageId = String(req.params.messageId || '').trim();
        const existing = db.getDeviceMessageById(messageId);
        if (!existing) {
            res.status(404).json({ status: 'error', message: 'Message not found' });
            return;
        }
        const canDelete = auth.role === 'admin'
            ? true
            : (existing.direction === 'in' && existing.client_id === auth.client.client_id);
        if (!canDelete) {
            res.status(403).json({ status: 'error', message: 'Not allowed to delete this message' });
            return;
        }
        const updated = db.deleteChatMessage(messageId);
        if (!updated) {
            res.status(404).json({ status: 'error', message: 'Message not found' });
            return;
        }
        pushChatEventBoth(updated.client_id, {
            type: 'message_deleted',
            client_id: updated.client_id,
            message_id: updated.message_id,
            deleted_at: updated.deleted_at || '',
        });
        res.json({ status: 'ok', message: formatChatMessage(updated) });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ── React to Message ──
router.post('/messages/:messageId/react', requireChatAuth, (req: Request, res: Response) => {
    try {
        const auth = req.chatAuth!;
        const messageId = String(req.params.messageId || '').trim();
        const emoji = typeof req.body?.emoji === 'string' ? req.body.emoji.trim().slice(0, 8) : '';
        const existing = db.getDeviceMessageById(messageId);
        if (!existing) {
            res.status(404).json({ status: 'error', message: 'Message not found' });
            return;
        }
        if (auth.role === 'client' && existing.client_id !== auth.client.client_id) {
            res.status(403).json({ status: 'error', message: 'Forbidden' });
            return;
        }
        const actorKey = auth.role === 'admin' ? 'admin' : `client:${auth.client.client_id}`;
        const updated = db.toggleChatReaction(messageId, actorKey, emoji);
        if (!updated) {
            res.status(400).json({ status: 'error', message: 'Cannot react to this message' });
            return;
        }
        const formatted = formatChatMessage(updated);
        pushChatEventBoth(updated.client_id, { type: 'message_reaction', message: formatted });
        res.json({ status: 'ok', message: formatted });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ── Private Call Recordings (Consented Local Recording -> Upload -> Stream/Download) ──

router.post('/calls/:callId/recording', requireChatAuth, callRecordingUpload.single('audio'), (req: Request, res: Response) => {
    try {
        const callId = sanitizeCallId(String(req.params.callId || ''));
        const file = req.file;
        if (!callId || !file) {
            res.status(400).json({ status: 'error', message: 'Missing call_id or audio file' });
            return;
        }
        const ext = (path.extname(file.originalname) || '.m4a').toLowerCase();
        if (!ALLOWED_CALL_REC_EXTS.has(ext)) {
            res.status(400).json({ status: 'error', message: 'Unsupported audio format' });
            return;
        }

        const auth = req.chatAuth!;
        const clientId = auth.role === 'client'
            ? auth.client.client_id
            : String(req.body?.client_id || '').trim();
        const durationSec = Math.max(0, parseInt(String(req.body?.duration_sec || '0'), 10) || 0);

        fs.mkdirSync(CALL_RECORDINGS_ROOT, { recursive: true });
        const safeName = `${callId}_${Date.now()}${ext}`;
        const filePath = path.join(CALL_RECORDINGS_ROOT, safeName);
        fs.writeFileSync(filePath, file.buffer);

        const mime = ext === '.mp3' ? 'audio/mpeg' : ext === '.wav' ? 'audio/wav' : ext === '.ogg' ? 'audio/ogg' : 'audio/mp4';
        const saved = db.saveCallRecording({
            call_id: callId,
            client_id: clientId,
            filename: safeName,
            file_path: filePath,
            size_bytes: file.size,
            duration_sec: durationSec,
            mime_type: mime,
            uploaded_by: auth.role,
        });

        const updatedMsg = db.updateCallBubbleRecording(callId, true);
        if (updatedMsg) {
            pushChatEventBoth(updatedMsg.client_id, {
                type: 'message_edited',
                message: formatChatMessage(updatedMsg),
            });
        }
        res.json({
            status: 'ok',
            recording: {
                call_id: saved.call_id,
                client_id: saved.client_id,
                filename: saved.filename,
                size_bytes: saved.size_bytes,
                duration_sec: saved.duration_sec,
                created_at: saved.created_at,
                url: `/api/v1/chat/calls/${encodeURIComponent(saved.call_id)}/recording`,
            },
        });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

router.get('/calls', requireChatAdmin, (req: Request, res: Response) => {
    const limit = parseInt(String(req.query.limit || '100'), 10);
    const rows = db.listCallRecordings(Number.isFinite(limit) ? limit : 100).map((r) => ({
        call_id: r.call_id,
        client_id: r.client_id,
        display_name: r.display_name || r.client_id,
        filename: r.filename,
        size_bytes: r.size_bytes,
        duration_sec: r.duration_sec,
        mime_type: r.mime_type,
        uploaded_by: r.uploaded_by,
        created_at: r.created_at,
        url: `/api/v1/chat/calls/${encodeURIComponent(r.call_id)}/recording`,
    }));
    res.json({ status: 'ok', recordings: rows });
});

router.get('/calls/:callId/recording', requireChatAuth, (req: Request, res: Response) => {
    const callId = sanitizeCallId(String(req.params.callId || ''));
    const rec = db.getCallRecording(callId);
    if (!rec) {
        res.status(404).json({ status: 'error', message: 'Recording not found' });
        return;
    }
    const auth = req.chatAuth!;
    if (auth.role === 'client' && rec.client_id !== auth.client.client_id) {
        res.status(403).json({ status: 'error', message: 'Forbidden' });
        return;
    }
    streamCallRecordingFile(req, res, rec, req.query.download === '1');
});

router.delete('/calls/:callId/recording', requireChatAdmin, (req: Request, res: Response) => {
    const callId = sanitizeCallId(String(req.params.callId || ''));
    const rec = db.getCallRecording(callId);
    if (!rec) {
        res.status(404).json({ status: 'error', message: 'Recording not found' });
        return;
    }
    try {
        if (rec.file_path && fs.existsSync(rec.file_path)) fs.unlinkSync(rec.file_path);
    } catch { }
    db.deleteCallRecordingRow(callId);
    const updatedMsg = db.updateCallBubbleRecording(callId, false);
    if (updatedMsg) {
        pushChatEventBoth(updatedMsg.client_id, {
            type: 'message_edited',
            message: formatChatMessage(updatedMsg),
        });
    }
    res.json({ status: 'deleted', call_id: callId });
});

export default router;
