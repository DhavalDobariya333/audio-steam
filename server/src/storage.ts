/**
 * storage.ts — Disk storage manager for audio sessions.
 *
 * Directory structure per session:
 *   public/storage/sessions/:session_id/
 *     ├── raw/       ← Incoming audio chunks from broadcaster
 *     └── hls/       ← FFmpeg-generated .m3u8 + .ts segments
 *
 * Handles:
 *   - Directory creation
 *   - Chunk saving to /raw/
 *   - Full session deletion (rm -rf)
 *   - Disk space monitoring
 */

import fs from 'fs';
import path from 'path';
import { STORAGE_ROOT, DEVICE_STORAGE_ROOT } from './config';

// ════════════════════════════════════════════════════════════════════════════
// INITIALIZATION
// ════════════════════════════════════════════════════════════════════════════

export function ensureStorageRoot(): void {
    fs.mkdirSync(STORAGE_ROOT, { recursive: true });
    fs.mkdirSync(DEVICE_STORAGE_ROOT, { recursive: true });
    console.log(`[storage] Root: ${STORAGE_ROOT} (Devices: ${DEVICE_STORAGE_ROOT})`);
}

// ════════════════════════════════════════════════════════════════════════════
// SESSION DIRECTORIES
// ════════════════════════════════════════════════════════════════════════════

export function getSessionDir(sessionId: string): string {
    return path.join(STORAGE_ROOT, sessionId);
}

export function getRawDir(sessionId: string): string {
    return path.join(STORAGE_ROOT, sessionId, 'raw');
}

export function getHlsDir(sessionId: string): string {
    return path.join(STORAGE_ROOT, sessionId, 'hls');
}

export function createSessionDirs(sessionId: string): { raw: string; hls: string } {
    const rawDir = getRawDir(sessionId);
    const hlsDir = getHlsDir(sessionId);
    fs.mkdirSync(rawDir, { recursive: true });
    fs.mkdirSync(hlsDir, { recursive: true });
    return { raw: rawDir, hls: hlsDir };
}

// ════════════════════════════════════════════════════════════════════════════
// TELEMETRY FILE STORAGE (SESSION + DEVICE)
// ════════════════════════════════════════════════════════════════════════════

export interface TelemetryFileInfo {
    name: string;
    size: number;
    modified: string;
}

/** Sanitize a directory segment such as client_id or session_id for safe path usage. */
export function sanitizeStorageSegment(raw: string, fallback: string = 'unknown'): string {
    const clean = path.basename(String(raw || '').trim()).replace(/[^A-Za-z0-9_.-]/g, '_');
    if (!clean || clean === '.' || clean === '..') return fallback;
    return clean;
}

/** Validate and sanitize a telemetry archive filename (.txt, .txt.gz, .jsonl, .jsonl.gz). */
export function sanitizeTelemetryFilename(raw: string): string | null {
    const clean = path.basename(String(raw || '').trim()).replace(/[^A-Za-z0-9_.-]/g, '_');
    if (!clean || clean === '.' || clean === '..') return null;
    if (!/\.(txt\.gz|jsonl\.gz|txt|jsonl)$/i.test(clean)) return null;
    return clean;
}

export function getSessionTelemetryDir(sessionId: string): string {
    return path.join(STORAGE_ROOT, sanitizeStorageSegment(sessionId), 'telemetry');
}

export function getDeviceTelemetryDir(clientId: string): string {
    return path.join(DEVICE_STORAGE_ROOT, sanitizeStorageSegment(clientId), 'telemetry');
}

/**
 * Save a telemetry archive buffer into telemetryDir safely.
 * Removes any superseded *_live.txt.gz snapshot when the final sealed hour file arrives.
 */
export async function saveTelemetryBuffer(
    telemetryDir: string,
    rawFilename: string,
    buffer: Buffer
): Promise<{ filename: string; filepath: string; size: number }> {
    const safeFilename = sanitizeTelemetryFilename(rawFilename);
    if (!safeFilename) {
        throw new Error(`Invalid telemetry filename: ${rawFilename}`);
    }
    await fs.promises.mkdir(telemetryDir, { recursive: true });
    const resolvedDir = path.resolve(telemetryDir);
    const destPath = path.resolve(telemetryDir, safeFilename);
    if (!destPath.startsWith(`${resolvedDir}${path.sep}`)) {
        throw new Error('Telemetry path traversal blocked');
    }
    await fs.promises.writeFile(destPath, buffer);

    if (!/_live\.(txt\.gz|jsonl\.gz)$/i.test(safeFilename)) {
        const sealedMatch = safeFilename.match(/^(telemetry_[0-9_-]+)\.(txt\.gz|jsonl\.gz)$/i);
        if (sealedMatch) {
            const liveSibling = path.resolve(telemetryDir, `${sealedMatch[1]}_live.${sealedMatch[2]}`);
            if (liveSibling.startsWith(`${resolvedDir}${path.sep}`) && fs.existsSync(liveSibling)) {
                try {
                    await fs.promises.unlink(liveSibling);
                } catch { /* ignore */ }
            }
        }
    }

    return {
        filename: safeFilename,
        filepath: destPath,
        size: buffer.length,
    };
}

