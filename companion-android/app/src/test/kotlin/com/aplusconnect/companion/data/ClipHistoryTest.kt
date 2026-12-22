package com.aplusconnect.companion.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class ClipHistoryTest {

    private fun clip(id: String, text: String = "text-$id", ts: Long = 1L) =
        ClipHistoryEntry(id, text, "pc_to_phone", ts)

    /* ---------- preview ---------- */

    @Test fun shortTextIsShownWhole() {
        assertEquals("", ClipHistoryRules.preview(""))
        val exact = "a".repeat(ClipHistoryRules.PREVIEW_CHARS)
        assertEquals(exact, ClipHistoryRules.preview(exact))
    }

    @Test fun longTextIsCut() {
        assertEquals("a".repeat(300) + "…", ClipHistoryRules.preview("a".repeat(1_000_000)))
    }

    @Test fun previewNeverSplitsAnEmoji() {
        // The emoji's two halves sit on either side of the cut.
        assertEquals("aaa…", ClipHistoryRules.preview("aaa😀bbb", max = 4))
        // It fits exactly, so it stays.
        assertEquals("aaa😀…", ClipHistoryRules.preview("aaa😀bbb", max = 5))
    }

    /* ---------- keys ---------- */

    @Test fun keysAreUniqueForIdenticalClips() {
        val list = listOf(clip("", "same"), clip("a", "same"), clip("a", "same"), clip("a#2", "same"), clip("", "same"))
        assertEquals(list.size, ClipHistoryRules.keys(list).toSet().size)
    }

    @Test fun aNewClipDoesNotChangeTheKeysBelowIt() {
        val old = listOf(clip("a"), clip("b"), clip("a"), clip(""))
        val new = listOf(clip("a")) + old
        assertEquals(ClipHistoryRules.keys(old), ClipHistoryRules.keys(new).drop(1))
    }

    /* ---------- load ordering ---------- */

    @Test fun aSlowOldLoadNeverReplacesANewerOne() {
        val old = ClipHistorySnapshot(4, listOf(clip("old")))
        val cleared = ClipHistorySnapshot(5, emptyList())
        assertEquals(cleared, cleared.orNewer(old))
        assertEquals(cleared, old.orNewer(cleared))
    }

    @Test fun theFirstLoadIsAlwaysShown() {
        val first = ClipHistorySnapshot(0, listOf(clip("a")))
        assertEquals(first, ClipHistorySnapshot.NotLoaded.orNewer(first))
    }

    /* ---------- rules and format ---------- */

    @Test fun keepsTheNewestFiftyAndSkipsARepeat() {
        var list = emptyList<ClipHistoryEntry>()
        for (i in 0 until 60) list = ClipHistoryRules.add(list, clip("$i"))!!
        assertEquals(50, list.size)
        assertEquals("59", list.first().id)
        assertNull(ClipHistoryRules.add(list, clip("other", "text-59")))
    }

    @Test fun readsHistoryWrittenByOlderVersions() {
        val raw = """[{"id":"x","text":"hi","dir":"phone_to_pc","ts":7}]"""
        val expected = listOf(ClipHistoryEntry("x", "hi", "phone_to_pc", 7))
        assertEquals(expected, ClipHistoryRules.decode(raw))
        assertEquals(expected, ClipHistoryRules.decode(ClipHistoryRules.encode(expected)))
        assertTrue(ClipHistoryRules.decode("not json").isEmpty())
        assertTrue(ClipHistoryRules.decode(null).isEmpty())
    }

    /* ---------- settings: the version and the stored data ---------- */

    /** SharedPreferences in memory, shared by name between contexts as on Android. */
    private class FakeContext(private val stored: MutableMap<String, String?>) : ContextWrapper(null) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            lateinit var editor: SharedPreferences.Editor
            editor = proxy { method, args ->
                when (method) {
                    "putString" -> { stored[args[0] as String] = args[1] as String?; editor }
                    "remove" -> { stored.remove(args[0] as String); editor }
                    "apply" -> null
                    else -> error("not faked: $method")
                }
            }
            return proxy { method, args ->
                when (method) {
                    "getString" -> stored[args[0] as String] ?: args[1]
                    "edit" -> editor
                    else -> error("not faked: $method")
                }
            }
        }

        private inline fun <reified T> proxy(crossinline call: (String, Array<Any?>) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
                call(method.name, args ?: emptyArray())
            } as T
    }

    private val context: Context = FakeContext(java.util.concurrent.ConcurrentHashMap())
    private val service = CompanionSettings(context)
    private val ui = CompanionSettings(context)

    @Test fun aClipAddedByTheServiceIsSeenByTheUi() {
        val before = ui.historySnapshot()
        service.addHistory(clip("a"))
        assertNotEquals(before.version, CompanionSettings.historyVersion)
        val after = before.orNewer(ui.historySnapshot())
        assertEquals(listOf(clip("a")), after.entries)
        assertEquals(CompanionSettings.historyVersion, after.version)
    }

    @Test fun clearingBumpsTheVersionAndBeatsALoadAlreadyRunning() {
        service.addHistory(clip("a"))
        val running = ui.historySnapshot()
        val cleared = ui.clearHistory()
        assertNotEquals(running.version, cleared.version)
        assertEquals(CompanionSettings.historyVersion, cleared.version)
        assertTrue(cleared.orNewer(running).entries.isEmpty())
        assertTrue(service.historySnapshot().entries.isEmpty())
    }

    @Test fun aRepeatedClipDoesNotCauseAReload() {
        service.addHistory(clip("a", "same"))
        val version = CompanionSettings.historyVersion
        service.addHistory(clip("b", "same"))
        assertEquals(version, CompanionSettings.historyVersion)
        assertFalse(ui.historySnapshot().entries.any { it.id == "b" })
    }

    @Test fun twoInstancesDoNotLoseEachOthersClips() {
        val start = CountDownLatch(1)
        val writers = listOf(service, ui).mapIndexed { w, settings ->
            thread {
                start.await()
                for (i in 0 until 25) settings.addHistory(clip("$w-$i"))
            }
        }
        start.countDown()
        writers.forEach { it.join() }
        assertEquals(50, ui.historySnapshot().entries.map { it.id }.toSet().size)
    }
}
