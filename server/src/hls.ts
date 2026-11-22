/**
 * hls.ts — FFmpeg-based HLS playlist generator with Discontinuity & Fast-path metadata.
 *
 * Converts incoming raw audio chunks into HLS-compatible segments:
 *   1. Takes a raw audio chunk (AAC/PCM)
 *   2. Encodes/packages it via FFmpeg into a .ts segment file
 *   3. Maintains the .m3u8 playlists (live sliding window + full VOD)
 *   4. Emits #EXT-X-DISCONTINUITY tags whenever sequence gaps (silence/drops) occur
 *   5. Avoids spawning ffprobe per chunk when duration_ms is provided by the client
 */

import { exec, execFile, execSync, spawn } from 'child_process';
import util from 'util';
import fs from 'fs';
import fsPromises from 'fs/promises';
import path from 'path';
import { getHlsDir } from './storage';
import * as db from './database';
import { HLS_SEGMENT_DURATION, HLS_LIST_SIZE } from './config';

const execAsync = util.promisify(exec);
const execFileAsync = util.promisify(execFile);

// ════════════════════════════════════════════════════════════════════════════
// FFMPEG AVAILABILITY CHECK
// ════════════════════════════════════════════════════════════════════════════

let ffmpegAvailable = false;
let FFMPEG_PATH = '';
let FFPROBE_PATH = '';

/** Verify a binary actually executes (exit code 0 on -version). */
function canRun(bin: string): boolean {
    try {
        execSync(`"${bin}" -version`, { stdio: 'ignore', timeout: 15000 });
        return true;
    } catch {
        return false;
    }
}

/**
 * Resolve a working ffmpeg/ffprobe binary.
 *
 * Order:
 *   1. npm @ffmpeg-installer / @ffprobe-installer bundled static binary
 *   2. System binary installed by the Dockerfile (apt-get install -y ffmpeg)
 *   3. Whatever is on PATH
 *
 * Each candidate is ACTUALLY EXECUTED with `-version` before being accepted.
 * This fixes the previous bug where checkFfmpeg() fired exec() fire-and-forget
 * and reported ffmpeg as available even when the binary could not run.
 */
function resolveMediaBinaries(): void {
    const ffmpegCandidates: string[] = [];
    const ffprobeCandidates: string[] = [];

    try {
        const ffmpegInstaller = require('@ffmpeg-installer/ffmpeg');
        if (ffmpegInstaller?.path) ffmpegCandidates.push(ffmpegInstaller.path);
    } catch { /* npm installer not installed */ }
    try {
        const ffprobeInstaller = require('@ffprobe-installer/ffprobe');
        if (ffprobeInstaller?.path) ffprobeCandidates.push(ffprobeInstaller.path);
    } catch { /* npm installer not installed */ }

    for (const dir of ['/usr/bin', '/usr/local/bin']) {
        ffmpegCandidates.push(path.join(dir, 'ffmpeg'));
        ffprobeCandidates.push(path.join(dir, 'ffprobe'));
    }
    ffmpegCandidates.push('ffmpeg');
    ffprobeCandidates.push('ffprobe');

    for (const candidate of ffmpegCandidates) {
        if (canRun(candidate)) {
            FFMPEG_PATH = candidate;
            console.log(`[hls] FFmpeg resolved and verified: ${candidate}`);
            break;
        }
        console.warn(`[hls] FFmpeg candidate failed to run: ${candidate}`);
    }

    for (const candidate of ffprobeCandidates) {
        if (canRun(candidate)) {
            FFPROBE_PATH = candidate;
            console.log(`[hls] FFprobe resolved and verified: ${candidate}`);
            break;
        }
    }
}

export function checkFfmpeg(): boolean {
    resolveMediaBinaries();
    ffmpegAvailable = !!FFMPEG_PATH;
    if (!ffmpegAvailable) {
        console.error('[hls] NO working FFmpeg found - HLS generation disabled! Install ffmpeg in the Docker image.');
    }
    return ffmpegAvailable;
}

/** Resolved ffmpeg binary path (usable by other modules, e.g. export-channel). */
export function getFfmpegPath(): string {
    return FFMPEG_PATH;
}

// ════════════════════════════════════════════════════════════════════════════
// HLS GENERATION QUEUE & STATE
// ════════════════════════════════════════════════════════════════════════════

type Task = () => Promise<void>;
const hlsQueues = new Map<string, Task[]>();
const isProcessing = new Set<string>();

