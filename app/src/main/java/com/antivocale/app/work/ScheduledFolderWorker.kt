package com.antivocale.app.work

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.documentfile.provider.DocumentFile
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.antivocale.app.R
import com.antivocale.app.data.CallRecordingFilenames
import com.antivocale.app.data.DeviceCountry
import com.antivocale.app.data.SourceKind
import com.antivocale.app.data.FileSnapshot
import com.antivocale.app.data.FolderScanPlanner
import com.antivocale.app.data.FolderWatchTaskIds
import com.antivocale.app.data.FolderWalk
import com.antivocale.app.data.FrameworkPhoneNormalizer
import com.antivocale.app.data.OriginFacts
import com.antivocale.app.data.PhoneNormalizer
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.ScheduledFolderStore
import com.antivocale.app.data.ScopeProfileSource
import com.antivocale.app.data.SenderKeys
import com.antivocale.app.service.AudioRequestIntent
import com.antivocale.app.service.InferenceEnqueue
import com.antivocale.app.service.InferenceService
import com.antivocale.app.transcription.ResolvedProfile
import com.antivocale.app.service.ResultNotificationFactory
import com.antivocale.app.transcription.BackendRegistry
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.transcription.PreCopyGateResolution
import com.antivocale.app.transcription.preCopyGateResolution
import com.antivocale.app.util.AppNotificationChannel
import com.antivocale.app.util.SharedAudioHandler
import com.antivocale.app.util.postBestEffort
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

/**
 * TASK-741 (GH #125) slice 3: the scheduled folder scan. One run lists one
 * watched folder through SAF (subfolders included, capped by [FolderWalk]),
 * feeds the listing to [FolderScanPlanner],
 * copies every stable unenqueued file into app storage (the service
 * consumes LOCAL paths, exactly like a share), and enqueues it through
 * [InferenceEnqueue] with [InferenceService.SOURCE_FOLDER_WATCH]. The
 * demoted snapshot (Failed enqueues back to enqueuedAt = null, per the
 * planner's worker-duty contract) is persisted before returning.
 *
 * The worker duties the planner's KDoc names as contract:
 *  - an empty or failed listing is scan-abandoned: the persisted-grant
 *    check below skips folders whose tree permission is gone, and a grant
 *    that is held but lists nothing is treated as a genuinely-empty
 *    folder (the enqueued-facts-kept policy bounds the damage of a
 *    provider hiccup to the awaiting entries' stability wait);
 *  - overlapping scans of the SAME folder must not run: [scanMutexes]
 *    serializes per folder across the periodic run and the manual
 *    scan-now (a second arrival schedules a backoff re-check instead of
 *    dropping its wake: the in-flight scan may have listed before the
 *    file that woke it landed).
 *
 * Wired for DI via [HiltWorker] like [SubtitleChoiceTimeoutWorker].
 */
