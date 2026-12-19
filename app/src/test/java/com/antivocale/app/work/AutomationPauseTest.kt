package com.antivocale.app.work

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AutomationPauseTest {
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
