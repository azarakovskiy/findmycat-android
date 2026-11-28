package com.findmycat.app

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

sealed class SessionState {
    data class Setup(val message: String? = null) : SessionState()
    data class Login(val endpoint: String, val email: String, val message: String? = null) : SessionState()
    data class Home(val accountId: Long, val devices: List<Device>, val positions: List<Position>) : SessionState()
}

data class Device(val id: Long, val name: String, val uniqueId: String, val emoji: String?,
                  val status: String?, val lastUpdate: String?)
data class Position(val id: Long, val deviceId: Long, val latitude: Double?, val longitude: Double?,
                    val valid: Boolean, val fixTime: String?, val batteryLevel: Double?)

/** Blocking public session/data boundary. Call it on the application's serial I/O executor. */
class CloudSession(private val store: SecureStore, private val allowLoopback: Boolean = false) {
    private var origin: HttpUrl? = null
    private var email = ""
    private var accountId: Long? = null
    private val cookies = mutableListOf<Cookie>()
    var state: SessionState = SessionState.Setup()
        private set
    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .cookieJar(object : CookieJar {
            override fun loadForRequest(url: HttpUrl): List<Cookie> =
                if (sameOrigin(url)) cookies.filter { it.matches(url) && it.expiresAt > System.currentTimeMillis() }
                else emptyList()
            override fun saveFromResponse(url: HttpUrl, incoming: List<Cookie>) {
                if (!sameOrigin(url)) return
                for (cookie in incoming) {
                    cookies.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
                    if (cookie.matches(url) && cookie.expiresAt > System.currentTimeMillis()) cookies.add(cookie)
                }
            }
        }).build()

    fun configure(value: String): SessionState {
        val parsed = endpoint(value)
        if (parsed == null) return update(SessionState.Setup("Enter an HTTPS origin without a path, credentials, query or fragment."))
        if (origin != parsed) { cookies.clear(); accountId = null; email = "" }
        origin = parsed
        return try { persist(); update(loginState()) }
        catch (_: Exception) { storageFailure() }
    }

    fun restore(): SessionState {
        origin = null; email = ""; accountId = null; cookies.clear()
        try {
            val saved = store.read() ?: return update(SessionState.Setup())
            val json = JSONObject(saved)
            require(json.getInt("version") == 1)
            origin = endpoint(json.getString("origin")) ?: throw JSONException("origin")
            email = json.getString("email")
            accountId = if (json.isNull("accountId")) null else positiveId(json, "accountId")
            cookies.clear()
            val storedCookies = json.getJSONArray("cookies")
            for (i in 0 until storedCookies.length()) {
                val entry = storedCookies.getJSONObject(i)
                val parsed = Cookie.parse(origin!!, entry.getString("value")) ?: throw JSONException("cookie")
                if (parsed.expiresAt > System.currentTimeMillis() && entry.getLong("expiresAt") > System.currentTimeMillis()) cookies.add(parsed)
            }
        } catch (_: Exception) { return storageFailure() }
        if (accountId == null || cookies.isEmpty()) return update(loginState())
        return authenticateAndLoad()
    }

    fun login(inputEmail: String, password: String): SessionState {
        if (origin == null) return update(SessionState.Setup())
        email = inputEmail.trim()
        // A new sign-in must not send a previous account's cookies.
        cookies.clear()
        accountId = null
        return try {
            persist()
            if (email.isBlank() || password.isEmpty()) return update(loginState("Enter your email and password."))
            val form = FormBody.Builder().add("email", email).add("password", password).build()
            val user = JSONObject(request("/api/session", form))
            accountId = positiveId(user, "id")
            if (cookies.isEmpty()) throw SessionFailure("The service did not return a session cookie. Check its configuration.")
            persist()
            bootstrap()
        } catch (error: Exception) { failed(error) }
    }

    fun refresh(): SessionState = when {
        origin == null -> update(SessionState.Setup())
        accountId == null -> update(loginState())
        else -> authenticateAndLoad()
    }

    private fun authenticateAndLoad(): SessionState = try {
        val user = JSONObject(request("/api/session"))
        if (positiveId(user, "id") != accountId) {
            throw SessionExpired("The saved account changed. Sign in again.")
        }
        if (cookies.none { it.expiresAt > System.currentTimeMillis() }) {
            throw SessionExpired("Your session expired. Sign in again.")
        }
        persist()
        bootstrap()
    } catch (error: Exception) { failed(error) }

