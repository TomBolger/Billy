package com.tombo.billyassistant.companion.navigation

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.service.notification.StatusBarNotification
import com.tombo.billyassistant.companion.google.PlacesLookup
import com.tombo.billyassistant.companion.google.ResolvedPlace
import com.tombo.billyassistant.companion.hub.Hub
import com.tombo.billyassistant.companion.pebble.PebbleMapsLink
import com.tombo.billyassistant.companion.settings.SettingsStore
import com.tombo.billyassistant.companion.phone.LaunchActivity
import org.json.JSONObject

/**
 * Mirror mode: Google Maps on the phone and Pebble Maps on the watch navigate together, with Billy
 * Companion as the bridge between them.
 *
 * - Billy starts trips on the phone, the watch or both (the "Navigation" setting, or a watch picker).
 * - Pebble Maps' own settings say when else to mirror: from the phone, from the watch, from Billy.
 *   It tells Billy those settings, and asks Billy to start Google Maps when a trip starts on the
 *   watch (messages it sends out through the watch, see [onPebbleMaps]).
 * - Google Maps' navigation notification shows a phone trip starting, its directions, and its end.
 */
object MirrorBridge {
    // Pebble Maps' mirror settings, as it reports them
    const val FROM_PHONE = 1
    const val FROM_WATCH = 2
    const val FROM_BILLY = 4

    private const val PREFS = "billy_mirror"
    private const val OURS_MS = 90_000L          // a Google Maps trip Billy started shows up within this
    private const val GUIDE_EVERY_MS = 1_500L
    private const val GUIDE_REPEAT_MS = 15_000L

    enum class Origin { BILLY, WATCH, PHONE }

    private data class Session(val origin: Origin, var follow: Boolean, var lastGuide: String = "", var lastSent: Long = 0, var delivered: Boolean = false)

    @Volatile private var session: Session? = null
    @Volatile private var oursUntil = 0L          // Billy or the watch just started Google Maps: that trip is already handled
    @Volatile private var phoneOnlyUntil = 0L     // Billy was told "phone only" for this trip
    @Volatile private var googleNavigating = false
    @Volatile private var latest: GoogleMapsNav.Guidance? = null   // Google Maps' newest directions

    // ---- Pebble Maps' settings -------------------------------------------------------------------

    /** Pebble Maps' mirror settings (FROM_* bits), or 0 if it never said. */
    fun pebbleMapsMirror(context: Context): Int = prefs(context).getInt("pm_mirror", 0)

    /** Pebble Maps 1.27+ has told Billy its settings at least once (so it is installed and can mirror). */
    fun pebbleMapsSeen(context: Context): Boolean = prefs(context).contains("pm_mirror")

    fun pebbleMapsWants(context: Context, from: Int) = pebbleMapsMirror(context) and from != 0

    // ---- Billy's own trips -------------------------------------------------------------------------

    enum class Display { PHONE, WATCH, BOTH }

    /**
     * Starts a trip Billy was asked for. [explicit]: the user chose the display for this trip (picker
     * or words), so Pebble Maps' "From Billy" setting doesn't change it. Returns the tool result.
     */
    fun startForBilly(context: Context, destination: String, place: ResolvedPlace?, travelMode: String, display: Display, explicit: Boolean): JSONObject {
        val effective = if (!explicit && display != Display.BOTH && pebbleMapsWants(context, FROM_BILLY)) Display.BOTH else display
        val mode = PebbleMapsLink.modeOf(travelMode)
        val packed = place?.let { PebbleMapsLink.pack(it) } ?: PebbleMapsLink.packQuery(destination)
        val name = place?.name ?: destination
        val response = when (effective) {
            Display.PHONE -> {
                phoneOnlyUntil = System.currentTimeMillis() + OURS_MS
                session = null
                startGoogleMaps(context, place, destination, travelMode)
            }
            Display.WATCH -> {
                PebbleMapsLink.go(context, packed, mode, PebbleMapsLink.GO_BILLY or (if (explicit) PebbleMapsLink.GO_NO_MIRROR else 0))
                JSONObject().put("status", "ok").put("summary", "Navigating to $name on your watch: Pebble Maps opens in a few seconds.")
            }
            Display.BOTH -> {
                val phone = startGoogleMaps(context, place, destination, travelMode)
                if (phone.optString("status") == "ok") {
                    oursUntil = System.currentTimeMillis() + OURS_MS
                    session = Session(Origin.BILLY, follow = false)
                    PebbleMapsLink.go(context, packed, mode, PebbleMapsLink.GO_BILLY or PebbleMapsLink.GO_PHONE_NAV)
                    phone.put("summary", phone.optString("summary") + " Pebble Maps opens on your watch in a few seconds and mirrors it.")
                }
                phone
            }
        }
        response.put("navigation_display", effective.name.lowercase())
        if (effective != Display.PHONE && !pebbleMapsSeen(context)) {
            response.put(
                "pebble_maps_note",
                "Billy hasn't heard from Pebble Maps 1.27 or newer yet. If nothing opens on the watch, install or update Pebble Maps from the Pebble app store and open it once.",
            )
        }
        return response
    }

