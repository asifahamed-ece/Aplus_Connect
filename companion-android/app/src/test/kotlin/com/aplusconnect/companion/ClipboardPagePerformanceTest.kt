package com.aplusconnect.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The clipboard page must stay smooth with a full history of long clips.
 *
 * It used to compose every row at once and re-parse the whole history on the
 * UI thread twice a second. A source-text guard, like NoMainThreadSendTest:
 * composition cannot run here, because this project has no Robolectric.
 */
class ClipboardPagePerformanceTest {

    private fun source(name: String): String {
        val path = "src/main/kotlin/com/aplusconnect/companion/$name"
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val candidate = File(dir, path)
            if (candidate.exists()) return candidate.readText()
            dir = dir.parentFile
        }
        throw AssertionError("could not find $name from ${File("").absolutePath}")
    }

    @Test
    fun `the clipboard page only composes the rows on screen`() {
        val screen = source("ui/ClipboardScreen.kt")
        assertTrue("the history must be a LazyColumn", screen.contains("LazyColumn("))
        assertFalse("verticalScroll composes every row at once", screen.contains("verticalScroll("))
    }

    @Test
    fun `the activity only parses the history off the UI thread`() {
        val reads = source("MainActivity.kt").lines()
            .filter { it.contains(".getHistory()") || it.contains(".historySnapshot()") }
        assertEquals("expected exactly one place that reads the history: $reads", 1, reads.size)
        assertTrue("history is parsed on the UI thread: $reads", reads.single().contains("withContext(Dispatchers.Default)"))
    }
}
