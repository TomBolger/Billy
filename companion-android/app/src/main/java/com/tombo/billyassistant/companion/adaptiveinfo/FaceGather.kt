package com.tombo.billyassistant.companion.adaptiveinfo

import android.content.Context
import com.tombo.billyassistant.companion.agent.GeminiClient
import com.tombo.billyassistant.companion.agent.GeminiTextResult
import com.tombo.billyassistant.companion.agent.tools.currentAndroidLocation
import com.tombo.billyassistant.companion.auth.GoogleAccessTokenProvider
import com.tombo.billyassistant.companion.google.GoogleCalendarApiTools
import com.tombo.billyassistant.companion.google.GoogleCalendarResult
import com.tombo.billyassistant.companion.google.GoogleGmailApiTools
import com.tombo.billyassistant.companion.google.GoogleGmailResult
import com.tombo.billyassistant.companion.google.GoogleMapsPlatformApiTools
import com.tombo.billyassistant.companion.google.GoogleMapsPlatformResult
import com.tombo.billyassistant.companion.google.GoogleTasksApiTools
import com.tombo.billyassistant.companion.google.GoogleTasksResult
import com.tombo.billyassistant.companion.settings.CompanionSettings
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Billy gathers for the AdaptiveInfo watchface. Billy has the person's Google account signed in on the
 * phone, so it reads their Gmail, Calendar and Tasks itself, has Gemini (their key) pick out what
 * matters on the watch in the next two days, pins each place on Google Maps (their Maps key) and works
 * out when to leave. It sends one report to the face's relay, saying which of the three it reached:
 * while the report is fresh, the face doesn't ask its own Gemini about email or calendar.
 *
 * Only the short items go to the relay, never mail text or tokens. Without a link, nothing runs.
 */
