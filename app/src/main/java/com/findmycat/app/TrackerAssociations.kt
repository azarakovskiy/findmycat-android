package com.findmycat.app

import android.content.Context
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

/** Local radio identities. The caller supplies CloudSession's authenticated endpoint/account scope. */
class TrackerAssociations(private val store: SecureStore) {
    fun get(scope: String, deviceId: Long): String? = synchronized(lock) {
        validate(scope, deviceId)
        records().optJSONObject(scope)?.optString(deviceId.toString())?.takeIf { it.isNotEmpty() }
    }

    fun put(scope: String, deviceId: Long, radioId: String) = synchronized(lock) {
        validate(scope, deviceId)
        require(radioId.isNotBlank() && radioId.length <= 128)
        val records = records()
        val devices = records.optJSONObject(scope) ?: JSONObject().also { records.put(scope, it) }
        require(devices.keys().asSequence().none { it != deviceId.toString() && devices.getString(it) == radioId }) {
            "This radio is already associated with another account device."
        }
        devices.put(deviceId.toString(), radioId)
        save(records)
    }

    fun remove(scope: String, deviceId: Long) = synchronized(lock) {
        validate(scope, deviceId)
        val records = records()
        records.optJSONObject(scope)?.remove(deviceId.toString())
        save(records)
    }

    fun isAssociated(scope: String, radioId: String, exceptDeviceId: Long? = null): Boolean = synchronized(lock) {
        require(scope.isNotBlank())
        val devices = records().optJSONObject(scope) ?: return@synchronized false
        devices.keys().asSequence().any { it != exceptDeviceId?.toString() && devices.getString(it) == radioId }
    }

    private fun records(): JSONObject {
        val text = store.read() ?: return JSONObject()
        val parser = JSONTokener(text)
        val root = parser.nextValue() as? JSONObject ?: error("Invalid association storage")
        require(parser.nextClean() == '\u0000' && root.getInt("version") == 1)
        return root.getJSONObject("scopes").also { scopes ->
            scopes.keys().forEach { scope ->
                require(scope.isNotBlank())
                val devices = scopes.getJSONObject(scope)
                devices.keys().forEach { id ->
                    require(id.toLongOrNull()?.let { it > 0 && it.toString() == id } == true)
                    val value = devices.get(id)
                    require(value is String && value.isNotBlank() && value.length <= 128)
                }
            }
        }
    }

    private fun save(records: JSONObject) = store.write(JSONObject().put("version", 1).put("scopes", records).toString())
    private fun validate(scope: String, deviceId: Long) { require(scope.isNotBlank() && scope.length <= 4096 && deviceId > 0) }

    companion object {
        // One small record per install. Serialize separate panel/store instances too.
        private val lock = Any()
        fun create(context: Context) = TrackerAssociations(SecureStore(File(context.noBackupFilesDir, "tracker-associations")))
    }
}
