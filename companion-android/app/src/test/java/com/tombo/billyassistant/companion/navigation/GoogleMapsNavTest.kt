package com.tombo.billyassistant.companion.navigation

import com.tombo.billyassistant.companion.google.ResolvedPlace
import com.tombo.billyassistant.companion.pebble.PebbleMapsLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class GoogleMapsNavTest {
    private val now = ZonedDateTime.of(2026, 12, 15, 10, 0, 0, 0, ZoneId.of("America/Los_Angeles"))

    @Test
    fun distanceTitleInstructionTextEtaSubtext() {
        val g = GoogleMapsNav.parse(listOf("500 ft", "Turn right onto W Main Ave", "12 min · 3.4 mi · 10:12 AM ETA"), now)!!
        assertEquals("Turn right onto W Main Ave", g.instruction)
        assertEquals("500 ft", g.distance)
        assertTrue(g.remaining.startsWith("12 min"))
        assertEquals(now.withMinute(12).toEpochSecond(), g.arriveEpochSec)
    }

    @Test
    fun distanceInsideTheInstruction() {
        val g = GoogleMapsNav.parse(listOf("In 0.3 mi, turn left onto Division St", "8 min (2.1 mi)"), now)!!
        assertEquals("0.3 mi", g.distance)
        assertEquals("Turn left onto Division St", g.instruction)
        assertEquals(now.plusMinutes(8).toEpochSecond(), g.arriveEpochSec)
    }

    @Test
    fun arrivalTomorrowAndHours() {
        val late = now.withHour(23).withMinute(50)
        assertEquals(late.plusDays(1).withHour(0).withMinute(20).toEpochSecond(), GoogleMapsNav.arrival("Arrive 12:20 AM", late))
        assertEquals(now.plusMinutes(65).toEpochSecond(), GoogleMapsNav.arrival("1 hr 5 min", now))
        assertEquals(0L, GoogleMapsNav.arrival("Toward Spokane", now))
    }

    @Test
    fun nothingUsable() {
        assertNull(GoogleMapsNav.parse(emptyList(), now))
    }

    @Test
    fun pebbleMapsPlaceRoundTrip() {
        val place = ResolvedPlace("ChIJabc", "Spokane Public Library - Central", "906 W Main Ave, Spokane, WA 99201", 47.658, -117.4237)
        val packed = PebbleMapsLink.pack(place)
        assertTrue(packed.toByteArray().size <= 150)
        val back = PebbleMapsLink.unpack(packed)
        assertNotNull(back)
        assertEquals(place.name, back!!.name)
        assertEquals(47.658, back.latitude, 1e-6)
        assertNull(PebbleMapsLink.unpack(PebbleMapsLink.packQuery("the library")))
    }
}
