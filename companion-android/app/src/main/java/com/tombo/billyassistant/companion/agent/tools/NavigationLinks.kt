package com.tombo.billyassistant.companion.agent.tools

import android.content.Context
import com.tombo.billyassistant.companion.adaptiveinfo.AdaptiveInfoLink
import com.tombo.billyassistant.companion.google.PlacesLookup
import com.tombo.billyassistant.companion.google.ResolvedPlace
import com.tombo.billyassistant.companion.pebble.PebbleMapsLink
import org.json.JSONArray
import org.json.JSONObject

/**
 * Optional extras for start_navigation: find the destination once with Google Places, so Google Maps,
 * the AdaptiveInfo watchface and Pebble Maps all go to the same place. With neither the watchface link
 * nor the Pebble Maps setting on, nothing is looked up and navigation works as before.
 */
class NavigationLinks(
    private val places: PlacesLookup,
    private val adaptiveInfo: AdaptiveInfoLink,
    private val openPebbleMaps: () -> Boolean,
) {
    private fun wanted() = adaptiveInfo.configured() || openPebbleMaps()

    /** The place to navigate to, or null when it isn't needed or can't be found (noted in [notes]). */
    fun resolve(context: Context, destination: String, notes: JSONObject): ResolvedPlace? {
        if (!wanted()) return null
        if (!places.hasKey()) {
            notes.put(
                "not_sent_to_watch_apps",
                "Add a Google Maps key in Billy Companion so Billy can find the exact place for the AdaptiveInfo watchface and Pebble Maps.",
            )
            return null
        }
        val here = runCatching { currentAndroidLocation(context) }.getOrNull()
        val place = runCatching { places.resolvePlace(destination, here?.latitude, here?.longitude) }.getOrNull()
        if (place == null) {
            notes.put("not_sent_to_watch_apps", "Google Places couldn't find \"$destination\", so the watch apps weren't sent it.")
        }
        return place
    }

    /** After Google Maps has started: tell the watchface and open Pebble Maps on the same place. */
    fun share(context: Context, place: ResolvedPlace, mode: String, response: JSONObject) {
        response.put("resolved_place", JSONObject().put("name", place.name).put("address", place.address))
        val shared = JSONArray()
        if (adaptiveInfo.configured()) {
            val result = adaptiveInfo.shareNavigation(place)
            if (result.has("error")) {
                response.put("watchface_problem", result.optString("error"))
            } else {
                shared.put("AdaptiveInfo watchface")
            }
        }
        if (openPebbleMaps()) {
            val pebbleMode = when (mode) {
                "walk" -> 1
                "bicycle" -> 2
                "transit" -> 3
                else -> 0
            }
            PebbleMapsLink.go(context, place, pebbleMode)
            shared.put("Pebble Maps (opens on the watch in a few seconds)")
        }
        if (shared.length() > 0) response.put("also_sent_to", shared)
    }
}
