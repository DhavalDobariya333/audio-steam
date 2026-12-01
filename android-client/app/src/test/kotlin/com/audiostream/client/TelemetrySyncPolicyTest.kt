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

        // 3. Battery change filter suppresses duplicate voltage-only ACTION_BATTERY_CHANGED broadcasts
        val filter = BatteryTelemetryFilter()
        check(filter.shouldEmit(50, "CBAT", 32, false), "first battery state emits")
        check(!filter.shouldEmit(50, "CBAT", 32, false), "identical battery state suppressed")
        check(filter.shouldEmit(49, "CBAT", 32, false), "battery % drop emits")
        check(!filter.shouldEmit(49, "CBAT", 32, false), "repeat of 49% suppressed")
        check(filter.shouldEmit(49, "CAC", 32, true), "power source/charging change emits")
        check(filter.shouldEmit(49, "CAC", 33, true), "temperature change emits")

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

        // 6. Battery-saving backoff and adaptive telemetry/command polling policies
        check(TelemetrySyncPolicy.computeBackoffDelayMs(1, 2_000L, 120_000L) == 2_000L, "backoff step 1 -> 2s")
        check(TelemetrySyncPolicy.computeBackoffDelayMs(2, 2_000L, 120_000L) == 4_000L, "backoff step 2 -> 4s")
        check(TelemetrySyncPolicy.computeBackoffDelayMs(5, 2_000L, 120_000L) == 32_000L, "backoff step 5 -> 32s")
        check(TelemetrySyncPolicy.computeBackoffDelayMs(10, 2_000L, 120_000L) == 120_000L, "backoff caps cleanly at 2m")

        check(TelemetrySyncPolicy.computeTelemetryIntervalMs(isRecording = true, isScreenOn = false) == 60_000L, "telemetry 60s when recording")
        check(TelemetrySyncPolicy.computeTelemetryIntervalMs(isRecording = false, isScreenOn = true) == 180_000L, "telemetry 3m when screen on standby")
        check(TelemetrySyncPolicy.computeTelemetryIntervalMs(isRecording = false, isScreenOn = false) == 300_000L, "telemetry 5m when screen off standby")
        check(TelemetrySyncPolicy.computeTelemetryIntervalMs(isRecording = true, isScreenOn = false, batteryPct = 80, isCharging = true) == 30_000L, "telemetry 30s when recording on charger")
        check(TelemetrySyncPolicy.computeTelemetryIntervalMs(isRecording = true, isScreenOn = false, batteryPct = 35, isCharging = false) == 120_000L, "telemetry 2m when recording at 35% battery")
        check(TelemetrySyncPolicy.computeTelemetryIntervalMs(isRecording = true, isScreenOn = true, batteryPct = 15, isCharging = false) == 180_000L, "telemetry 3m when recording below 20% battery")
        check(TelemetrySyncPolicy.computeTelemetryIntervalMs(isRecording = false, isScreenOn = true, batteryPct = 15, isCharging = false) == 600_000L, "telemetry 10m standby below 20% battery")

        check(TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(2, batteryPct = 80, isCharging = true) == 2, "charging keeps configured 2s chunk")
        check(TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(2, batteryPct = 80, isCharging = false) == 5, "battery >=50% bumps 2s -> 5s")
        check(TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(2, batteryPct = 35, isCharging = false) == 10, "battery 20-49% bumps 2s -> 10s")
        check(TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(2, batteryPct = 19, isCharging = false) == 30, "battery <20% sets 30s chunk frequency")
        check(TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(10, batteryPct = 10, isCharging = false) == 30, "battery <20% upgrades 10s -> 30s")
        check(TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(45, batteryPct = 10, isCharging = false) == 45, "battery <20% preserves even slower 45s config")

        check(TelemetrySyncPolicy.shouldAutoEnableEco(19, isCharging = false, currentAutoEco = false), "auto-Eco enables below 20% on battery")
        check(TelemetrySyncPolicy.shouldAutoEnableEco(22, isCharging = false, currentAutoEco = true), "auto-Eco holds in 20-24% hysteresis band")
        check(!TelemetrySyncPolicy.shouldAutoEnableEco(25, isCharging = false, currentAutoEco = true), "auto-Eco clears at >=25%")
        check(!TelemetrySyncPolicy.shouldAutoEnableEco(10, isCharging = true, currentAutoEco = true), "auto-Eco clears immediately on charger")

        check(TelemetrySyncPolicy.computeCommandPollDelayMs(hasNetwork = false, isSocketConnected = false) == 300_000L, "command poll sleeps 5m when offline")
        check(TelemetrySyncPolicy.computeCommandPollDelayMs(hasNetwork = true, isSocketConnected = true) == 300_000L, "command poll 5m safety net when WS connected")
        check(TelemetrySyncPolicy.computeCommandPollDelayMs(hasNetwork = true, isSocketConnected = false) == 45_000L, "command poll 45s fallback when online without WS")

        println("Results: $passed PASSED, $failed FAILED")
        if (failed > 0) System.exit(1)
    }
}
