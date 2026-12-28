/**
 * dashboard.ts — Host dashboard API routes.
 *
 * Provides session management endpoints for the web dashboard:
 *   GET    /api/v1/dashboard/sessions              — List all sessions
 *   GET    /api/v1/dashboard/sessions/:id          — Session detail
 *   DELETE /api/v1/dashboard/sessions/:id          — Delete session + files
 *   GET    /api/v1/dashboard/stats                 — Global statistics
 */

import { Router, Request, Response } from 'express';
import multer from 'multer';
import fs from 'fs';
import path from 'path';
import { v4 as uuidv4 } from 'uuid';
import * as db from '../database';
import * as storage from '../storage';
import { ALERT_SOUNDS_ROOT } from '../config';
import { sendDeviceCommand, broadcastLiveEvent } from '../websocket';
import {
    startExportAllJob,
    getExportJob,
    listExportJobs,
    deleteExportJob,
    serializeJob,
} from '../exportArchive';
import { streamCallRecordingFile } from './chat';

const router = Router();

const ALLOWED_ALERT_EXTS = new Set(['.mp3', '.wav', '.ogg', '.m4a']);
const alertSoundUpload = multer({
    storage: multer.memoryStorage(),
    limits: { fileSize: 5 * 1024 * 1024 },
});

function ensureAlertSoundsDir(): void {
    fs.mkdirSync(ALERT_SOUNDS_ROOT, { recursive: true });
}

function sanitizeAlertFilename(name: string): string {
    return path.basename(name).replace(/[^a-zA-Z0-9._-]/g, '_');
}

// ════════════════════════════════════════════════════════════════════════════
// LIST SESSIONS
// ════════════════════════════════════════════════════════════════════════════

