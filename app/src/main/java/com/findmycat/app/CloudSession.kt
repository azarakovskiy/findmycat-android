package com.findmycat.app

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture

sealed class SessionState {
    data class Setup(val message: String? = null) : SessionState()
    data class Login(val endpoint: String, val email: String, val message: String? = null) : SessionState()
    data class Home(val accountId: Long, val devices: List<Device>, val positions: List<Position>,
                    val connection: CloudConnection = CloudConnection.STALE, val message: String? = null) : SessionState()
}

enum class CloudConnection { CONNECTING, LIVE, STALE, ERROR }

data class Device(val id: Long, val name: String, val uniqueId: String, val emoji: String?,
                  val status: String?, val lastUpdate: String?)
data class Position(val id: Long, val deviceId: Long, val latitude: Double?, val longitude: Double?,
                    val valid: Boolean, val fixTime: String?, val batteryLevel: Double?)

/** Blocking public session/data boundary. Call it on the application's serial I/O executor. */
class CloudSession(private val store: SecureStore, private val allowLoopback: Boolean = false) {
    @Volatile private var origin: HttpUrl? = null
    private var email = ""
    private var accountId: Long? = null
    private val cookies = mutableListOf<Cookie>()
    @Volatile var state: SessionState = SessionState.Setup()
        private set
    /** True only after the latest mutation returned HTTP 2xx, even if its reload failed. */
    @Volatile var mutationAccepted: Boolean = false
        private set
    private val liveLock = Any()
    private var generation = 0L
    private var socket: WebSocket? = null
    private var retry: ScheduledFuture<*>? = null
    private var liveCall: okhttp3.Call? = null
    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .cookieJar(object : CookieJar {
            override fun loadForRequest(url: HttpUrl): List<Cookie> =
                if (sameOrigin(url)) synchronized(cookies) { cookies.filter { it.matches(url) && it.expiresAt > System.currentTimeMillis() } }
                else emptyList()
            override fun saveFromResponse(url: HttpUrl, incoming: List<Cookie>) {
                if (!sameOrigin(url)) return
                synchronized(cookies) { for (cookie in incoming) {
                    cookies.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
                    if (cookie.matches(url) && cookie.expiresAt > System.currentTimeMillis()) cookies.add(cookie)
                } }
            }
        }).build()
    // Socket handshakes use a snapshot. An obsolete handshake cannot replace a new session's cookies.
    private val socketClient = client.newBuilder().cookieJar(CookieJar.NO_COOKIES)
        .pingInterval(30, TimeUnit.SECONDS).build()

    fun configure(value: String): SessionState {
        stopLive()
        val parsed = endpoint(value)
        if (parsed == null) return update(SessionState.Setup("Enter an HTTPS origin without a path, credentials, query or fragment."))
        if (origin != parsed) { cookies.clear(); accountId = null; email = "" }
        origin = parsed
        return try { persist(); update(loginState()) }
        catch (_: Exception) { storageFailure() }
    }

