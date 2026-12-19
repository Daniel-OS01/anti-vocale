package com.antivocale.app.ui.viewmodel

import android.content.Context
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import com.antivocale.app.util.SubtitleFormatter
import com.antivocale.app.util.onFailureRethrowingCancel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.antivocale.app.R
import com.antivocale.app.audio.AudioDurationPolicy
import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.audio.MemoryReadings
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.TimedSegmentsConverter
import com.antivocale.app.data.local.LogEntity
import com.antivocale.app.data.local.toEntity
import com.antivocale.app.data.local.toLogEntry
import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.InstalledBackend
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.ScheduledFolderStore
import com.antivocale.app.data.DeviceCountry
import com.antivocale.app.data.OriginFacts
import com.antivocale.app.data.ScopeProfileSource
import com.antivocale.app.data.ScopeProfileStore
import com.antivocale.app.data.ScopeRedoPlanner
import com.antivocale.app.data.SourceOrigin
import com.antivocale.app.data.SourceKind
import com.antivocale.app.data.WatchedFolder
import com.antivocale.app.data.effectiveSourceOrigin
import com.antivocale.app.data.VoiceNoteDuplicateGuard
import com.antivocale.app.data.TranscriptionCalibrator
import com.antivocale.app.data.TranscriptionProfile
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.download.CatalogModelValidator
import com.antivocale.app.service.AudioRequestIntent
import com.antivocale.app.service.BulkRedoReport
import com.antivocale.app.service.HistoryBulkRedo
import com.antivocale.app.service.PreparedBatch
import com.antivocale.app.service.BubbleConversations
import com.antivocale.app.service.InferenceEnqueue
import com.antivocale.app.service.InferenceService
import com.antivocale.app.service.LongAudioDecider
import com.antivocale.app.service.RetranscribeIntent
import com.antivocale.app.util.LocaleManager
import com.antivocale.app.util.SharedAudioHandler
import com.antivocale.app.util.parentFolderNameFromDocumentId
import com.antivocale.app.transcription.BackendRegistry
import com.antivocale.app.transcription.ScopeChain
import com.antivocale.app.ui.tabs.HistoryGroupScope
import com.antivocale.app.ui.tabs.senderKeyForRow
import com.antivocale.app.ui.tabs.storedRuleIn
import com.antivocale.app.ui.tabs.watchedFolderIn
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.transcription.TranscriptionOrchestrator
import com.antivocale.app.transcription.TranscriptFuzzySearch
import com.antivocale.app.transcription.TranscriptionLanguagePolicy
import com.antivocale.app.transcription.preCopyGateForSelectedBackend
import com.antivocale.app.transcription.variantAwareDisplayName
import com.antivocale.app.ui.tabs.HistorySelection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

data class LogEntry(
    val id: String = UUID.randomUUID().toString(),
    val timestamp: Long = System.currentTimeMillis(),
    val taskId: String,
    val type: Type,
    val status: Status,
    val prompt: String = "",
    val result: String = "",
    val errorMessage: String? = null,
    val durationMs: Long = 0,
    val filePath: String? = null,
    val audioDurationSeconds: Double = 0.0,
    val sourcePackageName: String? = null,
    val isPartial: Boolean = false,
    val failedChunkCount: Int = 0,
    /** Display name of the model that produced this transcription (GH #45; null on old rows). */
    val modelName: String? = null,
    /** TASK-736: the voice note's sender (null on old rows and unmatched shares). */
    val senderName: String? = null,
    /** TASK-276 AC3: raw ASR text pre-punctuation, when the pass changed it.
     *  WRITE-PATH ONLY (TASK-1132): excluded from every list projection (a
     *  marathon row's raw is multi-MB and rides the CursorWindow), so it is
     *  structurally null on the UI side; the expanded card's original block
     *  reads exclusively through [LogsViewModel.rawTranscriptFlow] (the
     *  store's sliced point read). */
    val rawTranscript: String? = null,
    /** TASK-121.4: the AI summary of a long transcript, when the pass produced one. */
    val summary: String? = null,
    /** TASK-494: stable token from the entity; rendered localized. */
    val summarySkipReason: String? = null,
    /** TASK-1058: stable token for why a run with speaker labels on
     *  delivered unlabeled text (SpeakerTimeline's SKIP_* tokens);
     *  rendered localized at the History caption. */
    val speakerSkipReason: String? = null,
    /** GH #92: JSON-serialized timed cues (raw passthrough; see
     *  TimedSegmentsConverter). WRITE-PATH ONLY (TASK-599): both list
     *  projections deliberately exclude this column, so it is structurally
     *  null on the UI side; reads go exclusively through
     *  LogsViewModel.speakerAnnotatedFlow / segmentsFlow (the parts seam's
     *  full-cues reads since TASK-1122 increment 2). Do NOT
     *  "fix" it by adding the column back (pinned heap-churn regression,
     *  LogDaoProjectionTest). */
    val segments: String? = null,
    /** TASK-570: structured failure diagnostics JSON (raw passthrough; see
     *  FailureContextJson); present on ERROR rows written since v9. */
    val failureContext: String? = null,
    /** TASK-512: JSON processing context (raw passthrough; see
     *  ProcessingContextConverter); present on SUCCESS rows since v10. */
    val processingContext: String? = null,
    /** GH #43: the superseded fast first-pass transcript (two-pass runs).
     *  WRITE-PATH ONLY (TASK-595): excluded from both list projections
     *  (it duplicates the transcript and rides every interim re-emit), so
     *  structurally null on the UI side; reads go exclusively through
     *  LogsViewModel.firstPassFlow (the store's sliced read since
     *  TASK-1132; the whole-column DAO query is gone). Do NOT add it back
     *  to the projections (pinned, LogDaoProjectionTest); the column-scoped
     *  write family (TASK-390/TASK-1130) keeps it out of every round-trip. */
    val firstPassTranscript: String? = null,
    /** TASK-546: backend-reported language (null on old rows and text entries). */
    val detectedLanguage: String? = null,
    /** TASK-546: the policy-resolved pin in force at transcription time. */
    val languagePin: String? = null,
    /** TASK-820: the auto-save outcome, persisted for EVERY save attempt
     *  (share and non-share origins alike; the notification only exists on
     *  shares). At most one of the three is non-null; all null = no save
     *  ran (pre-v14 rows, or the folder was not configured). */
    val savedFolderName: String? = null,
    val savedFileName: String? = null,
    val saveFailureReason: String? = null,
    /** TASK-842: the intake content hash (the interactive duplicate
     *  guard's key); null on every producer that predates the guard. */
    val contentHash: String? = null,
    /** TASK-909/904: the load retried on a sibling variant and succeeded;
     *  the History row carries the localized note. */
    val switchedToSibling: Boolean = false,
    /** R3: the request origin and its folder facts; see the LogEntity twins. */
    val sourceKind: String? = null,
    val sourceFolderKey: String? = null,
    val sourceFolderName: String? = null,
    val sourceSubPath: String? = null,
    /** TASK-1040: when the ORIGINAL voice message was sent/recorded, when
     *  the source exposed an honest moment (see LogEntity's twin); null on
     *  rows whose source has none. */
    val originTimestampMs: Long? = null,
    /** TASK-1122 (GH #190): true when [result] is only the inline prefix of
     *  a spilled transcript (see LogEntity's twin). Display surfaces render
     *  the prefix by design; copy/share arms that need the whole text go
     *  through [fullTextOf]. */
    val resultInParts: Boolean = false,
    /** TASK-1122 increment 2: true when [segments] (the cues JSON) is only
     *  the inline prefix of a spilled cues payload (see LogEntity's twin).
     *  List/preview surfaces read the prefix by design; the full-cues
     *  consumers (the timed-format share arms, the word-tap chain, the
     *  annotated derivation) go through the seam's fullCues read. */
    val segmentsInParts: Boolean = false,
) {
    enum class Type { TEXT, AUDIO }

    /**
     * TASK-1037 (GH #190): PAUSED is a live-session row state (a
     * resumable run parked at a chunk boundary). Appended last so the
     * existing ordinals stay stable; statuses persist by name. Every
     * dispatch site renders it like PROCESSING for now; the distinct
     * paused icon, label and actions are phase 4.
     */
    enum class Status { QUEUED, PROCESSING, SUCCESS, ERROR, PAUSED }

    /** A final transcript (the collapsed preview and Share gate on it). */
    val hasCompletedResult: Boolean
        get() = hasCompletedResult(status, result)

    /**
     * TASK-711 (GH #123): a transcript exists and Copy delivers it, final or
     * interim (PROCESSING with text: mid-ASR progressive saves, or the
     * post-ASR summary tail). Interim copy matches exactly what the row
     * displays, which may be partial; the PROCESSING icon keeps the state
     * marked. Share and the collapsed preview stay on [hasCompletedResult].
     * ERROR rows are excluded by design even when they carry salvaged
     * text (TASK-568: the expanded card gives that text its own copy
     * affordance; the menu/swipe gates key on delivery, not salvage).
     */
    val hasCopyableResult: Boolean
        get() = hasCopyableResult(status, result)
}

/**
 * The Share-gate law over (status, text): a final, non-empty transcript.
 * TASK-1207: the reading surfaces (sheet/bubble) share this with the
 * History gates instead of re-expressing it inline; the text operand is
 * whatever rendered form the caller holds (raw result or the TASK-598
 * annotated transcript; the annotation preserves non-emptiness).
 */
fun hasCompletedResult(status: LogEntry.Status, text: String): Boolean =
    status == LogEntry.Status.SUCCESS && text.isNotEmpty()

/** The TASK-711 copy law over (status, text); see [LogEntry.hasCopyableResult]. */
fun hasCopyableResult(status: LogEntry.Status, text: String): Boolean =
    text.isNotEmpty() && (status == LogEntry.Status.SUCCESS ||
        status == LogEntry.Status.PROCESSING || status == LogEntry.Status.PAUSED)

/**
 * A partial-transcription state younger than this is treated as an IN-FLIGHT transcription
 * (progressive transcription re-saves it roughly every 5s), so the "was interrupted" recovery
 * dialog is suppressed to avoid a false alarm while a transcription is actively running (issue #11).
 * State older than this means the transcription stopped progressing (process likely died
 * mid-transcription) → a genuine interruption worth offering to recover.
 */
private const val RECOVERY_STALE_THRESHOLD_MS = 15_000L

/** A parked transcript is a fallback when no work is active or queued. */
internal fun selectActiveTranscription(rows: List<LogEntry>): LogEntry? =
    rows.firstOrNull { it.status == LogEntry.Status.PROCESSING && it.result.isNotEmpty() }
        ?: rows.firstOrNull { it.status == LogEntry.Status.PROCESSING }
        ?: rows.firstOrNull { it.status == LogEntry.Status.QUEUED }
        ?: rows.firstOrNull { it.status == LogEntry.Status.PAUSED }

