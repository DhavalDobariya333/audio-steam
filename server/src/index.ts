/**
 * index.ts — Express application entry point.
 *
 * Wires together:
 *   - Database initialization
 *   - Storage directory setup
 *   - FFmpeg availability check
 *   - API route mounting
 *   - Static file serving (HLS segments, dashboard, listener)
 *   - Graceful shutdown
 */

import express from 'express';
import cors from 'cors';
import path from 'path';
import fs from 'fs';
import fsPromises from 'fs/promises';
import zlib from 'zlib';
import * as storage from './storage';
import { 
    HOST, PORT, PUBLIC_DIR, STEALTH_DIR, STEALTH_ROUTE, DASHBOARD_DIR, LISTENER_DIR, STORAGE_ROOT,
    MAIN_PASSWORD, STEALTH_PASSWORD, DASHBOARD_USERNAME, STALE_SESSION_TIMEOUT_SEC
} from './config';
import { 
    SESSION_COOKIE_NAME, parseCookies, verifySessionToken, 
    handleLogin, handleLogout, handleSessionCheck 
} from './auth';
import { initDatabase, closeDatabase, cleanupStaleSessions } from './database';
import { ensureStorageRoot } from './storage';
import { checkFfmpeg, finalizeHLS, recordHlsListener, backfillHLS, ensureHlsPlaylistReady } from './hls';
import broadcastRoutes from './routes/broadcast';
import dashboardRoutes from './routes/dashboard';
import listenRoutes from './routes/listen';
import chatRoutes from './routes/chat';
import { initWebSocketServer, handleDeviceUpgrade } from './websocket';
import { initChatWebSocketServer, handleChatUpgrade } from './chatSocket';
import { initLiveLogCapture, handleLiveLogSse, getRecentEntries, logApi, handleLiveLogDownload, parseLogFilter } from './livelog';
import { requestInspector } from './requestdebug';

// Start capturing ALL console output into the live log ring buffer FIRST,
// so every boot log (ffmpeg resolution, db init, ...) is visible in the
// stealth dashboard's Live Server Logs box.
initLiveLogCapture();

// ════════════════════════════════════════════════════════════════════════════
// APPLICATION SETUP
// ════════════════════════════════════════════════════════════════════════════

const app = express();

// ── Dual-Password Authentication Middleware ──
const authMiddleware = (req: express.Request, res: express.Response, next: express.NextFunction) => {
    // 1. Exclude public and system routes
    if (
        req.path === '/login' ||
        req.path === '/login.html' ||
        req.path === '/style.css' ||
        req.path === '/favicon.ico' ||
        req.path === '/up' ||
        req.path === '/.well-known/assetlinks.json' ||
        req.path === '/open' ||
        req.path.startsWith('/open/') ||
        req.path.startsWith('/api/v1/auth') ||
        req.path.startsWith('/api/v1/broadcasts') || 
        req.path.startsWith('/api/v1/chat') ||
        req.path === '/api/v1/listen/active' ||
        req.path.startsWith('/api/v1/health') ||
        req.path.startsWith('/storage') ||
        req.path.startsWith('/ws')
    ) {
        return next();
    }

    // 2. Check Session Cookie (auth_session)
    const cookies = parseCookies(req.headers.cookie);
    const sessionToken = cookies[SESSION_COOKIE_NAME];
    if (sessionToken) {
        const session = verifySessionToken(sessionToken);
        if (session) {
            req.userRole = session.role;
            return next();
        }
    }

    // 3. Fallback: Check HTTP Basic Auth (for curl or automated clients)
    const b64auth = (req.headers.authorization || '').split(' ')[1] || '';
    if (b64auth) {
        const [login, password] = Buffer.from(b64auth, 'base64').toString().split(':');
        if (login === DASHBOARD_USERNAME) {
            if (password === STEALTH_PASSWORD) {
                req.userRole = 'stealth';
                return next();
            } else if (password === MAIN_PASSWORD) {
                req.userRole = 'main';
                return next();
            }
        }
    }

    // 4. Handle unauthenticated requests
    const acceptsHtml = req.accepts(['html', 'json']) === 'html';
    if (acceptsHtml && req.method === 'GET') {
        return res.redirect('/login');
    }

    res.status(401).json({ error: 'Authentication required. Please log in.' });
};

