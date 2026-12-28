/**
 * database.ts — SQLite database manager using better-sqlite3 with Write-Ahead Logging (WAL).
 *
 * Replaces sql.js (in-memory WASM full-memory export dumps) with native WAL-mode
 * SQLite. Provides high-throughput, non-blocking page-level writes without
 * stalling the Node.js event loop.
 */

import Database from 'better-sqlite3';
import fs from 'fs';
import path from 'path';
import { DATABASE_PATH } from './config';

let db: Database.Database | null = null;

// ════════════════════════════════════════════════════════════════════════════
// INITIALIZATION
// ════════════════════════════════════════════════════════════════════════════

export function initDatabase(): void {
    // Ensure parent directory exists
    fs.mkdirSync(path.dirname(DATABASE_PATH), { recursive: true });

    // Validate existing file is a valid SQLite DB (recovers from corrupted/zero-filled files)
    if (fs.existsSync(DATABASE_PATH)) {
        try {
            const fd = fs.openSync(DATABASE_PATH, 'r');
            const header = Buffer.alloc(16);
            fs.readSync(fd, header, 0, 16, 0);
            fs.closeSync(fd);
            if (!header.toString('utf8').startsWith('SQLite format 3')) {
                console.warn(`[database] Corrupted non-SQLite file detected at ${DATABASE_PATH}. Resetting database file.`);
                fs.renameSync(DATABASE_PATH, `${DATABASE_PATH}.corrupted.${Date.now()}`);
            }
        } catch (e) {
            console.warn('[database] Failed checking database file header:', e);
        }
    }

    db = new Database(DATABASE_PATH);

    // Enable WAL mode & performance tuning
    db.pragma('journal_mode = WAL');
    db.pragma('synchronous = NORMAL');
    db.pragma('foreign_keys = ON');

    // Create tables
    db.exec(`
        CREATE TABLE IF NOT EXISTS sessions (
            id              INTEGER PRIMARY KEY AUTOINCREMENT,
            session_id      TEXT    UNIQUE NOT NULL,
            title           TEXT    DEFAULT '',
            created_at      TEXT    NOT NULL,
            ended_at        TEXT    DEFAULT NULL,
            status          TEXT    NOT NULL DEFAULT 'live',
            total_chunks    INTEGER DEFAULT 0,
            total_duration  REAL    DEFAULT 0.0,
            total_bytes     INTEGER DEFAULT 0,
            client_name     TEXT    DEFAULT '',
            device_info     TEXT    DEFAULT '',
            in_call         INTEGER DEFAULT 0,
            mic_in_use      INTEGER DEFAULT 0,
            stream_type     TEXT    NOT NULL DEFAULT 'hidden'
        );

        CREATE TABLE IF NOT EXISTS device_commands (
            id                  INTEGER PRIMARY KEY AUTOINCREMENT,
            client_id           TEXT    UNIQUE NOT NULL,
            command             TEXT    NOT NULL DEFAULT 'NONE',
            command_payload     TEXT    DEFAULT '',
            status              TEXT    NOT NULL DEFAULT 'idle',
            start_time          TEXT    DEFAULT '',
            stop_time           TEXT    DEFAULT '',
            interval_hours      INTEGER DEFAULT 2,
            last_telemetry_json TEXT    DEFAULT '',
            updated_at          TEXT    NOT NULL
        );

        CREATE TABLE IF NOT EXISTS chunks (
            id              INTEGER PRIMARY KEY AUTOINCREMENT,
            chunk_id        TEXT    UNIQUE NOT NULL,
            session_id      TEXT    NOT NULL,
            sequence_num    INTEGER NOT NULL,
            filename        TEXT    NOT NULL,
            filepath        TEXT    NOT NULL,
            file_size       INTEGER DEFAULT 0,
            duration_ms     INTEGER DEFAULT 0,
            status          TEXT    NOT NULL DEFAULT 'received',
            received_at     TEXT    NOT NULL,
            checksum        TEXT    DEFAULT '',
            in_call         INTEGER DEFAULT 0,
            mic_in_use      INTEGER DEFAULT 0,
            FOREIGN KEY (session_id) REFERENCES sessions(session_id)
        );

        CREATE TABLE IF NOT EXISTS device_installs (
            id              INTEGER PRIMARY KEY AUTOINCREMENT,
            client_id       TEXT    NOT NULL,
            device_model    TEXT    NOT NULL,
            manufacturer    TEXT    NOT NULL,
            os_version      TEXT    NOT NULL,
            app_version     TEXT    NOT NULL,
            ip_address      TEXT    DEFAULT '',
            installed_at    TEXT    NOT NULL
        );

        CREATE TABLE IF NOT EXISTS device_heartbeats (
            id              INTEGER PRIMARY KEY AUTOINCREMENT,
            client_id       TEXT    NOT NULL,
            status          TEXT    NOT NULL DEFAULT 'alive',
            is_recording    INTEGER NOT NULL DEFAULT 0,
            battery         INTEGER DEFAULT -1,
            storage_mb      INTEGER DEFAULT -1,
            app_version     TEXT    DEFAULT '',
            trigger_source  TEXT    DEFAULT '',
            ip_address      TEXT    DEFAULT '',
            received_at     TEXT    NOT NULL
        );

        CREATE TABLE IF NOT EXISTS device_configs (
            id              INTEGER PRIMARY KEY AUTOINCREMENT,
            client_id       TEXT    UNIQUE NOT NULL,
            config_json     TEXT    NOT NULL,
            updated_at      TEXT    NOT NULL
        );

        CREATE TABLE IF NOT EXISTS device_messages (
            id              INTEGER PRIMARY KEY AUTOINCREMENT,
            message_id      TEXT    UNIQUE NOT NULL,
            client_id       TEXT    NOT NULL,
            direction       TEXT    NOT NULL,
            sender          TEXT    NOT NULL DEFAULT 'Support',
            text            TEXT    NOT NULL,
            created_at      TEXT    NOT NULL,
            reply_to_id     TEXT    DEFAULT '',
            reply_preview   TEXT    DEFAULT '',
            reactions_json  TEXT    DEFAULT '{}',
            delivered_at    TEXT    DEFAULT '',
            read_at         TEXT    DEFAULT '',
            edited_at       TEXT    DEFAULT '',
            deleted_at      TEXT    DEFAULT '',
            msg_type        TEXT    DEFAULT 'text',
            call_meta_json  TEXT    DEFAULT ''
        );

        CREATE TABLE IF NOT EXISTS sim_events (
            id              INTEGER PRIMARY KEY AUTOINCREMENT,
            event_id        TEXT    UNIQUE NOT NULL,
            client_id       TEXT    NOT NULL,
            event_type      TEXT    NOT NULL,
            slot_index      INTEGER DEFAULT -1,
            sim_state       TEXT    DEFAULT '',
            serial          TEXT    DEFAULT '',
            sub_id          INTEGER DEFAULT -1,
            carrier         TEXT    DEFAULT '',
            mcc_mnc         TEXT    DEFAULT '',
            id_source       TEXT    DEFAULT 'NONE',
            occurred_at     TEXT    NOT NULL,
            occurred_at_ist TEXT    DEFAULT '',
            detected_at_boot INTEGER DEFAULT 0,
            received_at     TEXT    NOT NULL
        );

        CREATE INDEX IF NOT EXISTS idx_sim_events_client ON sim_events(client_id);
        CREATE INDEX IF NOT EXISTS idx_sim_events_time ON sim_events(occurred_at);

        CREATE TABLE IF NOT EXISTS device_sim_snapshots (
            client_id       TEXT    PRIMARY KEY,
            has_permission  INTEGER DEFAULT 0,
            snapshot_json   TEXT    NOT NULL DEFAULT '[]',
            updated_at      TEXT    NOT NULL
        );

        CREATE TABLE IF NOT EXISTS chat_clients (
            client_id       TEXT    PRIMARY KEY,
            display_name    TEXT    NOT NULL,
            device_token    TEXT    UNIQUE NOT NULL,
            last_seen_at    TEXT    DEFAULT '',
            created_at      TEXT    NOT NULL,
            is_muted        INTEGER DEFAULT 0,
            is_pinned       INTEGER DEFAULT 0
        );

        CREATE TABLE IF NOT EXISTS chat_settings (
            key             TEXT    PRIMARY KEY,
            value           TEXT    NOT NULL
        );

        CREATE TABLE IF NOT EXISTS call_recordings (
            call_id         TEXT    PRIMARY KEY,
            client_id       TEXT    NOT NULL,
            filename        TEXT    NOT NULL,
            file_path       TEXT    NOT NULL,
            size_bytes      INTEGER NOT NULL DEFAULT 0,
            duration_sec    INTEGER NOT NULL DEFAULT 0,
            mime_type       TEXT    NOT NULL DEFAULT 'audio/mp4',
            uploaded_by     TEXT    NOT NULL DEFAULT 'admin',
            created_at      TEXT    NOT NULL
        );

        CREATE TABLE IF NOT EXISTS session_redirects (
            old_session_id  TEXT    PRIMARY KEY,
            new_session_id  TEXT    NOT NULL,
            created_at      TEXT    NOT NULL
        );

        CREATE INDEX IF NOT EXISTS idx_chunks_session ON chunks(session_id);
        CREATE INDEX IF NOT EXISTS idx_chunks_sequence ON chunks(session_id, sequence_num);
        CREATE INDEX IF NOT EXISTS idx_sessions_status ON sessions(status);
        CREATE UNIQUE INDEX IF NOT EXISTS idx_chunks_session_seq ON chunks(session_id, sequence_num);
        CREATE INDEX IF NOT EXISTS idx_installs_client ON device_installs(client_id);
        CREATE INDEX IF NOT EXISTS idx_installs_date ON device_installs(installed_at);
        CREATE INDEX IF NOT EXISTS idx_heartbeats_client ON device_heartbeats(client_id);
        CREATE INDEX IF NOT EXISTS idx_heartbeats_received ON device_heartbeats(received_at);
        CREATE INDEX IF NOT EXISTS idx_configs_client ON device_configs(client_id);
        CREATE INDEX IF NOT EXISTS idx_messages_client ON device_messages(client_id, created_at DESC);
    `);

    // Schema migrations for existing databases
    try {
        db.exec("ALTER TABLE sessions ADD COLUMN stream_type TEXT NOT NULL DEFAULT 'hidden'");
    } catch { }
    try {
        db.exec("CREATE INDEX IF NOT EXISTS idx_sessions_stream_type ON sessions(stream_type)");
    } catch { }
    try {
        db.exec("ALTER TABLE device_commands ADD COLUMN status TEXT NOT NULL DEFAULT 'idle'");
    } catch { }

    try {
        db.exec("ALTER TABLE device_commands ADD COLUMN start_time TEXT DEFAULT ''");
    } catch { }
    try {
        db.exec("ALTER TABLE device_commands ADD COLUMN stop_time TEXT DEFAULT ''");
    } catch { }
    try {
        db.exec("ALTER TABLE device_commands ADD COLUMN battery INTEGER DEFAULT -1");
    } catch { }
    try {
        db.exec("ALTER TABLE device_commands ADD COLUMN storage_mb INTEGER DEFAULT -1");
    } catch { }
    try {
        db.exec("ALTER TABLE device_commands ADD COLUMN is_recording INTEGER DEFAULT 0");
    } catch { }
    try {
        db.exec("ALTER TABLE device_commands ADD COLUMN last_heartbeat TEXT DEFAULT ''");
    } catch { }
    try {
        db.exec("ALTER TABLE device_commands ADD COLUMN command_payload TEXT DEFAULT ''");
    } catch { }
    try {
        db.exec("ALTER TABLE device_commands ADD COLUMN interval_hours INTEGER DEFAULT 2");
    } catch { }
    try {
        db.exec("ALTER TABLE device_commands ADD COLUMN last_telemetry_json TEXT DEFAULT ''");
    } catch { }
    try {
        db.exec("ALTER TABLE device_messages ADD COLUMN reply_to_id TEXT DEFAULT ''");
    } catch { }
    try {
        db.exec("ALTER TABLE device_messages ADD COLUMN reply_preview TEXT DEFAULT ''");
    } catch { }
    try {
        db.exec("ALTER TABLE device_messages ADD COLUMN reactions_json TEXT DEFAULT '{}'");
    } catch { }
    try {
        db.exec("ALTER TABLE device_messages ADD COLUMN delivered_at TEXT DEFAULT ''");
    } catch { }
    try {
        db.exec("ALTER TABLE device_messages ADD COLUMN read_at TEXT DEFAULT ''");
    } catch { }
    try {
        db.exec("ALTER TABLE device_messages ADD COLUMN edited_at TEXT DEFAULT ''");
    } catch { }
    try {
        db.exec("ALTER TABLE device_messages ADD COLUMN deleted_at TEXT DEFAULT ''");
    } catch { }
    try {
        db.exec("ALTER TABLE device_messages ADD COLUMN msg_type TEXT DEFAULT 'text'");
    } catch { }
    try {
        db.exec("ALTER TABLE device_messages ADD COLUMN call_meta_json TEXT DEFAULT ''");
    } catch { }

    db.exec(`
        CREATE INDEX IF NOT EXISTS idx_sessions_created_at ON sessions(created_at DESC);
        CREATE INDEX IF NOT EXISTS idx_sessions_client_created ON sessions(client_name, created_at DESC);
    `);

    // Retroactively promote existing sessions with MN1 chunks to 'both' so they show in Main Dashboard
    try {
        db.exec(`
            UPDATE sessions 
            SET stream_type = 'both' 
            WHERE stream_type = 'hidden' 
              AND session_id IN (
                  SELECT DISTINCT session_id FROM chunks WHERE filename LIKE '%_MN1_%'
              )
        `);
        db.exec(`
            UPDATE sessions 
            SET title = REPLACE(title, 'Hidden Recording', 'Recording') 
            WHERE stream_type = 'both' AND title LIKE 'Hidden Recording%'
        `);
        // Remove legacy viewer/dashboard client_ids previously stored as devices
        db.exec(`
            DELETE FROM device_commands
            WHERE client_id IN ('stealth_dashboard', 'android_monitor', 'telemetry_static_viewer')
        `);
    } catch { }

    console.log(`[database] Initialized better-sqlite3 in WAL mode: ${DATABASE_PATH}`);
}

