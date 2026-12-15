package com.tombo.billyassistant.companion.settings

data class CompanionSettings(
    val geminiApiKey: String = "",
    val googleMapsApiKey: String = "",
    val pebbleBridgeEnabled: Boolean = true,
    /** Model chosen in Billy Companion; blank = use the one picked in the watch app's settings. */
    val modelOverride: String = "",
    /** Model the watch app last asked for, shown on the setup screen. */
    val lastWatchModel: String = "",
    // Optional: the AdaptiveInfo watchface's connector link (its settings, Connector). Billy can then
    // see and change the face, and give it the exact place of a Google Maps navigation.
    val adaptiveInfoUrl: String = "",
    // When Billy starts Google Maps navigation, also open Pebble Maps on the watch to the same place.
    val openPebbleMaps: Boolean = true,
)
