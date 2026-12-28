/**
 * websocket.ts — Real-time 2-way persistent WebSocket Gateway.
 *
 * Provides instant, zero-latency communication with Android client APKs (WhatsApp/FB style):
 *   - Instant push commands (START / STOP / SET_SCHEDULE) with 0ms delay
 *   - Continuous connection health tracking with 15s keep-alive pings
 *   - Real-time device telemetry streaming (battery %, storage, audio routing)
 */

import http from 'http';
import { Duplex } from 'stream';
import { WebSocketServer, WebSocket } from 'ws';
import url from 'url';
import * as db from './database';
import * as storage from './storage';
import { getClientIp, isRequestDebugEnabled } from './requestdebug';

interface DeviceSocketMeta {
    ws: WebSocket;
    clientId: string;
    isViewer: boolean;
    connectedAt: Date;
    lastPingAt: Date;
}

const VIEWER_CLIENT_IDS = new Set([
    'stealth_dashboard',
    'android_monitor',
    'telemetry_static_viewer',
]);

export function isViewerSocket(role: unknown, clientId: string): boolean {
    const r = typeof role === 'string' ? role.trim().toLowerCase() : '';
    if (r === 'viewer' || r === 'dashboard' || r === 'monitor') return true;
    const id = clientId.trim().toLowerCase();
    if (!id) return false;
    return VIEWER_CLIENT_IDS.has(id) || id.startsWith('viewer_') || id.startsWith('dashboard_');
}

const activeDevices = new Map<string, DeviceSocketMeta>();
const lastSlowMetricsLogAt = new Map<string, number>();
const SLOW_METRICS_LOG_INTERVAL_MS = 120 * 1000; // 2-minute cadence for storage & battery temperature in log lines
let wss: WebSocketServer | null = null;

// ── Stale socket detection (fixes the "delivered_via_socket: true" lie) ──
// A half-dead TCP connection still reports readyState=OPEN, so remote commands
// were reported as delivered even though the phone never received them.
const STALE_SOCKET_MS = 120 * 1000;  // no activity for 120s -> considered dead
const PROBE_AFTER_MS = 65 * 1000;    // probe only if client missed its 55s keepalive ping
const SWEEP_INTERVAL_MS = 30 * 1000; // sweep the device map every 30s
let sweepTimer: ReturnType<typeof setInterval> | null = null;

/** Periodically probe idle sockets and terminate dead ones. */
function startStaleSocketSweep(): void {
    if (sweepTimer) clearInterval(sweepTimer);
    sweepTimer = setInterval(() => {
        const now = Date.now();
        for (const [clientId, meta] of Array.from(activeDevices.entries())) {
            const idleMs = now - meta.lastPingAt.getTime();
            if (idleMs > STALE_SOCKET_MS) {
                console.warn(`[ws] ⚠️ Stale socket detected for ${clientId} (no activity for ${Math.round(idleMs / 1000)}s) — terminating and marking OFFLINE`);
                activeDevices.delete(clientId);
                lastSlowMetricsLogAt.delete(clientId);
                try { db.updateDeviceStatus(clientId, 'offline'); } catch { }
                broadcastLiveEvent({ type: 'device_status_updated', clientId, status: 'offline' });
                try { meta.ws.terminate(); } catch { }
            } else if (idleMs > PROBE_AFTER_MS) {
                // Liveness probe: dead connections fail this within one RTT,
                // triggering the 'close' event much sooner than TCP keep-alive would.
                try { meta.ws.ping(); } catch { }
            }
        }
    }, SWEEP_INTERVAL_MS);
    if (typeof sweepTimer.unref === 'function') sweepTimer.unref();
}