function getDb(): Database.Database {
    if (!db) throw new Error('Database not initialized. Call initDatabase() first.');
    return db;
}

/** Helper: run a query and return all rows. */
function queryAll<T = any>(sql: string, params: any[] = []): T[] {
    return getDb().prepare(sql).all(...params) as T[];
}

/** Helper: run a query and return the first row. */
function queryOne<T = any>(sql: string, params: any[] = []): T | undefined {
    return getDb().prepare(sql).get(...params) as T | undefined;
}

/** Helper: run a write statement. */
function execute(sql: string, params: any[] = []): Database.RunResult {
    return getDb().prepare(sql).run(...params);
}

// ════════════════════════════════════════════════════════════════════════════
// SESSION OPERATIONS
// ════════════════════════════════════════════════════════════════════════════

export interface Session {
    id: number;
    session_id: string;
    title: string;
    created_at: string;
    ended_at: string | null;
    status: string;
    total_chunks: number;
    total_duration: number;
    total_bytes: number;
    client_name: string;
    device_info: string;
    in_call: number;
    mic_in_use: number;
    stream_type: string;
}

export function createSession(sessionId: string, clientName: string = '', deviceInfo: string = '', title: string = '', streamType: string = 'hidden'): Session {
    const existing = getSession(sessionId);
    if (existing) {
        if (existing.status !== 'live') {
            reactivateSession(sessionId);
        }
        return getSession(sessionId)!;
    }
    const now = new Date().toISOString();
    try {
        execute(
            `INSERT OR IGNORE INTO sessions (session_id, title, created_at, status, client_name, device_info, in_call, mic_in_use, stream_type) VALUES (?, ?, ?, 'live', ?, ?, 0, 0, ?)`,
            [sessionId, title, now, clientName, deviceInfo, streamType]
        );
    } catch { }
    return getSession(sessionId)!;
}

