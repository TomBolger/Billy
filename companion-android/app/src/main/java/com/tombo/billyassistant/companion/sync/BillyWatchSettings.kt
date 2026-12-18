package com.tombo.billyassistant.companion.sync

import android.content.Context
import android.util.Log
import com.tombo.billyassistant.companion.agent.GeminiClient
import com.tombo.billyassistant.companion.pebble.BillyPebbleProtocol
import com.tombo.billyassistant.companion.pebble.PebbleWatchStore
import com.tombo.billyassistant.companion.settings.SettingsStore
import io.rebble.pebblekit2.client.DefaultPebbleSender
import io.rebble.pebblekit2.common.model.PebbleDictionary
import io.rebble.pebblekit2.common.model.PebbleDictionaryItem
import io.rebble.pebblekit2.common.model.TransmissionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * The Billy watch app's own settings (the ones its settings page in the Pebble app sends to the watch),
 * for Billy Companion's Billy tab. The watch keeps them; after any change, from its page, its menu or
 * here, it reports them all (app/src/c/settings/settings.c), which Billy records. A change made here
 * waits until the Billy watch app is open.
 */
object BillyWatchSettings {
    private const val TAG = "BillyWatchSettings"

    // The Billy watch app's message keys (app/build/js/message_keys.json)
    private val KEYS = linkedMapOf(
        "GEMINI_MODEL" to 10117u,
        "GEMINI_THINKING" to 10131u,
        "QUICK_LAUNCH_BEHAVIOUR" to 10088u,
        "ALARM_VIBE_PATTERN" to 10090u,
        "TIMER_VIBE_PATTERN" to 10089u,
        "CONFIRM_TRANSCRIPTS" to 10113u,
    )

    private val DEFAULTS = JSONObject()
        .put("GEMINI_MODEL", GeminiClient.DEFAULT_MODEL)
        .put("GEMINI_THINKING", "low")
        .put("QUICK_LAUNCH_BEHAVIOUR", "1")
        .put("ALARM_VIBE_PATTERN", "5")
        .put("TIMER_VIBE_PATTERN", "5")
        .put("CONFIRM_TRANSCRIPTS", false)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The same schema format the other watch apps send (see WatchSettings). */
    fun schema(): JSONObject {
        val vibes = options("1" to "Reveille", "2" to "Mario", "3" to "Nudge Nudge", "4" to "Jackhammer", "5" to "Standard")
        return JSONObject().put("title", "Billy").put("sections", JSONArray()
            .put(section("Thinking", null,
                item("GEMINI_MODEL", "choice", "Gemini model", "Flash models pick the right tool far more reliably than Flash-Lite. Also on the watch: Billy, Settings, Model.")
                    .put("options", JSONArray().apply { SettingsStore.MODELS.forEach { (id, label) -> put(JSONArray().put(id).put(label)) } }),
                item("GEMINI_THINKING", "choice", "How hard Billy thinks", "More thinking is slower but better for tricky questions.")
                    .put("options", options("minimal" to "Minimal (fastest)", "low" to "Low", "medium" to "Medium", "high" to "High (slowest)")),
            ))
            .put(section("On the watch", null,
                item("QUICK_LAUNCH_BEHAVIOUR", "choice", "Quick launch", null)
                    .put("options", options("1" to "Start a conversation, then time out", "2" to "Start a conversation and stay open", "3" to "Open the home screen")),
                item("CONFIRM_TRANSCRIPTS", "toggle", "Confirm what I said before Billy answers", null),
                item("ALARM_VIBE_PATTERN", "choice", "Alarm vibration", null).put("options", vibes),
                item("TIMER_VIBE_PATTERN", "choice", "Timer vibration", null).put("options", vibes),
            )))
    }

