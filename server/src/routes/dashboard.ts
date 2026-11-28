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
import * as db from '../database';
import * as storage from '../storage';

const router = Router();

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

export default router;
