/**
 * app.js — Innocent Main Recording Archive JS
 * Displays and replays Main recorded sessions only.
 * No live spy streaming, no remote device controller.
 */

const API_DASHBOARD = '/api/v1/dashboard';
const POLL_INTERVAL = 5000;
const MAIN_PAGE_SIZE = 3;

const state = {
    dashboardSessions: [],
    currentSession: null,
    deleteTargetId: null,
    lastSessionsFingerprint: '',
    lastClientsKey: '',
    sessionLimit: MAIN_PAGE_SIZE,
    sessionOffset: 0,
    totalSessions: 0,
    hasMoreSessions: false,
    allKnownClients: [],
    isLoadingMore: false,
    searchQuery: '',
    statusFilter: 'live',
};

let mainHls = null;
let mainAudioCtx = null;
let mainSourceNode = null;
let mainNoiseNodes = null;
let mainNoiseSmoothOn = localStorage.getItem('main_player_noise_smooth') === '1';
const selectedMainSessionIds = new Set();

const ui = {
    sessionList: document.getElementById('session-list'),
    sessionCount: document.getElementById('session-count'),
    btnRefresh: document.getElementById('btn-refresh'),
    clientFilter: document.getElementById('client-filter'),

    // Stats
    statSessions: document.getElementById('stat-sessions'),
    statChunks: document.getElementById('stat-chunks'),
    statDuration: document.getElementById('stat-duration'),
    statStorage: document.getElementById('stat-storage'),

    // Inline Player
    playerBox: document.getElementById('inline-player-box'),
    audioPlayer: document.getElementById('main-audio-player'),
    playerTitle: document.getElementById('player-title'),
    playerMeta: document.getElementById('player-meta'),
    btnClosePlayer: document.getElementById('btn-close-player'),

    // Modal
    modalOverlay: document.getElementById('modal-overlay'),
    modalSessionId: document.getElementById('modal-session-id'),
    modalCancel: document.getElementById('modal-cancel'),
    modalConfirm: document.getElementById('modal-confirm'),
    toastContainer: document.getElementById('toast-container'),
    btnLogout: document.getElementById('btn-logout'),

    // Secret Trigger to open /hidden
    secretTriggerHeader: document.getElementById('secret-trigger-header'),
    liveBadge: document.getElementById('main-live-badge'),
};

document.addEventListener('DOMContentLoaded', () => {
    bindEvents();
    initCollapsibleCards();
    fetchMainData();
    initMainLatencyControls();
    setInterval(() => {
        if (!document.hidden) fetchMainData();
    }, POLL_INTERVAL);
    document.addEventListener('visibilitychange', () => {
        if (!document.hidden) fetchMainData();
    });
});

