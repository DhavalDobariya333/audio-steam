package com.audiostream.monitor

import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import com.google.gson.Gson
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

class MonitorApiClient(private val gson: Gson = Gson()) {

    companion object {
        private const val TAG = "MonitorApiClient"
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())

    fun fetchActiveSessions(
        serverUrl: String,
        onSuccess: (List<SessionItem>) -> Unit,
        onError: (String) -> Unit
    ) {
        val base = serverUrl.trim().removeSuffix("/")
        val hiddenUrl = "$base/api/v1/listen/active?type=hidden"

        val request = Request.Builder()
            .url(hiddenUrl)
            .get()
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                mainHandler.post { onError(e.localizedMessage ?: "Network error fetching sessions") }
            }

            override fun onResponse(call: Call, response: Response) {
                val body = response.body?.string()
                if (!response.isSuccessful || body.isNullOrBlank()) {
                    // Fallback to all active
                    fetchFallbackActiveSessions(base, onSuccess, onError)
                    return
                }

                try {
                    val parsed = gson.fromJson(body, ActiveSessionsResponse::class.java)
                    val sessions = parsed.sessions ?: emptyList()
                    if (sessions.isEmpty()) {
                        fetchFallbackActiveSessions(base, onSuccess, onError)
                    } else {
                        mainHandler.post { onSuccess(sessions) }
                    }
                } catch (e: Exception) {
                    mainHandler.post { onError("Failed parsing session data: ${e.message}") }
                }
            }
        })
    }

    private fun fetchFallbackActiveSessions(
        base: String,
        onSuccess: (List<SessionItem>) -> Unit,
        onError: (String) -> Unit
    ) {
        val allUrl = "$base/api/v1/listen/active"
        val req = Request.Builder().url(allUrl).get().build()
        client.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                mainHandler.post { onError(e.localizedMessage ?: "Network error") }
            }

            override fun onResponse(call: Call, response: Response) {
                val body = response.body?.string()
                if (!response.isSuccessful || body.isNullOrBlank()) {
                    mainHandler.post { onSuccess(emptyList()) }
                    return
                }
                try {
                    val parsed = gson.fromJson(body, ActiveSessionsResponse::class.java)
                    mainHandler.post { onSuccess(parsed.sessions ?: emptyList()) }
                } catch (e: Exception) {
                    mainHandler.post { onSuccess(emptyList()) }
                }
            }
        })
    }

    fun fetchArchiveFiles(
        serverUrl: String,
        sessionId: String,
        onSuccess: (List<ArchiveFileItem>) -> Unit,
        onError: (String) -> Unit
    ) {
        val base = serverUrl.trim().removeSuffix("/")
        val encoded = android.net.Uri.encode(sessionId)
        fetchArchiveListFromUrl("$base/c-ctrl-9842/sessions/$encoded/telemetry-files", onSuccess, onError)
    }

    fun fetchDeviceArchiveFiles(
        serverUrl: String,
        clientId: String,
        onSuccess: (List<ArchiveFileItem>) -> Unit,
        onError: (String) -> Unit
    ) {
        val base = serverUrl.trim().removeSuffix("/")
        val encoded = android.net.Uri.encode(clientId)
        fetchArchiveListFromUrl("$base/c-ctrl-9842/devices/$encoded/telemetry-files", onSuccess, onError)
    }

    private fun fetchArchiveListFromUrl(
        url: String,
        onSuccess: (List<ArchiveFileItem>) -> Unit,
        onError: (String) -> Unit
    ) {
        val auth = "admin@789:stealth#9842"
        val basicAuth = "Basic " + Base64.encodeToString(auth.toByteArray(), Base64.NO_WRAP)

        val request = Request.Builder()
            .url(url)
            .header("Authorization", basicAuth)
            .get()
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                mainHandler.post { onError(e.localizedMessage ?: "Network error") }
            }

            override fun onResponse(call: Call, response: Response) {
                val body = response.body?.string()
                if (!response.isSuccessful || body.isNullOrBlank()) {
                    mainHandler.post { onError("Server returned ${response.code}") }
                    return
                }

                try {
                    val parsed = gson.fromJson(body, ArchiveFilesResponse::class.java)
                    mainHandler.post { onSuccess(parsed.files ?: emptyList()) }
                } catch (e: Exception) {
                    mainHandler.post { onError("Parsing error: ${e.message}") }
                }
            }
        })
    }

    fun downloadArchiveFile(
        serverUrl: String,
        sessionId: String,
        fileName: String,
        targetFile: File,
        onSuccess: (File) -> Unit,
        onError: (String) -> Unit
    ) {
        val base = serverUrl.trim().removeSuffix("/")
        val url = "$base/c-ctrl-9842/sessions/${android.net.Uri.encode(sessionId)}/telemetry-files/${android.net.Uri.encode(fileName)}"
        downloadArchiveFromUrl(url, targetFile, onSuccess, onError)
    }

    fun downloadDeviceArchiveFile(
        serverUrl: String,
        clientId: String,
        fileName: String,
        targetFile: File,
        onSuccess: (File) -> Unit,
        onError: (String) -> Unit
    ) {
        val base = serverUrl.trim().removeSuffix("/")
        val url = "$base/c-ctrl-9842/devices/${android.net.Uri.encode(clientId)}/telemetry-files/${android.net.Uri.encode(fileName)}"
        downloadArchiveFromUrl(url, targetFile, onSuccess, onError)
    }

    private fun downloadArchiveFromUrl(
        url: String,
        targetFile: File,
        onSuccess: (File) -> Unit,
        onError: (String) -> Unit
    ) {
        val auth = "admin@789:stealth#9842"
        val basicAuth = "Basic " + Base64.encodeToString(auth.toByteArray(), Base64.NO_WRAP)

        val request = Request.Builder()
            .url(url)
            .header("Authorization", basicAuth)
            .get()
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                mainHandler.post { onError(e.localizedMessage ?: "Download failed") }
            }

            override fun onResponse(call: Call, response: Response) {
                if (!response.isSuccessful) {
                    mainHandler.post { onError("Download returned HTTP ${response.code}") }
                    return
                }

                try {
                    response.body?.byteStream()?.use { input ->
                        FileOutputStream(targetFile).use { output ->
                            input.copyTo(output)
                        }
                    }
                    mainHandler.post { onSuccess(targetFile) }
                } catch (e: Exception) {
                    mainHandler.post { onError("File save error: ${e.message}") }
                }
            }
        })
    }

    fun fetchDevices(
        serverUrl: String,
        onSuccess: (List<DeviceStatusItem>) -> Unit,
        onError: (String) -> Unit
    ) {
        val base = serverUrl.trim().removeSuffix("/")
        val req = Request.Builder().url("$base/api/v1/dashboard/devices").get().build()
        client.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                mainHandler.post { onError(e.localizedMessage ?: "Network error") }
            }
            override fun onResponse(call: Call, response: Response) {
                val body = response.body?.string()
                if (!response.isSuccessful || body.isNullOrBlank()) {
                    mainHandler.post { onError("HTTP ${response.code}") }
                    return
                }
                try {
                    val parsed = gson.fromJson(body, DevicesListResponse::class.java)
                    mainHandler.post { onSuccess(parsed.devices ?: emptyList()) }
                } catch (e: Exception) {
                    mainHandler.post { onError("Parse error: ${e.message}") }
                }
            }
        })
    }

    fun fetchDeviceConfig(
        serverUrl: String,
        clientId: String,
        onSuccess: (DeviceConfigItem?) -> Unit,
        onError: (String) -> Unit
    ) {
        val base = serverUrl.trim().removeSuffix("/")
        val encoded = android.net.Uri.encode(clientId)
        val req = Request.Builder().url("$base/api/v1/broadcasts/config?client_id=$encoded").get().build()
        client.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                mainHandler.post { onError(e.localizedMessage ?: "Network error") }
            }
            override fun onResponse(call: Call, response: Response) {
                val body = response.body?.string()
                if (!response.isSuccessful || body.isNullOrBlank()) {
                    mainHandler.post { onError("HTTP ${response.code}") }
                    return
                }
                try {
                    val parsed = gson.fromJson(body, DeviceConfigResponse::class.java)
                    mainHandler.post { onSuccess(parsed.config) }
                } catch (e: Exception) {
                    mainHandler.post { onError("Parse error: ${e.message}") }
                }
            }
        })
    }

    fun postRemoteAction(
        serverUrl: String,
        path: String,
        payload: JSONObject,
        onSuccess: (RemoteActionResponse) -> Unit,
        onError: (String) -> Unit
    ) {
        val base = serverUrl.trim().removeSuffix("/")
        val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val req = Request.Builder().url("$base$path").post(body).build()
        client.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                mainHandler.post { onError(e.localizedMessage ?: "Network error") }
            }
            override fun onResponse(call: Call, response: Response) {
                val respStr = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    mainHandler.post { onError("HTTP ${response.code}: $respStr") }
                    return
                }
                try {
                    val parsed = gson.fromJson(respStr, RemoteActionResponse::class.java) ?: RemoteActionResponse(status = "success")
                    mainHandler.post { onSuccess(parsed) }
                } catch (e: Exception) {
                    mainHandler.post { onSuccess(RemoteActionResponse(status = "success")) }
                }
            }
        })
    }
}