    private fun bootstrap(): SessionState {
        val devicesJson = JSONArray(request("/api/devices"))
        val devices = (0 until devicesJson.length()).map { index ->
            val item = devicesJson.getJSONObject(index)
            val uniqueId = item.get("uniqueId")
            if (uniqueId !is String) throw JSONException("uniqueId")
            Device(positiveId(item, "id"), item.getString("name"), uniqueId,
                item.optJSONObject("attributes")?.text("emoji"), item.text("status"), item.text("lastUpdate"))
        }
        val positionsJson = JSONArray(request("/api/positions"))
        val positions = (0 until positionsJson.length()).map { index ->
            val item = positionsJson.getJSONObject(index)
            Position(positiveId(item, "id"), positiveId(item, "deviceId"), item.number("latitude"),
                item.number("longitude"), item.optBoolean("valid", false), item.text("fixTime"),
                item.optJSONObject("attributes")?.number("batteryLevel"))
        }
        persist()
        return update(SessionState.Home(accountId!!, devices.distinctBy { it.id }, positions.distinctBy { it.deviceId }))
    }

    private fun request(path: String, body: FormBody? = null): String {
        val url = origin!!.resolve(path)!!
        val request = Request.Builder().url(url).header("Accept", "application/json").apply {
            if (body != null) post(body)
        }.build()
        return client.newCall(request).execute().use { response ->
            if (response.code == 401 || response.code == 403) throw SessionExpired(
                if (body != null) "Sign-in failed. Check your email and password." else "Your session expired. Sign in again.")
            if (response.code in 300..399) throw SessionFailure("The service redirected this request. Check the cloud endpoint.")
            if (!response.isSuccessful) throw SessionFailure("The service is unavailable (HTTP ${response.code}). Retry later.")
            val source = response.body?.source() ?: throw JSONException("empty")
            if (source.request(2_000_001)) throw JSONException("oversize")
            source.readUtf8()
        }
    }

    private fun failed(error: Exception): SessionState {
        val message = when (error) {
            is SessionExpired -> {
                cookies.clear(); accountId = null
                error.message!!
            }
            is SessionFailure -> error.message!!
            is IOException -> "Cannot reach the cloud service. Check your connection and retry."
            is JSONException, is IllegalArgumentException -> {
                cookies.clear(); accountId = null
                "The service returned invalid data. Check the endpoint and sign in again."
            }
            else -> return storageFailure()
        }
        return try { persist(); update(loginState(message)) } catch (_: Exception) { storageFailure() }
    }

    private fun persist() {
        val entries = JSONArray()
        cookies.forEach { entries.put(JSONObject().put("value", it.toString()).put("expiresAt", it.expiresAt)) }
        store.write(JSONObject().put("version", 1).put("origin", origin.toString()).put("email", email)
            .put("accountId", accountId ?: JSONObject.NULL).put("cookies", entries).toString())
    }

    private fun storageFailure(): SessionState {
        cookies.clear(); accountId = null; origin = null; email = ""
        return update(SessionState.Setup("Secure storage is unavailable or damaged. Set up your endpoint again. If this continues, check device security or reset app storage."))
    }
    private fun loginState(message: String? = null) = SessionState.Login(origin.toString(), email, message)
    private fun update(next: SessionState): SessionState { state = next; return next }
    private fun sameOrigin(url: HttpUrl) = origin?.let { it.scheme == url.scheme && it.host == url.host && it.port == url.port } == true
    private fun endpoint(value: String): HttpUrl? {
        val url = value.trim().toHttpUrlOrNull() ?: return null
        val local = allowLoopback && url.scheme == "http" && url.host in setOf("127.0.0.1", "localhost", "::1")
        if (url.scheme != "https" && !local) return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null ||
            url.query != null || url.encodedPath != "/" || value.substringAfter("://", "").substringBefore('/').contains('@')) return null
        return url
    }
}

private open class SessionFailure(message: String) : Exception(message)
private class SessionExpired(message: String) : SessionFailure(message)
private fun positiveId(json: JSONObject, field: String): Long {
    val value = json.get(field)
    if (value !is Number || value.toLong() <= 0 || value.toDouble() != value.toLong().toDouble()) throw JSONException(field)
    return value.toLong()
}
private fun JSONObject.text(name: String): String? = if (opt(name) is String) getString(name) else null
private fun JSONObject.number(name: String): Double? = (opt(name) as? Number)?.toDouble()?.takeIf { it.isFinite() }