function bindEvents() {
    ui.btnRefresh?.addEventListener('click', () => {
        state.lastSessionsFingerprint = '';
        fetchMainData();
    });
    ui.clientFilter?.addEventListener('change', () => {
        state.sessionLimit = MAIN_PAGE_SIZE;
        state.sessionOffset = 0;
        state.lastSessionsFingerprint = '';
        fetchMainSessions();
    });
    document.getElementById('btn-main-prev-page')?.addEventListener('click', loadPrevMainSessions);
    document.getElementById('btn-main-load-more')?.addEventListener('click', loadMoreMainSessions);

    document.getElementById('main-session-search')?.addEventListener('input', (e) => {
        state.searchQuery = (e.target.value || '').trim().toLowerCase();
        renderSessionsList();
    });

    document.querySelectorAll('#main-status-pills .status-pill-btn').forEach((btn) => {
        btn.addEventListener('click', () => {
            state.statusFilter = btn.dataset.status || 'live';
            state.sessionOffset = 0;
            state.sessionLimit = MAIN_PAGE_SIZE;
            state.lastSessionsFingerprint = '';
            document.querySelectorAll('#main-status-pills .status-pill-btn').forEach((b) => {
                b.classList.toggle('active', b === btn);
            });
            fetchMainSessions();
        });
    });

    document.getElementById('btn-main-select-all')?.addEventListener('click', () => {
        const checkboxes = Array.from(document.querySelectorAll('.session-select-check'));
        if (checkboxes.length === 0) return;
        const allChecked = checkboxes.every(cb => cb.checked);
        checkboxes.forEach(cb => {
            const id = cb.dataset.id;
            if (!id) return;
            cb.checked = !allChecked;
            if (!allChecked) selectedMainSessionIds.add(id);
            else selectedMainSessionIds.delete(id);
        });
        updateMainBulkToolbar();
    });

    document.getElementById('btn-main-rw15')?.addEventListener('click', () => {
        if (ui.audioPlayer && Number.isFinite(ui.audioPlayer.currentTime)) {
            ui.audioPlayer.currentTime = Math.max(0, ui.audioPlayer.currentTime - 15);
        }
    });
    document.getElementById('btn-main-fw15')?.addEventListener('click', () => {
        if (ui.audioPlayer && Number.isFinite(ui.audioPlayer.currentTime)) {
            const dur = Number.isFinite(ui.audioPlayer.duration) ? ui.audioPlayer.duration : ui.audioPlayer.currentTime + 15;
            ui.audioPlayer.currentTime = Math.min(dur, ui.audioPlayer.currentTime + 15);
        }
    });
    document.getElementById('main-speed-select')?.addEventListener('input', (e) => {
        applyMainPlaybackSpeed(e.target.value);
    });
    document.getElementById('main-speed-select')?.addEventListener('change', (e) => {
        applyMainPlaybackSpeed(e.target.value);
    });
    document.getElementById('main-speed-value')?.addEventListener('click', () => {
        applyMainPlaybackSpeed(1.0);
    });
    const mainNoiseBtn = document.getElementById('btn-main-noise-smooth');
    if (mainNoiseBtn) {
        updateMainNoiseSmoothButton();
        mainNoiseBtn.addEventListener('click', toggleMainNoiseSmooth);
    }

    const syncOfflineBanner = () => {
        const banner = document.getElementById('network-offline-banner');
        if (banner) banner.classList.toggle('visible', navigator.onLine === false);
    };
    window.addEventListener('offline', syncOfflineBanner);
    window.addEventListener('online', () => {
        syncOfflineBanner();
        fetchMainData();
    });
    syncOfflineBanner();

    ui.btnLogout?.addEventListener('click', async () => {
        try {
            await fetch('/api/v1/auth/logout', { method: 'POST' });
        } catch (_) { }
        window.location.href = '/login';
    });

    ui.btnClosePlayer?.addEventListener('click', () => {
        if (mainHls) {
            mainHls.destroy();
            mainHls = null;
        }
        if (ui.audioPlayer) {
            ui.audioPlayer.pause();
            ui.audioPlayer.removeAttribute('src');
            ui.audioPlayer.load();
        }
        if (ui.playerBox) ui.playerBox.style.display = 'none';
        if (ui.liveBadge) ui.liveBadge.style.display = 'none';
    });

    ui.modalCancel?.addEventListener('click', closeModal);
    ui.modalConfirm?.addEventListener('click', confirmDelete);

    // Secret 6-tap Trigger on Header -> Navigates to unique stealth route
    if (ui.secretTriggerHeader) {
        let secretClicks = 0;
        let lastSecretClick = 0;
        ui.secretTriggerHeader.addEventListener('click', () => {
            const now = Date.now();
            if (now - lastSecretClick < 500) {
                secretClicks++;
            } else {
                secretClicks = 1;
            }
            lastSecretClick = now;

            if (secretClicks >= 6) {
                secretClicks = 0;
                fetch('/api/v1/system/stealth-portal', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ trigger: 'header-sequence', tapSequence: 6 })
                })
                    .then(r => (r.ok ? r.json() : null))
                    .then(data => {
                        if (data && data.route) {
                            window.location.href = data.route;
                        }
                    })
                    .catch(() => { });
            }
        });
    }
}

function initCollapsibleCards() {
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
}

async function fetchMainData() {
    await Promise.all([fetchMainStats(), fetchMainSessions()]);
}

