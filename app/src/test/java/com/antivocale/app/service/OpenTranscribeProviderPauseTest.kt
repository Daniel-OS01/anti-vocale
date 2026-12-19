package com.antivocale.app.service

import android.content.Context
import android.os.ParcelFileDescriptor
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.transcription.TranscriptionOrchestrator
import com.antivocale.app.work.AutomationPause
import io.mockk.Called
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.opentranscribe.api.ErrorType
import org.opentranscribe.api.ITranscriptionCallback
import org.opentranscribe.api.ITranscriptionService
import org.opentranscribe.api.TranscriptionRequest
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class OpenTranscribeProviderPauseTest {
    @Test
    fun `pause blocks new and already bound clients and resume preserves consent`() {
        val controller = Robolectric.buildService(OpenTranscribeProviderService::class.java).create()
        val service = controller.get()
        val control = service.getSharedPreferences("automation_control", Context.MODE_PRIVATE)
        val orchestrator = mockk<TranscriptionOrchestrator>()
        service.orchestrator = orchestrator
        service.preferencesManager = FakePreferencesManager().apply { _openTranscribeEnabled.value = true }

        fun pause(value: Boolean) {
            control.edit().putBoolean("paused", value).commit()
            AutomationPause.initialize(service)
        }

        try {
            pause(false)
            val client = requireNotNull(ITranscriptionService.Stub.asInterface(service.onBind(null)))
            pause(true)
            assertNull(service.onBind(null))

            // Binding can outlive the switch. A valid request must fail before a job is created.
            val audio = mockk<ParcelFileDescriptor>(relaxed = true)
            val callback = mockk<ITranscriptionCallback>(relaxed = true)
            assertNull(client.transcribe(audio, TranscriptionRequest(), callback))
            verify(exactly = 1) { callback.onTranscriptionError(match { it.type == ErrorType.UNEXPECTED }) }
            verify(exactly = 1) { audio.close() }
            verify { orchestrator wasNot Called }

            pause(false)
            assertNotNull(service.onBind(null))
        } finally {
            control.edit().remove("paused").commit()
            AutomationPause.initialize(service)
            controller.destroy()
        }
    }
}