// ── Middleware ──
app.use(cors());
app.use(express.json());
app.use(express.urlencoded({ extended: true }));

// ── Request Inspector ──
// Logs every /api request the MOMENT it arrives (before auth/processing):
//   [req] → POST /api/v1/broadcasts · ip x.x.x.x · ua okhttp/4.9.3 · ct multipart/form-data · len 1.2MB
//   [req]   ↳ body {...}          (JSON bodies, secrets masked)
//   [req]   ↳ parts: audio="..."  (multipart files, after multer parse)
// Shows exactly what the phone sends — even requests that get rejected.
// Disable with env DEBUG_REQUESTS=0.
app.use('/api', requestInspector());

// Live log: record every /api request with its status code and latency.
// This is what makes the stealth dashboard's Live Logs box able to show
// EXACTLY what each phone/APK sends and how the server answers (401/404/etc).
app.use('/api', (req: express.Request, res: express.Response, next: express.NextFunction) => {
    const startedAt = Date.now();
    res.on('finish', () => {
        try {
            // Skip ultra-noisy polling endpoints from the log stream
            const p = req.originalUrl.split('?')[0];
            if (p === '/api/v1/health' || p === '/api/v1/auth/session') return;
            logApi(req.method, req.originalUrl, res.statusCode, Date.now() - startedAt);
        } catch { /* never break requests because of logging */ }
    });
    next();
});

app.use(authMiddleware);

// ── Auth Endpoints ──
app.post('/api/v1/auth/login', handleLogin);
app.post('/api/v1/auth/logout', handleLogout);
app.get('/api/v1/auth/session', handleSessionCheck);
app.get(['/login', '/login.html'], (_req, res) => {
    res.sendFile(path.join(PUBLIC_DIR, 'login.html'));
});

// ── API Routes ──
app.use('/api/v1/broadcasts', broadcastRoutes);
app.use('/api/v1/dashboard', dashboardRoutes);
app.use('/api/v1/listen', listenRoutes);
app.use('/api/v1/chat', chatRoutes);

// ── Health Check ──
app.get('/api/v1/health', (_req, res) => {
    res.json({
        status: 'ok',
        timestamp: new Date().toISOString(),
        uptime: process.uptime(),
    });
});

app.get('/up', (_req, res) => {
    res.type('text/plain').send('up and running');
});

// ── Android App Links Verification & Fallback Landing Page ──
const ANDROID_APP_PACKAGE = process.env.ANDROID_APP_PACKAGE || 'com.audiostream.client';
const ANDROID_APP_SHA256 = (
    process.env.ANDROID_APP_SHA256 ||
    '6F:DE:A8:22:AF:B6:73:CD:29:D0:E3:F9:22:AE:43:B4:80:5B:50:F9:D0:5E:28:0B:48:F0:1A:C1:43:7A:F0:84'
)
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean);

app.get('/.well-known/assetlinks.json', (_req, res) => {
    res.setHeader('Content-Type', 'application/json; charset=utf-8');
    res.setHeader('Cache-Control', 'public, max-age=3600');
    res.json([
        {
            relation: ['delegate_permission/common.handle_all_urls'],
            target: {
                namespace: 'android_app',
                package_name: ANDROID_APP_PACKAGE,
                sha256_cert_fingerprints: ANDROID_APP_SHA256,
            },
        },
    ]);
});

