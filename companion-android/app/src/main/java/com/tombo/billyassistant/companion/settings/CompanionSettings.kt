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
    // Where Billy's directions show: Google Maps on the phone, Pebble Maps on the watch, both (mirrored), or ask each time.
    val navigationHandling: NavigationHandling = NavigationHandling.PHONE,
)

enum class NavigationHandling(val key: String, val label: String) {
    PHONE("phone", "Phone only"),
    WATCH("watch", "Watch only (Pebble Maps)"),
    BOTH("both", "Both (mirror)"),
    ASK("ask", "Ask each time"),
    ;

    companion object {
        fun of(key: String?): NavigationHandling = values().firstOrNull { it.key == key } ?: PHONE
    }
}