@HiltWorker
class ScheduledFolderWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val store: ScheduledFolderStore,
    private val scopeProfileSource: ScopeProfileSource,
    /** TASK-1037: the live-session sources the share-dir sweep must exempt. */
    private val sessionDao: com.antivocale.app.data.local.SessionDao,
    private val transcriptionBackendManager: TranscriptionBackendManager,
    private val backendRegistry: BackendRegistry,
    private val preferencesManager: PreferencesManager,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val scanNow = inputData.getBoolean(KEY_SCAN_NOW, false)
        if (!canScan(scanNow, isStopped)) return Result.success()
        val treeUri = inputData.getString(KEY_TREE_URI)
            ?: return Result.failure()
        val attempt = inputData.getInt(KEY_RECHECK_ATTEMPT, 0)
        return scanFolder(treeUri, scanNow, attempt)
    }

    /** scanNow is slice 4's seam: the manual trigger distinguishes its runs
     *  (logging/UX); the serialization treats both identically. */
    private suspend fun scanFolder(treeUriString: String, scanNow: Boolean, attempt: Int): Result {
        // Per-folder serialization: the planner's read-plan-write window is
        // not protected by the store's mutation mutex, so a periodic run and
        // a manual scan-now of the same folder must not interleave.
        val mutex = scanMutexes.computeIfAbsent(treeUriString) { Mutex() }
        if (!mutex.tryLock()) {
            // The in-flight scan may have listed BEFORE the file that woke
            // this run landed: a follow-up re-check keeps it from waiting
            // for the next periodic run.
            Log.i(TAG, "Scan of $treeUriString already in flight; re-checking shortly")
            ScheduledFolderScheduler.recheck(applicationContext, treeUriString, attempt, scanNow)
            return Result.success()
        }
        try {
            // Before anything that can abandon the scan: a cutoff fixed only by
            // a successful scan would move past the clips saved until then.
            setMissingUpgradeCutoffs(applicationContext, store)
            val folder = store.byUri(treeUriString) ?: run {
                // Removed between schedule and run: drop the schedule with it.
                ScheduledFolderScheduler.cancel(applicationContext, treeUriString)
                return Result.success()
            }
            // Uri.parse is lenient (never throws for non-null); a garbage
            // string simply matches no persisted grant below.
            val treeUri = Uri.parse(treeUriString)
            if (!grantHeld(treeUri)) {
                Log.w(TAG, "Persisted grant lost for $treeUriString; scan abandoned (record kept)")
                return Result.success()
            }
            // ONE projection query replaces DocumentFile's 4N+1 binder
            // round trips, and (the load-bearing part) makes a BROKEN
            // listing distinguishable from an EMPTY folder: a null cursor
            // or a throwing query is scan-abandoned with the snapshot kept
            // verbatim, while an empty cursor with the grant held is a
            // genuinely-empty folder and plans normally (review F1).
            // The walk descends subfolders (FolderWalk owns the caps); a
            // failed SUBdirectory query fails the whole listing the same way.
            val listing = try {
                FolderListing.listWithStatus(applicationContext, treeUri) ?: run {
                    Log.w(TAG, "Listing failed for $treeUriString; scan abandoned, snapshot kept")
                    return Result.success()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Listing threw for $treeUriString; scan abandoned, snapshot kept", e)
                return Result.success()
            }
            // Access can lapse during the walk and leave an apparently complete empty cursor.
            if (!grantHeld(treeUri)) {
                Log.w(TAG, "Persisted grant lost during listing; scan abandoned, snapshot kept")
                return Result.success()
            }
            val childrenWithUris = listing.children
            val children = childrenWithUris.map { it.first }
            if (listing.truncated) {
                Log.w(TAG, "Walk of $treeUriString hit the depth/entry cap; files beyond it are not scanned")
            }
            val now = System.currentTimeMillis()
            // The record already carries the snapshot; a second store read
            // would re-decode the same JSON for one field.
            val previous = if (folder.recursiveBaselined) {
                folder.snapshot
            } else {
                // A pre-recursion folder (or a capped add): its subfolder
                // backlog is recorded as handled before planning, persisted
                // with the flag flip in ONE write. A truncated walk saw only
                // part of the subfolders, so the flag stays false and the next
                // scans keep baselining what they newly see, but ONLY files at
                // or before the persisted cutoff: a file beyond the cap that
                // later comes into view is backlog, while a save made after the
                // cutoff plans normally. The cutoff is already stored: a legacy
                // record got the app's update time above, a capped add its
                // listing time.
                val cutoff = checkNotNull(folder.recursiveBaselineCutoff) { "upgrade cutoff missing" }
                val upgraded = FolderScanPlanner.recursiveUpgradeBaseline(
                    children, folder.snapshot, now, cutoff, folder.allowSmallUndatedBatch,
                )
                val complete = !listing.truncated
                val undatedBacklog = FolderScanPlanner.undatedBacklogCount(
                    children, folder.snapshot, folder.allowSmallUndatedBatch,
                )
                if (undatedBacklog > 0) {
                    Log.w(TAG, "$undatedBacklog undated subfolder files of $treeUriString kept as backlog")
                    // Post first so a crash can repeat the notice but cannot silently consume it.
                    postUndatedBacklogNotice(applicationContext, treeUriString, folder.displayName)
                }
                if (complete || upgraded != folder.snapshot) {
                    store.saveSnapshot(treeUriString, upgraded, recursiveBaselined = complete)
                }
                Log.i(
                    TAG,
                    "Recursive upgrade of $treeUriString: ${upgraded.size - folder.snapshot.size} " +
                        "subfolder files baselined, flag ${if (complete) "flipped" else "kept (walk truncated)"}",
                )
                upgraded
            }
            // A capped walk did not reach every file: what it did not list
            // is unseen, not vanished, and keeps its snapshot entry.
            // Resolve once per distinct caller/subfolder and backend. A scoped
            // override can change a refusal verdict even when the global model stays put.
            val selectedBackendId = preferencesManager.transcriptionBackend.first()
            val profiles = mutableMapOf<FileOriginKey, ResolvedProfile>()
            val gates = mutableMapOf<String, PreCopyGateResolution>()
            val countryIso = DeviceCountry.iso(applicationContext)
            suspend fun profileFor(name: String): ResolvedProfile {
                val key = fileOriginKey(name, countryIso)
                return profiles.getOrPut(key) {
                    scopeProfileSource.resolve(
                        OriginFacts(
                            folderTreeUri = treeUriString,
                            subPath = key.subPath,
                            senderStorageId = key.senderStorageId,
                        ))
                }
            }
            suspend fun gateFor(profile: ResolvedProfile): PreCopyGateResolution {
                val id = profile.backendOverride ?: selectedBackendId
                return gates.getOrPut(id) {
                    transcriptionBackendManager.preCopyGateResolution(id, backendRegistry, preferencesManager)
                }
            }
            // Re-arm only refusals whose effective model changed. An unseen file
            // in a truncated walk must retain its previous checkpoint.
            val visible = children.mapTo(mutableSetOf()) { it.name }
            val rechecked = previous.map { saved ->
                if (saved.refusedBy == null || saved.name !in visible) saved else {
                    val gate = gateFor(profileFor(saved.name))
                    if (saved.settledUnder(gate.backendId, gate.modelPath)) saved
                    else FileSnapshot(saved.name, saved.size, null)
                }
            }
            val plan = FolderScanPlanner.plan(
                children, rechecked, now = now, listingComplete = !listing.truncated,
            )
            // A first-sight file waits for a second same-size sighting; the
            // follow-up brings that sighting seconds later instead of a
            // period later (deferred batch-cap tails ride it too).
            if (plan.awaitingStability.isNotEmpty() || plan.morePending) {
                ScheduledFolderScheduler.recheck(applicationContext, treeUriString, attempt, scanNow)
            }
            if (plan.toEnqueue.isEmpty()) {
                // Quiet scan: skip the no-op write when nothing moved.
                if (plan.nextSnapshot != previous) {
                    store.saveSnapshot(treeUriString, plan.nextSnapshot)
                }
                return Result.success()
            }

            // The snapshot is persisted per successful enqueue, not once at
            // the end: a worker cancellation (the 10-minute stop limit, an
            // OEM freezer kill) mid-batch must not re-open the double-
            // transcription race the per-folder mutex closed (review F2).
            val working = initialCheckpoint(plan)
            var enqueued = 0
            var failed = 0
            var refused = 0
            val profilesByName = plan.toEnqueue.associate { it.name to profileFor(it.name) }
            fun profileOf(child: FolderScanPlanner.Child) = profilesByName.getValue(child.name)
            // Same-model files run back to back (fewer model swaps in the
            // service queue); the global model's group goes first.
            val ordered = orderByBackend(plan.toEnqueue) { profileOf(it).backendOverride }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                for (child in ordered) {
                    if (!canScan(scanNow, isStopped)) break
                    val uri = childrenWithUris.firstOrNull { it.first.name == child.name }?.second
                    val stamped: FileSnapshot
                    if (uri == null) {
                        // Defensive: a planner name the listing lacks is a
                        // retry, never a silent consume of the dedup fact.
                        Log.w(TAG, "No uri for planned ${child.name}; demoting")
                        stamped = FileSnapshot(child.name, child.size, null)
                        failed++
                    } else {
                        val selectedGate = gateFor(profileOf(child))
                        val copy = SharedAudioHandler.copyToAppStorage(
                            applicationContext, uri, preCopyGate = selectedGate.gate)
                        // A large SAF copy may span a pause or cancellation.
                        if (!canScan(scanNow, isStopped)) break
                        val outcome = (copy as? SharedAudioHandler.CopyResult.Success)
                            ?.let {
                                InferenceEnqueue.start(
                                    applicationContext,
                                    buildServiceIntent(
                                        applicationContext, it.path, child.name, treeUriString,
                                        folder.displayName, profileOf(child),
                                    ),
                                )
                            }
                        when (val settled = scanFileOutcome(
                            child.name, child.size, System.currentTimeMillis(), copy, outcome,
                            selectedGate)
                        ) {
                            is ScanFileOutcome.Enqueued -> {
                                stamped = settled.snapshot
                                enqueued++
                            }
                            is ScanFileOutcome.Refused -> {
                                stamped = settled.snapshot
                                refused++
                                Log.i(TAG, "Pre-copy gate refused a file; " +
                                    "stamped terminal under backend ${settled.snapshot.refusedBy}")
                            }
                            is ScanFileOutcome.Retry -> {
                                // The demote-not-drop contract: the entry keeps
                                // its size baseline and retries next scan.
                                Log.w(TAG, "Copy/enqueue failed or memory-ceiling refused; demoting to retry next scan")
                                stamped = settled.snapshot
                                failed++
                            }
                        }
                    }
                    val idx = working.indexOfFirst { it.name == child.name }
                    if (idx >= 0) working[idx] = stamped
                    // WorkManager can cancel between the handoff and the
                    // store's suspend point. Finish just this checkpoint.
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        store.saveSnapshot(treeUriString, working.toList())
                    }
                }
            }
            // In the background-only regime weeks can pass without an app
            // open, and the share-dir cleanup runs only at process start:
            // the scan tail owns its copies' hygiene.
            try {
                val exempt = sessionDao.getLiveSourcePaths().toSet()
                SharedAudioHandler.cleanupOldFiles(applicationContext, exemptPaths = exempt)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Shared audio cleanup skipped or failed", e)
            }
            // The visible trace for terminally refused files: where a
            // copied-and-enqueued file got a History ERROR row, a pre-copy
            // refusal enqueues nothing and leaves none. One quiet,
            // self-replacing summary per refusing scan.
            if (refused > 0) {
                postRefusedFilesSummary(applicationContext, refused)
            }
            Log.i(
                TAG,
                "Scanned $treeUriString${if (scanNow) " (manual)" else ""}: " +
                    "$enqueued enqueued, $failed failed and demoted" +
                    (if (refused > 0) ", $refused refused (terminal)" else "") +
                    ", ${plan.awaitingStability.size} awaiting stability" +
                    if (plan.morePending) ", batch cap deferred the tail" else "",
            )
            return Result.success()
        } finally {
            mutex.unlock()
        }
    }

    private fun grantHeld(treeUri: Uri): Boolean =
        com.antivocale.app.util.TreeUris.holdsPersistableReadGrant(applicationContext, treeUri)

    companion object {
        private const val TAG = "ScheduledFolderWorker"
        const val KEY_TREE_URI = "tree_uri"
        const val KEY_SCAN_NOW = "scan_now"

        /**
         * The refused-files summary's fixed id (2506, documented free
         * headroom under the allocator base; see
         * ResultNotificationFactory's reserved-range table).
         * Self-replacing: one live summary at a time, re-posted only when
         * a later scan refuses NEW files (a terminal refusal never
         * re-enters the eligible pool while the refusing backend stays
         * selected, so each file refuses at most once per backend).
         */
        const val REFUSED_SUMMARY_NOTIFICATION_ID = 2506

        /**
         * The summary notification itself, separated from the post so the
         * JVM harness can pin its content without notification-permission
         * setup. The batch-summary family: the interrupted-runs channel
         * (one step below the result channel's heads-up), because this is
         * an informative "background work that will never complete"
         * trace, not a result.
         */
        internal fun refusedSummaryNotification(
            context: Context,
            refused: Int,
        ): Notification =
            ResultNotificationFactory(context).alertNotification(
                title = context.getString(R.string.folder_watch_title),
                text = context.resources.getQuantityString(
                    R.plurals.folder_watch_refused_files, refused, refused),
                priority = NotificationCompat.PRIORITY_DEFAULT,
                channel = AppNotificationChannel.INTERRUPTED_RUNS,
            )

        /** Posts [refusedSummaryNotification]. Best effort: the user's
         *  channel or app being silenced logs and skips (the refusal facts
         *  are already stamped either way, so a dropped post loses only
         *  the trace, never the dedup state). */
        internal fun postRefusedFilesSummary(context: Context, refused: Int) {
            postBestEffort(context, AppNotificationChannel.INTERRUPTED_RUNS,
                REFUSED_SUMMARY_NOTIFICATION_ID, TAG) {
                refusedSummaryNotification(context, refused)
            }
        }

        /**
         * The undated-backlog notice's fixed id (2508, see
         * ResultNotificationFactory's reserved-range table). The tree URI
         * tag lets each folder replace only its own notice.
         */
        const val UNDATED_BACKLOG_NOTIFICATION_ID = 2508

        /** Tells the user that [folderName]'s undated files were not queued
         *  (see [FolderScanPlanner.undatedBacklogCount]). Best effort, like
         *  [postRefusedFilesSummary]. */
        private fun postUndatedBacklogNotice(context: Context, treeUri: String, folderName: String) {
            postBestEffort(context, AppNotificationChannel.INTERRUPTED_RUNS,
                UNDATED_BACKLOG_NOTIFICATION_ID, TAG, notificationTag = treeUri) {
                ResultNotificationFactory(context).alertNotification(
                    title = context.getString(R.string.folder_watch_existing_title),
                    text = context.getString(R.string.folder_watch_existing_description, folderName),
                    priority = NotificationCompat.PRIORITY_DEFAULT,
                    channel = AppNotificationChannel.INTERRUPTED_RUNS,
                )
            }
        }

        /**
         * Gives every folder watched before subfolders were scanned the app's
         * update time as its backlog cutoff. Runs at app start (a paused
         * watch never scans) and before each scan (which may beat app start's).
         * On a fresh install the update time is the install time, but no such
         * folder exists there: every folder added since is either already
         * baselined or carries its own listing time as cutoff.
         */
        internal suspend fun setMissingUpgradeCutoffs(context: Context, store: ScheduledFolderStore) =
            store.setMissingUpgradeCutoffs(
                context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime,
            )

        /** Stability re-checks already spent in this lineage (backoff index). */
        const val KEY_RECHECK_ATTEMPT = "recheck_attempt"

        internal fun canScan(scanNow: Boolean, stopped: Boolean): Boolean =
            !stopped && (scanNow || !AutomationPause.paused.value)

        // The planner projects a fully successful batch. A partial checkpoint
        // must only acknowledge actual handoffs, including when model grouping
        // changes the processing order or a stop interrupts the batch.
        internal fun initialCheckpoint(plan: FolderScanPlanner.Plan): MutableList<FileSnapshot> {
            val pending = plan.toEnqueue.mapTo(mutableSetOf()) { it.name }
            return plan.nextSnapshot.mapTo(mutableListOf()) {
                if (it.name in pending) it.copy(enqueuedAt = null) else it
            }
        }

        /**
         * The share-shaped request (local path + request type), with the folder
         * watch as the source so History rows and the skip logic can tell the
         * origin apart; no source package (no calling app). [relativePath] is the
         * planner's name (see FolderScanPlanner's IDENTITY); the caller lookup
         * reads its basename, the file name a recorder actually wrote, and its
         * parent directory rides as the History subfolder (null for a root file).
         * [profile] is the file's already-resolved scope profile (R6; resolved
         * by the scan, so this stays a pure builder); null sets no override.
         */
        internal fun buildServiceIntent(
            context: Context,
            localPath: String,
            relativePath: String,
            treeUri: String,
            folderName: String,
            profile: ResolvedProfile? = null,
        ): Intent =
            // TASK-776: the shared audio-request factory.
            AudioRequestIntent.make(
                context,
                InferenceService.SOURCE_FOLDER_WATCH,
                // The id shape (tree + relative-path hashes) is owned by
                // FolderWatchTaskIds; see its KDoc for why both ride it.
                FolderWatchTaskIds.mint(treeUri, relativePath, System.currentTimeMillis()),
                localPath,
                senderName = CallRecordingFilenames.callerFromFileName(FolderScanPlanner.baseNameOf(relativePath)),
                sourceKind = SourceKind.FOLDER_WATCH,
                sourceFolderKey = treeUri,
                sourceFolderName = folderName,
                sourceSubPath = FolderScanPlanner.subPathOf(relativePath),
                backendOverride = profile?.backendOverride,
                languageOverride = profile?.languageOverride,
            )

        /**
         * One planned file's resolve inputs: its subfolder and its caller's
         * sender storage id. Never logged (the id carries the caller).
         */
        internal data class FileOriginKey(val subPath: String?, val senderStorageId: String?)

        /**
         * [relativePath]'s [FileOriginKey]: the caller label is the same
         * [CallRecordingFilenames.callerFromFileName] read [buildServiceIntent]
         * stamps as the sender name, keyed like any call recording (a file
         * name with no caller gives a null sender id).
         */
        internal fun fileOriginKey(
            relativePath: String,
            countryIso: String?,
            phone: PhoneNormalizer = FrameworkPhoneNormalizer,
        ): FileOriginKey =
            FileOriginKey(
                subPath = FolderScanPlanner.subPathOf(relativePath),
                senderStorageId = SenderKeys.forCallRecording(
                    CallRecordingFilenames.callerFromFileName(FolderScanPlanner.baseNameOf(relativePath)),
                    countryIso,
                    phone,
                )?.storageId(),
            )

        /**
         * R6: the scan's enqueue order, stably sorted by resolved backend
         * override (null, the global model, first), so same-model files
         * run back to back; the planner's order holds inside each group.
         */
        internal fun <T> orderByBackend(items: List<T>, backendOf: (T) -> String?): List<T> =
            items.sortedWith(compareBy<T, String?>(nullsFirst(naturalOrder<String>())) { backendOf(it) })

        /** The per-folder serialization (see the class KDoc). */
        private val scanMutexes = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

        /**
         * Runs [block] holding [treeUri]'s scan lock, the same mutex a scan
         * holds from its record read to its last snapshot write. Settings
         * wraps its record add and remove in it: a scan that read the old
         * record must finish before a remove lands, or it could outlive the
         * remove and overwrite a re-add's fresh baseline (the store's writes
         * match on the tree uri only). A scan arriving while Settings holds
         * the lock takes its usual tryLock miss and schedules a re-check.
         */
        internal suspend fun <T> withFolderScanLock(treeUri: String, block: suspend () -> T): T =
            scanMutexes.computeIfAbsent(treeUri) { Mutex() }.withLock { block() }
    }
}