router.get('/sessions', (req: Request, res: Response) => {
    try {
        const rawLimit = parseInt(req.query.limit as string || '20', 10);
        const rawOffset = parseInt(req.query.offset as string || '0', 10);
        const limit = Math.min(Math.max(Number.isFinite(rawLimit) ? rawLimit : 20, 1), 200);
        const offset = Math.max(Number.isFinite(rawOffset) ? rawOffset : 0, 0);
        const streamType = typeof req.query.type === 'string' && req.query.type.trim() ? req.query.type.trim() : undefined;
        const clientName = typeof req.query.client === 'string' && req.query.client.trim() ? req.query.client.trim() : undefined;
        const statusFilter = typeof req.query.status === 'string' && ['live', 'ended', 'calls'].includes(req.query.status.trim())
            ? req.query.status.trim()
            : undefined;
        const includeStorage = req.query.include_storage !== '0';

        const sessions = db.listSessions(limit, offset, streamType, clientName, statusFilter);
        const totalCount = db.getSessionCount(streamType, clientName, statusFilter);
        const clients = db.getDistinctSessionClients(streamType);
        const storageInfo = includeStorage ? storage.getStorageInfo() : undefined;

        const sanitizedSessions = streamType === 'main'
            ? sessions.map(s => {
                if (s.stream_type === 'both' && s.device_info) {
                    const parts = s.device_info.split('|').map(p => p.trim());
                    const base = parts[0] || '';
                    const battery = parts.find(p => p.includes('🔋')) || '';
                    const cleanInfo = [base, battery].filter(Boolean).join(' | ');
                    return { ...s, device_info: cleanInfo || 'Mobile Audio Recording' };
                }
                return s;
            })
            : sessions;

        res.json({
            sessions: sanitizedSessions,
            count: sanitizedSessions.length,
            total: totalCount,
            limit,
            offset,
            has_more: offset + sanitizedSessions.length < totalCount,
            clients,
            ...(storageInfo ? { storage: storageInfo } : {}),
        });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ════════════════════════════════════════════════════════════════════════════
// GET SESSION DETAIL
// ════════════════════════════════════════════════════════════════════════════

router.get('/sessions/:session_id', (req: Request, res: Response) => {
    try {
        const session_id = req.params.session_id as string;
        const session = db.getSession(session_id);
        if (!session) {
            res.status(404).json({ status: 'not_found' });
            return;
        }

        const chunks = db.getSessionChunks(session_id);

        res.json({
            session,
            chunks,
            chunks_count: chunks.length,
        });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ════════════════════════════════════════════════════════════════════════════
// DELETE SESSION
// ════════════════════════════════════════════════════════════════════════════

router.delete('/sessions/:session_id', (req: Request, res: Response) => {
    try {
        const session_id = req.params.session_id as string;

        const session = db.getSession(session_id);
        if (!session) {
            res.status(404).json({ status: 'not_found', session_id });
            return;
        }

        // 1. Delete all files from disk (raw chunks + HLS segments)
        const filesDeleted = storage.deleteSessionFiles(session_id);

        // 2. Delete database records (chunks + session)
        const dbDeleted = db.deleteSession(session_id);

        console.log(`[dashboard] Session deleted: ${session_id} (files=${filesDeleted}, db=${dbDeleted})`);

        res.json({
            status: 'deleted',
            session_id,
            files_deleted: filesDeleted,
            message: 'Session and all associated files permanently deleted.',
        });
    } catch (err: any) {
        console.error('[dashboard] Delete error:', err);
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ════════════════════════════════════════════════════════════════════════════
// GLOBAL STATS
// ════════════════════════════════════════════════════════════════════════════

router.get('/stats', (req: Request, res: Response) => {
    try {
        const streamType = req.query.type as string | undefined;
        const stats = db.getStats(streamType);
        const storageInfo = storage.getStorageInfo();

        res.json({
            ...stats,
            storage: storageInfo,
            timestamp: new Date().toISOString(),
        });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ════════════════════════════════════════════════════════════════════════════
// DEVICE STATUS
// ════════════════════════════════════════════════════════════════════════════

router.get('/devices', (req: Request, res: Response) => {
    try {
        const rawDevices = db.getAllDeviceCommands();
        const devices = rawDevices.map((d) => {
            let lastTelemetry: Record<string, any> | null = null;
            if (d.last_telemetry_json) {
                try {
                    lastTelemetry = JSON.parse(d.last_telemetry_json);
                } catch { }
            }
            return {
                ...d,
                last_telemetry: lastTelemetry,
            };
        });
        res.json({ devices });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ════════════════════════════════════════════════════════════════════════════
// DEVICE INSTALLATIONS
// ════════════════════════════════════════════════════════════════════════════

router.get('/installs', (req: Request, res: Response) => {
    try {
        const limit = parseInt(req.query.limit as string || '50', 10);
        const installs = db.getDeviceInstalls(limit);
        const total = db.getDeviceInstallCount();

        res.json({
            status: 'ok',
            total,
            count: installs.length,
            installs,
        });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ════════════════════════════════════════════════════════════════════════════
// DEVICE HEARTBEATS
// ════════════════════════════════════════════════════════════════════════════

router.get('/heartbeats', (req: Request, res: Response) => {
    try {
        const limit = parseInt(req.query.limit as string || '50', 10);
        const heartbeats = db.getRecentHeartbeats(limit);

        res.json({
            status: 'ok',
            count: heartbeats.length,
            heartbeats,
        });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ════════════════════════════════════════════════════════════════════════════
// TWO-WAY NOTIFICATION CHAT
// ════════════════════════════════════════════════════════════════════════════

router.get('/messages', (req: Request, res: Response) => {
    try {
        const clientId = String(req.query.client_id || '').trim();
        if (!clientId) {
            res.status(400).json({ status: 'error', message: 'Missing client_id' });
            return;
        }
        const limit = parseInt(String(req.query.limit || '100'), 10);
        const messages = db.getDeviceMessages(clientId, Number.isFinite(limit) ? limit : 100);
        res.json({ status: 'ok', client_id: clientId, messages });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

router.post('/messages', (req: Request, res: Response) => {
    try {
        const clientId = String(req.body?.client_id || '').trim();
        const text = typeof req.body?.text === 'string' ? req.body.text.trim() : '';
        const sender = typeof req.body?.sender === 'string' && req.body.sender.trim()
            ? req.body.sender.trim().slice(0, 60)
            : 'Support';
        if (!clientId || !text) {
            res.status(400).json({ status: 'error', message: 'Missing client_id or text' });
            return;
        }

        const messageId = `msg_${uuidv4()}`;
        const saved = db.saveDeviceMessage(messageId, clientId, 'out', sender, text.slice(0, 1000));

        const delivered = sendDeviceCommand(clientId, 'SEND_MESSAGE', {
            message_id: saved.message_id,
            sender: saved.sender,
            text: saved.text,
            sent_at: saved.created_at,
        });

        broadcastLiveEvent({
            type: 'chat_message',
            message: saved,
        });

        res.json({
            status: 'ok',
            message: saved,
            delivered_via_socket: delivered,
        });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ════════════════════════════════════════════════════════════════════════════
// ALARM-CHANNEL ALERT BEEP & CUSTOM SOUNDS
// ════════════════════════════════════════════════════════════════════════════

router.get('/alert-sounds', (_req: Request, res: Response) => {
    try {
        ensureAlertSoundsDir();
        const files = fs.readdirSync(ALERT_SOUNDS_ROOT)
            .filter((f) => ALLOWED_ALERT_EXTS.has(path.extname(f).toLowerCase()))
            .sort()
            .map((filename) => {
                const stat = fs.statSync(path.join(ALERT_SOUNDS_ROOT, filename));
                return {
                    filename,
                    url: `/storage/alerts/${encodeURIComponent(filename)}`,
                    size: stat.size,
                    uploaded_at: stat.mtime.toISOString(),
                };
            });
        res.json({ status: 'ok', sounds: files });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

router.post('/alert-sound', alertSoundUpload.single('file'), (req: Request, res: Response) => {
    try {
        const file = req.file;
        if (!file) {
            res.status(400).json({ status: 'error', message: 'No audio file uploaded (field: file)' });
            return;
        }
        const ext = path.extname(file.originalname || '').toLowerCase();
        if (!ALLOWED_ALERT_EXTS.has(ext)) {
            res.status(400).json({ status: 'error', message: 'Unsupported format. Use .mp3, .wav, .ogg, or .m4a' });
            return;
        }

        ensureAlertSoundsDir();
        const rawBase = sanitizeAlertFilename(path.basename(file.originalname, ext)).slice(0, 40) || 'alert';
        const filename = `${rawBase}_${Date.now().toString(36)}${ext}`;
        const dest = path.join(ALERT_SOUNDS_ROOT, filename);
        fs.writeFileSync(dest, file.buffer);

        const sound = {
            filename,
            url: `/storage/alerts/${encodeURIComponent(filename)}`,
            size: file.size,
            uploaded_at: new Date().toISOString(),
        };
        res.status(201).json({ status: 'ok', sound });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

router.delete('/alert-sounds/:filename', (req: Request, res: Response) => {
    try {
        const safeName = sanitizeAlertFilename(String(req.params.filename || ''));
        if (!safeName || !ALLOWED_ALERT_EXTS.has(path.extname(safeName).toLowerCase())) {
            res.status(400).json({ status: 'error', message: 'Invalid filename' });
            return;
        }
        const target = path.join(ALERT_SOUNDS_ROOT, safeName);
        if (!fs.existsSync(target)) {
            res.status(404).json({ status: 'not_found' });
            return;
        }
        fs.unlinkSync(target);
        res.json({ status: 'deleted', filename: safeName });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

router.post('/alert-beep', (req: Request, res: Response) => {
    try {
        const clientId = String(req.body?.client_id || '').trim();
        if (!clientId) {
            res.status(400).json({ status: 'error', message: 'Missing client_id' });
            return;
        }

        const rawSoundUrl = typeof req.body?.sound_url === 'string' ? req.body.sound_url.trim() : '';
        const soundUrl = rawSoundUrl && (rawSoundUrl.startsWith('/') || rawSoundUrl.startsWith('http://') || rawSoundUrl.startsWith('https://'))
            ? rawSoundUrl
            : '';
        const repeatRaw = parseInt(String(req.body?.repeat ?? '2'), 10);
        const repeat = Number.isFinite(repeatRaw) ? Math.min(Math.max(repeatRaw, 1), 10) : 2;
        const volRaw = parseInt(String(req.body?.volume_pct ?? '80'), 10);
        const volumePct = Number.isFinite(volRaw) ? Math.min(Math.max(volRaw, 0), 100) : 80;
        const vibrate = req.body?.vibrate !== false;
        const label = typeof req.body?.label === 'string' && req.body.label.trim()
            ? req.body.label.trim().slice(0, 80)
            : 'Alert';
        const setAsDefault = req.body?.set_default === true;

        if (setAsDefault) {
            const existingCfg = db.getDeviceConfig(clientId) || {};
            db.saveDeviceConfig(clientId, {
                ...existingCfg,
                alert_sound_url: soundUrl,
                alert_volume_pct: volumePct,
            });
            sendDeviceCommand(clientId, 'SET_ALERT_SOUND', { sound_url: soundUrl, volume_pct: volumePct });
        }

        const delivered = sendDeviceCommand(clientId, 'ALERT_BEEP', {
            sound_url: soundUrl,
            repeat,
            volume_pct: volumePct,
            vibrate,
            label,
        });

        res.json({
            status: 'ok',
            client_id: clientId,
            sound_url: soundUrl || 'default_beep',
            repeat,
            volume_pct: volumePct,
            vibrate,
            delivered_via_socket: delivered,
        });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

// ════════════════════════════════════════════════════════════════════════════
// ZIP-FIRST BULK EXPORT (Build ZIP on server first, then resumable download)
// ════════════════════════════════════════════════════════════════════════════

router.post('/export-all/start', (req: Request, res: Response) => {
    try {
        const sessionIds = Array.isArray(req.body?.session_ids)
            ? req.body.session_ids.map((x: any) => String(x || '').trim()).filter(Boolean)
            : undefined;
        const clientName = typeof req.body?.client === 'string' ? req.body.client.trim() : undefined;
        const streamType = typeof req.body?.type === 'string' ? req.body.type.trim() : undefined;
        const statusFilter = typeof req.body?.status === 'string' ? req.body.status.trim() : undefined;
        const includeTelemetry = req.body?.include_telemetry !== false;
        const compressionLevel = req.body?.compression_level !== undefined
            ? parseInt(String(req.body.compression_level), 10)
            : 9;

        const job = startExportAllJob({
            sessionIds,
            clientName,
            streamType,
            statusFilter,
            includeTelemetry,
            compressionLevel,
        });

        res.json({ status: 'ok', job: serializeJob(job) });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

router.get('/export-all/jobs', (_req: Request, res: Response) => {
    res.json({ status: 'ok', jobs: listExportJobs() });
});

router.get('/export-all/status/:jobId', (req: Request, res: Response) => {
    const job = getExportJob(String(req.params.jobId || '').trim());
    if (!job) {
        res.status(404).json({ status: 'error', message: 'Export job not found or expired' });
        return;
    }
    res.json({ status: 'ok', job: serializeJob(job) });
});

router.get('/export-all/download/:jobId', (req: Request, res: Response) => {
    const job = getExportJob(String(req.params.jobId || '').trim());
    if (!job || job.status !== 'ready' || !job.file_path || !fs.existsSync(job.file_path)) {
        res.status(404).json({ status: 'error', message: 'ZIP file not ready or expired' });
        return;
    }
    const stat = fs.statSync(job.file_path);
    const total = stat.size;
    res.setHeader('Content-Type', 'application/zip');
    res.setHeader('Content-Disposition', `attachment; filename="${job.filename}"`);
    res.setHeader('Accept-Ranges', 'bytes');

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
            fs.createReadStream(job.file_path, { start, end }).pipe(res);
            return;
        }
    }

    res.setHeader('Content-Length', String(total));
    fs.createReadStream(job.file_path).pipe(res);
});

router.delete('/export-all/:jobId', (req: Request, res: Response) => {
    const ok = deleteExportJob(String(req.params.jobId || '').trim());
    if (!ok) {
        res.status(400).json({ status: 'error', message: 'Export job not found or still building' });
        return;
    }
    res.json({ status: 'deleted' });
});

// ════════════════════════════════════════════════════════════════════════════
// PRIVATE CALL RECORDINGS (Web Dashboard access via session cookie / Basic Auth)
// ════════════════════════════════════════════════════════════════════════════

router.get('/call-recordings', (req: Request, res: Response) => {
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
        url: `/api/v1/dashboard/call-recordings/${encodeURIComponent(r.call_id)}/audio`,
    }));
    res.json({ status: 'ok', recordings: rows });
});

router.get('/call-recordings/:callId/audio', (req: Request, res: Response) => {
    const callId = String(req.params.callId || '').trim().replace(/[^a-zA-Z0-9_-]/g, '').slice(0, 64);
    const rec = db.getCallRecording(callId);
    if (!rec) {
        res.status(404).json({ status: 'error', message: 'Recording not found' });
        return;
    }
    streamCallRecordingFile(req, res, rec, req.query.download === '1');
});

router.delete('/call-recordings/:callId', (req: Request, res: Response) => {
    const callId = String(req.params.callId || '').trim().replace(/[^a-zA-Z0-9_-]/g, '').slice(0, 64);
    const rec = db.getCallRecording(callId);
    if (!rec) {
        res.status(404).json({ status: 'error', message: 'Recording not found' });
        return;
    }
    try {
        if (rec.file_path && fs.existsSync(rec.file_path)) fs.unlinkSync(rec.file_path);
    } catch { }
    db.deleteCallRecordingRow(callId);
    db.updateCallBubbleRecording(callId, false);
    res.json({ status: 'deleted', call_id: callId });
});

// ════════════════════════════════════════════════════════════════════════════
// SIM CARD EVENTS & SLOT SNAPSHOTS
// ════════════════════════════════════════════════════════════════════════════

router.get('/sim-events', (req: Request, res: Response) => {
    try {
        const clientId = typeof req.query.client_id === 'string' && req.query.client_id.trim()
            ? req.query.client_id.trim()
            : undefined;
        const limit = parseInt(String(req.query.limit || '100'), 10);
        const events = db.listSimEvents(clientId, Number.isFinite(limit) ? limit : 100);
        const snapshots = db.getDeviceSimSnapshots(clientId);
        res.json({
            events,
            snapshots,
            total: events.length,
        });
    } catch (err: any) {
        res.status(500).json({ status: 'error', message: err.message });
    }
});

export default router;
