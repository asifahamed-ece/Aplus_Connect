package com.aplusconnect.companion

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Without this declaration Android 11 and later hide the names of other apps. */
class AppNamesVisibleTest {

    @Test
    fun `the manifest asks to see the apps that can be launched`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val queries = manifest.substringAfter("<queries>", "").substringBefore("</queries>")
        assertTrue(queries.contains("android.intent.category.LAUNCHER"))
    }
}