    fun restore(): SessionState {
        stopLive()
        update(SessionState.Setup())
        origin = null; email = ""; accountId = null; cookies.clear()
        try {
            val saved = store.read() ?: return update(SessionState.Setup())
            val json = objectJson(saved)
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
        stopLive()
        if (origin == null) return update(SessionState.Setup())
        email = inputEmail.trim()
        // A new sign-in must not send a previous account's cookies.
        cookies.clear()
        accountId = null
        update(loginState())
        return try {
            persist()
            if (email.isBlank() || password.isEmpty()) return update(loginState("Enter your email and password."))
            val form = FormBody.Builder().add("email", email).add("password", password).build()
            val user = objectJson(request("/api/session", form))
            accountId = positiveId(user, "id")
            if (cookies.isEmpty()) throw SessionFailure("The service did not return a session cookie. Check its configuration.")
            persist()
            bootstrap()
        } catch (error: Exception) { failed(error) }
    }

    fun refresh(): SessionState {
        stopLive()
        return when {
            origin == null -> update(SessionState.Setup())
            accountId == null -> update(loginState())
            else -> authenticateAndLoad()
        }
    }

    /** Opaque origin/account key. Saved but unvalidated sessions cannot scope local associations. */
    fun accountScope(): String? {
        val home = state as? SessionState.Home ?: return null
        val currentOrigin = origin ?: return null
        if (home.accountId <= 0 || home.accountId != accountId ||
            client.cookieJar.loadForRequest(currentOrigin.resolve("/api/devices")!!).isEmpty()) return null
        return "$currentOrigin#account=${home.accountId}"
    }

    /** Validate required text without changing backend string identities or user-entered spacing. */
    fun saveDevice(id: Long?, name: String, uniqueId: String, emoji: String): SessionState {
        mutationAccepted = false
        val validation = when {
            id != null && id <= 0 -> "Choose a valid device."
            name.isBlank() || uniqueId.isBlank() -> "Enter a device name and backend unique ID."
            emoji.isBlank() || emoji.codePointCount(0, emoji.length) > 32 ||
                emoji.codePoints().anyMatch { Character.isISOControl(it) || it in 0xD800..0xDFFF } ->
                "Enter a short emoji without control characters."
            else -> null
        }
        val body = if (validation == null) JSONObject().apply {
            put("name", name)
            put("uniqueId", uniqueId)
            put("attributes", JSONObject().put("emoji", emoji))
            if (id != null) put("id", id)
        }.toString().toRequestBody("application/json; charset=utf-8".toMediaType()) else null
        return mutateDevice(if (id == null) "/api/devices" else "/api/devices/$id",
            if (id == null) "POST" else "PUT", body, validation, "Device saved.")
    }

    /** The caller confirms removal before submitting this blocking operation. */
    fun removeDevice(id: Long): SessionState {
        mutationAccepted = false
        return mutateDevice("/api/devices/$id", "DELETE", null,
            if (id <= 0) "Choose a valid device." else null, "Device removed.")
    }

    private fun mutateDevice(path: String, method: String, body: RequestBody?, validation: String?,
                             completed: String): SessionState {
        stopLive()
        if (origin == null) return update(SessionState.Setup())
        val home = state as? SessionState.Home
            ?: return update(loginState("Sign in to manage devices."))
        if (accountScope() == null) return failed(SessionExpired("Your session expired. Sign in again."))
        if (validation != null) return update(home.copy(message = validation))
        try {
            // A 2xx response confirms the mutation. Its optional body is not a device list.
            request(path, body, method = method, readBody = false)
            mutationAccepted = true
        } catch (error: Exception) {
            val next = failed(error)
            return if (next is SessionState.Home) update(next.copy(
                message = "Could not confirm the device change. Refresh before retrying.")) else next
        }
        return try {
            if (accountScope() == null) throw SessionExpired("Your session expired. Sign in again.")
            bootstrap()
        } catch (error: Exception) {
            val next = failed(error)
            update(when (next) {
                is SessionState.Home -> next.copy(message = "$completed Cloud reload failed. Known data may be stale. Refresh to reload.")
                is SessionState.Login -> next.copy(message = "$completed ${next.message} Sign in to reload devices.")
                is SessionState.Setup -> next.copy(message = "$completed ${next.message}")
            })
        }
    }

    private fun authenticateAndLoad(token: Long? = null): SessionState = try {
        val user = objectJson(request("/api/session", token = token))
        if (positiveId(user, "id") != accountId) {
            throw SessionExpired("The saved account changed. Sign in again.")
        }
        if (cookies.none { it.expiresAt > System.currentTimeMillis() }) {
            throw SessionExpired("Your session expired. Sign in again.")
        }
        persist()
        bootstrap(token)
    } catch (error: Exception) {
        if (token == null) failed(error)
        else synchronized(liveLock) { if (token == generation) failed(error) else state }
    }

    private fun bootstrap(token: Long? = null): SessionState {
        val devicesJson = arrayJson(request("/api/devices", token = token))
        val devices = devices(devicesJson)
        val positionsJson = arrayJson(request("/api/positions", token = token))
        val positions = positions(positionsJson)
        if (token != null && !active(token)) return state
        persist()
        val next = SessionState.Home(accountId!!, devices.distinctBy { it.id }, positions.distinctBy { it.deviceId })
        return if (token == null) update(next)
        else synchronized(liveLock) { if (token == generation) update(next) else state }
    }

    /** Start only on the serial I/O queue, after authenticated bootstrap. */
    fun startLive(io: ScheduledExecutorService, observer: (SessionState) -> Unit) {
        stopLive()
        if (state !is SessionState.Home) return
        val token = synchronized(liveLock) { generation }
        connect(io, observer, token, 0)
    }

    /** Safe from the main thread. Invalidates queued callbacks before cancelling resources. */
    fun stopLive() = synchronized(liveLock) {
        generation++
        retry?.cancel(false); retry = null
        socket?.cancel(); socket = null
        liveCall?.cancel(); liveCall = null
        (state as? SessionState.Home)?.let { update(it.copy(connection = CloudConnection.STALE)) }
    }

    private fun active(token: Long) = synchronized(liveLock) { token == generation }
    private fun publish(token: Long, next: SessionState, observer: (SessionState) -> Unit) = synchronized(liveLock) {
        if (token == generation) { update(next); observer(next) }
    }

    private fun connect(io: ScheduledExecutorService, observer: (SessionState) -> Unit, token: Long, attempt: Int) {
        if (!active(token) || state !is SessionState.Home) return
        publish(token, (state as SessionState.Home).copy(connection = CloudConnection.CONNECTING, message = "Connecting to live updates…"), observer)
        val listener = object : WebSocketListener() {
            private var failures = attempt
            private fun dispatch(action: () -> Unit) {
                if (!io.isShutdown) try { io.execute { if (active(token)) action() } }
                catch (_: java.util.concurrent.RejectedExecutionException) { /* Owner closed the I/O queue. */ }
            }
            override fun onOpen(webSocket: WebSocket, response: Response) = dispatch {
                // Reload after every handshake, including the first, to close the bootstrap-to-socket gap.
                val next = authenticateAndLoad(token)
                if (!active(token)) return@dispatch
                if (next is SessionState.Home) {
                    if (next.message == null) failures = 0
                    publish(token, next.copy(connection = if (next.message == null) CloudConnection.LIVE else CloudConnection.STALE), observer)
                    if (next.message != null) recover(io, observer, token, failures)
                } else synchronized(liveLock) { if (token == generation) { stopLive(); observer(next) } }
            }
            override fun onMessage(webSocket: WebSocket, text: String) = dispatch {
                val home = state as? SessionState.Home ?: return@dispatch
                try {
                    if (text.length > 2_000_000) throw JSONException("oversize")
                    val json = objectJson(text)
                    // Parse both arrays before changing state. One bad entry rejects the whole message.
                    val incomingDevices = if (json.has("devices")) devices(json.getJSONArray("devices")) else emptyList()
                    val incomingPositions = if (json.has("positions")) positions(json.getJSONArray("positions")) else emptyList()
                    val mergedDevices = home.devices.associateBy { it.id }.toMutableMap()
                    val mergedPositions = home.positions.associateBy { it.deviceId }.toMutableMap()
                    incomingDevices.forEach { mergedDevices[it.id] = it }
                    incomingPositions.forEach { mergedPositions[it.deviceId] = it }
                    // A rejected update needs an authoritative reload; later messages cannot prove completeness.
                    publish(token, home.copy(devices = mergedDevices.values.toList(), positions = mergedPositions.values.toList()), observer)
                } catch (_: JSONException) {
                    publish(token, home.copy(connection = CloudConnection.STALE, message = "Invalid live update. Refresh to reload known state."), observer)
                }
            }
            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) = dispatch {
                val home = state as? SessionState.Home ?: return@dispatch
                publish(token, home.copy(connection = CloudConnection.STALE, message = "Invalid live update. Refresh to reload known state."), observer)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
                dispatch { recover(io, observer, token, failures) }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = dispatch {
                if (response?.code in listOf(401, 403)) {
                    synchronized(liveLock) { if (token == generation) {
                        val next = failed(SessionExpired("Your session expired. Sign in again."))
                        stopLive(); observer(next)
                    } }
                } else recover(io, observer, token, failures)
            }
        }
        synchronized(liveLock) {
            if (token == generation) {
                val url = origin!!.resolve("/api/socket")!!
                val cookie = client.cookieJar.loadForRequest(url).joinToString("; ") { "${it.name}=${it.value}" }
                socket = socketClient.newWebSocket(Request.Builder().url(url).header("Cookie", cookie).build(), listener)
            }
        }
    }

    private fun recover(io: ScheduledExecutorService, observer: (SessionState) -> Unit, token: Long, attempt: Int) {
        synchronized(liveLock) {
            if (token != generation) return
            // Renew ownership so late callbacks from the failed socket cannot change recovered state.
            generation++
            socket?.cancel(); socket = null
            retry?.cancel(false)
            val nextToken = generation
            val home = state as? SessionState.Home ?: return
            update(home.copy(connection = if (attempt >= 5) CloudConnection.ERROR else CloudConnection.STALE,
                message = if (attempt >= 5) "Live updates stopped. Refresh to retry." else "Connection lost. Known data may be stale. Retrying…"))
            observer(state)
            if (attempt < 5) retry = io.schedule({ connect(io, observer, nextToken, attempt + 1) }, 1L shl attempt, TimeUnit.SECONDS)
        }
    }

    private fun request(path: String, body: RequestBody? = null, token: Long? = null,
                        method: String = if (body == null) "GET" else "POST", readBody: Boolean = true): String {
        val url = origin!!.resolve(path)!!
        val request = Request.Builder().url(url).header("Accept", "application/json").method(method, body).build()
        val call = client.newCall(request)
        if (token != null) synchronized(liveLock) {
            if (token != generation) throw IOException("Obsolete request")
            liveCall = call
        }
        return try { call.execute().use { response ->
            if (response.code == 401 || response.code == 403) throw SessionExpired(
                if (path == "/api/session" && method == "POST") "Sign-in failed. Check your email and password."
                else "Your session expired. Sign in again.")
            if (response.code in 300..399) throw SessionFailure("The service redirected this request. Check the cloud endpoint.")
            if (!response.isSuccessful) throw SessionFailure("The service is unavailable (HTTP ${response.code}). Retry later.")
            if (!readBody) return@use ""
            val source = response.body?.source() ?: throw JSONException("empty")
            if (source.request(2_000_001)) throw JSONException("oversize")
            source.readUtf8()
        } } finally { if (token != null) synchronized(liveLock) { if (liveCall === call) liveCall = null } }
    }

    private fun failed(error: Exception): SessionState {
        val home = state as? SessionState.Home
        if (home != null && (error is IOException || error is SessionFailure && error !is SessionExpired || error is JSONException)) {
            return update(home.copy(connection = CloudConnection.STALE,
                message = if (error is JSONException) "Invalid cloud data. Known data may be stale. Refresh to retry."
                else "Cannot reload cloud data. Known data may be stale. Refresh to retry."))
        }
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
private fun jsonValue(text: String): Any {
    val parser = JSONTokener(text)
    val value = parser.nextValue()
    if (parser.nextClean() != '\u0000') throw JSONException("Trailing data")
    return value
}
private fun objectJson(text: String) = jsonValue(text) as? JSONObject ?: throw JSONException("Expected object")
private fun arrayJson(text: String) = jsonValue(text) as? JSONArray ?: throw JSONException("Expected array")
private fun positiveId(json: JSONObject, field: String): Long {
    val value = json.get(field)
    if (value !is Number || value.toLong() <= 0 || value.toDouble() != value.toLong().toDouble()) throw JSONException(field)
    return value.toLong()
}
private fun JSONObject.text(name: String): String? = if (opt(name) is String) getString(name) else null
private fun JSONObject.number(name: String): Double? = (opt(name) as? Number)?.toDouble()?.takeIf { it.isFinite() }

private fun devices(array: JSONArray): List<Device> = (0 until array.length()).map {
    val item = array.getJSONObject(it)
    val uniqueId = item.get("uniqueId")
    val name = item.get("name")
    if (uniqueId !is String || name !is String) throw JSONException("device")
    Device(positiveId(item, "id"), name, uniqueId, item.optJSONObject("attributes")?.text("emoji"),
        item.text("status"), item.text("lastUpdate"))
}

private fun positions(array: JSONArray): List<Position> = (0 until array.length()).map {
    val item = array.getJSONObject(it)
    Position(positiveId(item, "id"), positiveId(item, "deviceId"), item.number("latitude"),
        item.number("longitude"), item.opt("valid") == true, item.text("fixTime"),
        item.optJSONObject("attributes")?.number("batteryLevel"))
}
