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
