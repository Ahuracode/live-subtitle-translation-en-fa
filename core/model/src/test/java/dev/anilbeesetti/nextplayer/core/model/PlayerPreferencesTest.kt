package dev.anilbeesetti.nextplayer.core.model

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerPreferencesTest {
    @Test
    fun `existing preferences keep tunneled playback disabled`() {
        val preferences = Json.decodeFromString<PlayerPreferences>(
            string = """{"autoplay":false,"preferredAudioLanguage":"en"}""",
        )

        assertFalse(preferences.enableTunneledPlayback)
        assertFalse(preferences.autoplay)
        assertEquals(
            "en",
            preferences.preferredAudioLanguage,
        )
    }

    @Test
    fun `tunneled playback survives serialization`() {
        val preferences = PlayerPreferences(enableTunneledPlayback = true)
        val restored = Json.decodeFromString<PlayerPreferences>(
            Json.encodeToString(value = preferences),
        )

        assertTrue(restored.enableTunneledPlayback)
        assertEquals(
            preferences,
            restored,
        )
    }

    @Test
    fun `live captions are on by default, also for preferences saved before the update`() {
        assertTrue(PlayerPreferences().liveCaptionsEnabled)
        // the app's serializer (PlayerPreferencesSerializer) uses Json defaults: no encodeDefaults
        val saved = Json.encodeToString(value = PlayerPreferences(autoplay = false))
        assertFalse(saved.contains("liveCaptionsEnabled"))
        assertTrue(
            Json.decodeFromString<PlayerPreferences>(
                """{"autoplay":false,"liveCaptionsTextSize":22}""",
            ).liveCaptionsEnabled,
        )
    }

    @Test
    fun `turning live captions off is remembered`() {
        val saved = Json.encodeToString(value = PlayerPreferences(liveCaptionsEnabled = false))
        assertFalse(Json.decodeFromString<PlayerPreferences>(saved).liveCaptionsEnabled)
    }
}