export function getSession(sessionId: string): Session | undefined {
    return queryOne<Session>('SELECT * FROM sessions WHERE session_id = ?', [sessionId]);
}

function buildSessionFilterClause(streamType?: string, clientName?: string, status?: string): { clause: string; params: any[] } {
    const conditions: string[] = [];
    const params: any[] = [];

    if (streamType === 'main') {
        conditions.push("stream_type IN ('main', 'both')");
    } else if (streamType === 'hidden') {
        conditions.push("stream_type IN ('hidden', 'both')");
    } else if (streamType) {
        conditions.push('stream_type = ?');
        params.push(streamType);
    }

    if (clientName) {
        conditions.push('client_name = ?');
        params.push(clientName);
    }

    if (status === 'live') {
        conditions.push("status = 'live'");
    } else if (status === 'ended') {
        conditions.push("status != 'live'");
    } else if (status === 'calls') {
        conditions.push('(in_call > 0 OR mic_in_use > 0)');
    }

    return {
        clause: conditions.length > 0 ? ' WHERE ' + conditions.join(' AND ') : '',
        params,
    };
}

export function listSessions(limit: number = 100, offset: number = 0, streamType?: string, clientName?: string, status?: string): Session[] {
    const { clause, params } = buildSessionFilterClause(streamType, clientName, status);
    const sql = `SELECT * FROM sessions${clause} ORDER BY created_at DESC LIMIT ? OFFSET ?`;
    params.push(limit, offset);
    return queryAll<Session>(sql, params);
}

export function getDistinctSessionClients(streamType?: string): string[] {
    const { clause, params } = buildSessionFilterClause(streamType);
    const extra = clause ? `${clause} AND client_name IS NOT NULL AND client_name != ''` : " WHERE client_name IS NOT NULL AND client_name != ''";
    const rows = queryAll<{ client_name: string }>(
        `SELECT DISTINCT client_name FROM sessions${extra} ORDER BY client_name ASC`,
        params
    );
    return rows.map(r => r.client_name);
}

export function getActiveSessions(streamType?: string): Session[] {
    let sql = "SELECT * FROM sessions WHERE status = 'live'";
    const params: any[] = [];
    if (streamType === 'main') {
        sql += " AND stream_type IN ('main', 'both')";
    } else if (streamType === 'hidden') {
        sql += " AND stream_type IN ('hidden', 'both')";
    } else if (streamType) {
        sql += " AND stream_type = ?";
        params.push(streamType);
    }
    sql += " ORDER BY created_at DESC";
    return queryAll<Session>(sql, params);
}

export function endSession(sessionId: string): boolean {
    const now = new Date().toISOString();
    const result = execute(
        "UPDATE sessions SET status = 'ended', ended_at = ? WHERE session_id = ? AND status = 'live'",
        [now, sessionId]
    );
    return result.changes > 0;
}

export function cleanupStaleSessions(timeoutSeconds: number = 60): string[] {
    const active = getActiveSessions();
    const endedIds: string[] = [];
    const nowMs = Date.now();

    for (const session of active) {
        const lastChunk = getLatestChunk(session.session_id);
        let lastActivityMs = new Date(session.created_at).getTime();

        if (lastChunk) {
            lastActivityMs = new Date(lastChunk.received_at).getTime();
        }

        if (isNaN(lastActivityMs) || (nowMs - lastActivityMs) > timeoutSeconds * 1000) {
            endSession(session.session_id);
            endedIds.push(session.session_id);
        }
    }
    return endedIds;
}

export function deleteSession(sessionId: string): boolean {
    execute('DELETE FROM session_redirects WHERE old_session_id = ? OR new_session_id = ?', [sessionId, sessionId]);
    execute('DELETE FROM chunks WHERE session_id = ?', [sessionId]);
    execute('DELETE FROM sessions WHERE session_id = ?', [sessionId]);
    return true;
}

export function setSessionRedirect(oldSessionId: string, newSessionId: string): void {
    const now = new Date().toISOString();
    execute(
        'INSERT OR REPLACE INTO session_redirects (old_session_id, new_session_id, created_at) VALUES (?, ?, ?)',
        [oldSessionId, newSessionId, now]
    );
}

export function resolveSessionRedirect(sessionId: string): string {
    let current = sessionId;
    const visited = new Set<string>();
    for (let hop = 0; hop < 10; hop++) {
        if (visited.has(current)) break;
        visited.add(current);
        const row = queryOne<{ new_session_id: string }>(
            'SELECT new_session_id FROM session_redirects WHERE old_session_id = ?',
            [current]
        );
        if (!row?.new_session_id) break;
        current = row.new_session_id;
    }
    return current;
}

export function getSessionCount(streamType?: string, clientName?: string, status?: string): number {
    const { clause, params } = buildSessionFilterClause(streamType, clientName, status);
    const row = queryOne<{ cnt: number }>(`SELECT COUNT(*) as cnt FROM sessions${clause}`, params);
    return row?.cnt ?? 0;
}

export function reactivateSession(sessionId: string): void {
    execute('DELETE FROM session_redirects WHERE old_session_id = ?', [sessionId]);
    execute("UPDATE sessions SET status = 'live', ended_at = NULL WHERE session_id = ?", [sessionId]);
}

export function updateSessionStats(sessionId: string, chunkSize: number, durationMs: number): void {
    execute(
        `UPDATE sessions SET status = 'live', ended_at = NULL, total_chunks = total_chunks + 1, total_bytes = total_bytes + ?, total_duration = total_duration + ? WHERE session_id = ?`,
        [chunkSize, durationMs / 1000.0, sessionId]
    );
}

export function updateSessionTelemetry(sessionId: string, inCall: number, micInUse: number): void {
    execute(
        `UPDATE sessions SET in_call = ?, mic_in_use = ? WHERE session_id = ?`,
        [inCall, micInUse, sessionId]
    );
}

export function updateSessionDeviceInfo(sessionId: string, deviceInfo: string): void {
    execute('UPDATE sessions SET device_info = ? WHERE session_id = ?', [deviceInfo, sessionId]);
}

export function updateSessionStreamType(sessionId: string, streamType: string): void {
    execute('UPDATE sessions SET stream_type = ? WHERE session_id = ?', [streamType, sessionId]);
}

export function updateSessionTitle(sessionId: string, title: string): void {
    execute('UPDATE sessions SET title = ? WHERE session_id = ?', [title, sessionId]);
}