/**
 * The folder listing the worker scans and the add-time baseline records
 * (one owner, so both see the same children for the same tree).
 */
internal object FolderListing {

    /** One recursive listing: the (child, uri) pairs and whether a cap cut the walk. */
    data class Listing(
        val children: List<Pair<FolderScanPlanner.Child, Uri>>,
        val truncated: Boolean,
    )

    /**
     * The recursive listing: (child, uri) pairs whose child name is the
     * relative path from the tree root (a bare name for a root file), plus
     * the truncation flag, or NULL when the provider answered nothing for
     * the root OR for any subdirectory (scan-abandoned; a broken subtree is
     * never read as an empty one). The walk policy (depth/entry caps,
     * hidden-directory skip, path joining, the failure contract) lives in
     * [FolderWalk]; this only supplies one DocumentsContract child query per
     * directory. A throwing query propagates (the worker reads it as
     * scan-abandoned, as before recursion).
     */
    fun listWithStatus(context: Context, treeUri: Uri): Listing? {
        val root = DocumentsContract.getTreeDocumentId(treeUri)
        val walk = FolderWalk.walk(root) { dirDocId -> queryChildren(context, treeUri, dirDocId) }
            ?: return null
        return Listing(
            children = walk.entries.map { entry ->
                entry.child to DocumentsContract.buildDocumentUriUsingTree(treeUri, entry.documentId)
            },
            truncated = walk.truncated,
        )
    }