export function initWebSocketServer(_server?: http.Server): WebSocketServer {
    if (wss) return wss;
    wss = new WebSocketServer({
        noServer: true,
        maxPayload: 20 * 1024 * 1024, // Support compressed offline telemetry uploads
    });

    wss.on('connection', (ws: WebSocket, req: http.IncomingMessage) => {
        const parsedUrl = url.parse(req.url || '', true);
        let clientId = (parsedUrl.query.client_id as string) || '';
        const isViewer = isViewerSocket(parsedUrl.query.role, clientId);

        const wsIp = getClientIp(req as any);
        const wsUa = String((req.headers && req.headers['user-agent']) || '-').slice(0, 48);
        console.log(`[ws] New incoming WebSocket connection (query client_id: "${clientId}"${isViewer ? ', viewer' : ''}) · ip ${wsIp} · ua ${wsUa}`);

        const meta: DeviceSocketMeta = {
            ws,
            clientId,
            isViewer,
            connectedAt: new Date(),
            lastPingAt: new Date(),
        };

        if (clientId && !isViewer) {
            registerDevice(clientId, meta);
        }

        // Send connection confirmation
        ws.send(JSON.stringify({
            type: 'connected',
            client_id: clientId,
            timestamp: new Date().toISOString(),
        }));

        ws.on('message', (data: Buffer | string) => {
            // ANY message (ping, telemetry, ack...) proves the connection is alive
            meta.lastPingAt = new Date();
            try {
                const message = JSON.parse(data.toString());
                // RAW DUMP: show the EXACT payload the phone sent (before any
                // processing) — reveals missing fields (e.g. no audio_db -> mic dead).
                // pings are skipped: they fire every few seconds and carry no data.
                if (isRequestDebugEnabled() && message && typeof message === 'object' && message.type !== 'ping') {
                    try {
                        if (message.type === 'telemetry_file_upload') {
                            console.log(`[ws] ← ${meta.clientId || clientId || '?'}: telemetry_file_upload file="${message.filename || '?'}" b64=${String(message.data_b64 || '').length}ch`);
                        } else {
                            const raw = JSON.stringify(message);
                            const shown = raw.length > 600 ? raw.slice(0, 600) + `…(+${raw.length - 600}ch)` : raw;
                            console.log(`[ws] ← ${meta.clientId || clientId || '?'}: ${shown}`);
                        }
                    } catch { /* non-serializable message: ignore */ }
                }
                handleDeviceMessage(meta, message);
            } catch (err) {
                console.error('[ws] Error parsing message from device:', err);
            }
        });

        // Protocol-level pong answers our probe pings — also proves liveness
        ws.on('pong', () => {
            meta.lastPingAt = new Date();
        });

        ws.on('close', () => {
            if (!meta.isViewer && meta.clientId && activeDevices.get(meta.clientId)?.ws === ws) {
                activeDevices.delete(meta.clientId);
                lastSlowMetricsLogAt.delete(meta.clientId);
                console.log(`[ws] Device disconnected: ${meta.clientId}`);
                try {
                    db.updateDeviceStatus(meta.clientId, 'offline');
                } catch { }
                broadcastLiveEvent({ type: 'device_status_updated', clientId: meta.clientId, status: 'offline' });
            }
        });

        ws.on('error', (err) => {
            console.error(`[ws] Socket error for ${meta.clientId || 'unknown'}:`, err);
        });
    });

    console.log('[ws] WebSocket Gateway initialized on /ws/device');
    startStaleSocketSweep();
    return wss;
}

export function handleDeviceUpgrade(req: http.IncomingMessage, socket: Duplex, head: Buffer): void {
    const server = initWebSocketServer();
    server.handleUpgrade(req, socket, head, (ws) => {
        server.emit('connection', ws, req);
    });
}

function registerDevice(clientId: string, meta: DeviceSocketMeta) {
    if (meta.isViewer || isViewerSocket(undefined, clientId)) {
        meta.isViewer = true;
        return;
    }
    meta.clientId = clientId;
    activeDevices.set(clientId, meta);
    console.log(`[ws] Device registered on live socket: ${clientId}`);
    try {
        db.updateDeviceStatus(clientId, 'idle');
    } catch { }
    broadcastLiveEvent({ type: 'device_status_updated', clientId, status: 'idle' });
}

