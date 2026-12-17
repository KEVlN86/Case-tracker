package one.burts.casetracker

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

const val DEFAULT_URL = "https://case-tracker.tail517ca.ts.net"

class AuthException(msg: String) : Exception(msg)
class ApiException(msg: String) : Exception(msg)

/** Settings, session token and the offline copy of the data. */
class Store(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("ct", Context.MODE_PRIVATE)
    private val cacheFile get() = File(ctx.filesDir, "all.json")

    var url: String
        get() = prefs.getString("url", DEFAULT_URL) ?: DEFAULT_URL
        set(v) = prefs.edit().putString("url", v.trimEnd('/')).apply()
    var token: String?
        get() = prefs.getString("token", null)
        set(v) = prefs.edit().putString("token", v).apply()
    var lastSync: Long
        get() = prefs.getLong("lastSync", 0)
        set(v) = prefs.edit().putLong("lastSync", v).apply()
    var notified: Set<String>
        get() = prefs.getStringSet("notified", emptySet()) ?: emptySet()
        set(v) = prefs.edit().putStringSet("notified", v).apply()

    fun saveCache(raw: String) {
        cacheFile.writeText(raw)
        lastSync = System.currentTimeMillis()
    }

    fun loadCache(): AllData? = try {
        if (cacheFile.exists()) AllData.parse(cacheFile.readText()) else null
    } catch (e: Exception) {
        null
    }

    fun signOut() {
        token = null
        cacheFile.delete()
        notified = emptySet()
    }

    fun api() = Api(url, token)
}

class Api(private val base: String, private val token: String?) {

    private fun call(method: String, path: String, body: JSONObject? = null): String {
        val c = (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15000
            readTimeout = 20000
            setRequestProperty("Accept", "application/json")
            token?.let { setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        try {
            if (body != null) c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code == 401) throw AuthException(detail(text) ?: "Signed out")
            if (code >= 400) throw ApiException(detail(text) ?: "Server error $code")
            return text
        } catch (e: IOException) {
            throw ApiException("Can't reach the server. Is Tailscale connected?")
        } finally {
            c.disconnect()
        }
    }

    private fun detail(text: String) = try { JSONObject(text).optString("detail").ifBlank { null } } catch (e: Exception) { null }

    fun login(password: String): String =
        JSONObject(call("POST", "/api/login", jsonOf("password" to password, "device" to "Android app"))).getString("token")

    fun all(): String = call("GET", "/api/all")
    fun create(tbl: String, body: JSONObject) = call("POST", "/api/$tbl", body)
    // Android's HttpURLConnection has no PATCH, so the server also accepts POST for updates.
    fun patch(tbl: String, id: Int, body: JSONObject) = call("POST", "/api/$tbl/$id", body)
}