    // ---- Pebble Maps (through the watch) --------------------------------------------------------------

    /** A note from Pebble Maps (CMD_RELAY_OUT): kind, text, mode, flags. */
    fun onPebbleMaps(context: Context, kind: Int, text: String, mode: Int, flags: Int) {
        when (kind) {
            PebbleMapsLink.RELAY_PREFS -> {
                prefs(context).edit().putInt("pm_mirror", flags and 7).apply()
                PebbleMapsLink.sendHub(context)   // Pebble Maps is open now: give it the Watch Hub link if it doesn't have this one
            }
            PebbleMapsLink.RELAY_NAVIGATE -> {
                // A trip started on the watch: start Google Maps to the same place
                val place = PebbleMapsLink.unpack(text) ?: return
                val result = startGoogleMaps(context, place, place.name, PebbleMapsLink.modeName(mode))
                if (result.optString("status") == "ok") {
                    oursUntil = System.currentTimeMillis() + OURS_MS
                    session = Session(Origin.WATCH, follow = false)
                }
            }
            PebbleMapsLink.RELAY_STOPPED -> session = null   // the watch stopped; the phone keeps going
            PebbleMapsLink.RELAY_SETTINGS -> PebbleMapsLink.onSettingsPart(context, text, mode, flags)
        }
    }

    // ---- Google Maps' navigation notification ---------------------------------------------------------

    fun onNotificationPosted(context: Context, sbn: StatusBarNotification) {
        if (!GoogleMapsNav.isNavigation(sbn)) return
        val lines = GoogleMapsNav.lines(sbn)
        val guidance = GoogleMapsNav.parse(lines)
        GoogleMapsNav.remember(context, sbn, lines, guidance)
        val now = System.currentTimeMillis()
        val started = !googleNavigating
        googleNavigating = true
        if (guidance != null) latest = guidance
        var s = session
        if (s == null) {
            if (!started) return
            // The trip Billy or the watch just started has shown up: it's handled, and the window
            // closes so the next trip started on the phone mirrors again.
            if (now < oursUntil || now < phoneOnlyUntil) { oursUntil = 0; phoneOnlyUntil = 0; return }
            if (!pebbleMapsWants(context, FROM_PHONE)) return
            // A trip started on the phone. If Google Maps showed where it's going, Pebble Maps plans the
            // same trip itself (with its route line); if not, it follows Google Maps' directions.
            val fresh = Session(Origin.PHONE, follow = true)
            s = fresh
            session = fresh
            val seen = MapsDestinationWatcher.take()
            val app = context.applicationContext
            Thread { startPhoneTrip(app, fresh, seen) }.start()
        }
        if (s.origin == Origin.PHONE && s.lastSent == 0L && !s.delivered) return   // still opening; sent on delivery
        if (!s.follow || guidance == null) return
        val changed = guidance.instruction != s.lastGuide.substringBefore('|')
        if (guidance.key == s.lastGuide && now - s.lastSent < GUIDE_REPEAT_MS) return
        if (!changed && now - s.lastSent < GUIDE_EVERY_MS) return
        sendGuide(context, s, guidance)
    }

    private val HOME_OR_WORK = Regex("""^(home|work)$""", RegexOption.IGNORE_CASE)

    private fun startPhoneTrip(context: Context, s: Session, seen: MapsDestinationWatcher.Seen?) {
        val place = seen?.takeUnless { HOME_OR_WORK.matches(it.text) }?.let { findPlace(context, it.text, needFit = false) }
        if (session !== s) return
        if (place != null) {
            routeOnWatch(context, s, place, seen.mode, "Google Maps' screen: ${seen.text}")
            return
        }
        // Start with Google Maps' turns right away; a route of its own follows if My Activity says where.
        // "Home" and "Work" go by name: Pebble Maps uses its favorite with that name when it has one.
        followOnWatch(context, s, seen?.text?.takeIf { HOME_OR_WORK.matches(it) } ?: "Google Maps", seen?.mode ?: guessMode())
        if (seen == null) lookInActivity(context, s)
        else MapsDestinationWatcher.log(context, "destination read: ${seen.text}\nwatch got: Google Maps' directions to follow")
    }

