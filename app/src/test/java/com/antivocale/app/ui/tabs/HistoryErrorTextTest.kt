package com.antivocale.app.ui.tabs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HistoryErrorTextTest {
    @Test
    fun `duration message retains the actual limit instead of assuming eleven minutes`() {
        for (limit in listOf(11, 28, 120)) {
            assertEquals(limit, historyDurationLimit("Audio exceeds $limit minute limit on this path"))
        }
    }

    @Test
    fun `unrelated or malformed messages are not diagnosed as duration failures`() {
        assertNull(historyDurationLimit(null))
        assertNull(historyDurationLimit("No transcription produced"))
        assertNull(historyDurationLimit("Audio exceeds 0 minute limit on this path"))
        assertNull(historyDurationLimit("Audio exceeds 99999999999999 minute limit on this path"))
        assertNull(historyDurationLimit("Audio exceeds 11 minute limit on this path (unrelated detail)"))
    }
}
