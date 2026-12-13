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

    @Test
    fun `english captions are off on a fresh install`() {
        assertFalse(PlayerPreferences().liveCaptionsDeveloperEnglish)
    }

    @Test
    fun `an update never turns english captions on, even if the old debug switch was on`() {
        // stored by 0.21.5 and earlier after the user tried "Show English text (debug)"
        val json = Json { ignoreUnknownKeys = true }
        val preferences = json.decodeFromString<PlayerPreferences>(
            """{"liveCaptionsShowEnglishDebug":true,"liveCaptionsEnabled":true}""",
        )
        assertFalse(preferences.liveCaptionsDeveloperEnglish)
        assertTrue(preferences.liveCaptionsEnabled)
        // and the default is never written out as true
        assertFalse(json.encodeToString(PlayerPreferences()).contains("liveCaptionsDeveloperEnglish\":true"))
    }

    @Test
    fun `the speech recognizer is chosen automatically by default`() {
        assertEquals(LiveCaptionsAsrEngine.AUTO, PlayerPreferences().liveCaptionsAsrEngine)
    }
}
