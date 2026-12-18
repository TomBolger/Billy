package com.tombo.billyassistant.companion.navigation

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Mirror mode for trips started in Google Maps: Google Maps' navigation notification has the turns but
 * not where you're going. This accessibility service (limited to Google Maps in its config) reads the
 * destination from Google Maps' directions screen, the one you tap Start on, so Pebble Maps can plan
 * the same trip itself and draw it. Nothing it reads leaves the phone except the destination, which
 * goes to Google (to find the place) and to the watch.
 */
class MapsDestinationWatcher : AccessibilityService() {

    data class Seen(val text: String, val mode: String, val at: Long)

    private var lastScan = 0L

    override fun onServiceConnected() {
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.packageName?.toString() != GoogleMapsNav.PACKAGE) return
        val now = System.currentTimeMillis()
        // Content changes come constantly while navigating; a look every second is plenty
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && now - lastScan < SCAN_EVERY_MS) return
        lastScan = now
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return
        val nodes = collect(root)
        val dest = destinationIn(nodes) ?: return
        last = Seen(dest, modeIn(nodes), now)
        lastScreen = nodes
    }

    /** One line per node: view id, text, description, selected. */
    internal data class Node(val id: String, val text: String, val desc: String, val selected: Boolean)

    companion object {
        private const val SCAN_EVERY_MS = 1_000L
        private const val MAX_NODES = 400
        private const val FRESH_MS = 15L * 60L * 1000L

        @Volatile private var instance: MapsDestinationWatcher? = null
        @Volatile private var last: Seen? = null
        @Volatile private var lastScreen: List<Node> = emptyList()

        fun component(context: Context) = ComponentName(context, MapsDestinationWatcher::class.java)

        fun isEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            val c = component(context)
            return flat.split(':').any { it.equals(c.flattenToString(), true) || it.equals(c.flattenToShortString(), true) }
        }

        /** The destination Google Maps showed in the last 15 minutes, taken (used once). */
        fun take(): Seen? {
            val s = last ?: return null
            last = null
            return s.takeIf { System.currentTimeMillis() - it.at < FRESH_MS }
        }

        /** What the screen showed: the directions screen last read, and Google Maps now (for fixing). */
        fun describe(): String {
            val now = instance?.let { svc -> runCatching { svc.rootInActiveWindow }.getOrNull()?.let { collect(it) } }.orEmpty()
            fun lines(n: List<Node>) = n.joinToString("\n") { "  ${it.id} | ${it.text} | ${it.desc}${if (it.selected) " | selected" else ""}" }
            return "service connected: ${instance != null}\nlast directions screen:\n${lines(lastScreen)}\nGoogle Maps now:\n${lines(now)}\n"
        }

        fun debugFile(context: Context) = File(context.applicationContext.filesDir, "google-maps-destination.txt")

        fun log(context: Context, what: String) {
            runCatching {
                val stamp = ZonedDateTime.now(ZoneId.systemDefault()).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                debugFile(context).writeText("seen: $stamp\n$what\n${describe()}")
            }
        }

        private fun collect(root: AccessibilityNodeInfo): List<Node> {
            val out = ArrayList<Node>()
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.addLast(root)
            while (stack.isNotEmpty() && out.size < MAX_NODES) {
                val n = stack.removeLast()
                val text = n.text?.toString()?.trim().orEmpty()
                val desc = n.contentDescription?.toString()?.trim().orEmpty()
                val id = n.viewIdResourceName?.substringAfter(":id/").orEmpty()
                if (text.isNotEmpty() || desc.isNotEmpty() || id.isNotEmpty()) out.add(Node(id, text, desc, n.isSelected || n.isChecked))
                for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let { stack.addLast(it) }
            }
            return out
        }

        private val NOT_A_PLACE = Regex("""^(your location|my location|choose (a )?(starting point|destination)|search here|add stop)$""", RegexOption.IGNORE_CASE)

        /** The "to" box of the directions screen; failing that, a "Directions to …"/"Destination, …" label. */
        internal fun destinationIn(nodes: List<Node>): String? {
            fun clean(s: String) = s.trim().takeIf { it.isNotEmpty() && !NOT_A_PLACE.matches(it) && it.length <= 150 }
            nodes.firstOrNull { it.id.endsWith("directions_endpoint_textbox") }?.let { n ->
                (clean(n.text) ?: clean(n.desc.removePrefix("Destination, ").removePrefix("Destination: ")))?.let { return it }
            }
            val label = Regex("""^(?:directions to|destination,|destination:|navigate to|navigation to)\s+(.+)$""", RegexOption.IGNORE_CASE)
            for (n in nodes) {
                for (s in listOf(n.desc, n.text)) {
                    label.find(s.trim())?.let { m -> clean(m.groupValues[1].trimEnd('.'))?.let { return it } }
                }
            }
            return null
        }

        /** The travel mode tab that's picked: drive, walk, bicycle or transit. */
        internal fun modeIn(nodes: List<Node>): String {
            for (n in nodes.filter { it.selected }) {
                val s = (n.desc + " " + n.text).lowercase()
                when {
                    "transit" in s -> return "transit"
                    "walk" in s -> return "walk"
                    "cycl" in s || "bicycl" in s || "bike" in s -> return "bicycle"
                    "driv" in s || "car" in s -> return "drive"
                }
            }
            return "drive"
        }
    }
}