    /** [listDirectory]'s answer: [FolderWalk.DirFiles] with uris in place of document ids. */
    sealed class DirListing {
        /** The directory's file children: (relative path from the tree root, uri). */
        data class Files(val files: List<Pair<String, Uri>>) : DirListing()
        object NotFound : DirListing()
        object Ambiguous : DirListing()
        object Unavailable : DirListing()
    }

    /**
     * ONE directory of the tree, the one whose files [listWithStatus] names
     * under [subPath] (null = the root), fully listed one level deep with no
     * cap. The segment resolution and path joining are [FolderWalk.listDirectory].
     * A throwing query propagates, as in [listWithStatus].
     */
    fun listDirectory(context: Context, treeUri: Uri, subPath: String?): DirListing {
        val root = DocumentsContract.getTreeDocumentId(treeUri)
        return when (val dir = FolderWalk.listDirectory(root, subPath) { id -> queryChildren(context, treeUri, id) }) {
            is FolderWalk.DirFiles.Found -> DirListing.Files(
                dir.files.map { (relPath, docId) ->
                    relPath to DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                },
            )
            FolderWalk.DirFiles.NotFound -> DirListing.NotFound
            FolderWalk.DirFiles.Ambiguous -> DirListing.Ambiguous
            FolderWalk.DirFiles.Unavailable -> DirListing.Unavailable
        }
    }

