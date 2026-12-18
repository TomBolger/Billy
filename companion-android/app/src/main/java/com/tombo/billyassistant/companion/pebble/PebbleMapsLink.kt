package com.tombo.billyassistant.companion.pebble

import android.content.Context
import android.util.Log
import com.tombo.billyassistant.companion.google.ResolvedPlace
import io.rebble.pebblekit2.client.DefaultPebbleSender
import io.rebble.pebblekit2.common.model.PebbleDictionaryItem
import io.rebble.pebblekit2.common.model.TransmissionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

/**
 * Pebble Maps (github.com/TomBolger/PebbleMaps), optional. Billy sends it places to navigate to
 * (CMD_GO, Pebble Maps 1.26+) and, for Mirror mode (1.27+), Google Maps' live directions and
 * "navigation ended" (CMD_MIRROR). Pebble Maps' own notes for Billy come back through the watch
 * (CMD_RELAY_OUT, see [com.tombo.billyassistant.companion.navigation.MirrorBridge]).
 * If Pebble Maps isn't installed, nothing happens.
 */
object PebbleMapsLink {
    private const val TAG = "PebbleMapsLink"
    val APP_UUID: UUID = UUID.fromString("cce60bc9-e29f-4988-a83b-b4652291650d")

    // Pebble Maps' message keys (its package.json order: cmd, seq, idx, mode, text, ...)
    const val KEY_CMD: UInt = 10000u
    const val KEY_IDX: UInt = 10002u     // CMD_RELAY_OUT carries Pebble Maps' flags here
    const val KEY_MODE: UInt = 10003u
    const val KEY_TEXT: UInt = 10004u
    const val KEY_NUM: UInt = 10008u
    const val KEY_FLAGS: UInt = 10019u

    const val CMD_GO = 31
    const val CMD_MIRROR = 32
    const val CMD_RELAY_OUT = 34

    // CMD_GO flags (Pebble Maps src/pkjs/protocol.js GO_FLAG)
    const val GO_PHONE_NAV = 1
    const val GO_BILLY = 2
    const val GO_NO_MIRROR = 4
    const val GO_FOLLOW = 8

    // CMD_MIRROR num
    const val MIRROR_GUIDE = 1
    const val MIRROR_ENDED = 2
    const val MIRROR_HUB = 3      // Watch Hub link: url 0x1F token; empty text unlinks (Pebble Maps `hosted`)
    const val MIRROR_SETTINGS = 4 // settings for Pebble Maps (WatchSettings), JSON in parts

    // CMD_RELAY_OUT num (from Pebble Maps)
    const val RELAY_PREFS = 1
    const val RELAY_NAVIGATE = 2
    const val RELAY_STOPPED = 3
    const val RELAY_SETTINGS = 4  // Pebble Maps' settings for Billy's Maps tab, JSON in parts

    // Settings messages travel in parts: text at most PART_BYTES, mode = part index, flags = id * 256 + count.
    private const val PART_BYTES = 110
    private const val PART_GAP_MS = 200L
    private val partIds = java.util.concurrent.atomic.AtomicInteger((System.currentTimeMillis() % 1_000_000).toInt() + 1)
    private val incoming = com.tombo.billyassistant.companion.sync.Parts()

    const val SEP = '\u001f'
    private const val MAX_TEXT_BYTES = 150
    private const val READ_ANSWER_MS = 4_000L
    private const val OPEN_FIRST_MS = 800L
    private const val OPEN_MS = 1_500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Travel mode for Pebble Maps: 0 drive, 1 walk, 2 bike, 3 transit. */
    fun modeOf(travelMode: String): Int = when (travelMode.lowercase(Locale.US)) {
        "walk", "walking" -> 1
        "bicycle", "bike", "bicycling" -> 2
        "transit" -> 3
        else -> 0
    }

    fun modeName(mode: Int): String = when (mode) {
        1 -> "walk"
        2 -> "bicycle"
        3 -> "transit"
        else -> "drive"
    }

    /**
     * Opens Pebble Maps on the watch and navigates to [packed] (see [pack]). [waitForAnswer] leaves
     * Billy's answer on the watch long enough to read first.
     */
    fun go(context: Context, packed: String, mode: Int, flags: Int, waitForAnswer: Boolean = true, onDelivered: (() -> Unit)? = null) {
        val payload = mapOf(
            KEY_CMD to PebbleDictionaryItem.Int32(CMD_GO),
            KEY_MODE to PebbleDictionaryItem.Int32(mode.coerceIn(0, 3)),
            KEY_TEXT to PebbleDictionaryItem.Text(packed),
            KEY_FLAGS to PebbleDictionaryItem.Int32(flags),
        )
        openAndSend(context.applicationContext, payload, if (waitForAnswer) READ_ANSWER_MS else 0L, onDelivered)
    }

    fun go(context: Context, place: ResolvedPlace, mode: Int, flags: Int = GO_BILLY, waitForAnswer: Boolean = true) =
        go(context, pack(place), mode, flags, waitForAnswer)

