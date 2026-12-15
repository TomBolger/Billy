package com.tombo.billyassistant.companion.settings

data class CompanionSettings(
    val geminiApiKey: String = "",
    val googleMapsApiKey: String = "",
    val pebbleBridgeEnabled: Boolean = true,
    // Optional: the AdaptiveInfo watchface's connector link (its settings, Connector). Billy can then
    // see and change the face, and give it the exact place of a Google Maps navigation.
    val adaptiveInfoUrl: String = "",
    // When Billy starts Google Maps navigation, also open Pebble Maps on the watch to the same place.
    val openPebbleMaps: Boolean = true,
    // With the AdaptiveInfo link: read Gmail, Calendar and Tasks every half hour and send what matters to the face.
    val gatherForFace: Boolean = true,
)