    /**
     * A child cursor is a COMPLETE listing only when its extras carry
     * neither [DocumentsContract.EXTRA_LOADING] = true (the provider is still
     * fetching and returned a partial result) nor [DocumentsContract.EXTRA_ERROR].
     * A partial or errored cursor read as a full one would make unseen files
     * look vanished, and an empty partial subfolder would let the recursive
     * upgrade complete without baselining that subtree.
     */
    internal fun isCompleteListing(extras: android.os.Bundle?): Boolean {
        if (extras == null) return true
        return !extras.getBoolean(DocumentsContract.EXTRA_LOADING, false) &&
            !extras.containsKey(DocumentsContract.EXTRA_ERROR)
    }

    /**
     * One directory's children as walk rows, or NULL when the provider
     * answered nothing, or only a partial (loading) or errored cursor
     * ([isCompleteListing]): the walk then fails as a whole and the scan is
     * abandoned and retried. A missing name, MIME or document id filters the row.
     */
    private fun queryChildren(context: Context, treeUri: Uri, dirDocId: String): List<FolderWalk.Row>? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirDocId)
        val cursor = context.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            ),
            null, null, null,
        ) ?: return null
        cursor.use { c ->
            if (!isCompleteListing(c.extras)) {
                Log.w("FolderListing", "Partial or errored listing of $dirDocId; walk abandoned")
                return null
            }
            val nameIx = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIx = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIx = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
            val mtimeIx = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            val idIx = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val out = ArrayList<FolderWalk.Row>(c.count)
            while (c.moveToNext()) {
                val name = c.getString(nameIx) ?: continue
                val mime = c.getString(mimeIx) ?: continue
                val docId = c.getString(idIx) ?: continue
                val size = if (c.isNull(sizeIx)) 0L else c.getLong(sizeIx)
                val mtime = if (c.isNull(mtimeIx)) 0L else c.getLong(mtimeIx)
                out += FolderWalk.Row(
                    name = name,
                    isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                    size = size,
                    lastModified = mtime,
                    documentId = docId,
                )
            }
            return out
        }
    }
}

