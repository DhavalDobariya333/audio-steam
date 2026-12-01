package com.audiostream.client

import java.util.concurrent.ConcurrentHashMap

/**
 * Pure-Kotlin policies for throttling offline telemetry archive retries and
 * deduplicating battery-broadcast live telemetry triggers.
 */
object TelemetrySyncPolicy {

    private val COOLDOWN_STEPS_MS = longArrayOf(
        30_000L,   // attempt 1 -> 30s
        60_000L,   // attempt 2 -> 1m
        120_000L,  // attempt 3 -> 2m
        300_000L,  // attempt 4 -> 5m
        900_000L   // attempt 5+ -> 15m cap
    )

    fun computeRetryCooldownMs(attemptCount: Int): Long {
        if (attemptCount <= 0) return 0L
        val idx = (attemptCount - 1).coerceAtMost(COOLDOWN_STEPS_MS.lastIndex)
        return COOLDOWN_STEPS_MS[idx]
    }

    /**
     * Exponential backoff capped at maxMs for reconnects and upload retries.
     */
    fun computeBackoffDelayMs(attempt: Int, baseMs: Long = 2_000L, maxMs: Long = 120_000L): Long {
        if (attempt <= 1) return baseMs.coerceAtMost(maxMs)
        var delay = baseMs
        for (i in 1 until attempt.coerceAtMost(20)) {
            if (delay >= maxMs / 2) return maxMs
            delay *= 2L
        }
        return delay.coerceAtMost(maxMs)
    }

    /**
     * Battery-aware audio chunk / upload frequency (seconds).
     * Below 20% on battery, enforces at least 30s chunks (15x fewer codec/HTTP wakes than 2s)
     * while preserving 100% continuous audio recording.
     */
    fun computeBatteryAwareChunkSeconds(
        configuredSec: Int,
        batteryPct: Int,
        isCharging: Boolean
    ): Int {
        val base = configuredSec.coerceIn(2, 60)
        if (isCharging || batteryPct < 0) return base
        return when {
            batteryPct < 20 -> maxOf(base, 30)
            batteryPct < 50 -> maxOf(base, 10)
            else -> maxOf(base, 5)
        }.coerceIn(2, 60)
    }

    /**
     * Hysteresis check for automatic Eco Mode below 20% battery:
     * - Enable below 20% when discharging
     * - Restore once charging or recovered >= 25%
     * - Hold previous auto state in 20..24% band to avoid flapping
     */
    fun shouldAutoEnableEco(batteryPct: Int, isCharging: Boolean, currentAutoEco: Boolean): Boolean {
        if (isCharging || batteryPct < 0) return false
        if (batteryPct < 20) return true
        if (batteryPct >= 25) return false
        return currentAutoEco
    }

    /**
     * Adaptive telemetry cadence scaled by recording state, screen state, and battery level:
     * - Charging: fast live updates (30s recording / 2m screen-on / 5m screen-off)
     * - Battery >= 50%: 60s recording / 3m screen-on / 5m screen-off
     * - Battery 20-49%: 120s recording / 4m screen-on / 7m screen-off
     * - Battery < 20%: 180s recording / 10m standby
     */
    fun computeTelemetryIntervalMs(
        isRecording: Boolean,
        isScreenOn: Boolean,
        batteryPct: Int = -1,
        isCharging: Boolean = false
    ): Long {
        if (isCharging) {
            return when {
                isRecording -> 30_000L
                isScreenOn -> 120_000L
                else -> 300_000L
            }
        }
        if (batteryPct in 0 until 20) {
            return if (isRecording) 180_000L else 600_000L
        }
        if (batteryPct in 20 until 50) {
            return when {
                isRecording -> 120_000L
                isScreenOn -> 240_000L
                else -> 420_000L
            }
        }
        return when {
            isRecording -> 60_000L
            isScreenOn -> 180_000L
            else -> 300_000L
        }
    }

    /**
     * Adaptive HTTP command safety-net cadence.
     * Avoids rapid HTTP/DNS wakeups when offline or when live WebSocket is already active.
     */
    fun computeCommandPollDelayMs(hasNetwork: Boolean, isSocketConnected: Boolean): Long {
        return when {
            !hasNetwork -> 300_000L
            isSocketConnected -> 300_000L
            else -> 45_000L
        }
    }

    fun formatNetworkTelemetryLabel(netOn: Boolean, netType: String): String {
        val code = netType.trim().uppercase()
        if (!netOn || code == "OFF") return "📵 Net: OFF"
        return when (code) {
            "WIFI" -> "📶 Net: WiFi"
            "CELL" -> "📱 Net: Mobile"
            "ETH" -> "🌐 Net: Ethernet"
            "VPN" -> "🔒 Net: VPN"
            else -> "🌐 Net: ON"
        }
    }