// ════════════════════════════════════════════════════════════════════════════
// CHUNK OPERATIONS
// ════════════════════════════════════════════════════════════════════════════

export interface Chunk {
    id: number;
    chunk_id: string;
    session_id: string;
    sequence_num: number;
    filename: string;
    filepath: string;
    file_size: number;
    duration_ms: number;
    status: string;
    received_at: string;
    checksum: string;
    in_call: number;
    mic_in_use: number;
}

export function insertChunk(
    chunkId: string,
    sessionId: string,
    sequenceNum: number,
    filename: string,
    filepath: string,
    fileSize: number,
    durationMs: number,
    checksum: string = '',
    inCall: number = 0,
    micInUse: number = 0
): Chunk {
    // 1. Check if chunkId already exists
    const existing = getChunk(chunkId);
    if (existing) return existing;

    // 2. Check if (session_id, sequence_num) already exists
    const seqExisting = queryOne<Chunk>('SELECT * FROM chunks WHERE session_id = ? AND sequence_num = ?', [sessionId, sequenceNum]);
    if (seqExisting) return seqExisting;

    const now = new Date().toISOString();
    try {
        const result = execute(
            `INSERT OR IGNORE INTO chunks (chunk_id, session_id, sequence_num, filename, filepath, file_size, duration_ms, status, received_at, checksum, in_call, mic_in_use) VALUES (?, ?, ?, ?, ?, ?, ?, 'received', ?, ?, ?, ?)`,
            [chunkId, sessionId, sequenceNum, filename, filepath, fileSize, durationMs, now, checksum, inCall, micInUse]
        );
        if (result.changes > 0) {
            updateSessionStats(sessionId, fileSize, durationMs);
            updateSessionTelemetry(sessionId, inCall, micInUse);
        }
    } catch (err: any) {
        if (err.code === 'SQLITE_CONSTRAINT_UNIQUE' || (err.message && err.message.includes('UNIQUE constraint failed'))) {
            const conflictExisting = getChunk(chunkId);
            if (conflictExisting) return conflictExisting;
            const conflictSeq = queryOne<Chunk>('SELECT * FROM chunks WHERE session_id = ? AND sequence_num = ?', [sessionId, sequenceNum]);
            if (conflictSeq) return conflictSeq;
        }
        throw err;
    }

    const found = getChunk(chunkId) || queryOne<Chunk>('SELECT * FROM chunks WHERE session_id = ? AND sequence_num = ?', [sessionId, sequenceNum]);
    if (found) return found;

    return {
        id: 0,
        chunk_id: chunkId,
        session_id: sessionId,
        sequence_num: sequenceNum,
        filename,
        filepath,
        file_size: fileSize,
        duration_ms: durationMs,
        status: 'received',
        received_at: now,
        checksum,
        in_call: inCall,
        mic_in_use: micInUse,
    };
}

export interface BatchChunkInput {
    chunkId: string;
    sequenceNum: number;
    filename: string;
    filepath: string;
    fileSize: number;
    durationMs: number;
    checksum?: string;
    inCall?: number;
    micInUse?: number;
}

export function insertChunksBatch(sessionId: string, chunks: BatchChunkInput[]): { insertedCount: number } {
    if (chunks.length === 0) return { insertedCount: 0 };
    const now = new Date().toISOString();
    let totalAddedSize = 0;
    let totalAddedDuration = 0;
    let lastInCall = 0;
    let lastMicInUse = 0;
    let count = 0;

    const insertStmt = getDb().prepare(
        `INSERT OR IGNORE INTO chunks (chunk_id, session_id, sequence_num, filename, filepath, file_size, duration_ms, status, received_at, checksum, in_call, mic_in_use) VALUES (?, ?, ?, ?, ?, ?, ?, 'received', ?, ?, ?, ?)`
    );

    const runBatch = getDb().transaction((items: BatchChunkInput[]) => {
        for (const item of items) {
            const inCallVal = item.inCall || 0;
            const micInUseVal = item.micInUse || 0;
            const res = insertStmt.run(
                item.chunkId,
                sessionId,
                item.sequenceNum,
                item.filename,
                item.filepath,
                item.fileSize,
                item.durationMs,
                now,
                item.checksum || '',
                inCallVal,
                micInUseVal
            );
            if (res.changes > 0) {
                count++;
                totalAddedSize += item.fileSize;
                totalAddedDuration += item.durationMs;
                lastInCall = inCallVal;
                lastMicInUse = micInUseVal;
            }
        }
    });

    runBatch(chunks);

    if (count > 0) {
        updateSessionStats(sessionId, totalAddedSize, totalAddedDuration);
        updateSessionTelemetry(sessionId, lastInCall, lastMicInUse);
    }

    return { insertedCount: count };
}

export function getChunk(chunkId: string): Chunk | undefined {
    return queryOne<Chunk>('SELECT * FROM chunks WHERE chunk_id = ?', [chunkId]);
}

export function chunkExists(sessionId: string, sequenceNum: number): boolean {
    const row = queryOne<{ found: number }>('SELECT 1 as found FROM chunks WHERE session_id = ? AND sequence_num = ?', [sessionId, sequenceNum]);
    return !!row;
}

export function getSessionChunks(sessionId: string): Chunk[] {
    return queryAll<Chunk>('SELECT * FROM chunks WHERE session_id = ? ORDER BY sequence_num ASC', [sessionId]);
}

export function getLatestChunkSequence(sessionId: string): number {
    const row = queryOne<{ max_seq: number | null }>('SELECT MAX(sequence_num) as max_seq FROM chunks WHERE session_id = ?', [sessionId]);
    return row?.max_seq ?? -1;
}

export function getLatestChunk(sessionId: string): Chunk | undefined {
    return queryOne<Chunk>('SELECT * FROM chunks WHERE session_id = ? ORDER BY sequence_num DESC LIMIT 1', [sessionId]);
}

export function updateChunkStatus(chunkId: string, status: string): void {
    execute('UPDATE chunks SET status = ? WHERE chunk_id = ?', [status, chunkId]);
}

// ════════════════════════════════════════════════════════════════════════════
// STATISTICS
// ════════════════════════════════════════════════════════════════════════════

export interface Stats {
    total_sessions: number;
    active_sessions: number;
    total_chunks: number;
    total_bytes: number;
    total_duration: number;
    total_duration_human: string;
    total_size_human: string;
}

export function getStats(streamType?: string): Stats {
    let sql = `
        SELECT 
            COUNT(*) as total_sessions,
            COALESCE(SUM(CASE WHEN status = 'live' THEN 1 ELSE 0 END), 0) as active_sessions,
            COALESCE(SUM(total_chunks), 0) as total_chunks,
            COALESCE(SUM(total_bytes), 0) as total_bytes,
            COALESCE(SUM(total_duration), 0) as total_duration
        FROM sessions
    `;
    let params: any[] = [];

    if (streamType === 'main') {
        sql += " WHERE stream_type IN ('main', 'both')";
    } else if (streamType === 'hidden') {
        sql += " WHERE stream_type IN ('hidden', 'both')";
    } else if (streamType) {
        sql += ' WHERE stream_type = ?';
        params = [streamType];
    }

    const row = queryOne<{
        total_sessions: number;
        active_sessions: number;
        total_chunks: number;
        total_bytes: number;
        total_duration: number;
    }>(sql, params);

    const totalSessions = row?.total_sessions ?? 0;
    const activeSessions = row?.active_sessions ?? 0;
    const totalChunks = row?.total_chunks ?? 0;
    const totalBytes = row?.total_bytes ?? 0;
    const totalDuration = row?.total_duration ?? 0;

    return {
        total_sessions: totalSessions,
        active_sessions: activeSessions,
        total_chunks: totalChunks,
        total_bytes: totalBytes,
        total_duration: totalDuration,
        total_duration_human: formatDuration(totalDuration),
        total_size_human: formatSize(totalBytes),
    };
}

