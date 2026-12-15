package com.tombo.billyassistant.companion.settings

import android.content.Context

class SettingsStore(context: Context) {
    private val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun load(): CompanionSettings {
        return CompanionSettings(
            geminiApiKey = preferences.getString(KEY_GEMINI_API_KEY, "").orEmpty(),
            googleMapsApiKey = preferences.getString(KEY_GOOGLE_MAPS_API_KEY, "").orEmpty(),
            pebbleBridgeEnabled = preferences.getBoolean(KEY_PEBBLE_BRIDGE_ENABLED, true),
            adaptiveInfoUrl = preferences.getString(KEY_ADAPTIVEINFO_URL, "").orEmpty(),
            openPebbleMaps = preferences.getBoolean(KEY_OPEN_PEBBLE_MAPS, true),
            gatherForFace = preferences.getBoolean(KEY_GATHER_FOR_FACE, true),
        )
    }

    fun save(settings: CompanionSettings) {
        preferences.edit()
            .putString(KEY_GEMINI_API_KEY, settings.geminiApiKey)
            .putString(KEY_GOOGLE_MAPS_API_KEY, settings.googleMapsApiKey)
            .putBoolean(KEY_PEBBLE_BRIDGE_ENABLED, settings.pebbleBridgeEnabled)
            .putString(KEY_ADAPTIVEINFO_URL, settings.adaptiveInfoUrl.trim())
            .putBoolean(KEY_OPEN_PEBBLE_MAPS, settings.openPebbleMaps)
            .putBoolean(KEY_GATHER_FOR_FACE, settings.gatherForFace)
            .apply()
    }

    companion object {
        private const val PREFERENCES_NAME = "billy_companion_settings"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_GOOGLE_MAPS_API_KEY = "google_maps_api_key"
        private const val KEY_PEBBLE_BRIDGE_ENABLED = "pebble_bridge_enabled"
        private const val KEY_ADAPTIVEINFO_URL = "adaptiveinfo_url"
        private const val KEY_OPEN_PEBBLE_MAPS = "open_pebble_maps"
        private const val KEY_GATHER_FOR_FACE = "gather_for_face"
    }
}
