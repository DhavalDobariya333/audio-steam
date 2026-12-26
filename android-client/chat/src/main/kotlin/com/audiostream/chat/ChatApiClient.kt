package com.audiostream.chat

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class ChatApiClient {
    companion object {
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
        val http: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    data class ApiResult<T>(val ok: Boolean, val data: T? = null, val error: String = "")

    data class PairResponse(val token: String, val clientId: String, val displayName: String)
    data class MessagesPage(
        val messages: List<ChatMessage>,
        val hasMore: Boolean,
        val peerOnline: Boolean,
        val peerLastSeenAt: String
    )

    suspend fun pairClient(baseUrl: String, name: String, inviteCode: String): ApiResult<PairResponse> =
        withContext(Dispatchers.IO) {
            val body = JSONObject().apply {
                put("name", name)
                put("invite_code", inviteCode)
            }
            execJson(postReq("$baseUrl/api/v1/chat/client/pair", "", body)) { json ->
                PairResponse(
                    token = json.getString("token"),
                    clientId = json.getString("client_id"),
                    displayName = json.optString("display_name", name)
                )
            }
        }

    suspend fun adminLogin(baseUrl: String, password: String): ApiResult<String> =
        withContext(Dispatchers.IO) {
            val body = JSONObject().apply { put("password", password) }
            execJson(postReq("$baseUrl/api/v1/chat/admin/login", "", body)) { json ->
                json.getString("token")
            }
        }

    suspend fun getConversations(baseUrl: String, token: String): ApiResult<List<ConversationSummary>> =
        withContext(Dispatchers.IO) {
            execJson(getReq("$baseUrl/api/v1/chat/conversations", token)) { json ->
                val arr = json.optJSONArray("conversations") ?: return@execJson emptyList()
                (0 until arr.length()).map { ConversationSummary.fromJson(arr.getJSONObject(it)) }
            }
        }

    suspend fun getMessages(
        baseUrl: String,
        token: String,
        clientId: String,
        limit: Int = 60,
        beforeId: Long = 0L
    ): ApiResult<MessagesPage> = withContext(Dispatchers.IO) {
        val cid = URLEncoder.encode(clientId, "UTF-8")
        val url = buildString {
            append("$baseUrl/api/v1/chat/messages?client_id=$cid&limit=$limit")
            if (beforeId > 0L) append("&before_id=$beforeId")
        }
        execJson(getReq(url, token)) { json ->
            val arr = json.optJSONArray("messages")
            val msgs = if (arr != null) (0 until arr.length()).map { ChatMessage.fromJson(arr.getJSONObject(it)) } else emptyList()
            MessagesPage(
                messages = msgs,
                hasMore = json.optBoolean("has_more", false),
                peerOnline = json.optBoolean("peer_online", false),
                peerLastSeenAt = json.optString("peer_last_seen_at", "")
            )
        }
    }

    suspend fun sendMessage(
        baseUrl: String,
        token: String,
        clientId: String,
        text: String,
        tempId: String = "",
        replyToId: String = ""
    ): ApiResult<ChatMessage> = withContext(Dispatchers.IO) {
        val body = JSONObject().apply {
            if (clientId.isNotBlank()) put("client_id", clientId)
            put("text", text)
            if (tempId.isNotBlank()) put("temp_id", tempId)
            if (replyToId.isNotBlank()) put("reply_to_id", replyToId)
        }
        execJson(postReq("$baseUrl/api/v1/chat/messages", token, body)) { json ->
            ChatMessage.fromJson(json.getJSONObject("message"))
        }
    }

    suspend fun markRead(baseUrl: String, token: String, clientId: String): ApiResult<Boolean> =
        withContext(Dispatchers.IO) {
            val body = JSONObject().apply { if (clientId.isNotBlank()) put("client_id", clientId) }
            execJson(postReq("$baseUrl/api/v1/chat/messages/read", token, body)) { true }
        }

    suspend fun editMessage(baseUrl: String, token: String, messageId: String, text: String): ApiResult<ChatMessage> =
        withContext(Dispatchers.IO) {
            val body = JSONObject().apply { put("text", text) }
            val req = Request.Builder()
                .url("$baseUrl/api/v1/chat/messages/${URLEncoder.encode(messageId, "UTF-8")}")
                .patch(body.toString().toRequestBody(JSON_TYPE))
                .header("Authorization", "Bearer $token")
                .build()
            execJson(req) { json -> ChatMessage.fromJson(json.getJSONObject("message")) }
        }

    suspend fun deleteMessage(baseUrl: String, token: String, messageId: String): ApiResult<Boolean> =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url("$baseUrl/api/v1/chat/messages/${URLEncoder.encode(messageId, "UTF-8")}")
                .delete()
                .header("Authorization", "Bearer $token")
                .build()
            execJson(req) { true }
        }

    suspend fun toggleReaction(baseUrl: String, token: String, messageId: String, emoji: String): ApiResult<ChatMessage> =
        withContext(Dispatchers.IO) {
            val body = JSONObject().apply { put("emoji", emoji) }
            val id = URLEncoder.encode(messageId, "UTF-8")
            execJson(postReq("$baseUrl/api/v1/chat/messages/$id/react", token, body)) { json ->
                ChatMessage.fromJson(json.getJSONObject("message"))
            }
        }

    suspend fun updateConversation(
        baseUrl: String,
        token: String,
        clientId: String,
        isPinned: Boolean? = null,
        isMuted: Boolean? = null,
        displayName: String? = null
    ): ApiResult<Boolean> = withContext(Dispatchers.IO) {
        val body = JSONObject().apply {
            if (isPinned != null) put("is_pinned", isPinned)
            if (isMuted != null) put("is_muted", isMuted)
            if (displayName != null) put("display_name", displayName)
        }
        val req = Request.Builder()
            .url("$baseUrl/api/v1/chat/conversations/${URLEncoder.encode(clientId, "UTF-8")}")
            .patch(body.toString().toRequestBody(JSON_TYPE))
            .header("Authorization", "Bearer $token")
            .build()
        execJson(req) { true }
    }

    suspend fun clearChat(baseUrl: String, token: String, clientId: String): ApiResult<Boolean> =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url("$baseUrl/api/v1/chat/conversations/${URLEncoder.encode(clientId, "UTF-8")}/messages")
                .delete()
                .header("Authorization", "Bearer $token")
                .build()
            execJson(req) { true }
        }

    suspend fun getInviteCode(baseUrl: String, token: String): ApiResult<String> =
        withContext(Dispatchers.IO) {
            execJson(getReq("$baseUrl/api/v1/chat/admin/invite-code", token)) { json ->
                json.optString("invite_code", "")
            }
        }

    suspend fun setInviteCode(baseUrl: String, token: String, newCode: String = ""): ApiResult<String> =
        withContext(Dispatchers.IO) {
            val body = JSONObject().apply { if (newCode.isNotBlank()) put("invite_code", newCode) }
            val req = Request.Builder()
                .url("$baseUrl/api/v1/chat/admin/invite-code")
                .put(body.toString().toRequestBody(JSON_TYPE))
                .header("Authorization", "Bearer $token")
                .build()
            execJson(req) { json -> json.optString("invite_code", "") }
        }

    suspend fun uploadCallRecording(
        baseUrl: String,
        token: String,
        callId: String,
        clientId: String,
        durationSec: Int,
        file: File
    ): ApiResult<Boolean> = withContext(Dispatchers.IO) {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("client_id", clientId)
            .addFormDataPart("duration_sec", durationSec.toString())
            .addFormDataPart(
                "audio",
                file.name,
                file.asRequestBody("audio/mp4".toMediaType())
            )
            .build()
        val req = Request.Builder()
            .url("$baseUrl/api/v1/chat/calls/${URLEncoder.encode(callId, "UTF-8")}/recording")
            .post(body)
            .header("Authorization", "Bearer $token")
            .build()
        execJson(req) { true }
    }

    suspend fun downloadCallRecording(
        baseUrl: String,
        token: String,
        callId: String,
        destFile: File
    ): ApiResult<File> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url("$baseUrl/api/v1/chat/calls/${URLEncoder.encode(callId, "UTF-8")}/recording?download=1")
                .get()
                .header("Authorization", "Bearer $token")
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext ApiResult(ok = false, error = "Download failed (${resp.code})")
                }
                val stream = resp.body?.byteStream()
                    ?: return@withContext ApiResult(ok = false, error = "Empty file")
                destFile.parentFile?.mkdirs()
                destFile.outputStream().use { out -> stream.copyTo(out) }
                ApiResult(ok = true, data = destFile)
            }
        } catch (e: Exception) {
            ApiResult(ok = false, error = e.message ?: "Download error")
        }
    }

    suspend fun deleteCallRecording(baseUrl: String, token: String, callId: String): ApiResult<Boolean> =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url("$baseUrl/api/v1/chat/calls/${URLEncoder.encode(callId, "UTF-8")}/recording")
                .delete()
                .header("Authorization", "Bearer $token")
                .build()
            execJson(req) { true }
        }

    private fun getReq(url: String, token: String): Request =
        Request.Builder()
            .url(url)
            .get()
            .apply { if (token.isNotBlank()) header("Authorization", "Bearer $token") }
            .build()

    private fun postReq(url: String, token: String, body: JSONObject): Request =
        Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(JSON_TYPE))
            .apply { if (token.isNotBlank()) header("Authorization", "Bearer $token") }
            .build()

    private fun <T> execJson(req: Request, parse: (JSONObject) -> T): ApiResult<T> {
        return try {
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val json = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
                if (resp.isSuccessful && json.optString("status", "ok") != "error") {
                    ApiResult(ok = true, data = parse(json))
                } else {
                    ApiResult(ok = false, error = json.optString("message", "Request failed (${resp.code})"))
                }
            }
        } catch (e: Exception) {
            ApiResult(ok = false, error = e.message ?: "Network error")
        }
    }
}