/** List telemetry archives inside telemetryDir, newest filename first. */
export async function listTelemetryFiles(telemetryDir: string): Promise<TelemetryFileInfo[]> {
    if (!fs.existsSync(telemetryDir)) return [];
    const fileNames = await fs.promises.readdir(telemetryDir);
    const files: TelemetryFileInfo[] = [];
    for (const name of fileNames) {
        const fullPath = path.join(telemetryDir, name);
        try {
            const st = await fs.promises.stat(fullPath);
            if (st.isFile()) {
                files.push({
                    name,
                    size: st.size,
                    modified: st.mtime.toISOString(),
                });
            }
        } catch { /* ignore */ }
    }
    files.sort((a, b) => b.name.localeCompare(a.name));
    return files;
}

/** Resolve a telemetry filename safely inside telemetryDir, returning null if invalid or missing. */
export function resolveTelemetryFilePath(telemetryDir: string, rawFilename: string): string | null {
    const safeFilename = sanitizeTelemetryFilename(rawFilename);
    if (!safeFilename) return null;
    const resolvedDir = path.resolve(telemetryDir);
    const filePath = path.resolve(telemetryDir, safeFilename);
    if (!filePath.startsWith(`${resolvedDir}${path.sep}`)) return null;
    if (!fs.existsSync(filePath)) return null;
    return filePath;
}

// ════════════════════════════════════════════════════════════════════════════
// CHUNK STORAGE & AUDIO HEADER VALIDATION
// ════════════════════════════════════════════════════════════════════════════

/**
 * Validate that a raw audio chunk buffer is non-empty and begins with a
 * recognizable audio container or valid ADTS AAC frame.
 */
export function validateAudioChunkBuffer(buffer: Buffer, _filename: string = ''): { valid: boolean; reason?: string } {
    if (!buffer || buffer.length === 0) {
        return { valid: false, reason: 'empty buffer (0 bytes)' };
    }
    if (buffer.length < 7) {
        return { valid: false, reason: `buffer too small (${buffer.length} bytes)` };
    }

    // Known container magic headers (WAV, OGG, ID3-tagged MP3/AAC, MP4/M4A)
    const head4 = buffer.subarray(0, 4).toString('ascii');
    if (head4 === 'RIFF') {
        return buffer.length >= 44 ? { valid: true } : { valid: false, reason: 'truncated WAV header' };
    }
    if (head4 === 'OggS') {
        return { valid: true };
    }
    if (buffer.subarray(0, 3).toString('ascii') === 'ID3') {
        return { valid: true };
    }
    if (buffer.length >= 12 && buffer.subarray(4, 8).toString('ascii') === 'ftyp') {
        return { valid: true };
    }

    // Scan the leading bytes for an ADTS AAC (layer == 00) or MPEG audio syncword
    const scanLimit = Math.min(buffer.length - 2, 64);
    for (let i = 0; i <= scanLimit; i++) {
        if (buffer[i] === 0xFF && (buffer[i + 1] & 0xF0) === 0xF0) {
            const layer = (buffer[i + 1] & 0x06) >> 1;
            if (layer === 0) {
                if (i + 7 > buffer.length) continue;
                const frameLen =
                    ((buffer[i + 3] & 0x03) << 11) |
                    (buffer[i + 4] << 3) |
                    ((buffer[i + 5] & 0xE0) >> 5);
                if (frameLen >= 7 && i + frameLen <= buffer.length) {
                    return { valid: true };
                }
            } else if (buffer.length >= 16) {
                // Non-ADTS MPEG audio frame (e.g. MP3)
                return { valid: true };
            }
        }
    }

    return { valid: false, reason: 'no valid ADTS or audio container header found' };
}

/**
 * Save an audio chunk to the session's raw directory.
 * Returns the saved file path and metadata.
 */