    data class MainControlSnapshot(
        val lastMainButton: String,
        val lastMainButtonAt: Long,
        val lastStopSource: String,
        val lastStopReason: String,
        val lastStopAt: Long,
        val isAutoStopped: Boolean,
        val comparisonLabel: String
    )

    fun evaluateMainControlSnapshot(
        isMainRecording: Boolean,
        isHiddenRecording: Boolean,
        lastMainButton: String,
        lastMainButtonAt: Long,
        lastStopSource: String,
        lastStopReason: String,
        lastStopAt: Long
    ): MainControlSnapshot {
        val normBtn = lastMainButton.uppercase().ifBlank { "NONE" }
        val normSrc = lastStopSource.uppercase().ifBlank { "NONE" }
        val cleanReason = lastStopReason.trim()

        val (autoStopped, label) = when {
            isMainRecording -> {
                false to if (normBtn == "START") "🟢 Main Active (User Start)" else "🟢 Main Active"
            }
            normBtn == "START" -> {
                when {
                    normSrc.startsWith("AUTO_") -> {
                        val detail = cleanReason.ifEmpty { normSrc }
                        true to "⚠️ Auto-Stopped ($detail) — Not User Click"
                    }
                    normSrc == "USER_NOTIFICATION" -> false to "🔔 Stopped via Notification (Not App Button)"
                    normSrc == "REMOTE_COMMAND" -> true to "📡 Stopped Remotely — Not User Click"
                    else -> true to "⚠️ Auto-Stopped Unexpectedly — Not User Click"
                }
            }
            normSrc.startsWith("AUTO_") && lastStopAt > lastMainButtonAt -> {
                val detail = cleanReason.ifEmpty { normSrc }
                true to "⚠️ Auto-Stopped ($detail) — Not User Click"
            }
            normBtn == "STOP" -> {
                false to "🛑 Stopped by User Click"
            }
            isHiddenRecording -> {
                false to "🕵️ Remote/Hidden Active (Main Idle)"
            }
            else -> {
                false to "⏸ Idle (No App Click Yet)"
            }
        }

        return MainControlSnapshot(
            lastMainButton = normBtn,
            lastMainButtonAt = lastMainButtonAt,
            lastStopSource = normSrc,
            lastStopReason = cleanReason,
            lastStopAt = lastStopAt,
            isAutoStopped = autoStopped,
            comparisonLabel = label
        )
    }

    fun formatMainControlLabel(snapshot: MainControlSnapshot): String {
        val btnPart = when (snapshot.lastMainButton) {
            "START" -> "▶Start"
            "STOP" -> "⏹Stop"
            else -> "--"
        }
        return "🎮 Btn:$btnPart | ${snapshot.comparisonLabel}".replace(" | ", " / ")
    }
}

class FileUploadBackoff {
    private data class Entry(val lastSentAtMs: Long, val attempts: Int)

    private val entries = ConcurrentHashMap<String, Entry>()

    fun shouldSend(filename: String, nowMs: Long, ignoreBackoff: Boolean = false): Boolean {
        if (ignoreBackoff) return true
        val entry = entries[filename] ?: return true
        val cooldown = TelemetrySyncPolicy.computeRetryCooldownMs(entry.attempts)
        return (nowMs - entry.lastSentAtMs) >= cooldown
    }

    fun markSent(filename: String, nowMs: Long) {
        entries.compute(filename) { _, prev ->
            Entry(lastSentAtMs = nowMs, attempts = (prev?.attempts ?: 0) + 1)
        }
    }

    fun markAck(filename: String, confirmed: Boolean) {
        if (confirmed) {
            entries.remove(filename)
        }
    }

    fun clearAll() {
        entries.clear()
    }
}

class BatteryTelemetryFilter {
    private data class Snapshot(
        val pct: Int,
        val powerSource: String,
        val tempC: Int,
        val isCharging: Boolean
    )

    @Volatile
    private var lastSnapshot: Snapshot? = null

    @Synchronized
    fun shouldEmit(pct: Int, powerSource: String, tempC: Int, isCharging: Boolean): Boolean {
        val current = Snapshot(pct, powerSource, tempC, isCharging)
        if (current == lastSnapshot) return false
        lastSnapshot = current
        return true
    }
}

class NetworkTelemetryFilter {
    private data class Snapshot(val netOn: Boolean, val netType: String)

    @Volatile
    private var lastSnapshot: Snapshot? = null

    @Synchronized
    fun shouldEmit(netOn: Boolean, netType: String): Boolean {
        val current = Snapshot(netOn, netType)
        if (current == lastSnapshot) return false
        lastSnapshot = current
        return true
    }

    @Synchronized
    fun record(netOn: Boolean, netType: String) {
        lastSnapshot = Snapshot(netOn, netType)
    }
}
