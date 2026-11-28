package com.findmycat.app

import okhttp3.CookieJar
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Blocking Hologram boundary. Construct, configure and send on the app's I/O queue.
 * The caller supplies a separate SecureStore file scoped to the cloud backend and account.
 * Never reuse the cloud-session file. No service cookie or cloud credential crosses this boundary.
 */
class RemoteCommands(private val store: SecureStore, private val allowLoopback: Boolean = false) {
    data class Config(val host: String = DEFAULT_HOST, val orgId: String, val apiKey: String) {
        override fun toString() = "RemoteCommands.Config(redacted)"
    }
    data class Configuration(val host: String, val orgId: String, val hasApiKey: Boolean, val message: String?)

    @Volatile private var saved: Config? = null
    @Volatile private var storageMessage: String? = null
    private val client = OkHttpClient.Builder()
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false).followSslRedirects(false)
        // A retry after a lost POST response could request the command twice.
        .retryOnConnectionFailure(false)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS).build()

    init {
        try {
            store.read()?.let {
                val json = objectJson(it)
                require(json.get("version") == 1)
                saved = validated(Config(strictString(json, "host"), strictString(json, "orgId"), strictString(json, "apiKey")))
            }
        } catch (_: Exception) {
            storageMessage = "Secure remote settings could not be read. Enter them again."
        }
    }

    fun configured(): Boolean = saved != null

    /** Safe for UI display. The API key is deliberately absent from the returned type. */
    fun configuration(): Configuration {
        val current = saved
        return Configuration(current?.host ?: DEFAULT_HOST, current?.orgId ?: "", current != null,
            storageMessage ?: if (current == null) "Remote commands are not configured." else null)
    }

    /**
     * Returns a saved-settings status. Throws a non-secret validation/storage error on failure.
     * A blank key retains the saved key only for the same Hologram host and organization.
     */
    @Synchronized fun configure(config: Config): String {
        val host = origin(config.host)?.toString() ?: throw IllegalArgumentException(ORIGIN_ERROR)
        val current = saved
        val input = if (config.apiKey.isEmpty() && current != null && current.host == host && current.orgId == config.orgId) {
            config.copy(host = host, apiKey = current.apiKey)
        } else config.copy(host = host)
        val next = validated(input)
        try {
            store.write(JSONObject().put("version", 1).put("host", next.host)
                .put("orgId", next.orgId).put("apiKey", next.apiKey).toString())
        } catch (_: Exception) {
            throw IllegalStateException("Secure remote settings could not be saved. Try again.")
        }
        saved = next
        storageMessage = null
        return "Remote settings saved."
    }

    /** Returns request status, never a claim of tracker delivery. Call on the serial I/O queue. */
    fun send(uniqueId: String, mode: String): String {
        if (mode != "ping" && mode != "lost") return "Choose Ping or Lost. No request was sent."
        if (uniqueId.isBlank() || uniqueId.length > 1024 || uniqueId.any { it.isISOControl() }) {
            return "The tracker needs a valid backend unique ID. No request was sent."
        }
        val config = saved ?: return configuration().message ?: "Remote commands are not configured."
        return try {
            val base = origin(config.host) ?: throw Failure(ORIGIN_ERROR)
            val url = base.newBuilder().encodedPath("/api/1/devices/")
                .addQueryParameter("name", uniqueId).addQueryParameter("orgid", config.orgId).build()
            val lookup = request(Request.Builder().url(url), config)
            val data = lookup.opt("data") as? JSONArray ?: throw Failure("The lookup returned invalid data.")
            if (data.length() == 0) throw Failure("No Hologram device matches this backend unique ID.")
            if (data.length() != 1) throw Failure("The lookup is ambiguous. No command was sent.")
            val device = data.opt(0) as? JSONObject ?: throw Failure("The lookup returned invalid data.")
            if (device.opt("name") != uniqueId) throw Failure("The lookup returned a different tracker identity.")
            val id = device.opt("id")
            if ((id !is Int && id !is Long) || (id as Number).toLong() <= 0) {
                throw Failure("The lookup returned an invalid device ID.")
            }
            val body = JSONObject().put("deviceids", JSONArray().put(id)).put("data", mode)
                .put("port", "12345").put("protocol", "UDP")
            request(Request.Builder().url(base.newBuilder().encodedPath("/api/1/devices/messages").build())
                .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())), config)
            "${if (mode == "ping") "Ping" else "Lost"} request accepted. Tracker receipt is not confirmed."
        } catch (error: Failure) {
            "Remote command failed: ${error.message}"
        } catch (_: IOException) {
            "Cannot reach Hologram. Request acceptance and tracker receipt are not confirmed."
        } catch (_: Exception) {
            "Hologram returned invalid data. Request acceptance and tracker receipt are not confirmed."
        }
    }

    private fun request(builder: Request.Builder, config: Config): JSONObject {
        val request = builder.header("Authorization", Credentials.basic("apikey", config.apiKey))
            .header("Accept", "application/json").build()
        client.newCall(request).execute().use { response ->
            if (response.code in 300..399) throw Failure("The service redirected the request. Check its origin.")
            if (!response.isSuccessful) throw Failure("Hologram returned HTTP ${response.code}. Check settings and try again.")
            val source = response.body?.source() ?: throw Failure("The service returned no result.")
            source.request(1_000_001)
            if (source.buffer.size > 1_000_000) throw Failure("The service response is too large.")
            val result = objectJson(source.buffer.readUtf8())
            if (result.opt("success") != true ||
                (!result.isNull("error") && result.opt("error") != "")) {
                // Service errors may echo credentials or other sensitive input. Do not display them.
                throw Failure("Hologram did not accept the request. Check settings and try again.")
            }
            return result
        }
    }

    private fun validated(config: Config): Config {
        val host = origin(config.host) ?: throw IllegalArgumentException(ORIGIN_ERROR)
        require(config.orgId.length in 1..20 && config.orgId.all { it in '0'..'9' } && config.orgId.any { it != '0' }) {
            "Enter a positive numeric Hologram organization ID."
        }
        require(config.apiKey.length in 1..4096 && config.apiKey.all { it.code in 33..126 }) {
            "Enter a Hologram API key without spaces or control characters."
        }
        return config.copy(host = host.toString())
    }

    private fun origin(value: String): HttpUrl? = try {
        val raw = value.trim()
        val uri = URI(raw)
        val parsed = raw.toHttpUrlOrNull()
        if (parsed == null || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
            uri.host.isNullOrBlank() || uri.rawPath !in listOf("", "/") ||
            parsed.username.isNotEmpty() || parsed.password.isNotEmpty() ||
            (parsed.scheme != "https" && !(allowLoopback && parsed.scheme == "http" &&
                parsed.host in setOf("127.0.0.1", "::1", "localhost")))) null
        else parsed
    } catch (_: Exception) { null }

    private fun objectJson(text: String): JSONObject {
        val parser = JSONTokener(text)
        val value = parser.nextValue() as? JSONObject ?: throw IllegalArgumentException("Invalid service object")
        require(parser.nextClean() == '\u0000')
        return value
    }
    private fun strictString(json: JSONObject, name: String) = json.get(name) as? String
        ?: throw IllegalArgumentException("Invalid settings")
    private class Failure(message: String) : Exception(message)

    companion object {
        const val DEFAULT_HOST = "https://dashboard.hologram.io"
        private const val ORIGIN_ERROR = "Enter an HTTPS origin without credentials, path, query or fragment."
    }
}