    /** Google Maps' current directions for the watch: instruction, distance to it, "12 min · 3 mi", arrival (epoch s). */
    fun guide(context: Context, instruction: String, distance: String, remaining: String, arriveEpochSec: Long) {
        val text = fit(listOf(instruction.take(80), distance.take(16), remaining.take(40), arriveEpochSec.toString()))
        sendToRunning(
            context.applicationContext,
            mapOf(
                KEY_CMD to PebbleDictionaryItem.Int32(CMD_MIRROR),
                KEY_NUM to PebbleDictionaryItem.Int32(MIRROR_GUIDE),
                KEY_TEXT to PebbleDictionaryItem.Text(text),
            ),
        )
    }

    /** Google Maps stopped navigating: the watch ends the mirrored trip too. */
    fun ended(context: Context) {
        sendToRunning(
            context.applicationContext,
            mapOf(
                KEY_CMD to PebbleDictionaryItem.Int32(CMD_MIRROR),
                KEY_NUM to PebbleDictionaryItem.Int32(MIRROR_ENDED),
            ),
        )
    }

    /**
     * Hands Pebble Maps its Watch Hub link (or an empty one to unlink). Pebble Maps only hears it
     * while it's open, so this is tried again each time Pebble Maps reports in, until it took this
     * exact link. Never sent to people who never signed in to the hub.
     */
    fun sendHub(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        val link = com.tombo.billyassistant.companion.hub.Hub.mapsLink(app)
        val text = link?.let { it.url.trimEnd('/') + SEP + it.token }.orEmpty()
        val prefs = app.getSharedPreferences("billy_hub_maps", Context.MODE_PRIVATE)
        val sig = if (text.isEmpty()) "" else java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }.take(16)
        if (!prefs.contains("sent") && text.isEmpty()) return
        if (!force && prefs.getString("sent", null) == sig) return
        if (text.toByteArray(Charsets.UTF_8).size > 118) {
            Log.d(TAG, "Hub link too long for Pebble Maps")
            return
        }
        scope.launch {
            val sender = DefaultPebbleSender(app)
            try {
                val payload = mapOf(
                    KEY_CMD to PebbleDictionaryItem.Int32(CMD_MIRROR),
                    KEY_NUM to PebbleDictionaryItem.Int32(MIRROR_HUB),
                    KEY_TEXT to PebbleDictionaryItem.Text(text),
                )
                val watches = PebbleWatchStore(app).lastWatch()?.let { listOf(it) }
                val results = if (watches == null) sender.sendDataToPebble(APP_UUID, payload) else sender.sendDataToPebble(APP_UUID, payload, watches)
                if (!results.isNullOrEmpty() && results.values.all { it is TransmissionResult.Success }) {
                    prefs.edit().putString("sent", sig).apply()
                }
            } catch (e: Exception) {
                Log.d(TAG, "Pebble Maps hub link failed: ${e.message}")
            } finally {
                sender.close()
            }
        }
    }

    /** A settings message for Pebble Maps (WatchSettings); it only arrives while Pebble Maps is open. */
    fun sendSettings(context: Context, msg: org.json.JSONObject) {
        val app = context.applicationContext
        val parts = FaceLink.cut(msg.toString(), PART_BYTES)
        if (parts.size > 255) return
        val id = (partIds.incrementAndGet() % 8_000_000) + 1
        scope.launch {
            val sender = DefaultPebbleSender(app)
            try {
                val watches = PebbleWatchStore(app).lastWatch()?.let { listOf(it) }
                parts.forEachIndexed { i, part ->
                    if (i > 0) delay(PART_GAP_MS)
                    val payload = mapOf(
                        KEY_CMD to PebbleDictionaryItem.Int32(CMD_MIRROR),
                        KEY_NUM to PebbleDictionaryItem.Int32(MIRROR_SETTINGS),
                        KEY_MODE to PebbleDictionaryItem.Int32(i),
                        KEY_FLAGS to PebbleDictionaryItem.Int32(id * 256 + parts.size),
                        KEY_TEXT to PebbleDictionaryItem.Text(part),
                    )
                    val results = if (watches == null) sender.sendDataToPebble(APP_UUID, payload) else sender.sendDataToPebble(APP_UUID, payload, watches)
                    if (results.isNullOrEmpty() || !results.values.all { it is TransmissionResult.Success }) {
                        Log.d(TAG, "Pebble Maps isn't open; its settings change waits until it is")
                        return@launch
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Pebble Maps settings failed: ${e.message}")
            } finally {
                sender.close()
            }
        }
    }

    /** One part of a settings message from Pebble Maps (CMD_RELAY_OUT, num RELAY_SETTINGS). */
    fun onSettingsPart(context: Context, text: String, part: Int, flags: Int) {
        val whole = incoming.add(flags / 256, part, flags % 256, text) ?: return
        val msg = runCatching { org.json.JSONObject(whole) }.getOrNull() ?: return
        com.tombo.billyassistant.companion.sync.WatchSettings.receive(
            context, com.tombo.billyassistant.companion.sync.WatchSettings.App.MAPS, msg,
        )
    }

    private fun openAndSend(app: Context, payload: Map<UInt, PebbleDictionaryItem>, delayMs: Long, onDelivered: (() -> Unit)? = null) {
        scope.launch {
            if (delayMs > 0) delay(delayMs)
            val sender = DefaultPebbleSender(app)
            try {
                val watches = PebbleWatchStore(app).lastWatch()?.let { listOf(it) }
                if (watches == null) sender.startAppOnTheWatch(APP_UUID) else sender.startAppOnTheWatch(APP_UUID, watches)
                // The app needs a moment to open (less if it's already open); the watch ignores repeats
                // of the same place. Short tries first, so an open app gets it at once.
                for (attempt in 1..8) {
                    delay(if (attempt == 1) OPEN_FIRST_MS else OPEN_MS)
                    val results = if (watches == null) sender.sendDataToPebble(APP_UUID, payload) else sender.sendDataToPebble(APP_UUID, payload, watches)
                    if (!results.isNullOrEmpty() && results.values.all { it is TransmissionResult.Success }) {
                        Log.d(TAG, "Pebble Maps took it (attempt $attempt)")
                        onDelivered?.let { delay(300); it() }
                        return@launch
                    }
                }
                Log.d(TAG, "Pebble Maps did not answer (not installed, or too old)")
            } catch (e: Exception) {
                Log.d(TAG, "Pebble Maps link failed: ${e.message}")
            } finally {
                sender.close()
            }
        }
    }

    /** For messages that only matter while Pebble Maps is open (it doesn't get opened for them). */
    private fun sendToRunning(app: Context, payload: Map<UInt, PebbleDictionaryItem>) {
        scope.launch {
            val sender = DefaultPebbleSender(app)
            try {
                val watches = PebbleWatchStore(app).lastWatch()?.let { listOf(it) }
                if (watches == null) sender.sendDataToPebble(APP_UUID, payload) else sender.sendDataToPebble(APP_UUID, payload, watches)
            } catch (e: Exception) {
                Log.d(TAG, "Pebble Maps message failed: ${e.message}")
            } finally {
                sender.close()
            }
        }
    }

    /** name, lat, lng, place id, address; separated by 0x1F; at most 150 bytes (the address is cut). */
    fun pack(place: ResolvedPlace): String = pack(
        place.name,
        String.format(Locale.US, "%.6f", place.latitude),
        String.format(Locale.US, "%.6f", place.longitude),
        place.placeId,
        place.address,
    )

    /** A place Pebble Maps looks up itself (no coordinates). */
    fun packQuery(name: String): String = pack(name, "", "", "", name)

    private fun pack(name: String, lat: String, lng: String, placeId: String, address: String): String {
        val head = listOf(clean(name, 48), lat, lng, clean(placeId, 40)).joinToString(SEP.toString())
        val room = MAX_TEXT_BYTES - head.toByteArray(Charsets.UTF_8).size - 1
        return head + SEP + cutBytes(clean(address, maxOf(0, room)), room)
    }

    /** Parses Pebble Maps' packed place (its go.js): name, lat, lng, place id, address. */
    fun unpack(text: String): ResolvedPlace? {
        val f = text.split(SEP)
        val name = f.getOrNull(0).orEmpty().trim()
        val lat = f.getOrNull(1)?.toDoubleOrNull()
        val lng = f.getOrNull(2)?.toDoubleOrNull()
        if (lat == null || lng == null || lat !in -90.0..90.0 || lng !in -180.0..180.0) return null
        return ResolvedPlace(
            placeId = f.getOrNull(3).orEmpty().trim(),
            name = name.ifBlank { "Destination" },
            address = f.getOrNull(4).orEmpty().trim(),
            latitude = lat,
            longitude = lng,
        )
    }

    private fun fit(fields: List<String>): String {
        val cleaned = fields.map { clean(it, 200) }
        var text = cleaned.joinToString(SEP.toString())
        if (text.toByteArray(Charsets.UTF_8).size <= MAX_TEXT_BYTES) return text
        val rest = cleaned.drop(1).joinToString(SEP.toString())
        val room = MAX_TEXT_BYTES - rest.toByteArray(Charsets.UTF_8).size - 1
        text = cutBytes(cleaned[0], maxOf(0, room)) + SEP + rest
        return text
    }

    private fun clean(s: String, n: Int) = s.replace('\u001e', ' ').replace(SEP, ' ').take(n)

    private fun cutBytes(s: String, max: Int): String {
        var out = s
        while (out.isNotEmpty() && out.toByteArray(Charsets.UTF_8).size > max) out = out.dropLast(1)
        return out
    }
}
