package com.antivocale.app.receiver

import android.app.Notification
import android.content.Context
import android.service.notification.StatusBarNotification
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.work.AutomationPause
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VoiceNoteIdentityListenerTest {
    @Test
    fun `pause prevents reading notification contents and resume accepts the next message`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("automation_control", Context.MODE_PRIVATE)
        val listener = VoiceNoteIdentityListener().apply {
            cache = VoiceNoteIdentityCache()
            preferencesManager = FakePreferencesManager().apply { _voiceNoteIdentityEnabled.value = true }
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        }
        val post = mockk<StatusBarNotification>()
        val note = Notification().apply {
            extras.putCharSequence(Notification.EXTRA_TITLE, "Test sender")
            extras.putCharSequence(Notification.EXTRA_TEXT, "🎤 Voice message (0:04)")
        }
        every { post.notification } returns note
        every { post.packageName } returns "com.whatsapp"
        every { post.postTime } returns System.currentTimeMillis()
        try {
            prefs.edit().putBoolean("paused", true).commit()
            AutomationPause.initialize(context)
            listener.onListenerConnected()
            assertFalse(listener.cache.accepting)
            assertNull(listener.cache.listenerConnectedAtMs)
            listener.onNotificationPosted(post)
            verify(exactly = 0) { post.notification }
            assertTrue(listener.cache.forPackage("com.whatsapp").isEmpty())

            val resumeAt = System.currentTimeMillis()
            prefs.edit().remove("paused").commit()
            AutomationPause.initialize(context)
            assertTrue(listener.cache.listenerConnectedAtMs!! >= resumeAt)
            listener.onNotificationPosted(post)
            assertEquals("Test sender", listener.cache.forPackage("com.whatsapp").single().sender)
        } finally {
            listener.onListenerDisconnected()
            assertNull(listener.cache.listenerConnectedAtMs)
            listener.scope.cancel()
            prefs.edit().remove("paused").commit()
            AutomationPause.initialize(context)
        }
    }
}
