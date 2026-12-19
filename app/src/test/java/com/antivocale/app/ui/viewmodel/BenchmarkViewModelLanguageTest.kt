package com.antivocale.app.ui.viewmodel

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.benchmark.BenchmarkCoordinator
import com.antivocale.app.benchmark.BenchmarkManager
import com.antivocale.app.benchmark.BenchmarkState
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ExternalModelSource
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.ModelFamily
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.transcription.BackendConfig
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.TranscriptionBackend
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.transcription.TranscriptionLanguagePolicy
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [31])
class BenchmarkViewModelLanguageTest : ViewModelTeardownTest() {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val preferences = FakePreferencesManager()
    private val externalStore = mockk<ExternalModelStore>()

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        BundledCatalog.load(context)
        preferences._transcriptionLanguage.value = TranscriptionLanguagePolicy.PREF_SYSTEM
        // Custom primary catches hardcoded Hebrew. Italian is supported by
        // both limited targets and must never be selected as a fallback.
        preferences.preferredLanguages.value = listOf("ru", "it", "he")
    }

    private fun configFor(id: String, path: String): BackendConfig = runBlocking {
        val manager = mockk<BenchmarkManager>()
        val backends = mockk<TranscriptionBackendManager>()
        val backend = mockk<TranscriptionBackend>()
        every { backends.getBackend(id) } returns backend
        val config = slot<BackendConfig>()
        coEvery { manager.runBenchmark(backend, capture(config), any(), id) } returns
            Result.failure(IllegalStateException("captured"))
        val coordinator = BenchmarkCoordinator(manager, backends, preferences, externalStore, context, mockk())
        val vm = register(BenchmarkViewModel(coordinator))
        vm.startBenchmark(id, path, "fixture")
        // The production job runs on real IO. Await its terminal state before
        // reading the slot or allowing the harness to tear down its mocks.
        val terminal = withTimeout(10_000) { vm.benchmarkState.first { it is BenchmarkState.Error } }
        assertEquals(BenchmarkState.Error("captured"), terminal)
        config.captured
    }

    @Test
    fun `built-in benchmark resolves the target variant rather than the saved model`() {
        val id = BuiltInBackendIds.WHISPER
        val entry = requireNotNull(BundledCatalog.byId(id))
        fun language(name: String): String {
            val path = "/models/" + requireNotNull(entry.variant(name)).dirName
            return (configFor(id, path) as BackendConfig.SherpaOnnxConfig).language
        }
        assertEquals("ru", language("small"))
        assertEquals("", language("distil-large-v3-it"))
    }

    @Test
    fun `external benchmark pins the primary only when the record offers it`() {
        fun language(id: String, languages: List<String>): String {
            val record = ExternalModelRecord(
                id = id, displayName = "fixture", dir = "/models/$id",
                family = ModelFamily.WHISPER, modelType = "whisper",
                languages = languages, source = ExternalModelSource.LOCAL,
                sourceUrl = null, files = emptyMap(), sizeBytes = 0, importedAt = 0,
            )
            coEvery { externalStore.byId(id) } returns record
            return (configFor(record.backendId, record.dir) as BackendConfig.ExternalConfig).languageOverride
        }
        assertEquals("ru", language("multilingual", listOf("he", "ru", "it")))
        assertEquals("", language("limited", listOf("it")))
    }
}