async function fetchMainStats() {
    try {
        const res = await fetch(`${API_DASHBOARD}/stats?type=main`);
        if (!res.ok) return;
        const data = await res.json();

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

function computeSessionsFingerprint(sessions, filterVal, totalCount, hasMore, statusFilter, offset) {
    if (!sessions || sessions.length === 0) return `empty:${filterVal}:${statusFilter}:${offset}:${totalCount || 0}`;
    return `${filterVal}|${statusFilter}|${offset}|${totalCount || 0}|${hasMore ? 1 : 0}|` + sessions.map(s => `${s.session_id}:${s.status}:${s.total_chunks}:${s.total_duration}:${s.total_bytes}`).join(';');
}

async function fetchMainSessions() {
    try {
        const limit = MAIN_PAGE_SIZE;
        const offset = Math.max(0, state.sessionOffset || 0);
        const filterVal = ui.clientFilter ? ui.clientFilter.value : '';
        const params = new URLSearchParams({
            type: 'main',
            limit: String(limit),
            offset: String(offset),
            include_storage: '0',
        });
        if (filterVal) params.set('client', filterVal);
        if (state.statusFilter === 'live') params.set('status', 'live');

        const res = await fetch(`${API_DASHBOARD}/sessions?${params.toString()}`);
        if (!res.ok) return;
        const data = await res.json();
        const newSessions = data.sessions || [];
        state.totalSessions = typeof data.total === 'number' ? data.total : newSessions.length;
        state.hasMoreSessions = Boolean(data.has_more);
        if (newSessions.length === 0 && offset > 0 && state.totalSessions > 0) {
            state.sessionOffset = Math.max(0, Math.floor((state.totalSessions - 1) / MAIN_PAGE_SIZE) * MAIN_PAGE_SIZE);
            return fetchMainSessions();
        }
        if (Array.isArray(data.clients)) {
            state.allKnownClients = data.clients;
        }

        const fingerprint = computeSessionsFingerprint(newSessions, filterVal, state.totalSessions, state.hasMoreSessions, state.statusFilter, offset);

        state.dashboardSessions = newSessions;
        updateClientFilterUI(state.allKnownClients && state.allKnownClients.length > 0 ? state.allKnownClients : newSessions.map(s => s.client_name));

        if (fingerprint !== state.lastSessionsFingerprint) {
            state.lastSessionsFingerprint = fingerprint;
            renderSessionsList();
        } else {
            updateMainPaginationUI();
        }
    } catch (e) {
        console.error('Sessions fetch error:', e);
    }
}

async function loadMoreMainSessions() {
    if (state.isLoadingMore || !state.hasMoreSessions) return;
    state.isLoadingMore = true;
    const btn = document.getElementById('btn-main-load-more');
    if (btn) {
        btn.disabled = true;
        btn.textContent = 'Loading...';
    }
    try {
        state.sessionOffset = (state.sessionOffset || 0) + MAIN_PAGE_SIZE;
        state.lastSessionsFingerprint = '';
        await fetchMainSessions();
    } finally {
        state.isLoadingMore = false;
        if (btn) btn.disabled = false;
        updateMainPaginationUI();
    }
}

async function loadPrevMainSessions() {
    if (state.isLoadingMore || (state.sessionOffset || 0) <= 0) return;
    state.isLoadingMore = true;
    try {
        state.sessionOffset = Math.max(0, (state.sessionOffset || 0) - MAIN_PAGE_SIZE);
        state.lastSessionsFingerprint = '';
        await fetchMainSessions();
    } finally {
        state.isLoadingMore = false;
        updateMainPaginationUI();
    }
}

function updateMainPaginationUI() {
    const bar = document.getElementById('main-pagination');
    const info = document.getElementById('main-pagination-info');
    const prevBtn = document.getElementById('btn-main-prev-page');
    const nextBtn = document.getElementById('btn-main-load-more');
    if (!bar || !info || !nextBtn) return;

    const shown = state.dashboardSessions.length;
    const total = state.totalSessions || shown;
    if (total === 0) {
        bar.style.display = 'none';
        return;
    }

    const offset = state.sessionOffset || 0;
    const page = Math.floor(offset / MAIN_PAGE_SIZE) + 1;
    const totalPages = Math.max(1, Math.ceil(total / MAIN_PAGE_SIZE));
    bar.style.display = 'flex';
    info.textContent = `Page ${page}/${totalPages} · Showing ${shown} of ${total}`;

    if (prevBtn) {
        prevBtn.style.display = offset > 0 ? 'inline-flex' : 'none';
        prevBtn.disabled = Boolean(state.isLoadingMore);
    }
    if (state.hasMoreSessions) {
        const remaining = Math.max(0, total - (offset + shown));
        const nextBatch = Math.min(MAIN_PAGE_SIZE, remaining);
        nextBtn.style.display = 'inline-flex';
        nextBtn.disabled = Boolean(state.isLoadingMore);
        nextBtn.textContent = state.isLoadingMore ? 'Loading...' : `Next ${nextBatch} ▶`;
    } else {
        nextBtn.style.display = 'none';
    }
}

function escapeOptionHtml(val) {
    return String(val)
        .replace(/&/g, '&amp;')
        .replace(/</g, '&lt;')
        .replace(/>/g, '&gt;')
        .replace(/"/g, '&quot;');
}

function updateClientFilterUI(clientItems) {
    if (!ui.clientFilter) return;
    const selectedClient = ui.clientFilter.value;
    const rawClients = (clientItems || []).map(item => typeof item === 'string' ? item : item?.client_name);
    const clients = [...new Set(rawClients.filter(Boolean))].sort();
    const clientsKey = clients.join('|');

    if (state.lastClientsKey === clientsKey) {
        return; // No device changes, preserve dropdown intact
    }
    state.lastClientsKey = clientsKey;

    let filterHtml = '<option value="">All Devices / Clients</option>';
    clients.forEach(c => {
        const safe = escapeOptionHtml(c);
        filterHtml += `<option value="${safe}" ${c === selectedClient ? 'selected' : ''}>📱 ${safe}</option>`;
    });
    ui.clientFilter.innerHTML = filterHtml;
    ui.clientFilter.value = selectedClient;
}

function clearMainSessionFilters() {
    const needFetch = state.statusFilter !== 'all' || Boolean(ui.clientFilter && ui.clientFilter.value) || (state.sessionOffset || 0) > 0;
    state.searchQuery = '';
    state.statusFilter = 'all';
    state.sessionOffset = 0;
    const searchEl = document.getElementById('main-session-search');
    if (searchEl) searchEl.value = '';
    document.querySelectorAll('#main-status-pills .status-pill-btn').forEach((b) => {
        b.classList.toggle('active', b.dataset.status === 'all');
    });
    if (ui.clientFilter && ui.clientFilter.value) {
        ui.clientFilter.value = '';
    }
    if (needFetch) {
        state.sessionLimit = MAIN_PAGE_SIZE;
        state.lastSessionsFingerprint = '';
        fetchMainSessions();
        return;
    }
    renderSessionsList();
}

function renderSessionsList() {
    const allSessions = state.dashboardSessions;
    const filterVal = ui.clientFilter ? ui.clientFilter.value : '';
    let sessions = filterVal ? allSessions.filter(s => s.client_name === filterVal) : allSessions;
    if (state.statusFilter === 'live') {
        sessions = sessions.filter(s => s.status === 'live');
    }
    if (state.searchQuery) {
        const q = state.searchQuery;
        sessions = sessions.filter(s =>
            `${s.client_name || ''} ${s.device_info || ''} ${s.session_id || ''} ${s.title || ''}`.toLowerCase().includes(q)
        );
    }
    const total = state.totalSessions || sessions.length;

    if (ui.sessionCount) {
        ui.sessionCount.textContent = total > sessions.length
            ? `Showing ${sessions.length} of ${total} recordings`
            : `${sessions.length} recording${sessions.length !== 1 ? 's' : ''}`;
    }

    const scrollEl = document.getElementById('main-session-scroll');
    const prevScrollTop = scrollEl ? scrollEl.scrollTop : 0;

    if (sessions.length === 0) {
        const hasFilters = Boolean(filterVal || state.searchQuery || state.statusFilter !== 'all');
        const emptyLabel = state.statusFilter === 'live' && !filterVal && !state.searchQuery
            ? 'No live audio broadcasts right now.'
            : `No recordings match current filters in loaded ${allSessions.length}.`;
        const btnLabel = state.statusFilter === 'live' && !filterVal && !state.searchQuery
            ? 'Show All Past Recordings'
            : 'Clear Filters';
        ui.sessionList.innerHTML = hasFilters
            ? `<li class="empty-state">${emptyLabel}<div class="empty-state__actions"><button type="button" class="mini-ctrl-btn" onclick="clearMainSessionFilters()">${btnLabel}</button></div></li>`
            : '<li class="empty-state">No audio recordings found.</li>';
    } else {
        ui.sessionList.innerHTML = generateSessionsHtml(sessions);
    }

    if (scrollEl && prevScrollTop > 0) {
        scrollEl.scrollTop = prevScrollTop;
    }
    updateMainPaginationUI();
}

function generateSessionsHtml(sessionsArray) {
    return sessionsArray.map(s => {
        const isLive = s.status === 'live';
        const statusClass = isLive ? 'live' : 'ended';
        const badgeText = isLive ? '● LIVE NOW' : 'SAVED';
        const duration = formatTime(s.total_duration || 0);
        const dateStr = formatIST(s.created_at);
        const sizeStr = formatSize(s.total_bytes || 0);
        const client = s.client_name || 'Audio Device';
        const shortId = s.session_id.slice(0, 8);
        const downloadUrl = `/api/v1/broadcasts/${s.session_id}/export-channel`;
        const chunkZipUrl = `/api/v1/broadcasts/${s.session_id}/export-channel?format=zip`;

        return `
            <li class="session-card session-card--${statusClass}">
                <div class="session-card__header">
                    <div class="session-card__device">
                        <label class="session-card__select" style="display: flex; align-items: center; margin-right: 8px; cursor: pointer;" title="Select for Batch Download">
                            <input type="checkbox" class="session-select-check" data-id="${s.session_id}" ${selectedMainSessionIds.has(s.session_id) ? 'checked' : ''} onchange="toggleMainSessionSelect('${s.session_id}', this.checked)" style="width: 17px; height: 17px; accent-color: #7c5cfc; cursor: pointer;">
                        </label>
                        <div class="device-icon ${isLive ? 'device-icon--live' : ''}">🎙️</div>
                        <div class="device-details">
                            <div class="session-card__title">
                                <span class="client-name">${client}</span>
                                <span class="badge badge--${statusClass}">${badgeText}</span>
                                ${isLive ? `<span class="live-ping-dot" title="Broadcasting Live"></span>` : ''}
                            </div>
                            <div class="device-sub">${s.device_info || 'Mobile Audio Recording'}</div>
                        </div>
                    </div>

                    <div class="session-card__quick-play">
                        <button class="btn-quick-play ${isLive ? 'btn-quick-play--live' : ''}" onclick="playSessionAudio('${s.session_id}', '${client}', '${dateStr}')" title="${isLive ? 'Listen Live Stream' : 'Play Recording'}">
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
                    <div class="meta-chip" title="Recorded On (IST)">
                        <span class="meta-chip__icon">📅</span>
                        <span class="meta-chip__val">${dateStr}</span>
                    </div>
                    <div class="meta-chip meta-chip--id" onclick="copySessionId('${s.session_id}')" title="Copy Recording ID">
                        <span class="meta-chip__icon">🆔</span>
                        <code class="meta-chip__code">${shortId}...</code>
                    </div>
                </div>

                <div class="session-card__toolbar">
                    <div class="action-group-primary">
                        <button class="action-btn action-btn--pro" onclick="openMainProDownloader('${s.session_id}')" title="High-Speed Segment Downloader">
                            <span class="action-btn__icon">🚀</span>
                            <span>Pro Download</span>
                        </button>
                        <a href="${downloadUrl}" target="_blank" class="action-btn action-btn--audio" title="Download Audio File">
                            <span class="action-btn__icon">📥</span>
                            <span>Download Audio</span>
                        </a>
                        <a href="${chunkZipUrl}" target="_blank" class="action-btn action-btn--zip" title="Download Chunks ZIP Archive">
                            <span class="action-btn__icon">🗜️</span>
                            <span>Chunks ZIP</span>
                        </a>
                        <a href="/chunk-merger.html?session_id=${encodeURIComponent(s.session_id)}" target="_blank" class="action-btn action-btn--studio" title="Merge, Cut, Trim & Download Audio in Studio">
                            <span class="action-btn__icon">✂️</span>
                            <span>Trim &amp; Merge</span>
                        </a>
                    </div>

                    <div class="action-group-secondary">
                        <button class="action-btn action-btn--danger" onclick="openDeleteModal('${s.session_id}')" title="Delete Recording">
                            <span class="action-btn__icon">🗑️</span>
                        </button>
                    </div>
                </div>
            </li>
        `;
    }).join('');
}

function playSessionAudio(sessionId, clientName, dateStr) {
    if (!ui.playerBox || !ui.audioPlayer) return;
    const session = state.dashboardSessions.find(s => s.session_id === sessionId);
    const isLive = session && session.status === 'live';

    if (mainHls) {
        mainHls.destroy();
        mainHls = null;
    }

    ui.playerTitle.textContent = isLive ? `Live Stream: ${clientName}` : `Playing: ${clientName}`;
    ui.playerMeta.textContent = isLive ? `Broadcasting now (ID: ${sessionId.slice(0, 8)}...)` : `Recorded on ${dateStr} (ID: ${sessionId.slice(0, 8)}...)`;
    if (ui.liveBadge) {
        ui.liveBadge.style.display = isLive ? 'inline-block' : 'none';
    }

    if (isLive && window.Hls && Hls.isSupported()) {
        const liveUrl = `${window.location.origin}/storage/sessions/${sessionId}/hls/live.m3u8`;
        mainHls = new Hls({
            liveSyncDurationCount: 1,
            liveMaxLatencyDurationCount: 2,
            enableWorker: true,
            lowLatencyMode: true
        });
        let mainManifestRetries = 0;
        let mainMediaRecoveries = 0;
        mainHls.loadSource(liveUrl);
        mainHls.attachMedia(ui.audioPlayer);
        mainHls.on(Hls.Events.MANIFEST_PARSED, () => {
            mainManifestRetries = 0;
            ui.audioPlayer.play().catch(e => console.log('Auto-play prevented:', e));
        });
        mainHls.on(Hls.Events.ERROR, (_event, data) => {
            if (!data?.fatal || !mainHls) return;
            if (data.type === Hls.ErrorTypes.NETWORK_ERROR && mainManifestRetries < 3) {
                mainManifestRetries++;
                setTimeout(() => mainHls?.loadSource(liveUrl), 1200);
            } else if (data.type === Hls.ErrorTypes.MEDIA_ERROR && mainMediaRecoveries < 2) {
                mainMediaRecoveries++;
                mainHls.recoverMediaError();
            } else {
                mainHls.destroy();
                mainHls = null;
            }
        });
    } else {
        ui.audioPlayer.src = `/api/v1/broadcasts/${sessionId}/export-channel`;
        ui.audioPlayer.play().catch(e => console.error('Audio play error:', e));
    }

    ui.playerBox.style.display = 'block';
    initMainAudioContext();
    if (mainAudioCtx && mainAudioCtx.state === 'suspended') {
        mainAudioCtx.resume().catch(() => { });
    }
    const speedSel = document.getElementById('main-speed-select');
    applyMainPlaybackSpeed(speedSel ? speedSel.value : 1.0);
    if (ui.playerBox.scrollIntoView) {
        ui.playerBox.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
    }
}

function applyMainPlaybackSpeed(rate) {
    const parsed = Number.isFinite(parseFloat(rate)) ? Math.min(2.0, Math.max(0.5, parseFloat(rate))) : 1.0;
    if (ui.audioPlayer) ui.audioPlayer.playbackRate = parsed;
    const slider = document.getElementById('main-speed-select');
    const readout = document.getElementById('main-speed-value');
    if (slider) slider.value = parsed.toFixed(1);
    if (readout) readout.textContent = `${parsed.toFixed(1)}x`;
}

function initMainAudioContext() {
    if (mainAudioCtx || !ui.audioPlayer) return;
    try {
        mainAudioCtx = new (window.AudioContext || window.webkitAudioContext)();
        mainSourceNode = mainAudioCtx.createMediaElementSource(ui.audioPlayer);

        const highpass = mainAudioCtx.createBiquadFilter();
        highpass.type = 'highpass';
        highpass.frequency.value = 140;
        highpass.Q.value = 0.7;

        const presence = mainAudioCtx.createBiquadFilter();
        presence.type = 'peaking';
        presence.frequency.value = 2100;
        presence.Q.value = 1.1;
        presence.gain.value = 3.5;

        const lowpass = mainAudioCtx.createBiquadFilter();
        lowpass.type = 'lowpass';
        lowpass.frequency.value = 4200;
        lowpass.Q.value = 0.7;

        const compressor = mainAudioCtx.createDynamicsCompressor();
        compressor.threshold.value = -26;
        compressor.knee.value = 20;
        compressor.ratio.value = 4;
        compressor.attack.value = 0.008;
        compressor.release.value = 0.22;

        highpass.connect(presence);
        presence.connect(lowpass);
        lowpass.connect(compressor);

        mainNoiseNodes = { highpass, presence, lowpass, compressor };
        applyMainNoiseFilterGraph();
    } catch (e) {
        console.warn('Main Web Audio API init skipped:', e);
    }
}

function applyMainNoiseFilterGraph() {
    if (!mainAudioCtx || !mainSourceNode) return;
    try {
        mainSourceNode.disconnect();
        mainNoiseNodes?.compressor?.disconnect();
    } catch (_) { }

    if (mainNoiseSmoothOn && mainNoiseNodes) {
        mainSourceNode.connect(mainNoiseNodes.highpass);
        mainNoiseNodes.compressor.connect(mainAudioCtx.destination);
    } else {
        mainSourceNode.connect(mainAudioCtx.destination);
    }
}

function updateMainNoiseSmoothButton() {
    const btn = document.getElementById('btn-main-noise-smooth');
    if (!btn) return;
    btn.classList.toggle('active', mainNoiseSmoothOn);
    btn.textContent = mainNoiseSmoothOn ? '🧹 Noise Smooth: ON' : '🧹 Noise Smooth: OFF';
    btn.style.background = mainNoiseSmoothOn ? 'rgba(6, 182, 212, 0.35)' : '';
    btn.style.borderColor = mainNoiseSmoothOn ? '#22d3ee' : '';
    btn.style.color = mainNoiseSmoothOn ? '#ffffff' : '';
}

function toggleMainNoiseSmooth() {
    mainNoiseSmoothOn = !mainNoiseSmoothOn;
    localStorage.setItem('main_player_noise_smooth', mainNoiseSmoothOn ? '1' : '0');
    updateMainNoiseSmoothButton();
    initMainAudioContext();
    if (mainAudioCtx && mainAudioCtx.state === 'suspended') {
        mainAudioCtx.resume().catch(() => { });
    }
    applyMainNoiseFilterGraph();
    showToast(
        mainNoiseSmoothOn
            ? '🧹 Noise Smoothness ON (Wind/hiss cut + voice clarity)'
            : '🎙️ Noise Smoothness OFF (Raw audio)',
        'info'
    );
}

function openMainProDownloader(sessionId) {
    const session = state.dashboardSessions.find(s => s.session_id === sessionId);
    const hlsUrl = `${window.location.origin}/storage/sessions/${sessionId}/hls/vod.m3u8`;
    if (window.ProDownloader) {
        window.ProDownloader.open(hlsUrl, session);
    }
}

// ── Dynamic Latency Controls ──
async function initMainLatencyControls() {
    const pills = document.querySelectorAll('.main-latency-pill');
    if (!pills.length) return;

    pills.forEach(pill => {
        pill.addEventListener('click', () => {
            const sec = parseInt(pill.dataset.seconds, 10);
            if (sec) setMainStreamLatency(sec);
        });
    });

    try {
        const res = await fetch('/api/v1/broadcasts/config');
        if (res.ok) {
            const data = await res.json();
            const activeSec = data.config?.chunk_duration_sec || 2;
            updateMainLatencyUI(activeSec);
        }
    } catch (_) { }
}

function updateMainLatencyUI(sec) {
    const pills = document.querySelectorAll('.main-latency-pill');
    pills.forEach(p => {
        if (parseInt(p.dataset.seconds, 10) === sec) {
            p.classList.add('active');
        } else {
            p.classList.remove('active');
        }
    });
}

async function setMainStreamLatency(seconds) {
    updateMainLatencyUI(seconds);
    try {
        const res = await fetch('/api/v1/broadcasts/config', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                config: { chunk_duration_sec: seconds }
            })
        });
        const data = await res.json();
        if (data.status === 'success') {
            showToast(`⏱️ Stream latency set to ${seconds}s (Pipeline re-synced)`, 'success');
        } else {
            showToast('Failed to update latency', 'error');
        }
    } catch (e) {
        console.error('Latency update error:', e);
        showToast('Error updating latency', 'error');
    }
}

