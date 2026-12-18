package com.tombo.billyassistant.companion.hub

import android.content.Context
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * Watch Hub: the optional hosted service (AdaptiveInfo repo, service/) that holds the developer's
 * Gemini and Google Maps keys, so people can use Billy, the AdaptiveInfo face and Pebble Maps
 * without making keys. Billy Companion signs in (Sign in with Google, basic scopes), gets one
 * device token per app, and hands the face's and Pebble Maps' tokens to them over Bluetooth.
 *
 * Privacy rule: email, calendar and other personal data never go to the hub. With the hub,
 * Billy's own model calls drop the Google account tools, and answers from the user's own Gemini
 * account (ask_my_gemini) go straight to the watch instead of back through the hub.
 *
 * Your own key always wins: with a Gemini or Maps key saved, nothing goes through the hub.
 */
object Hub {
    const val DEFAULT_URL = "https://watch-hub.tombolger.workers.dev"
    private const val PREFS = "billy_hub"
    private const val TIMEOUT_MS = 15_000

    enum class App(val key: String, val label: String) {
        BILLY("billy", "Billy"),
        FACE("face", "AdaptiveInfo watchface"),
        MAPS("maps", "Pebble Maps"),
    }

    /** Where an app's calls go: [url] + "/p/<service>/...", with [token] as a Bearer token. */
    data class Gateway(val url: String, val token: String) {
        fun base(service: String) = "${url.trimEnd('/')}/p/$service"
    }

    data class Link(val id: Long, val token: String)

    data class State(
        val url: String,
        val session: String,
        val email: String,
        val links: Map<String, Link>,
        val balance: String,
        val balanceAt: Long,
        val useFace: Boolean,
        val useMaps: Boolean,
        /** Billy uses Watch Hub even while it has keys of its own. */
        val preferHub: Boolean,
    ) {
        val signedIn get() = session.isNotBlank() || links.isNotEmpty()
        fun token(app: App): String = links[app.key]?.token.orEmpty()
    }

    sealed interface Outcome {
        data class Ok(val message: String) : Outcome
        data class Failed(val message: String) : Outcome
    }

    @Volatile private var cached: State? = null

    fun state(context: Context): State = cached ?: load(context).also { cached = it }

    /** Billy's own gateway, when signed in. Used when Billy has no key of its own, or [prefersHub]. */
    fun gateway(context: Context): Gateway? {
        val s = state(context)
        val token = s.token(App.BILLY)
        return if (token.isBlank()) null else Gateway(s.url, token)
    }

    /** The face's link, for HELLO_BACK; null when signed out or the user turned it off. */
    fun faceLink(context: Context): Gateway? {
        val s = state(context)
        val token = s.token(App.FACE)
        return if (token.isBlank() || !s.useFace) null else Gateway(s.url, token)
    }

    /** Pebble Maps' link; null when signed out or turned off. */
    fun mapsLink(context: Context): Gateway? {
        val s = state(context)
        val token = s.token(App.MAPS)
        return if (token.isBlank() || !s.useMaps) null else Gateway(s.url, token)
    }

    /** True when Billy should go through Watch Hub even with its own keys saved (and it's signed in). */
    fun prefersHub(context: Context): Boolean = state(context).preferHub && gateway(context) != null

    /** Turning it on clears Billy's chat history: answers made with private tools must never reach the hub. */
    fun setPreferHub(context: Context, on: Boolean) {
        val was = state(context).preferHub
        prefs(context).edit().putBoolean("prefer_hub", on).apply()
        cached = null
        if (on && !was) com.tombo.billyassistant.companion.agent.ConversationStore(context).clear()
    }

    fun setUse(context: Context, app: App, on: Boolean) {
        val key = when (app) { App.FACE -> "use_face"; App.MAPS -> "use_maps"; App.BILLY -> return }
        prefs(context).edit().putBoolean(key, on).apply()
        cached = null
    }

    // ---- Network ---------------------------------------------------------------------------------

    /** The Google web client ID the hub accepts (from GET /v1/config), or null when not set up. */
    fun webClientId(url: String = DEFAULT_URL): String? =
        runCatching { call("GET", "$url/v1/config", null, null).second.optString("google_client_id") }
            .getOrNull()?.takeIf { it.isNotBlank() }