/**
 * One planned file's scan-loop outcome (TASK-1129 review F3): the snapshot
 * entry to persist plus which counter the scan log credits. Pure, so the
 * terminal-vs-retry policy is JVM-testable without WorkManager (this
 * worker's only JVM harness covers its non-loop halves).
 */
internal sealed interface ScanFileOutcome {
    /** Handed over: the planner's never-again stamp (enqueuedAt). */
    data class Enqueued(val snapshot: FileSnapshot) : ScanFileOutcome

    /** A terminal policy pre-copy refusal
     *  ([SharedAudioHandler.CopyResult.isTerminalPolicyRefusal] owns which:
     *  the byte bound, and a duration over the heap-only per-device bound
     *  the producer stamps [SharedAudioHandler.CopyResult.DurationTooLong.exceedsStableCeiling]):
     *  the never-again stamp settles the file under the REFUSING selection
     *  ([PreCopyGateResolution.refusalKey] mints the stamp's whole key,
     *  model half and re-arm semantics included), and the scan posts the
     *  refused-files summary so the silent-consume class stays visible. */
    data class Refused(val snapshot: FileSnapshot) : ScanFileOutcome

    /** A transient copy or enqueue failure - including a duration refused
     *  only by the RAM-derived ceiling (the volatile class; TASK-1130:
     *  [SharedAudioHandler.CopyResult.isTerminalPolicyRefusal] keeps it off
     *  the permanent list): keep the size baseline and retry next
     *  scan (enqueuedAt = null). */
    data class Retry(val snapshot: FileSnapshot) : ScanFileOutcome
}

internal fun scanFileOutcome(
    name: String,
    size: Long,
    now: Long,
    copy: SharedAudioHandler.CopyResult,
    enqueueOutcome: InferenceEnqueue.Outcome?,
    /** The scan's gate resolution (the same single resolution the planner
     *  re-arm key and the gate itself ride): the Refused arm mints its
     *  stamp's whole key from it, [PreCopyGateResolution.refusalKey]. */
    resolution: PreCopyGateResolution,
): ScanFileOutcome = when {
    copy is SharedAudioHandler.CopyResult.Success &&
        enqueueOutcome !is InferenceEnqueue.Outcome.Failed ->
        ScanFileOutcome.Enqueued(FileSnapshot(name, size, now))
    // TASK-1130: [SharedAudioHandler.CopyResult.isTerminalPolicyRefusal]
    // owns which refusals stamp never-again; the stamp's scoping key
    // comes whole from the resolution (every pre-copy refusal class
    // fires only through a gate whose backend could not stream, so a
    // streaming-capable successor re-offers the file).
    copy.isTerminalPolicyRefusal -> {
        val key = resolution.refusalKey(copy)
        ScanFileOutcome.Refused(FileSnapshot(name, size, now, key.backendId, key.modelPath))
    }
    else -> ScanFileOutcome.Retry(FileSnapshot(name, size, null))
}

/**
 * The scheduling half of slice 3: keeps one unique periodic name per folder
 * (the store's period drives the interval), cancels schedules for removed
 * folders, and posts the manual scan-now one-shot under the same per-folder
 * name family.
 */