    fun values(context: Context): JSONObject {
        val saved = runCatching { JSONObject(prefs(context).getString("values", null) ?: "{}") }.getOrDefault(JSONObject())
        val out = JSONObject(DEFAULTS.toString())
        saved.keys().forEach { if (KEYS.containsKey(it)) out.put(it, saved.get(it)) }
        val model = out.optString("GEMINI_MODEL")
        SettingsStore.RETIRED_MODELS[model]?.let { out.put("GEMINI_MODEL", it) }
        pending(context).let { p -> p.keys().forEach { out.put(it, p.get(it)) } }
        return out
    }

    fun pending(context: Context): JSONObject =
        runCatching { JSONObject(prefs(context).getString("pending", null) ?: "{}") }.getOrDefault(JSONObject())

    fun heardAt(context: Context): Long = prefs(context).getLong("heard", 0L)

    /** A message from the Billy watch app: true when it was the watch's settings report. */
    fun record(context: Context, data: PebbleDictionary): Boolean {
        if (data[KEYS.getValue("GEMINI_THINKING")] == null) return false
        val saved = runCatching { JSONObject(prefs(context).getString("values", null) ?: "{}") }.getOrDefault(JSONObject())
        val pending = pending(context)
        KEYS.forEach { (name, key) ->
            val v: Any = when (val item = data[key]) {
                is PebbleDictionaryItem.Text -> item.value
                is PebbleDictionaryItem.Int32 -> item.value != 0
                is PebbleDictionaryItem.UInt8 -> item.value.toInt() != 0
                is PebbleDictionaryItem.Int8 -> item.value.toInt() != 0
                else -> return@forEach
            }
            saved.put(name, v)
            if (pending.has(name) && pending.get(name).toString() == v.toString()) pending.remove(name)
        }
        prefs(context).edit()
            .putString("values", saved.toString())
            .putString("pending", pending.toString())
            .putLong("heard", System.currentTimeMillis())
            .apply()
        return true
    }

    /** The person changed [name] in the Billy tab. */
    fun change(context: Context, name: String, value: Any) {
        if (!KEYS.containsKey(name)) return
        val pending = pending(context).put(name, value)
        prefs(context).edit().putString("pending", pending.toString()).apply()
        flush(context)
    }

    /** Sends changes the watch hasn't taken yet (it only hears them while the Billy watch app is open). */
    fun flush(context: Context) {
        val app = context.applicationContext
        val pending = pending(app)
        if (pending.length() == 0) return
        scope.launch {
            val sender = DefaultPebbleSender(app)
            try {
                val payload = mutableMapOf<UInt, PebbleDictionaryItem>()
                pending.keys().forEach { name ->
                    val key = KEYS[name] ?: return@forEach
                    payload[key] = when (val v = pending.get(name)) {
                        is Boolean -> PebbleDictionaryItem.Int32(if (v) 1 else 0)
                        else -> PebbleDictionaryItem.Text(v.toString())
                    }
                }
                val watches = PebbleWatchStore(app).lastWatch()?.let { listOf(it) }
                val uuid = BillyPebbleProtocol.APP_UUID
                val results = if (watches == null) sender.sendDataToPebble(uuid, payload) else sender.sendDataToPebble(uuid, payload, watches)
                if (results.isNullOrEmpty() || !results.values.all { it is TransmissionResult.Success }) {
                    Log.d(TAG, "Billy isn't open on the watch; the change waits")
                }
            } catch (e: Exception) {
                Log.d(TAG, "Sending Billy's settings failed: ${e.message}")
            } finally {
                sender.close()
            }
        }
    }

    private fun section(title: String, help: String?, vararg items: JSONObject) = JSONObject().put("title", title)
        .apply { if (help != null) put("help", help) }
        .put("items", JSONArray().apply { items.forEach { put(it) } })

    private fun item(key: String, type: String, label: String, help: String?) = JSONObject()
        .put("key", key).put("type", type).put("label", label).apply { if (help != null) put("help", help) }

    private fun options(vararg pairs: Pair<String, String>) = JSONArray().apply { pairs.forEach { (v, l) -> put(JSONArray().put(v).put(l)) } }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("billy_watch_app_settings", Context.MODE_PRIVATE)
}
