package com.tombo.billyassistant.companion.google

import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class ResolvedPlace(
    val placeId: String,
    val name: String,
    val address: String,
    val latitude: Double,
    val longitude: Double,
)

/**
 * Finds the one place Google means by some text, with the user's Google Maps key (Places API, Text
 * Search), or through Watch Hub when there's no key of their own.
 */
class PlacesLookup(
    private val apiKeyProvider: () -> String,
    private val gatewayProvider: () -> com.tombo.billyassistant.companion.hub.Hub.Gateway? = { null },
) {
    fun hasKey(): Boolean = apiKeyProvider().isNotBlank() || gatewayProvider() != null

    /** The place a navigation should go to, near where the user is. Null without a key, or when nothing matches. */
    fun resolvePlace(query: String, latitude: Double?, longitude: Double?): ResolvedPlace? {
        val key = apiKeyProvider().trim()
        val hub = if (key.isBlank()) gatewayProvider() else null
        val cleanQuery = query.trim()
        if ((key.isBlank() && hub == null) || cleanQuery.isBlank()) return null
        val body = JSONObject().put("textQuery", cleanQuery).put("pageSize", 1)
        if (latitude != null && longitude != null && latitude in -90.0..90.0 && longitude in -180.0..180.0) {
            body.put(
                "locationBias",
                JSONObject().put(
                    "circle",
                    JSONObject()
                        .put("center", JSONObject().put("latitude", latitude).put("longitude", longitude))
                        .put("radius", 50_000.0),
                ),
            )
        }
        val endpoint = if (hub != null) "${hub.base("places")}/v1/places:searchText" else "https://places.googleapis.com/v1/places:searchText"
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8_000
            readTimeout = 8_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            if (hub != null) setRequestProperty("Authorization", "Bearer ${hub.token}") else setRequestProperty("X-Goog-Api-Key", key)
            setRequestProperty("X-Goog-FieldMask", "places.id,places.displayName,places.formattedAddress,places.location")
        }
        try {
            OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            if (connection.responseCode !in 200..299) return null
            val text = connection.inputStream.bufferedReader().use { it.readText() }
            val place = JSONObject(text).optJSONArray("places")?.optJSONObject(0) ?: return null
            val location = place.optJSONObject("location") ?: return null
            val lat = location.optDouble("latitude", Double.NaN)
            val lng = location.optDouble("longitude", Double.NaN)
            if (lat.isNaN() || lng.isNaN()) return null
            return ResolvedPlace(
                placeId = place.optString("id"),
                name = place.optJSONObject("displayName")?.optString("text").orEmpty().ifBlank { cleanQuery },
                address = place.optString("formattedAddress"),
                latitude = lat,
                longitude = lng,
            )
        } finally {
            connection.disconnect()
        }
    }
}
