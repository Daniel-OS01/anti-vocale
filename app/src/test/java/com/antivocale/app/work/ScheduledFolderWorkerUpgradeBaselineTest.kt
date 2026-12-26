package com.antivocale.app.work

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.antivocale.app.R
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.FolderScanPlanner
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.ScheduledFolderStore
import com.antivocale.app.data.ScopeProfileSource
import com.antivocale.app.data.WatchedFolder
import com.antivocale.app.data.local.SessionDao
import com.antivocale.app.service.InferenceEnqueue
import com.antivocale.app.transcription.BackendRegistry
import com.antivocale.app.transcription.ResolvedProfile
import com.antivocale.app.transcription.ScopeKind
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.util.SharedAudioHandler
import com.antivocale.app.util.TreeUris
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The first recursive scans of a folder watched before subfolders were
 * scanned: what counts as its old backlog (never transcribed) and what is a
 * new clip (transcribed exactly once). Whole-worker runs, because the cutoff
 * is read and persisted by the worker, not by the planner.
 */
@RunWith(RobolectricTestRunner::class)
class ScheduledFolderWorkerUpgradeBaselineTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val tree = "content://example/tree/recordings"
    private val updatedAt = System.currentTimeMillis() - 3_600_000L
    private val settings = FakePreferencesManager()
    private val store = ScheduledFolderStore(settings)
    private val enqueued = mutableListOf<String>()

    private val old = FolderScanPlanner.Child("Calls/old.m4a", 100L, updatedAt - 60_000L)
    private val fresh = FolderScanPlanner.Child("Calls/fresh.m4a", 101L, updatedAt + 60_000L)

    @Before
    fun setUp() {
        context.getSharedPreferences("automation_control", Context.MODE_PRIVATE)
            .edit().putBoolean("paused", false).commit()
        AutomationPause.initialize(context)
        appUpdatedAt(updatedAt)
        mockkObject(TreeUris, FolderListing, SharedAudioHandler, InferenceEnqueue, ScheduledFolderScheduler)
        every { TreeUris.holdsPersistableReadGrant(context, Uri.parse(tree)) } returns true
        every { ScheduledFolderScheduler.recheck(any(), any(), any(), any()) } just Runs
        every { SharedAudioHandler.copyToAppStorage(context, any(), preCopyGate = any()) } answers {
            val name = requireNotNull(secondArg<Uri>().lastPathSegment)
            enqueued += name
            SharedAudioHandler.CopyResult.Success("/synthetic/${enqueued.size}.m4a")
        }
        every { SharedAudioHandler.cleanupOldFiles(any(), exemptPaths = any()) } returns Unit
        every { InferenceEnqueue.start(context, any()) } returns InferenceEnqueue.Outcome.Started
    }

    @After
    fun tearDown() {
        unmockkObject(TreeUris, FolderListing, SharedAudioHandler, InferenceEnqueue, ScheduledFolderScheduler)
    }

    @Test
    fun `a clip saved after the update but before the first scan is transcribed once, older backlog never`() =
        runBlocking {
            watchLegacyFolder()
            listed(old, fresh)
            repeat(3) { scan() }

            assertEquals(listOf(fresh.name), enqueued)
            val folder = checkNotNull(store.byUri(tree))
            assertTrue(folder.recursiveBaselined)
            assertNull(folder.recursiveBaselineCutoff)
        }

    @Test
    fun `a failed first scan and a second app update do not move the cutoff over a new clip`() = runBlocking {
        watchLegacyFolder()
        every { FolderListing.listWithStatus(context, Uri.parse(tree)) } returns null
        scan()
        assertFalse(checkNotNull(store.byUri(tree)).recursiveBaselined)

        appUpdatedAt(fresh.lastModified + 60_000L)
        listed(old, fresh)
        repeat(3) { scan() }

        assertEquals(listOf(fresh.name), enqueued)
    }

    @Test
    fun `a subfolder clip with an unknown modification time is transcribed once`() = runBlocking {
        val undated = FolderScanPlanner.Child("Calls/undated.m4a", 102L, 0L)
        watchLegacyFolder()
        listed(old, undated)
        repeat(3) { scan() }

        assertEquals(listOf(undated.name), enqueued)
        assertNull(postedText())
    }

    @Test
    fun `more undated files than one batch stay backlog and the user is told, a dated new clip still runs`() =
        runBlocking {
            val undated = (0..FolderScanPlanner.DEFAULT_BATCH_CAP).map {
                FolderScanPlanner.Child("Calls/undated-$it.m4a", 200L + it, 0L)
            }
            watchLegacyFolder()
            listed(old, fresh, *undated.toTypedArray())
            repeat(3) { scan() }

            assertEquals(listOf(fresh.name), enqueued)
            assertEquals(
                context.getString(R.string.folder_watch_existing_description, "Recordings"),
                postedText(),
            )
        }

    @Test
    fun `a folder holding only old backlog transcribes nothing and stays quiet`() = runBlocking {
        watchLegacyFolder()
        listed(old)
        repeat(3) { scan() }

        assertTrue(enqueued.isEmpty())
        assertNull(postedText())
    }

    @Test
    fun `a capped walk keeps the update time as the cutoff for files it reaches later`() = runBlocking {
        val revealed = FolderScanPlanner.Child("Deep/revealed.m4a", 103L, updatedAt - 1_000L)
        watchLegacyFolder()
        listed(old, truncated = true)
        scan()
        val folder = checkNotNull(store.byUri(tree))
        assertFalse(folder.recursiveBaselined)
        assertEquals(updatedAt, folder.recursiveBaselineCutoff)

        listed(old, fresh, revealed, truncated = true)
        repeat(3) { scan() }
        assertEquals(listOf(fresh.name), enqueued)
        assertEquals(updatedAt, checkNotNull(store.byUri(tree)).recursiveBaselineCutoff)
    }

    @Test
    fun `a capped add holds undated files revealed one per scan and still runs dated saves`() = runBlocking {
        store.add(WatchedFolder(tree, "Recordings", recursiveBaselined = false, recursiveBaselineCutoff = updatedAt))
        val first = old.copy(lastModified = 0L)
        val second = first.copy(name = "Deep/second.m4a")
        listed(first, fresh, truncated = true)
        scan()
        listed(first, second, fresh)
        repeat(2) { scan() }

        assertEquals(listOf(fresh.name), enqueued)
        assertEquals(context.getString(R.string.folder_watch_existing_description, "Recordings"), postedText())
    }

    @Test
    fun `losing the grant during an empty walk leaves the upgrade pending`() = runBlocking {
        watchLegacyFolder()
        var held = true
        every { TreeUris.holdsPersistableReadGrant(context, Uri.parse(tree)) } answers { held }
        every { FolderListing.listWithStatus(context, Uri.parse(tree)) } answers {
            held = false
            FolderListing.Listing(emptyList(), false)
        }
        scan()
        assertFalse(checkNotNull(store.byUri(tree)).recursiveBaselined)
        held = true
        listed(old, fresh)
        repeat(2) { scan() }
        assertEquals(listOf(fresh.name), enqueued)
    }

    private fun archive() = (0..FolderScanPlanner.DEFAULT_BATCH_CAP).map {
        old.copy(name = "Calls/$it.m4a", lastModified = 0L)
    }.toTypedArray()

    @Test
    fun `the undated notice is posted before the first snapshot write`() = runBlocking {
        watchLegacyFolder()
        store.setMissingUpgradeCutoffs(updatedAt)
        listed(*archive())
        val writes = mutableListOf<String?>()
        val observingStore = ScheduledFolderStore(object : PreferencesManager by settings {
            override suspend fun saveScheduledFoldersJson(json: String?) {
                writes += postedText()
                settings.saveScheduledFoldersJson(json)
            }
        })
        scan(store = observingStore)
        assertEquals(context.getString(R.string.folder_watch_existing_description, "Recordings"), writes.first())
    }

    @Test
    fun `two trees keep separate undated notices even with the same display name`() = runBlocking {
        val other = "content://example/tree/other"
        watchLegacyFolder()
        store.add(WatchedFolder(other, "Recordings", recursiveBaselined = false))
        every { TreeUris.holdsPersistableReadGrant(context, Uri.parse(other)) } returns true
        listed(*archive())
        listed(*archive(), tree = other)
        scan()
        scan(tree = other)
        assertEquals(2, shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.size)
    }

    private suspend fun watchLegacyFolder() {
        store.add(WatchedFolder(tree, "Recordings", recursiveBaselined = false))
    }

    private fun appUpdatedAt(time: Long) {
        shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName).lastUpdateTime = time
    }

    private fun listed(vararg children: FolderScanPlanner.Child, truncated: Boolean = false, tree: String = this.tree) {
        every { FolderListing.listWithStatus(context, Uri.parse(tree)) } returns
            FolderListing.Listing(children.map { it to Uri.parse("$tree/${Uri.encode(it.name)}") }, truncated)
    }

    private suspend fun scan(tree: String = this.tree, store: ScheduledFolderStore = this.store) {
        val params = mockk<WorkerParameters>(relaxed = true)
        every { params.inputData } returns workDataOf(ScheduledFolderWorker.KEY_TREE_URI to tree)
        val manager = mockk<TranscriptionBackendManager>()
        every { manager.gateInputsFor(any(), any()) } returns null
        val registry = mockk<BackendRegistry>()
        every { registry.byBackendId(any()) } returns null
        val profiles = mockk<ScopeProfileSource>()
        coEvery { profiles.resolve(any()) } returns ResolvedProfile(null, null, ScopeKind.GLOBAL)
        val sessions = mockk<SessionDao>()
        coEvery { sessions.getLiveSourcePaths() } returns emptyList()
        ScheduledFolderWorker(context, params, store, profiles, sessions, manager, registry, settings).doWork()
    }

    private fun postedText(): String? =
        shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications
            .singleOrNull()?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
}