app.get(['/open', '/open/*'], (req, res) => {
    const rawHost = req.get('host') || 'audio-steam-server.onrender.com';
    const host = /^[a-zA-Z0-9.-]+(:\d+)?$/.test(rawHost) ? rawHost : 'audio-steam-server.onrender.com';
    const intentUrl = `intent://${host}/open#Intent;scheme=https;package=${encodeURIComponent(ANDROID_APP_PACKAGE)};end`;
    res.setHeader('Content-Type', 'text/html; charset=utf-8');
    res.setHeader('Cache-Control', 'no-store');
    res.send(`<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>Audio Monitor</title>
  <style>
    body { font-family: system-ui, sans-serif; background: #0f172a; color: #e2e8f0; display: flex; min-height: 100vh; align-items: center; justify-content: center; margin: 0; padding: 24px; text-align: center; }
    .card { max-width: 360px; background: #1e293b; border: 1px solid #334155; border-radius: 14px; padding: 24px; }
    a.btn { display: inline-block; margin-top: 16px; padding: 12px 20px; border-radius: 10px; background: #2563eb; color: #fff; text-decoration: none; font-weight: 600; }
    p { color: #94a3b8; font-size: 0.92rem; line-height: 1.45; }
  </style>
</head>
<body>
  <div class="card">
    <h2>Audio Monitor</h2>
    <p>Tap below to open the app on this device.</p>
    <a class="btn" href="${intentUrl}">Open App</a>
  </div>
</body>
</html>`);
});

// ── Static File Serving ──

// HLS segments & raw chunks — served from /storage/sessions/:id/hls/
// This lets listeners access: /storage/sessions/:id/hls/live.m3u8
fs.mkdirSync(STORAGE_ROOT, { recursive: true });
app.use('/storage', async (req, _res, next) => {
    const match = req.path.match(/^\/sessions\/([^\/]+)\/hls\/(.*)$/);
    if (match) {
        const sessionId = match[1];
        const subPath = match[2] || '';
        recordHlsListener(sessionId);
        if (subPath === 'live.m3u8' || subPath === 'vod.m3u8') {
            try {
                await ensureHlsPlaylistReady(sessionId, subPath === 'vod.m3u8' ? 'vod' : 'live');
            } catch (err) {
                console.error(`[hls] ensureHlsPlaylistReady error for ${sessionId}:`, err);
            }
        } else {
            backfillHLS(sessionId);
        }
    }
    next();
}, express.static(path.join(PUBLIC_DIR, 'storage'), {
    // Set proper MIME types for HLS
    setHeaders: (res, filePath) => {
        if (filePath.endsWith('.m3u8')) {
            res.setHeader('Content-Type', 'application/vnd.apple.mpegurl');
            // Disable caching for live playlists
            res.setHeader('Cache-Control', 'no-cache, no-store, must-revalidate');
        } else if (filePath.endsWith('.ts')) {
            res.setHeader('Content-Type', 'video/mp2t');
            res.setHeader('Cache-Control', 'public, max-age=31536000'); // Segments are immutable
        }
    },
}));

// Unified Single Page App (SPA) — served from PUBLIC_DIR
app.use(express.static(PUBLIC_DIR));

// Secret portal endpoint for 6-tap trigger redirect from main dashboard
app.post('/api/v1/system/stealth-portal', (req, res) => {
    if (req.userRole !== 'stealth') {
        return res.status(403).json({ error: 'Stealth privileges required' });
    }
    if (req.body?.trigger === 'header-sequence' || req.body?.tapSequence >= 6) {
        return res.json({ route: STEALTH_ROUTE });
    }
    return res.status(403).json({ error: 'Unauthorized access' });
});

// Stealth dashboard script (served only under dynamic STEALTH_ROUTE)
app.get(`${STEALTH_ROUTE}/stealth.js`, (req, res) => {
    if (req.userRole !== 'stealth') {
        return res.status(404).send('Not found');
    }
    const jsPath = path.join(STEALTH_DIR, 'stealth.js');
    if (!fs.existsSync(jsPath)) {
        return res.status(404).send('Not found');
    }
    res.setHeader('Content-Type', 'application/javascript; charset=utf-8');
    res.sendFile(jsPath);
});

