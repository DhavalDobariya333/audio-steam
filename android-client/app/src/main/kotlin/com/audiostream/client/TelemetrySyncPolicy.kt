package com.audiostream.client

import java.util.concurrent.ConcurrentHashMap

enum class ThermalStage {
    NORMAL,
    MITIGATE,
    PAUSE
}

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
     * Battery-, screen-, and thermal-aware audio chunk / upload frequency (seconds).
     * Below 15% on battery or during warm thermal mitigation (42-45C), enforces
     * longer chunks (30s-60s). When screen is OFF on battery, batches at least 15s
     * so the radio can sleep instead of waking every 2s.
     */
    fun computeBatteryAwareChunkSeconds(
        configuredSec: Int,
        batteryPct: Int,
        isCharging: Boolean,
        tempC: Int = 0,
        isScreenOn: Boolean = true
    ): Int {
        val base = configuredSec.coerceIn(2, 60)
        val thermalFloor = when {
            tempC >= 44 -> 60
            tempC >= 42 -> 30
            else -> 2
        }
        if (isCharging || batteryPct < 0) return maxOf(base, thermalFloor).coerceIn(2, 60)
        val screenOffFloor = if (!isScreenOn) 15 else 2
        // Respect explicit user choice (2s..60s) unless screen is off on battery, battery <15%, or phone is hot (>=42C)
        val batteryFloor = if (batteryPct < 15) maxOf(base, 30) else base
        return maxOf(batteryFloor, screenOffFloor, thermalFloor).coerceIn(2, 60)
    }

    /**
     * 2-stage dynamic thermal protection with hysteresis:
     * - NORMAL: <42C on battery (<43C charging)
     * - MITIGATE: 42-45C on battery (43-46C charging) -> keep recording, suspend sensors & use 30-60s chunks
     * - PAUSE: >=46C on battery (>=47C charging) -> temporarily pause mic until cooled <=42C (<=43C charging)
     */
    fun evaluateThermalStage(tempC: Int, isCharging: Boolean, currentStage: ThermalStage): ThermalStage {
        if (tempC <= 0) return currentStage
        val pauseAt = if (isCharging) 47 else 46
        val resumeFromPauseAt = if (isCharging) 43 else 42
        val mitigateAt = if (isCharging) 43 else 42
        val clearMitigateAt = 40

        if (tempC >= pauseAt) return ThermalStage.PAUSE
        if (currentStage == ThermalStage.PAUSE) {
            return when {
                tempC <= clearMitigateAt -> ThermalStage.NORMAL
                tempC <= resumeFromPauseAt -> ThermalStage.MITIGATE
                else -> ThermalStage.PAUSE
            }
        }
        if (tempC >= mitigateAt) return ThermalStage.MITIGATE
        if (currentStage == ThermalStage.MITIGATE) {
            return if (tempC <= clearMitigateAt) ThermalStage.NORMAL else ThermalStage.MITIGATE
        }
        return ThermalStage.NORMAL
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
     * Adaptive telemetry cadence scaled dynamically by call state, recording state,
     * screen state, device motion, and battery level:
     * - Active call: 20s charging / 30s (>=50%) / 45s (20-49%) / 90s (<20%)
     * - Charging: 30s recording / 2m screen-on / 5m screen-off
     * - Battery >= 50%: 60s recording / 3m screen-on / 5m moving or 7.5m still screen-off
     * - Battery 20-49%: 120s recording / 4m screen-on / 7m moving or 10m still screen-off
     * - Battery < 20%: 180s recording / 10m screen-on / 15m screen-off standby
     */
    fun computeTelemetryIntervalMs(
        isRecording: Boolean,
        isScreenOn: Boolean,
        batteryPct: Int = -1,
        isCharging: Boolean = false,
        isInCall: Boolean = false,
        isMoving: Boolean = true
    ): Long {
        if (isInCall) {
            return when {
                isCharging -> 20_000L
                batteryPct in 0 until 20 -> 90_000L
                batteryPct in 20 until 50 -> 45_000L
                else -> 30_000L
            }
        }
        if (isCharging) {
            return when {
                isRecording -> 30_000L
                isScreenOn -> 120_000L
                else -> 300_000L
            }
        }
        if (batteryPct in 0 until 20) {
            return when {
                isRecording -> 180_000L
                isScreenOn -> 600_000L
                else -> 900_000L
            }
        }
        if (batteryPct in 20 until 50) {
            return when {
                isRecording -> 120_000L
                isScreenOn -> 240_000L
                !isMoving -> 600_000L
                else -> 420_000L
            }
        }
        return when {
            isRecording -> 60_000L
            isScreenOn -> 180_000L
            !isMoving -> 450_000L
            else -> 300_000L
        }
    }

    /**
     * Minimum cooldown between non-critical battery-triggered telemetry emissions.
     */
    fun computeBatteryEventMinGapMs(batteryPct: Int, isCharging: Boolean): Long {
        if (isCharging) return 30_000L
        return when {
            batteryPct in 0 until 20 -> 180_000L
            batteryPct in 20 until 50 -> 90_000L
            else -> 60_000L
        }
    }

    /**
     * Stepwise backoff for resuming microphone capture after yield or transient
     * AudioRecord initialization failure (e.g., post-call HAL teardown):
     * - Normal HAL/yield: 5s -> 5s -> 10s -> 10s -> 10s -> 15s -> 30s cap.
     * - OS background/screen-off restriction: 15s -> 30s -> 60s -> 5m -> 15m cap
     *   (woken immediately on SCREEN_ON, USER_PRESENT, call end, or app resume).
     */
    fun computeMicRecoveryDelayMs(consecutiveFailures: Int, isBackgroundRestricted: Boolean = false): Long {
        if (isBackgroundRestricted) {
            return when {
                consecutiveFailures <= 1 -> 15_000L
                consecutiveFailures == 2 -> 30_000L
                consecutiveFailures == 3 -> 60_000L
                consecutiveFailures == 4 -> 300_000L
                else -> 900_000L
            }
        }
        if (consecutiveFailures <= 0) return 10_000L
        return when {
            consecutiveFailures <= 2 -> 5_000L
            consecutiveFailures <= 5 -> 10_000L
            consecutiveFailures <= 10 -> 15_000L
            else -> 30_000L
        }
    }

    /**
     * Formats an Android AppOpsManager mode integer into a readable diagnostic tag.
     */
    fun formatAppOpsMode(mode: Int): String = when (mode) {
        0 -> "ALLOWED(0)"
        1 -> "IGNORED(1)"
        2 -> "ERRORED(2)"
        3 -> "DEFAULT(3)"
        4 -> "FOREGROUND(4)"
        else -> "MODE($mode)"
    }

    /**
     * Avoids redundant background startForeground(..., MICROPHONE) re-promotion when the
     * service already holds the microphone FGS type and no explicit foreground refresh was requested.
     */
    fun shouldSkipForegroundMicRepromotion(
        requiresMic: Boolean,
        isMicForegroundPromoted: Boolean,
        sdkInt: Int,
        forceRefresh: Boolean = false
    ): Boolean = requiresMic && isMicForegroundPromoted && !forceRefresh && sdkInt >= 30

    /**
     * Distinguishes a hard AudioRecord stop from transient digital-zero silence so a brief
     * OS glitch or quiet room does not prematurely tear down a healthy 15-hour handle.
     */
    fun shouldTriggerZeroPcmRecovery(
        consecutiveZeroBytes: Long,
        byteRate: Int,
        recordingStateActive: Boolean,
        immediateCheckSeconds: Long = 6L,
        sustainedZeroSeconds: Long = 15L
    ): Boolean {
        if (byteRate <= 0) return false
        val thresholdSec = if (recordingStateActive) sustainedZeroSeconds else immediateCheckSeconds
        return consecutiveZeroBytes >= byteRate.toLong() * thresholdSec
    }

    /**
     * Summarizes all attempted AudioRecord sources and adds OS background/screen-off context.
     */
    fun describeMicInitFailure(
        sourceAttempts: List<String>,
        appOpsAllowed: Boolean,
        screenOn: Boolean,
        appOpsMode: Int? = null,
        sdkInt: Int? = null,
        audioMode: Int? = null
    ): String {
        val attemptsSummary = sourceAttempts
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(", ")
            .ifBlank { "no sources attempted" }
        val extras = mutableListOf<String>()
        if (appOpsMode != null) extras.add("op=${formatAppOpsMode(appOpsMode)}")
        if (sdkInt != null) extras.add("sdk=$sdkInt")
        if (audioMode != null) extras.add("amode=$audioMode")
        val screenPart = "screen=${if (screenOn) "ON" else "OFF"}"
        val meta = (extras + screenPart).joinToString(", ")
        return when {
            !appOpsAllowed && appOpsMode == 4 -> "OS while-in-use mic restricted ($attemptsSummary, $meta)"
            !appOpsAllowed -> "OS background mic policy blocked ($attemptsSummary, $meta)"
            !screenOn -> "AudioRecord uninitialized ($attemptsSummary, $meta)"
            extras.isNotEmpty() -> "AudioRecord uninitialized ($attemptsSummary, ${extras.joinToString(", ")})"
            else -> "AudioRecord uninitialized ($attemptsSummary)"
        }
    }

    /**
     * Resolves which service action should resurrect a cold-started app process
     * (e.g., from MainActivity.onCreate or HeartbeatReceiver) based on persisted prefs.
     */
    fun resolveStartupAction(
        isRunning: Boolean,
        isStandbyMode: Boolean,
        wasRunningPref: Boolean,
        isStandbyPref: Boolean
    ): String? {
        if (isRunning) return null
        if (wasRunningPref) return "START_HIDDEN"
        if (!isStandbyMode && isStandbyPref) return "STANDBY"
        return null
    }

    /**
     * Classifies whether a mic init failure should enter automatic recovery retry
     * (e.g., AudioRecord uninitialized during/after call or HAL contention) vs
     * fail permanently (missing RECORD_AUDIO permission, OS background FGS denial, or SecurityException).
     */
    fun isAudioHardwareErrorRecoverable(
        hasMicPermission: Boolean,
        foregroundMicAllowed: Boolean,
        isSecurityException: Boolean
    ): Boolean = hasMicPermission && foregroundMicAllowed && !isSecurityException

    /**
     * Adaptive HTTP command safety-net cadence.
     * Avoids rapid HTTP/DNS wakeups when offline or when live WebSocket is already active,
     * and applies exponential backoff when polling without WebSocket.
     */
    fun computeCommandPollDelayMs(
        hasNetwork: Boolean,
        isSocketConnected: Boolean,
        consecutiveFailures: Int = 0
    ): Long {
        return when {
            !hasNetwork -> 600_000L
            isSocketConnected -> 900_000L
            else -> computeBackoffDelayMs(consecutiveFailures + 1, baseMs = 60_000L, maxMs = 300_000L)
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
            isHiddenRecording && normBtn == "START" -> {
                if (normSrc.startsWith("AUTO_")) {
                    false to "🟢 Mic Active (Stealth Recovered)"
                } else {
                    false to "🟢 Mic Active (Stealth)"
                }
            }
            isHiddenRecording && normBtn != "START" -> {
                false to "🕵️ Remote/Hidden Active (Main Idle)"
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

        val isAnyRecActive = isMainRecording || isHiddenRecording
        val effectiveStopSrc = if (isAnyRecActive && normSrc.startsWith("AUTO_")) "NONE" else normSrc
        val effectiveStopReason = if (isAnyRecActive && normSrc.startsWith("AUTO_")) "" else cleanReason

        return MainControlSnapshot(
            lastMainButton = normBtn,
            lastMainButtonAt = lastMainButtonAt,
            lastStopSource = effectiveStopSrc,
            lastStopReason = effectiveStopReason,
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

    /**
     * Returns true when a PCM16 buffer is non-empty and consists entirely of digital zeros (0x00),
     * which indicates silent OS mic muting rather than real ambient noise.
     */
    fun isAllZeroPcm16(pcmData: ByteArray, length: Int): Boolean {
        val sampleBytes = (length / 2) * 2
        if (sampleBytes <= 0 || length > pcmData.size) return false
        for (i in 0 until sampleBytes) {
            if (pcmData[i].toInt() != 0) return false
        }
        return true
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
    private var lastEmitMs: Long = 0L
    private var lastTempEmitMs: Long = 0L

    @Synchronized
    fun shouldEmit(
        pct: Int,
        powerSource: String,
        tempC: Int,
        isCharging: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val current = Snapshot(pct, powerSource, tempC, isCharging)
        val prev = lastSnapshot
        if (prev == null) {
            lastSnapshot = current
            lastEmitMs = nowMs
            lastTempEmitMs = nowMs
            return true
        }

        // Power source / charging state transitions always emit immediately
        if (powerSource != prev.powerSource || isCharging != prev.isCharging) {
            lastSnapshot = current
            lastEmitMs = nowMs
            lastTempEmitMs = nowMs
            return true
        }

        // Battery percentage change emits immediately (changes naturally over minutes)
        if (pct != prev.pct) {
            lastSnapshot = current
            lastEmitMs = nowMs
            if (tempC != prev.tempC) {
                lastTempEmitMs = nowMs
            }
            return true
        }

        // Temperature-only change: 2-minute cadence (immediate only when crossing thermal stage boundaries)
        if (tempC != prev.tempC) {
            val crossedThermal = (tempC >= 42 && prev.tempC < 42) ||
                (tempC >= 46 && prev.tempC < 46) ||
                (tempC <= 40 && prev.tempC >= 42)
            val tempDelta = kotlin.math.abs(tempC - prev.tempC)
            val tempIntervalMs = maxOf(120_000L, TelemetrySyncPolicy.computeBatteryEventMinGapMs(pct, isCharging))
            val bigShiftReady = tempDelta >= 2 && (nowMs - lastTempEmitMs) >= 120_000L
            val slowDriftReady = (nowMs - lastTempEmitMs) >= tempIntervalMs

            if (crossedThermal || bigShiftReady || slowDriftReady) {
                lastSnapshot = current
                lastEmitMs = nowMs
                lastTempEmitMs = nowMs
                return true
            }
        }

        return false
    }
}

/**
 * Deduplicates live telemetry bursts across multiple asynchronous callers
 * (WebSocket connect, config sync, screen/network receivers, periodic polling)
 * so identical state snapshots are never spammed back-to-back.
 */
class LiveTelemetryDeduplicator {
    data class StateKey(
        val batteryPct: Int,
        val powerSource: String,
        val batteryTemp: Int,
        val screenOn: Boolean,
        val isUnlocked: Boolean,
        val route: String,
        val ringerMode: String,
        val dnd: Boolean,
        val dndMode: String,
        val netOn: Boolean,
        val netType: String,
        val posture: String,
        val isMoving: Boolean,
        val callCode: String,
        val mainRecording: Boolean,
        val hiddenRecording: Boolean,
        val lastStopSource: String,
        val ecoMode: Boolean,
        val noiseSuppression: Boolean = false,
        val hiddenArmed: Boolean = false,
        val micRetrying: Boolean = false
    )

    private var lastState: StateKey? = null
    private var lastSentAtMs: Long = 0L

    @Synchronized
    fun shouldSend(
        state: StateKey,
        nowMs: Long,
        minRepeatMs: Long,
        force: Boolean = false,
        forceMinGapMs: Long = 0L
    ): Boolean {
        val prev = lastState
        val stateChanged = prev == null || state != prev
        val forceAllowed = force && (stateChanged || forceMinGapMs <= 0L || (nowMs - lastSentAtMs) >= forceMinGapMs)
        if (forceAllowed || stateChanged || (nowMs - lastSentAtMs) >= minRepeatMs) {
            lastState = state
            lastSentAtMs = nowMs
            return true
        }
        return false
    }

    @Synchronized
    fun lastSentAt(): Long = lastSentAtMs

    @Synchronized
    fun reset() {
        lastState = null
        lastSentAtMs = 0L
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
