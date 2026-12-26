/**
 * routes/chat.ts — REST API for the standalone minimal Chat apps (ChatAdmin + ChatClient).
 *
 * Uses its own Bearer token auth (never exposes dashboard cookies or passwords to clients).
 */

import { Router, Request, Response, NextFunction } from 'express';
import { v4 as uuidv4 } from 'uuid';
import * as db from '../database';
import { CHAT_ADMIN_PASSWORD, MAIN_PASSWORD, STEALTH_PASSWORD } from '../config';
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

export default router;