    private fun routeOnWatch(context: Context, s: Session, place: ResolvedPlace, mode: String, how: String) {
        // The watch routes there itself; the phone is already navigating, so it doesn't start it again
        s.follow = false
        MapsDestinationWatcher.log(context, "destination from $how\nwatch got: ${place.name}, ${place.address} ($mode)")
        PebbleMapsLink.go(context, PebbleMapsLink.pack(place), PebbleMapsLink.modeOf(mode), PebbleMapsLink.GO_PHONE_NAV, waitForAnswer = false)
    }

    private fun followOnWatch(context: Context, s: Session, name: String, mode: String) {
        PebbleMapsLink.go(
            context, PebbleMapsLink.packQuery(name), PebbleMapsLink.modeOf(mode),
            PebbleMapsLink.GO_FOLLOW or PebbleMapsLink.GO_PHONE_NAV, waitForAnswer = false,
        ) {
            // Pebble Maps is open now: give it the newest directions right away (ones sent while it
            // was still opening were lost)
            if (session === s && s.follow) latest?.let { g -> sendGuide(context, s, g) }
        }
    }

    /**
     * Where the trip goes, from the user's Google My Activity (Maps) on this phone: a few looks, since
     * Google can take a moment to list it. At most three place lookups per trip.
     */
    private fun lookInActivity(context: Context, s: Session) {
        val since = System.currentTimeMillis() - 30L * 60L * 1000L
        val tried = HashSet<String>()
        val notes = ArrayList<String>()
        for (wait in listOf(0L, 20_000L, 60_000L)) {
            if (wait > 0) Thread.sleep(wait)
            if (session !== s || !s.follow) return
            val r = MapsActivity.recent(context)
            val guesses = MapsActivity.guesses(r.items, since)
            notes.add("My Activity: ${r.status}, ${r.items.size} Maps entries today, ${guesses.size} in the last 30 min (" +
                guesses.groupingBy { it.verb }.eachCount().entries.joinToString { "${it.key}: ${it.value}" } + ")")
            for (g in guesses) {
                val key = g.place.lowercase()
                if (!tried.add(key)) continue
                if (session !== s || !s.follow) return
                if (HOME_OR_WORK.matches(g.place)) {
                    MapsDestinationWatcher.log(context, notes.joinToString("\n") + "\nwatch got: ${g.place} (its favorite, if it has one)")
                    followOnWatch(context, s, g.place, guessMode())
                    return
                }
                val place = findPlace(context, g.place, needFit = true)
                if (place != null && session === s && s.follow) {
                    routeOnWatch(context, s, place, guessMode(), notes.joinToString("\n") + "\n${g.verb}")
                    return
                }
                if (tried.size >= 3) break
            }
            if (r.status != "ok" && r.status != "timeout" || tried.size >= 3) break
        }
        MapsDestinationWatcher.log(context, notes.joinToString("\n") + "\nwatch got: Google Maps' directions to follow")
    }

    /** Walking, cycling or driving, from the speed Google Maps' time and distance left imply. */
    private fun guessMode(): String {
        val r = latest?.remaining ?: return "drive"
        val meters = tripMeters(r) ?: return "drive"
        val minutes = tripMinutes(r) ?: return "drive"
        if (minutes <= 0) return "drive"
        val kmh = meters / 1000.0 / (minutes / 60.0)
        return when {
            kmh < 7 -> "walk"
            kmh < 20 -> "bicycle"
            else -> "drive"
        }
    }