// Active listener tracking: maps sessionId -> lastRequestTimestampMs
const activeListeners = new Map<string, number>();
const LISTENER_ACTIVE_WINDOW_MS = 60 * 1000; // 60 seconds

export function recordHlsListener(sessionId: string): void {
    activeListeners.set(sessionId, Date.now());
}

export function hasActiveHlsListener(sessionId: string): boolean {
    const lastActive = activeListeners.get(sessionId);
    if (!lastActive) return false;
    if (Date.now() - lastActive > LISTENER_ACTIVE_WINDOW_MS) {
        activeListeners.delete(sessionId);
        return false;
    }
    return true;
}

// Track sequence numbers per session to detect silence/drops for #EXT-X-DISCONTINUITY
const lastSequenceNums = new Map<string, number>();

function enqueueHlsTask(sessionId: string, task: Task) {
    if (!hlsQueues.has(sessionId)) {
        hlsQueues.set(sessionId, []);
    }
    hlsQueues.get(sessionId)!.push(task);
    processNextHlsTask(sessionId);
}

async function processNextHlsTask(sessionId: string) {
    if (isProcessing.has(sessionId)) return;

    const queue = hlsQueues.get(sessionId)!;
    if (queue.length === 0) return;

    isProcessing.add(sessionId);
    const task = queue.shift()!;

    try {
        await task();
    } catch (err) {
        console.error(`[hls] Task error for session ${sessionId}:`, err);
    }

    isProcessing.delete(sessionId);
    processNextHlsTask(sessionId);
}

// ════════════════════════════════════════════════════════════════════════════
// HLS SEGMENT GENERATION
// ════════════════════════════════════════════════════════════════════════════

export interface SegmentInfo {
    filename: string;
    duration: number;
    discontinuity: boolean;
}

export async function appendToHLS(
    sessionId: string,
    chunkPath: string,
    sequenceNum: number,
    clientTimestamp?: string,
    durationMs?: number
): Promise<boolean> {
    if (!ffmpegAvailable) return false;

    return new Promise((resolve) => {
        enqueueHlsTask(sessionId, async () => {
            const success = await _processHlsChunk(sessionId, chunkPath, sequenceNum, clientTimestamp, durationMs);
            resolve(success);
        });
    });
}

async function _processHlsChunk(
    sessionId: string,
    chunkPath: string,
    sequenceNum: number,
    clientTimestamp?: string,
    durationMs?: number
): Promise<boolean> {
    const hlsDir = getHlsDir(sessionId);
    fs.mkdirSync(hlsDir, { recursive: true });

    const rawDate = clientTimestamp || new Date().toISOString();
    const safeDate = rawDate.replace(/[^A-Za-z0-9_-]/g, '-').slice(0, 40);
    const segmentFilename = `seg_${sequenceNum.toString().padStart(6, '0')}_${safeDate}.ts`;
    const segmentPath = path.join(hlsDir, segmentFilename);

    // Detect if this segment represents a discontinuity (e.g. Silence skipped or dropped chunks).
    // The max() guard makes backfilled (older) chunks NOT reset the high-water mark,
    // so live chunks arriving after a backfill are not falsely flagged as discontinuous.
    const prevSeq = lastSequenceNums.get(sessionId);
    const isDiscontinuity = prevSeq !== undefined && sequenceNum > prevSeq + 1;
    if (prevSeq === undefined || sequenceNum > prevSeq) {
        lastSequenceNums.set(sessionId, sequenceNum);
    }

    if (isDiscontinuity) {
        console.log(`[hls] Discontinuity detected for session ${sessionId}: seq ${prevSeq} -> ${sequenceNum}`);
    }

    // ── Step 1: Transcode / Package raw chunk → MPEG-TS segment ──
    try {
        await runFfmpeg([
            '-y',
            '-i', chunkPath,
            '-c:a', 'copy',
            '-f', 'mpegts',
            segmentPath,
        ]);
    } catch (err) {
        console.error(`[hls] FFmpeg encode failed for seq ${sequenceNum}:`, err);
        return false;
    }

    if (!fs.existsSync(segmentPath)) {
        return false;
    }

    // ── Step 2: Get segment duration (Fast Path: client metadata; Fallback: ffprobe) ──
    let segDuration: number;
    if (durationMs && durationMs > 0) {
        segDuration = durationMs / 1000.0;
    } else {
        // Fallback to ffprobe only if client did not supply duration
        segDuration = HLS_SEGMENT_DURATION;
        try {
            const { stdout } = await execFileAsync(
                FFPROBE_PATH,
                ['-v', 'quiet', '-show_entries', 'format=duration', '-of', 'csv=p=0', segmentPath],
                { encoding: 'utf-8', timeout: 5000 }
            );
            const parsed = parseFloat(stdout.trim());
            if (!isNaN(parsed) && parsed > 0) segDuration = parsed;
        } catch {
            // Default to HLS_SEGMENT_DURATION on error
        }
    }

    // ── Step 3: Update playlists ──
    await updateLivePlaylist(hlsDir, segmentFilename, segDuration, sequenceNum, isDiscontinuity);
    await updateVodPlaylist(hlsDir, segmentFilename, segDuration, isDiscontinuity, sequenceNum);

    return true;
}

