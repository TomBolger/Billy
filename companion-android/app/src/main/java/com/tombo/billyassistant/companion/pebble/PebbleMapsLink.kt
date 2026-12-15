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
 * Pebble Maps (github.com/TomBolger/PebbleMaps), optional. After Billy starts Google Maps navigation it
 * opens Pebble Maps on the watch and sends it the same place (CMD_GO, Pebble Maps 1.26+), so the
 * watch navigates to exactly where the phone does. It waits a few seconds first so Billy's answer
 * stays on the watch long enough to read. If Pebble Maps isn't installed, nothing happens.
 */
object PebbleMapsLink {
    private const val TAG = "PebbleMapsLink"
    val APP_UUID: UUID = UUID.fromString("cce60bc9-e29f-4988-a83b-b4652291650d")
    // Pebble Maps' message keys (its package.json order: cmd, seq, idx, mode, text...)
    private const val KEY_CMD: UInt = 10000u
    private const val KEY_MODE: UInt = 10003u
    private const val KEY_TEXT: UInt = 10004u
    private const val CMD_GO = 31
    private const val SEP = '\u001f'
    private const val MAX_TEXT_BYTES = 150
    private const val READ_ANSWER_MS = 4_000L
    private const val OPEN_MS = 2_500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** mode: 0 drive, 1 walk, 2 bike, 3 transit. */
    fun go(context: Context, place: ResolvedPlace, mode: Int) {
        val app = context.applicationContext
        val text = pack(place)
        scope.launch {
            delay(READ_ANSWER_MS)
            val sender = DefaultPebbleSender(app)
            try {
                val watch = PebbleWatchStore(app).lastWatch()
                val watches = watch?.let { listOf(it) }
                if (watches == null) sender.startAppOnTheWatch(APP_UUID) else sender.startAppOnTheWatch(APP_UUID, watches)
                val payload = mapOf(
                    KEY_CMD to PebbleDictionaryItem.Int32(CMD_GO),
                    KEY_MODE to PebbleDictionaryItem.Int32(mode.coerceIn(0, 3)),
                    KEY_TEXT to PebbleDictionaryItem.Text(text),
                )
                // The app needs a moment to open; the watch ignores repeats of the same place.
                for (attempt in 1..4) {
                    delay(OPEN_MS)
                    val results = if (watches == null) sender.sendDataToPebble(APP_UUID, payload) else sender.sendDataToPebble(APP_UUID, payload, watches)
                    if (!results.isNullOrEmpty() && results.values.all { it is TransmissionResult.Success }) {
                        Log.d(TAG, "Sent the destination to Pebble Maps (attempt $attempt)")
                        return@launch
                    }
                }
                Log.d(TAG, "Pebble Maps did not take the destination (not installed, or older than 1.26)")
            } catch (e: Exception) {
                Log.d(TAG, "Pebble Maps link failed: ${e.message}")
            } finally {
                sender.close()
            }
        }
    }

    /** name, lat, lng, place id, address; separated by 0x1F; at most 150 bytes (the address is cut). */
    internal fun pack(place: ResolvedPlace): String {
        fun clean(s: String, n: Int) = s.replace('\u001e', ' ').replace(SEP, ' ').take(n)
        val head = listOf(
            clean(place.name, 48),
            String.format(Locale.US, "%.6f", place.latitude),
            String.format(Locale.US, "%.6f", place.longitude),
            clean(place.placeId, 40),
        ).joinToString(SEP.toString())
        val room = MAX_TEXT_BYTES - head.toByteArray(Charsets.UTF_8).size - 1
        var address = clean(place.address, maxOf(0, room))
        while (address.isNotEmpty() && address.toByteArray(Charsets.UTF_8).size > room) {
            address = address.dropLast(1)
        }
        return head + SEP + address
    }
}
