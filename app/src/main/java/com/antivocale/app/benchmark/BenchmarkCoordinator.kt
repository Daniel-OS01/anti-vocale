package com.antivocale.app.benchmark

import android.content.Context
import com.antivocale.app.R
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.transcription.BackendConfig
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.InferenceProvider
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.transcription.TranscriptionLanguagePolicy
import com.antivocale.app.transcription.preferredLanguageFor
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * TASK-912: the ONE benchmark engine behind the Model tab's benchmark
 * button AND the test SPI's benchmark op. Extracted verbatim from
 * [com.antivocale.app.ui.viewmodel.BenchmarkViewModel] (which had been the
 * only starter): the gates, the config assembly (prefs + language policy +
 * provider resolution), the Cohere exec-lane routing with its ENTRY-keyed
 * result id, and the cancel race that kills the omni_runner subprocess.
 * The honesty rule this protects: whatever starts a benchmark, the button
 * or a script, it measures the same thing through the same assembly (no
 * parallel SPI-side config builder can drift from the dialog's).
 *
 * The caller owns the coroutine scope (the ViewModel passes its
 * viewModelScope, the SPI its async lane); this class owns the run: ONE
 * process-wide benchmark at a time, mirroring [BenchmarkManager.running].
 * Presentation is read off [state] and [targetName]; the ViewModel relays
 * them into the dialog, the SPI renders them as JSON.
 */
@Singleton
class BenchmarkCoordinator @Inject constructor(
    private val benchmarkManager: BenchmarkManager,
    private val backendManager: TranscriptionBackendManager,
    private val preferencesManager: PreferencesManager,
    // 2026-10-08: the external-record benchmark branch resolves the record
    // from the store the same way the orchestrator's load path does.
    private val externalModelStore: ExternalModelStore,
    // TASK-547: the phone-locale pin needs the DEVICE locale; the benchmark
    // must resolve it exactly like the orchestrator load path does.
    @ApplicationContext private val appContext: Context,
) {

    private data class BenchmarkTarget(
        val backendId: String,
        val modelPath: String,
        val displayName: String,
    )

    /** /simplify: the run's resolved pieces, named instead of a Triple whose slots only line up by position. */
    private data class RunTarget(
        val runBackend: com.antivocale.app.transcription.TranscriptionBackend,
        val config: BackendConfig,
        val resultModelId: String,
    )

    private val _state = MutableStateFlow<BenchmarkState>(BenchmarkState.Idle)
    val state: StateFlow<BenchmarkState> = _state.asStateFlow()

    private val _targetName = MutableStateFlow("")
    val targetName: StateFlow<String> = _targetName.asStateFlow()

    // TASK-912 review R1: this singleton is written from TWO lanes - the
    // dialog on Main (button, cancel, onCleared) and the SPI benchmark op on
    // the receiver's IO lane - so every mutation section is serialized behind
    // one lock and every field is @Volatile for the cross-thread reads
    // (the state polls). The sections are short and non-suspending (launch
    // only schedules), so a monitor is correct here.
    private val lock = Any()

    @Volatile
    private var runJob: Job? = null
    @Volatile
    private var lastTarget: BenchmarkTarget? = null

    /** The scope that started the current run (ownerCleared's identity check). */
    @Volatile
    private var ownerScope: CoroutineScope? = null

    fun startBenchmark(backendId: String, modelPath: String, displayName: String, scope: CoroutineScope) = synchronized(lock) {
        // Only the coroutine that starts a runner can kill it. A queued
        // benchmark may still be waiting on a transcription's audio mutex.
        runJob?.cancel()
        ownerScope = scope
        _targetName.value = displayName
        _state.value = BenchmarkState.Idle

        val cohere = BuiltInBackendIds.isCohereTranscribe(backendId)
        val engineId = if (cohere) com.antivocale.app.transcription.LlmTranscriptionBackend.BACKEND_ID else backendId
        val backend = backendManager.getBackend(engineId) ?: run {
            _state.value = BenchmarkState.Error(
                appContext.getString(R.string.benchmark_unknown_backend, backendId))
            return
        }
        // TASK-853: the harness builds a SHERPA config; whistle (its own
        // engine) is rejected HERE, at the root, so any future entry
        // point cannot re-open the unload-then-fail trap.
        if (BuiltInBackendIds.isWhistle(backendId)) {
            _state.value = BenchmarkState.Error(
                appContext.getString(R.string.benchmark_unsupported_engine))
            return
        }

        // Review F6: the rerun target is set only AFTER the gates, so a
        // rejected engine never becomes a rerunnable error loop.
        lastTarget = BenchmarkTarget(backendId, modelPath, displayName)

        // TASK-1176: the Cohere exec lane. The llm backend instance IS the
        // exec lane once initialized on a speech2text bundle (the LiteRT
        // init routes to OMNI_RUNNER, transcribeAudio dispatches the
        // omni_runner subprocess), so the SAME runBenchmark state machine
        // measures it honestly: wall time around the subprocess decode over
        // the bench sample, RTF derived from the sample duration. The
        // ModelTab click passes the variant's DIR path (the downloader
        // contract); the LiteRT config needs the litertlm FILE inside it.
        // Resolved on IO (a directory walk), inside the ONE launch block
        // below so both arms share the run/fold tail.
        runJob = scope.launch(Dispatchers.IO) {
            val job = currentCoroutineContext().job
            fun publish(state: BenchmarkState) = synchronized(lock) {
                if (job.isActive) _state.value = state
            }
            val target = if (cohere) {
                val bundleFile = resolveBundleFile(modelPath)
                if (bundleFile == null) {
                    publish(BenchmarkState.Error(
                        appContext.getString(R.string.benchmark_model_folder_missing, backendId)))
                    return@launch
                }
                // The result must be keyed by the ENTRY id, never the llm
                // backend id: a shared key would let a Cohere run overwrite
                // the Gemma card's cached benchmark result.
                RunTarget(backend,
                    BackendConfig.LiteRTConfig(modelPath = bundleFile.absolutePath),
                    backendId)
            } else {
                val cfg = buildConfig(backendId, modelPath, ::publish) ?: return@launch
                RunTarget(backend, cfg, backendId)
            }

            job.ensureActive()
            val result = benchmarkManager.runBenchmark(
                backend = target.runBackend,
                config = target.config,
                onProgress = { progress -> publish(BenchmarkState.Running(progress)) },
                resultModelId = target.resultModelId,
            )
            publish(result.fold(
                onSuccess = { BenchmarkState.Complete(it) },
                onFailure = { BenchmarkState.Error(it.message
                    ?: appContext.getString(R.string.benchmark_failed)) }
            ))
        }
    }

    /**
     * The generic path's config assembly (prefs reads + language resolution),
     * extracted from the launch body: the exec-lane arm and this builder are
     * the only per-id differences between the two routes. Returns null after
     * reporting the error state (missing record, unsupported engine).
     */
    private suspend fun buildConfig(
        backendId: String,
        modelPath: String,
        publish: (BenchmarkState) -> Unit,
    ): BackendConfig? {
        val threadCount = preferencesManager.threadCount.first()
        val providerPref = preferencesManager.inferenceProvider.first()
        val resolvedProvider = InferenceProvider.resolve(providerPref)

        // Same language resolution as the orchestrator's load path: the
        // benchmark must measure what transcription would actually run
        // with, and the "system" default must never reach the recognizer
        // as a literal language code.
        return if (backendId.startsWith(com.antivocale.app.data.ExternalModelRecord.BACKEND_ID_PREFIX)) {
            // 2026-10-08: external records load through ExternalConfig
            // (the record carries family/modelType/options); the old
            // SherpaOnnxConfig path only resolved bundled-catalog ids.
            val record = externalModelStore.byId(
                backendId.removePrefix(com.antivocale.app.data.ExternalModelRecord.BACKEND_ID_PREFIX))
                ?: run {
                    publish(BenchmarkState.Error(
                        appContext.getString(R.string.benchmark_model_folder_missing, backendId)))
                    return null
                }
            // KEEP IN SYNC with the orchestrator's loadExternalBackend
            // config assembly (same prefix strip, byId, language
            // resolution): the benchmark must measure what transcription
            // would actually run with.
            BackendConfig.ExternalConfig(
                record = record,
                numThreads = threadCount,
                languageOverride = TranscriptionLanguagePolicy.externalOverride(
                    record,
                    preference = preferencesManager.preferredLanguageFor {
                        TranscriptionLanguagePolicy.offeredLanguagesForExternal(record)
                    },
                    phoneLanguage = com.antivocale.app.util.LocaleManager.phoneLanguage(appContext),
                ),
                provider = resolvedProvider,
            )
        } else {
            val entry = BundledCatalog.byId(backendId) ?: run {
                publish(BenchmarkState.Error(
                    appContext.getString(R.string.benchmark_unsupported_engine)))
                return null
            }
            BackendConfig.SherpaOnnxConfig(
                modelDir = modelPath,
                numThreads = threadCount,
                language = TranscriptionLanguagePolicy.resolveForEntry(
                    phoneLanguage = com.antivocale.app.util.LocaleManager.phoneLanguage(appContext),
                    entry = entry,
                    preference = preferencesManager.preferredLanguageFor {
                        TranscriptionLanguagePolicy.offeredLanguages(modelPath, entry)
                    },
                ),
                provider = resolvedProvider
            )
        }
    }

    fun rerunBenchmark(scope: CoroutineScope) {
        val target = synchronized(lock) { lastTarget } ?: return
        startBenchmark(target.backendId, target.modelPath, target.displayName, scope)
    }

    /**
     * Review R3: returns whether a genuinely in-flight run was cancelled,
     * computed INSIDE the same critical section as the cancel itself (a
     * pre-snapshot would answer true for a run that finished in between).
     * The SPI op reports it; the dialog ignores the value.
     */
    fun cancelBenchmark(): Boolean = synchronized(lock) {
        val job = runJob ?: return false
        val inFlight = job.isActive
        job.cancel()
        runJob = null
        _state.value = BenchmarkState.Idle
        inFlight
    }

    /**
     * TASK-1176: the litertlm bundle FILE inside the variant directory the
     * ModelTab click passes (the downloader resolves the dir, the LiteRT
     * config needs the file). First match wins: a variant directory carries
     * exactly one bundle by catalog contract.
     */
    @androidx.annotation.VisibleForTesting
    internal fun resolveBundleFile(dirPath: String): java.io.File? =
        com.antivocale.app.transcription.LlmTranscriptionBackend
            .litertlmBundleIn(java.io.File(dirPath))

    /**
     * Review R2: the dismiss is scope-aware, like [ownerCleared]. Closing
     * the dialog must not wipe the presentation under a FOREIGN run (an
     * SPI-lane benchmark in flight would read idle until its next progress
     * write); the owner's dismiss resets as before.
     */
    fun dismissBenchmark(scope: CoroutineScope) = synchronized(lock) {
        if (runJob?.isActive != true || ownerScope === scope) {
            _state.value = BenchmarkState.Idle
            _targetName.value = ""
        }
    }

    /**
     * The ViewModel's onCleared half (the scope that owned the dialog run
     * is going away). Cancels ONLY that scope's run (an async-lane run the
     * SPI started must survive a tab navigation); when the OWNER clears and
     * nothing is left in flight, the presentation state resets so the next
     * dialog composes fresh, exactly as a per-ViewModel state flow died
     * with the ViewModel before the extraction. Review R4: a non-owner
     * clear resets nothing (an unrelated tab navigation must not erase an
     * SPI run's rerun target or its completed result).
     */
    fun ownerCleared(scope: CoroutineScope) = synchronized(lock) {
        val mine = ownerScope === scope
        if (mine && runJob?.isActive == true) {
            runJob?.cancel()
        }
        if (mine && runJob?.isActive != true) {
            _state.value = BenchmarkState.Idle
            _targetName.value = ""
            lastTarget = null
        }
    }
}
