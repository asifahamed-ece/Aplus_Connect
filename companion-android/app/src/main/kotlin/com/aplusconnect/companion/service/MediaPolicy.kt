package com.aplusconnect.companion.service

import android.media.session.PlaybackState

/**
 * Which players the computer is shown, and for how long.
 *
 * Pure, so the rules are testable without a phone.
 */
internal object MediaPolicy {

    /** How a computer wants the phone's players. */
    enum class Mode {
        /** It has not said yet, and may still do so. */
        Waiting,

        /** An older computer has one player, so the phone picks one app. */
        Single,

        /** Every app, each under its own package. */
        PerApp,
    }

    /**
     * @param askedPerApp what the computer's request said, or null before it came
     * @param sinceConnectMs how long the connection has been up, or null while there is none
     */
    fun mode(askedPerApp: Boolean?, sinceConnectMs: Long?): Mode = when {
        askedPerApp == true -> Mode.PerApp
        askedPerApp == false -> Mode.Single
        // Starting with one player and switching a moment later would flash a
        // player on the computer at every connection.
        sinceConnectMs == null || sinceConnectMs < WAIT_FOR_REQUEST_MS -> Mode.Waiting
        else -> Mode.Single
    }

    /**
     * Whether a session is in use. Buffering and skipping count: a player must
     * not vanish from the computer because the network is slow.
     */
    fun isLive(state: Int?): Boolean = when (state) {
        null, PlaybackState.STATE_NONE, PlaybackState.STATE_STOPPED, PlaybackState.STATE_ERROR -> false
        else -> true
    }

    /**
     * The sessions to follow, by position: one for each app. An app with
     * several gets the one that is playing, or else the first in use.
     */
    fun pickPerApp(sessions: List<Pair<String, Int?>>): List<Int> =
        sessions.indices
            .filter { isLive(sessions[it].second) }
            .groupBy { sessions[it].first }
            .map { (_, own) ->
                own.firstOrNull { sessions[it].second == PlaybackState.STATE_PLAYING } ?: own.first()
            }

    const val WAIT_FOR_REQUEST_MS = 1_500L
}

/**
 * How long something has been gone.
 *
 * The grace period is what stops a track change, or a pause followed at once by
 * another app, from making a player flicker away and back.
 */
internal class QuietSpell(private val graceMs: Long) {
    private var since: Long? = null

    /** True once [present] has been false for the whole grace period. */
    fun isOver(present: Boolean, now: Long): Boolean {
        if (present) {
            since = null
            return false
        }
        val start = since ?: now.also { since = it }
        return now - start >= graceMs
    }
}
