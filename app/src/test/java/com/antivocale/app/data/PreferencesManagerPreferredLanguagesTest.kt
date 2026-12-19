package com.antivocale.app.data

import android.app.Application
import com.antivocale.app.testing.TempDataStoreRule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PreferencesManagerPreferredLanguagesTest {
    @get:Rule
    val store = TempDataStoreRule("preferred-languages")

    @Test
    fun `editing priorities preserves the pin until using the primary clears it in cache and storage`() = runBlocking {
        val prefs = store.prefs
        assertEquals(listOf("he", "ru", "en"), prefs.preferredLanguages.first())
        prefs.saveTranscriptionLanguage("en")
        prefs.savePreferredLanguages(listOf("ru", "he", "ru"), usePrimary = false)
        assertEquals(listOf("ru", "he"), prefs.preferredLanguages.first())
        assertEquals("en", prefs.transcriptionLanguage.first())

        prefs.savePreferredLanguages(listOf("he", "ru"), usePrimary = true)
        // The first emission comes from the manager cache. A fresh manager checks the disk state.
        assertEquals(PreferencesManager.DEFAULT_TRANSCRIPTION_LANGUAGE, prefs.transcriptionLanguage.first())
        val reopened = PreferencesManagerImpl(store.context, store.dataStore).apply { initialize() }
        assertEquals(PreferencesManager.DEFAULT_TRANSCRIPTION_LANGUAGE, reopened.transcriptionLanguage.first())
        assertEquals(listOf("he", "ru"), reopened.preferredLanguages.first())
    }
}
