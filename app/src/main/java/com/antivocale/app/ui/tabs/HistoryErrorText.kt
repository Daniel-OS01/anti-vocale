package com.antivocale.app.ui.tabs

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.antivocale.app.R

// Legacy rows store exception messages without a machine-readable error code.
// Only translate exact known forms. A blank decode alone does not prove silence.
private val durationLimit = Regex("""Audio exceeds ([0-9]+) minute limit on this path""")

internal fun historyDurationLimit(message: String?): Int? =
    message?.removePrefix("Pipeline failed: ")?.let { durationLimit.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }
        ?.takeIf { it > 0 }

internal fun historyHasNoText(message: String?): Boolean =
    message?.removePrefix("Pipeline failed: ") == "No transcription produced"

@Composable
internal fun historyErrorText(message: String?): String {
    val minutes = historyDurationLimit(message)
    return when {
        minutes != null -> stringResource(R.string.history_duration_limit, minutes)
        historyHasNoText(message) -> stringResource(R.string.history_no_text)
        message.isNullOrBlank() -> stringResource(R.string.logs_unknown_error)
        else -> message
    }
}
