package com.tombo.billyassistant.companion.navigation

import android.app.Notification
import android.content.Context
import android.service.notification.StatusBarNotification
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Reads Google Maps' turn-by-turn notification (the one it shows while navigating): the next
 * instruction, how far away it is, and the time and distance left. Google words it a few different
 * ways, so each line is recognised by what it looks like, not by its position.
 */
object GoogleMapsNav {
    const val PACKAGE = "com.google.android.apps.maps"

    data class Guidance(
        val instruction: String,
        val distance: String,
        val remaining: String,
        val arriveEpochSec: Long,
    ) {
        val key get() = "$instruction|$distance|$remaining"
    }

    private val DISTANCE = Regex("""^\s*\d+(?:[.,]\d+)?\s*(?:mi|miles?|ft|feet|km|m|meters?|metres?|yd|yards?)\s*$""", RegexOption.IGNORE_CASE)
    private val DISTANCE_ANYWHERE = Regex("""\b\d+(?:[.,]\d+)?\s*(?:mi|ft|km|m|yd)\b""", RegexOption.IGNORE_CASE)
    private val DURATION = Regex("""\b\d+\s*(?:min|mins|minutes|hr|hrs|hours?|h)\b""", RegexOption.IGNORE_CASE)
    private val CLOCK = Regex("""\b(\d{1,2}):(\d{2})\s*([AaPp]\.?[Mm]\.?)?""")
    private val ETA_WORD = Regex("""\b(ETA|arrival|arrive|arriving)\b""", RegexOption.IGNORE_CASE)

    /** True for Google Maps' navigation notification (not its other ongoing ones, such as location sharing). */
    fun isNavigation(sbn: StatusBarNotification): Boolean {
        if (sbn.packageName != PACKAGE) return false
        val n = sbn.notification ?: return false
        if (n.category == "navigation") return true   // Notification.CATEGORY_NAVIGATION (Android 9+)
        val channel = n.channelId.orEmpty().lowercase(Locale.US)
        return n.flags and Notification.FLAG_ONGOING_EVENT != 0 && ("nav" in channel || "guidance" in channel)
    }

    /** The lines Google Maps put in the notification. */
    fun lines(sbn: StatusBarNotification): List<String> {
        val e = sbn.notification?.extras ?: return emptyList()
        return listOf(
            Notification.EXTRA_TITLE, Notification.EXTRA_TITLE_BIG, Notification.EXTRA_TEXT,
            Notification.EXTRA_BIG_TEXT, Notification.EXTRA_SUB_TEXT, Notification.EXTRA_INFO_TEXT,
            Notification.EXTRA_SUMMARY_TEXT,
        ).mapNotNull { key -> e.getCharSequence(key)?.toString()?.replace(Regex("""[    ]"""), " ")?.trim() }
            .filter { it.isNotBlank() }
            .distinct()
    }

    fun parse(lines: List<String>, now: ZonedDateTime = ZonedDateTime.now()): Guidance? {
        if (lines.isEmpty()) return null
        // Lines Google sometimes joins with " · " or a newline are split so each part is judged on its own.
        val parts = lines.flatMap { line -> line.split('\n').map { it.trim() } }.filter { it.isNotBlank() }
        val remainingLine = parts.firstOrNull { DURATION.containsMatchIn(it) && (DISTANCE_ANYWHERE.containsMatchIn(it) || ETA_WORD.containsMatchIn(it) || CLOCK.containsMatchIn(it)) }
            ?: parts.firstOrNull { ETA_WORD.containsMatchIn(it) }
            ?: parts.firstOrNull { DURATION.containsMatchIn(it) && it.length < 40 }
        var distance = parts.firstOrNull { DISTANCE.matches(it) }.orEmpty()
        val candidates = parts.filter { it != remainingLine && it != distance }
        // The instruction: the longest remaining line with words in it
        var instruction = candidates.filter { it.any(Char::isLetter) }.maxByOrNull { it.length }.orEmpty()
        if (distance.isEmpty()) {
            // "500 ft · Turn right onto Main St" or "In 500 ft, turn right"
            val m = DISTANCE_ANYWHERE.find(instruction)
            if (m != null && (m.range.first < 6)) {
                distance = m.value
                instruction = instruction.removeRange(m.range).trim().trimStart('·', '-', ',', ' ').trim()
                instruction = instruction.removePrefix("In ").removePrefix("in ").trimStart(',', ' ')
            }
        }
        if (instruction.isBlank() && distance.isBlank()) return null
        return Guidance(
            instruction = instruction.replaceFirstChar { it.uppercase() },
            distance = distance,
            remaining = remainingLine.orEmpty().replace(Regex("""\s*\bETA\b\s*"""), " ").trim().replace(Regex("""\s{2,}"""), " "),
            arriveEpochSec = arrival(remainingLine.orEmpty(), now),
        )
    }

    /** Arrival time from "10:45 AM", or now + "12 min" / "1 hr 5 min"; 0 when the line says neither. */
    internal fun arrival(line: String, now: ZonedDateTime): Long {
        CLOCK.find(line)?.let { m ->
            var hour = m.groupValues[1].toInt()
            val minute = m.groupValues[2].toInt()
            val ampm = m.groupValues[3].lowercase(Locale.US).replace(".", "")
            if (ampm == "pm" && hour < 12) hour += 12
            if (ampm == "am" && hour == 12) hour = 0
            if (hour in 0..23 && minute in 0..59) {
                var at = ZonedDateTime.of(LocalDate.from(now), LocalTime.of(hour, minute), now.zone)
                if (at.isBefore(now.minusMinutes(5))) at = at.plusDays(1)
                return at.toEpochSecond()
            }
        }
        val hours = Regex("""(\d+)\s*(?:hr|hrs|hours?|h)\b""", RegexOption.IGNORE_CASE).find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0
        val minutes = Regex("""(\d+)\s*(?:min|mins|minutes)\b""", RegexOption.IGNORE_CASE).find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0
        if (hours == 0L && minutes == 0L) return 0
        return now.plusMinutes(hours * 60 + minutes).toEpochSecond()
    }

    // ---- debugging: what Google Maps last showed, for "Save Billy's last answer" -------------------

    fun lastSeenFile(context: Context) = File(context.applicationContext.filesDir, "google-maps-navigation.txt")

    fun remember(context: Context, sbn: StatusBarNotification, lines: List<String>, parsed: Guidance?) {
        runCatching {
            val stamp = ZonedDateTime.now(ZoneId.systemDefault()).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
            val n = sbn.notification
            lastSeenFile(context).writeText(
                "seen: $stamp\ncategory: ${n?.category}\nchannel: ${n?.channelId}\nongoing: ${(n?.flags ?: 0) and Notification.FLAG_ONGOING_EVENT != 0}\n" +
                    "lines:\n" + lines.joinToString("\n") { "  $it" } +
                    "\nread as: " + (parsed?.let { "instruction=\"${it.instruction}\" distance=\"${it.distance}\" remaining=\"${it.remaining}\" arrive=${it.arriveEpochSec}" } ?: "nothing usable") + "\n",
            )
        }
    }
}