class FaceGather(
    private val context: Context,
    private val settings: CompanionSettings,
    private val tokenProvider: GoogleAccessTokenProvider = GoogleAccessTokenProvider(context),
    private val gemini: GeminiClient = GeminiClient(),
) {
    data class Outcome(val ok: Boolean, val summary: String, val coverage: Map<String, String>, val saved: Int)

    fun run(now: Long = System.currentTimeMillis()): Outcome {
        val link = AdaptiveInfoLink { settings.adaptiveInfoUrl }
        if (!link.configured()) return Outcome(false, "Add the AdaptiveInfo connector link first.", emptyMap(), 0)
        if (settings.geminiApiKey.isBlank()) return Outcome(false, "Add your Gemini API key first.", emptyMap(), 0)

        val coverage = linkedMapOf<String, String>()
        val mail = readMail(coverage)
        val events = readCalendar(now, coverage)
        val tasks = readTasks(now, coverage)
        val reached = coverage.filterValues { it == "ok" }.keys
        if (reached.isEmpty()) {
            link.ingest(report(now, coverage, JSONArray()))   // so the face knows to keep asking itself
            return Outcome(false, "Billy couldn't read Gmail, Calendar or Tasks: ${describe(coverage)}. Grant access under Google account.", coverage, 0)
        }

        val before = earlier(link)
        val prompt = prompt(now, mail, events, tasks, before)
        val text = when (val r = gemini.generateText(prompt, settings.geminiApiKey)) {
            is GeminiTextResult.Passed -> r.text
            is GeminiTextResult.Failed -> return Outcome(false, "Gemini: ${r.reason}", coverage, 0)
        }
        val raw = jsonIn(text)?.optJSONArray("items")
            ?: return Outcome(false, "Gemini's answer had no list in it.", coverage, 0)

        val items = JSONArray()
        val here = runCatching { currentAndroidLocation(context) }.getOrNull()
        val maps = GoogleMapsPlatformApiTools { settings.googleMapsApiKey }
        var pinned = 0
        for (i in 0 until minOf(raw.length(), MAX_ITEMS)) {
            val x = raw.optJSONObject(i) ?: continue
            val item = clean(x, reached) ?: continue
            val placeName = x.optString("place").trim()
            if (placeName.isNotBlank() && !item.optBoolean("done")) {
                val exact = if (settings.googleMapsApiKey.isNotBlank() && pinned < MAX_PINS) {
                    pinned++
                    maps.resolvePlace(placeName, here?.latitude, here?.longitude)
                } else null
                item.put(
                    "place",
                    if (exact != null) JSONObject().put("name", exact.name.take(60)).put("lat", exact.latitude).put("lon", exact.longitude)
                    else JSONObject().put("name", placeName.take(60)),
                )
                if (exact != null && here != null && item.optString("about").startsWith("trip:")) {
                    leaveBy(maps, here.latitude, here.longitude, exact.address.ifBlank { "${exact.latitude},${exact.longitude}" }, item, now)
                }
            }
            items.put(item)
        }
        val r = link.ingest(report(now, coverage, items))
        if (r.has("error")) return Outcome(false, r.optString("error"), coverage, 0)
        val saved = r.optInt("saved", 0)
        val said = if (r.optBoolean("same")) "nothing new" else "$saved saved" + (r.optInt("retired", 0).takeIf { it > 0 }?.let { ", $it done" } ?: "")
        return Outcome(true, "Read ${describe(coverage)}: ${items.length()} things for the watch, $said.", coverage, saved)
    }

    // ---- reading -------------------------------------------------------------------------------

    private fun readMail(coverage: MutableMap<String, String>): JSONArray {
        val gmail = GoogleGmailApiTools(tokenProvider)
        val seen = mutableSetOf<String>()
        val out = JSONArray()
        var state = "failed"
        for (q in MAIL_QUERIES) {
            when (val r = gmail.searchMessages(q, 10)) {
                is GoogleGmailResult.Success -> {
                    state = "ok"
                    val list = r.payload.optJSONArray("messages") ?: JSONArray()
                    for (i in 0 until list.length()) {
                        val m = list.optJSONObject(i) ?: continue
                        if (seen.add(m.optString("id"))) {
                            out.put(JSONObject().put("from", m.optString("from").take(80)).put("subject", m.optString("subject").take(120))
                                .put("date", m.optString("date").take(40)).put("snippet", m.optString("snippet").take(220)))
                        }
                    }
                }
                is GoogleGmailResult.NeedsScope -> { coverage["gmail"] = "no access"; return out }
                else -> Unit
            }
        }
        coverage["gmail"] = state
        return out
    }

    private fun readCalendar(now: Long, coverage: MutableMap<String, String>): JSONArray {
        val out = JSONArray()
        when (val r = GoogleCalendarApiTools(tokenProvider).listEvents(now - HOUR, now + AHEAD, 30)) {
            is GoogleCalendarResult.Success -> {
                coverage["calendar"] = "ok"
                val list = r.payload.optJSONArray("events") ?: JSONArray()
                for (i in 0 until list.length()) {
                    val e = list.optJSONObject(i) ?: continue
                    out.put(JSONObject().put("title", e.optString("summary").take(100)).put("where", e.optString("location").take(160))
                        .put("start", iso(e.optLong("start_millis"))).put("end", iso(e.optLong("end_millis")))
                        .put("all_day", e.optBoolean("all_day")).put("notes", e.optString("description").take(200))
                        .put("guests", e.optJSONArray("attendees")?.length() ?: 0))
                }
            }
            is GoogleCalendarResult.NeedsScope -> coverage["calendar"] = "no access"
            else -> coverage["calendar"] = "failed"
        }
        return out
    }

    private fun readTasks(now: Long, coverage: MutableMap<String, String>): JSONArray {
        val out = JSONArray()
        when (val r = GoogleTasksApiTools(tokenProvider).listTasks(showCompleted = false, dueMaxMillis = now + AHEAD, maxResults = 20)) {
            is GoogleTasksResult.Success -> {
                coverage["tasks"] = "ok"
                val list = r.payload.optJSONArray("tasks") ?: JSONArray()
                for (i in 0 until list.length()) {
                    val t = list.optJSONObject(i) ?: continue
                    out.put(JSONObject().put("title", t.optString("title").take(100)).put("due", t.optString("due")).put("notes", t.optString("notes").take(160)))
                }
            }
            is GoogleTasksResult.NeedsScope -> coverage["tasks"] = "no access"
            else -> coverage["tasks"] = "failed"
        }
        return out
    }

    /** What Billy said last time, so the same things keep their keys and finished ones end. */
    private fun earlier(link: AdaptiveInfoLink): JSONArray {
        val all = link.call("get_knowledge").optJSONArray("items") ?: return JSONArray()
        val mine = JSONArray()
        for (i in 0 until all.length()) {
            val it = all.optJSONObject(i) ?: continue
            if (it.optString("by") == COLLECTOR && it.optString("about") != "nav:billy") {
                mine.put(JSONObject().put("about", it.optString("about")).put("title", it.optString("title")))
            }
        }
        return mine
    }

    // ---- asking Gemini ---------------------------------------------------------------------------

    private fun prompt(now: Long, mail: JSONArray, events: JSONArray, tasks: JSONArray, before: JSONArray): String {
        val zone = ZoneId.systemDefault()
        val stamp = DateTimeFormatter.ofPattern("EEE yyyy-MM-dd HH:mm xxx").format(Instant.ofEpochMilli(now).atZone(zone))
        return buildString {
            append("You pick what someone should see on their smartwatch face in the next 48 hours, from their own Gmail, ")
            append("Google Calendar and Google Tasks below. It is now $stamp ($zone).\n\n")
            append("Use only what is below: never add, guess or complete a name, address, time or number. Leave out newsletters, ")
            append("ads, receipts with nothing to do, anything already over and anything not about this person. Facts only, no advice; ")
            append("never account numbers, codes or passwords; never a card telling them to check or monitor something.\n")
            append("Worth a card: deliveries and the day they arrive, orders ready to pick up, bills and deadlines, reservations and ")
            append("tickets, appointments and what to bring, trips, messages from real people waiting for a reply, and calendar events ")
            append("where there is something to know or prepare (who is coming, what to bring). An event or errand with a place to go ")
            append("to is a \"trip:<short-name>\" item with \"time\" (when to be there) and \"place\" (the place or address exactly as ")
            append("written). Something days away matters from the day before (\"from\").\n")
            if (before.length() > 0) {
                append("Last time you listed: ${before}. Keep the same \"about\" for the same thing; mark a finished one ")
                append("{\"about\": ..., \"done\": true}.\n")
            }
            append("\nReply with only this JSON: {\"items\":[{\"about\":\"<kind:short-name, e.g. package:rei-order, trip:dentist, ")
            append("bill:electric, event:zoe-recital, reply:mom>\",\"title\":\"<=40 characters\",\"detail\":\"<=120 characters\",")
            append("\"why\":\"<=80 characters\",\"source\":\"gmail|calendar|tasks\",\"from\":\"<ISO time or empty>\",")
            append("\"until\":\"<ISO time it stops mattering>\",\"time\":\"<ISO time it happens, or empty>\",\"importance\":<1-5>,")
            append("\"icon\":\"<$ICONS>\",\"place\":\"<place or address as written, or empty>\",\"done\":false}]}. At most $MAX_ITEMS items.\n\n")
            append("GMAIL (recent): $mail\n\nCALENDAR (next 48 hours): $events\n\nTASKS (due soon): $tasks\n")
        }
    }

    /** One item from Gemini, checked; null when it can't say where it came from. */
    private fun clean(x: JSONObject, reached: Set<String>): JSONObject? {
        val about = x.optString("about").trim().lowercase()
        if (!Regex("^[a-z]+:[a-z0-9_.@-]+$").matches(about.replace(' ', '-')) || about == "nav:billy") return null
        if (x.optBoolean("done")) return JSONObject().put("about", about).put("done", true)
        val source = x.optString("source").trim().lowercase()
        val from = when { source.contains("mail") -> "gmail"; source.contains("calendar") -> "calendar"; source.contains("task") -> "tasks"; else -> return null }
        if (from !in reached) return null
        val title = x.optString("title").trim().take(60)
        if (title.isBlank()) return null
        val item = JSONObject().put("about", about.replace(' ', '-')).put("title", title)
            .put("detail", x.optString("detail").trim().take(400)).put("why", x.optString("why").trim().take(200))
            .put("source", from).put("importance", x.optInt("importance", 3).coerceIn(1, 5))
        for (k in listOf("from", "until", "time")) {
            instantOf(x.optString(k))?.let { item.put(k, it.toString()) }
        }
        val icon = x.optString("icon").trim().lowercase()
        if (icon in ICONS.split('|')) item.put("icon", icon)
        return item
    }

    /** When to leave for a trip: Google's drive time from here, plus five minutes. Only within the next few hours. */
    private fun leaveBy(maps: GoogleMapsPlatformApiTools, lat: Double, lon: Double, to: String, item: JSONObject, now: Long) {
        val at = instantOf(item.optString("time"))?.toEpochMilli() ?: return
        if (at < now || at - now > 4 * HOUR) return
        val r = maps.findRouteFromPoint(lat, lon, to) as? GoogleMapsPlatformResult.Success ?: return
        val secs = r.payload.optJSONObject("route")?.optString("duration").orEmpty().removeSuffix("s").toLongOrNull() ?: return
        item.put("leave", Instant.ofEpochMilli(at - secs * 1000 - 5 * 60_000).toString())
    }

    private fun report(now: Long, coverage: Map<String, String>, items: JSONArray): JSONObject {
        return JSONObject()
            .put("schema", "adaptiveinfo.sync/1")
            .put("sync_id", "billy-$now")
            .put("generated_at", Instant.ofEpochMilli(now).toString())
            .put("collector", COLLECTOR)
            .put("coverage", JSONObject(coverage as Map<*, *>))
            .put("items", items)
    }

    companion object {
        const val COLLECTOR = "Billy"
        private const val HOUR = 3_600_000L
        private const val AHEAD = 48 * HOUR
        private const val MAX_ITEMS = 12
        private const val MAX_PINS = 6
        // The face's card icons.
        private const val ICONS = "spark|fork|calendar|pin|alert|sun|rain|car|home|briefcase|walk|run|clock|mountain|moon|flight|gift|money|tide"
        private val MAIL_QUERIES = listOf(
            "newer_than:3d in:inbox -category:promotions -category:social -category:forums",
            "newer_than:21d (order OR shipped OR delivery OR delivered OR pickup OR reservation OR booking OR itinerary OR flight OR ticket OR appointment OR due)",
        )

        /** An ISO time as Gemini writes it: with Z, with an offset, or local to the phone. */
        internal fun instantOf(text: String): Instant? {
            val v = text.trim()
            if (v.isBlank()) return null
            return runCatching { java.time.OffsetDateTime.parse(v).toInstant() }.getOrNull()
                ?: runCatching { Instant.parse(v) }.getOrNull()
                ?: runCatching { java.time.LocalDateTime.parse(v).atZone(ZoneId.systemDefault()).toInstant() }.getOrNull()
        }

        private fun iso(ms: Long): String = if (ms > 0) Instant.ofEpochMilli(ms).toString() else ""

        private fun describe(coverage: Map<String, String>): String =
            coverage.entries.joinToString { (k, v) -> (if (k == "gmail") "Gmail" else k.replaceFirstChar { it.uppercase() }) + (if (v == "ok") "" else " ($v)") }

        /** The JSON object in an answer, from the first "{" to the last "}". */
        internal fun jsonIn(text: String): JSONObject? {
            val a = text.indexOf('{')
            val b = text.lastIndexOf('}')
            if (a < 0 || b <= a) return null
            return runCatching { JSONObject(text.substring(a, b + 1)) }.getOrNull()
        }
    }
}