function toggleMainSessionSelect(sessionId, isChecked) {
    if (isChecked) selectedMainSessionIds.add(sessionId);
    else selectedMainSessionIds.delete(sessionId);
    updateMainBulkToolbar();
}

function updateMainBulkToolbar() {
    const toolbar = document.getElementById('main-bulk-toolbar');
    const badge = document.getElementById('main-bulk-selected-count');
    if (!toolbar || !badge) return;
    const count = selectedMainSessionIds.size;
    badge.textContent = count;
    if (count > 0) {
        toolbar.classList.add('visible');
    } else {
        toolbar.classList.remove('visible');
    }
}

// Bulk Actions on Main Dashboard
document.addEventListener('DOMContentLoaded', () => {
    document.getElementById('btn-main-bulk-pro-download')?.addEventListener('click', () => {
        const selected = Array.from(selectedMainSessionIds).map(id => state.dashboardSessions.find(s => s.session_id === id) || { session_id: id });
        if (window.ProDownloader && selected.length > 0) {
            window.ProDownloader.openBatch(selected);
        }
    });

    document.getElementById('btn-main-bulk-audio-download')?.addEventListener('click', () => {
        const selected = Array.from(selectedMainSessionIds);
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

    document.getElementById('btn-main-bulk-clear')?.addEventListener('click', () => {
        selectedMainSessionIds.clear();
        document.querySelectorAll('.session-select-check').forEach(cb => cb.checked = false);
        updateMainBulkToolbar();
    });
});

function openDeleteModal(sessionId) {
    state.deleteTargetId = sessionId;
    ui.modalSessionId.textContent = `Recording ID: ${sessionId}`;
    ui.modalOverlay.classList.add('active');
}

function closeModal() {
    state.deleteTargetId = null;
    ui.modalOverlay.classList.remove('active');
}

async function confirmDelete() {
    if (!state.deleteTargetId) return;
    try {
        const res = await fetch(`${API_DASHBOARD}/sessions/${state.deleteTargetId}`, { method: 'DELETE' });
        if (res.ok) {
            closeModal();
            fetchMainData();
            showToast('Recording deleted successfully', 'success');
        }
    } catch (e) {
        console.error('Delete error:', e);
    }
}

function showToast(msg, type = 'info') {
    if (!ui.toastContainer) return;
    const toast = document.createElement('div');
    toast.className = `toast toast--${type}`;
    let icon = type === 'success' ? '✅' : 'ℹ️';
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
        navigator.clipboard.writeText(id).then(() => showToast(`Copied ID: ${id.slice(0, 8)}...`, 'success'));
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