export function saveChunk(
    sessionId: string,
    sequenceNum: number,
    buffer: Buffer,
    originalFilename: string = ''
): { filepath: string; filename: string; fileSize: number } {
    const rawDir = getRawDir(sessionId);
    fs.mkdirSync(rawDir, { recursive: true });

    // Preserve human-readable chunk filename with date & telemetry.
    // COMPATIBILITY: supports ALL APK filename schemes —
    //   Old APK:  chunk_<millis>_hidden_<telemetry>.aac
    //   New APK:  chunk_<date>_<telemetry>.dat  (AAC content, disguised ext)
    // Any unexpected extension is normalized to .aac, and the base name is
    // sanitized so odd characters can never break disk paths or HLS.
    let ext = path.extname(originalFilename) || '.aac';
    const isDisguised = (ext === '.dat' || ext === '.tmp' || ext === '.bin' || ext === '.enc');
    if (isDisguised || !/^\.(aac|mp3|wav|m4a|ogg)$/i.test(ext)) {
        ext = '.aac';
    }
    let filename: string;
    if (originalFilename && originalFilename.startsWith('chunk_')) {
        const rawBase = path.basename(originalFilename, path.extname(originalFilename));
        const base = rawBase.replace(/[^A-Za-z0-9._-]/g, '_').slice(0, 150) || `chunk_${sequenceNum}`;
        filename = `${base}${ext}`;
        // Prevent same-second filename collisions from overwriting an existing chunk file
        if (fs.existsSync(path.join(rawDir, filename))) {
            filename = `${sequenceNum.toString().padStart(6, '0')}_${base}${ext}`;
        }
    } else {
        filename = `chunk_${sequenceNum.toString().padStart(6, '0')}${ext}`;
    }
    const filepath = path.join(rawDir, filename);

    // Atomic write so concurrent FFmpeg / export readers never observe a half-written file
    const tmpPath = `${filepath}.tmp.${process.pid}.${Date.now()}`;
    fs.writeFileSync(tmpPath, buffer);
    fs.renameSync(tmpPath, filepath);

    return {
        filepath,
        filename,
        fileSize: buffer.length,
    };
}

// ════════════════════════════════════════════════════════════════════════════
// DELETION
// ════════════════════════════════════════════════════════════════════════════

/**
 * Delete an entire session directory and all its contents.
 * This is the "nuke from orbit" deletion — permanently frees disk space.
 */
export function deleteSessionFiles(sessionId: string): boolean {
    const sessionDir = getSessionDir(sessionId);

    // Security: verify path is inside storage root
    const resolvedDir = path.resolve(sessionDir);
    const resolvedRoot = path.resolve(STORAGE_ROOT);
    if (!resolvedDir.startsWith(resolvedRoot)) {
        console.warn(`[storage] Path traversal blocked: ${sessionDir}`);
        return false;
    }

    if (!fs.existsSync(sessionDir)) {
        return false;
    }

    try {
        fs.rmSync(sessionDir, { recursive: true, force: true });
        invalidateStorageCache();
        console.log(`[storage] Deleted session directory: ${sessionId}`);
        return true;
    } catch (err) {
        console.error(`[storage] Failed to delete ${sessionId}:`, err);
        return false;
    }
}

// ════════════════════════════════════════════════════════════════════════════
// DISK INFO (CACHED TO PREVENT EVENT-LOOP STALLS)
// ════════════════════════════════════════════════════════════════════════════

export interface StorageInfo {
    sessions_on_disk: number;
    total_bytes: number;
    total_human: string;
    free_bytes: number;
    free_human: string;
}

let cachedStorageInfo: StorageInfo | null = null;
let lastStorageCheck = 0;
const STORAGE_CACHE_TTL_MS = 60 * 1000; // Cache for 60 seconds

export function invalidateStorageCache(): void {
    cachedStorageInfo = null;
    lastStorageCheck = 0;
}

export function getStorageInfo(): StorageInfo {
    const now = Date.now();
    if (cachedStorageInfo && (now - lastStorageCheck) < STORAGE_CACHE_TTL_MS) {
        return cachedStorageInfo;
    }

    let totalBytes = 0;
    let sessionCount = 0;

    try {
        if (fs.existsSync(STORAGE_ROOT)) {
            const entries = fs.readdirSync(STORAGE_ROOT, { withFileTypes: true });
            for (const entry of entries) {
                if (entry.isDirectory()) {
                    sessionCount++;
                    totalBytes += getDirSize(path.join(STORAGE_ROOT, entry.name));
                }
            }
        }
    } catch { /* ignore */ }

    // Get free disk space (Node.js 18.15+ has fs.statfsSync - instant kernel stat)
    let freeBytes = 0;
    try {
        const stats = fs.statfsSync(STORAGE_ROOT);
        freeBytes = stats.bfree * stats.bsize;
    } catch {
        // Fallback — not available on older Node.js
    }

    cachedStorageInfo = {
        sessions_on_disk: sessionCount,
        total_bytes: totalBytes,
        total_human: formatSize(totalBytes),
        free_bytes: freeBytes,
        free_human: formatSize(freeBytes),
    };
    lastStorageCheck = now;

    return cachedStorageInfo;
}

function getDirSize(dirPath: string): number {
    let size = 0;
    try {
        const entries = fs.readdirSync(dirPath, { withFileTypes: true });
        for (const entry of entries) {
            const fullPath = path.join(dirPath, entry.name);
            if (entry.isFile()) {
                size += fs.statSync(fullPath).size;
            } else if (entry.isDirectory()) {
                size += getDirSize(fullPath);
            }
        }
    } catch { /* ignore */ }
    return size;
}

function formatSize(bytes: number): string {
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
    return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}
