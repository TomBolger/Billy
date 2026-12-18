package com.tombo.billyassistant.companion.sync

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Settings of the other watch apps (Pebble Maps, the AdaptiveInfo watchface), shown in Billy's tabs and
 * kept in step with each app's own settings page. Each app stays the owner: it describes its settings
 * (a schema), checks every change and applies it as its own page would, and works the same without
 * Billy. Billy keeps the last schema and values it heard, and the person's changes until the app took
 * them (apps only hear Billy while they run). No keys, sign-ins or links are ever in here: the apps
 * leave them out of their schemas and refuse them. The protocol: AdaptiveInfo's docs/SETTINGS-SYNC.md.
 */
object WatchSettings {
    enum class App(val id: String, val title: String) {
        MAPS("maps", "Pebble Maps"),
        FACE("face", "AdaptiveInfo"),
    }

    /** What Billy knows of one app's settings. [values] already include changes still on their way. */
    data class State(
        val sv: String = "",
        val vh: String = "",
        val schema: JSONObject? = null,
        val values: JSONObject = JSONObject(),
        val pending: JSONObject = JSONObject(),
        val heardAt: Long = 0L,
        val askedAt: Long = 0L,
        val refused: List<String> = emptyList(),
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("sv", sv).put("vh", vh)
            .put("schema", schema ?: JSONObject.NULL)
            .put("values", values).put("pending", pending)
            .put("heardAt", heardAt).put("askedAt", askedAt)
            .put("refused", JSONArray(refused))

        companion object {
            fun fromJson(o: JSONObject?): State = if (o == null) State() else State(
                sv = o.optString("sv"),
                vh = o.optString("vh"),
                schema = o.optJSONObject("schema"),
                values = o.optJSONObject("values") ?: JSONObject(),
                pending = o.optJSONObject("pending") ?: JSONObject(),
                heardAt = o.optLong("heardAt"),
                askedAt = o.optLong("askedAt"),
                refused = o.optJSONArray("refused")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty(),
            )
        }
    }

    /** The decision for one message from an app: the new state and what to send back (if anything). */
    data class Step(val state: State, val reply: JSONObject?)

    private const val ASK_AGAIN_MS = 30_000L

    // ---- the protocol, without Android (tested in WatchSettingsTest) --------------------------------

    fun onMessage(state: State, msg: JSONObject, now: Long): Step {
        return when (msg.optString("t")) {
            "hi" -> {
                val heard = state.copy(heardAt = now)
                when {
                    heard.pending.length() > 0 -> Step(heard, set(heard.pending))
                    msg.optString("sv") != state.sv || msg.optString("vh") != state.vh || state.schema == null ->
                        Step(heard.copy(askedAt = now), get(heard))
                    else -> Step(heard, null)
                }
            }
            "settings" -> onSettings(state, msg, now)
            else -> Step(state, null)
        }
    }

    private fun onSettings(state: State, msg: JSONObject, now: Long): Step {
        val sv = msg.optString("sv")
        val schema = msg.optJSONObject("schema") ?: state.schema.takeIf { sv == state.sv }
        val pending = JSONObject(state.pending.toString())
        val ok = msg.optJSONArray("ok").strings()
        val bad = msg.optJSONArray("bad").strings()
        (ok + bad).forEach { pending.remove(it) }
        val values = msg.optJSONObject("values") ?: JSONObject()
        // A change the app hasn't answered yet still shows as the person set it.
        pending.keys().forEach { values.put(it, pending.get(it)) }
        val next = State(
            sv = sv,
            vh = msg.optString("vh"),
            schema = schema,
            values = values,
            pending = pending,
            heardAt = now,
            askedAt = state.askedAt,
            refused = if (msg.has("ok") || msg.has("bad")) bad else state.refused,
        )
        return when {
            // The app's settings changed shape and it didn't send the new one: ask for it (not in a loop).
            schema == null && now - state.askedAt > ASK_AGAIN_MS -> Step(next.copy(sv = "", askedAt = now), get(next.copy(sv = "")))
            pending.length() > 0 && !(msg.has("ok") || msg.has("bad")) -> Step(next, set(pending))
            else -> Step(next, null)
        }
    }

    /** The person changed [key] in Billy: shown at once, kept until the app took it. */
    fun change(state: State, key: String, value: Any): Step {
        val values = JSONObject(state.values.toString()).put(key, value)
        val pending = JSONObject(state.pending.toString()).put(key, value)
        val next = state.copy(values = values, pending = pending, refused = state.refused - key)
        return Step(next, set(pending))
    }

    fun get(state: State): JSONObject = JSONObject().put("t", "get").put("have", if (state.schema == null) "" else state.sv)
    fun set(values: JSONObject): JSONObject = JSONObject().put("t", "set").put("values", JSONObject(values.toString()))

    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { optString(it) }

    // ---- on the phone ---------------------------------------------------------------------------------

    @Volatile var onChanged: ((App) -> Unit)? = null

    fun state(context: Context, app: App): State =
        State.fromJson(runCatching { JSONObject(prefs(context).getString(app.id, null) ?: "") }.getOrNull())

    /** A settings message from [app] (already put back together). */
    @Synchronized
    fun receive(context: Context, app: App, msg: JSONObject) {
        val step = onMessage(state(context, app), msg, System.currentTimeMillis())
        save(context, app, step.state)
        step.reply?.let { send(context, app, it) }
        onChanged?.invoke(app)
    }

    /** The person changed a setting in Billy's tab for [app]. */
    @Synchronized
    fun change(context: Context, app: App, key: String, value: Any) {
        val step = change(state(context, app), key, value)
        save(context, app, step.state)
        step.reply?.let { send(context, app, it) }
    }

    /** Ask [app] for its settings now (it only hears this while it runs). */
    fun refresh(context: Context, app: App) {
        val st = state(context, app)
        send(context, app, if (st.pending.length() > 0) set(st.pending) else get(st))
    }

    fun forget(context: Context, app: App) = prefs(context).edit().remove(app.id).apply()

    private fun save(context: Context, app: App, state: State) =
        prefs(context).edit().putString(app.id, state.toJson().toString()).apply()

    private fun send(context: Context, app: App, msg: JSONObject) = when (app) {
        App.MAPS -> com.tombo.billyassistant.companion.pebble.PebbleMapsLink.sendSettings(context, msg)
        App.FACE -> com.tombo.billyassistant.companion.pebble.FaceLink.sendSettings(context, msg)
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("billy_watch_settings", Context.MODE_PRIVATE)
}
