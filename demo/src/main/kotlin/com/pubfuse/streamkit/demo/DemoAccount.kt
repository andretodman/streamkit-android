package com.pubfuse.streamkit.demo

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Only this demo needs this file. It signs in with a Stream Kit account and opens a room in one of its projects.
 * In your own app, your server asks Stream Kit for a token and sends its `url` and `token` to the app:
 * https://streamkit.pubfuse.com/docs#auth
 */
class DemoAccount(context: Context) {
    class NoProject : IOException("You need a project to go live.")
    class SignedOut : IOException("Please sign in again.")
    data class Room(val name: String, val projectId: String, val host: RoomLink)

    private val store = context.getSharedPreferences("account", Context.MODE_PRIVATE)
    private var login: String?
        get() = store.getString("login", null)
        set(value) = store.edit().putString("login", value).apply()

    val signedIn get() = login != null

    suspend fun signIn(email: String, password: String) {
        login = call("POST", "/api/users/login", JSONObject().put("email", email.trim()).put("password", password)).getString("token")
    }

    fun signOut() { login = null }

    /** Opens a room and returns the host's way in. */
    suspend fun startRoom(): Room {
        val projects = call("GET", "/api/sk/console/projects").optJSONArray("projects")
        val project = (0 until (projects?.length() ?: 0)).map { projects!!.getJSONObject(it) }.firstOrNull {
            it.optString("status") == "active" && it.optString("role") != "viewer" && !it.optBoolean("isInternal")
        } ?: throw NoProject()
        val id = project.getString("id")
        val room = call("POST", "/api/sk/console/projects/$id/live-room", JSONObject())
        val host = RoomLink.parse(room.getJSONObject("host").getString("link")) ?: throw IOException("Stream Kit sent a link this app can't read.")
        return Room(room.getString("room"), id, host)
    }

    suspend fun createProject() {
        call("POST", "/api/sk/console/projects", JSONObject().put("name", "My live app"))
    }

    /** One link is for one person, so ask for a new one each time. */
    suspend fun watchLink(room: Room): String =
        call("POST", "/api/sk/console/projects/${room.projectId}/live/${URLEncoder.encode(room.name, "UTF-8")}/links", JSONObject().put("role", "viewer")).getString("link")

    /** Everyone in a room should know when it is recorded. */
    suspend fun isRecorded(token: String): Boolean =
        call("POST", "/api/sk/public/join/status", JSONObject().put("token", token)).optBoolean("recording")

    private suspend fun call(method: String, path: String, body: JSONObject? = null): JSONObject = withContext(Dispatchers.IO) {
        val c = URL(SERVER + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 15_000
            c.readTimeout = 15_000
            c.setRequestProperty("X-App-Id", PUBFUSE_APP)
            login?.let { c.setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() }.orEmpty()
            val json = runCatching { JSONObject(text) }.getOrDefault(JSONObject())
            if (code == 401 && login != null) { signOut(); throw SignedOut() }
            if (code >= 400) throw IOException(json.optString("error").ifEmpty { "Stream Kit answered with error $code." })
            json
        } finally {
            c.disconnect()
        }
    }

    companion object {
        const val SERVER = "https://streamkit.pubfuse.com"
        /** Stream Kit accounts belong to this Pubfuse app. It is a public id, not a secret. */
        private const val PUBFUSE_APP = "28a7285b-dae4-4c02-9ef4-b0e313a0f04d"
    }
}