@HiltViewModel
class LogsViewModel @Inject constructor(
    private val transcriptionBackendManager: TranscriptionBackendManager,
    private val logDao: LogDao,
    private val preferencesManager: PreferencesManager,
    private val backendRegistry: BackendRegistry,
    private val audioPreprocessor: AudioPreprocessor,
    private val transcriptionCalibrator: TranscriptionCalibrator,
    /** TASK-546 AC3: the offered-language derivation's reactive source (the
     *  Settings picker's owner; collected so the two pickers cannot drift). */
    private val activeModelRepository: ActiveModelRepository,
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: Context,
    /** TASK-842 browse arm: the model-name derivation the rows stamp. */
    private val orchestrator: TranscriptionOrchestrator,
    /** TASK-842 browse arm: the duplicate lookup (shares the guard). */
    private val duplicateGuard: VoiceNoteDuplicateGuard,
    /** R3: the watched folders History names its folder sections after. */
    private val scheduledFolderStore: ScheduledFolderStore,
    /** R6: the rule editor's outcome line and language codes (shared with
     *  the Settings rules pages, so the History long-press cannot drift). */
    private val profileOutcomeSource: ProfileOutcomeSource,
    /** R6: the per-sender rules the History sender long-press edits. */
    private val scopeProfileStore: ScopeProfileStore,
    /** The History bulk redo runner (prepare, enqueue, discard). */
    private val historyBulkRedo: HistoryBulkRedo,
    /** The profile a folder or subfolder rule resolves to, for the redo offer after a save. */
    private val scopeProfileSource: ScopeProfileSource,
    /** TASK-934: the staged-copy reclaims survive a ViewModel clear (a tap
     *  followed by leaving History must not cancel the delete; viewModelScope
     *  would), and TASK-1114's original-audio share must outlive its row.
     *  Tests omit this parameter; production gets @ApplicationScope. */
    @com.antivocale.app.di.ApplicationScope private val appScope: CoroutineScope = CoroutineScope(Dispatchers.IO),
    /** TASK-1122 (GH #190): the transcript-parts seam (the full-text
     *  consumers' one owner; see [fullTextOf]). */
    private val transcriptTextStore: com.antivocale.app.data.local.TranscriptTextStore,
    /** TASK-1147: every IO hop in this ViewModel (intake copy/hash, staged-
     *  copy reclaims, duration probe, full-text assembly). Production rides
     *  the [com.antivocale.app.di.IoDispatcher] binding; the default keeps
     *  direct test constructions on the real pool (the appScope contract two
     *  params above), and a suite that needs deterministic hops substitutes
     *  its own dispatcher. */
    @com.antivocale.app.di.IoDispatcher
    private val ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    companion object {
        private const val TAG = "LogsViewModel"

        /**
         * F1 error-notification id: fixed, inside the free headroom of the
         * reserved-range contract (2501..2999; see
         * ResultNotificationFactory's band table).
         */
        internal const val HISTORY_ERROR_NOTIFICATION_ID = 2501
    }

    /**
     * Review Y6: one lock around the duplicate-hit window only (set the
     * pending slot, await the dialog gate). Copy and hash run outside, so a
     * second pick's fresh files proceed while a first pick's dialog pends; a
     * second pick's duplicate queues here (FIFO), so the single-slot
     * [pendingBrowseDuplicate] can never be overwritten mid-dialog.
     */
    private val intakeMutex = Mutex()

    /**
     * Pending long-audio warning (TASK-432): non-null while the advisory dialog
     * is showing; [onConfirm] carries the deferred dispatch. Once per request,
     * never persisted.
     */
    data class LongAudioWarning(
        val durationMinutes: Int,
        val estimateMinutes: Long,
        val isRough: Boolean,
        val modelDisplayName: String,
        /** TASK-1042: the device's retention budget cannot hold the label
         *  timeline for this duration (the TASK-597/TASK-728 gate will drop
         *  labels partway); the dialog says so upfront. False when labels
         *  are disabled, the fit is fine, or the run never collects. */
        val speakerLabelsAtRisk: Boolean = false,
        val onConfirm: () -> Unit,
        /** Decline (TASK-934): reclaims what the arming side staged. The
         *  retranscribe arm passes null (its file is the row's original). */
        val onCancel: (() -> Unit)? = null,
    )

    /** Stateless; built from this ViewModel's own dependencies so the
     *  constructor (and every test that builds it) stays unchanged. */
    private val longAudioDecider = LongAudioDecider(
        audioPreprocessor, backendRegistry, preferencesManager,
        transcriptionBackendManager, transcriptionCalibrator,
    )

    private val _pendingLongAudioWarning = MutableStateFlow<LongAudioWarning?>(null)
    val pendingLongAudioWarning: StateFlow<LongAudioWarning?> = _pendingLongAudioWarning.asStateFlow()

    fun confirmLongAudioWarning() {
        val warning = _pendingLongAudioWarning.value ?: return
        _pendingLongAudioWarning.value = null
        warning.onConfirm()
    }

    fun cancelLongAudioWarning() {
        val warning = _pendingLongAudioWarning.value ?: return
        _pendingLongAudioWarning.value = null
        warning.onCancel?.invoke()
    }

    val logs: StateFlow<List<LogEntry>> = logDao.getAll()
        .map { entities -> entities.map { it.toLogEntry() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    /**
     * TASK-911: the History search has two modes. LITERAL is the SQL LIKE
     * search (exact substring, TASK-613 escaping contract). SIMILAR scores
     * the same recent window with [TranscriptFuzzySearch] so a keyword the
     * recognizer mis-heard (gemination, vowel shift, voicing) still lands:
     * both DAO queries are the same recent-first LIMIT 500 over `result`,
     * so the fuzzy arm sees exactly the rows the literal one can.
     */
    enum class SearchMode { LITERAL, SIMILAR }

    private val _searchMode = MutableStateFlow(SearchMode.LITERAL)
    val searchMode: StateFlow<SearchMode> = _searchMode.asStateFlow()

    fun toggleSearchMode() {
        _searchMode.value =
            if (_searchMode.value == SearchMode.LITERAL) SearchMode.SIMILAR else SearchMode.LITERAL
    }

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    val filteredLogs: StateFlow<List<LogEntry>> =
        combine(_searchQuery, _searchMode) { query, mode -> query to mode }
            // Before flatMapLatest, so a keystroke storm neither starts the
            // DAO query nor the scoring pass (cancellation alone would only
            // cut them mid-flight). The blank arm skips the delay: debounce
            // defers first values too, and the default list must not flash
            // the no-results state on every fresh subscription.
            .debounce { if (it.first.isBlank()) 0L else 150L }
            .flatMapLatest { (query, mode) ->
                when {
                    query.isBlank() -> logDao.getAll()
                    mode == SearchMode.LITERAL -> logDao.searchAll(query)
                    // One scoring pass per row feeds both the filter and the
                    // best-first ranking (the shared scoreRanked helper, so
                    // the SPI search op cannot diverge from this ordering);
                    // Default because scoring 500 rows is real CPU and
                    // stateIn collects on the main thread.
                    else -> logDao.getAll()
                        // TASK-1122 (GH #190): the scorer's source is the
                        // assembled full text (a spilled row's list field
                        // is the prefix; scoring it would drift from the
                        // pre-parts golden for exactly the rows that
                        // spill). The store's reassembledRows is the ONE
                        // shared shape; the SPI search oracle rides it too,
                        // so the pinned one-ranking contract holds.
                        .map { rows -> transcriptTextStore.reassembledRows(rows) }
                        .map { rows ->
                            TranscriptFuzzySearch.scoreRanked(rows, query) { it.result }.map { it.second }
                        }
                        .flowOn(Dispatchers.Default)
                }
            }.map { entities -> entities.map { it.toLogEntry() } }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeTranscription: StateFlow<LogEntry?> = logs.map { selectActiveTranscription(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /**
     * TASK-1037 phase 4: the task id owning the live, pausable session
     * stint (the orchestrator's tracker; the serial queue means at most
     * one). History shows the Pause action on exactly that row; null
     * while nothing long-form runs, so short transcriptions never offer
     * a dead button.
     */
    val pausableTaskId: StateFlow<String?> = orchestrator.activeSessionTaskIdFlow

    private val _interruptedTranscription = MutableStateFlow<String?>(null)
    val interruptedTranscription: StateFlow<String?> = _interruptedTranscription.asStateFlow()

    init {
        // TASK-650 F5: keep the signature snapshot live while the History
        // tab is subscribed so its non-suspend copy/share helpers sign with
        // the current preference state.
        viewModelScope.launch {
            combine(
                preferencesManager.signatureEnabled,
                preferencesManager.signatureText,
                preferencesManager.signaturePosition,
            ) { enabled, text, position ->
                com.antivocale.app.util.TranscriptSignature.Spec(
                    text = if (enabled) text else "",
                    position = position,
                )
            }.collect { com.antivocale.app.util.TranscriptSignature.lastResolved = it }
        }

        viewModelScope.launch {
            // TASK-1133 review: runCatching, because a sick disk makes the
            // Room read throw (CorruptionRecoveringOpenHelperFactory
            // rethrows its second failure by policy) and an uncaught
            // exception here would crash at every History open; no offer
            // beats a crash loop.
            runCatching {
                // Gate on staleness FIRST (issue #11): a fresh partial state
                // means a transcription is still in flight (the tick
                // refreshes every ~5s), and reading the timestamp alone
                // skips the multi-MB seed join the fresh case never uses.
                val timestamp = preferencesManager.partialTranscriptionTimestamp.first()
                if (timestamp == null) return@runCatching
                val ageMs = System.currentTimeMillis() - timestamp
                if (ageMs < RECOVERY_STALE_THRESHOLD_MS) {
                    // Fresh: leave the state; the orchestrator's terminal
                    // clear wipes it on completion, or a later init
                    // re-evaluates it as stale.
                    return@runCatching
                }
                // Stale, so the offer path: the seed text lives in the parts
                // store; the preferences flow stays as the LEGACY fallback
                // (a seed armed by a pre-store build still reads there).
                val text = transcriptTextStore.seedText()
                    ?: preferencesManager.partialTranscriptionText.first()
                    ?: return@runCatching
                _interruptedTranscription.value = text
                // Both surfaces, store first (the clear's torn ordering
                // rule); clearing the prefs alone would leave the store's
                // seed re-offering at every init.
                transcriptTextStore.clearSeed()
                preferencesManager.clearPartialTranscriptionState()
            }.onFailureRethrowingCancel()
        }
    }

    fun dismissInterruptedTranscription() {
        _interruptedTranscription.value = null
    }

    fun addLog(entry: LogEntry) {
        viewModelScope.launch {
            logDao.insert(entry.toEntity())
        }
    }

    /**
     * TASK-500: user-facing errors on the History snackbar (browse FAB
     * failures, and the guarded FGS starts below), as EVENTS: a StateFlow
     * would conflate an identical consecutive error into silence while the
     * first snackbar is still showing.
     */
    private val _historyError = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val historyError: kotlinx.coroutines.flow.SharedFlow<String> = _historyError

    /**
     * F1 (code review): with no History tab composed (Crossfade disposes it)
     * or the app backgrounded, a SharedFlow event reaches nobody and the
     * failure would evaporate. When nobody is listening, the message rides
     * a notification instead; the snackbar path stays for the common case.
     */
    private fun reportHistoryError(message: String) {
        if (_historyError.subscriptionCount.value > 0) {
            _historyError.tryEmit(message)
        } else {
            postHistoryErrorNotification(message)
        }
    }

    /** Review Y5: one owner of the not-added wording; every browse-intake
     *  failure arm reports through here. */
    private fun reportFailedToProcess(localizedContext: Context) {
        reportHistoryError(localizedContext.getString(R.string.failed_to_process_audio))
    }

    private fun postHistoryErrorNotification(message: String) {
        // Sibling parity (code review): the result channel like the share
        // error path, a contentIntent opening the app, NOT the Tasker
        // fallback channel (a user silencing that channel would lose these).
        val nm = appContext.getSystemService(android.app.NotificationManager::class.java)
        com.antivocale.app.util.AppNotificationChannel.TRANSCRIPTION_RESULT.create(appContext)
        val contentIntent = android.app.PendingIntent.getActivity(
            appContext, 0,
            android.content.Intent(appContext, com.antivocale.app.MainActivity::class.java),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = androidx.core.app.NotificationCompat.Builder(
            appContext, com.antivocale.app.util.AppNotificationChannel.TRANSCRIPTION_RESULT.id
        )
            .setContentTitle(appContext.getString(com.antivocale.app.R.string.app_name))
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        nm.notify(HISTORY_ERROR_NOTIFICATION_ID, notification)
    }

    /**
     * TASK-927 review V1: the multi pick's sequential intake. File N+1's
     * intake starts only after file N resolves (answered dialog or clean
     * enqueue), so the single-slot [pendingBrowseDuplicate] state can never
     * be overwritten mid-batch: the overwritten file used to lose its dialog
     * silently and never enqueue. Review Y6: a second pick's fresh files
     * (copy, hash, clean enqueue) proceed while a first pick's dialog pends;
     * only its duplicate files queue on [transcribeLocalFile]'s intake lock,
     * so the single-slot pending state is never overwritten mid-dialog. A
     * failure in one file's intake is reported and does
     * not skip the remaining files (review W4: a Throwable here used to be
     * Log.e-only, a dropped file the user never heard about).
     */
    fun transcribeLocalFiles(context: Context, uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            // Review Y5: the in-app locale is per batch, not per file; user-
            // facing strings resolve through it because on API 26-32
            // setApplicationLocales reaches Activity contexts only, so raw
            // applicationContext.getString would ignore a pinned app language
            // (code-review finding 4 on the browse flow).
            val localizedContext = LocaleManager.updateContextLocale(
                context.applicationContext)
            for (uri in uris) {
                try {
                    transcribeLocalFile(uri, localizedContext)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.e(TAG, "Browse intake failed for $uri", t)
                    reportFailedToProcess(localizedContext)
                }
            }
        }
    }

    /**
     * TASK-500: the History browse FAB. Copies the picked file through the
     * SAME shared-audio path as the share receiver (format-agnostic copy,
     * free-space pre-copy check, app-storage copy) and enqueues it on the
     * inference service with source "browse": not a share request, so no
     * share-back affordances, exactly like a Tasker-initiated local file.
     * Suspending: on a duplicate hit it waits for the open-or-reprocess
     * dialog to resolve (review V1), holding the intake lock only across
     * that gate (review Y6). Private so [transcribeLocalFiles] stays the
     * only door: the locale-correctness contract rides on its per-batch
     * [localizedContext] resolution (review Y5).
     */
    private suspend fun transcribeLocalFile(
        uri: Uri,
        localizedContext: Context,
    ) {
        // The applicationContext, never the Activity: the copy is blocking IO
        // with no suspension points, so the coroutine can outlive the
        // Activity's teardown, and nothing here needs the Activity.
        val appContext = localizedContext.applicationContext
        withContext(ioDispatcher) {
            // copyToAppStorage never throws: every path lands in a
            // CopyResult variant (the FGS start below is the throwing step).
            // TASK-1129: the gate rides the SELECTED backend (the one the
            // orchestrator resolves for the override-less enqueue below).
            val result = SharedAudioHandler.copyToAppStorage(
                appContext, uri,
                preCopyGate = transcriptionBackendManager.preCopyGateForSelectedBackend(
                    backendRegistry, preferencesManager),
            )
            val localPath = when (result) {
                is SharedAudioHandler.CopyResult.Success -> result.path
                // Every failure variant carries its own localized message
                // (single definition next to the sealed class).
                else -> {
                    reportHistoryError(result.userMessage(localizedContext))
                    return@withContext
                }
            }

            // TASK-842 browse arm: hash once (IO, size-capped by the
            // guard), then the ONE-owner lookup. On a hit the
            // open-or-reprocess dialog owns the request; reprocess resumes
            // the normal flow. The closure captures only the hash, never
            // the hit's row (the transcript text must not linger in the
            // pending state).
            val contentHash = duplicateGuard.hashOnIo(localPath)
            val documentId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
            val sourceFolderName = parentFolderNameFromDocumentId(documentId)
            // TASK-1040: the provider's last-modified, read while the URI
            // grant is held (null when the provider exposes none).
            val originTimestampMs =
                com.antivocale.app.util.SourceTimestamps.lastModifiedOrNull(appContext, uri)
            if (contentHash != null) {
                val hit = duplicateGuard.lookup(appContext, orchestrator, contentHash)
                if (hit != null) {
                    // Review Y6: only this window holds the intake lock (set
                    // the pending slot, await the gate); the copy and the hash
                    // above ran outside it, so a second batch's fresh files
                    // proceed while this dialog pends and its duplicates queue
                    // here, keeping the single slot overwrite-free.
                    intakeMutex.withLock {
                        val dialogResolved = CompletableDeferred<Unit>()
                        _pendingBrowseDuplicate.value = PendingBrowseDuplicate(
                            existingTaskId = hit.existingTaskId,
                            modelName = hit.modelName,
                            localPath = localPath,
                            continueRequest = {
                                continueBrowseIntake(
                                    appContext, localPath, localizedContext, contentHash, sourceFolderName, originTimestampMs)
                            },
                            resolved = dialogResolved,
                        )
                        // Review V1: hold this intake's slot until the dialog
                        // resolves; both arms (Open, Reprocess) reach the
                        // gate through [dismissPending], which clears the
                        // slot BEFORE completing it (the TASK-1147 ordering
                        // contract). Round-3 review: the dialog is app STATE, not a
                        // composition: it re-presents on every History
                        // recomposition (rotation included), so leaving the
                        // tab parks this batch until the user returns and
                        // answers it. No timer (it cancelled dialogs a slow
                        // reader was still using) and no disposal hook (an
                        // activity recreation for a config change MainActivity
                        // does not handle would cancel a live dialog and
                        // report a file that never failed).
                        dialogResolved.await()
                    }
                    return@withContext
                }
            }

            continueBrowseIntake(appContext, localPath, localizedContext, contentHash, sourceFolderName, originTimestampMs)
        }
    }

    /**
     * TASK-842 browse arm: a duplicate hit at browse intake, held for the
     * History tab's dialog. [continueRequest] resumes the intake past the
     * guard (the reprocess arm); [existingTaskId] names the row to open;
     * [localPath] is the staged copy, which the Open arm must reclaim
     * (TASK-934: it enqueues nothing, so nothing else consumes it).
     */
    data class PendingBrowseDuplicate(
        val existingTaskId: String,
        /** The matched run's model, for the dialog copy. */
        val modelName: String,
        /** The staged copy in shared_audio; deleted by the Open arm. */
        val localPath: String,
        val continueRequest: () -> Unit,
        /** Completes when either dialog arm runs; the multi-pick intake
         *  loop awaits it before starting the next file (review V1). */
        val resolved: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    private val _pendingBrowseDuplicate =
        MutableStateFlow<PendingBrowseDuplicate?>(null)

    /** Non-null while the open-or-reprocess dialog should show. */
    val pendingBrowseDuplicate: StateFlow<PendingBrowseDuplicate?> =
        _pendingBrowseDuplicate.asStateFlow()

    /** The plain dismissal, no arm: the seam the batch-serialization tests
     *  drive (the product's dialog always resolves through Open or
     *  Reprocess). NOT a product cancel path: it neither enqueues nor
     *  reclaims, so a production caller would silently drop the pending
     *  pick and orphan its staged copy until the 24h sweep. */
    @androidx.annotation.VisibleForTesting
    fun clearPendingBrowseDuplicate() {
        dismissPending()
    }

    /**
     * TASK-934: the dialog's Open arm (and its dismiss-outside alias). The
     * pick enqueues nothing, so the staged copy in shared_audio has no
     * consumer; delete it now instead of parking it until the 24h sweep.
     * The reprocess arm keeps the file (its enqueue consumes it) and goes
     * through [reprocessPendingBrowseDuplicate] instead.
     */
    fun onBrowseDuplicateOpen(pending: PendingBrowseDuplicate) {
        // Highlight even when the slot was already consumed (a stale tap or
        // a recomposition racing a clear must still navigate, review F4):
        // identity-guarded so a stale tap cannot dismiss a QUEUED file's
        // dialog and reclaim its staged copy.
        dismissPending(pending)?.let { dismissed ->
            appScope.launch(ioDispatcher) {
                SharedAudioHandler.deleteStagedCopy(dismissed.localPath)
            }
        }
        highlightLogEntry(pending.existingTaskId)
    }

    /** The dialog's Reprocess arm: the request resumes only when THIS
     *  dialog still owns the slot, so a double tap enqueues once and a
     *  stale tap after a queued duplicate took the slot no-ops instead of
     *  dismissing that queued file's dialog (TASK-1147, fable review). */
    fun reprocessPendingBrowseDuplicate(pending: PendingBrowseDuplicate) {
        if (dismissPending(pending) != null) pending.continueRequest()
    }

    /**
     * The ONE dismissal transition (TASK-1147). Ordering contract: the slot
     * clears BEFORE the gate completes, which is correct under ANY
     * resumption order. The pre-1147 complete-first order let the next
     * file's intake (resumed by the completion) emit its own pending state
     * inside the complete-to-null window on a resumption that runs before
     * the null write, and the trailing null clobbered it: the queued
     * file's dialog vanished with its intake parked forever; on the real
     * pool the same window opens whenever the dismissing thread is
     * preempted between the two statements. Identity-guarded through
     * [MutableStateFlow.compareAndSet] so only the dialog that owns the
     * slot can dismiss it (and completes the gate only when the CAS wins).
     * The serialization the gate leans on is the completion itself (review
     * V1), which every dismissal path reaches through here. Returns the
     * dismissed state for the arms' side effects.
     */
    private fun dismissPending(expected: PendingBrowseDuplicate? = null): PendingBrowseDuplicate? {
        val current = _pendingBrowseDuplicate.value ?: return null
        if (expected != null && current !== expected) return null
        if (!_pendingBrowseDuplicate.compareAndSet(current, null)) return null
        current.resolved.complete(Unit)
        return current
    }

    /** The browse intake past the duplicate guard (both the no-hit path and
     *  the dialog's reprocess arm land here). */
    private fun continueBrowseIntake(
        appContext: Context,
        localPath: String,
        localizedContext: Context,
        contentHash: String?,
        sourceFolderName: String?,
        originTimestampMs: Long?,
    ) {
        viewModelScope.launch(ioDispatcher) {
            // F5: the shared probe+offer; when a choice prompt is posted it
            // owns the request and this flow ends here.
            if (com.antivocale.app.receiver.SubtitleChoice.offerIfTracks(
                    appContext, UUID.randomUUID().toString(), localPath,
                    source = InferenceService.SOURCE_BROWSE,
                    sourcePackage = null,
                    backendOverride = null,
                    contentHash = contentHash,
                    sourceKind = SourceKind.BROWSE,
                    sourceFolderName = sourceFolderName,
                    originTimestampMs = originTimestampMs,
                )) {
                return@launch
            }

            // F3: the long-audio advisory shared with the retranscribe
            // flow (TASK-432); above threshold the SAME dialog confirms
            // before hours of compute can start.
            // TASK-1137 review: the SELECTED preference leads (the
            // TASK-873 one-identity rule: the enqueue below with no
            // override runs the file on the selected backend, and the
            // resident id lags a just-made switch); the resident id only
            // covers a flow that never persisted a selection. The old
            // resident-first precedence judged with the PREVIOUS backend's
            // ceiling right after a switch (device-verified 2026-09-13 for
            // the null-id half: it fell to the whole-file ceiling and
            // skipped the advisory entirely).
            longAudioGate(
                preferencesManager.transcriptionBackend.first()
                    ?: transcriptionBackendManager.activeBackendId.value,
                localPath,
                localizedContext,
                proceed = {
                    enqueueBrowse(appContext, localPath, localizedContext, contentHash, sourceFolderName, originTimestampMs)
                },
                // TASK-934: declining the advisory orphans the staged copy
                // (nothing enqueues), so the browse arm reclaims it. A
                // displaced earlier advisory chains its own reclaim (its
                // dialog never showed).
                onDecline = {
                    appScope.launch(ioDispatcher) {
                        SharedAudioHandler.deleteStagedCopy(localPath)
                    }
                },
            )
        }
    }

    /**
     * TASK-432 long-audio gate, shared by retranscribe and browse (F-batch
     * reuse finding; the two inline copies had drifted on probe-failure
     * stance). Duration probe fails OPEN (0s, no advisory): the whole-file
     * arm's ceilings inside preprocessing still protect that path, and the
     * streaming path needs none (chunked decode, no duration refusal since
     * TASK-1122 increment 4).
     */
    private suspend fun longAudioGate(
        backendId: String?,
        filePath: String,
        context: Context,
        proceed: () -> Unit,
        onDecline: (() -> Unit)? = null,
    ) {
        // The decision math is shared with the bulk redo (LongAudioDecider);
        // this gate owns only the dialog.
        val (duration, decision) = longAudioDecider.decide(backendId, filePath, context)
        if (!decision.showDialog) {
            proceed()
            return
        }
        // TASK-1042: mirror the TASK-597 pipeline gate upfront, with the
        // SAME predicate the pipeline uses: duration above
        // ceilingSeconds(WHOLE_FILE_PCM) (the retention budget divided by
        // the 3 PCM peak copies, 600s floor). A hand-rolled
        // budget-vs-timeline product would be 3x more permissive and warn
        // too late on small-heap devices (review finding 1). The
        // pipeline's own runtime guard stays the single enforcement.
        val speakerLabelsAtRisk =
            preferencesManager.speakerLabelsEnabled.first() &&
                duration > 0 &&
                duration.toLong() > AudioDurationPolicy.ceilingSeconds(
                    AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM,
                    MemoryReadings.availableRamBytes(context),
                    MemoryReadings.maxHeapBytes())
        val previous = _pendingLongAudioWarning.value
        val declineChain: (() -> Unit)? = onDecline?.let { decline ->
            {
                previous?.onCancel?.invoke()
                decline()
            }
        }
        _pendingLongAudioWarning.value = LongAudioWarning(
            durationMinutes = decision.durationMinutes.toInt(),
            estimateMinutes = decision.estimateMinutes,
            speakerLabelsAtRisk = speakerLabelsAtRisk,
            isRough = decision.isRough,
            modelDisplayName = backendId?.let { displayNameFor(it, context) } ?: "",
            onConfirm = {
                previous?.onConfirm?.invoke()
                proceed()
            },
            onCancel = declineChain,
        )
    }

    /** The browse enqueue, shared by the direct and the warn-confirmed paths. */
    private fun enqueueBrowse(
        appContext: Context,
        localPath: String,
        localizedContext: Context,
        contentHash: String?,
        sourceFolderName: String?,
        originTimestampMs: Long?,
    ) {
        val intent = AudioRequestIntent.make(
            appContext, InferenceService.SOURCE_BROWSE,
            UUID.randomUUID().toString(), localPath,
            contentHash = contentHash,
            sourceKind = SourceKind.BROWSE,
            sourceFolderName = sourceFolderName,
            originTimestampMs = originTimestampMs,
        )
        // F2: the unified enqueue owns the API 31+ restriction handling;
        // a restricted start posts the trampoline notification that
        // preserves the request instead of dropping it.
        when (InferenceEnqueue.start(appContext, intent)) {
            InferenceEnqueue.Outcome.Started,
            InferenceEnqueue.Outcome.FallbackNotificationPosted -> Unit
            is InferenceEnqueue.Outcome.Failed ->
                reportFailedToProcess(localizedContext)
        }
    }

    /** TASK-1114 (GH #194): share a row's original audio. Rides the app
     *  scope, not viewModelScope: the chooser dispatch must outlive the row
     *  that launched it (leaving History mid-share must not cancel it). */
    fun shareOriginalAudio(path: String?) =
        SharedAudioHandler.shareOriginalAudio(appScope, appContext, path)

    fun deleteLog(id: String) {
        evictRow(id)
        appScope.launch(ioDispatcher) {
            val entity = logDao.getById(id)
            logDao.deleteByIdWithParts(id)
            // TASK-1037 phase 4 review: a PAUSED row's session must not
            // outlive its row (the paused notification would stay posted
            // with nothing behind it).
            entity?.let { orchestrator.discardSession(it.taskId, appContext) }
            pruneReadingBubbleShortcuts()
        }
    }

    // ---- History multi-select ----
    // The raw set holds what the user picked; [selection] is that set pruned
    // against the live rows, so a deleted row drops out without a write-back.
    // The live rows are [logs] (the newest 500) UNION [filteredLogs]: a
    // literal search filters before its LIMIT 500, so a visible hit can be
    // older than every row of [logs]. A row drops out only when it is in
    // neither. The query itself is deliberately NOT an input: rows hidden by
    // a query stay selected (the bar reports them), and a new row is never added.

    private val _selectionMode = MutableStateFlow(false)
    val selectionMode: StateFlow<Boolean> = _selectionMode.asStateFlow()

    private val _selectedIds = MutableStateFlow<Set<String>>(emptySet())

    val selection: StateFlow<Set<String>> =
        combine(_selectedIds, logs, filteredLogs) { sel, rows, hits ->
            HistorySelection.prune(sel, selectableRows(rows, hits).keys)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    /** The rows a selection may hold, by id: [rows] union [hits]. */
    private fun selectableRows(rows: List<LogEntry>, hits: List<LogEntry>): Map<String, LogEntry> {
        val byId = LinkedHashMap<String, LogEntry>(rows.size + hits.size)
        rows.forEach { byId[it.id] = it }
        hits.forEach { byId.putIfAbsent(it.id, it) }
        return byId
    }

    /** The current selection's rows, pruned exactly as [selection] prunes. */
    private fun effectiveSelectedRows(): List<LogEntry> {
        val byId = selectableRows(logs.value, filteredLogs.value)
        val selected = HistorySelection.prune(_selectedIds.value, byId.keys)
        return selected.mapNotNull { byId[it] }
    }

    /** Enters selection mode with [id] checked (the row long-press). */
    fun enterSelection(id: String) {
        _selectedIds.value = setOf(id)
        _selectionMode.value = true
    }

    /** An emptied selection keeps the mode: the user exits explicitly. */
    fun toggleSelected(id: String) {
        _selectedIds.value = HistorySelection.toggle(_selectedIds.value, id)
    }

    fun setGroupSelected(ids: Collection<String>, on: Boolean) {
        _selectedIds.value = HistorySelection.setAll(_selectedIds.value, ids, on)
    }

    /** A group header's checkbox tap: a fully selected group clears, else selects. */
    fun toggleGroupSelected(ids: Collection<String>) {
        _selectedIds.value = HistorySelection.headerToggle(ids, _selectedIds.value)
    }

    fun exitSelection() {
        _selectedIds.value = emptySet()
        _selectionMode.value = false
    }

    /**
     * What [deleteSelected] did: [deleted] is the DAO's count; [skipped] rows
     * were still in flight. [id] is unique per delete, so two equal outcomes
     * in a row are distinct StateFlow values (equal ones would conflate and
     * the second snackbar would never show).
     */
    data class BulkDeleteResult(val deleted: Int, val skipped: Int, val id: Long)

    // Main thread only (deleteSelected's viewModelScope launch).
    private var bulkDeleteSeq = 0L

    private val _bulkDeleteResult = MutableStateFlow<BulkDeleteResult?>(null)

    /** The last bulk delete's outcome, published once the delete ran; consume it with [consumeBulkDeleteResult]. */
    val bulkDeleteResult: StateFlow<BulkDeleteResult?> = _bulkDeleteResult.asStateFlow()

    fun consumeBulkDeleteResult() {
        _bulkDeleteResult.value = null
    }

    /**
     * Deletes the selected TERMINAL rows (SUCCESS / ERROR) and exits
     * selection mode, then publishes [bulkDeleteResult] with the count the
     * DAO actually deleted. In-flight rows (QUEUED / PROCESSING, which also
     * covers the legacy "PENDING" spelling via toLogEntry) are skipped:
     * deleting a row the service is still writing would let its next status
     * write miss.
     */
    fun deleteSelected() {
        val (terminal, inFlight) = effectiveSelectedRows()
            .partition { it.status == LogEntry.Status.SUCCESS || it.status == LogEntry.Status.ERROR }
        val ids = terminal.map { it.id }
        // TASK-599 F3, as in deleteLog: the caches must not outlive the rows.
        ids.forEach { id ->
            annotatedByRow.remove(id)
            firstPassByRow.remove(id)
            segmentsByRow.remove(id)
        }
        exitSelection()
        viewModelScope.launch {
            val deleted = if (ids.isEmpty()) 0 else logDao.deleteByIds(ids)
            _bulkDeleteResult.value = BulkDeleteResult(deleted = deleted, skipped = inFlight.size, id = ++bulkDeleteSeq)
        }
    }

    // ---- History bulk redo ----
    // Independent of the selection mode: the multi-select bar calls
    // redoSelected, other History flows call redoRows with their own ids.

    /**
     * The bulk redo dialog flow; [Idle] when no dialog shows. [Preparing] and
     * [Summary] carry the [redoRows] call's generation, so a prepare job only
     * ever writes over its own batch's state, never a newer batch's.
     */
    sealed interface BulkRedoUiState {
        data object Idle : BulkRedoUiState
        data class Preparing(val done: Int, val total: Int, val generation: Long) : BulkRedoUiState
        data class Summary(
            val batch: PreparedBatch,
            val profile: TranscriptionProfile,
            val modelDisplayName: String,
            val generation: Long,
        ) : BulkRedoUiState
        /** Confirmed; the enqueue of [batch] is running. Not cancellable. */
        data class Enqueuing(val batch: PreparedBatch) : BulkRedoUiState
        data class Done(val report: BulkRedoReport) : BulkRedoUiState
    }

    private val _bulkRedoState = MutableStateFlow<BulkRedoUiState>(BulkRedoUiState.Idle)
    val bulkRedoState: StateFlow<BulkRedoUiState> = _bulkRedoState.asStateFlow()

    private var bulkPrepareJob: Job? = null

    // Main thread only (redoRows); a failed claim just leaves a gap.
    private var bulkRedoGeneration = 0L

    /**
     * Prepares a redo of [rowIds] with [profile] (Preparing, then Summary).
     *
     * Only one bulk redo runs at a time: this starts only from Idle or Done
     * (a Done result is replaced) and returns true. While a redo is
     * Preparing, awaiting confirmation (Summary) or Enqueuing, it does
     * nothing and returns false, so a caller outside the multi-select bar
     * must check the result before assuming its rows were taken. Empty
     * [rowIds] also return false.
     */
    fun redoRows(rowIds: Collection<String>, profile: TranscriptionProfile): Boolean {
        if (rowIds.isEmpty()) return false
        val ids = rowIds.toList()
        val current = _bulkRedoState.value
        val free = current is BulkRedoUiState.Idle || current is BulkRedoUiState.Done
        val generation = ++bulkRedoGeneration
        // compareAndSet: the enqueue's completion writes Done from another thread.
        if (!free || !_bulkRedoState.compareAndSet(current, BulkRedoUiState.Preparing(0, ids.size, generation))) {
            Log.w(TAG, "event=bulk_redo_ignored reason=busy")
            return false
        }
        bulkPrepareJob = viewModelScope.launch {
            // From the moment prepare returns until Summary holds it, the
            // batch is owned here: a cancel landing while the IO result waits
            // for main dispatch, or while displayNameFor suspends, reaches
            // neither cancelBulkRedo's Summary branch nor onCleared, so the
            // finally discards it (appScope: launching works after cancel).
            var prepared: PreparedBatch? = null
            var owned = false
            try {
                val batch = try {
                    withContext(Dispatchers.IO) {
                        historyBulkRedo.prepare(ids, profile) { done, total ->
                            // Only this batch's own Preparing: a late callback
                            // from a cancelled prepare must not move a newer
                            // batch's counts or resurrect a cancelled flow.
                            _bulkRedoState.update {
                                if (it is BulkRedoUiState.Preparing && it.generation == generation) {
                                    it.copy(done = done, total = total)
                                } else {
                                    it
                                }
                            }
                        }.also { prepared = it }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "event=bulk_redo_prepare_failed rows=${ids.size}", e)
                    _bulkRedoState.update {
                        if (it is BulkRedoUiState.Preparing && it.generation == generation) BulkRedoUiState.Idle else it
                    }
                    return@launch
                }
                val modelName = displayNameFor(batch.backendId, appContext)
                val summary = BulkRedoUiState.Summary(batch, profile, modelName, generation)
                while (true) {
                    val state = _bulkRedoState.value
                    if (state !is BulkRedoUiState.Preparing || state.generation != generation) break
                    if (_bulkRedoState.compareAndSet(state, summary)) {
                        owned = true
                        break
                    }
                }
            } finally {
                if (!owned) prepared?.let { discardBatch(it) }
            }
        }
        return true
    }

    /** [redoRows] over the current multi-select selection (the same pruned set as [selection]). */
    fun redoSelected(profile: TranscriptionProfile): Boolean =
        redoRows(effectiveSelectedRows().map { it.id }, profile)

    /** The Summary's confirm: enqueues (long items only when [includeLong]), then Done. */
    fun confirmBulkRedo(includeLong: Boolean) {
        val summary = _bulkRedoState.value as? BulkRedoUiState.Summary ?: return
        // Leaves Summary synchronously, so a double tap cannot enqueue twice;
        // Enqueuing (not Idle) keeps redoRows from preparing a second batch
        // whose Summary this enqueue's Done would overwrite.
        val enqueuing = BulkRedoUiState.Enqueuing(summary.batch)
        if (!_bulkRedoState.compareAndSet(summary, enqueuing)) return
        // appScope: the batch is confirmed and its copies are the queue's
        // inputs, so a ViewModel clear must not cancel the enqueue halfway.
        appScope.launch(Dispatchers.IO) {
            val report = try {
                historyBulkRedo.enqueue(summary.batch, summary.profile, includeLong)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "event=bulk_redo_enqueue_failed items=${summary.batch.items.size}", e)
                val runCount = summary.batch.items.count { includeLong || !it.isLong }
                BulkRedoReport(queued = 0, failedToStart = runCount, deferred = 0, notStarted = 0)
            }
            // Only THIS enqueue's own state becomes Done (nothing else leaves
            // Enqueuing today; the check keeps a future path from being
            // overwritten). Selection exits first, so Done implies it.
            if (_bulkRedoState.value === enqueuing) {
                if (_selectionMode.value) exitSelection()
                _bulkRedoState.compareAndSet(enqueuing, BulkRedoUiState.Done(report))
            }
        }
    }

    /** Cancels a running prepare, or discards a prepared batch; back to Idle. A confirmed enqueue is not cancelled. */
    fun cancelBulkRedo() {
        when (val state = _bulkRedoState.value) {
            is BulkRedoUiState.Preparing -> bulkPrepareJob?.cancel()
            is BulkRedoUiState.Summary -> discardBatch(state.batch)
            is BulkRedoUiState.Enqueuing -> return
            BulkRedoUiState.Idle, is BulkRedoUiState.Done -> Unit
        }
        bulkPrepareJob = null
        _bulkRedoState.value = BulkRedoUiState.Idle
    }

    fun dismissBulkRedoResult() {
        if (_bulkRedoState.value is BulkRedoUiState.Done) _bulkRedoState.value = BulkRedoUiState.Idle
    }

    /** The languages [backendId] conditions on (empty = the picker hides the language step). */
    suspend fun offeredLanguagesFor(backendId: String): Set<String> =
        activeModelRepository.offeredLanguageCodes(backendId)

    // appScope, as the TASK-934 reclaims: leaving History must not cancel the delete.
    private fun discardBatch(batch: PreparedBatch) {
        appScope.launch(Dispatchers.IO) { historyBulkRedo.discard(batch) }
    }

    override fun onCleared() {
        // Only an unconfirmed Summary is discarded: an Enqueuing batch's
        // copies belong to the enqueue still running on appScope.
        (_bulkRedoState.value as? BulkRedoUiState.Summary)?.let { discardBatch(it.batch) }
        super.onCleared()
    }

    fun clearLogs() {
        // TASK-662 review: the query must not survive the history it searched;
        // a forgotten active query on an empty list would hand the next
        // arrival a no-results view with a stale query in the field. The
        // mode reset rides in applySearchQuery (TASK-911).
        applySearchQuery("")
        clearRowFlows()
        viewModelScope.launch {
            logDao.deleteAllWithParts()
            // TASK-1037 phase 4 review: the wipe takes the sessions too.
            orchestrator.discardAllSessions(appContext)
            pruneReadingBubbleShortcuts()
        }
    }

    /**
     * TASK-1201: the reading-bubble conversation shortcuts age out with
     * their rows. Recomputed from the live row set after every deletion
     * wave (single row and wipe alike); a prune failure must never break
     * the deletion that triggered it, so BubbleConversations.pruneStale's
     * runCatching owns the error containment.
     */
    private suspend fun pruneReadingBubbleShortcuts() {
        // TASK-1201 device fix: shortcuts are per-task (each result gets its
        // own bubble), so the live set is every row's taskId derivation.
        val live = logDao.allTaskIds().mapTo(mutableSetOf()) { taskId ->
            BubbleConversations.shortcutIdFor(null, null, taskId)
        }
        BubbleConversations.pruneStale(appContext, live)
    }

    fun logRequest(
        taskId: String,
        type: LogEntry.Type,
        prompt: String,
        filePath: String? = null,
        audioDurationSeconds: Double = 0.0,
        sourcePackageName: String? = null
    ) {
        addLog(
            LogEntry(
                taskId = taskId,
                type = type,
                status = LogEntry.Status.PROCESSING,
                prompt = prompt,
                filePath = filePath,
                audioDurationSeconds = audioDurationSeconds,
                sourcePackageName = sourcePackageName
            )
        )
    }

    /**
     * Marks a log entry as ERROR only if it is still in a non-terminal state
     * (QUEUED or PROCESSING). Used in finally/cancellation paths to avoid
     * overwriting a completed result.
     */
    suspend fun cancelIfPending(taskId: String, errorMessage: String, durationMs: Long) {
        logDao.failNonTerminal(taskId, errorMessage, durationMs)
    }

    /**
     * TASK-911: the ONE writer of the search query. The chip is the mode's
     * only affordance and it hides when the field empties, so blanking the
     * query in ANY way (typed, backspaced, cleared) resets the mode here;
     * paths writing _searchQuery directly re-open the stale-mode bug.
     */
    private fun applySearchQuery(query: String) {
        _searchQuery.value = query
        if (query.isBlank()) _searchMode.value = SearchMode.LITERAL
    }

    fun onSearchQueryChanged(query: String) {
        applySearchQuery(query)
    }

    fun clearSearch() {
        applySearchQuery("")
    }

    val swipeActionMode: StateFlow<String> = preferencesManager.swipeActionMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.DEFAULT_SWIPE_ACTION_MODE)

    val groupLogsByConversation: StateFlow<Boolean> = preferencesManager.groupLogsByConversation
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.DEFAULT_GROUP_LOGS_BY_CONVERSATION)

    /** R3: the History origin grouping's folder lookup (section titles and
     *  legacy folder-watch row classification). Null until the store's first
     *  emission: rendering treats it as empty, but the highlight auto-expand
     *  waits for the loaded list, or a legacy row would open under Folder
     *  sync and then move into its (collapsed) named folder section. */
    val watchedFolders: StateFlow<List<WatchedFolder>?> = scheduledFolderStore.foldersFlow
        // replayExpirationMillis = 0: once History stops collecting, the
        // value resets to null (not loaded) instead of keeping a list that
        // may be stale by the next highlight; the highlight effect then
        // waits for a fresh emission rather than expanding a wrong section.
        .stateIn<List<WatchedFolder>?>(
            viewModelScope,
            SharingStarted.WhileSubscribed(stopTimeoutMillis = 5000, replayExpirationMillis = 0),
            null,
        )

    // ------------------------------------------------------------------
    // R6: the History header long-press rule editor (a watched folder's
    // default, or one subfolder rule). New files follow the saved rule;
    // nothing here re-transcribes existing rows.
    // ------------------------------------------------------------------

    /** The installed models the editor's "pin a model" picker offers. */
    val installedBackends: StateFlow<List<InstalledBackend>> = activeModelRepository.installedBackendsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** The concrete language codes the editor's language picker offers. */
    val ruleLanguageCodes: StateFlow<List<String>> = profileOutcomeSource.ruleLanguageCodes()
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _folderRulePreview = MutableStateFlow<ProfilePreview?>(null)

    /**
     * The open editor's outcome line (null while none previews). The gate
     * is the two-pass toggle alone: History does not track the Settings
     * availability probe, so this may say "two-pass off" for a two-pass
     * setup that could not run anyway.
     */
    val folderRuleOutcome: StateFlow<ProfileOutcomeUi?> =
        profileOutcomeSource.outcomes(_folderRulePreview, preferencesManager.refinementEnabled)
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /**
     * The rule stored at [scope], or null (no rule there, [HistoryGroupScope.None],
     * or a folder no longer watched). Reads [watchedFolders], which History collects.
     */
    internal fun folderRuleFor(scope: HistoryGroupScope): TranscriptionProfile? {
        val folder = scope.watchedFolderIn(watchedFolders.value.orEmpty()) ?: return null
        return scope.storedRuleIn(folder)
    }

    /** Recomputes [folderRuleOutcome] for [profile] edited at [scope]. */
    internal fun previewFolderRule(scope: HistoryGroupScope, profile: TranscriptionProfile?) {
        _folderRulePreview.value = when (scope) {
            is HistoryGroupScope.Folder -> ProfilePreview(EditedScope.FOLDER, ScopeChain(), profile)
            is HistoryGroupScope.Subfolder -> {
                // A subfolder rule sits over the folder default; a cleared
                // rule falls back to the deepest ancestor rule, as a scan does.
                val folder = scope.watchedFolderIn(watchedFolders.value.orEmpty())
                ProfilePreview(
                    EditedScope.SUBFOLDER,
                    ScopeChain(folder = folder?.profile),
                    FolderRulePaths.effectiveSubfolderProfile(
                        folder?.subfolderRules.orEmpty(), scope.subPath, profile,
                    ),
                )
            }
            is HistoryGroupScope.Sender -> ProfilePreview(EditedScope.SENDER, ScopeChain(), profile)
            HistoryGroupScope.None -> null
        }
    }

    fun clearFolderRulePreview() {
        _folderRulePreview.value = null
    }

    /**
     * Writes the rule at [scope]; null (or an empty profile) removes it.
     * A folder or subfolder save then offers to redo the existing History
     * rows the rule now governs ([scopeRedoOffer]).
     */
    internal fun saveFolderRule(scope: HistoryGroupScope, profile: TranscriptionProfile?) {
        // Each save is an independent coroutine: a slower older save must never
        // publish its offer over a newer one. The generation is taken (and any
        // pending offer cleared) synchronously, before the launch.
        val generation = ++scopeRedoGeneration
        _scopeRedoOffer.value = null
        viewModelScope.launch {
            val folders: List<WatchedFolder>? = try {
                when (scope) {
                    is HistoryGroupScope.Folder -> scheduledFolderStore.setFolderProfile(scope.treeUri, profile)
                    is HistoryGroupScope.Subfolder ->
                        scheduledFolderStore.setSubfolderRule(scope.treeUri, scope.subPath, profile)
                    is HistoryGroupScope.Sender -> {
                        scopeProfileStore.setSenderProfile(scope.storageId, profile)
                        null
                    }
                    HistoryGroupScope.None -> null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never the folder name, tree uri, path or sender: they can identify people.
                Log.w(TAG, "event=history_scope_rule_write_failed error=${e.javaClass.simpleName}")
                null
            }
            if (folders == null) return@launch
            try {
                offerScopeRedo(generation, scope, folders, ruleRemoved = profile == null || profile.isEmpty)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "event=history_scope_redo_offer_failed error=${e.javaClass.simpleName}")
            }
        }
    }

    /** "Redo N existing files with this rule?": the rows and the profile the rule resolves to. */
    data class ScopeRedoOffer(
        /** The save generation that produced it; confirm must present the id it displayed. */
        val id: Int,
        val rowIds: List<String>,
        val profile: TranscriptionProfile,
        /** The save removed the rule: the rows now follow the folder default or global model. */
        val ruleRemoved: Boolean,
    )

    /** Bumped by every [saveFolderRule]; only the latest save's offer may be published. Main thread only. */
    private var scopeRedoGeneration = 0

    private val _scopeRedoOffer = MutableStateFlow<ScopeRedoOffer?>(null)
    val scopeRedoOffer: StateFlow<ScopeRedoOffer?> = _scopeRedoOffer.asStateFlow()

    /** True once a confirmed offer found another bulk redo running; [consumeScopeRedoBusy] clears it. */
    private val _scopeRedoBusy = MutableStateFlow(false)
    val scopeRedoBusy: StateFlow<Boolean> = _scopeRedoBusy.asStateFlow()

    private suspend fun offerScopeRedo(
        generation: Int,
        scope: HistoryGroupScope,
        folders: List<WatchedFolder>,
        ruleRemoved: Boolean,
    ) {
        val (treeUri, scopeSubPath) = when (scope) {
            is HistoryGroupScope.Folder -> scope.treeUri to null
            is HistoryGroupScope.Subfolder -> scope.treeUri to scope.subPath
            is HistoryGroupScope.Sender, HistoryGroupScope.None -> return
        }
        val folder = folders.firstOrNull { it.treeUri == treeUri } ?: return
        val rows = withContext(Dispatchers.IO) { logDao.getByIds(logDao.getIdsByFolderKey(treeUri)) }
        // One read of the sender rules' key set, then the per-row matching off
        // the main thread (decoding the whole map per sender was the cost).
        val ruledSenderIds = scopeProfileStore.senderProfiles.first().keys
        val ids = withContext(Dispatchers.Default) {
            // The History row menu's own sender key; the country is read only
            // when a row has a sender name to key.
            val countryIso by lazy { DeviceCountry.iso(appContext) }
            val senderRuled = rows.filterTo(HashSet()) { row ->
                row.senderName?.isNotBlank() == true &&
                    senderKeyForRow(row.toLogEntry(), folders, countryIso)?.storageId()?.let { it in ruledSenderIds } == true
            }.mapTo(HashSet()) { it.id }
            ScopeRedoPlanner.plan(rows, folder.subfolderRules.keys, scopeSubPath) { it.id in senderRuled }
        }
        Log.i(TAG, "event=scope_redo_planned rows=${ids.size}")
        if (ids.isEmpty()) return
        val resolved = scopeProfileSource.resolve(OriginFacts(folderTreeUri = treeUri, subPath = scopeSubPath))
        // A newer save started while this one was planning: its state owns the offer.
        if (generation != scopeRedoGeneration) return
        _scopeRedoOffer.value = ScopeRedoOffer(
            id = generation,
            rowIds = ids,
            profile = TranscriptionProfile(resolved.backendOverride, resolved.languageOverride),
            ruleRemoved = ruleRemoved,
        )
    }

    /**
     * The offer's Redo for the offer the dialog DISPLAYS ([offerId]): starts the
     * bulk redo, or flags [scopeRedoBusy] when another batch runs. A stale id
     * (the offer was replaced) or a repeated tap does nothing.
     */
    fun confirmScopeRedo(offerId: Int) {
        val offer = _scopeRedoOffer.value ?: return
        if (offer.id != offerId) return
        // compareAndSet: a double tap clears once, so the redo is submitted once.
        if (!_scopeRedoOffer.compareAndSet(offer, null)) return
        if (!redoRows(offer.rowIds, offer.profile)) _scopeRedoBusy.value = true
    }

    /** The offer's Not now. */
    fun dismissScopeRedo() {
        _scopeRedoOffer.value = null
    }

    fun consumeScopeRedoBusy() {
        _scopeRedoBusy.value = false
    }

    // R6: the History sender long-press editor. Its preview rides the same
    // outcome pipeline as the folder editor (one editor is open at a time).

    /** The sender rule stored at [storageId], or null (no rule). */
    internal suspend fun senderRuleFor(storageId: String): TranscriptionProfile? =
        scopeProfileStore.senderProfile(storageId)

    /** Recomputes [folderRuleOutcome] for [profile] as the sender rule at [storageId]. */
    internal fun previewSenderRule(storageId: String, profile: TranscriptionProfile?) =
        previewFolderRule(HistoryGroupScope.Sender(storageId), profile)

    /** Writes the sender rule at [storageId]; null (or an empty profile) removes it. */
    internal fun saveSenderRule(storageId: String, profile: TranscriptionProfile?) =
        saveFolderRule(HistoryGroupScope.Sender(storageId), profile)

    fun clearSenderRulePreview() = clearFolderRulePreview()

    /** TASK-616: the technical processing-context line renders only when
     *  this is on (off by default); the data stays persisted either way. */
    val showTechnicalDetails: StateFlow<Boolean> = preferencesManager.showTechnicalDetails
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.DEFAULT_SHOW_TECHNICAL_DETAILS)

    val showRetranscribeButton: StateFlow<Boolean> = preferencesManager.showRetranscribeButton
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.DEFAULT_SHOW_RETRANSCRIBE_BUTTON)

    /** TASK-939: the word-tap seek read-along gate; default off. */
    val wordTapSeek: StateFlow<Boolean> = preferencesManager.wordTapSeek
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.DEFAULT_WORD_TAP_SEEK)

    val compactResultActions: StateFlow<Boolean> = preferencesManager.compactResultActions
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.DEFAULT_COMPACT_RESULT_ACTIONS)

    /** TASK-800: the Share… format picker button; default OFF. */
    val advancedShareFormats: StateFlow<Boolean> = preferencesManager.advancedShareFormats
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.DEFAULT_ADVANCED_SHARE_FORMATS)

    /** TASK-546: the detected-language chip toggle (maintainer directive:
     *  the chip is conditional on a Settings flag). */
    val languageChipEnabled: StateFlow<Boolean> = preferencesManager.languageChipEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreferencesManager.DEFAULT_LANGUAGE_CHIP_ENABLED)

    /**
     * TASK-546 AC3: the language codes the ACTIVE backend conditions on, for
     * the chip's re-run picker. The repository owns the derivation
     * ([ActiveModelRepository.offeredLanguageCodes]), the same single source
     * the Settings picker collects; empty = no language conditioning, the
     * chip dialog stays facts-only.
     */
    val offeredLanguageCodes: StateFlow<Set<String>> = activeModelRepository.offeredLanguageCodes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    fun saveLanguageChip(enabled: Boolean) {
        viewModelScope.launch { preferencesManager.saveLanguageChipEnabled(enabled) }
    }

    fun saveGroupLogsByConversation(enabled: Boolean) {
        viewModelScope.launch {
            preferencesManager.saveGroupLogsByConversation(enabled)
        }
    }

    val showVadAdvisory: StateFlow<Boolean> = combine(
        transcriptionBackendManager.activeBackendId,
        preferencesManager.vadEnabled,
        preferencesManager.vadAdvisoryDismissed
    ) { backendId, vadEnabled, dismissed ->
        backendId == BuiltInBackendIds.PARAKEET && vadEnabled && !dismissed
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /**
     * GH #83 / TASK-599: the row's speaker-annotated transcript (the
     * expanded detail since TASK-599, the collapsed one-line preview too
     * since TASK-598 F15, so the wrapper collects it for every composed
     * row, not only the expanded one). ONE StateFlow per row id, cached
     * for the session: the cold Room flow is built once (not per
     * recomposition), deduped (any logs-table write re-runs the DAO query;
     * an unchanged pair costs one equals), and parsed + annotated OFF the
     * composition thread. WhileSubscribed stops the query when the row
     * leaves composition; the cached value survives only the stop-timeout
     * + replay-expiration window of [rowSharingStarted] (TASK-612): beyond
     * it a re-display shows the stored text for a frame before the
     * annotated one lands, exactly like the first display.
     * Null while loading or when the row carries no cues; the caller falls
     * back to the stored text.
     */
    private val annotatedByRow = ConcurrentHashMap<String, StateFlow<String?>>()
    private val firstPassByRow = ConcurrentHashMap<String, StateFlow<String?>>()
    private val segmentsByRow = ConcurrentHashMap<String, StateFlow<String?>>()
    private val rawTranscriptByRow = ConcurrentHashMap<String, StateFlow<String?>>()

    /** TASK-599 F3: one row's cached flows must not outlive the row (long
     *  transcripts pin real memory); the delete path's single eviction
     *  point. */
    private fun evictRow(id: String) {
        annotatedByRow.remove(id)
        firstPassByRow.remove(id)
        segmentsByRow.remove(id)
        rawTranscriptByRow.remove(id)
    }

    /** The wipe path's counterpart of [evictRow]: every row at once. */
    private fun clearRowFlows() {
        annotatedByRow.clear()
        firstPassByRow.clear()
        segmentsByRow.clear()
        rawTranscriptByRow.clear()
    }

    /**
     * TASK-612: the three per-row reads below MUST build their flows with
     * [SharingStarted.WhileSubscribed] carrying a finite
     * replayExpirationMillis. stateIn launches its sharing coroutine into
     * viewModelScope eagerly, and an idle WhileSubscribed coroutine never
     * completes, so the scope's job tree pins the flow (and its replayed
     * value: the full transcript string) until onCleared no matter what the
     * maps drop. The expiration resets the value to the null initial after
     * the stop timeout, which is what actually returns the transcript to
     * GC; a collapse-then-re-expand inside the window keeps the instant
     * cached text, beyond it the row falls back to the stored text for a
     * frame (the documented TASK-595 behavior).
     */
    private val rowSharingStarted = SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 5_000)

    /** One cached per-row StateFlow per id: the flow is built once, late
     *  collectors share the running upstream, and eviction happens on
     *  delete/clear (TASK-599 F3). Shared by the three lean per-row reads
     *  (TASK-595, TASK-800). The value payload is bounded by [rowSharingStarted]'s
     *  replay expiration (TASK-612); the map ENTRY count is unbounded (one
     *  small skeleton + one idle stateIn job per id ever displayed, the
     *  widened set TASK-598 F15 brought in when the collapsed preview
     *  started deriving from the annotated form; evicted only by
     *  delete/clear), which is the accepted residue now that the
     *  transcript strings themselves expire. */
    private fun <T> rowFlow(
        cache: ConcurrentHashMap<String, StateFlow<T?>>,
        id: String,
        build: () -> StateFlow<T?>,
    ): StateFlow<T?> = cache.getOrPut(id, build)

    /**
     * TASK-595 F5: the first-pass transcript of the expanded row, same lean
     * lifecycle as [speakerAnnotatedFlow] (the column left the list
     * projections: it duplicates the transcript and rides every re-emit).
     * TASK-1132: the column ALSO left every point-read shape that names it
     * whole (a marathon two-pass row's multi-MB first pass dies on the
     * CursorWindow), so the flow rides the store's sliced read.
     */
    fun firstPassFlow(id: String): StateFlow<String?> = rowFlow(firstPassByRow, id) {
        transcriptTextStore.fullFirstPassFlow(id)
            .stateIn(viewModelScope, rowSharingStarted, null)
    }

    /**
     * TASK-1132: the expanded row's raw pre-punctuation original (the
     * "original" block, TASK-276 AC3). The column left the list
     * projections with the other heavy payloads; same lean per-row
     * lifecycle as [firstPassFlow], same sliced read (a marathon row's raw
     * is multi-MB and walls a whole-column read).
     */
    fun rawTranscriptFlow(id: String): StateFlow<String?> = rowFlow(rawTranscriptByRow, id) {
        transcriptTextStore.fullRawTranscriptFlow(id)
            .stateIn(viewModelScope, rowSharingStarted, null)
    }

    /**
     * TASK-800: the expanded row's RAW segments JSON (the cue source the
     * Share-as formats derive from). Same lean lifecycle as
     * [speakerAnnotatedFlow]; the list projection keeps the column
     * structurally null, so this is the one UI-side read of the raw cue
     * JSON (the annotated flow below reads the cues for its own combine).
     * TASK-1122 increment 2: the cues ride the parts seam (a spilled
     * diarized row's raw column is only the prefix).
     */
    fun segmentsFlow(id: String): StateFlow<String?> = rowFlow(segmentsByRow, id) {
        transcriptTextStore.fullCuesFlow(id)
            .distinctUntilChanged()
            .stateIn(viewModelScope, rowSharingStarted, null)
    }

    fun speakerAnnotatedFlow(id: String): StateFlow<String?> = rowFlow(annotatedByRow, id) {
        // TASK-598 F2: the derivation needs the stored transcript too (the
        // punctuation pass rewrote it while the cues keep the pre-polish
        // texts); the lean per-row read rides the same lifecycle.
        // TASK-1122 (GH #190): the text arm is the parts seam's observed
        // read (the old getResult flow would hand the derivation a spilled
        // row's prefix alone).
        // TASK-1122 increment 2: the cues arm rides the seam's observed
        // read too (same prefix hazard on a cues-spilled row).
        combine(transcriptTextStore.fullCuesFlow(id), transcriptTextStore.fullTextFlow(id)) { json, text -> json to text }
            .distinctUntilChanged()
            .map { (json, text) ->
                withContext(Dispatchers.Default) {
                    json?.let {
                        SubtitleFormatter.nullableAnnotated(text, TimedSegmentsConverter.fromJson(it))
                    }
                }
            }
            .stateIn(viewModelScope, rowSharingStarted, null)
    }

    /**
     * TASK-1122 (GH #190): the row's FULL transcript. [annotated] (the
     * collected speaker-annotated derivation) wins when present; otherwise
     * an inline row's [LogEntry.result] is already whole, and only a
     * spilled row pays the seam's reassembly. The copy/share exits ride
     * this, never the bare list field (which is the prefix by design).
     */
    suspend fun fullTextOf(entry: LogEntry, annotated: String?): String = when {
        !annotated.isNullOrEmpty() -> annotated
        !entry.resultInParts -> entry.result
        else -> transcriptTextStore.fullTextOf(entry.taskId)
    }

    /** [fullTextOf] for non-suspend onClick sites. TASK-1122 review: the
     *  app scope, not viewModelScope and not the row's: a spilled row's
     *  reassembly can outrun the row's composition (a scroll away must not
     *  cancel a copy the user asked for), the [shareOriginalAudio]
     *  convention. Resolution runs on IO ([ApplicationScope] carries no
     *  dispatcher); the callback hops back to Main, where the clipboard
     *  write, the toast and the chooser live. */
    fun launchFullText(entry: LogEntry, annotated: String?, onReady: (String) -> Unit) {
        appScope.launch(ioDispatcher) {
            val text = fullTextOf(entry, annotated)
            withContext(Dispatchers.Main) { onReady(text) }
        }
    }

    /** TASK-601: the fast model's DISPLAY name for the first-pass header
     *  (the registry's contract for user surfaces; the observability
     *  metadata line still renders raw ids by design). Variant-blind: the
     *  fast side is the streaming entry; if a multi-variant streaming entry
     *  ever ships, resolve the saved path here too (review residue). Falls
     *  back to the id itself for unknown/external ids rather than blank. */
    fun fastBackendDisplayName(backendId: String?): String? = backendId?.let { id ->
        backendRegistry.byBackendId(id)
            ?.let { variantAwareDisplayName(appContext, it, null) }
            ?: id
    }

    fun dismissVadAdvisory() {
        viewModelScope.launch {
            preferencesManager.saveVadAdvisoryDismissed(true)
        }
    }

    // One-shot highlight signal: set a taskId to scroll-to + expand, then cleared by the UI
    private val _highlightTaskId = MutableStateFlow<String?>(null)
    val highlightTaskId: StateFlow<String?> = _highlightTaskId.asStateFlow()

    fun highlightLogEntry(taskId: String) {
        _highlightTaskId.value = taskId
    }

    fun clearHighlight() {
        _highlightTaskId.value = null
    }

    data class BackendOption(
        val backendId: String,
        val displayName: String,
        val isCurrentBackend: Boolean
    )

    suspend fun getAvailableAudioBackendsWithModels(context: Context): List<BackendOption> {
        val currentBackendId = transcriptionBackendManager.activeBackendId.first()
        val backends = transcriptionBackendManager.getAvailableBackends()
            .filter { it.supportsAudio }

        return backends
            .filter { backend ->
                backendRegistry.byBackendId(backend.id)
                    ?.modelPathFlow(preferencesManager)?.first()
                    ?.isNotBlank() == true
            }
            .map { backend ->
                BackendOption(
                    backendId = backend.id,
                    displayName = displayNameFor(backend.id, context),
                    isCurrentBackend = backend.id == currentBackendId
                )
            }
    }

    /**
     * Derives a user-visible backend label through the registry descriptor display-name
     * contract (fixed localized resource, else path-derived variant title), falling back
     * to the backend's own [com.antivocale.app.transcription.TranscriptionBackend.displayName]
     * for ids the registry does not know. Raw backend ids ("sherpa-onnx",
     * "nemotron-streaming") must never reach the picker (the "missed one dispatch site"
     * bug class): every display label routes through the registry.
     */
    private suspend fun displayNameFor(backendId: String, context: Context): String =
        // TASK-442: the SAME variant-aware derivation the log row and the
        // Settings show (the old family-only form labeled the retranscribe
        // picker "Whisper" while both siblings said "Whisper Small").
        backendRegistry.resolveDisplayName(context, preferencesManager, backendId)
            .ifBlank { backendId }

    /** Only the local, configured Whisper variant. Never select a remote backend or fetch a model. */
    suspend fun multilingualRetryLabel(row: LogEntry, context: Context): String? = withContext(Dispatchers.IO) {
        val id = BuiltInBackendIds.WHISPER
        if (transcriptionBackendManager.getAvailableBackends().none { it.id == id && it.supportsAudio }) {
            return@withContext null
        }
        val path = preferencesManager.sherpaModelPath(id).first()?.takeIf { it.isNotBlank() }
            ?: return@withContext null
        val dir = File(path)
        val entry = BundledCatalog.byId(id) ?: return@withContext null
        val variant = entry.variants.firstOrNull { it.dirName == dir.name } ?: return@withContext null
        if (!entry.languagesFor(variant).containsAll(listOf("he", "ru", "en")) ||
            !CatalogModelValidator.isValidModelDir(dir, variant.files.map { it.name }) ||
            row.filePath?.let { File(it).isFile } != true
        ) return@withContext null
        // Use the same saved path that passed validation even if preferences change mid-read.
        variantAwareDisplayName(context, backendRegistry.byBackendId(id), path).takeIf { it.isNotBlank() }
    }

    fun retryMultilingual(row: LogEntry, expectedModel: String, context: Context) {
        viewModelScope.launch {
            if (multilingualRetryLabel(row, context) != expectedModel) {
                reportHistoryError(context.getString(R.string.error_model_unavailable))
                return@launch
            }
            reTranscribe(
                row, BuiltInBackendIds.WHISPER, context, TranscriptionLanguagePolicy.PREF_AUTO,
                expectedRetryModel = expectedModel,
            )
        }
    }

    fun reTranscribeWithBackend(
        originalEntry: LogEntry,
        backendId: String,
        context: android.content.Context
    ) {
        viewModelScope.launch { reTranscribe(originalEntry, backendId, context) }
    }

    /**
     * TASK-1084: the voices dialog's re-run. Re-runs the same audio with a
     * declared speaker count (EXTRA_SPEAKER_COUNT_HINT) for the diarization
     * pass: exactly k clusters, the dendrogram cut. Like the language
     * override, TRANSIENT per-request; the automatic pass stays the default.
     */
    fun reTranscribeWithSpeakerCount(
        originalEntry: LogEntry,
        speakerCount: Int,
        context: android.content.Context
    ) {
        viewModelScope.launch {
            reTranscribe(originalEntry, null, context, speakerCountHint = speakerCount)
        }
    }

    /**
     * TASK-1060.6: the History row's "Identify speakers" action. Gains
     * speaker labels on an EXISTING row by re-running its audio through the
     * ordinary retranscribe enqueue with the speaker pass FORCED on for
     * that one request (the row this action targets is usually one whose
     * global speakerLabelsEnabled toggle is off) and the row's own language
     * pin as the transient override, so the re-run reproduces the original
     * run's conditioning.
     *
     * Design trade (the task-shaped decision): the orchestrator exposes no
     * re-diarize-only entry point, and a no-ASR arm would be new engine
     * work. The windowed speaker arm already re-decodes the file on its own
     * contiguous timeline, so this action pays the same decode ON TOP of a
     * full re-ASR; no new decode path is added and the result lands as a
     * fresh row, the same re-run model the language and voices chips use.
     * The re-run's resplit rides the words-based tier (the resplit tokens
     * are transient, TASK-678) and degrades to its documented lower tiers
     * where no words timeline exists; the tiers themselves are unchanged.
     * Gating mirrors reTranscribe: the file-existence probe with its toast
     * (24h shared_audio cleanup; recorded files have no expiry) and the
     * long-audio advisory gate.
     */
    fun identifySpeakers(
        originalEntry: LogEntry,
        context: android.content.Context
    ) {
        viewModelScope.launch {
            // 1060.6 UX (maintainer, 2026-12-07): the tap gives immediate
            // feedback. The re-run lands as a NEW row at the top of
            // History, and without a cue the tap reads as a no-op.
            Toast.makeText(context,
                context.getString(R.string.identify_speakers_started),
                Toast.LENGTH_SHORT).show()
            reTranscribe(
                originalEntry,
                null,
                context,
                languageOverride = originalEntry.languagePin,
                speakerLabelsOverride = true)
        }
    }

    /**
     * TASK-546 AC3: the chip's one-tap recovery. Re-runs the same audio with
     * a chosen language as a TRANSIENT per-request override
     * ([InferenceService.EXTRA_LANGUAGE_OVERRIDE]): the persisted preference
     * stays untouched, unlike the Settings pin. Rides the ACTIVE backend
     * (LogEntity has no backend id to pin the row's original one).
     */
    fun reTranscribeWithLanguage(
        originalEntry: LogEntry,
        languageCode: String,
        context: android.content.Context
    ) {
        viewModelScope.launch {
            reTranscribe(originalEntry, null, context, languageOverride = languageCode)
        }
    }

    /** The shared retranscribe scaffold: file guard (off the caller's main
     *  thread), the TASK-432 long-audio gate (retranscribe and browse run the
     *  identical decision), dispatch. */
    private suspend fun reTranscribe(
        originalEntry: LogEntry,
        /** The ACTIVE backend unless a caller names one (the in-memory id can
         *  be null while the model is idle-unloaded, so the persisted
         *  preference decides; the gate must estimate with the same id). */
        backendId: String?,
        context: android.content.Context,
        /** TASK-546 AC3: request-scoped language; absent on the backend retranscribe. */
        languageOverride: String? = null,
        expectedRetryModel: String? = null,
        /** TASK-1084: declared speaker count; 0 = the automatic pass. */
        speakerCountHint: Int = 0,
        /** TASK-1060.6: the identify-speakers action's one-request pass
         *  force; null (every other caller) reads the preference. */
        speakerLabelsOverride: Boolean? = null
    ) {
        val resolvedBackendId = backendId ?: preferencesManager.transcriptionBackend.first()
        val filePath = originalEntry.filePath ?: return
        if (!File(filePath).exists()) {
            Toast.makeText(context, context.getString(R.string.retranscribe_file_not_found), Toast.LENGTH_SHORT).show()
            return
        }
        val appContext = context.applicationContext
        // R3: the re-run mints a fresh task id, so a legacy folder-watch row's
        // task-id evidence would not survive it; copy the recovered origin.
        val origin = effectiveSourceOrigin(
            originalEntry.taskId,
            SourceOrigin(
                originalEntry.sourceKind,
                originalEntry.sourceFolderKey,
                originalEntry.sourceFolderName,
                originalEntry.sourceSubPath,
            ),
            watchedFolders.value ?: scheduledFolderStore.folders(),
        )
        longAudioGate(resolvedBackendId, filePath, appContext, proceed = {
            fun dispatch() = dispatchTranscription(originalEntry, origin, resolvedBackendId, filePath, appContext, languageOverride, speakerCountHint, speakerLabelsOverride)
            if (expectedRetryModel == null) {
                dispatch()
            } else {
                // Confirmation can be delayed while the user changes the saved Whisper variant.
                viewModelScope.launch {
                    if (multilingualRetryLabel(originalEntry, appContext) == expectedRetryModel) {
                        dispatch()
                    } else {
                        reportHistoryError(context.getString(R.string.error_model_unavailable))
                    }
                }
            }
        })
    }

    private fun dispatchTranscription(
        originalEntry: LogEntry,
        /** R3: the row's effective origin (effectiveSourceOrigin), copied to the new row. */
        origin: SourceOrigin,
        backendId: String,
        filePath: String,
        context: android.content.Context,
        /** TASK-546 AC3: request-scoped language; absent on the backend retranscribe. */
        languageOverride: String? = null,
        /** TASK-1084: declared speaker count; 0 = the automatic pass. */
        speakerCountHint: Int = 0,
        /** TASK-1060.6: the identify-speakers action's one-request pass
         *  force; null (every other caller) reads the preference. */
        speakerLabelsOverride: Boolean? = null
    ) {
        // A folder-watch row keeps the folder-watch id shape so the redone
        // row can be found again in its folder; any other row gets a UUID.
        val newTaskId = RetranscribeIntent.taskIdFor(originalEntry, origin, RetranscribeIntent.nextTaskMs())
        val intent = RetranscribeIntent.build(
            context, originalEntry, origin, filePath, newTaskId,
            TranscriptionProfile(backendId = backendId, language = languageOverride),
        ).apply {
            if (speakerCountHint > 0) {
                putExtra(InferenceService.EXTRA_SPEAKER_COUNT_HINT, speakerCountHint)
            }
            // TASK-1060.6: the identify-speakers action forces the pass for
            // this one request; absent/false keeps the preference read.
            if (speakerLabelsOverride == true) {
                putExtra(InferenceService.EXTRA_SPEAKER_LABELS, true)
            }
        }
        // F2: unified enqueue; a restricted start rides the fallback
        // notification (the request survives), a real failure surfaces on
        // the History error channel.
        when (InferenceEnqueue.start(context, intent)) {
            InferenceEnqueue.Outcome.Started,
            InferenceEnqueue.Outcome.FallbackNotificationPosted -> Unit
            is InferenceEnqueue.Outcome.Failed ->
                reportHistoryError(context.getString(R.string.failed_to_process_audio))
        }
    }
}
