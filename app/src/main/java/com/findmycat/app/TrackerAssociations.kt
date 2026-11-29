package com.findmycat.app

import android.content.Context
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

/** Local radio identities. The caller supplies CloudSession's authenticated endpoint/account scope. */
class TrackerAssociations(private val store: SecureStore) {
    fun get(scope: String, deviceId: Long): String? = synchronized(lock) {
        validate(scope, deviceId)
        records().getJSONObject("scopes").optJSONObject(scope)?.optString(deviceId.toString())?.takeIf { it.isNotEmpty() }
    }

    fun put(scope: String, deviceId: Long, radioId: String) = synchronized(lock) {
        validate(scope, deviceId)
        validateRadio(radioId)
        val root = records()
        val scopes = root.getJSONObject("scopes")
        val devices = scopes.optJSONObject(scope) ?: JSONObject().also { scopes.put(scope, it) }
        require(devices.keys().asSequence().none { it != deviceId.toString() && devices.getString(it) == radioId } &&
            root.optJSONObject("pending")?.optJSONObject(scope)?.let { pending ->
                pending.keys().asSequence().none { pending.getString(it) == radioId }
            } != false) { "This radio is already associated with another account device." }
        if (devices.optString(deviceId.toString()) != radioId) {
            devices.put(deviceId.toString(), radioId)
            save(root)
        }
    }

    /** Retain an accepted creation's radio until a full account snapshot supplies its device ID. */
    fun putPending(scope: String, uniqueId: String, radioId: String) = synchronized(lock) {
        validate(scope, 1)
        require(uniqueId.isNotBlank())
        validateRadio(radioId)
        val root = records()
        val devices = root.getJSONObject("scopes").optJSONObject(scope) ?: JSONObject()
        val pendingScopes = root.optJSONObject("pending") ?: JSONObject().also { root.put("pending", it) }
        val pending = pendingScopes.optJSONObject(scope) ?: JSONObject().also { pendingScopes.put(scope, it) }
        require(devices.keys().asSequence().none { devices.getString(it) == radioId } &&
            pending.keys().asSequence().none { it != uniqueId && pending.getString(it) == radioId }) {
            "This radio is already associated with another account device."
        }
        if (pending.optString(uniqueId) != radioId) { pending.put(uniqueId, radioId); save(root) }
    }

    /** Use only full account device lists, never a WebSocket delta or a filtered selection. */
    fun reconcile(scope: String, snapshot: List<Device>) = synchronized(lock) {
        validate(scope, 1)
        val root = records()
        val before = root.toString()
        val scopes = root.getJSONObject("scopes")
        val devices = scopes.optJSONObject(scope) ?: JSONObject()
        val ids = snapshot.map { it.id.toString() }.toSet()
        devices.keys().asSequence().toList().filter { it !in ids }.forEach { devices.remove(it) }
        val pending = root.optJSONObject("pending")?.optJSONObject(scope) ?: JSONObject()
        pending.keys().asSequence().toList().forEach { uniqueId ->
            val device = snapshot.singleOrNull { it.uniqueId == uniqueId } ?: return@forEach
            val radioId = pending.getString(uniqueId)
            require(devices.keys().asSequence().none { it != device.id.toString() && devices.getString(it) == radioId })
            devices.put(device.id.toString(), radioId)
            pending.remove(uniqueId)
        }
        if (devices.length() > 0 || scopes.has(scope)) scopes.put(scope, devices)
        if (root.toString() != before) save(root)
    }

    /** Explicit recovery for changed/deleted backend identities, including unresolved accepted creations. */
    fun clear(scope: String) = synchronized(lock) {
        validate(scope, 1)
        val root = records()
        val resolved = root.getJSONObject("scopes").remove(scope)
        val pending = root.optJSONObject("pending")?.remove(scope)
        if (resolved != null || pending != null) save(root)
    }

    fun remove(scope: String, deviceId: Long) = synchronized(lock) {
        validate(scope, deviceId)
        val root = records()
        if (root.getJSONObject("scopes").optJSONObject(scope)?.remove(deviceId.toString()) != null) save(root)
    }

    fun isAssociated(scope: String, radioId: String, exceptDeviceId: Long? = null): Boolean = synchronized(lock) {
        require(scope.isNotBlank())
        val root = records()
        val devices = root.getJSONObject("scopes").optJSONObject(scope) ?: JSONObject()
        val pending = root.optJSONObject("pending")?.optJSONObject(scope) ?: JSONObject()
        devices.keys().asSequence().any { it != exceptDeviceId?.toString() && devices.getString(it) == radioId } ||
            pending.keys().asSequence().any { pending.getString(it) == radioId }
    }

    private fun records(): JSONObject {
        val text = store.read() ?: return JSONObject().put("version", 1).put("scopes", JSONObject())
        val parser = JSONTokener(text)
        val root = parser.nextValue() as? JSONObject ?: error("Invalid association storage")
        require(parser.nextClean() == '\u0000' && root.getInt("version") == 1)
        val scopes = root.getJSONObject("scopes")
        scopes.keys().forEach { scope ->
            require(scope.isNotBlank())
            val devices = scopes.getJSONObject(scope)
            devices.keys().forEach { id ->
                require(id.toLongOrNull()?.let { it > 0 && it.toString() == id } == true)
                val value = devices.get(id)
                require(value is String)
                validateRadio(value)
            }
        }
        if (root.has("pending")) {
            val pendingScopes = root.getJSONObject("pending")
            pendingScopes.keys().forEach { scope ->
                validate(scope, 1)
                val pending = pendingScopes.getJSONObject(scope)
                pending.keys().forEach { uniqueId ->
                    require(uniqueId.isNotBlank())
                    val value = pending.get(uniqueId)
                    require(value is String)
                    validateRadio(value)
                }
            }
        }
        return root
    }

    private fun save(root: JSONObject) = store.write(root.toString())
    private fun validateRadio(radioId: String) { require(radioId.isNotBlank() && radioId.length <= 128) }
    private fun validate(scope: String, deviceId: Long) { require(scope.isNotBlank() && scope.length <= 4096 && deviceId > 0) }

    companion object {
        // One small record per install. Serialize separate panel/store instances too.
        private val lock = Any()
        fun create(context: Context) = TrackerAssociations(SecureStore(File(context.noBackupFilesDir, "tracker-associations")))
    }
}