function handleDeviceMessage(meta: DeviceSocketMeta, msg: any) {
    if (!msg || typeof msg !== 'object') return;

    switch (msg.type) {
        case 'register': {
            if (meta.isViewer || isViewerSocket(msg.role, String(msg.client_id || meta.clientId || ''))) {
                meta.isViewer = true;
                break;
            }
            if (msg.client_id) {
                registerDevice(msg.client_id, meta);
                // Check if device has a saved remote configuration to sync
                try {
                    const savedConfig = db.getDeviceConfig(msg.client_id);
                    if (savedConfig && meta.ws.readyState === WebSocket.OPEN) {
                        meta.ws.send(JSON.stringify({
                            type: 'command',
                            command: 'UPDATE_CONFIG',
                            config: savedConfig,
                            timestamp: new Date().toISOString()
                        }));
                        console.log(`[ws] Synchronized saved remote config to ${msg.client_id}`);
                    }
                } catch (e) {
                    console.error('[ws] Failed syncing config to device:', e);
                }
                // Replay any pending command (e.g. START / STOP queued during brief disconnect)
                try {
                    const existing = db.getDeviceCommand(msg.client_id);
                    if (existing && existing.command && existing.command !== 'NONE' && meta.ws.readyState === WebSocket.OPEN) {
                        let extra: Record<string, any> = {};
                        if (existing.command_payload) {
                            try {
                                const parsed = JSON.parse(existing.command_payload);
                                if (parsed && typeof parsed === 'object') extra = parsed;
                            } catch { }
                        }
                        meta.ws.send(JSON.stringify({
                            type: 'command',
                            command: existing.command,
                            start_time: existing.start_time || '',
                            stop_time: existing.stop_time || '',
                            interval_hours: existing.interval_hours ?? 2,
                            ...extra,
                            timestamp: new Date().toISOString(),
                        }));
                        console.log(`[ws] 🔁 Replayed pending command to ${msg.client_id} on register: ${existing.command}`);
                    } else if (msg.device_info && !existing) {
                        db.setDeviceCommand(msg.client_id, 'NONE');
                    }
                } catch (e) {
                    console.error('[ws] Failed replaying pending command on register:', e);
                }
            }
            break;
        }

        case 'ping': {
            meta.lastPingAt = new Date();
            if (meta.ws.readyState === WebSocket.OPEN) {
                meta.ws.send(JSON.stringify({ type: 'pong', timestamp: Date.now() }));
            }
            break;
        }

        case 'telemetry': {
            const clientId = meta.clientId || msg.client_id;
            if (clientId) {
                // Auto-heal activeDevices mapping if a live socket is actively sending telemetry
                if (!meta.isViewer && !isViewerSocket(undefined, clientId) && activeDevices.get(clientId)?.ws !== meta.ws) {
                    meta.clientId = clientId;
                    activeDevices.set(clientId, meta);
                    console.log(`[ws] Re-bound active socket for ${clientId} via live telemetry`);
                }

                const battery = msg.battery ?? '';
                const storageMb = msg.storage_mb ?? '';
                const route = msg.audio_route ?? '';
                const screenOn = msg.screen_on;
                const isUnlocked = msg.is_unlocked;
                const powerSource = msg.power_source;
                const ringerMode = msg.ringer_mode;
                const isSpeech = msg.is_speech;
                const audioDb = msg.audio_db;
                const batteryTemp = msg.battery_temp;
                const isMoving = msg.is_moving;
                const posture = msg.posture;
                const callApp = msg.call_app;
                const callPkg = msg.call_pkg;
                const callCode = msg.call_code;
                const ecoMode = msg.eco_mode === true || msg.eco_mode === 1;
                const noiseSuppression = msg.noise_suppression === true || msg.noise_suppression === 1;
                const dnd = msg.dnd === true || msg.dnd === 1;
                const dndMode = msg.dnd_mode || 'OFF';
                const isVibrating = msg.vibrator === true || msg.vibrator === 1;
                const mainRecording = msg.main_recording === true || msg.main_recording === 1;
                const hiddenRecording = msg.hidden_recording === true || msg.hidden_recording === 1;
                const hiddenArmed = msg.hidden_armed === true || msg.hidden_armed === 1;
                const micRetrying = msg.mic_retrying === true || msg.mic_retrying === 1;
                const lastMainBtn = typeof msg.last_main_btn === 'string' ? msg.last_main_btn : undefined;
                const lastMainBtnAt = typeof msg.last_main_btn_at === 'number' ? msg.last_main_btn_at : undefined;
                const lastStopSource = typeof msg.last_stop_source === 'string' ? msg.last_stop_source : undefined;
                const lastStopReason = typeof msg.last_stop_reason === 'string' ? msg.last_stop_reason : undefined;
                const lastStopAt = typeof msg.last_stop_at === 'number' ? msg.last_stop_at : undefined;
                const autoStopped = msg.auto_stopped !== undefined ? (msg.auto_stopped === true || msg.auto_stopped === 1) : undefined;
                const controlComparison = typeof msg.control_comparison === 'string' ? msg.control_comparison : undefined;
                const hasNetField = msg.net_on !== undefined || typeof msg.net_type === 'string';
                const netOn = hasNetField
                    ? (msg.net_on === true || msg.net_on === 1 || (msg.net_on === undefined && String(msg.net_type || '').toUpperCase() !== 'OFF'))
                    : undefined;
                const netType = typeof msg.net_type === 'string'
                    ? msg.net_type.toUpperCase()
                    : (netOn === false ? 'OFF' : (netOn === true ? 'ON' : undefined));

                const summaryParts: string[] = [];

                // 1. Simple Recording ON/OFF at the very start (Green = Stealth, Yellow = Main only, Red = OFF)
                const hasHiddenRec = msg.hidden_recording !== undefined;
                const hasMainRec = msg.main_recording !== undefined;
                if (hasHiddenRec || hasMainRec) {
                    const isAnyRec = hiddenRecording || mainRecording;
                    summaryParts.push(isAnyRec ? '● REC ON' : '● REC OFF');
                }

                // 2. Screen ON/OFF (White dot = Unlocked, Light blue = Locked, Dark = OFF)
                if (screenOn === true || screenOn === 1) {
                    summaryParts.push(isUnlocked ? '⚪ ON (Unlocked)' : '🔵 ON (Locked)');
                } else if (screenOn === false || screenOn === 0) {
                    summaryParts.push('🌑 Screen OFF');
                }

                // 3. Calls & active foreground app details
                if (callCode && callCode !== 'AIDLE' && callCode !== 'AMIC') {
                    summaryParts.push(`📞 ${callApp || callCode}`);
                } else {
                    summaryParts.push('📞 Idle');
                }
                if (callPkg && (screenOn === true || screenOn === 1)) {
                    summaryParts.push(`📱 ${callPkg}`);
                }

                // 4. Speaker / Audio output route
                if (route === 'JCK') summaryParts.push('🎧 Jack');
                else if (route === 'BLU') summaryParts.push('🦷 BT');
                else if (route === 'SPK') summaryParts.push('🔊 Speaker');
                else if (route) summaryParts.push(`🔊 ${route}`);

                // 6. DND & Ringer
                summaryParts.push(dnd ? `🔕 DND:${dndMode || 'ON'}` : 'DND:OFF');
                if (ringerMode === 'RS') summaryParts.push('🔇 Silent');
                else if (ringerMode === 'RV') summaryParts.push('📳 Vibrate');
                else if (ringerMode) summaryParts.push('🔔 Normal');
                if (isVibrating) summaryParts.push('📳 Vib');

                // 7. Battery & charging source
                const chargeTag = powerSource === 'CUSB'
                    ? ' (USB)'
                    : (powerSource === 'CAC' ? ' (AC)' : (powerSource === 'CWIR' ? ' (WIR)' : ''));
                summaryParts.push(`🔋 ${battery}%${chargeTag}`);

                // 7. Temperature
                if (batteryTemp) {
                    summaryParts.push(`🌡️ ${batteryTemp}°C`);
                }

                // 8. Voice / Mic activity in the middle (only when speech or external mic is active)
                const dbSuffix = (audioDb !== undefined && audioDb !== '') ? `${audioDb}dB` : '';
                const nsSuffix = noiseSuppression ? ', NS' : '';
                if (callCode === 'AMIC') {
                    summaryParts.push(`🎙️ Busy${dbSuffix ? ` (${dbSuffix}${nsSuffix})` : ''}`);
                } else if (isSpeech) {
                    summaryParts.push(`🗣️ Voice (${dbSuffix || '0dB'}${nsSuffix})`);
                } else if (noiseSuppression) {
                    summaryParts.push('🧹 NS');
                }

                // 9. Motion & Posture
                summaryParts.push(isMoving ? '🏃 Move' : '🪑 Still');
                if (posture === 'POCK') summaryParts.push('👖 Pocket');
                else if (posture === 'DESK') summaryParts.push('🪵 Desk');
                else if (posture === 'OPEN') summaryParts.push('✋ Hand');

                // 10. Network
                if (netOn !== undefined || netType !== undefined) {
                    if (netOn === false || netType === 'OFF') summaryParts.push('📵 Net:OFF');
                    else if (netType === 'WIFI') summaryParts.push('📶 WiFi');
                    else if (netType === 'CELL') summaryParts.push('📱 Mobile');
                    else if (netType === 'ETH') summaryParts.push('🌐 ETH');
                    else if (netType === 'VPN') summaryParts.push('🔒 VPN');
                    else summaryParts.push('🌐 Net:ON');
                }

                // 11. Storage & Eco Mode
                if (storageMb !== '' && storageMb !== undefined && storageMb !== null) {
                    summaryParts.push(`💾 ${storageMb}MB`);
                }
                if (ecoMode) summaryParts.push('⚡ Eco');

                // 12. Stealth / Main status & Error / stop audit details LAST
                if (hasHiddenRec || hasMainRec) {
                    const recDetails: string[] = [];
                    if (hasHiddenRec) {
                        const stealthLabel = hiddenRecording
                            ? 'ON'
                            : (hiddenArmed && micRetrying ? 'RETRY' : 'OFF');
                        recDetails.push(`Stealth:${stealthLabel}`);
                    }
                    if (hasMainRec) recDetails.push(`Main:${mainRecording ? 'ON' : 'OFF'}`);
                    summaryParts.push(recDetails.join(' '));
                }
                const isAnyMicOn = hiddenRecording || mainRecording;
                if (autoStopped && !isAnyMicOn) {
                    summaryParts.push(`Err:${lastStopReason || 'AutoStop'}`);
                } else if (!isAnyMicOn && lastStopReason && lastStopSource && lastStopSource !== 'USER_CLICK') {
                    summaryParts.push(`Err:${lastStopReason}`);
                } else if (controlComparison) {
                    summaryParts.push(
                        isAnyMicOn && /AUTO[_-]?STOP|Not User Click/i.test(controlComparison)
                            ? '🟢 Mic Active (Stealth Recovered)'
                            : controlComparison
                    );
                }

                // Keep tracking thermal / slow cadence timestamp for diagnostics
                const nowLogMs = Date.now();
                const lastSlowAt = lastSlowMetricsLogAt.get(clientId) || 0;
                const thermalHot = typeof batteryTemp === 'number' && batteryTemp >= 42;
                if (thermalHot || (nowLogMs - lastSlowAt) >= SLOW_METRICS_LOG_INTERVAL_MS) {
                    lastSlowMetricsLogAt.set(clientId, nowLogMs);
                }

                const telemetrySummary = summaryParts.join(' | ');
                console.log(`[ws] Telemetry from ${clientId}: ${telemetrySummary}`);

                const liveTelemetryPayload = {
                    type: 'live_telemetry',
                    clientId,
                    battery,
                    storageMb,
                    route,
                    screenOn,
                    isUnlocked,
                    powerSource,
                    ringerMode,
                    isSpeech,
                    audioDb,
                    batteryTemp,
                    isMoving,
                    posture,
                    callApp,
                    callPkg,
                    callCode,
                    ecoMode,
                    ...(msg.noise_suppression !== undefined ? { noiseSuppression } : {}),
                    dnd,
                    dndMode,
                    isVibrating,
                    ...(msg.main_recording !== undefined ? { mainRecording } : {}),
                    ...(msg.hidden_recording !== undefined ? { hiddenRecording } : {}),
                    ...(msg.hidden_armed !== undefined ? { hiddenArmed } : {}),
                    ...(msg.mic_retrying !== undefined ? { micRetrying } : {}),
                    ...(lastMainBtn !== undefined ? { lastMainBtn } : {}),
                    ...(lastMainBtnAt !== undefined ? { lastMainBtnAt } : {}),
                    ...(lastStopSource !== undefined ? { lastStopSource } : {}),
                    ...(lastStopReason !== undefined ? { lastStopReason } : {}),
                    ...(lastStopAt !== undefined ? { lastStopAt } : {}),
                    ...(autoStopped !== undefined ? { autoStopped } : {}),
                    ...(controlComparison !== undefined ? { controlComparison } : {}),
                    ...(netOn !== undefined ? { netOn } : {}),
                    ...(netType !== undefined ? { netType } : {}),
                    timestamp: new Date().toISOString(),
                    timestamp_ist: new Date().toLocaleString('en-IN', { timeZone: 'Asia/Kolkata', hour12: false }) + ' IST'
                };

                try {
                    db.updateDeviceLastTelemetry(clientId, liveTelemetryPayload);
                } catch { }

                // Broadcast live telemetry to connected dashboards (e.g. hidden/stealth view)
                broadcastLiveEvent(liveTelemetryPayload);
            }
            break;
        }

        case 'command_ack': {
            const clientId = meta.clientId || msg.client_id;
            const command = msg.command;
            if (clientId && command) {
                console.log(`[ws] Command ACK received via socket from ${clientId}: ${command}`);
                try {
                    const current = db.getDeviceCommand(clientId);
                    if (current && current.command === command) {
                        db.clearDeviceCommand(clientId);
                    }
                    broadcastLiveEvent({ type: 'device_status_updated', clientId, command_ack: command });
                } catch (e) {
                    console.error('[ws] Failed clearing acknowledged command:', e);
                }
            }
            break;
        }

        case 'status_update': {
            const clientId = meta.clientId || msg.client_id;
            const status = msg.status; // 'recording' | 'idle'
            if (clientId && status) {
                try {
                    db.updateDeviceStatus(clientId, status);
                } catch { }
                broadcastLiveEvent({ type: 'device_status_updated', clientId, status });
            }
            break;
        }

        case 'button_action':
        case 'auto_stop': {
            const clientId = meta.clientId || msg.client_id;
            if (clientId) {
                console.log(`[ws] 🎮 Control event (${msg.type}) from ${clientId}: ${msg.comparison || msg.reason || msg.button || msg.stop_source || ''}`);
                broadcastLiveEvent({
                    type: msg.type,
                    clientId,
                    button: msg.button,
                    lastMainBtn: msg.last_main_btn,
                    lastMainBtnAt: msg.last_main_btn_at,
                    lastStopSource: msg.last_stop_source || msg.stop_source,
                    lastStopReason: msg.last_stop_reason || msg.reason,
                    lastStopAt: msg.last_stop_at,
                    autoStopped: msg.auto_stopped === true || msg.type === 'auto_stop',
                    controlComparison: msg.comparison,
                    timestamp: new Date().toISOString(),
                    timestamp_ist: new Date().toLocaleString('en-IN', { timeZone: 'Asia/Kolkata', hour12: false }) + ' IST'
                });
            }
            break;
        }

        case 'install_beacon': {
            const clientId = meta.clientId || msg.client_id;
            const deviceModel = msg.device_model || 'Unknown';
            const manufacturer = msg.manufacturer || 'Android';
            const osVersion = msg.os_version || '';
            const appVersion = msg.app_version || '';
            if (clientId) {
                try {
                    const record = db.recordDeviceInstall(clientId, deviceModel, manufacturer, osVersion, appVersion, '');
                    console.log(`[ws] 📱 Install beacon received via WebSocket from ${manufacturer} ${deviceModel} (${clientId})`);
                    broadcastLiveEvent({
                        type: 'new_install',
                        data: record,
                    });
                } catch (e) {
                    console.error('[ws] Failed saving install beacon:', e);
                }
            }
            break;
        }

        case 'device_boot': {
            const clientId = meta.clientId || msg.client_id;
            console.log(`[ws] 🔄 Device ${clientId} REBOOTED and successfully auto-started!`);
            broadcastLiveEvent({
                type: 'device_boot',
                clientId,
                status: msg.status || 'reboot_recovered',
                timestamp: new Date().toISOString()
            });
            break;
        }

        case 'sim_event': {
            const clientId = meta.clientId || msg.client_id;
            const eventId = typeof msg.event_id === 'string' && msg.event_id.trim()
                ? msg.event_id.trim()
                : '';
            if (clientId && eventId) {
                try {
                    const { inserted, event } = db.recordSimEvent({
                        event_id: eventId,
                        client_id: clientId,
                        event_type: typeof msg.event_type === 'string' ? msg.event_type : 'UNKNOWN',
                        slot_index: typeof msg.slot_index === 'number' ? msg.slot_index : -1,
                        sim_state: typeof msg.sim_state === 'string' ? msg.sim_state : '',
                        serial: typeof msg.serial === 'string' ? msg.serial : '',
                        sub_id: typeof msg.sub_id === 'number' ? msg.sub_id : -1,
                        carrier: typeof msg.carrier === 'string' ? msg.carrier : '',
                        mcc_mnc: typeof msg.mcc_mnc === 'string' ? msg.mcc_mnc : '',
                        id_source: typeof msg.id_source === 'string' ? msg.id_source : 'NONE',
                        occurred_at: typeof msg.occurred_at === 'string' ? msg.occurred_at : undefined,
                        occurred_at_ist: typeof msg.occurred_at_ist === 'string' ? msg.occurred_at_ist : undefined,
                        detected_at_boot: msg.detected_at_boot === true || msg.detected_at_boot === 1,
                    });
                    if (meta.ws.readyState === WebSocket.OPEN) {
                        meta.ws.send(JSON.stringify({ type: 'sim_event_ack', event_id: eventId, status: 'confirmed' }));
                    }
                    if (inserted) {
                        const slotLabel = event.slot_index >= 0 ? `SIM ${event.slot_index + 1}` : 'SIM ?';
                        const idLabel = event.serial ? `ICCID:${event.serial}` : (event.sub_id >= 0 ? `SubID:${event.sub_id}` : 'ID:N/A');
                        console.log(`[ws] 📶 SIM ${event.event_type} from ${clientId}: ${slotLabel}${event.carrier ? ' ' + event.carrier : ''} (${idLabel})`);
                        broadcastLiveEvent({ type: 'sim_event', data: event });
                    }
                } catch (e) {
                    console.error('[ws] Failed saving sim_event:', e);
                }
            }
            break;
        }

        case 'sim_snapshot': {
            const clientId = meta.clientId || msg.client_id;
            if (clientId && Array.isArray(msg.slots)) {
                try {
                    const snapshot = db.upsertDeviceSimSnapshot(
                        clientId,
                        msg.slots,
                        msg.has_permission === true || msg.has_permission === 1
                    );
                    broadcastLiveEvent({ type: 'sim_snapshot', data: snapshot });
                } catch (e) {
                    console.error('[ws] Failed saving sim_snapshot:', e);
                }
            }
            break;
        }

        case 'device_online': {
            const clientId = meta.clientId || msg.client_id;
            const mode = msg.mode || 'standby';
            const isRecording = msg.is_recording === true || msg.is_recording === 1;
            console.log(`[ws] 🟢 Device ${clientId} is ONLINE (Mode: ${mode}, Recording: ${isRecording})`);
            try {
                db.updateDeviceStatus(clientId, isRecording ? 'recording' : 'idle');
            } catch { }
            broadcastLiveEvent({
                type: 'device_online',
                clientId,
                mode,
                is_recording: isRecording,
                timestamp: new Date().toISOString()
            });
            break;
        }

        case 'watchdog_activation': {
            const clientId = meta.clientId || msg.client_id;
            const action = msg.action || 'check';
            console.log(`[ws] ⏰ 2-Hour Watchdog triggered on ${clientId}: ${action}`);
            broadcastLiveEvent({
                type: 'watchdog_activation',
                clientId,
                action,
                timestamp: new Date().toISOString()
            });
            break;
        }

        case 'telemetry_file_upload': {
            void handleTelemetryFileUpload(meta, msg);
            break;
        }

        case 'chat_reply': {
            const clientId = String(meta.clientId || msg.client_id || '').trim();
            const text = typeof msg.text === 'string' ? msg.text.trim() : '';
            const messageId = typeof msg.message_id === 'string' && msg.message_id.trim()
                ? msg.message_id.trim()
                : `reply_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`;
            const sender = typeof msg.sender === 'string' && msg.sender.trim() ? msg.sender.trim() : clientId;
            if (clientId && text) {
                try {
                    const saved = db.saveDeviceMessage(messageId, clientId, 'in', sender, text.slice(0, 1000));
                    console.log(`[ws] 💬 Chat reply from ${clientId}: ${saved.text}`);
                    if (meta.ws.readyState === WebSocket.OPEN) {
                        meta.ws.send(JSON.stringify({
                            type: 'chat_reply_ack',
                            message_id: saved.message_id,
                            status: 'confirmed',
                        }));
                    }
                    broadcastLiveEvent({
                        type: 'chat_message',
                        message: saved,
                    });
                } catch (e) {
                    console.error('[ws] Failed saving chat reply:', e);
                }
            }
            break;
        }

        default:
            console.log(`[ws] Unknown message from ${meta.clientId}:`, msg);
    }
}

