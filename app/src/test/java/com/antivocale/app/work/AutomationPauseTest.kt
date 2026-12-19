package com.antivocale.app.work

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.data.FileSnapshot
import com.antivocale.app.data.FolderScanPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AutomationPauseTest {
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
    fun `restored pause blocks automatic scheduling before WorkManager initializes`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("automation_control", Context.MODE_PRIVATE)
        try {
            prefs.edit().putBoolean("paused", true).commit()
            AutomationPause.initialize(context)
            assertTrue(AutomationPause.paused.value)
            ScheduledFolderScheduler.armMediaTrigger(context)
            ScheduledFolderScheduler.triggeredScan(context, "content://example/test")
            ScheduledFolderScheduler.recheck(context, "content://example/test", 1)
        } finally {
            prefs.edit().remove("paused").commit()
            AutomationPause.initialize(context)
        }
        assertFalse(AutomationPause.paused.value)
    }
}
