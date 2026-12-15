package com.tombo.billyassistant.companion.agent.tools

import android.content.Context
import com.tombo.billyassistant.companion.adaptiveinfo.AdaptiveInfoLink
import com.tombo.billyassistant.companion.google.PlacesLookup
import com.tombo.billyassistant.companion.google.ResolvedPlace
import com.tombo.billyassistant.companion.navigation.MirrorBridge
import com.tombo.billyassistant.companion.settings.NavigationHandling
import org.json.JSONObject

/**
 * start_navigation: where the trip shows (the phone's Google Maps, Pebble Maps on the watch, or both
 * mirrored; the "Navigation" setting, or a watch picker when it's "Ask each time"), and the exact place,
 * found once with Google Places so every screen goes to the same spot. The AdaptiveInfo watchface gets
 * the place too when it's linked.
 */
class NavigationLinks(
    private val places: PlacesLookup,
    private val adaptiveInfo: AdaptiveInfoLink,
    private val handling: () -> NavigationHandling,
) {
    fun navigate(context: Context, destination: String, travelMode: String, display: String): CompanionToolExecution {
        val asked = when (display.lowercase()) {
            "phone" -> MirrorBridge.Display.PHONE
            "watch" -> MirrorBridge.Display.WATCH
            "both" -> MirrorBridge.Display.BOTH
            else -> null
        }
        if (asked != null) return CompanionToolExecution(run(context, destination, travelMode, asked, explicit = true))
        return when (handling()) {
            NavigationHandling.PHONE -> CompanionToolExecution(run(context, destination, travelMode, MirrorBridge.Display.PHONE, explicit = false))
            NavigationHandling.WATCH -> CompanionToolExecution(run(context, destination, travelMode, MirrorBridge.Display.WATCH, explicit = false))
            NavigationHandling.BOTH -> CompanionToolExecution(run(context, destination, travelMode, MirrorBridge.Display.BOTH, explicit = false))
            NavigationHandling.ASK -> {
                fun choice(label: String, d: MirrorBridge.Display) = PendingActions.Choice(label) {
                    PendingOutcome(run(context, destination, travelMode, d, explicit = true).optString("summary"))
                }
                val card = PendingActions.offer(
                    "Directions to $destination: where?",
                    listOf(
                        choice("Phone", MirrorBridge.Display.PHONE),
                        choice("Pebble Maps", MirrorBridge.Display.WATCH),
                        choice("Mirror on both", MirrorBridge.Display.BOTH),
                    ),
                    cancelLabel = null,
                )
                CompanionToolExecution(GoogleAccess.ok("Asking the user on the watch where the directions should show."), clarificationCard = card)
            }
        }
    }

    private fun run(context: Context, destination: String, travelMode: String, display: MirrorBridge.Display, explicit: Boolean): JSONObject {
        val notes = JSONObject()
        val needsPlace = display != MirrorBridge.Display.PHONE || adaptiveInfo.configured() || MirrorBridge.pebbleMapsWants(context, MirrorBridge.FROM_BILLY)
        val place = if (needsPlace) resolve(context, destination, notes) else null
        val response = MirrorBridge.startForBilly(context, destination, place, travelMode, display, explicit)
        notes.keys().forEach { key -> response.put(key, notes.get(key)) }
        if (place != null && response.optString("status") == "ok") {
            response.put("resolved_place", JSONObject().put("name", place.name).put("address", place.address))
            if (adaptiveInfo.configured()) {
                val result = adaptiveInfo.shareNavigation(place)
                if (result.has("error")) response.put("watchface_problem", result.optString("error"))
                else response.put("also_sent_to", "AdaptiveInfo watchface")
            }
        }
        return response
    }

    /** The exact place, or null (with a note saying why) when there's no Maps key or no match. */
    private fun resolve(context: Context, destination: String, notes: JSONObject): ResolvedPlace? {
        if (!places.hasKey()) {
            notes.put(
                "place_note",
                "No Google Maps key in Billy Companion, so Billy couldn't pin the exact place: Google Maps and Pebble Maps each search for \"$destination\" themselves" +
                    if (adaptiveInfo.configured()) ", and the AdaptiveInfo watchface wasn't sent it." else ".",
            )
            return null
        }
        val here = runCatching { currentAndroidLocation(context) }.getOrNull()
        val place = runCatching { places.resolvePlace(destination, here?.latitude, here?.longitude) }.getOrNull()
        if (place == null) notes.put("place_note", "Google Places couldn't find \"$destination\" exactly, so each app searches for it by name.")
        return place
    }
}
