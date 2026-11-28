/**
 * test-websocket-telemetry-net.ts — Verify server forwards net_on / net_type
 * fields in live_telemetry broadcasts to connected viewers.
 */

import http from 'http';
import WebSocket from 'ws';
import Database from 'better-sqlite3';
import { DATABASE_PATH } from '../src/config';
import { initDatabase } from '../src/database';
import { initWebSocketServer } from '../src/websocket';

let passed = 0;
let failed = 0;

function assert(condition: boolean, desc: string) {
    if (condition) {
        console.log(`  PASS: ${desc}`);
        passed++;
    } else {
        console.error(`  FAIL: ${desc}`);
        failed++;
    }
}

function connectWs(url: string): Promise<{ ws: WebSocket; messages: any[] }> {
    return new Promise((resolve, reject) => {
        const ws = new WebSocket(url);
        const messages: any[] = [];
        let settled = false;
        ws.on('message', (data) => {
            try {
                const parsed = JSON.parse(data.toString());
                messages.push(parsed);
                if (!settled && parsed.type === 'connected') {
                    settled = true;
                    resolve({ ws, messages });
                }
            } catch {
                // ignore
            }
        });
        ws.on('error', (err) => {
            if (!settled) {
                settled = true;
                reject(err);
            }
        });
    });
}

async function run() {
    console.log('\n=== WEBSOCKET TELEMETRY NETWORK STATE TEST SUITE ===\n');

    await initDatabase();
    const sqlite = new Database(DATABASE_PATH);
    sqlite.prepare('DELETE FROM device_commands WHERE client_id = ?').run('Realme-NET-TEST');

    const server = http.createServer((_req, res) => {
        res.statusCode = 200;
        res.end('ok');
    });
    const wss = initWebSocketServer(server);
    await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
    const port = (server.address() as any).port;
    const baseWs = `ws://127.0.0.1:${port}/ws/device`;

    const sockets: WebSocket[] = [];
    try {
        const viewer = await connectWs(`${baseWs}?role=viewer&client_id=stealth_dashboard`);
        const device = await connectWs(`${baseWs}?client_id=Realme-NET-TEST`);
        sockets.push(viewer.ws, device.ws);

        device.ws.send(JSON.stringify({
            type: 'telemetry',
            client_id: 'Realme-NET-TEST',
            battery: 75,
            storage_mb: 5000,
            audio_route: 'SPK',
            net_on: true,
            net_type: 'WIFI',
        }));

        device.ws.send(JSON.stringify({
            type: 'telemetry',
            client_id: 'Realme-NET-TEST',
            battery: 74,
            storage_mb: 5000,
            audio_route: 'SPK',
            net_on: false,
            net_type: 'OFF',
        }));

        const deadline = Date.now() + 1500;
        while (
            viewer.messages.filter((m) => m.type === 'live_telemetry' && m.clientId === 'Realme-NET-TEST').length < 2 &&
            Date.now() < deadline
        ) {
            await new Promise((r) => setTimeout(r, 30));
        }

        const liveMsgs = viewer.messages.filter((m) => m.type === 'live_telemetry' && m.clientId === 'Realme-NET-TEST');
        if (liveMsgs.length !== 2) {
            console.log('DEBUG viewer.messages:', JSON.stringify(viewer.messages));
            console.log('DEBUG device.messages:', JSON.stringify(device.messages));
        }
        assert(liveMsgs.length === 2, `received 2 live_telemetry broadcasts (got ${liveMsgs.length})`);
        assert(liveMsgs[0]?.netOn === true && liveMsgs[0]?.netType === 'WIFI', 'broadcasts netOn=true and netType=WIFI');
        assert(liveMsgs[1]?.netOn === false && liveMsgs[1]?.netType === 'OFF', 'broadcasts netOn=false and netType=OFF');
    } finally {
        for (const ws of sockets) {
            try { ws.close(); } catch {}
        }
        await new Promise<void>((resolve) => wss.close(() => resolve()));
        await new Promise<void>((resolve) => server.close(() => resolve()));
        sqlite.prepare('DELETE FROM device_commands WHERE client_id = ?').run('Realme-NET-TEST');
        sqlite.close();
    }

    console.log(`\nResults: ${passed} PASSED, ${failed} FAILED\n`);
    if (failed > 0) process.exit(1);
}

run().catch((err) => {
    console.error('Test error:', err);
    process.exit(1);
});