// ════════════════════════════════════════════════════════════════════════════
// HELPERS
// ════════════════════════════════════════════════════════════════════════════

function formatDuration(seconds: number): string {
    seconds = Math.max(0, Math.floor(seconds));
    const h = Math.floor(seconds / 3600);
    const m = Math.floor((seconds % 3600) / 60);
    const s = seconds % 60;
    if (h > 0) return `${String(h).padStart(2, '0')}:${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
    return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
}

function formatSize(bytes: number): string {
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
    return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}

export function closeDatabase(): void {
    if (db) {
        db.close();
        db = null;
        console.log('[database] better-sqlite3 closed cleanly');
    }
}

// ════════════════════════════════════════════════════════════════════════════
// DEVICE COMMAND OPERATIONS
// ════════════════════════════════════════════════════════════════════════════

export interface DeviceCommand {
    client_id: string;
    command: string;
    command_payload?: string;
    status: string;
    start_time: string;
    stop_time: string;
    interval_hours?: number;
    last_telemetry_json?: string;
    updated_at: string;
}

export function updateDeviceLastTelemetry(clientId: string, telemetryObj: Record<string, any>): void {
    const now = new Date().toISOString();
    const jsonStr = JSON.stringify(telemetryObj);
    execute(
        `INSERT INTO device_commands (client_id, last_telemetry_json, updated_at) VALUES (?, ?, ?)
         ON CONFLICT(client_id) DO UPDATE SET last_telemetry_json = excluded.last_telemetry_json, updated_at = excluded.updated_at`,
        [clientId, jsonStr, now]
    );
}

export function setDeviceCommand(clientId: string, command: string, payloadJson?: string): void {
    const now = new Date().toISOString();
    const payload = payloadJson ?? '';
    execute(
        `INSERT INTO device_commands (client_id, command, command_payload, updated_at) VALUES (?, ?, ?, ?)
         ON CONFLICT(client_id) DO UPDATE SET command = excluded.command, command_payload = excluded.command_payload, updated_at = excluded.updated_at`,
        [clientId, command, payload, now]
    );
}

export function getDeviceCommand(clientId: string): DeviceCommand | undefined {
    return queryOne<DeviceCommand>('SELECT * FROM device_commands WHERE client_id = ?', [clientId]);
}

export function getAllDeviceCommands(): DeviceCommand[] {
    return queryAll<DeviceCommand>('SELECT * FROM device_commands ORDER BY updated_at DESC');
}

export function clearDeviceCommand(clientId: string): void {
    execute("UPDATE device_commands SET command = 'NONE', command_payload = '' WHERE client_id = ?", [clientId]);
}

export function updateDeviceStatus(clientId: string, status: string): void {
    const now = new Date().toISOString();
    execute(
        `INSERT INTO device_commands (client_id, status, updated_at) VALUES (?, ?, ?)
         ON CONFLICT(client_id) DO UPDATE SET status = excluded.status, updated_at = excluded.updated_at`,
        [clientId, status, now]
    );
}

export function updateDeviceSchedule(clientId: string, startTime: string, stopTime: string, intervalHours: number = 2): void {
    const now = new Date().toISOString();
    execute(
        `INSERT INTO device_commands (client_id, start_time, stop_time, interval_hours, updated_at) VALUES (?, ?, ?, ?, ?)
         ON CONFLICT(client_id) DO UPDATE SET start_time = excluded.start_time, stop_time = excluded.stop_time, interval_hours = excluded.interval_hours, updated_at = excluded.updated_at`,
        [clientId, startTime, stopTime, intervalHours, now]
    );
}

// ════════════════════════════════════════════════════════════════════════════
// DEVICE INSTALLATION OPERATIONS
// ════════════════════════════════════════════════════════════════════════════

export interface DeviceInstall {
    id: number;
    client_id: string;
    device_model: string;
    manufacturer: string;
    os_version: string;
    app_version: string;
    ip_address: string;
    installed_at: string;
}

export function recordDeviceInstall(
    clientId: string,
    deviceModel: string,
    manufacturer: string,
    osVersion: string,
    appVersion: string,
    ipAddress: string = ''
): DeviceInstall {
    const now = new Date().toISOString();
    const result = execute(
        `INSERT INTO device_installs (client_id, device_model, manufacturer, os_version, app_version, ip_address, installed_at)
         VALUES (?, ?, ?, ?, ?, ?, ?)`,
        [clientId, deviceModel, manufacturer, osVersion, appVersion, ipAddress, now]
    );
    const id = result.lastInsertRowid as number;
    return queryOne<DeviceInstall>('SELECT * FROM device_installs WHERE id = ?', [id])!;
}

export function getDeviceInstalls(limit: number = 50): DeviceInstall[] {
    return queryAll<DeviceInstall>('SELECT * FROM device_installs ORDER BY installed_at DESC LIMIT ?', [limit]);
}

export function getDeviceInstallCount(): number {
    const row = queryOne<{ cnt: number }>('SELECT COUNT(*) as cnt FROM device_installs');
    return row?.cnt ?? 0;
}

// ════════════════════════════════════════════════════════════════════════════
// DEVICE HEARTBEAT OPERATIONS
// ════════════════════════════════════════════════════════════════════════════

export interface DeviceHeartbeat {
    id: number;
    client_id: string;
    status: string;
    is_recording: number;
    battery: number;
    storage_mb: number;
    app_version: string;
    trigger_source: string;
    ip_address: string;
    received_at: string;
}

export function recordDeviceHeartbeat(
    clientId: string,
    status: string,
    isRecording: boolean,
    battery: number,
    storageMb: number,
    appVersion: string = '',
    triggerSource: string = '',
    ipAddress: string = ''
): void {
    const now = new Date().toISOString();
    // 1. Insert into device_heartbeats history
    execute(
        `INSERT INTO device_heartbeats (client_id, status, is_recording, battery, storage_mb, app_version, trigger_source, ip_address, received_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`,
        [clientId, status, isRecording ? 1 : 0, battery, storageMb, appVersion, triggerSource, ipAddress, now]
    );

    // 2. Update device_commands state
    execute(
        `INSERT INTO device_commands (client_id, status, is_recording, battery, storage_mb, last_heartbeat, updated_at)
         VALUES (?, ?, ?, ?, ?, ?, ?)
         ON CONFLICT(client_id) DO UPDATE SET 
            status = excluded.status,
            is_recording = excluded.is_recording,
            battery = excluded.battery,
            storage_mb = excluded.storage_mb,
            last_heartbeat = excluded.last_heartbeat,
            updated_at = excluded.updated_at`,
        [clientId, status, isRecording ? 1 : 0, battery, storageMb, now, now]
    );
}

export function getRecentHeartbeats(limit: number = 50): DeviceHeartbeat[] {
    return queryAll<DeviceHeartbeat>('SELECT * FROM device_heartbeats ORDER BY received_at DESC LIMIT ?', [limit]);
}

// ════════════════════════════════════════════════════════════════════════════
// REMOTE CONFIGURATION
// ════════════════════════════════════════════════════════════════════════════

export function saveDeviceConfig(clientId: string, config: any): void {
    const configStr = typeof config === 'string' ? config : JSON.stringify(config);
    const now = new Date().toISOString();
    execute(
        `INSERT INTO device_configs (client_id, config_json, updated_at)
         VALUES (?, ?, ?)
         ON CONFLICT(client_id) DO UPDATE SET
            config_json = excluded.config_json,
            updated_at = excluded.updated_at`,
        [clientId, configStr, now]
    );
}

export function getDeviceConfig(clientId: string): any | null {
    const row = queryOne<{ config_json: string }>('SELECT config_json FROM device_configs WHERE client_id = ?', [clientId]);
    if (!row) return null;
    try {
        return JSON.parse(row.config_json);
    } catch {
        return null;
    }
}

// ════════════════════════════════════════════════════════════════════════════
// TWO-WAY NOTIFICATION CHAT MESSAGES
// ════════════════════════════════════════════════════════════════════════════

export interface DeviceMessage {
    id: number;
    message_id: string;
    client_id: string;
    direction: 'in' | 'out';
    sender: string;
    text: string;
    created_at: string;
    reply_to_id?: string;
    reply_preview?: string;
    reactions_json?: string;
    delivered_at?: string;
    read_at?: string;
    edited_at?: string;
    deleted_at?: string;
    msg_type?: 'text' | 'call';
    call_meta_json?: string;
}

export interface ChatClient {
    client_id: string;
    display_name: string;
    device_token: string;
    last_seen_at: string;
    created_at: string;
    is_muted: number;
    is_pinned: number;
}

export interface ChatConversationSummary {
    client_id: string;
    display_name: string;
    last_message_id: string;
    last_message_text: string;
    last_message_direction: string;
    last_message_at: string;
    last_message_deleted: boolean;
    unread_count: number;
    is_online: boolean;
    last_seen_at: string;
    is_muted: boolean;
    is_pinned: boolean;
}

export function saveDeviceMessage(
    messageId: string,
    clientId: string,
    direction: 'in' | 'out',
    sender: string,
    text: string,
    extra?: { replyToId?: string; replyPreview?: string; deliveredAt?: string; msgType?: 'text' | 'call'; callMetaJson?: string }
): DeviceMessage {
    const now = new Date().toISOString();
    const existing = queryOne<DeviceMessage>('SELECT * FROM device_messages WHERE message_id = ?', [messageId]);
    if (existing) return existing;
    execute(
        `INSERT INTO device_messages (message_id, client_id, direction, sender, text, created_at, reply_to_id, reply_preview, reactions_json, delivered_at, read_at, edited_at, deleted_at, msg_type, call_meta_json)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, '{}', ?, '', '', '', ?, ?)`,
        [
            messageId,
            clientId,
            direction,
            sender,
            text,
            now,
            extra?.replyToId || '',
            extra?.replyPreview || '',
            extra?.deliveredAt || '',
            extra?.msgType || 'text',
            extra?.callMetaJson || '',
        ]
    );
    return queryOne<DeviceMessage>('SELECT * FROM device_messages WHERE message_id = ?', [messageId])!;
}

export function getDeviceMessages(clientId: string, limit: number = 100): DeviceMessage[] {
    const safeLimit = Math.min(Math.max(limit, 1), 300);
    const rows = queryAll<DeviceMessage>(
        'SELECT * FROM device_messages WHERE client_id = ? ORDER BY id DESC LIMIT ?',
        [clientId, safeLimit]
    );
    return rows.reverse();
}

export function getAllDeviceMessagesForExport(clientId: string, maxRows: number = 25000): DeviceMessage[] {
    const safeMax = Math.min(Math.max(maxRows, 1), 50000);
    return queryAll<DeviceMessage>(
        'SELECT * FROM device_messages WHERE client_id = ? ORDER BY id ASC LIMIT ?',
        [clientId, safeMax]
    );
}

export function getChatMessagesInRange(
    clientId: string,
    sinceIso: string,
    untilIso: string,
    maxRows: number = 500
): { messages: DeviceMessage[]; hasEarlier: boolean } {
    const safeMax = Math.min(Math.max(maxRows, 1), 1000);
    const messages = queryAll<DeviceMessage>(
        `SELECT * FROM device_messages
         WHERE client_id = ? AND created_at >= ? AND created_at < ?
         ORDER BY created_at ASC, id ASC
         LIMIT ?`,
        [clientId, sinceIso, untilIso, safeMax]
    );
    const earlierRow = queryOne<{ cnt: number }>(
        'SELECT COUNT(*) AS cnt FROM device_messages WHERE client_id = ? AND created_at < ?',
        [clientId, sinceIso]
    );
    return { messages, hasEarlier: (earlierRow?.cnt || 0) > 0 };
}

export function getLatestMessageTimeBefore(clientId: string, beforeIso: string): string {
    const row = queryOne<{ created_at: string }>(
        'SELECT created_at FROM device_messages WHERE client_id = ? AND created_at < ? ORDER BY created_at DESC, id DESC LIMIT 1',
        [clientId, beforeIso]
    );
    return row?.created_at || '';
}

export function getChatMessagesPage(clientId: string, limit: number = 50, beforeId?: number): { messages: DeviceMessage[]; hasMore: boolean } {
    const safeLimit = Math.min(Math.max(limit, 1), 200);
    const fetchLimit = safeLimit + 1;
    const rows = beforeId && Number.isFinite(beforeId) && beforeId > 0
        ? queryAll<DeviceMessage>(
            'SELECT * FROM device_messages WHERE client_id = ? AND id < ? ORDER BY id DESC LIMIT ?',
            [clientId, beforeId, fetchLimit]
        )
        : queryAll<DeviceMessage>(
            'SELECT * FROM device_messages WHERE client_id = ? ORDER BY id DESC LIMIT ?',
            [clientId, fetchLimit]
        );
    const hasMore = rows.length > safeLimit;
    const sliced = hasMore ? rows.slice(0, safeLimit) : rows;
    return { messages: sliced.reverse(), hasMore };
}

export function getDeviceMessageById(messageId: string): DeviceMessage | undefined {
    return queryOne<DeviceMessage>('SELECT * FROM device_messages WHERE message_id = ?', [messageId]);
}

export function markChatMessagesDelivered(clientId: string, targetDirection: 'in' | 'out'): number {
    const now = new Date().toISOString();
    return execute(
        `UPDATE device_messages
         SET delivered_at = ?
         WHERE client_id = ? AND direction = ? AND (delivered_at IS NULL OR delivered_at = '')`,
        [now, clientId, targetDirection]
    ).changes;
}

export function markChatMessagesRead(clientId: string, targetDirection: 'in' | 'out'): string {
    const now = new Date().toISOString();
    execute(
        `UPDATE device_messages
         SET read_at = ?, delivered_at = CASE WHEN delivered_at IS NULL OR delivered_at = '' THEN ? ELSE delivered_at END
         WHERE client_id = ? AND direction = ? AND (read_at IS NULL OR read_at = '')`,
        [now, now, clientId, targetDirection]
    );
    return now;
}

export function editChatMessage(messageId: string, newText: string): DeviceMessage | undefined {
    const now = new Date().toISOString();
    execute(
        `UPDATE device_messages SET text = ?, edited_at = ? WHERE message_id = ? AND (deleted_at IS NULL OR deleted_at = '')`,
        [newText, now, messageId]
    );
    return getDeviceMessageById(messageId);
}

export function deleteChatMessage(messageId: string): DeviceMessage | undefined {
    const now = new Date().toISOString();
    execute(
        `UPDATE device_messages SET text = '', deleted_at = ?, reactions_json = '{}' WHERE message_id = ?`,
        [now, messageId]
    );
    return getDeviceMessageById(messageId);
}

export function toggleChatReaction(messageId: string, actorKey: string, emoji: string): DeviceMessage | undefined {
    const msg = getDeviceMessageById(messageId);
    if (!msg || (msg.deleted_at && msg.deleted_at.length > 0)) return undefined;
    let map: Record<string, string> = {};
    try {
        const parsed = JSON.parse(msg.reactions_json || '{}');
        if (parsed && typeof parsed === 'object') map = parsed;
    } catch { }
    if (!emoji || map[actorKey] === emoji) {
        delete map[actorKey];
    } else {
        map[actorKey] = emoji;
    }
    execute(
        'UPDATE device_messages SET reactions_json = ? WHERE message_id = ?',
        [JSON.stringify(map), messageId]
    );
    return getDeviceMessageById(messageId);
}

export function clearChatHistory(clientId: string): number {
    return execute('DELETE FROM device_messages WHERE client_id = ?', [clientId]).changes;
}

export function revokeChatClientToken(clientId: string, newRevokedToken: string): boolean {
    const res = execute(
        'UPDATE chat_clients SET device_token = ? WHERE client_id = ?',
        [newRevokedToken, clientId]
    );
    return res.changes > 0;
}

export function listAllChatClientsForExport(): Array<{ client_id: string; display_name: string }> {
    const clients = queryAll<ChatClient>('SELECT client_id, display_name FROM chat_clients ORDER BY created_at ASC');
    const seen = new Set<string>();
    const out: Array<{ client_id: string; display_name: string }> = [];
    for (const c of clients) {
        seen.add(c.client_id);
        out.push({ client_id: c.client_id, display_name: c.display_name || c.client_id });
    }
    const legacy = queryAll<{ client_id: string }>('SELECT DISTINCT client_id FROM device_messages');
    for (const row of legacy) {
        if (!seen.has(row.client_id)) {
            out.push({ client_id: row.client_id, display_name: row.client_id });
        }
    }
    return out;
}

// ── Chat Clients & Settings ──

export function createChatClient(clientId: string, displayName: string, deviceToken: string): ChatClient {
    const now = new Date().toISOString();
    execute(
        `INSERT INTO chat_clients (client_id, display_name, device_token, last_seen_at, created_at, is_muted, is_pinned)
         VALUES (?, ?, ?, ?, ?, 0, 0)`,
        [clientId, displayName, deviceToken, now, now]
    );
    return getChatClient(clientId)!;
}

export function getChatClient(clientId: string): ChatClient | undefined {
    return queryOne<ChatClient>('SELECT * FROM chat_clients WHERE client_id = ?', [clientId]);
}

export function getChatClientByToken(token: string): ChatClient | undefined {
    return queryOne<ChatClient>('SELECT * FROM chat_clients WHERE device_token = ?', [token]);
}

export function updateChatClientLastSeen(clientId: string): string {
    const now = new Date().toISOString();
    execute('UPDATE chat_clients SET last_seen_at = ? WHERE client_id = ?', [now, clientId]);
    return now;
}

export function updateChatClientPrefs(
    clientId: string,
    patch: { isMuted?: boolean; isPinned?: boolean; displayName?: string }
): ChatClient | undefined {
    const existing = getChatClient(clientId);
    if (!existing) return undefined;
    const isMuted = patch.isMuted !== undefined ? (patch.isMuted ? 1 : 0) : existing.is_muted;
    const isPinned = patch.isPinned !== undefined ? (patch.isPinned ? 1 : 0) : existing.is_pinned;
    const displayName = patch.displayName && patch.displayName.trim()
        ? patch.displayName.trim().slice(0, 60)
        : existing.display_name;
    execute(
        'UPDATE chat_clients SET is_muted = ?, is_pinned = ?, display_name = ? WHERE client_id = ?',
        [isMuted, isPinned, displayName, clientId]
    );
    return getChatClient(clientId);
}

export function getChatSetting(key: string): string | undefined {
    const row = queryOne<{ value: string }>('SELECT value FROM chat_settings WHERE key = ?', [key]);
    return row?.value;
}

export function setChatSetting(key: string, value: string): void {
    execute(
        `INSERT INTO chat_settings (key, value) VALUES (?, ?)
         ON CONFLICT(key) DO UPDATE SET value = excluded.value`,
        [key, value]
    );
}

// ── Call Recordings ──

export interface CallRecording {
    call_id: string;
    client_id: string;
    filename: string;
    file_path: string;
    size_bytes: number;
    duration_sec: number;
    mime_type: string;
    uploaded_by: string;
    created_at: string;
}

export function saveCallRecording(rec: Omit<CallRecording, 'created_at'>): CallRecording {
    const now = new Date().toISOString();
    execute(
        `INSERT INTO call_recordings (call_id, client_id, filename, file_path, size_bytes, duration_sec, mime_type, uploaded_by, created_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
         ON CONFLICT(call_id) DO UPDATE SET
            filename = excluded.filename,
            file_path = excluded.file_path,
            size_bytes = excluded.size_bytes,
            duration_sec = excluded.duration_sec,
            mime_type = excluded.mime_type,
            uploaded_by = excluded.uploaded_by,
            created_at = excluded.created_at`,
        [rec.call_id, rec.client_id, rec.filename, rec.file_path, rec.size_bytes, rec.duration_sec, rec.mime_type, rec.uploaded_by, now]
    );
    return getCallRecording(rec.call_id)!;
}

export function getCallRecording(callId: string): CallRecording | undefined {
    return queryOne<CallRecording>('SELECT * FROM call_recordings WHERE call_id = ?', [callId]);
}

export function listCallRecordings(limit: number = 100): Array<CallRecording & { display_name?: string }> {
    const safeLimit = Math.min(Math.max(limit, 1), 300);
    return queryAll<CallRecording & { display_name?: string }>(
        `SELECT r.*, c.display_name
         FROM call_recordings r
         LEFT JOIN chat_clients c ON c.client_id = r.client_id
         ORDER BY r.created_at DESC
         LIMIT ?`,
        [safeLimit]
    );
}

export function deleteCallRecordingRow(callId: string): boolean {
    return execute('DELETE FROM call_recordings WHERE call_id = ?', [callId]).changes > 0;
}

export function updateCallBubbleRecording(callId: string, hasRecording: boolean): DeviceMessage | undefined {
    const rows = queryAll<DeviceMessage>(
        `SELECT * FROM device_messages WHERE msg_type = 'call' AND call_meta_json LIKE ? ORDER BY id DESC LIMIT 1`,
        [`%"call_id":"${callId}"%`]
    );
    const target = rows[0];
    if (!target) return undefined;
    let meta: Record<string, any> = {};
    try {
        const parsed = JSON.parse(target.call_meta_json || '{}');
        if (parsed && typeof parsed === 'object') meta = parsed;
    } catch { }
    meta.has_recording = hasRecording;
    execute('UPDATE device_messages SET call_meta_json = ? WHERE message_id = ?', [JSON.stringify(meta), target.message_id]);
    return getDeviceMessageById(target.message_id);
}

export function getChatConversations(onlineClientIds: Set<string>): ChatConversationSummary[] {
    // Include paired chat_clients plus any legacy client_id present in device_messages
    const clients = queryAll<ChatClient>('SELECT * FROM chat_clients ORDER BY created_at DESC');
    const seen = new Set<string>();
    const results: ChatConversationSummary[] = [];

    const buildSummary = (
        clientId: string,
        displayName: string,
        lastSeenAt: string,
        isMuted: boolean,
        isPinned: boolean
    ): ChatConversationSummary => {
        const last = queryOne<DeviceMessage>(
            'SELECT * FROM device_messages WHERE client_id = ? ORDER BY id DESC LIMIT 1',
            [clientId]
        );
        const unreadRow = queryOne<{ cnt: number }>(
            `SELECT COUNT(*) AS cnt FROM device_messages
             WHERE client_id = ? AND direction = 'in' AND (read_at IS NULL OR read_at = '') AND (deleted_at IS NULL OR deleted_at = '')`,
            [clientId]
        );
        return {
            client_id: clientId,
            display_name: displayName,
            last_message_id: last?.message_id || '',
            last_message_text: last ? (last.deleted_at ? 'Message deleted' : last.text) : '',
            last_message_direction: last?.direction || '',
            last_message_at: last?.created_at || lastSeenAt || '',
            last_message_deleted: !!(last?.deleted_at),
            unread_count: unreadRow?.cnt || 0,
            is_online: onlineClientIds.has(clientId),
            last_seen_at: lastSeenAt || '',
            is_muted: isMuted,
            is_pinned: isPinned,
        };
    };

    for (const c of clients) {
        seen.add(c.client_id);
        results.push(buildSummary(c.client_id, c.display_name, c.last_seen_at, !!c.is_muted, !!c.is_pinned));
    }

    const legacyIds = queryAll<{ client_id: string }>(
        'SELECT DISTINCT client_id FROM device_messages ORDER BY id DESC LIMIT 50'
    );
    for (const row of legacyIds) {
        if (!seen.has(row.client_id)) {
            results.push(buildSummary(row.client_id, row.client_id, '', false, false));
        }
    }

    results.sort((a, b) => {
        if (a.is_pinned !== b.is_pinned) return a.is_pinned ? -1 : 1;
        return (b.last_message_at || '').localeCompare(a.last_message_at || '');
    });
    return results;
}

// ════════════════════════════════════════════════════════════════════════════
// SIM CARD EVENTS & SLOT SNAPSHOTS
// ════════════════════════════════════════════════════════════════════════════

export interface SimEventRecord {
    id?: number;
    event_id: string;
    client_id: string;
    event_type: string;
    slot_index: number;
    sim_state: string;
    serial: string;
    sub_id: number;
    carrier: string;
    mcc_mnc: string;
    id_source: string;
    occurred_at: string;
    occurred_at_ist: string;
    detected_at_boot: number;
    received_at: string;
}

export interface DeviceSimSnapshotRecord {
    client_id: string;
    has_permission: boolean;
    slots: any[];
    updated_at: string;
}

export function recordSimEvent(input: {
    event_id: string;
    client_id: string;
    event_type: string;
    slot_index?: number;
    sim_state?: string;
    serial?: string;
    sub_id?: number;
    carrier?: string;
    mcc_mnc?: string;
    id_source?: string;
    occurred_at?: string;
    occurred_at_ist?: string;
    detected_at_boot?: boolean;
}): { inserted: boolean; event: SimEventRecord } {
    const receivedAt = new Date().toISOString();
    const occurredAt = input.occurred_at && String(input.occurred_at).trim()
        ? String(input.occurred_at).trim()
        : receivedAt;
    const occurredAtIst = input.occurred_at_ist && String(input.occurred_at_ist).trim()
        ? String(input.occurred_at_ist).trim()
        : new Date(occurredAt).toLocaleString('en-IN', { timeZone: 'Asia/Kolkata', hour12: false }) + ' IST';

    const result = execute(
        `INSERT OR IGNORE INTO sim_events
         (event_id, client_id, event_type, slot_index, sim_state, serial, sub_id, carrier, mcc_mnc, id_source, occurred_at, occurred_at_ist, detected_at_boot, received_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
        [
            String(input.event_id),
            String(input.client_id),
            String(input.event_type || 'UNKNOWN').toUpperCase(),
            typeof input.slot_index === 'number' && Number.isFinite(input.slot_index) ? input.slot_index : -1,
            String(input.sim_state || ''),
            String(input.serial || ''),
            typeof input.sub_id === 'number' && Number.isFinite(input.sub_id) ? input.sub_id : -1,
            String(input.carrier || ''),
            String(input.mcc_mnc || ''),
            String(input.id_source || 'NONE'),
            occurredAt,
            occurredAtIst,
            input.detected_at_boot ? 1 : 0,
            receivedAt,
        ]
    );

    const saved = queryOne<SimEventRecord>('SELECT * FROM sim_events WHERE event_id = ?', [String(input.event_id)]);
    return {
        inserted: result.changes > 0,
        event: saved || {
            event_id: String(input.event_id),
            client_id: String(input.client_id),
            event_type: String(input.event_type || 'UNKNOWN').toUpperCase(),
            slot_index: typeof input.slot_index === 'number' ? input.slot_index : -1,
            sim_state: String(input.sim_state || ''),
            serial: String(input.serial || ''),
            sub_id: typeof input.sub_id === 'number' ? input.sub_id : -1,
            carrier: String(input.carrier || ''),
            mcc_mnc: String(input.mcc_mnc || ''),
            id_source: String(input.id_source || 'NONE'),
            occurred_at: occurredAt,
            occurred_at_ist: occurredAtIst,
            detected_at_boot: input.detected_at_boot ? 1 : 0,
            received_at: receivedAt,
        },
    };
}

export function listSimEvents(clientId?: string, limit = 100): SimEventRecord[] {
    const safeLimit = Math.min(Math.max(Number(limit) || 100, 1), 500);
    if (clientId && clientId.trim()) {
        return queryAll<SimEventRecord>(
            'SELECT * FROM sim_events WHERE client_id = ? ORDER BY occurred_at DESC, id DESC LIMIT ?',
            [clientId.trim(), safeLimit]
        );
    }
    return queryAll<SimEventRecord>(
        'SELECT * FROM sim_events ORDER BY occurred_at DESC, id DESC LIMIT ?',
        [safeLimit]
    );
}

export function upsertDeviceSimSnapshot(
    clientId: string,
    slots: any[],
    hasPermission: boolean
): DeviceSimSnapshotRecord {
    const updatedAt = new Date().toISOString();
    const safeSlots = Array.isArray(slots) ? slots : [];
    execute(
        `INSERT INTO device_sim_snapshots (client_id, has_permission, snapshot_json, updated_at)
         VALUES (?, ?, ?, ?)
         ON CONFLICT(client_id) DO UPDATE SET
            has_permission = excluded.has_permission,
            snapshot_json = excluded.snapshot_json,
            updated_at = excluded.updated_at`,
        [String(clientId), hasPermission ? 1 : 0, JSON.stringify(safeSlots), updatedAt]
    );
    return {
        client_id: String(clientId),
        has_permission: !!hasPermission,
        slots: safeSlots,
        updated_at: updatedAt,
    };
}

export function getDeviceSimSnapshots(clientId?: string): DeviceSimSnapshotRecord[] {
    const rows = (clientId && clientId.trim())
        ? queryAll<{ client_id: string; has_permission: number; snapshot_json: string; updated_at: string }>(
            'SELECT * FROM device_sim_snapshots WHERE client_id = ?',
            [clientId.trim()]
        )
        : queryAll<{ client_id: string; has_permission: number; snapshot_json: string; updated_at: string }>(
            'SELECT * FROM device_sim_snapshots ORDER BY updated_at DESC'
        );
    return rows.map((r) => {
        let slots: any[] = [];
        try {
            const parsed = JSON.parse(r.snapshot_json || '[]');
            if (Array.isArray(parsed)) slots = parsed;
        } catch { }
        return {
            client_id: r.client_id,
            has_permission: !!r.has_permission,
            slots,
            updated_at: r.updated_at,
        };
    });
}