object ScheduledFolderScheduler {

    private const val TAG = "scheduled_folder_watch"
    private const val MEDIA_TRIGGER_NAME = "scheduled_folder_media_trigger"
    private const val URI_TAG_PREFIX = "fw:"

    private fun uniqueName(treeUri: String) = "scheduled_folder_scan:$treeUri"

    /**
     * A folder's one-shot names. The kind rides after '|', which never occurs
     * in an encoded tree URI: a plain "_now" suffix let folder "Calls" own
     * the name "...Calls_now", the PERIODIC name of a sibling folder
     * "Calls_now", so removing one folder cancelled the other's schedule.
     */
    private fun oneShotName(treeUri: String, kind: String) = "${uniqueName(treeUri)}|$kind"

    /**
     * The two-directional reconcile: enqueues (or updates) one unique
     * periodic per watched folder AND cancels schedules whose folder record
     * is gone (a zombie wake per period otherwise survives every restart,
     * review F6; enumeration rides the TAG, the tree uri comes from the
     * work's own input data).
     */
    @Synchronized
    fun sync(context: Context, folders: List<com.antivocale.app.data.WatchedFolder>) {
        val wm = WorkManager.getInstance(context)
        if (AutomationPause.paused.value) {
            disarmMediaTrigger(context)
            for (folder in folders) {
                for (name in automaticNamesOf(folder.treeUri)) wm.cancelUniqueWork(name)
            }
            return
        }
        val wanted = folders.associateBy { it.treeUri }
        for (folder in wanted.values) {
            enqueuePeriodic(wm, folder)
        }
        if (wanted.isEmpty()) disarmMediaTrigger(context) else armMediaTrigger(context)
        val infos: List<androidx.work.WorkInfo> = kotlinx.coroutines.runBlocking {
            wm.getWorkInfosByTag(TAG).get()
        }
        for (info in infos) {
            if (info.state.isFinished) continue
            val treeUri = info.tags.firstOrNull { it.startsWith(URI_TAG_PREFIX) }?.removePrefix(URI_TAG_PREFIX)
            if (treeUri != null && treeUri !in wanted) {
                Log.w(TAG, "Cancelling zombie folder-watch schedule (folder record gone): ${info.id}")
                wm.cancelWorkById(info.id)
            }
        }
    }

    /**
     * Cancels every unique work of one folder when its record goes away: the
     * periodic AND the scan-now, trigger and re-check one-shots (a queued
     * follow-up would otherwise still wake after the remove).
     */
    fun cancel(context: Context, treeUri: String) {
        val wm = WorkManager.getInstance(context)
        for (name in uniqueNamesOf(treeUri)) wm.cancelUniqueWork(name)
    }

    /** Every unique work name one folder can hold; [cancel] clears them all. */
    internal fun uniqueNamesOf(treeUri: String): List<String> = automaticNamesOf(treeUri) +
        listOf(oneShotName(treeUri, "now"), oneShotName(treeUri, "manual-recheck"))

    internal fun automaticNamesOf(treeUri: String): List<String> = listOf(
        uniqueName(treeUri),
        oneShotName(treeUri, "trigger"),
        oneShotName(treeUri, "recheck"),
    )

    /**
     * The targeted reconcile for one mutation (TASK-741 slice 4): the caller
     * holds the changed folder, so the full sync (every folder re-enqueued
     * plus the zombie sweep) is strictly more work than the one enqueue.
     * The sweep stays owned by remove (a direct cancel) and by the app-start
     * self-heal.
     */
    fun enqueueFolder(context: Context, folder: com.antivocale.app.data.WatchedFolder) {
        if (AutomationPause.paused.value) return
        enqueuePeriodic(WorkManager.getInstance(context), folder)
        armMediaTrigger(context)
    }

    /**
     * The scan-on-save wake (the periodic run stays as the safety net). A
     * content-URI-triggered one-shot: the system runs it when MediaStore
     * reports a change under the audio or downloads collections (a saver
     * like Signal publishes through MediaStore, and the media index picks
     * up raw-path writes on API 30+), so nothing runs or polls in between
     * and photos or videos never wake it. A trigger job fires ONCE: the
     * trigger worker re-arms itself (append) while folders remain.
     *
     * [policy] is KEEP for the arm-if-missing callers (app start, folder
     * add: a pending trigger must not be duplicated) and APPEND_OR_REPLACE
     * from the running trigger worker (KEEP would drop the re-arm because
     * the running work itself still holds the name).
     */
    fun armMediaTrigger(context: Context, policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
        if (AutomationPause.paused.value) return
        WorkManager.getInstance(context).enqueueUniqueWork(MEDIA_TRIGGER_NAME, policy, mediaTriggerRequest())
    }

    fun disarmMediaTrigger(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(MEDIA_TRIGGER_NAME)
    }

