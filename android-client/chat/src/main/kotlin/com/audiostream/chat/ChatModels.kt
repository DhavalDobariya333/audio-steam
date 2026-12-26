package com.audiostream.chat

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

data class ChatMessage(
    val id: Long = 0,
    val messageId: String = "",
    val clientId: String = "",
    val direction: String = "out", // "in" = from client, "out" = from admin
    val sender: String = "",
    val text: String = "",
    val createdAt: String = "",
    val replyToId: String = "",
    val replyPreview: String = "",
    val reactions: Map<String, String> = emptyMap(),
    val deliveredAt: String = "",
    val readAt: String = "",
    val editedAt: String = "",
    val deletedAt: String = "",
    val tempId: String = "",
    val localState: String = "", // "" = synced, "pending", "failed"
    val msgType: String = "text", // "text" | "call"
    val callId: String = "",
    val callStatus: String = "",
    val callDurationSec: Int = 0,
    val hasRecording: Boolean = false
) {
    val isDeleted: Boolean get() = deletedAt.isNotBlank()
    val isEdited: Boolean get() = editedAt.isNotBlank() && !isDeleted
    val isCall: Boolean get() = msgType == "call"

    fun isMine(isAdmin: Boolean): Boolean =
        if (isAdmin) direction == "out" else direction == "in"

    fun reactionSummary(): String {
        if (reactions.isEmpty()) return ""
        val counts = linkedMapOf<String, Int>()
        for (emoji in reactions.values) {
            if (emoji.isNotBlank()) counts[emoji] = (counts[emoji] ?: 0) + 1
        }
        return counts.entries.joinToString(" ") { (e, c) -> if (c > 1) "$e$c" else e }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("message_id", messageId)
        put("client_id", clientId)
        put("direction", direction)
        put("sender", sender)
        put("text", text)
        put("created_at", createdAt)
        put("reply_to_id", replyToId)
        put("reply_preview", replyPreview)
        put("delivered_at", deliveredAt)
        put("read_at", readAt)
        put("edited_at", editedAt)
        put("deleted_at", deletedAt)
        put("temp_id", tempId)
        put("local_state", localState)
        put("msg_type", msgType)
        if (msgType == "call") {
            put("call_meta", JSONObject().apply {
                put("call_id", callId)
                put("status", callStatus)
                put("duration_sec", callDurationSec)
                put("has_recording", hasRecording)
            })
        }
        val rx = JSONObject()
        for ((k, v) in reactions) rx.put(k, v)
        put("reactions", rx)
    }

    companion object {
        fun fromJson(obj: JSONObject): ChatMessage {
            val rxMap = mutableMapOf<String, String>()
            val rxObj = obj.optJSONObject("reactions")
            if (rxObj != null) {
                val keys = rxObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = rxObj.optString(k, "")
                    if (v.isNotBlank()) rxMap[k] = v
                }
            }
            val callMeta = obj.optJSONObject("call_meta")
            return ChatMessage(
                id = obj.optLong("id", 0L),
                messageId = obj.optString("message_id", ""),
                clientId = obj.optString("client_id", ""),
                direction = obj.optString("direction", "out"),
                sender = obj.optString("sender", ""),
                text = obj.optString("text", ""),
                createdAt = obj.optString("created_at", ""),
                replyToId = obj.optString("reply_to_id", ""),
                replyPreview = obj.optString("reply_preview", ""),
                reactions = rxMap,
                deliveredAt = obj.optString("delivered_at", ""),
                readAt = obj.optString("read_at", ""),
                editedAt = obj.optString("edited_at", ""),
                deletedAt = obj.optString("deleted_at", ""),
                tempId = obj.optString("temp_id", ""),
                localState = obj.optString("local_state", ""),
                msgType = obj.optString("msg_type", "text"),
                callId = callMeta?.optString("call_id", "").orEmpty(),
                callStatus = callMeta?.optString("status", "").orEmpty(),
                callDurationSec = callMeta?.optInt("duration_sec", 0) ?: 0,
                hasRecording = callMeta?.optBoolean("has_recording", false) ?: false
            )
        }
    }
}