    /**
     * Signs in with a Google ID token and links Billy, the face and Pebble Maps (one device
     * token each). Blocking: call off the main thread.
     */
    fun signIn(context: Context, idToken: String, url: String = DEFAULT_URL): Outcome {
        return try {
            val (code, body) = call("POST", "$url/v1/auth/google", null, JSONObject().put("id_token", idToken))
            if (code !in 200..299) return Outcome.Failed(errorOf(body, code))
            val session = body.optString("session")
            val account = body.optJSONObject("account") ?: JSONObject()
            if (session.isBlank()) return Outcome.Failed("The hub did not start a session.")
            val links = JSONObject()
            for (app in App.values()) {
                val (c, d) = call("POST", "$url/v1/devices", session, JSONObject().put("app", app.key).put("label", "Billy Companion"))
                if (c !in 200..299) return Outcome.Failed(errorOf(d, c))
                links.put(app.key, JSONObject().put("id", d.optLong("id")).put("token", d.optString("token")))
            }
            prefs(context).edit()
                .putString("url", url)
                .putString("session", session)
                .putString("email", account.optString("email"))
                .putString("links", links.toString())
                .putString("balance", account.optString("balance"))
                .putLong("balance_at", System.currentTimeMillis())
                .apply()
            cached = null
            // Billy's chat history may hold answers made with private tools before; the hub must never see them.
            com.tombo.billyassistant.companion.agent.ConversationStore(context).clear()
            Outcome.Ok("Signed in as ${account.optString("email")}.")
        } catch (e: Exception) {
            Outcome.Failed("Could not reach the hub (${e.message ?: e.javaClass.simpleName}).")
        }
    }

    /** Updates the cached balance with Billy's device token. Blocking. */
    fun refreshBalance(context: Context): Outcome {
        val s = state(context)
        val token = s.token(App.BILLY).ifBlank { return Outcome.Failed("Not signed in.") }
        return try {
            val (code, body) = call("GET", "${s.url}/v1/me", token, null)
            if (code == 401) {
                forget(context)
                return Outcome.Failed("This phone was unlinked from the hub. Sign in again.")
            }
            if (code !in 200..299) return Outcome.Failed(errorOf(body, code))
            prefs(context).edit().putString("balance", body.optString("balance")).putLong("balance_at", System.currentTimeMillis()).apply()
            cached = null
            Outcome.Ok(body.optString("balance"))
        } catch (e: Exception) {
            Outcome.Failed("Could not reach the hub (${e.message ?: e.javaClass.simpleName}).")
        }
    }

    /** A one-time link that opens the account page signed in. Blocking. */
    fun accountLink(context: Context): Outcome {
        val s = state(context)
        if (s.session.isBlank()) return Outcome.Failed("Not signed in.")
        return try {
            val (code, body) = call("POST", "${s.url}/v1/web-link", s.session, JSONObject())
            if (code == 401) return Outcome.Failed("Your hub sign-in ended. Sign out and in again.")
            if (code !in 200..299) return Outcome.Failed(errorOf(body, code))
            Outcome.Ok(body.optString("url"))
        } catch (e: Exception) {
            Outcome.Failed("Could not reach the hub (${e.message ?: e.javaClass.simpleName}).")
        }
    }

    /** Unlinks the three apps and ends the session (best effort online), then forgets everything here. Blocking. */
    fun signOut(context: Context) {
        val s = state(context)
        if (s.session.isNotBlank()) {
            runCatching {
                s.links.values.forEach { call("DELETE", "${s.url}/v1/devices/${it.id}", s.session, null) }
                call("POST", "${s.url}/v1/auth/signout", s.session, JSONObject())
            }
        }
        forget(context)
    }

    private fun forget(context: Context) {
        prefs(context).edit().clear().apply()
        cached = null
    }

    // ---- Storage and HTTP ------------------------------------------------------------------------

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun load(context: Context): State {
        val p = prefs(context)
        val links = mutableMapOf<String, Link>()
        runCatching {
            val o = JSONObject(p.getString("links", "{}").orEmpty())
            o.keys().forEach { k ->
                val l = o.optJSONObject(k) ?: return@forEach
                val t = l.optString("token")
                if (t.isNotBlank()) links[k] = Link(l.optLong("id"), t)
            }
        }
        return State(
            url = p.getString("url", DEFAULT_URL).orEmpty().ifBlank { DEFAULT_URL },
            session = p.getString("session", "").orEmpty(),
            email = p.getString("email", "").orEmpty(),
            links = links,
            balance = p.getString("balance", "").orEmpty(),
            balanceAt = p.getLong("balance_at", 0L),
            useFace = p.getBoolean("use_face", true),
            useMaps = p.getBoolean("use_maps", true),
            preferHub = p.getBoolean("prefer_hub", false),
        )
    }

    private fun call(method: String, url: String, bearer: String?, body: JSONObject?): Pair<Int, JSONObject> {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.setRequestProperty("Accept", "application/json")
            if (bearer != null) conn.setRequestProperty("Authorization", "Bearer $bearer")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            return code to (runCatching { JSONObject(text) }.getOrNull() ?: JSONObject())
        } finally {
            conn.disconnect()
        }
    }

    /** The hub's errors use Google's shape: {error: {code, status, message}}. */
    fun errorOf(body: JSONObject, code: Int): String =
        body.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() } ?: "The hub answered $code."

    /** For the HELLO_BACK JSON: {url, token}. */
    fun toJson(g: Gateway): JSONObject = JSONObject().put("url", g.url).put("token", g.token)
}
