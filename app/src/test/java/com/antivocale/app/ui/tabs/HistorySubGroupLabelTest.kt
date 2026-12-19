package com.antivocale.app.ui.tabs

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.antivocale.app.ui.viewmodel.LogEntry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "ru")
class HistorySubGroupLabelTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `only the unidentified subgroup is localized even if a sender matches the English fallback`() {
        val unnamed = LogEntry(
            taskId = "unnamed", type = LogEntry.Type.AUDIO, status = LogEntry.Status.SUCCESS,
            sourcePackageName = "com.whatsapp",
        )
        val named = unnamed.copy(taskId = "named", senderName = "Unidentified messages")
        val groups = groupLogsByConversation(listOf(unnamed, named), emptyList()).single().subGroups

        compose.setContent {
            Column {
                groups.forEach { Text(historySubGroupLabel(it)) }
            }
        }
        compose.onNodeWithText("Неопознанные сообщения").assertIsDisplayed()
        compose.onNodeWithText("Unidentified messages").assertIsDisplayed()
    }
}
