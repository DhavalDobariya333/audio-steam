/**
 * exportArchive.ts — Background ZIP-first exporter for ALL sessions.
 *
 * Builds the ZIP archive on disk FIRST (outside PUBLIC_DIR so it is never
 * publicly served), using max zlib compression (level 9 by default).
 * Once ready, the dashboard/CLI downloads it with exact Content-Length
 * and HTTP Range resume support. Temp ZIPs auto-expire after 2 hours.
 */

import fs from 'fs';
import path from 'path';
import os from 'os';
import { v4 as uuidv4 } from 'uuid';
import archiver from 'archiver';
import * as db from './database';
import * as storage from './storage';

const EXPORT_DIR = path.join(os.tmpdir(), 'audiostream_exports');
const JOB_TTL_MS = 2 * 60 * 60 * 1000; // 2 hours
const MAX_STORED_JOBS = 10;

export type ExportJobStatus = 'queued' | 'building' | 'ready' | 'error';

export interface ExportJob {
    job_id: string;
    status: ExportJobStatus;
    filename: string;
    file_path: string;
    client_filter: string;
    total_sessions: number;
    processed_sessions: number;
    total_files: number;
    raw_bytes: number;
    zip_bytes: number;
    compression_pct: number;
    compression_level: number;
    include_telemetry: boolean;
    created_at: string;
    completed_at: string;
    error: string;
}

const jobs = new Map<string, ExportJob>();

function ensureExportDir(): void {
    fs.mkdirSync(EXPORT_DIR, { recursive: true });
}

export function serializeJob(job: ExportJob) {
    return {
        job_id: job.job_id,
        status: job.status,
        filename: job.filename,
        client_filter: job.client_filter,
        total_sessions: job.total_sessions,
        processed_sessions: job.processed_sessions,
        total_files: job.total_files,
        raw_bytes: job.raw_bytes,
        zip_bytes: job.zip_bytes,
        compression_pct: job.compression_pct,
        compression_level: job.compression_level,
        include_telemetry: job.include_telemetry,
        created_at: job.created_at,
        completed_at: job.completed_at,
        error: job.error,
        download_url: job.status === 'ready' ? `/api/v1/dashboard/export-all/download/${job.job_id}` : '',
    };
}

export function cleanupExpiredExportJobs(): void {
    const now = Date.now();
    for (const [id, job] of Array.from(jobs.entries())) {
        const createdMs = Date.parse(job.created_at) || 0;
        if (job.status !== 'building' && now - createdMs > JOB_TTL_MS) {
            deleteExportJob(id);
        }
    }
    // Keep map bounded
    if (jobs.size > MAX_STORED_JOBS) {
        const sorted = Array.from(jobs.values()).sort((a, b) => a.created_at.localeCompare(b.created_at));
        for (const old of sorted) {
            if (jobs.size <= MAX_STORED_JOBS) break;
            if (old.status !== 'building') deleteExportJob(old.job_id);
        }
    }
}

export function getExportJob(jobId: string): ExportJob | undefined {
    cleanupExpiredExportJobs();
    return jobs.get(jobId);
}

export function listExportJobs() {
    cleanupExpiredExportJobs();
    return Array.from(jobs.values())
        .sort((a, b) => b.created_at.localeCompare(a.created_at))
        .map(serializeJob);
}

export function deleteExportJob(jobId: string): boolean {
    const job = jobs.get(jobId);
    if (!job) return false;
    if (job.status === 'building') return false;
    try {
        if (job.file_path && fs.existsSync(job.file_path)) {
            fs.unlinkSync(job.file_path);
        }
    } catch { }
    jobs.delete(jobId);
    return true;
}

export interface StartExportOptions {
    sessionIds?: string[];
    clientName?: string;
    streamType?: string;
    statusFilter?: string;
    includeTelemetry?: boolean;
    compressionLevel?: number;
}

export function startExportAllJob(opts: StartExportOptions = {}): ExportJob {
    cleanupExpiredExportJobs();
    ensureExportDir();

    const compressionLevel = Math.min(Math.max(Number.isFinite(opts.compressionLevel) ? opts.compressionLevel! : 9, 1), 9);
    const includeTelemetry = opts.includeTelemetry !== false;
    const clientFilter = (opts.clientName || '').trim();
    const cleanClientTag = clientFilter
        ? clientFilter.replace(/[^a-zA-Z0-9_-]/g, '_').slice(0, 24)
        : 'all_devices';
    const stamp = new Date().toISOString().replace(/[:.]/g, '-').slice(0, 19);
    const jobId = `exp_${uuidv4().replace(/-/g, '').slice(0, 12)}`;
    const filename = `sessions_${cleanClientTag}_${stamp}.zip`;
    const filePath = path.join(EXPORT_DIR, `${jobId}_${filename}`);

    // Resolve matching sessions (no 200-row cap)
    let sessionList: db.Session[];
    if (opts.sessionIds && opts.sessionIds.length > 0) {
        sessionList = opts.sessionIds
            .map((id) => db.getSession(id.trim()))
            .filter((s): s is db.Session => !!s);
    } else {
        sessionList = db.listSessions(
            50000,
            0,
            opts.streamType && opts.streamType.trim() ? opts.streamType.trim() : undefined,
            clientFilter || undefined,
            opts.statusFilter && ['live', 'ended', 'calls'].includes(opts.statusFilter) ? opts.statusFilter : undefined
        );
    }

    const job: ExportJob = {
        job_id: jobId,
        status: 'queued',
        filename,
        file_path: filePath,
        client_filter: clientFilter,
        total_sessions: sessionList.length,
        processed_sessions: 0,
        total_files: 0,
        raw_bytes: 0,
        zip_bytes: 0,
        compression_pct: 0,
        compression_level: compressionLevel,
        include_telemetry: includeTelemetry,
        created_at: new Date().toISOString(),
        completed_at: '',
        error: '',
    };
    jobs.set(jobId, job);

    // Run ZIP creation asynchronously in background
    void buildZipOnDisk(job, sessionList);
    return job;
}