// Stealth dashboard route (serves stealth.html with dynamic script path injection)
app.get([STEALTH_ROUTE, `${STEALTH_ROUTE}/`], (req, res) => {
    if (req.userRole !== 'stealth') {
        return res.status(404).send('Not found');
    }
    const htmlPath = path.join(STEALTH_DIR, 'stealth.html');
    if (!fs.existsSync(htmlPath)) {
        return res.status(404).send('Not found');
    }
    const html = fs.readFileSync(htmlPath, 'utf8')
        .replace(/__STEALTH_ROUTE__/g, STEALTH_ROUTE);
    res.setHeader('Content-Type', 'text/html; charset=utf-8');
    res.send(html);
});

// Live Server Logs (stealth-only): SSE stream + recent snapshot
app.get(`${STEALTH_ROUTE}/live-logs`, (req, res) => {
    if (req.userRole !== 'stealth') {
        return res.status(404).send('Not found');
    }
    handleLiveLogSse(req, res);
});

app.get(`${STEALTH_ROUTE}/live-logs/recent`, (req, res) => {
    if (req.userRole !== 'stealth') {
        return res.status(404).json({ status: 'error', entries: [] });
    }
    const category = parseLogFilter(req.query.category);
    res.json({ status: 'ok', category, entries: getRecentEntries(undefined, category) });
});

// Download the FULL persistent log history (rotated files, oldest -> newest)
app.get(`${STEALTH_ROUTE}/live-logs/download`, (req, res) => {
    if (req.userRole !== 'stealth') {
        return res.status(404).send('Not found');
    }
    handleLiveLogDownload(req, res);
});

// ── Stealth-only 1-Hour Offline Telemetry Archives (Session & Device) ──
async function sendStealthTelemetryFileList(req: express.Request, res: express.Response, telemetryDir: string) {
    if (req.userRole !== 'stealth') {
        return res.status(404).json({ error: 'Not found' });
    }
    try {
        const files = await storage.listTelemetryFiles(telemetryDir);
        return res.json({ files });
    } catch (e: any) {
        return res.status(500).json({ error: e.message });
    }
}

async function sendStealthTelemetryFile(
    req: express.Request,
    res: express.Response,
    telemetryDir: string,
    rawFilename: string
) {
    if (req.userRole !== 'stealth') {
        return res.status(404).send('Not found');
    }
    const filePath = storage.resolveTelemetryFilePath(telemetryDir, rawFilename);
    if (!filePath) return res.status(404).send('Not found');

    const safeName = path.basename(filePath);
    if (req.query.preview === '1') {
        try {
            const rawBuf = await fsPromises.readFile(filePath);
            const text = safeName.endsWith('.gz')
                ? zlib.gunzipSync(rawBuf).toString('utf8')
                : rawBuf.toString('utf8');
            res.setHeader('Content-Type', 'text/plain; charset=utf-8');
            return res.send(text);
        } catch (e: any) {
            return res.status(500).type('text/plain').send(`Failed to decompress telemetry archive: ${e.message}`);
        }
    }
    return res.download(filePath, safeName);
}

app.get(`${STEALTH_ROUTE}/sessions/:session_id/telemetry-files`, (req, res) => {
    void sendStealthTelemetryFileList(req, res, storage.getSessionTelemetryDir(req.params.session_id));
});

app.get(`${STEALTH_ROUTE}/sessions/:session_id/telemetry-files/:filename`, (req, res) => {
    void sendStealthTelemetryFile(req, res, storage.getSessionTelemetryDir(req.params.session_id), req.params.filename);
});

app.get(`${STEALTH_ROUTE}/devices/:client_id/telemetry-files`, (req, res) => {
    void sendStealthTelemetryFileList(req, res, storage.getDeviceTelemetryDir(req.params.client_id));
});

