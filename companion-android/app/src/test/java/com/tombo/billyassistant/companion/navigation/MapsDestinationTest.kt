package com.tombo.billyassistant.companion.navigation

import com.tombo.billyassistant.companion.navigation.MapsDestinationWatcher.Node
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MapsDestinationTest {
    private fun n(id: String = "", text: String = "", desc: String = "", selected: Boolean = false) = Node(id, text, desc, selected)

    @Test
    fun directionsScreenToBox() {
        val screen = listOf(
            n("directions_startpoint_textbox", "Your location"),
            n("directions_endpoint_textbox", "Blue Bottle Coffee"),
            n(desc = "Driving mode", selected = false),
            n(desc = "Walking mode", selected = true),
        )
        assertEquals("Blue Bottle Coffee", MapsDestinationWatcher.destinationIn(screen))
        assertEquals("walk", MapsDestinationWatcher.modeIn(screen))
    }

    @Test
    fun emptyToBoxIsNotADestination() {
        assertNull(MapsDestinationWatcher.destinationIn(listOf(n("directions_endpoint_textbox", "Choose destination"))))
    }

    @Test
    fun labelFallback() {
        assertEquals("Pike Place Market", MapsDestinationWatcher.destinationIn(listOf(n(desc = "Directions to Pike Place Market"))))
        assertEquals("drive", MapsDestinationWatcher.modeIn(emptyList()))
    }

    @Test
    fun tripLength() {
        assertEquals(3.4 * 1609.344, MirrorBridge.tripMeters("12 min · 3.4 mi · 10:12 AM ETA")!!, 0.01)
        assertEquals(1200.0, MirrorBridge.tripMeters("4 min · 1,2 km")!!, 0.01)
        assertNull(MirrorBridge.tripMeters("10:12 AM ETA"))
    }
}

class MapsActivityTest {
    private val now = java.time.ZonedDateTime.of(2026, 12, 18, 17, 50, 0, 0, java.time.ZoneId.of("America/Los_Angeles"))

    @org.junit.Test
    fun todaysEntriesNewestFirst() {
        val page = """
            Maps
            Today
            Maps
            Directions to Blue Bottle Coffee from Home
            5:41 PM • Details
            Maps
            Searched for coffee near me
            5:39 PM • Details
            Yesterday
            Maps
            Directions to Old Place
            9:00 AM • Details
        """.trimIndent()
        val items = MapsActivity.parse(page, now)
        org.junit.Assert.assertEquals(2, items.size)
        org.junit.Assert.assertEquals("Blue Bottle Coffee", items[0].place)
        org.junit.Assert.assertEquals("directions to", items[0].verb)
        val g = MapsActivity.guesses(items, now.minusMinutes(30).toInstant().toEpochMilli())
        org.junit.Assert.assertEquals("Blue Bottle Coffee", g[0].place)
    }

    @org.junit.Test
    fun tripMinutes() {
        org.junit.Assert.assertEquals(65.0, MirrorBridge.tripMinutes("1 hr 5 min · 40 mi")!!, 0.01)
        org.junit.Assert.assertEquals(12.0, MirrorBridge.tripMinutes("12 min · 3.4 mi")!!, 0.01)
    }
}
