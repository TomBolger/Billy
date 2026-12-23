package com.tombo.billyassistant.companion.pebble

import android.content.Context
import android.util.Log
import com.tombo.billyassistant.companion.UpdateCheck
import com.tombo.billyassistant.companion.gemini.GeminiAccountBridge
import io.rebble.pebblekit2.client.DefaultPebbleSender
import io.rebble.pebblekit2.common.model.PebbleDictionary
import io.rebble.pebblekit2.common.model.PebbleDictionaryItem
import io.rebble.pebblekit2.common.model.TransmissionResult
import io.rebble.pebblekit2.common.model.WatchIdentifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The AdaptiveInfo watchface (github.com/TomBolger/AdaptiveInfo), optional. Its phone code can't reach
 * Billy Companion on the phone, so the watch passes messages between them (the face's CMD_CX_*):
 * the face's questions arrive as CX_UP, Billy's answers go to the watch as CX_DOWN, and the watch hands
 * them to the face's phone code. Billy asks the user's own signed-in Gemini (GeminiAccountBridge), only
 * when the user allowed the watchface to use it. Nothing goes to any server but Google's Gemini.
 *
 * Kinds: HELLO -> HELLO_BACK {version, gemini, allowed, hub?: {url, token}}; ASK {q} -> ACK, then ANSWER {text} or {error}.
 * Text is JSON in parts of at most 400 bytes (cxPart of cxOf), put back together by cxId.
 */
object FaceLink {
    private const val TAG = "FaceLink"
    val APP_UUID: UUID = UUID.fromString("c145e3ed-7cd5-4ade-9223-dcc6c5c4931f")

    // The face's message keys, as its build numbers them (build/js/message_keys.json). Not simply its
    // package.json order: array keys come first, so `widget[3]` takes 10000..10002 and `cmd`, the first
    // in the list, is 10003. The face's tests/companionkeys.test.js holds these numbers.
    internal const val KEY_CMD: UInt = 10003u
    internal const val KEY_KIND: UInt = 10100u
    internal const val KEY_ID: UInt = 10101u
    internal const val KEY_PART: UInt = 10102u
    internal const val KEY_OF: UInt = 10103u
    internal const val KEY_TEXT: UInt = 10104u

    const val CMD_CX_DOWN = 41   // Billy -> watch (the watch passes it on to the face's phone code)
    const val CMD_CX_UP = 42     // the face's phone code -> watch -> Billy
    const val CMD_CX_IN = 43     // the watch -> the face's phone code: Billy hears it too, so knows its message went on

    const val KIND_HELLO = 1
    const val KIND_HELLO_BACK = 2
    const val KIND_ASK = 3
    const val KIND_ANSWER = 4
    const val KIND_ACK = 5
    const val KIND_SETTINGS = 6   // both ways: the face's settings for Billy's AdaptiveInfo tab (WatchSettings)

    private const val PART_BYTES = 400
    private const val FORGET_PARTS_MS = 120_000L
    private const val OPENED_HELLO_MS = 6_000L      // after the face opens: its phone side needs a moment to start
    private const val PASSED_ON_MS = 1_500L         // the watch hands a part on within this, or it goes again
    private const val ANSWER_TIMEOUT_MS = 75_000L   // questions that read Gmail can take a minute
    private const val PREFS = "billy_face_link"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sending = Mutex()
    private val parts = ConcurrentHashMap<Int, Incoming>()

    // Parts on their way through the watch, by "id:part"; done when the watch is heard passing them on.
    private val passing = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    @Volatile private var hearsPassing = false   // Billy has heard the watch pass something on, this run

    private class Incoming(val of: Int, val at: Long) { val got = arrayOfNulls<String>(of) }

    // ---- the user's choice -------------------------------------------------------------

    /** The user lets the AdaptiveInfo watchface ask their Gemini through Billy (off until they choose). */
    fun isAllowed(context: Context): Boolean = prefs(context).getBoolean("allowed", false)

    fun setAllowed(context: Context, allowed: Boolean) {
        prefs(context).edit().putBoolean("allowed", allowed).apply()
    }

    fun lastAskAt(context: Context): Long = prefs(context).getLong("last_ask", 0L)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---- from the watch ----------------------------------------------------------------

    /** True when this was a message for Billy (CX_UP); the face's other messages aren't Billy's. */
    fun isForBilly(data: PebbleDictionary): Boolean = data.int(KEY_CMD) == CMD_CX_UP

    /** Any message from the face: noted for the connection check, and handled if it's for Billy. */
    fun onAnyMessage(context: Context, data: PebbleDictionary, watch: WatchIdentifier) {
        val mine = isForBilly(data)
        val passedOn = data.int(KEY_CMD) == CMD_CX_IN
        FaceLinkLog.heard(context, forBilly = mine, passedOn = passedOn)
        if (passedOn) {
            hearsPassing = true
            passing.remove("${data.int(KEY_ID)}:${data.int(KEY_PART) ?: 0}")?.complete(Unit)
        }
        if (mine) onMessage(context, data, watch)
    }

    /**
     * The face opened on the watch. It says hello itself; Billy says hello too, in case the face's was
     * lost on the way. The face takes one it didn't ask for the same way.
     */
    fun onOpened(context: Context, watch: WatchIdentifier) {
        val app = context.applicationContext
        PebbleWatchStore(app).saveLastWatch(watch)
        FaceLinkLog.opened(app)
        scope.launch {
            delay(OPENED_HELLO_MS)
            send(app, watch, KIND_HELLO_BACK, ids.incrementAndGet(), hello(app))
        }
    }

    /** "Test now" in Billy's AdaptiveInfo tab: a hello, and how it went ("Success" or the reason). */
    suspend fun test(context: Context): String {
        val app = context.applicationContext
        val watch = PebbleWatchStore(app).lastWatch() ?: return "NoWatch".also { FaceLinkLog.sent(app, it) }
        return send(app, watch, KIND_HELLO_BACK, ids.incrementAndGet(), hello(app))
    }

    private fun onMessage(context: Context, data: PebbleDictionary, watch: WatchIdentifier) {
        val app = context.applicationContext
        val kind = data.int(KEY_KIND) ?: return
        val id = data.int(KEY_ID) ?: return
        val whole = collect(id, data.int(KEY_PART) ?: 0, data.int(KEY_OF) ?: 1, data.text(KEY_TEXT).orEmpty()) ?: return
        val body = runCatching { JSONObject(whole) }.getOrDefault(JSONObject())
        when (kind) {
            KIND_HELLO -> scope.launch { send(app, watch, KIND_HELLO_BACK, id, hello(app)) }
            KIND_SETTINGS -> com.tombo.billyassistant.companion.sync.WatchSettings.receive(
                app, com.tombo.billyassistant.companion.sync.WatchSettings.App.FACE, body,
            )
            KIND_ASK -> scope.launch {
                send(app, watch, KIND_ACK, id, null)
                send(app, watch, KIND_ANSWER, id, answer(app, body.optString("q")))
            }
        }
    }

    private fun collect(id: Int, part: Int, of: Int, text: String): String? {
        val now = System.currentTimeMillis()
        parts.entries.removeIf { now - it.value.at > FORGET_PARTS_MS }
        val count = of.coerceIn(1, 255)
        val entry = parts.getOrPut(id) { Incoming(count, now) }
        if (part !in 0 until entry.of) return null
        entry.got[part] = text
        if (entry.got.any { it == null }) return null
        parts.remove(id)
        return entry.got.joinToString("")
    }

    private fun hello(context: Context): JSONObject {
        val state = when (GeminiAccountBridge.state(context)) {
            GeminiAccountBridge.State.WORKING -> "working"
            GeminiAccountBridge.State.NEEDS_ATTENTION -> "needs_attention"
            GeminiAccountBridge.State.NOT_SIGNED_IN -> "not_signed_in"
            GeminiAccountBridge.State.OFF -> "off"
        }
        return JSONObject()
            .put("v", 1)
            .put("version", UpdateCheck.installedVersionName(context))
            .put("gemini", state)
            .put("allowed", isAllowed(context))
            // Watch Hub link for the face (its own device token); left out when signed out, which unlinks the face.
            .apply { com.tombo.billyassistant.companion.hub.Hub.faceLink(context)?.let { put("hub", com.tombo.billyassistant.companion.hub.Hub.toJson(it)) } }
    }

    private fun answer(context: Context, question: String): JSONObject {
        if (!isAllowed(context)) return JSONObject().put("error", "Billy Companion isn't set to share your Gemini with the watchface (Billy Companion, Your Gemini account).")
        if (question.isBlank()) return JSONObject().put("error", "No question.")
        prefs(context).edit().putLong("last_ask", System.currentTimeMillis()).apply()
        return when (val reply = GeminiAccountBridge.ask(context, question, ANSWER_TIMEOUT_MS, forget = true)) {
            is GeminiAccountBridge.Reply.Answer -> JSONObject().put("text", reply.text)
            is GeminiAccountBridge.Reply.Failed -> JSONObject().put(
                "error",
                if (reply.reason == "signed_out") GeminiAccountBridge.NEEDS_SIGN_IN else reply.reason,
            )
        }
    }

    // ---- to the watch -------------------------------------------------------------------

    private val ids = java.util.concurrent.atomic.AtomicInteger((System.currentTimeMillis() % 1_000_000).toInt() + 1)

    /** A settings message for the face (WatchSettings); it only arrives while the face is on the watch. */
    fun sendSettings(context: Context, msg: JSONObject) {
        val app = context.applicationContext
        val watch = PebbleWatchStore(app).lastWatch() ?: return
        scope.launch { send(app, watch, KIND_SETTINGS, ids.incrementAndGet(), msg) }
    }

    /** Sends [body] in parts. Returns "Success", or the name of what went wrong. */
    private suspend fun send(context: Context, watch: WatchIdentifier, kind: Int, id: Int, body: JSONObject?): String {
        val chunks = if (body == null) listOf("") else cut(body.toString(), PART_BYTES)
        val result = sending.withLock {
            val sender = DefaultPebbleSender(context)
            try {
                var last = FaceLinkLog.OK
                for ((i, chunk) in chunks.withIndex()) {
                    val payload = mutableMapOf<UInt, PebbleDictionaryItem>(
                        KEY_CMD to PebbleDictionaryItem.Int32(CMD_CX_DOWN),
                        KEY_KIND to PebbleDictionaryItem.Int32(kind),
                        KEY_ID to PebbleDictionaryItem.Int32(id),
                        KEY_PART to PebbleDictionaryItem.Int32(i),
                        KEY_OF to PebbleDictionaryItem.Int32(chunks.size),
                    )
                    if (chunk.isNotEmpty()) payload[KEY_TEXT] = PebbleDictionaryItem.Text(chunk)
                    last = sendPart(sender, watch, payload, "$id:$i")
                    if (last != FaceLinkLog.OK) break   // the face will ask again
                }
                last
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.javaClass.simpleName
            } finally {
                sender.close()
            }
        }
        if (result != FaceLinkLog.OK) Log.d(TAG, "Sending to the watchface failed: $result")
        FaceLinkLog.sent(context, result)
        return result
    }

    /**
     * One part, up to three times. The watch holds only a few messages while passing them on and drops
     * the rest, so the next part waits until this one is heard going on (once Billy hears that at all).
     */
    private suspend fun sendPart(sender: DefaultPebbleSender, watch: WatchIdentifier, payload: PebbleDictionary, key: String): String {
        var last = "NoAnswer"
        for (attempt in 1..3) {
            val passed = CompletableDeferred<Unit>()
            passing[key] = passed
            last = resultName(sender.sendDataToPebble(APP_UUID, payload, listOf(watch))?.values?.toList())
            if (last != FaceLinkLog.OK) {
                passing.remove(key)
                delay(300L * attempt)
                continue
            }
            val heard = withTimeoutOrNull(PASSED_ON_MS) { passed.await() } != null
            passing.remove(key)
            if (heard || !hearsPassing) return last
        }
        return last
    }

    /** "Success" when every watch took it, else the first failure's name. */
    private fun resultName(results: List<TransmissionResult>?): String =
        if (results.isNullOrEmpty()) "NoAnswer"
        else results.firstOrNull { it !is TransmissionResult.Success }?.javaClass?.simpleName ?: FaceLinkLog.OK

    /** Cuts [text] into parts of at most [maxBytes] UTF-8 bytes, never inside a character. */
    fun cut(text: String, maxBytes: Int): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val n = Character.charCount(cp)
            val b = when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            if (bytes + b > maxBytes) { out += cur.toString(); cur.setLength(0); bytes = 0 }
            cur.appendCodePoint(cp)
            bytes += b
            i += n
        }
        if (cur.isNotEmpty() || out.isEmpty()) out += cur.toString()
        return out
    }

    private fun PebbleDictionary.int(key: UInt): Int? = when (val v = this[key]) {
        is PebbleDictionaryItem.Int32 -> v.value
        is PebbleDictionaryItem.UInt8 -> v.value.toInt()
        is PebbleDictionaryItem.UInt16 -> v.value.toInt()
        is PebbleDictionaryItem.UInt32 -> v.value.toInt()
        else -> null
    }

    private fun PebbleDictionary.text(key: UInt): String? = (this[key] as? PebbleDictionaryItem.Text)?.value
}