// ════════════════════════════════════════════════════════════════════════════
// PLAYLIST MANAGEMENT
// ════════════════════════════════════════════════════════════════════════════

async function updateLivePlaylist(
    hlsDir: string,
    segmentFilename: string,
    duration: number,
    sequenceNum: number,
    discontinuity: boolean
): Promise<void> {
    const playlistPath = path.join(hlsDir, 'live.m3u8');
    const segments: SegmentInfo[] = [];
    let mediaSequence = 0;

    try {
        const content = await fsPromises.readFile(playlistPath, 'utf-8');
        const lines = content.split('\n');

        let nextDiscontinuity = false;
        for (let i = 0; i < lines.length; i++) {
            const line = lines[i].trim();
            const seqMatch = line.match(/^#EXT-X-MEDIA-SEQUENCE:(\d+)/);
            if (seqMatch) {
                mediaSequence = parseInt(seqMatch[1], 10);
            }

            if (line === '#EXT-X-DISCONTINUITY') {
                nextDiscontinuity = true;
                continue;
            }

            const extInfMatch = line.match(/^#EXTINF:([\d.]+)/);
            if (extInfMatch && i + 1 < lines.length && !lines[i + 1].startsWith('#')) {
                segments.push({
                    filename: lines[i + 1].trim(),
                    duration: parseFloat(extInfMatch[1]),
                    discontinuity: nextDiscontinuity,
                });
                nextDiscontinuity = false;
            }
        }
    } catch {
        // File doesn't exist yet
    }

    segments.push({
        filename: segmentFilename,
        duration,
        discontinuity,
    });

    // Keep the playlist strictly ordered by chunk sequence — required because
    // backfilled segments are processed in a different order than live ones.
    segments.sort((a, b) => segmentSeqFromFilename(a.filename) - segmentSeqFromFilename(b.filename));

    while (segments.length > HLS_LIST_SIZE) {
        segments.shift();
        mediaSequence++;
    }

    const targetDuration = Math.ceil(Math.max(...segments.map(s => s.duration), HLS_SEGMENT_DURATION));

    let m3u8 = '#EXTM3U\n';
    m3u8 += '#EXT-X-VERSION:3\n';
    m3u8 += `#EXT-X-TARGETDURATION:${targetDuration}\n`;
    m3u8 += `#EXT-X-MEDIA-SEQUENCE:${mediaSequence}\n`;
    m3u8 += '\n';

    for (const seg of segments) {
        if (seg.discontinuity) {
            m3u8 += '#EXT-X-DISCONTINUITY\n';
        }
        m3u8 += `#EXTINF:${seg.duration.toFixed(6)},\n`;
        m3u8 += `${seg.filename}\n`;
    }

    // Atomic write to prevent client from reading an incomplete file
    const tmpPath = `${playlistPath}.tmp`;
    await fsPromises.writeFile(tmpPath, m3u8);
    await fsPromises.rename(tmpPath, playlistPath);
}

// In-memory trackers to enable O(1) append writes for strictly monotonic segments
const lastVodSequences = new Map<string, number>();
const vodTargetDurations = new Map<string, number>();

async function updateVodPlaylist(
    hlsDir: string,
    segmentFilename: string,
    duration: number,
    discontinuity: boolean,
    sequenceNum?: number
): Promise<void> {
    const playlistPath = path.join(hlsDir, 'vod.m3u8');
    const seq = sequenceNum !== undefined ? sequenceNum : segmentSeqFromFilename(segmentFilename);

    const knownLastSeq = lastVodSequences.get(hlsDir);
    const knownTargetDuration = vodTargetDurations.get(hlsDir) ?? HLS_SEGMENT_DURATION;

    // Fast-path: strictly monotonic sequence, target duration not exceeded, file exists on disk
    if (
        knownLastSeq !== undefined &&
        seq > knownLastSeq &&
        duration <= knownTargetDuration &&
        fs.existsSync(playlistPath)
    ) {
        let entry = '';
        if (discontinuity) {
            entry += '#EXT-X-DISCONTINUITY\n';
        }
        entry += `#EXTINF:${duration.toFixed(6)},\n${segmentFilename}\n`;
        await fsPromises.appendFile(playlistPath, entry, 'utf-8');
        lastVodSequences.set(hlsDir, seq);
        return;
    }

    // Slow-path: initialization, out-of-order backfill, or segment exceeding target duration.
    // Read existing playlist, parse segments, sort strictly by sequence, rewrite atomically.
    const segments: SegmentInfo[] = [];

    try {
        const content = await fsPromises.readFile(playlistPath, 'utf-8');
        const lines = content.split('\n');

        let nextDiscontinuity = false;
        for (let i = 0; i < lines.length; i++) {
            const line = lines[i].trim();
            if (line === '#EXT-X-DISCONTINUITY') {
                nextDiscontinuity = true;
                continue;
            }

            const extInfMatch = line.match(/^#EXTINF:([\d.]+)/);
            if (extInfMatch && i + 1 < lines.length && !lines[i + 1].startsWith('#') && lines[i + 1].trim()) {
                segments.push({
                    filename: lines[i + 1].trim(),
                    duration: parseFloat(extInfMatch[1]),
                    discontinuity: nextDiscontinuity,
                });
                nextDiscontinuity = false;
            }
        }
    } catch {
        // File doesn't exist yet
    }

    if (!segments.some(s => s.filename === segmentFilename)) {
        segments.push({
            filename: segmentFilename,
            duration,
            discontinuity,
        });
    }

    // Keep the VOD playlist strictly ordered by chunk sequence — backfill can
    // append older segments after newer live ones, so sorting is mandatory.
    segments.sort((a, b) => segmentSeqFromFilename(a.filename) - segmentSeqFromFilename(b.filename));

    const maxSegDuration = segments.reduce((max, s) => Math.max(max, s.duration), 0);
    const targetDuration = Math.ceil(Math.max(maxSegDuration, HLS_SEGMENT_DURATION));

    let m3u8 = '#EXTM3U\n';
    m3u8 += '#EXT-X-VERSION:3\n';
    m3u8 += `#EXT-X-TARGETDURATION:${targetDuration}\n`;
    m3u8 += '#EXT-X-MEDIA-SEQUENCE:0\n';
    m3u8 += '#EXT-X-PLAYLIST-TYPE:EVENT\n';
    m3u8 += '\n';

    for (const seg of segments) {
        if (seg.discontinuity) {
            m3u8 += '#EXT-X-DISCONTINUITY\n';
        }
        m3u8 += `#EXTINF:${seg.duration.toFixed(6)},\n`;
        m3u8 += `${seg.filename}\n`;
    }

    // Atomic write
    const tmpPath = `${playlistPath}.tmp`;
    await fsPromises.writeFile(tmpPath, m3u8);
    await fsPromises.rename(tmpPath, playlistPath);

    const maxSeq = segments.length > 0 ? segmentSeqFromFilename(segments[segments.length - 1].filename) : seq;
    lastVodSequences.set(hlsDir, maxSeq);
    vodTargetDurations.set(hlsDir, targetDuration);
}

/** Extract the chunk sequence number from a segment filename, e.g. "seg_000042_....ts" -> 42 */
function segmentSeqFromFilename(filename: string): number {
    const m = filename.match(/^seg_(\d+)_/);
    return m ? parseInt(m[1], 10) : 0;
}

// ── BACKFILL: sessions that had NO live listener never got HLS segments ──
const backfilledSessions = new Set<string>();

/** List of chunk sequence numbers that already have a .ts segment on disk. */
function listExistingSegmentSeqs(hlsDir: string): Set<number> {
    const have = new Set<number>();
    try {
        for (const f of fs.readdirSync(hlsDir)) {
            const m = f.match(/^seg_(\d+)_/);
            if (m) have.add(parseInt(m[1], 10));
        }
    } catch {
        // hls dir may not exist yet
    }
    return have;
}

/** Stored chunks (from DB) that still lack an HLS segment, in sequence order. */
function findMissingChunks(sessionId: string): db.Chunk[] {
    let chunks: db.Chunk[];
    try {
        chunks = db.getSessionChunks(sessionId);
    } catch {
        return [];
    }
    if (!Array.isArray(chunks) || chunks.length === 0) return [];
    const have = listExistingSegmentSeqs(getHlsDir(sessionId));
    return chunks.filter(c => !have.has(c.sequence_num) && c.filepath && fs.existsSync(c.filepath));
}

/**
 * BACKFILL — convert every stored chunk that is missing an HLS segment.
 *
 * Fixes the "listener connected late" problem: previously segments were only
 * generated while someone was actively watching, so audio recorded BEFORE the
 * first listener never appeared in live.m3u8/vod.m3u8 (and if nobody ever
 * listened, the playlists were never created at all).
 *
 * Runs at most once per session while live (cheap no-op afterwards) and is
 * always re-run by finalizeHLS so sessions that had zero listeners still get
 * a complete vod.m3u8.
 */
export function backfillHLS(sessionId: string): void {
    if (!ffmpegAvailable) return;
    if (backfilledSessions.has(sessionId)) return;

    const missing = findMissingChunks(sessionId);
    if (missing.length === 0) {
        backfilledSessions.add(sessionId);
        return;
    }

    console.log(`[hls] Backfilling ${missing.length} missing segment(s) for session ${sessionId} (audio recorded before first listener)`);
    // NOTE: this loop runs synchronously -> enqueued in ascending seq order.
    for (const c of missing) {
        enqueueHlsTask(sessionId, async () => {
            try {
                await _processHlsChunk(sessionId, c.filepath, c.sequence_num, c.received_at, c.duration_ms);
            } catch (err) {
                console.error(`[hls] Backfill failed for seq ${c.sequence_num}:`, err);
            }
        });
    }
    backfilledSessions.add(sessionId);
}

export function finalizeHLS(sessionId: string): void {
    lastSequenceNums.delete(sessionId);

    // Safety net: convert any chunks still missing segments (e.g. the session ran
    // its entire life with no listener -> vod.m3u8 would otherwise never exist).
    let pending = 0;
    try {
        const missing = findMissingChunks(sessionId);
        pending = missing.length;
        if (pending > 0 && ffmpegAvailable) {
            console.log(`[hls] Finalizing: converting ${pending} remaining chunk(s) for session ${sessionId}`);
            for (const c of missing) {
                enqueueHlsTask(sessionId, async () => {
                    try {
                        await _processHlsChunk(sessionId, c.filepath, c.sequence_num, c.received_at, c.duration_ms);
                    } catch (err) {
                        console.error(`[hls] Finalize conversion failed for seq ${c.sequence_num}:`, err);
                    }
                });
            }
        }
    } catch (e) {
        console.error('[hls] Finalize backfill error:', e);
    }

    enqueueHlsTask(sessionId, async () => {
        const hlsDir = getHlsDir(sessionId);
        const vodPath = path.join(hlsDir, 'vod.m3u8');

        if (!fs.existsSync(vodPath)) return;

        let content = await fsPromises.readFile(vodPath, 'utf-8');
        if (!content.includes('#EXT-X-ENDLIST')) {
            content = content.replace('#EXT-X-PLAYLIST-TYPE:EVENT', '#EXT-X-PLAYLIST-TYPE:VOD');
            content += '#EXT-X-ENDLIST\n';
            await fsPromises.writeFile(vodPath, content);
            console.log(`[hls] Finalized VOD playlist for session ${sessionId}`);
        }
    });
}

function runFfmpeg(args: string[]): Promise<void> {
    return new Promise((resolve, reject) => {
        const proc = spawn(FFMPEG_PATH, args, {
            stdio: ['ignore', 'pipe', 'pipe'],
        });

        let stderr = '';
        proc.stderr.on('data', (data: Buffer) => {
            stderr += data.toString();
        });

        proc.on('close', (code) => {
            if (code === 0) {
                resolve();
            } else {
                reject(new Error(`FFmpeg exited with code ${code}: ${stderr}`));
            }
        });

        proc.on('error', (err) => {
            reject(err);
        });
    });
}
