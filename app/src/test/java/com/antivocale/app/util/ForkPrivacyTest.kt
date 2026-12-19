package com.antivocale.app.util

import com.antivocale.app.testing.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ForkPrivacyTest {
    @Test
    fun `about links to the fork`() {
        assertEquals("https://github.com/Daniel-OS01/anti-vocale-plus", AppLinks.SOURCE_CODE_URL)
    }

    @Test
    fun `upstream merges do not restore reporting routes`() {
        val forbidden = listOf(
            "mailto:", "Intent.EXTRA_EMAIL", "FeedbackHelper", "reportTranscription(",
            "@risorseartificiali.com", "github.com/RisorseArtificiali/anti-vocale/issues/",
        )
        val root = RepoFiles.resolve("src/main/java")
        root.walkTopDown().filter { it.extension == "kt" || it.extension == "java" }.forEach { file ->
            val source = file.readText()
            for (marker in forbidden) {
                assertFalse("Review reporting route in ${file.name}: $marker", source.contains(marker, ignoreCase = true))
            }
        }
        assertFalse(RepoFiles.readText("src/main/AndroidManifest.xml").contains("mailto", ignoreCase = true))
    }
}
