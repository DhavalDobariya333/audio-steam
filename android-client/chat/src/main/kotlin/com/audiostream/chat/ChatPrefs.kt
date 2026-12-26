package com.audiostream.chat

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

object ChatPrefs {
    private const val PREF_NAME = "quickchat_prefs"
    private const val KEY_SERVER_URL = "server_url"
    private const val KEY_TOKEN = "auth_token"
    private const val KEY_CLIENT_ID = "client_id"
    private const val KEY_DISPLAY_NAME = "display_name"
    private const val KEY_PIN_HASH = "pin_hash"
    private const val KEY_QUICK_REPLIES = "quick_replies"
    private const val KEY_OUTBOX = "outbox_queue"
    private const val KEY_CACHE_PREFIX = "msg_cache_"
    private const val MAX_CACHED_MESSAGES = 120

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun getServerUrl(context: Context): String {
        val raw = prefs(context).getString(KEY_SERVER_URL, BuildConfig.DEFAULT_SERVER_URL)
            ?.trim()
            .orEmpty()
            .ifBlank { BuildConfig.DEFAULT_SERVER_URL }
        return raw.trimEnd('/')
    }

    fun setServerUrl(context: Context, url: String) {
        val clean = url.trim().trimEnd('/').ifBlank { BuildConfig.DEFAULT_SERVER_URL }
        prefs(context).edit().putString(KEY_SERVER_URL, clean).apply()
    }

    fun getToken(context: Context): String = prefs(context).getString(KEY_TOKEN, "") ?: ""
    fun getClientId(context: Context): String = prefs(context).getString(KEY_CLIENT_ID, "") ?: ""
    fun getDisplayName(context: Context): String = prefs(context).getString(KEY_DISPLAY_NAME, "") ?: ""

    fun isLoggedIn(context: Context): Boolean = getToken(context).isNotBlank()

    fun saveSession(context: Context, token: String, clientId: String, displayName: String) {
        prefs(context).edit()
            .putString(KEY_TOKEN, token)
            .putString(KEY_CLIENT_ID, clientId)
            .putString(KEY_DISPLAY_NAME, displayName)
            .apply()
    }

    fun clearSession(context: Context) {
        prefs(context).edit()
            .remove(KEY_TOKEN)
            .remove(KEY_CLIENT_ID)
            .remove(KEY_DISPLAY_NAME)
            .remove(KEY_OUTBOX)
            .apply()
    }

    // ── Optional 4-digit PIN Lock ──
    fun hasPin(context: Context): Boolean = !prefs(context).getString(KEY_PIN_HASH, "").isNullOrBlank()

    fun setPin(context: Context, pin: String) {
        val edit = prefs(context).edit()
        if (pin.isBlank()) edit.remove(KEY_PIN_HASH)
        else edit.putString(KEY_PIN_HASH, hashPin(pin))
        edit.apply()
    }

    fun verifyPin(context: Context, pin: String): Boolean {
        val stored = prefs(context).getString(KEY_PIN_HASH, "") ?: ""
        return stored.isNotBlank() && stored == hashPin(pin)
    }

    private fun hashPin(pin: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest("quickchat:$pin".toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    // ── Admin Quick Replies ──
    fun getQuickReplies(context: Context): List<String> {
        val raw = prefs(context).getString(KEY_QUICK_REPLIES, null)
        if (raw.isNullOrBlank()) {
            return listOf("On it!", "Got it, thanks 👍", "Call me when free", "Done ✅", "One moment please")
        }
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun setQuickReplies(context: Context, replies: List<String>) {
        val arr = JSONArray()
        replies.map { it.trim() }.filter { it.isNotBlank() }.forEach { arr.put(it) }
        prefs(context).edit().putString(KEY_QUICK_REPLIES, arr.toString()).apply()
    }

    // ── Message Cache (instant open offline) ──
    fun getCachedMessages(context: Context, clientId: String): List<ChatMessage> {
        val raw = prefs(context).getString(KEY_CACHE_PREFIX + clientId, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { ChatMessage.fromJson(arr.getJSONObject(it)) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveCachedMessages(context: Context, clientId: String, messages: List<ChatMessage>) {
        val trimmed = if (messages.size > MAX_CACHED_MESSAGES) messages.takeLast(MAX_CACHED_MESSAGES) else messages
        val arr = JSONArray()
        trimmed.forEach { arr.put(it.toJson()) }
        prefs(context).edit().putString(KEY_CACHE_PREFIX + clientId, arr.toString()).apply()
    }

    fun clearCachedMessages(context: Context, clientId: String) {
        prefs(context).edit().remove(KEY_CACHE_PREFIX + clientId).apply()
    }

    // ── Offline Outbox Queue ──
    @Synchronized
    fun getOutbox(context: Context): List<PendingOutboxItem> {
        val raw = prefs(context).getString(KEY_OUTBOX, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                PendingOutboxItem(
                    tempId = o.optString("temp_id"),
                    clientId = o.optString("client_id"),
                    text = o.optString("text"),
                    replyToId = o.optString("reply_to_id"),
                    replyPreview = o.optString("reply_preview"),
                    createdAt = o.optString("created_at")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun enqueueOutbox(context: Context, item: PendingOutboxItem) {
        val current = getOutbox(context).filterNot { it.tempId == item.tempId }.toMutableList()
        current.add(item)
        saveOutbox(context, current)
    }

    @Synchronized
    fun removeOutbox(context: Context, tempId: String) {
        if (tempId.isBlank()) return
        val current = getOutbox(context).filterNot { it.tempId == tempId }
        saveOutbox(context, current)
    }

    private fun saveOutbox(context: Context, items: List<PendingOutboxItem>) {
        val arr = JSONArray()
        for (item in items) {
            arr.put(JSONObject().apply {
                put("temp_id", item.tempId)
                put("client_id", item.clientId)
                put("text", item.text)
                put("reply_to_id", item.replyToId)
                put("reply_preview", item.replyPreview)
                put("created_at", item.createdAt)
            })
        }
        prefs(context).edit().putString(KEY_OUTBOX, arr.toString()).apply()
    }
}