data class ConversationSummary(
    val clientId: String,
    val displayName: String,
    val lastMessageId: String,
    val lastMessageText: String,
    val lastMessageDirection: String,
    val lastMessageAt: String,
    val lastMessageDeleted: Boolean,
    val unreadCount: Int,
    val isOnline: Boolean,
    val lastSeenAt: String,
    val isMuted: Boolean,
    val isPinned: Boolean
) {
    companion object {
        fun fromJson(obj: JSONObject): ConversationSummary = ConversationSummary(
            clientId = obj.optString("client_id", ""),
            displayName = obj.optString("display_name", obj.optString("client_id", "Client")),
            lastMessageId = obj.optString("last_message_id", ""),
            lastMessageText = obj.optString("last_message_text", ""),
            lastMessageDirection = obj.optString("last_message_direction", ""),
            lastMessageAt = obj.optString("last_message_at", ""),
            lastMessageDeleted = obj.optBoolean("last_message_deleted", false),
            unreadCount = obj.optInt("unread_count", 0),
            isOnline = obj.optBoolean("is_online", false),
            lastSeenAt = obj.optString("last_seen_at", ""),
            isMuted = obj.optBoolean("is_muted", false),
            isPinned = obj.optBoolean("is_pinned", false)
        )
    }
}

data class PendingOutboxItem(
    val tempId: String,
    val clientId: String,
    val text: String,
    val replyToId: String = "",
    val replyPreview: String = "",
    val createdAt: String = ""
)

object ChatTime {
    private val isoFormats = arrayOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
        "yyyy-MM-dd'T'HH:mm:ss'Z'"
    )

    fun parseMs(iso: String): Long {
        if (iso.isBlank()) return 0L
        for (pattern in isoFormats) {
            try {
                val fmt = SimpleDateFormat(pattern, Locale.US)
                fmt.timeZone = TimeZone.getTimeZone("UTC")
                val d = fmt.parse(iso)
                if (d != null) return d.time
            } catch (_: Exception) {}
        }
        return 0L
    }

    fun formatClock(iso: String): String {
        val ms = parseMs(iso)
        if (ms <= 0L) return ""
        return SimpleDateFormat("HH:mm", Locale.getDefault()).format(ms)
    }

    fun formatDayKey(iso: String): String {
        val ms = parseMs(iso)
        if (ms <= 0L) return ""
        return SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(ms)
    }

    fun formatDayHeader(iso: String): String {
        val ms = parseMs(iso)
        if (ms <= 0L) return "Today"
        val cal = Calendar.getInstance().apply { timeInMillis = ms }
        val today = Calendar.getInstance()
        val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        return when {
            sameDay(cal, today) -> "Today"
            sameDay(cal, yesterday) -> "Yesterday"
            else -> SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(ms)
        }
    }

    fun formatRelativeShort(iso: String): String {
        val ms = parseMs(iso)
        if (ms <= 0L) return ""
        val cal = Calendar.getInstance().apply { timeInMillis = ms }
        val today = Calendar.getInstance()
        val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        return when {
            sameDay(cal, today) -> SimpleDateFormat("HH:mm", Locale.getDefault()).format(ms)
            sameDay(cal, yesterday) -> "Yesterday"
            else -> SimpleDateFormat("d MMM", Locale.getDefault()).format(ms)
        }
    }

    fun formatLastSeen(iso: String): String {
        val ms = parseMs(iso)
        if (ms <= 0L) return "Offline"
        val diffMin = ((System.currentTimeMillis() - ms) / 60_000L).coerceAtLeast(0L)
        return when {
            diffMin < 1 -> "last seen just now"
            diffMin < 60 -> "last seen ${diffMin}m ago"
            diffMin < 24 * 60 -> "last seen ${formatClock(iso)}"
            else -> "last seen ${formatRelativeShort(iso)}"
        }
    }

    private fun sameDay(a: Calendar, b: Calendar): Boolean =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
            a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)

    fun nowIso(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(System.currentTimeMillis())
    }
}