    internal fun mediaTriggerRequest(): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<FolderMediaTriggerWorker>()
            .setConstraints(
                Constraints.Builder()
                    .addContentUriTrigger(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true)
                    .apply {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            addContentUriTrigger(MediaStore.Downloads.EXTERNAL_CONTENT_URI, true)
                        }
                    }
                    // One save posts several changes (insert, publish,
                    // metadata): coalesce them into one wake, yet never hold
                    // a save longer than a few seconds.
                    .setTriggerContentUpdateDelay(1, TimeUnit.SECONDS)
                    .setTriggerContentMaxDelay(5, TimeUnit.SECONDS)
                    .build(),
            )
            .addTag(TAG)
            .build()

    /**
     * The scan a media change asks for: immediate, appended behind a running
     * one (KEEP would drop it while a scan that may have listed too early
     * still runs; the per-folder mutex serializes the rest).
     */
    fun triggeredScan(context: Context, treeUri: String) {
        if (AutomationPause.paused.value) return
        WorkManager.getInstance(context).enqueueUniqueWork(
            oneShotName(treeUri, "trigger"),
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            followUpRequest(treeUri, attempt = 0, delaySeconds = 0),
        )
    }

    /**
     * The stability follow-up: re-scan [treeUri] after the backoff step for
     * [attempt], or nothing once the backoff is spent. Its own name so a
     * long backoff step never delays a fresh trigger scan.
     */
    fun recheck(context: Context, treeUri: String, attempt: Int, scanNow: Boolean = false) {
        if (!ScheduledFolderWorker.canScan(scanNow, stopped = false)) return
        val delay = FolderScanPlanner.recheckDelaySeconds(attempt) ?: return
        WorkManager.getInstance(context).enqueueUniqueWork(
            oneShotName(treeUri, if (scanNow) "manual-recheck" else "recheck"),
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            followUpRequest(treeUri, attempt + 1, delay, scanNow),
        )
    }

    internal fun followUpRequest(
        treeUri: String, attempt: Int, delaySeconds: Long, scanNow: Boolean = false,
    ): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<ScheduledFolderWorker>()
            .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            .setInputData(
                Data.Builder()
                    .putString(ScheduledFolderWorker.KEY_TREE_URI, treeUri)
                    .putInt(ScheduledFolderWorker.KEY_RECHECK_ATTEMPT, attempt)
                    .putBoolean(ScheduledFolderWorker.KEY_SCAN_NOW, scanNow)
                    .build(),
            )
            .build()

    /**
     * The one enqueue arm [sync] and [enqueueFolder] share (review F3): the
     * unique name, the UPDATE policy, both tags, and the input data are one
     * contract with two callers - a future change landing in only one site
     * would silently break the other (the zombie sweep enumerates by TAG,
     * the worker resolves its folder from KEY_TREE_URI).
     */
    private fun enqueuePeriodic(wm: WorkManager, folder: com.antivocale.app.data.WatchedFolder) {
        wm.enqueueUniquePeriodicWork(
            uniqueName(folder.treeUri),
            ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<ScheduledFolderWorker>(folder.periodHours.toLong(), TimeUnit.HOURS)
                // The family tag enumerates every folder-watch work for
                // the zombie sweep; the per-uri tag identifies WHICH
                // folder (WorkInfo 2.10 exposes tags but not input data).
                .addTag(TAG)
                .addTag("$URI_TAG_PREFIX${folder.treeUri}")
                .setInputData(
                    Data.Builder().putString(ScheduledFolderWorker.KEY_TREE_URI, folder.treeUri).build(),
                )
                .build(),
        )
    }

    /**
     * The manual trigger (slice 4's Scan now button): a plain one-shot.
     * Deliberately NOT expedited (TASK-803): on API 26-30 WorkManager routes
     * every expedited request through the foreground fallback and calls
     * getForegroundInfo(), whose CoroutineWorker default throws; the work
     * then resolves FAILED and the tapped scan silently never runs. Expedited
     * buys nothing here (on 31+ this policy already falls back to a normal
     * request under quota pressure), and overlap with a running periodic
     * scan of the same folder is prevented by the worker's per-folder mutex,
     * not by the name (a one-shot cannot share a periodic's unique slot
     * without replacing the schedule).
     */
    fun scanNow(context: Context, treeUri: String) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            oneShotName(treeUri, "now"),
            ExistingWorkPolicy.KEEP,
            scanNowRequest(treeUri),
        )
    }

    internal fun scanNowRequest(treeUri: String): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<ScheduledFolderWorker>()
            .setInputData(
                Data.Builder()
                    .putString(ScheduledFolderWorker.KEY_TREE_URI, treeUri)
                    .putBoolean(ScheduledFolderWorker.KEY_SCAN_NOW, true)
                    .build(),
            )
            .build()
}

/**
 * The scan-on-save wake (see [ScheduledFolderScheduler.armMediaTrigger]):
 * runs when the system reports a new or changed audio/download item, posts
 * one immediate scan per watched folder, and re-arms itself. With no folder
 * left it simply does not re-arm, so removing the last folder ends the wakes.
 */
@HiltWorker
class FolderMediaTriggerWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val store: ScheduledFolderStore,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (AutomationPause.paused.value) return Result.success()
        val folders = store.folders()
        if (folders.isEmpty()) return Result.success()
        for (folder in folders) {
            ScheduledFolderScheduler.triggeredScan(applicationContext, folder.treeUri)
        }
        ScheduledFolderScheduler.armMediaTrigger(applicationContext, ExistingWorkPolicy.APPEND_OR_REPLACE)
        return Result.success()
    }
}
