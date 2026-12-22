package com.aplusconnect.companion.data

import org.json.JSONArray

/** The clipboard history rules, apart from storage, so they can be unit tested. */
object ClipHistoryRules {
    const val MAX = 50

    /** Three lines on any phone; laying out more than that is wasted work. */
    const val PREVIEW_CHARS = 300

    /** Newest first. Null when nothing changes: the newest clip already has this text. */
    fun add(list: List<ClipHistoryEntry>, entry: ClipHistoryEntry): List<ClipHistoryEntry>? =
        if (list.firstOrNull()?.text == entry.text) null else (listOf(entry) + list).take(MAX)

    fun encode(list: List<ClipHistoryEntry>): String {
        val array = JSONArray()
        for (item in list) array.put(item.toJson())
        return array.toString()
    }

    fun decode(raw: String?): List<ClipHistoryEntry> {
        if (raw == null) return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).map { ClipHistoryEntry.fromJson(array.getJSONObject(it)) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** The start of [text] for display only; copying always uses the whole clip. */
    fun preview(text: String, max: Int = PREVIEW_CHARS): String {
        if (text.length <= max) return text
        // Half an emoji would be drawn as a broken character.
        val end = if (max > 0 && text[max - 1].isHighSurrogate()) max - 1 else max
        return text.substring(0, end) + "…"
    }

    /**
     * One list key per entry, in order. Compose crashes on a duplicate key, so
     * a repeated or missing id gets a number. Numbers count from the oldest
     * entry, so a new clip on top does not change the keys below it.
     */
    fun keys(list: List<ClipHistoryEntry>): List<String> {
        val used = HashSet<String>()
        val keys = ArrayList<String>(list.size)
        for (entry in list.asReversed()) {
            var key = "clip:${entry.id}"
            var n = 2
            while (!used.add(key)) key = "clip:${entry.id}#${n++}"
            keys.add(key)
        }
        return keys.asReversed()
    }
}

/** The history as it was at [version], see [CompanionSettings.historyVersion]. */
data class ClipHistorySnapshot(val version: Int, val entries: List<ClipHistoryEntry>) {

    /** [loaded] if it is newer than this, so a slow load cannot undo a later change. */
    fun orNewer(loaded: ClipHistorySnapshot): ClipHistorySnapshot =
        if (loaded.version > version) loaded else this

    companion object {
        /** Older than anything that can be loaded. */
        val NotLoaded = ClipHistorySnapshot(-1, emptyList())
    }
}