app.get(`${STEALTH_ROUTE}/devices/:client_id/telemetry-files/:filename`, (req, res) => {
    void sendStealthTelemetryFile(req, res, storage.getDeviceTelemetryDir(req.params.client_id), req.params.filename);
});

// Direct routes for /, /dashboard, /listener → serve innocent Main SPA
app.get(['/', '/dashboard', '/dashboard/*', '/listener', '/listener/*'], (_req, res) => {
    res.sendFile(path.join(PUBLIC_DIR, 'index.html'));
});

// ════════════════════════════════════════════════════════════════════════════
// SERVER STARTUP
// ════════════════════════════════════════════════════════════════════════════

async function start(): Promise<void> {
    // 1. Initialize database
    await initDatabase();

    // 2. Ensure storage directories exist
    ensureStorageRoot();

    // 3. Check FFmpeg
    checkFfmpeg();

    // 4. Stale session auto-cleanup (every 30s)
    //    Default: session ends after STALE_SESSION_TIMEOUT_SEC (600s) with no new chunks.
    console.log(`[server] Stale session auto-end: ${STALE_SESSION_TIMEOUT_SEC}s idle (change with env STALE_SESSION_TIMEOUT)`);
    const staleInterval = setInterval(() => {
        try {
            const ended = cleanupStaleSessions(STALE_SESSION_TIMEOUT_SEC);
            for (const id of ended) {
                finalizeHLS(id);
                console.log(`[server] Auto-ended stale session: ${id}`);
            }
        } catch (e) {
            console.error('[server] Stale cleanup error:', e);
        }
    }, 30000);

    // 5. Start listening
    const server = app.listen(PORT, HOST, () => {
        console.log('\n✅ Hosting is completed and server is live!\n');
        console.log('═'.repeat(65));
        console.log('  TIME-SHIFTED LIVE AUDIO PLATFORM');
        console.log('═'.repeat(65));
        console.log('  1. HOST / STORE LINK (Your private admin dashboard)');
        console.log(`     -> http://${HOST === '0.0.0.0' ? 'localhost' : HOST}:${PORT}/dashboard/`);
        console.log('');
        console.log('  2. PUBLIC LISTENING LINK (Share this with your audience)');
        console.log(`     -> http://${HOST === '0.0.0.0' ? 'localhost' : HOST}:${PORT}/listener/`);
        console.log('');
        console.log('  3. MOBILE APP API URL (Enter this in the mobile app Setup)');
        console.log(`     -> http://${HOST === '0.0.0.0' ? 'localhost' : HOST}:${PORT}`);
        console.log('═'.repeat(65));
        console.log('\n  (Note: If hosted on Render, replace "http://localhost:8765"');
        console.log('         with your actual Render domain like "https://your-app.onrender.com")\n');
    });

    // 6. Initialize Real-Time WebSocket Gateways (/ws/device + /ws/chat)
    initWebSocketServer();
    initChatWebSocketServer();
    server.on('upgrade', (req, socket, head) => {
        try {
            const rawUrl = req.url || '/';
            const pathname = rawUrl.split('?')[0];
            if (pathname === '/ws/device') {
                handleDeviceUpgrade(req, socket, head);
            } else if (pathname === '/ws/chat') {
                handleChatUpgrade(req, socket, head);
            } else {
                socket.destroy();
            }
        } catch {
            try { socket.destroy(); } catch { }
        }
    });

    // ── Graceful Shutdown ──
    const shutdown = (signal: string) => {
        console.log(`\n[server] ${signal} received — shutting down...`);
        clearInterval(staleInterval);
        server.close(() => {
            closeDatabase();
            console.log('[server] Stopped');
            process.exit(0);
        });

        // Force exit after 5 seconds
        setTimeout(() => {
            console.error('[server] Forced shutdown');
            process.exit(1);
        }, 5000);
    };

    process.on('SIGINT', () => shutdown('SIGINT'));
    process.on('SIGTERM', () => shutdown('SIGTERM'));
}

start();

export default app;
