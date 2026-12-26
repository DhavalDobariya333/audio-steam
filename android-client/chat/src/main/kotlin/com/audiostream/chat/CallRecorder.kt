package com.audiostream.chat

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight non-blocking local call recorder.
 * Mixes local WebRTC mic PCM + decoded remote WebRTC audio PCM into a compact
 * AAC-LC .m4a file (48 kbps mono ≈ 21 MB/hour) on a dedicated background thread.
 */
class CallRecorder(private val context: Context) {
    companion object {
        private const val TARGET_SAMPLE_RATE = 16_000
        private const val BIT_RATE = 48_000
        private const val MAX_QUEUE_FRAMES = 400
    }

    private val running = AtomicBoolean(false)
    private val localQueue = LinkedBlockingQueue<ShortArray>(MAX_QUEUE_FRAMES)
    private val remoteQueue = LinkedBlockingQueue<ShortArray>(MAX_QUEUE_FRAMES)
    private var workerThread: Thread? = null
    private var outputFile: File? = null

    fun isRecording(): Boolean = running.get()

    @Synchronized
    fun start(callId: String): Boolean {
        if (running.get()) return true
        val dir = File(context.filesDir, "call_recordings").apply { mkdirs() }
        val safeId = callId.replace(Regex("[^a-zA-Z0-9_-]"), "").ifBlank { "call_${System.currentTimeMillis()}" }
        val file = File(dir, "$safeId.m4a")
        if (file.exists()) file.delete()
        outputFile = file

        localQueue.clear()
        remoteQueue.clear()
        running.set(true)

        workerThread = Thread({ runEncoderLoop(file) }, "quickchat-call-rec").apply {
            priority = Thread.MIN_PRIORITY + 1
            start()
        }
        return true
    }

    /** Push local mic PCM16 bytes from JavaAudioDeviceModule SamplesReadyCallback. */
    fun pushLocalPcm(bytes: ByteArray, sampleRate: Int, channels: Int) {
        if (!running.get()) return
        val mono = pcmBytesToMono16k(bytes, bytes.size, sampleRate, channels) ?: return
        if (!localQueue.offer(mono)) {
            localQueue.poll()
            localQueue.offer(mono)
        }
    }

    /** Push decoded remote PCM16 ByteBuffer from WebRTC AudioTrackSink. */
    fun pushRemotePcm(buffer: ByteBuffer, bitsPerSample: Int, sampleRate: Int, channels: Int) {
        if (!running.get() || bitsPerSample != 16) return
        val dup = buffer.duplicate()
        val len = dup.remaining()
        if (len <= 0) return
        val bytes = ByteArray(len)
        dup.get(bytes)
        val mono = pcmBytesToMono16k(bytes, len, sampleRate, channels) ?: return
        if (!remoteQueue.offer(mono)) {
            remoteQueue.poll()
            remoteQueue.offer(mono)
        }
    }

    @Synchronized
    fun stop(): File? {
        if (!running.getAndSet(false)) return null
        try {
            workerThread?.join(2500L)
        } catch (_: InterruptedException) {}
        workerThread = null
        val file = outputFile
        return if (file != null && file.exists() && file.length() > 1024L) file else null
    }

    private fun runEncoderLoop(file: File) {
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var trackIndex = -1
        var presentationTimeUs = 0L

        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, TARGET_SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()

            muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val info = MediaCodec.BufferInfo()

            while (running.get() || localQueue.isNotEmpty() || remoteQueue.isNotEmpty()) {
                val local = localQueue.poll(15, TimeUnit.MILLISECONDS)
                val remote = remoteQueue.poll()
                if (local == null && remote == null) continue

                val mixed = mixMono(local, remote)
                val byteBuf = ByteBuffer.allocate(mixed.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (s in mixed) byteBuf.putShort(s)
                val rawBytes = byteBuf.array()

                val inIdx = codec.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    val inBuf = codec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val copyLen = rawBytes.size.coerceAtMost(inBuf.remaining())
                        inBuf.put(rawBytes, 0, copyLen)
                        val frameSamples = copyLen / 2
                        codec.queueInputBuffer(inIdx, 0, copyLen, presentationTimeUs, 0)
                        presentationTimeUs += (frameSamples * 1_000_000L) / TARGET_SAMPLE_RATE
                    }
                }

                drainCodec(codec, muxer, info, trackIndex, muxerStarted) { newTrack, started ->
                    trackIndex = newTrack
                    muxerStarted = started
                }
            }

            // Signal EOS and drain remaining AAC frames
            val eosIdx = codec.dequeueInputBuffer(10_000L)
            if (eosIdx >= 0) {
                codec.queueInputBuffer(eosIdx, 0, 0, presentationTimeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            var drainTries = 0
            while (drainTries++ < 25) {
                val out = drainCodec(codec, muxer, info, trackIndex, muxerStarted) { newTrack, started ->
                    trackIndex = newTrack
                    muxerStarted = started
                }
                if (out) break
            }
        } catch (_: Exception) {
            // Keep app stable even if encoder fails on unusual device
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            if (muxerStarted) {
                try { muxer?.stop() } catch (_: Exception) {}
            }
            try { muxer?.release() } catch (_: Exception) {}
        }
    }

    private fun drainCodec(
        codec: MediaCodec,
        muxer: MediaMuxer,
        info: MediaCodec.BufferInfo,
        currentTrack: Int,
        currentStarted: Boolean,
        onTrackUpdate: (Int, Boolean) -> Unit
    ): Boolean {
        var trackIndex = currentTrack
        var started = currentStarted
        while (true) {
            val outIdx = codec.dequeueOutputBuffer(info, 5_000L)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!started) {
                        trackIndex = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        started = true
                        onTrackUpdate(trackIndex, true)
                    }
                }
                outIdx >= 0 -> {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && started && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        muxer.writeSampleData(trackIndex, outBuf, info)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true
                }
                else -> return false
            }
        }
    }

    private fun mixMono(a: ShortArray?, b: ShortArray?): ShortArray {
        val len = maxOf(a?.size ?: 0, b?.size ?: 0)
        val out = ShortArray(len)
        for (i in 0 until len) {
            val va = if (a != null && i < a.size) a[i].toInt() else 0
            val vb = if (b != null && i < b.size) b[i].toInt() else 0
            out[i] = (va + vb).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    private fun pcmBytesToMono16k(bytes: ByteArray, length: Int, sampleRate: Int, channels: Int): ShortArray? {
        val ch = channels.coerceAtLeast(1)
        val totalSamples = (length / 2) / ch
        if (totalSamples <= 0) return null
        val bb = ByteBuffer.wrap(bytes, 0, length).order(ByteOrder.LITTLE_ENDIAN)
        val mono = ShortArray(totalSamples)
        for (i in 0 until totalSamples) {
            var sum = 0
            for (c in 0 until ch) sum += bb.short.toInt()
            mono[i] = (sum / ch).toShort()
        }
        if (sampleRate == TARGET_SAMPLE_RATE || sampleRate <= 0) return mono
        val ratio = sampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
        val outLen = (totalSamples / ratio).toInt().coerceAtLeast(1)
        val resampled = ShortArray(outLen)
        for (i in 0 until outLen) {
            val srcIdx = (i * ratio).toInt().coerceIn(0, totalSamples - 1)
            resampled[i] = mono[srcIdx]
        }
        return resampled
    }
}