async function buildZipOnDisk(job: ExportJob, sessionList: db.Session[]): Promise<void> {
    job.status = 'building';
    const output = fs.createWriteStream(job.file_path);
    const archive = archiver('zip', { zlib: { level: job.compression_level } });

    const donePromise = new Promise<void>((resolve, reject) => {
        output.on('close', resolve);
        output.on('error', reject);
        archive.on('error', reject);
    });

    archive.pipe(output);

    try {
        const manifest: Array<{
            session_id: string;
            client_name: string;
            created_at: string;
            status: string;
            stream_type: string;
            device_info: string;
            chunks_packed: number;
            telemetry_packed: number;
        }> = [];

        for (const session of sessionList) {
            const cleanClient = (session.client_name || 'session').replace(/[^a-zA-Z0-9_-]/g, '_');
            const datePrefix = (session.created_at || '').slice(0, 10).replace(/-/g, '') || 'unknown';
            const folderName = `${cleanClient}_${datePrefix}_${session.session_id.slice(0, 8)}`;

            const chunks = db.getSessionChunks(session.session_id);
            const rawDir = path.resolve(storage.getRawDir(session.session_id));
            let chunksPacked = 0;

            for (const c of chunks) {
                const resolved = path.resolve(c.filepath);
                if (
                    (resolved === rawDir || resolved.startsWith(`${rawDir}${path.sep}`)) &&
                    fs.existsSync(resolved)
                ) {
                    try {
                        const stat = fs.statSync(resolved);
                        job.raw_bytes += stat.size;
                        job.total_files += 1;
                        chunksPacked += 1;
                        archive.file(resolved, { name: `${folderName}/${path.basename(resolved)}` });
                    } catch { }
                }
            }

            let telemetryPacked = 0;
            if (job.include_telemetry) {
                const tDir = path.resolve(storage.getSessionTelemetryDir(session.session_id));
                if (fs.existsSync(tDir)) {
                    try {
                        const entries = fs.readdirSync(tDir);
                        for (const entry of entries) {
                            const tPath = path.resolve(tDir, entry);
                            if (tPath.startsWith(`${tDir}${path.sep}`) && fs.statSync(tPath).isFile()) {
                                job.raw_bytes += fs.statSync(tPath).size;
                                job.total_files += 1;
                                telemetryPacked += 1;
                                archive.file(tPath, { name: `${folderName}/telemetry/${entry}` });
                            }
                        }
                    } catch { }
                }
            }

            manifest.push({
                session_id: session.session_id,
                client_name: session.client_name || '',
                created_at: session.created_at || '',
                status: session.status || '',
                stream_type: session.stream_type || '',
                device_info: session.device_info || '',
                chunks_packed: chunksPacked,
                telemetry_packed: telemetryPacked,
            });

            job.processed_sessions += 1;
        }

        const manifestJson = JSON.stringify({
            exported_at: new Date().toISOString(),
            total_sessions: sessionList.length,
            total_files: job.total_files,
            client_filter: job.client_filter || null,
            sessions: manifest,
        }, null, 2);
        job.raw_bytes += Buffer.byteLength(manifestJson, 'utf8');
        archive.append(manifestJson, { name: 'manifest.json' });

        await archive.finalize();
        await donePromise;

        const stat = fs.statSync(job.file_path);
        job.zip_bytes = stat.size;
        job.compression_pct = job.raw_bytes > 0
            ? Math.max(0, Math.round(((job.raw_bytes - job.zip_bytes) / job.raw_bytes) * 1000) / 10)
            : 0;
        job.completed_at = new Date().toISOString();
        job.status = 'ready';
        console.log(
            `[export] ZIP ready: ${job.filename} (${job.processed_sessions} sessions, ${job.total_files} files, ` +
            `${(job.raw_bytes / 1048576).toFixed(1)}MB → ${(job.zip_bytes / 1048576).toFixed(1)}MB, saved ${job.compression_pct}%)`
        );
    } catch (err: any) {
        job.status = 'error';
        job.error = err?.message || 'Failed creating ZIP archive';
        console.error(`[export] ZIP build failed (${job.job_id}):`, err);
        try {
            if (fs.existsSync(job.file_path)) fs.unlinkSync(job.file_path);
        } catch { }
    }
}
