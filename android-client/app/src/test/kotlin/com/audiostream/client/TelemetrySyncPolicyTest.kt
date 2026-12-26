package com.audiostream.client

object TelemetrySyncPolicyTest {
    private var passed = 0
    private var failed = 0

    private fun check(condition: Boolean, msg: String) {
        if (condition) {
            println("  PASS: $msg")
            passed++
        } else {
            System.err.println("  FAIL: $msg")
            failed++
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        println("=== TELEMETRY SYNC POLICY TEST SUITE ===")

        // 1. Exponential cooldown progression
        check(TelemetrySyncPolicy.computeRetryCooldownMs(0) == 0L, "0 attempts -> 0ms cooldown")
        check(TelemetrySyncPolicy.computeRetryCooldownMs(1) == 30_000L, "1 attempt -> 30s cooldown")
        check(TelemetrySyncPolicy.computeRetryCooldownMs(2) == 60_000L, "2 attempts -> 60s cooldown")
        check(TelemetrySyncPolicy.computeRetryCooldownMs(3) == 120_000L, "3 attempts -> 2m cooldown")
        check(TelemetrySyncPolicy.computeRetryCooldownMs(4) == 300_000L, "4 attempts -> 5m cooldown")
        check(TelemetrySyncPolicy.computeRetryCooldownMs(5) == 900_000L, "5+ attempts -> 15m cap")
        check(TelemetrySyncPolicy.computeRetryCooldownMs(9) == 900_000L, "9 attempts -> 15m cap")

        // 2. Backoff state behavior across un-acked retries, rejected ACKs, reconnect, and confirmed ACK
        val backoff = FileUploadBackoff()
        val f = "telemetry_2026-11-28_08.txt.gz"
        check(backoff.shouldSend(f, 0L), "fresh file can send immediately")
        backoff.markSent(f, 0L)
        check(!backoff.shouldSend(f, 29_000L), "attempt 1 blocks at 29s")
        check(backoff.shouldSend(f, 30_000L), "attempt 1 allows at 30s")

        backoff.markSent(f, 30_000L)
        check(!backoff.shouldSend(f, 65_000L), "attempt 2 blocks at +35s (needs 60s)")
        check(backoff.shouldSend(f, 90_000L), "attempt 2 allows at +60s")
        check(backoff.shouldSend(f, 35_000L, ignoreBackoff = true), "manual SYNC bypasses backoff")

        // Rejected ACK must preserve backoff rather than resetting to instant retry
        backoff.markAck(f, confirmed = false)
        check(!backoff.shouldSend(f, 45_000L), "error ACK keeps existing backoff active")

        // Confirmed ACK clears backoff completely
        backoff.markAck(f, confirmed = true)
        check(backoff.shouldSend(f, 45_000L), "confirmed ACK clears backoff")

        // clearAll (reconnect) resets backoff so freshly redeployed server gets immediate retry
        backoff.markSent(f, 100_000L)
        check(!backoff.shouldSend(f, 105_000L), "blocks right after send before reconnect")
        backoff.clearAll()
        check(backoff.shouldSend(f, 105_000L), "clearAll on reconnect resets backoff")

        // 3. Battery change filter suppresses duplicate voltage-only & ±1°C jitter broadcasts
        val filter = BatteryTelemetryFilter()
        val t0 = 1_000_000L
        check(filter.shouldEmit(50, "CBAT", 32, false, nowMs = t0), "first battery state emits")
        check(!filter.shouldEmit(50, "CBAT", 32, false, nowMs = t0 + 5_000L), "identical battery state suppressed")
        check(!filter.shouldEmit(50, "CBAT", 31, false, nowMs = t0 + 10_000L), "1C temp jitter suppressed")
        check(!filter.shouldEmit(50, "CBAT", 32, false, nowMs = t0 + 15_000L), "1C temp bounce back suppressed")
        check(!filter.shouldEmit(50, "CBAT", 34, false, nowMs = t0 + 70_000L), "temp change suppressed before 2m cadence")
        check(filter.shouldEmit(50, "CBAT", 34, false, nowMs = t0 + 125_000L), ">=2C temp shift emits at 2m cadence")
        check(filter.shouldEmit(50, "CBAT", 35, false, nowMs = t0 + 250_000L), "1C temp drift emits at 2m cadence")
        check(filter.shouldEmit(50, "CBAT", 42, false, nowMs = t0 + 255_000L), "thermal threshold >=42C emits immediately")
        check(filter.shouldEmit(49, "CBAT", 42, false, nowMs = t0 + 256_000L), "battery % drop emits")
        check(!filter.shouldEmit(49, "CBAT", 42, false, nowMs = t0 + 260_000L), "repeat of 49% suppressed")
        check(filter.shouldEmit(49, "CAC", 42, true, nowMs = t0 + 261_000L), "power source/charging change emits immediately")

        // 4. Network ON/OFF formatting and change deduplication
        check(TelemetrySyncPolicy.formatNetworkTelemetryLabel(false, "OFF") == "📵 Net: OFF", "net off label")
        check(TelemetrySyncPolicy.formatNetworkTelemetryLabel(true, "WIFI") == "📶 Net: WiFi", "wifi label")
        check(TelemetrySyncPolicy.formatNetworkTelemetryLabel(true, "CELL") == "📱 Net: Mobile", "mobile label")
        check(TelemetrySyncPolicy.formatNetworkTelemetryLabel(true, "ETH") == "🌐 Net: Ethernet", "eth label")
        check(TelemetrySyncPolicy.formatNetworkTelemetryLabel(true, "VPN") == "🔒 Net: VPN", "vpn label")
        check(TelemetrySyncPolicy.formatNetworkTelemetryLabel(true, "ON") == "🌐 Net: ON", "generic net on label")

        val netFilter = NetworkTelemetryFilter()
        check(netFilter.shouldEmit(true, "WIFI"), "first net state emits")
        check(!netFilter.shouldEmit(true, "WIFI"), "identical net state suppressed")
        check(netFilter.shouldEmit(false, "OFF"), "net turned off emits")
        check(!netFilter.shouldEmit(false, "OFF"), "repeated net off suppressed")
        check(netFilter.shouldEmit(true, "CELL"), "net turned on mobile emits")
        netFilter.record(true, "WIFI")
        check(!netFilter.shouldEmit(true, "WIFI"), "recorded state prevents duplicate callback emit")

        // 5. Main App button vs Auto-Stop comparison policy
        val sActive = TelemetrySyncPolicy.evaluateMainControlSnapshot(
            isMainRecording = true, isHiddenRecording = false,
            lastMainButton = "START", lastMainButtonAt = 1000L,
            lastStopSource = "NONE", lastStopReason = "", lastStopAt = 0L
        )
        check(!sActive.isAutoStopped && sActive.comparisonLabel.contains("User Start"), "active user-started main recording")

        val sUserStop = TelemetrySyncPolicy.evaluateMainControlSnapshot(
            isMainRecording = false, isHiddenRecording = false,
            lastMainButton = "STOP", lastMainButtonAt = 2000L,
            lastStopSource = "USER_CLICK", lastStopReason = "User clicked Stop in Main App", lastStopAt = 2000L
        )
        check(!sUserStop.isAutoStopped && sUserStop.comparisonLabel.contains("User Click"), "explicit user click stop")

        val sAutoKill = TelemetrySyncPolicy.evaluateMainControlSnapshot(
            isMainRecording = false, isHiddenRecording = false,
            lastMainButton = "START", lastMainButtonAt = 1000L,
            lastStopSource = "AUTO_OS_KILL", lastStopReason = "Killed by OS", lastStopAt = 5000L
        )
        check(sAutoKill.isAutoStopped && sAutoKill.comparisonLabel.contains("Not User Click"), "auto OS kill flagged when user last clicked START")

        val sAutoAfterPrevStop = TelemetrySyncPolicy.evaluateMainControlSnapshot(
            isMainRecording = false, isHiddenRecording = false,
            lastMainButton = "STOP", lastMainButtonAt = 1000L,
            lastStopSource = "AUTO_BATTERY", lastStopReason = "Critical Battery <= 1%", lastStopAt = 4000L
        )
        check(sAutoAfterPrevStop.isAutoStopped && sAutoAfterPrevStop.comparisonLabel.contains("Critical Battery"), "later auto-stop overrides older user STOP")

        val formattedCtrl = TelemetrySyncPolicy.formatMainControlLabel(sAutoKill)
        check(formattedCtrl.startsWith("🎮 Btn:▶Start / ") && !formattedCtrl.contains("|"), "main control log column contains no extra pipes")

        val sHiddenActiveAfterOldAuto = TelemetrySyncPolicy.evaluateMainControlSnapshot(
            isMainRecording = false, isHiddenRecording = true,
            lastMainButton = "NONE", lastMainButtonAt = 0L,
            lastStopSource = "AUTO_HW_ERROR", lastStopReason = "Old mic error", lastStopAt = 1000L
        )
        check(!sHiddenActiveAfterOldAuto.isAutoStopped && sHiddenActiveAfterOldAuto.comparisonLabel.contains("Hidden Active"),
            "active hidden recording clears stale auto-stop warning when main wasn't started")

        val sMainRecoveredAfterYield = TelemetrySyncPolicy.evaluateMainControlSnapshot(
            isMainRecording = true, isHiddenRecording = true,
            lastMainButton = "START", lastMainButtonAt = 1000L,
            lastStopSource = "AUTO_MIC_CONFLICT", lastStopReason = "Microphone auto-yielded to external app", lastStopAt = 2000L
        )
        check(
            !sMainRecoveredAfterYield.isAutoStopped &&
                sMainRecoveredAfterYield.lastStopSource == "NONE" &&
                sMainRecoveredAfterYield.lastStopReason.isEmpty() &&
                sMainRecoveredAfterYield.comparisonLabel.contains("User Start"),
            "recovered main recording clears stale AUTO_MIC_CONFLICT reason"
        )

        val sStealthRecoveredAfterMainStart = TelemetrySyncPolicy.evaluateMainControlSnapshot(
            isMainRecording = false, isHiddenRecording = true,
            lastMainButton = "START", lastMainButtonAt = 1000L,
            lastStopSource = "AUTO_OS_KILL", lastStopReason = "Main recording interrupted by OS; Stealth recovered", lastStopAt = 2000L
        )
        check(
            !sStealthRecoveredAfterMainStart.isAutoStopped &&
                sStealthRecoveredAfterMainStart.lastStopSource == "NONE" &&
                sStealthRecoveredAfterMainStart.lastStopReason.isEmpty() &&
                sStealthRecoveredAfterMainStart.comparisonLabel.contains("Stealth Recovered") &&
                sStealthRecoveredAfterMainStart.comparisonLabel.contains("🟢"),
            "active stealth recording after user START shows green recovered status instead of auto-stop error"
        )

        val sStealthActiveWithMainStart = TelemetrySyncPolicy.evaluateMainControlSnapshot(
            isMainRecording = false, isHiddenRecording = true,
            lastMainButton = "START", lastMainButtonAt = 1000L,
            lastStopSource = "NONE", lastStopReason = "", lastStopAt = 0L
        )
        check(
            !sStealthActiveWithMainStart.isAutoStopped &&
                sStealthActiveWithMainStart.comparisonLabel.contains("🟢 Mic Active"),
            "active stealth recording with main START button shows green Mic Active"
        )

        // 6. Battery-saving backoff and adaptive telemetry/command polling policies
        check(TelemetrySyncPolicy.computeBackoffDelayMs(1, 2_000L, 120_000L) == 2_000L, "backoff step 1 -> 2s")
        check(TelemetrySyncPolicy.computeBackoffDelayMs(2, 2_000L, 120_000L) == 4_000L, "backoff step 2 -> 4s")
        check(TelemetrySyncPolicy.computeBackoffDelayMs(5, 2_000L, 120_000L) == 32_000L, "backoff step 5 -> 32s")
        check(TelemetrySyncPolicy.computeBackoffDelayMs(10, 2_000L, 120_000L) == 120_000L, "backoff caps cleanly at 2m")

        check(TelemetrySyncPolicy.computeTelemetryIntervalMs(isRecording = true, isScreenOn = false) == 60_000L, "telemetry 60s when recording")
        check(TelemetrySyncPolicy.computeTelemetryIntervalMs(isRecording = false, isScreenOn = true) == 180_000L, "telemetry 3m when screen on standby")
        check(TelemetrySyncPolicy.computeTelemetryIntervalMs(isRecording = false, isScreenOn = false) == 300_000L, "telemetry 5m when screen off standby moving")
        check(TelemetrySyncPolicy.computeTelemetryIntervalMs(isRecording = false, isScreenOn = false, isMoving = false) == 450_000L, "telemetry 7.5m when stationary screen off standby")
        check(TelemetrySyncPolicy.computeTelemetryIntervalMs(isRecording = true, isScreenOn = false, batteryPct = 80, isCharging = true) == 30_000L, "telemetry 30s when recording on charger")
        check(TelemetrySyncPolicy.computeTelemetryIntervalMs(isRecording = true, isScreenOn = false, batteryPct = 35, isCharging = false) == 120_000L, "telemetry 2m when recording at 35% battery")
        check(TelemetrySyncPolicy.computeTelemetryIntervalMs(isRecording = true, isScreenOn = true, batteryPct = 15, isCharging = false) == 180_000L, "telemetry 3m when recording below 20% battery")
        check(TelemetrySyncPolicy.computeTelemetryIntervalMs(isRecording = false, isScreenOn = true, batteryPct = 15, isCharging = false) == 600_000L, "telemetry 10m screen-on standby below 20% battery")
        check(TelemetrySyncPolicy.computeTelemetryIntervalMs(isRecording = false, isScreenOn = false, batteryPct = 15, isCharging = false, isMoving = false) == 900_000L, "telemetry 15m screen-off standby below 20% battery")
        check(TelemetrySyncPolicy.computeTelemetryIntervalMs(isRecording = true, isScreenOn = false, batteryPct = 80, isCharging = false, isInCall = true) == 30_000L, "telemetry boosts to 30s during active call")
        check(TelemetrySyncPolicy.computeTelemetryIntervalMs(isRecording = true, isScreenOn = false, batteryPct = 35, isCharging = false, isInCall = true) == 45_000L, "telemetry boosts to 45s during call at 35% battery")

        check(TelemetrySyncPolicy.computeBatteryEventMinGapMs(batteryPct = 80, isCharging = true) == 30_000L, "charging battery event gap 30s")
        check(TelemetrySyncPolicy.computeBatteryEventMinGapMs(batteryPct = 80, isCharging = false) == 60_000L, "healthy battery event gap 60s")
        check(TelemetrySyncPolicy.computeBatteryEventMinGapMs(batteryPct = 35, isCharging = false) == 90_000L, "mid battery event gap 90s")
        check(TelemetrySyncPolicy.computeBatteryEventMinGapMs(batteryPct = 15, isCharging = false) == 180_000L, "low battery event gap 180s")

        check(TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(2, batteryPct = 80, isCharging = true) == 2, "charging keeps configured 2s chunk")
        check(TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(2, batteryPct = 80, isCharging = false) == 2, "battery >=50% respects configured 2s chunk")
        check(TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(2, batteryPct = 35, isCharging = false) == 2, "battery 15-49% respects configured 2s chunk")
        check(TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(30, batteryPct = 80, isCharging = false) == 30, "battery >=50% respects configured 30s chunk")
        check(TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(2, batteryPct = 14, isCharging = false) == 30, "critical battery <15% sets 30s chunk frequency")
        check(TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(10, batteryPct = 10, isCharging = false) == 30, "critical battery <15% upgrades 10s -> 30s")
        check(TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(45, batteryPct = 10, isCharging = false) == 45, "critical battery <15% preserves even slower 45s config")
        check(TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(2, batteryPct = 80, isCharging = false, isScreenOn = false) == 15, "screen-off on battery batches 2s -> 15s to let radio sleep")
        check(TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(2, batteryPct = 80, isCharging = true, isScreenOn = false) == 2, "screen-off while charging keeps configured 2s chunk")
        check(TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(30, batteryPct = 80, isCharging = false, isScreenOn = false) == 30, "screen-off preserves slower 30s config")

        check(TelemetrySyncPolicy.shouldAutoEnableEco(19, isCharging = false, currentAutoEco = false), "auto-Eco enables below 20% on battery")
        check(TelemetrySyncPolicy.shouldAutoEnableEco(22, isCharging = false, currentAutoEco = true), "auto-Eco holds in 20-24% hysteresis band")
        check(!TelemetrySyncPolicy.shouldAutoEnableEco(25, isCharging = false, currentAutoEco = true), "auto-Eco clears at >=25%")
        check(!TelemetrySyncPolicy.shouldAutoEnableEco(10, isCharging = true, currentAutoEco = true), "auto-Eco clears immediately on charger")

        // 8. 2-stage dynamic thermal protection (mitigate at 42-45C, pause only at >=46C / >=47C charging)
        check(TelemetrySyncPolicy.evaluateThermalStage(41, isCharging = false, ThermalStage.NORMAL) == ThermalStage.NORMAL, "41C on battery stays NORMAL (no false shutoff)")
        check(TelemetrySyncPolicy.evaluateThermalStage(42, isCharging = false, ThermalStage.NORMAL) == ThermalStage.MITIGATE, "42C on battery enters MITIGATE (keeps recording)")
        check(TelemetrySyncPolicy.evaluateThermalStage(41, isCharging = false, ThermalStage.MITIGATE) == ThermalStage.MITIGATE, "41C holds MITIGATE hysteresis")
        check(TelemetrySyncPolicy.evaluateThermalStage(40, isCharging = false, ThermalStage.MITIGATE) == ThermalStage.NORMAL, "40C clears MITIGATE back to NORMAL")
        check(TelemetrySyncPolicy.evaluateThermalStage(45, isCharging = false, ThermalStage.MITIGATE) == ThermalStage.MITIGATE, "45C on battery still mitigates without killing mic")
        check(TelemetrySyncPolicy.evaluateThermalStage(46, isCharging = false, ThermalStage.MITIGATE) == ThermalStage.PAUSE, "46C on battery enters PAUSE")
        check(TelemetrySyncPolicy.evaluateThermalStage(46, isCharging = true, ThermalStage.MITIGATE) == ThermalStage.MITIGATE, "46C while fast-charging stays MITIGATE (pauses at 47C)")
        check(TelemetrySyncPolicy.evaluateThermalStage(47, isCharging = true, ThermalStage.MITIGATE) == ThermalStage.PAUSE, "47C while charging enters PAUSE")
        check(TelemetrySyncPolicy.evaluateThermalStage(42, isCharging = false, ThermalStage.PAUSE) == ThermalStage.MITIGATE, "42C resumes from PAUSE into MITIGATE")
        check(TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(2, batteryPct = 80, isCharging = true, tempC = 43) == 30, "43C bumps chunk duration to 30s to cool down")
        check(TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(2, batteryPct = 80, isCharging = true, tempC = 44) == 60, "44C bumps chunk duration to 60s to cool down")

        check(TelemetrySyncPolicy.computeCommandPollDelayMs(hasNetwork = false, isSocketConnected = false) == 600_000L, "command poll sleeps 10m when offline")
        check(TelemetrySyncPolicy.computeCommandPollDelayMs(hasNetwork = true, isSocketConnected = true) == 900_000L, "command poll 15m safety net when WS connected")
        check(TelemetrySyncPolicy.computeCommandPollDelayMs(hasNetwork = true, isSocketConnected = false, consecutiveFailures = 0) == 60_000L, "command poll 60s fallback step 1 when online without WS")
        check(TelemetrySyncPolicy.computeCommandPollDelayMs(hasNetwork = true, isSocketConnected = false, consecutiveFailures = 2) == 240_000L, "command poll backs off to 4m on repeated empty/error polls without WS")

        // 7. Live telemetry payload burst deduplication
        val dedup = LiveTelemetryDeduplicator()
        val s1 = LiveTelemetryDeduplicator.StateKey(
            batteryPct = 49, powerSource = "CBAT", batteryTemp = 31,
            screenOn = true, isUnlocked = true, route = "SPK", ringerMode = "RS",
            dnd = true, dndMode = "PRIORITY", netOn = true, netType = "CELL",
            posture = "OPEN", isMoving = false, callCode = "AIDLE",
            mainRecording = false, hiddenRecording = false, lastStopSource = "NONE", ecoMode = false
        )
        check(dedup.shouldSend(s1, nowMs = 10_000L, minRepeatMs = 60_000L), "first live telemetry emits")
        check(!dedup.shouldSend(s1, nowMs = 11_000L, minRepeatMs = 60_000L), "duplicate burst within 1s suppressed")
        check(!dedup.shouldSend(s1, nowMs = 35_000L, minRepeatMs = 60_000L), "identical state within repeat window suppressed")
        check(dedup.shouldSend(s1, nowMs = 75_000L, minRepeatMs = 60_000L), "identical state emits after dynamic interval elapses")
        val s2 = s1.copy(screenOn = false, isUnlocked = false)
        check(dedup.shouldSend(s2, nowMs = 76_000L, minRepeatMs = 60_000L), "meaningful state change emits immediately")
        val s3 = s2.copy(noiseSuppression = true)
        check(dedup.shouldSend(s3, nowMs = 77_000L, minRepeatMs = 60_000L), "noiseSuppression toggle emits immediately")

        // 9. AudioNoiseProcessor DSP checks (pass-through when OFF, rumble/noise attenuation when ON)
        val dsp = AudioNoiseProcessor(sampleRate = 16000)
        fun makeTonePcm(freqHz: Double, amp: Double, samples: Int): ByteArray {
            val out = ByteArray(samples * 2)
            for (i in 0 until samples) {
                val v = (kotlin.math.sin(2.0 * Math.PI * freqHz * i / 16000.0) * amp).toInt().coerceIn(-32768, 32767)
                out[i * 2] = (v and 0xFF).toByte()
                out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }
            return out
        }
        fun rmsOf(pcm: ByteArray): Double {
            var sum = 0.0
            val count = pcm.size / 2
            for (i in 0 until count) {
                val lo = pcm[i * 2].toInt() and 0xFF
                val hi = pcm[i * 2 + 1].toInt()
                val s = ((hi shl 8) or lo).toShort().toDouble()
                sum += s * s
            }
            return kotlin.math.sqrt(sum / count)
        }

        val rawHum = makeTonePcm(50.0, 4000.0, 3200)
        val rawHumCopy = rawHum.copyOf()
        dsp.processInPlace(rawHumCopy, rawHumCopy.size, enabled = false)
        check(rawHum.contentEquals(rawHumCopy), "DSP OFF leaves PCM untouched")

        val rumble = makeTonePcm(45.0, 2000.0, 3200)
        val rumbleBefore = rmsOf(rumble)
        dsp.processInPlace(rumble, rumble.size, enabled = true)
        val rumbleAfter = rmsOf(rumble)
        check(rumbleAfter < rumbleBefore * 0.45, "DSP ON attenuates 45Hz wind/hum rumble ($rumbleAfter < ${rumbleBefore * 0.45})")

        dsp.reset()
        val speech = makeTonePcm(1200.0, 12000.0, 3200)
        val speechBefore = rmsOf(speech)
        dsp.processInPlace(speech, speech.size, enabled = true)
        val speechAfter = rmsOf(speech)
        check(speechAfter > speechBefore * 0.70, "DSP ON preserves 1200Hz voice band ($speechAfter > ${speechBefore * 0.70})")

        // 10. Mic recovery delay & recoverability classification
        check(TelemetrySyncPolicy.computeMicRecoveryDelayMs(0) == 10_000L, "mic yield base poll 10s")
        check(TelemetrySyncPolicy.computeMicRecoveryDelayMs(1) == 5_000L, "mic hw retry #1 -> 5s")
        check(TelemetrySyncPolicy.computeMicRecoveryDelayMs(2) == 5_000L, "mic hw retry #2 -> 5s")
        check(TelemetrySyncPolicy.computeMicRecoveryDelayMs(3) == 10_000L, "mic hw retry #3 -> 10s")
        check(TelemetrySyncPolicy.computeMicRecoveryDelayMs(6) == 15_000L, "mic hw retry #6 -> 15s")
        check(TelemetrySyncPolicy.computeMicRecoveryDelayMs(11) == 30_000L, "mic hw retry #11 -> 30s cap")
        check(
            TelemetrySyncPolicy.isAudioHardwareErrorRecoverable(
                hasMicPermission = true,
                foregroundMicAllowed = true,
                isSecurityException = false
            ),
            "AudioRecord uninitialized with permission + FGS mic is recoverable"
        )
        check(
            !TelemetrySyncPolicy.isAudioHardwareErrorRecoverable(
                hasMicPermission = false,
                foregroundMicAllowed = true,
                isSecurityException = false
            ),
            "missing RECORD_AUDIO permission is non-recoverable"
        )
        check(
            !TelemetrySyncPolicy.isAudioHardwareErrorRecoverable(
                hasMicPermission = true,
                foregroundMicAllowed = false,
                isSecurityException = false
            ),
            "blocked foreground mic promotion is non-recoverable"
        )
        check(
            !TelemetrySyncPolicy.isAudioHardwareErrorRecoverable(
                hasMicPermission = true,
                foregroundMicAllowed = true,
                isSecurityException = true
            ),
            "SecurityException during AudioRecord init is non-recoverable"
        )

        // 11. Dead-mic digital zero PCM detection
        val zeros = ByteArray(1024)
        check(TelemetrySyncPolicy.isAllZeroPcm16(zeros, zeros.size), "pure 0x00 PCM buffer detected as all-zero")
        val nonZero = ByteArray(1024).apply { this[512] = 1 }
        check(!TelemetrySyncPolicy.isAllZeroPcm16(nonZero, nonZero.size), "buffer with ambient sample is not all-zero")
        check(!TelemetrySyncPolicy.isAllZeroPcm16(zeros, 0), "empty read is not treated as all-zero")

        // 12. Background-restricted mic recovery backoff, multi-source diagnostic, and wake resurrection policy
        check(
            TelemetrySyncPolicy.computeMicRecoveryDelayMs(1, isBackgroundRestricted = true) == 15_000L,
            "bg-restricted retry #1 -> 15s"
        )
        check(
            TelemetrySyncPolicy.computeMicRecoveryDelayMs(2, isBackgroundRestricted = true) == 30_000L,
            "bg-restricted retry #2 -> 30s"
        )
        check(
            TelemetrySyncPolicy.computeMicRecoveryDelayMs(3, isBackgroundRestricted = true) == 60_000L,
            "bg-restricted retry #3 -> 60s"
        )
        check(
            TelemetrySyncPolicy.computeMicRecoveryDelayMs(4, isBackgroundRestricted = true) == 300_000L,
            "bg-restricted retry #4 -> 5m"
        )
        check(
            TelemetrySyncPolicy.computeMicRecoveryDelayMs(5, isBackgroundRestricted = true) == 900_000L,
            "bg-restricted retry #5+ -> 15m cap"
        )

        val bgBlockedMsg = TelemetrySyncPolicy.describeMicInitFailure(
            sourceAttempts = listOf("src=1:state=0", "src=6:state=0", "src=0:state=0"),
            appOpsAllowed = false,
            screenOn = false
        )
        check(
            bgBlockedMsg.contains("src=1:state=0") && bgBlockedMsg.contains("src=6:state=0") && bgBlockedMsg.contains("src=0:state=0"),
            "diagnostic lists all attempted AudioSources"
        )
        check(
            bgBlockedMsg.contains("OS background mic policy blocked", ignoreCase = true),
            "diagnostic flags AppOps background mic block"
        )

        val screenOffMsg = TelemetrySyncPolicy.describeMicInitFailure(
            sourceAttempts = listOf("src=1:state=0", "src=6:state=0"),
            appOpsAllowed = true,
            screenOn = false
        )
        check(
            screenOffMsg.contains("screen=OFF"),
            "diagnostic includes screen=OFF context when screen is off"
        )

        check(
            TelemetrySyncPolicy.resolveStartupAction(
                isRunning = false, isStandbyMode = false, wasRunningPref = true, isStandbyPref = false
            ) == "START_HIDDEN",
            "resurrects hidden recording when wasRunningPref=true"
        )
        check(
            TelemetrySyncPolicy.resolveStartupAction(
                isRunning = false, isStandbyMode = false, wasRunningPref = false, isStandbyPref = true
            ) == "STANDBY",
            "resurrects standby when wasRunningPref=false and isStandbyPref=true"
        )
        check(
            TelemetrySyncPolicy.resolveStartupAction(
                isRunning = true, isStandbyMode = false, wasRunningPref = true, isStandbyPref = true
            ) == null,
            "no resurrection action needed when already running"
        )

        // 13. LiveTelemetryDeduplicator forceMinGapMs coalescing + micRetrying/hiddenArmed tracking
        val forceDedup = LiveTelemetryDeduplicator()
        val baseKey = LiveTelemetryDeduplicator.StateKey(
            batteryPct = 82, powerSource = "CBAT", batteryTemp = 34,
            screenOn = false, isUnlocked = false, route = "SPK", ringerMode = "RV",
            dnd = false, dndMode = "OFF", netOn = true, netType = "CELL",
            posture = "OPEN", isMoving = false, callCode = "AIDLE",
            mainRecording = false, hiddenRecording = false,
            lastStopSource = "AUTO_HW_ERROR", ecoMode = false, noiseSuppression = false,
            hiddenArmed = true, micRetrying = true
        )
        check(
            forceDedup.shouldSend(baseKey, nowMs = 10_000L, minRepeatMs = 60_000L, force = true, forceMinGapMs = 1_500L),
            "first forced telemetry emits"
        )
        check(
            !forceDedup.shouldSend(baseKey, nowMs = 10_500L, minRepeatMs = 60_000L, force = true, forceMinGapMs = 1_500L),
            "identical forced burst within 1.5s is suppressed"
        )
        check(
            forceDedup.shouldSend(baseKey.copy(micRetrying = false, hiddenRecording = true), nowMs = 10_600L, minRepeatMs = 60_000L, force = true, forceMinGapMs = 1_500L),
            "changed StateKey emits immediately even within 1.5s force window"
        )
        check(
            forceDedup.shouldSend(baseKey.copy(micRetrying = false, hiddenRecording = true), nowMs = 10_700L, minRepeatMs = 60_000L, force = true, forceMinGapMs = 0L),
            "explicit manual sync (forceMinGapMs=0) always emits"
        )

        // 14. Post-call / 15-hour FGS mic promotion preservation, AppOps mode diagnostics, and zero-PCM grace period
        check(
            TelemetrySyncPolicy.shouldSkipForegroundMicRepromotion(
                requiresMic = true, isMicForegroundPromoted = true, sdkInt = 34, forceRefresh = false
            ),
            "skips redundant background startForeground(MIC) when already promoted"
        )
        check(
            !TelemetrySyncPolicy.shouldSkipForegroundMicRepromotion(
                requiresMic = true, isMicForegroundPromoted = true, sdkInt = 34, forceRefresh = true
            ),
            "allows explicit foreground refresh of startForeground(MIC)"
        )
        check(
            !TelemetrySyncPolicy.shouldSkipForegroundMicRepromotion(
                requiresMic = true, isMicForegroundPromoted = false, sdkInt = 34, forceRefresh = false
            ),
            "promotes when service does not yet hold microphone FGS type"
        )

        check(TelemetrySyncPolicy.formatAppOpsMode(0) == "ALLOWED(0)", "formats AppOps ALLOWED")
        check(TelemetrySyncPolicy.formatAppOpsMode(1) == "IGNORED(1)", "formats AppOps IGNORED")
        check(TelemetrySyncPolicy.formatAppOpsMode(4) == "FOREGROUND(4)", "formats AppOps FOREGROUND")

        val whileInUseMsg = TelemetrySyncPolicy.describeMicInitFailure(
            sourceAttempts = listOf("src=1:state=0"),
            appOpsAllowed = false,
            screenOn = false,
            appOpsMode = 4,
            sdkInt = 34,
            audioMode = 0
        )
        check(
            whileInUseMsg.contains("while-in-use mic restricted") &&
                whileInUseMsg.contains("op=FOREGROUND(4)") &&
                whileInUseMsg.contains("sdk=34") &&
                whileInUseMsg.contains("amode=0"),
            "diagnostic distinguishes MODE_FOREGROUND(4) with sdk and audioMode"
        )

        check(
            !TelemetrySyncPolicy.shouldTriggerZeroPcmRecovery(
                consecutiveZeroBytes = 32000L * 6L,
                byteRate = 32000,
                recordingStateActive = true
            ),
            "does not tear down active AudioRecord on brief 6s zero-PCM glitch"
        )
        check(
            TelemetrySyncPolicy.shouldTriggerZeroPcmRecovery(
                consecutiveZeroBytes = 32000L * 15L,
                byteRate = 32000,
                recordingStateActive = true
            ),
            "triggers recovery after sustained 15s pure zero PCM"
        )
        check(
            TelemetrySyncPolicy.shouldTriggerZeroPcmRecovery(
                consecutiveZeroBytes = 32000L * 6L,
                byteRate = 32000,
                recordingStateActive = false
            ),
            "triggers fast 6s recovery if AudioRecord recordingState already stopped"
        )

        println("Results: $passed PASSED, $failed FAILED")
        if (failed > 0) System.exit(1)
    }
}
