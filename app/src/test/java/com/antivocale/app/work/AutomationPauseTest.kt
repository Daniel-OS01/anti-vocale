package com.antivocale.app.work

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.transcription.BackendRegistry
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.data.FileSnapshot
import com.antivocale.app.data.FolderScanPlanner
import com.antivocale.app.data.ScheduledFolderStore
import com.antivocale.app.data.ScopeProfileSource
import com.antivocale.app.data.WatchedFolder
import com.antivocale.app.data.local.SessionDao
import com.antivocale.app.service.InferenceEnqueue
import com.antivocale.app.transcription.ResolvedProfile
import com.antivocale.app.transcription.ScopeKind
import com.antivocale.app.util.SharedAudioHandler
import com.antivocale.app.util.TreeUris
import com.google.common.util.concurrent.ListenableFuture
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AutomationPauseTest {
    @Test
    fun `pause during second copy saves first handoff and manual scan finishes only the second`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("automation_control", Context.MODE_PRIVATE)
        val tree = "content://example/tree/recordings"
        val children = listOf("a.m4a", "b.m4a").map { FolderScanPlanner.Child(it, 100L, 1L) }
        val settings = FakePreferencesManager()
        val store = ScheduledFolderStore(settings)
        val manager = mockk<TranscriptionBackendManager>()
        every { manager.gateInputsFor(any(), any()) } returns null
        val registry = mockk<BackendRegistry>()
        every { registry.byBackendId(any()) } returns null
        store.add(WatchedFolder(tree, "Recordings", snapshot = children.map { FileSnapshot(it.name, it.size, null) }))
        val profiles = mockk<ScopeProfileSource>()
        coEvery { profiles.resolve(any()) } returns ResolvedProfile(null, null, ScopeKind.GLOBAL)
        val sessions = mockk<SessionDao>()
        coEvery { sessions.getLiveSourcePaths() } returns emptyList()
        suspend fun scan(manual: Boolean) {
            val params = mockk<WorkerParameters>(relaxed = true)
            every { params.inputData } returns workDataOf(
                ScheduledFolderWorker.KEY_TREE_URI to tree,
                ScheduledFolderWorker.KEY_SCAN_NOW to manual,
            )
            ScheduledFolderWorker(
                context, params, store, profiles, sessions, manager, registry, settings,
            ).doWork()
        }

        mockkObject(TreeUris, FolderListing, SharedAudioHandler, InferenceEnqueue)
        try {
            prefs.edit().putBoolean("paused", false).commit()
            AutomationPause.initialize(context)
            every { TreeUris.holdsPersistableReadGrant(context, Uri.parse(tree)) } returns true
            every { FolderListing.listWithStatus(context, Uri.parse(tree)) } returns
                FolderListing.Listing(children.map { it to Uri.parse("$tree/${it.name}") }, truncated = false)
            val copies = mutableListOf<String>()
            every { SharedAudioHandler.copyToAppStorage(context, any(), preCopyGate = any()) } answers {
                val name = requireNotNull(secondArg<Uri>().lastPathSegment)
                copies += name
                if (copies.size == 2) {
                    prefs.edit().putBoolean("paused", true).commit()
                    AutomationPause.initialize(context)
                }
                SharedAudioHandler.CopyResult.Success("/synthetic/$name")
            }
            every { SharedAudioHandler.cleanupOldFiles(context) } returns Unit
            every { InferenceEnqueue.start(context, any()) } returns InferenceEnqueue.Outcome.Started

            scan(manual = false)
            assertEquals(listOf("a.m4a", "b.m4a"), copies)
            verify(exactly = 1) { InferenceEnqueue.start(context, any()) }
            val saved = requireNotNull(store.byUri(tree)).snapshot
            assertTrue(saved.single { it.name == "a.m4a" }.enqueuedAt != null)
            assertEquals(listOf(children.last()), FolderScanPlanner.plan(children, saved, System.currentTimeMillis()).toEnqueue)

            assertTrue(AutomationPause.paused.value)
            scan(manual = true)
            assertEquals(listOf("a.m4a", "b.m4a", "b.m4a"), copies)
            verify(exactly = 2) { InferenceEnqueue.start(context, any()) }
            assertEquals(2, requireNotNull(store.byUri(tree)).snapshot.count { it.enqueuedAt != null })
        } finally {
            unmockkObject(TreeUris, FolderListing, SharedAudioHandler, InferenceEnqueue)
            prefs.edit().remove("paused").commit()
            AutomationPause.initialize(context)
        }
    }

    @Test
    fun `pause after one handoff leaves the rest eligible even when backend ordering changed`() {
        val children = listOf("a.m4a", "b.m4a", "old.m4a").map {
            FolderScanPlanner.Child(it, 100L, 1L)
        }
        val previous = children.map { FileSnapshot(it.name, it.size, if (it.name == "old.m4a") 1L else null) }
        val plan = FolderScanPlanner.plan(children, previous, now = 2L)
        assertEquals(2, plan.toEnqueue.size)
        val checkpoint = ScheduledFolderWorker.initialCheckpoint(plan)
        val first = plan.toEnqueue.last()
        val index = checkpoint.indexOfFirst { it.name == first.name }
        checkpoint[index] = checkpoint[index].copy(enqueuedAt = 3L)
        // The loop stops before touching the other file. The next scan
        // must neither replay the successful handoff nor lose the tail.
        val resumed = FolderScanPlanner.plan(children, checkpoint, now = 4L)
        assertEquals(listOf(plan.toEnqueue.first()), resumed.toEnqueue)
    }

    @Test
    fun `paused automation permits manual scans and their bounded stability rechecks only`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("automation_control", Context.MODE_PRIVATE)
        val uri = "content://example/test"
        try {
            prefs.edit().putBoolean("paused", true).commit()
            AutomationPause.initialize(context)
            val manual = ScheduledFolderScheduler.scanNowRequest(uri)
            val followUp = ScheduledFolderScheduler.followUpRequest(uri, 1, 3, scanNow = true)
            for (request in listOf(manual, followUp)) {
                val flag = request.workSpec.input.getBoolean(ScheduledFolderWorker.KEY_SCAN_NOW, false)
                assertTrue(ScheduledFolderWorker.canScan(flag, stopped = false))
                assertFalse(ScheduledFolderWorker.canScan(flag, stopped = true))
            }
            assertFalse(ScheduledFolderWorker.canScan(scanNow = false, stopped = false))
            val manualNames = ScheduledFolderScheduler.uniqueNamesOf(uri) -
                ScheduledFolderScheduler.automaticNamesOf(uri).toSet()
            assertEquals(2, manualNames.size)
        } finally {
            prefs.edit().remove("paused").commit()
            AutomationPause.initialize(context)
        }
    }

    @Test
    fun `automatic schedules cancel while paused and enqueue again after resume`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("automation_control", Context.MODE_PRIVATE)
        val folder = WatchedFolder("content://example/test", "Test")
        val wm = mockk<WorkManager>(relaxed = true)
        val infos = mockk<ListenableFuture<List<WorkInfo>>>()
        every { infos.get() } returns emptyList()
        every { wm.getWorkInfosByTag(any()) } returns infos

        fun scheduleAll() {
            ScheduledFolderScheduler.enqueueFolder(context, folder)
            ScheduledFolderScheduler.armMediaTrigger(context)
            ScheduledFolderScheduler.triggeredScan(context, folder.treeUri)
            ScheduledFolderScheduler.recheck(context, folder.treeUri, 0)
            ScheduledFolderScheduler.sync(context, listOf(folder))
        }

        mockkObject(WorkManager.Companion)
        try {
            every { WorkManager.getInstance(context) } returns wm
            prefs.edit().putBoolean("paused", true).commit()
            AutomationPause.initialize(context)
            scheduleAll()
            verify(exactly = 0) { wm.enqueueUniquePeriodicWork(any(), any(), any()) }
            verify(exactly = 0) { wm.enqueueUniqueWork(any(), any(), any<OneTimeWorkRequest>()) }
            for (name in ScheduledFolderScheduler.automaticNamesOf(folder.treeUri)) {
                verify { wm.cancelUniqueWork(name) }
            }

            prefs.edit().putBoolean("paused", false).commit()
            AutomationPause.initialize(context)
            scheduleAll()
            // Both folder entry points also arm the media trigger.
            verify(exactly = 2) { wm.enqueueUniquePeriodicWork(any(), any(), any()) }
            verify(exactly = 5) { wm.enqueueUniqueWork(any(), any(), any<OneTimeWorkRequest>()) }
        } finally {
            unmockkObject(WorkManager.Companion)
            prefs.edit().remove("paused").commit()
            AutomationPause.initialize(context)
        }
    }
}