    /** "1 hr 5 min · 40 mi" -> 65, or null. */
    internal fun tripMinutes(text: String): Double? {
        val h = Regex("""(\d+)\s*(?:hr|hrs|hours?|h)\b""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.toDoubleOrNull()
        val m = Regex("""(\d+)\s*(?:min|mins|minutes)\b""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.toDoubleOrNull()
        if (h == null && m == null) return null
        return (h ?: 0.0) * 60 + (m ?: 0.0)
    }

    /**
     * The place Google Maps is navigating to: of the matches for its name near you, the one whose
     * distance fits the trip length Google Maps shows (roads are longer than a straight line).
     */
    private fun findPlace(context: Context, text: String, needFit: Boolean): ResolvedPlace? {
        val here = runCatching { com.tombo.billyassistant.companion.agent.tools.currentAndroidLocation(context) }.getOrNull()
        val lookup = PlacesLookup(
            { if (Hub.prefersHub(context)) "" else SettingsStore(context).load().googleMapsApiKey },
            { Hub.gateway(context) },
        )
        val found = runCatching { lookup.candidates(text, here?.latitude, here?.longitude, 5) }.getOrDefault(emptyList())
        if (found.isEmpty()) return null
        val trip = latest?.remaining?.let { tripMeters(it) }
        if (here == null || trip == null) return if (needFit) null else found.first()
        return found.map { p ->
            val d = FloatArray(1)
            android.location.Location.distanceBetween(here.latitude, here.longitude, p.latitude, p.longitude, d)
            p to d[0].toDouble()
        }.filter { (_, straight) -> straight <= trip * 1.1 + 300 }
            .minByOrNull { (_, straight) -> kotlin.math.abs(straight * 1.3 - trip) }?.first
    }

    /** "12 min · 3.4 mi" -> meters, or null. */
    internal fun tripMeters(text: String): Double? {
        val m = Regex("""(\d+(?:[.,]\d+)?)\s*(mi|km|ft|m)\b""", RegexOption.IGNORE_CASE).find(text) ?: return null
        val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        return when (m.groupValues[2].lowercase()) {
            "mi" -> n * 1609.344
            "km" -> n * 1000
            "ft" -> n * 0.3048
            else -> n
        }
    }

    private fun sendGuide(context: Context, s: Session, g: GoogleMapsNav.Guidance) {
        s.delivered = true
        s.lastGuide = g.key
        s.lastSent = System.currentTimeMillis()
        PebbleMapsLink.guide(context, g.instruction, g.distance, g.remaining, g.arriveEpochSec)
    }

    fun onNotificationRemoved(context: Context, sbn: StatusBarNotification) {
        if (!GoogleMapsNav.isNavigation(sbn)) return
        googleNavigating = false
        latest = null
        oursUntil = 0
        phoneOnlyUntil = 0
        if (session == null) return
        session = null
        PebbleMapsLink.ended(context)
    }

    // ---- Google Maps on the phone ---------------------------------------------------------------------

    /** Opens Google Maps navigation (waking the phone; it asks to unlock first when locked). */
    fun startGoogleMaps(context: Context, place: ResolvedPlace?, destination: String, travelMode: String): JSONObject {
        val mode = travelMode.lowercase().ifBlank { "drive" }
        val target = when {
            place != null -> "${place.latitude},${place.longitude}"
            else -> destination
        }
        val label = place?.let { listOf(it.name, it.address).filter(String::isNotBlank).distinct().joinToString(", ") } ?: destination
        val uri = if (mode == "transit") {
            Uri.parse("https://www.google.com/maps/dir/?api=1&travelmode=transit&destination=${Uri.encode(label)}" +
                (place?.placeId?.takeIf { it.isNotBlank() }?.let { "&destination_place_id=${Uri.encode(it)}" } ?: ""))
        } else {
            val code = when (mode) { "walk" -> "w"; "bicycle" -> "b"; else -> "d" }
            // Coordinates go to exactly the place found; a name alone lets Google Maps search for it
            Uri.parse("google.navigation:q=${Uri.encode(if (place != null) target else label)}&mode=$code")
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (mode != "transit") intent.setPackage(GoogleMapsNav.PACKAGE)
        if (!Settings.canDrawOverlays(context)) {
            return JSONObject().put("status", "needs_permission")
                .put("summary", "Turn on \"Open apps from the watch\" in Billy Companion on your phone first.")
        }
        val locked = LaunchActivity.isLocked(context)
        return runCatching {
            context.startActivity(LaunchActivity.intentFor(context, intent))
            val okText = "Starting ${if (mode == "drive") "" else "$mode "}navigation to ${place?.name ?: destination} on your phone."
            JSONObject().put("status", "ok").put("summary", if (locked) "$okText Unlock your phone to finish opening it." else okText)
                .put("phone_locked", locked)
        }.getOrElse { JSONObject().put("status", "error").put("summary", "The phone couldn't open Google Maps: ${it.message}") }
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
