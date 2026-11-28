/**
 * test-websocket-viewer-role.ts — Verify dashboard/monitor/viewer sockets do NOT
 * register as physical Android devices in activeDevices or SQLite device_commands,
 * while still receiving broadcastLiveEvent messages.
 */

import http from 'http';
import WebSocket from 'ws';
import Database from 'better-sqlite3';
import { DATABASE_PATH } from '../src/config';
import { initDatabase } from '../src/database';
import * as db from '../src/database';
import {
    initWebSocketServer,
    broadcastLiveEvent,
    isDeviceConnected,
    getConnectedDevices,
} from '../src/websocket';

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
                // ignore non-json
            }
        });
        ws.on('error', (err) => {
            if (!settled) {
                settled = true;
                reject(err);
            }
        });
        setTimeout(() => {
            if (!settled) {
                settled = true;
                reject(new Error(`Timeout waiting for connected event on ${url}`));
            }
        }, 5000);
    });
}

async function run() {
    console.log('\n=== WEBSOCKET VIEWER ROLE TEST SUITE ===\n');

    await initDatabase();

    // Snapshot & clean any pre-existing test rows so assertions are isolated
    const testIds = [
        'stealth_dashboard',
        'android_monitor',
        'telemetry_static_viewer',
        'custom_viewer_123',
        'Realme-TEST-DEVICE',
    ];
    const sqlite = new Database(DATABASE_PATH);
    for (const id of testIds) {
        sqlite.prepare('DELETE FROM device_commands WHERE client_id = ?').run(id);
    }

    const server = http.createServer((_req, res) => {
        res.statusCode = 200;
        res.end('ok');
    });
    const wss = initWebSocketServer(server);

    await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
    const addr = server.address() as any;
    const baseWs = `ws://127.0.0.1:${addr.port}/ws/device`;

    const sockets: WebSocket[] = [];

    try {
        const stealth = await connectWs(`${baseWs}?client_id=stealth_dashboard`);
        const monitor = await connectWs(`${baseWs}?client_id=android_monitor`);
        const viewer = await connectWs(`${baseWs}?client_id=telemetry_static_viewer`);
        const explicitRole = await connectWs(`${baseWs}?role=viewer&client_id=custom_viewer_123`);
        const device = await connectWs(`${baseWs}?client_id=Realme-TEST-DEVICE`);
        sockets.push(stealth.ws, monitor.ws, viewer.ws, explicitRole.ws, device.ws);

        // Give register handlers a brief tick
        await new Promise((r) => setTimeout(r, 100));

        assert(!isDeviceConnected('stealth_dashboard'), 'stealth_dashboard is NOT registered as active device');
        assert(!isDeviceConnected('android_monitor'), 'android_monitor is NOT registered as active device');
        assert(!isDeviceConnected('telemetry_static_viewer'), 'telemetry_static_viewer is NOT registered as active device');
        assert(!isDeviceConnected('custom_viewer_123'), 'role=viewer socket is NOT registered as active device');

        assert(!db.getDeviceCommand('stealth_dashboard'), 'stealth_dashboard is NOT inserted into device_commands');
        assert(!db.getDeviceCommand('android_monitor'), 'android_monitor is NOT inserted into device_commands');
        assert(!db.getDeviceCommand('telemetry_static_viewer'), 'telemetry_static_viewer is NOT inserted into device_commands');
        assert(!db.getDeviceCommand('custom_viewer_123'), 'custom_viewer_123 is NOT inserted into device_commands');

        assert(isDeviceConnected('Realme-TEST-DEVICE'), 'real device Realme-TEST-DEVICE IS registered as active device');
        assert(
            getConnectedDevices().includes('Realme-TEST-DEVICE') &&
                !getConnectedDevices().includes('stealth_dashboard'),
            'getConnectedDevices includes real device and excludes viewer sockets'
        );

        // Verify viewer sockets still receive live broadcasts
        broadcastLiveEvent({ type: 'live_telemetry', clientId: 'Realme-TEST-DEVICE', battery: 88 });
        await new Promise((r) => setTimeout(r, 100));

        assert(
            stealth.messages.some((m) => m.type === 'live_telemetry' && m.battery === 88),
            'stealth_dashboard still receives live_telemetry broadcasts'
        );
        assert(
            explicitRole.messages.some((m) => m.type === 'live_telemetry' && m.battery === 88),
            'role=viewer socket still receives live_telemetry broadcasts'
        );

        // Even if a viewer sends a register message, it must stay unregistered as a device
        explicitRole.ws.send(JSON.stringify({ type: 'register', client_id: 'custom_viewer_123' }));
        await new Promise((r) => setTimeout(r, 100));
        assert(!isDeviceConnected('custom_viewer_123'), 'viewer sending register stays excluded from activeDevices');

        // Closing viewer socket must not write offline row to device_commands
        stealth.ws.close();
        await new Promise((r) => setTimeout(r, 100));
        assert(!db.getDeviceCommand('stealth_dashboard'), 'closing viewer socket does NOT insert offline row');
    } finally {
        for (const ws of sockets) {
            try { ws.close(); } catch {}
        }
        await new Promise<void>((resolve) => wss.close(() => resolve()));
        await new Promise<void>((resolve) => server.close(() => resolve()));
        for (const id of testIds) {
            sqlite.prepare('DELETE FROM device_commands WHERE client_id = ?').run(id);
        }
        sqlite.close();
    }

    console.log(`\nResults: ${passed} PASSED, ${failed} FAILED\n`);
    if (failed > 0) process.exit(1);
}

run().catch((err) => {
    console.error('Test error:', err);
    process.exit(1);
});
