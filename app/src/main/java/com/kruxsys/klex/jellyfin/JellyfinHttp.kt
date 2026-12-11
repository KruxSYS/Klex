package com.kruxsys.klex.jellyfin

import android.content.Context
import android.os.Build
import android.util.Log
import com.kruxsys.klex.BuildConfig
import com.kruxsys.klex.PlexApi
import com.kruxsys.klex.PlexClientId
import com.kruxsys.klex.PlexHttp
import com.kruxsys.klex.link.LinkHttp
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Who Klex is to Jellyfin: the `Authorization` header's Client / Device / DeviceId / Version.
 * [deviceId] is the install's stable [PlexClientId] (a new sign-in from the same DeviceId replaces that
 * device's previous Jellyfin session, as Jellyfin's own clients do).
 */
data class JellyfinClient(val device: String, val deviceId: String, val version: String) {
    fun header(token: String? = null): String = JellyfinAuthHeader.build(device, deviceId, version, token)

    companion object {
        fun forDevice(context: Context) = JellyfinClient(
            device = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android TV",
            deviceId = PlexClientId.get(context),
            version = BuildConfig.VERSION_NAME
        )
    }
}

/**
 * Blocking JSON calls to a Jellyfin or Emby server ([MbDialect]) over the app's shared OkHttp client; callers use
 * Dispatchers.IO. The token only ever travels in the header; URLs are logged redacted.
 */
internal object JellyfinHttp {
    private const val TAG = "JellyfinHttp"
    private val JSON = "application/json".toMediaType()

    fun get(baseUrl: String, path: String, client: JellyfinClient, token: String?, dialect: MbDialect = MbDialect.JELLYFIN): Any? =
        call("GET", baseUrl, path, client, token, null, dialect)

    fun post(
        baseUrl: String,
        path: String,
        client: JellyfinClient,
        token: String?,
        body: JSONObject? = null,
        dialect: MbDialect = MbDialect.JELLYFIN
    ): Any? = call("POST", baseUrl, path, client, token, body, dialect)

    fun delete(baseUrl: String, path: String, client: JellyfinClient, token: String?, dialect: MbDialect = MbDialect.JELLYFIN): Any? =
        call("DELETE", baseUrl, path, client, token, null, dialect)

    /** The reply as a JSONObject / JSONArray / Boolean, or null when empty. Non-2xx → [PlexApi.HttpStatusException]. */
    fun call(
        method: String,
        baseUrl: String,
        path: String,
        client: JellyfinClient,
        token: String?,
        body: JSONObject?,
        dialect: MbDialect = MbDialect.JELLYFIN
    ): Any? {
        val url = dialect.url(baseUrl, path)
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
        dialect.headers(client, token).forEach { (name, value) -> builder.header(name, value) }
        val reqBody = when {
            body != null -> body.toString().toRequestBody(JSON)
            method == "POST" -> ByteArray(0).toRequestBody(JSON)
            else -> null
        }
        builder.method(method, reqBody)
        PlexHttp.client.newCall(builder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "$method ${LinkHttp.redactUrl(url)} -> HTTP ${resp.code}")
                throw PlexApi.HttpStatusException(resp.code, "${dialect.product} answered HTTP ${resp.code}")
            }
            val text = resp.body.string().trim()
            if (text.isEmpty()) return null
            return JSONTokener(text).nextValue()
        }
    }

    fun obj(reply: Any?): JSONObject = reply as? JSONObject ?: throw IllegalStateException("Unexpected reply from the server")
    fun arr(reply: Any?): JSONArray = reply as? JSONArray ?: (reply as? JSONObject)?.optJSONArray("Items") ?: JSONArray()
}