/**
 * Persist a compressed offline telemetry archive received over the device WebSocket
 * and send an acknowledgment back so the client can safely purge sealed files.
 */
async function handleTelemetryFileUpload(meta: DeviceSocketMeta, msg: any): Promise<void> {
    const clientId = String(meta.clientId || msg.client_id || '').trim();
    const rawFilename = typeof msg.filename === 'string' ? msg.filename : '';
    const dataB64 = typeof msg.data_b64 === 'string' ? msg.data_b64 : '';
    const sessionId = typeof msg.session_id === 'string' ? msg.session_id.trim() : '';

    const sendAck = (status: 'confirmed' | 'error', filename: string, extra: Record<string, any> = {}) => {
        if (meta.ws.readyState === WebSocket.OPEN) {
            try {
                meta.ws.send(JSON.stringify({
                    type: 'telemetry_file_ack',
                    filename,
                    status,
                    ...extra,
                }));
            } catch { /* ignore socket write failures */ }
        }
    };

    if (!clientId || !rawFilename || !dataB64) {
        sendAck('error', rawFilename, { message: 'Missing client_id, filename, or data_b64' });
        return;
    }

    try {
        const buffer = Buffer.from(dataB64, 'base64');
        if (buffer.length === 0) {
            sendAck('error', rawFilename, { message: 'Empty telemetry payload' });
            return;
        }

        const deviceDir = storage.getDeviceTelemetryDir(clientId);
        const saved = await storage.saveTelemetryBuffer(deviceDir, rawFilename, buffer);

        // Mirror into active recording session directory if a session_id is attached
        if (sessionId && db.getSession(sessionId)) {
            await storage.saveTelemetryBuffer(storage.getSessionTelemetryDir(sessionId), saved.filename, buffer);
        }

        console.log(`[ws] 📁 Offline telemetry uploaded via WebSocket: client=${clientId} file=${saved.filename} (${saved.size} bytes)`);
        sendAck('confirmed', saved.filename, { size: saved.size });

        broadcastLiveEvent({
            type: 'telemetry_file_uploaded',
            clientId,
            sessionId: sessionId || null,
            filename: saved.filename,
            size: saved.size,
            isLiveSnapshot: /_live\.(txt\.gz|jsonl\.gz)$/i.test(saved.filename),
            timestamp: new Date().toISOString(),
        });
    } catch (err: any) {
        console.error(`[ws] Failed saving WebSocket telemetry file (${rawFilename}) for ${clientId}:`, err);
        sendAck('error', rawFilename, { message: err?.message || 'Failed saving telemetry file' });
    }
}

