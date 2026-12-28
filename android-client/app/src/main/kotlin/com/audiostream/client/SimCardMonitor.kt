package com.audiostream.client

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SimCardMonitor.kt — Tracks SIM card eject, insert, and swap events (dual-SIM aware).
 *
 * Key guarantees:
 *   - Saves every transition immediately to SharedPreferences before network send,
 *     so ejecting a mobile-data SIM still preserves the exact event & timestamp.
 *   - Deduplicates noisy Android broadcasts (UNKNOWN / NOT_READY / READY -> LOADED).
 *   - Compares current SIMs against the saved slot snapshot on boot/service start
 *     to catch swaps performed while the phone was powered off.
 *   - Uses real ICCID on Android 8-9 (API <= 28) when permitted; falls back to
 *     Subscription ID + carrier/MCC-MNC on Android 10+ where ICCID is OS-restricted.
 *   - Delivers over WebSocket (ACK-gated) with HTTP POST fallback when offline/retrying.
 */
class SimCardMonitor(
    private val context: Context,
    private val clientId: String,
    private val onLog: (String) -> Unit,
    private val onEventRecorded: (eventJson: JSONObject) -> Unit
) {

    companion object {
        private const val PREFS_NAME = "SimCardMonitorPrefs"
        private const val KEY_SLOT_SNAPSHOT = "last_slot_states"
        private const val KEY_PENDING_EVENTS = "pending_events"
        private const val KEY_HAS_BASELINE = "has_baseline"
        private const val KEY_LAST_LEGACY_STATE = "last_legacy_state"
        private const val MAX_PENDING_EVENTS = 200
        private const val ACK_TIMEOUT_MS = 30_000L

        private const val ACTION_SIM_STATE_CHANGED = "android.intent.action.SIM_STATE_CHANGED"
        private const val ACTION_SIM_CARD_STATE_CHANGED = "android.telephony.action.SIM_CARD_STATE_CHANGED"
        private const val EXTRA_SS = "ss"
        private const val EXTRA_SIM_STATE = "android.telephony.extra.SIM_STATE"
        private const val EXTRA_SLOT_INDEX = "android.telephony.extra.SLOT_INDEX"
        private const val EXTRA_PHONE = "phone"
        private const val EXTRA_SLOT = "slot"
    }

    private data class SimSlotSnapshot(
        val slotIndex: Int,
        val state: String, // PRESENT or ABSENT
        val subId: Int = -1,
        val iccid: String = "",
        val carrier: String = "",
        val mccMnc: String = "",
        val idSource: String = "NONE" // ICCID | SUB_ID | NONE
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("slot_index", slotIndex)
            put("state", state)
            put("sub_id", subId)
            put("serial", iccid)
            put("carrier", carrier)
            put("mcc_mnc", mccMnc)
            put("id_source", idSource)
        }

        fun identityKey(): String = when {
            iccid.isNotBlank() -> "ICCID:$iccid"
            subId >= 0 -> "SUB:$subId"
            mccMnc.isNotBlank() -> "MCC:$mccMnc:$carrier"
            else -> state
        }

        companion object {
            fun fromJson(obj: JSONObject): SimSlotSnapshot = SimSlotSnapshot(
                slotIndex = obj.optInt("slot_index", -1),
                state = obj.optString("state", "ABSENT"),
                subId = obj.optInt("sub_id", -1),
                iccid = obj.optString("serial", ""),
                carrier = obj.optString("carrier", ""),
                mccMnc = obj.optString("mcc_mnc", ""),
                idSource = obj.optString("id_source", "NONE")
            )
        }
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val stateLock = Any()
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private var debouncedCheck: ScheduledFuture<*>? = null
    private var simReceiver: BroadcastReceiver? = null
    private var subscriptionsChangedListener: SubscriptionManager.OnSubscriptionsChangedListener? = null
    private val isStarted = AtomicBoolean(false)
    private val isFlushing = AtomicBoolean(false)
    private val inFlightEventSentAt = mutableMapOf<String, Long>()

    private val utcFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    private val istFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'IST'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("Asia/Kolkata")
    }

    private val httpClient: OkHttpClient by lazy {
        HttpClientProvider.base.newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun start(isBootCheck: Boolean) {
        if (isStarted.getAndSet(true)) {
            // Still re-evaluate on boot signal if service was already alive
            if (isBootCheck) {
                executor.execute { evaluateCurrentSimState(isBootCheck = true, reason = "boot_flag") }
            }
            return
        }

        registerReceivers()
        registerSubscriptionsListener()

        executor.execute {
            evaluateCurrentSimState(isBootCheck = isBootCheck, reason = if (isBootCheck) "boot" else "startup")
        }
    }

    /** Call after runtime permissions may have been granted while the service is already running. */
    fun refreshPermissionsAndCheck() {
        if (!isStarted.get()) return
        if (hasReadPhoneState() && subscriptionsChangedListener == null) {
            registerSubscriptionsListener()
            executor.execute {
                evaluateCurrentSimState(isBootCheck = false, reason = "permission_granted")
            }
        }
    }

    fun stop() {
        if (!isStarted.getAndSet(false)) return
        debouncedCheck?.cancel(false)
        debouncedCheck = null

        try {
            simReceiver?.let { context.unregisterReceiver(it) }
        } catch (_: Exception) { }
        simReceiver = null

        try {
            val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            subscriptionsChangedListener?.let { sm?.removeOnSubscriptionsChangedListener(it) }
        } catch (_: Exception) { }
        subscriptionsChangedListener = null

        executor.shutdownNow()
    }

    fun hasReadPhoneState(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun registerReceivers() {
        val filter = IntentFilter().apply {
            addAction(ACTION_SIM_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                addAction(ACTION_SIM_CARD_STATE_CHANGED)
            }
        }
        simReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent == null) return
                when (intent.action) {
                    ACTION_SIM_STATE_CHANGED -> handleLegacySimStateBroadcast(intent)
                    ACTION_SIM_CARD_STATE_CHANGED -> handleCardStateBroadcast(intent)
                }
            }
        }
        try {
            // System telephony broadcasts come from outside the app, so RECEIVER_EXPORTED is required on API 33+
            ContextCompat.registerReceiver(context, simReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        } catch (e: Exception) {
            onLog("⚠️ SIM receiver registration failed: ${e.message}")
        }
    }

    private fun registerSubscriptionsListener() {
        if (!hasReadPhoneState()) return
        try {
            val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager ?: return
            val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
                override fun onSubscriptionsChanged() {
                    scheduleDebouncedEvaluation(delayMs = 1_000L, reason = "sub_changed")
                }
            }
            subscriptionsChangedListener = listener
            sm.addOnSubscriptionsChangedListener(listener)
        } catch (_: Exception) { }
    }

    private fun handleLegacySimStateBroadcast(intent: Intent) {
        val ss = intent.getStringExtra(EXTRA_SS)?.uppercase(Locale.US) ?: return
        val slotExtra = extractSlotIndex(intent)

        // Ignore transient states caused by airplane mode or modem boot
        if (ss == "UNKNOWN" || ss == "NOT_READY" || ss == "CARD_IO_ERROR" || ss == "CARD_RESTRICTED") {
            return
        }

        if (hasReadPhoneState()) {
            // Delay slightly on READY/LOADED so SubscriptionManager finishes loading carrier & subId
            val delayMs = if (ss == "READY" || ss == "LOADED") 900L else 350L
            scheduleDebouncedEvaluation(delayMs = delayMs, reason = "broadcast:$ss:slot=$slotExtra")
        } else {
            // Fallback when READ_PHONE_STATE is not granted: basic eject/insert from broadcast only
            handleBroadcastOnlyFallback(ss, slotExtra)
        }
    }

    private fun handleCardStateBroadcast(intent: Intent) {
        val simState = intent.getIntExtra(EXTRA_SIM_STATE, TelephonyManager.SIM_STATE_UNKNOWN)
        val slotExtra = extractSlotIndex(intent)
        val stateName = when (simState) {
            TelephonyManager.SIM_STATE_ABSENT -> "ABSENT"
            TelephonyManager.SIM_STATE_READY, 11 /* SIM_STATE_PRESENT */ -> "READY"
            else -> return
        }

        if (hasReadPhoneState()) {
            val delayMs = if (stateName == "READY") 900L else 350L
            scheduleDebouncedEvaluation(delayMs = delayMs, reason = "card_state:$stateName:slot=$slotExtra")
        } else {
            handleBroadcastOnlyFallback(stateName, slotExtra)
        }
    }

    private fun extractSlotIndex(intent: Intent): Int {
        val candidates = arrayOf(
            intent.getIntExtra(EXTRA_SLOT_INDEX, -1),
            intent.getIntExtra(EXTRA_SLOT, -1),
            intent.getIntExtra(EXTRA_PHONE, -1)
        )
        return candidates.firstOrNull { it >= 0 } ?: -1
    }

    private fun scheduleDebouncedEvaluation(delayMs: Long, reason: String) {
        synchronized(stateLock) {
            debouncedCheck?.cancel(false)
            debouncedCheck = executor.schedule({
                try {
                    evaluateCurrentSimState(isBootCheck = false, reason = reason)
                } catch (e: Exception) {
                    onLog("⚠️ SIM evaluation error: ${e.message}")
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun handleBroadcastOnlyFallback(ss: String, slotIndex: Int) {
        val normalized = when (ss) {
            "ABSENT" -> "ABSENT"
            "READY", "LOADED" -> "PRESENT"
            else -> return
        }
        synchronized(stateLock) {
            val prev = prefs.getString(KEY_LAST_LEGACY_STATE, "") ?: ""
            if (prev == normalized) return
            prefs.edit().putString(KEY_LAST_LEGACY_STATE, normalized).commit()

            // First time seeing state without permission: record silently as baseline
            if (prev.isEmpty()) return

            val eventType = if (normalized == "ABSENT") "EJECTED" else "INSERTED"
            recordEvent(
                eventType = eventType,
                simState = ss,
                slotIndex = slotIndex,
                serial = "",
                subId = -1,
                carrier = "",
                mccMnc = "",
                idSource = "NONE",
                detectedAtBoot = false
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun readCurrentSlotSnapshots(): Map<Int, SimSlotSnapshot> {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
        val slotCount = getSlotCount(tm)
        val result = linkedMapOf<Int, SimSlotSnapshot>()

        val activeList: List<SubscriptionInfo> = try {
            if (hasReadPhoneState()) sm?.activeSubscriptionInfoList.orEmpty() else emptyList()
        } catch (_: SecurityException) {
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }

        for (info in activeList) {
            val slot = if (info.simSlotIndex >= 0) info.simSlotIndex else 0
            val subId = info.subscriptionId
            val carrier = info.carrierName?.toString()?.trim()
                ?.ifBlank { info.displayName?.toString()?.trim().orEmpty() }
                .orEmpty()
            val mccMnc = buildMccMnc(info)
            val iccid = readSafeIccId(info, tm, slot)
            val idSource = when {
                iccid.isNotBlank() -> "ICCID"
                subId >= 0 -> "SUB_ID"
                else -> "NONE"
            }

            result[slot] = SimSlotSnapshot(
                slotIndex = slot,
                state = "PRESENT",
                subId = subId,
                iccid = iccid,
                carrier = carrier,
                mccMnc = mccMnc,
                idSource = idSource
            )
        }

        // Fill empty slots explicitly as ABSENT so ejections are tracked per slot
        for (slot in 0 until slotCount) {
            if (!result.containsKey(slot)) {
                val state = getSlotSimState(tm, slot)
                if (state == TelephonyManager.SIM_STATE_UNKNOWN || state == TelephonyManager.SIM_STATE_NOT_READY) {
                    // Transient state (e.g. airplane mode / boot) — skip overwriting known slot
                    continue
                }
                result[slot] = SimSlotSnapshot(
                    slotIndex = slot,
                    state = if (state == TelephonyManager.SIM_STATE_ABSENT) "ABSENT" else "PRESENT",
                    idSource = "NONE"
                )
            }
        }

        return result
    }

    private fun getSlotCount(tm: TelephonyManager?): Int {
        if (tm == null) return 1
        return try {
            val count = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                tm.activeModemCount
            } else {
                @Suppress("DEPRECATION")
                tm.phoneCount
            }
            count.coerceIn(1, 4)
        } catch (_: Exception) {
            1
        }
    }

    private fun getSlotSimState(tm: TelephonyManager?, slot: Int): Int {
        if (tm == null) return TelephonyManager.SIM_STATE_UNKNOWN
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                tm.getSimState(slot)
            } else {
                tm.simState
            }
        } catch (_: Exception) {
            TelephonyManager.SIM_STATE_UNKNOWN
        }
    }

    private fun buildMccMnc(info: SubscriptionInfo): String {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val mcc = info.mccString.orEmpty()
                val mnc = info.mncString.orEmpty()
                if (mcc.isNotBlank() || mnc.isNotBlank()) "$mcc$mnc" else ""
            } else {
                @Suppress("DEPRECATION")
                val mcc = info.mcc
                @Suppress("DEPRECATION")
                val mnc = info.mnc
                if (mcc > 0) String.format(Locale.US, "%d%02d", mcc, mnc) else ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    @SuppressLint("MissingPermission", "HardwareIds")
    private fun readSafeIccId(info: SubscriptionInfo, tm: TelephonyManager?, slot: Int): String {
        // Android 10+ (API 29+) restricts ICCID to system/carrier-privileged apps
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return ""
        }
        return try {
            @Suppress("DEPRECATION")
            val fromInfo = info.iccId?.trim().orEmpty()
            if (fromInfo.isNotBlank()) return fromInfo
            if (hasReadPhoneState() && slot == 0) {
                @Suppress("DEPRECATION")
                tm?.simSerialNumber?.trim().orEmpty()
            } else {
                ""
            }
        } catch (_: SecurityException) {
            ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun evaluateCurrentSimState(isBootCheck: Boolean, reason: String) {
        if (!hasReadPhoneState()) {
            // Without permission, establish initial legacy state cleanly
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            val cur = when (tm?.simState) {
                TelephonyManager.SIM_STATE_ABSENT -> "ABSENT"
                TelephonyManager.SIM_STATE_READY -> "PRESENT"
                else -> ""
            }
            if (cur.isNotEmpty() && prefs.getString(KEY_LAST_LEGACY_STATE, "").isNullOrEmpty()) {
                prefs.edit().putString(KEY_LAST_LEGACY_STATE, cur).commit()
            }
            return
        }

        val current = readCurrentSlotSnapshots()
        if (current.isEmpty()) return

        synchronized(stateLock) {
            val hasBaseline = prefs.getBoolean(KEY_HAS_BASELINE, false)
            val previous = loadSavedSnapshot()

            if (!hasBaseline) {
                saveSnapshot(current)
                prefs.edit().putBoolean(KEY_HAS_BASELINE, true).commit()
                onLog("📶 SIM baseline captured (${current.size} slot(s)) [$reason]")
                return
            }

            val merged = previous.toMutableMap()
            var changed = false

            for ((slot, curSnap) in current) {
                val prevSnap = previous[slot]
                if (prevSnap == null) {
                    merged[slot] = curSnap
                    changed = true
                    if (curSnap.state == "PRESENT") {
                        recordEvent(
                            eventType = if (isBootCheck) "INSERTED_WHILE_OFF" else "INSERTED",
                            simState = "READY",
                            slotIndex = slot,
                            serial = curSnap.iccid,
                            subId = curSnap.subId,
                            carrier = curSnap.carrier,
                            mccMnc = curSnap.mccMnc,
                            idSource = curSnap.idSource,
                            detectedAtBoot = isBootCheck
                        )
                    }
                    continue
                }

                // Detect real state transition
                if (prevSnap.state == "PRESENT" && curSnap.state == "ABSENT") {
                    recordEvent(
                        eventType = if (isBootCheck) "EJECTED_WHILE_OFF" else "EJECTED",
                        simState = "ABSENT",
                        slotIndex = slot,
                        serial = prevSnap.iccid,
                        subId = prevSnap.subId,
                        carrier = prevSnap.carrier,
                        mccMnc = prevSnap.mccMnc,
                        idSource = prevSnap.idSource,
                        detectedAtBoot = isBootCheck
                    )
                    merged[slot] = curSnap
                    changed = true
                } else if (prevSnap.state == "ABSENT" && curSnap.state == "PRESENT") {
                    recordEvent(
                        eventType = if (isBootCheck) "INSERTED_WHILE_OFF" else "INSERTED",
                        simState = "READY",
                        slotIndex = slot,
                        serial = curSnap.iccid,
                        subId = curSnap.subId,
                        carrier = curSnap.carrier,
                        mccMnc = curSnap.mccMnc,
                        idSource = curSnap.idSource,
                        detectedAtBoot = isBootCheck
                    )
                    merged[slot] = curSnap
                    changed = true
                } else if (prevSnap.state == "PRESENT" && curSnap.state == "PRESENT") {
                    val prevId = prevSnap.identityKey()
                    val curId = curSnap.identityKey()
                    val isDifferentCard = (prevSnap.iccid.isNotBlank() && curSnap.iccid.isNotBlank() && prevSnap.iccid != curSnap.iccid) ||
                        (prevSnap.subId >= 0 && curSnap.subId >= 0 && prevSnap.subId != curSnap.subId)
                    if (isDifferentCard) {
                        recordEvent(
                            eventType = if (isBootCheck) "REPLACED_WHILE_OFF" else "REPLACED",
                            simState = "READY",
                            slotIndex = slot,
                            serial = curSnap.iccid,
                            subId = curSnap.subId,
                            carrier = curSnap.carrier,
                            mccMnc = curSnap.mccMnc,
                            idSource = curSnap.idSource,
                            detectedAtBoot = isBootCheck
                        )
                        merged[slot] = curSnap
                        changed = true
                    } else if (prevId != curId || prevSnap.carrier != curSnap.carrier || prevSnap.mccMnc != curSnap.mccMnc) {
                        // Carrier metadata finished hydrating — update silently without duplicate event
                        merged[slot] = curSnap
                        changed = true
                    }
                }
            }

            if (changed) {
                saveSnapshot(merged)
            }
        }
    }

    private fun recordEvent(
        eventType: String,
        simState: String,
        slotIndex: Int,
        serial: String,
        subId: Int,
        carrier: String,
        mccMnc: String,
        idSource: String,
        detectedAtBoot: Boolean
    ) {
        val now = Date()
        val eventJson = JSONObject().apply {
            put("event_id", "sim_${UUID.randomUUID()}")
            put("client_id", clientId)
            put("event_type", eventType)
            put("slot_index", slotIndex)
            put("sim_state", simState)
            put("serial", serial)
            put("sub_id", subId)
            put("carrier", carrier)
            put("mcc_mnc", mccMnc)
            put("id_source", idSource)
            put("occurred_at", utcFormat.format(now))
            put("occurred_at_ist", istFormat.format(now))
            put("detected_at_boot", detectedAtBoot)
        }

        appendPendingEvent(eventJson)

        val slotLabel = if (slotIndex >= 0) "SIM ${slotIndex + 1}" else "SIM ?"
        val idLabel = when {
            serial.isNotBlank() -> "ICCID:$serial"
            subId >= 0 -> "SubID:$subId"
            else -> "ID:N/A"
        }
        val carrierLabel = if (carrier.isNotBlank()) " $carrier" else ""
        onLog("📶 SIM $eventType ($slotLabel$carrierLabel | $idLabel)")
        onEventRecorded(eventJson)
    }

    fun buildSnapshotJson(): JSONObject {
        val slotsArray = JSONArray()
        if (hasReadPhoneState()) {
            val map = synchronized(stateLock) {
                val saved = loadSavedSnapshot()
                if (saved.isNotEmpty()) saved else readCurrentSlotSnapshots()
            }
            map.toSortedMap().values.forEach { slotsArray.put(it.toJson()) }
        } else {
            val legacy = prefs.getString(KEY_LAST_LEGACY_STATE, "") ?: ""
            if (legacy.isNotEmpty()) {
                slotsArray.put(JSONObject().apply {
                    put("slot_index", 0)
                    put("state", legacy)
                    put("sub_id", -1)
                    put("serial", "")
                    put("carrier", "")
                    put("mcc_mnc", "")
                    put("id_source", "NONE")
                })
            }
        }
        return JSONObject().apply {
            put("type", "sim_snapshot")
            put("client_id", clientId)
            put("has_permission", hasReadPhoneState())
            put("slots", slotsArray)
            put("updated_at", utcFormat.format(Date()))
        }
    }

    private fun loadSavedSnapshot(): Map<Int, SimSlotSnapshot> {
        val raw = prefs.getString(KEY_SLOT_SNAPSHOT, "") ?: ""
        if (raw.isBlank()) return emptyMap()
        return try {
            val arr = JSONArray(raw)
            val map = linkedMapOf<Int, SimSlotSnapshot>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val snap = SimSlotSnapshot.fromJson(obj)
                if (snap.slotIndex >= 0) map[snap.slotIndex] = snap
            }
            map
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun saveSnapshot(map: Map<Int, SimSlotSnapshot>) {
        val arr = JSONArray()
        map.toSortedMap().values.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_SLOT_SNAPSHOT, arr.toString()).commit()
    }

    private fun loadPendingEvents(): MutableList<JSONObject> {
        val raw = prefs.getString(KEY_PENDING_EVENTS, "") ?: ""
        if (raw.isBlank()) return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<JSONObject>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i)
                if (obj != null) list.add(obj)
            }
            list
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    private fun savePendingEvents(list: List<JSONObject>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        prefs.edit().putString(KEY_PENDING_EVENTS, arr.toString()).commit()
    }

    private fun appendPendingEvent(eventJson: JSONObject) {
        val list = loadPendingEvents()
        list.add(eventJson)
        while (list.size > MAX_PENDING_EVENTS) {
            list.removeAt(0)
        }
        savePendingEvents(list)
    }

    fun onSocketEventAck(eventId: String) {
        if (eventId.isBlank()) return
        synchronized(stateLock) {
            inFlightEventSentAt.remove(eventId)
            val list = loadPendingEvents()
            val filtered = list.filter { it.optString("event_id") != eventId }
            if (filtered.size != list.size) {
                savePendingEvents(filtered)
            }
        }
    }

    fun clearInFlight() {
        synchronized(stateLock) {
            inFlightEventSentAt.clear()
        }
    }

    /**
     * Flush all queued offline SIM events over WebSocket (preferred) or HTTP fallback.
     * Events remain queued until confirmed by server ACK or HTTP 2xx.
     */
    fun flushPendingEvents(socketManager: DeviceSocketManager?, serverUrl: String) {
        if (!isFlushing.compareAndSet(false, true)) return
        try {
            val pending = synchronized(stateLock) { loadPendingEvents() }
            if (pending.isEmpty()) return

            val socketConnected = socketManager?.isConnected() == true
            if (socketConnected) {
                val nowMs = System.currentTimeMillis()
                for (ev in pending) {
                    val eventId = ev.optString("event_id")
                    val shouldSend = synchronized(stateLock) {
                        val lastSent = inFlightEventSentAt[eventId]
                        if (lastSent != null && (nowMs - lastSent) < ACK_TIMEOUT_MS) {
                            false
                        } else {
                            inFlightEventSentAt[eventId] = nowMs
                            true
                        }
                    }
                    if (!shouldSend) continue
                    val ok = socketManager!!.sendSimEvent(ev)
                    if (!ok) {
                        synchronized(stateLock) { inFlightEventSentAt.remove(eventId) }
                        break
                    }
                }
                return
            }

            if (serverUrl.isBlank()) return
            val endpoint = "${serverUrl.trimEnd('/')}/api/v1/broadcasts/sim-event"
            val jsonMedia = "application/json; charset=utf-8".toMediaType()
            for (ev in pending) {
                val eventId = ev.optString("event_id")
                try {
                    val req = Request.Builder()
                        .url(endpoint)
                        .post(ev.toString().toRequestBody(jsonMedia))
                        .build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            onSocketEventAck(eventId)
                        } else {
                            return
                        }
                    }
                } catch (_: Exception) {
                    return
                }
            }
        } finally {
            isFlushing.set(false)
        }
    }
}
