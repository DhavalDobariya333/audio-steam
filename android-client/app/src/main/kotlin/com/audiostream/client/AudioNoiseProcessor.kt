package com.audiostream.client

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-Kotlin real-time PCM noise smoothing & rumble suppression processor (16kHz, 16-bit mono).
 *
 * Designed for noisy environments (wind, traffic, fan/AC hum, background crowd):
 *   1. 1st-order High-Pass Filter (~125 Hz) to strip wind/handling rumble & mains hum
 *   2. Adaptive noise-floor tracker + smooth downward expander (soft-knee attenuation)
 *      with fast attack and smooth release so speech stays natural and non-choppy
 *   3. Soft peak limiter to prevent harsh clipping on sudden loud bursts
 */
class AudioNoiseProcessor(
    private val sampleRate: Int = 16000
) {
    // 1-pole high-pass filter state (alpha=0.953 at 16kHz -> ~123 Hz cutoff)
    private var prevIn = 0f
    private var prevOut = 0f
    private val hpAlpha = 0.953f

    // Adaptive noise floor & smoothed gain state
    private var noiseFloorRms = 180f
    private var currentGain = 1f

    @Synchronized
    fun reset() {
        prevIn = 0f
        prevOut = 0f
        noiseFloorRms = 180f
        currentGain = 1f
    }

    /**
     * Processes PCM 16-bit little-endian mono samples in-place when enabled=true.
     * When enabled=false, resets filter state and leaves audio completely untouched.
     */
    @Synchronized
    fun processInPlace(pcmData: ByteArray, length: Int, enabled: Boolean) {
        if (!enabled || length < 2) {
            if (!enabled) reset()
            return
        }

        val totalSamples = length / 2
        val blockSize = (sampleRate / 50).coerceAtLeast(64) // 20ms frame (320 samples @ 16kHz)
        val tempBlock = FloatArray(blockSize)

        var sampleIdx = 0
        while (sampleIdx < totalSamples) {
            val count = min(blockSize, totalSamples - sampleIdx)
            var sumSq = 0.0

            // Stage 1: High-pass rumble/wind filter + frame RMS energy
            for (i in 0 until count) {
                val byteIdx = (sampleIdx + i) * 2
                val low = pcmData[byteIdx].toInt() and 0xFF
                val high = pcmData[byteIdx + 1].toInt()
                val x = ((high shl 8) or low).toShort().toFloat()

                val y = hpAlpha * (prevOut + x - prevIn)
                prevIn = x
                prevOut = y
                tempBlock[i] = y
                sumSq += (y * y).toDouble()
            }

            val frameRms = sqrt(sumSq / count).toFloat()

            // Stage 2: Slow adaptive noise floor estimation (tracks steady background noise, ignores speech peaks)
            if (frameRms < noiseFloorRms * 1.45f) {
                noiseFloorRms = noiseFloorRms * 0.92f + frameRms * 0.08f
            } else {
                noiseFloorRms = noiseFloorRms * 0.996f + frameRms * 0.004f
            }
            val clampedFloor = noiseFloorRms.coerceIn(60f, 3200f)

            // Soft-knee downward expander: smoothly attenuate steady noise below ~2.0x noise floor
            val ratio = frameRms / clampedFloor
            val targetGain = when {
                ratio >= 2.3f -> 1.0f
                ratio <= 1.05f -> 0.28f
                else -> {
                    val t = (ratio - 1.05f) / (2.3f - 1.05f)
                    0.28f + t * t * (3f - 2f * t) * (1.0f - 0.28f) // smoothstep
                }
            }

            // Asymmetric smoothing: fast attack when voice starts, gradual release so tails sound smooth
            val coeff = if (targetGain > currentGain) 0.42f else 0.09f
            currentGain += (targetGain - currentGain) * coeff

            // Stage 3: Apply smoothed gain + soft limiter and write back PCM16 LE
            for (i in 0 until count) {
                var outVal = tempBlock[i] * currentGain
                if (outVal > 28000f) {
                    outVal = 28000f + (outVal - 28000f) * 0.25f
                } else if (outVal < -28000f) {
                    outVal = -28000f + (outVal + 28000f) * 0.25f
                }
                val clamped = outVal.toInt().coerceIn(-32768, 32767)
                val byteIdx = (sampleIdx + i) * 2
                pcmData[byteIdx] = (clamped and 0xFF).toByte()
                pcmData[byteIdx + 1] = ((clamped shr 8) and 0xFF).toByte()
            }

            sampleIdx += count
        }
    }
}