/** Broadcast an event to all open WebSocket connections (dashboards & devices) */
export function broadcastLiveEvent(event: any): void {
    if (!wss) return;
    const payload = JSON.stringify(event);
    for (const client of wss.clients) {
        if (client.readyState === WebSocket.OPEN) {
            try {
                client.send(payload);
            } catch (err) {
                console.error('[ws] Error broadcasting live event:', err);
            }
        }
    }
}

/**
 * Send an immediate command to a connected device via WebSocket (0ms latency).
 * Returns true if pushed over live socket, false if device not connected.
 */
export function sendDeviceCommand(clientId: string, command: string, payload: Record<string, any> = {}): boolean {
    const meta = activeDevices.get(clientId);
    if (!meta || meta.ws.readyState !== WebSocket.OPEN) {
        return false;
    }

    try {
        meta.ws.send(JSON.stringify({
            type: 'command',
            command,
            ...payload,
            timestamp: new Date().toISOString(),
        }));
        console.log(`[ws] ⚡ Instant command pushed via live socket to ${clientId}: ${command}`);
        return true;
    } catch (err) {
        console.error(`[ws] Failed to send command to ${clientId}:`, err);
        return false;
    }
}

/** Check if a device is currently connected to the live WebSocket */
export function isDeviceConnected(clientId: string): boolean {
    const meta = activeDevices.get(clientId);
    return !!meta && meta.ws.readyState === WebSocket.OPEN;
}

/** Get list of all currently connected device IDs */
export function getConnectedDevices(): string[] {
    const connected: string[] = [];
    for (const [id, meta] of activeDevices.entries()) {
        if (meta.ws.readyState === WebSocket.OPEN) {
            connected.push(id);
        }
    }
    return connected;
}
