package com.aplusconnect.companion.service

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.util.Log
import com.aplusconnect.companion.protocol.FeaturePayloads
import org.json.JSONObject

/**
 * What the phone is playing, and the controls for it.
 *
 * Reading the active sessions needs notification access, because Android hands
 * the session list only to a NotificationListenerService component. Without
 * that grant `start()` does nothing and the feature stays absent; the rest of
 * the app is unaffected.
 *
 * Every app with a session in use is followed, and the computer shows each as a
 * player of its own. A command names its app; if that app is gone, the command
 * is dropped rather than given to another one.
 *
 * An older computer has a single player. For that one the phone picks one app,
 * and a command goes to the app that was picked: see [MediaPolicy.Mode].
 */
class MediaSessionBridge(
    private val context: Context,
    private val listener: ComponentName,
    private val send: (JSONObject) -> Boolean,
    /** Tells the computer that the app with this package is done. */
    private val sendOff: (pkg: String) -> Boolean,
) {
    data class MediaState(
        /** The player's identity on the computer: one player per package. */
        val pkg: String,
        val app: String,
        val title: String,
        val artist: String,
        val album: String,
        val playing: Boolean,
        val positionMs: Long,
        val durationMs: Long,
    )

    /**
     * Where publishing and the commands run.
     *
     * The session listener and the session callbacks are delivered on the
     * main thread, and a socket write there throws NetworkOnMainThreadException
     * and drops the connection - which is exactly what a seek from the
     * computer used to do. Everything that touches the socket goes through
     * this thread instead.
     */
    private val work = quietWorker("companion-media-work")

    private var manager: MediaSessionManager? = null

    /** One app's session, and what the computer has been told about it. */
    private inner class Player(val controller: MediaController) {
        val pkg: String = controller.packageName

        /** The track whose cover was already delivered; the cover goes once per track. */
        var lastCoverKey: String? = null

        /**
         * A track the phone has looked for a cover for and told the computer about.
         *
         * Only the *announcement* is once per track: the search itself is retried,
         * because a player often attaches its artwork a second or two after the
         * track starts.
         */
        var lastCoverMissKey: String? = null

        /** The track whose cover is in hand, waiting to be delivered. */
        var pendingCoverKey: String? = null

        /** When the last cover attempt was made, and for which track. */
        var lastCoverAttemptAt = 0L
        var lastCoverAttemptKey: String? = null

        /** Where we last told the session to seek, until the session agrees. */
        var seekTargetMs: Long? = null
        var seekTargetAt = 0L

        /** Whether the computer has a player for this app. */
        @Volatile
        var shown = false

        /** Whether the last look at the sessions still found this one in use. */
        @Volatile
        var listed = true

        /** Only the ticker touches it. */
        val quiet = QuietSpell(IDLE_GRACE_MS)

        /** Publish as soon as the session itself changes. */
        private val callback = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                publish(this@Player)
                // Who plays has changed, so the one to follow may have too.
                rescan()
            }

            override fun onMetadataChanged(metadata: MediaMetadata?) {
                // This may be the artwork arriving late. A paused app has no
                // tick to look again later, so the look must not wait.
                work.execute { lastCoverAttemptKey = null }
                publish(this@Player)
            }
        }

        fun watch() {
            try {
                controller.registerCallback(callback, android.os.Handler(android.os.Looper.getMainLooper()))
            } catch (e: Exception) {
                Log.w(TAG, "could not watch the session of $pkg: ${e.message}")
            }
        }

        fun unwatch() {
            try {
                controller.unregisterCallback(callback)
            } catch (e: Exception) {
                Log.w(TAG, "could not stop watching the session of $pkg: ${e.message}")
            }
        }

        val isPlaying: Boolean
            get() = controller.playbackState?.state == PlaybackState.STATE_PLAYING

        /** The computer has no cover from this player (any more). */
        fun forgetCover() {
            lastCoverKey = null
            pendingCoverKey = null
            lastCoverMissKey = null
            lastCoverAttemptKey = null
            lastCoverAttemptAt = 0L
        }
    }

    /** The followed apps by package. Replaced as a whole, under this object's lock. */
    @Volatile
    private var players: Map<String, Player> = emptyMap()

    /** The one an older computer is shown. */
    @Volatile
    private var chosen: Player? = null

    /** The package of the player last published, which the idle message names. */
    private var lastPublishedPkg: String = ""

    /** Nothing worth showing on an older computer, and whether we said so. */
    private val quiet = QuietSpell(IDLE_GRACE_MS)
    private var idlePublished = false
    @Volatile
    private var lastRescanAt = 0L

    /** When the computer connected, and what it asked for since. */
    @Volatile
    private var connectedAt: Long? = null
    @Volatile
    private var askedPerApp: Boolean? = null

    private val mode: MediaPolicy.Mode
        get() = MediaPolicy.mode(askedPerApp, connectedAt?.let { android.os.SystemClock.elapsedRealtime() - it })

    @Volatile
    private var running = false
    private var ticker: Thread? = null

    private val sessionsChanged =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers -> adopt(controllers) }

    /**
     * A new connection is being made, perhaps to another version of the computer.
     *
     * Before it is up, not after: what the last computer asked for must not
     * shape the first thing this one is sent.
     */
    fun onDialling() {
        connectedAt = null
        askedPerApp = null
    }

    /** A computer connected. It has no players yet, and has not said how many it can show. */
    fun onConnected() {
        connectedAt = android.os.SystemClock.elapsedRealtime()
        startOver()
    }

    /** The computer wants to know what plays, as one player or as one per app. */
    fun onRequested(perApp: Boolean) {
        askedPerApp = perApp
        startOver()
    }

    /** Publishes everything again, covers included: the computer's players are empty. */
    private fun startOver() {
        start()
        work.execute {
            players.values.forEach {
                it.forgetCover()
                it.shown = false
            }
        }
        publish()
    }

    fun start() {
        if (running) return
        val sessions = context.getSystemService(MediaSessionManager::class.java) ?: return

        try {
            sessions.addOnActiveSessionsChangedListener(sessionsChanged, listener)
            manager = sessions
            running = true
            adopt(sessions.getActiveSessions(listener))
        } catch (e: SecurityException) {
            // No notification access: this feature simply is not available.
            Log.i(TAG, "no notification access; playback control stays off")
            return
        } catch (e: Exception) {
            Log.w(TAG, "could not read the media sessions: ${e.message}")
            return
        }

        startTicker()
    }

    @Synchronized
    fun stop() {
        running = false
        work.shutdown()
        ticker?.interrupt()
        ticker = null
        players.values.forEach { it.unwatch() }
        players = emptyMap()
        chosen = null
        try {
            manager?.removeOnActiveSessionsChangedListener(sessionsChanged)
        } catch (e: Exception) {
            Log.w(TAG, "could not stop watching the media sessions: ${e.message}")
        }
        manager = null
    }

    /**
     * Looks at the active sessions again and follows the ones in use.
     *
     * The system only announces a *change to the set* of sessions. A player
     * that was already active and merely starts playing - which is exactly what
     * an in-app YouTube video does - changes its own state and nothing else, so
     * without this the phone would only notice at the next app restart.
     */
    private fun rescan() {
        val sessions = manager ?: return
        lastRescanAt = System.currentTimeMillis()
        val active = try {
            sessions.getActiveSessions(listener)
        } catch (e: Exception) {
            Log.w(TAG, "could not list the media sessions: ${e.message}")
            return
        }
        adopt(active)
    }

    /** Shares [stop]'s lock, so the ticker cannot follow a session after it. */
    @Synchronized
    private fun adopt(controllers: List<MediaController>?) {
        if (!running) return
        val sessions = controllers.orEmpty()
        val states = sessions.map { it.playbackState?.state }
        val inUse = MediaPolicy.pickPerApp(sessions.map { it.packageName }.zip(states)).map { sessions[it] }

        val before = players
        val next = LinkedHashMap<String, Player>()
        val added = mutableListOf<Player>()
        for (session in inUse) {
            val known = before[session.packageName]
            // The system hands out new controllers at every look; the token is
            // what says whether it is still the same session.
            if (known != null && known.controller.sessionToken == session.sessionToken) {
                known.listed = true
                next[known.pkg] = known
            } else {
                known?.unwatch()
                val player = Player(session)
                // The computer keeps the app's player; only the session is new.
                player.shown = known?.shown == true
                player.watch()
                next[player.pkg] = player
                added += player
            }
        }
        // An app that is gone keeps its place until the ticker has told the
        // computer, which it does after a moment's grace.
        for (player in before.values) {
            if (player.pkg in next) continue
            player.listed = false
            next[player.pkg] = player
        }
        players = next

        val pick = chooseIndex(states)?.let { next[sessions[it].packageName] }
        if (pick !== chosen) {
            chosen = pick
            // The older computer's one player shows another app's cover now.
            if (mode != MediaPolicy.Mode.PerApp && pick != null) work.execute { pick.forgetCover() }
        }

        if (mode == MediaPolicy.Mode.PerApp) added.forEach { publish(it) } else chosen?.let { publish(it) }
    }

    /** Stops following an app that is gone. */
    @Synchronized
    private fun drop(player: Player) {
        if (player.listed || players[player.pkg] !== player) return
        player.unwatch()
        players = players - player.pkg
    }

    /** The state right now, or null when nothing worth showing is playing. */
    private fun stateOf(player: Player): MediaState? {
        val c = player.controller
        val metadata = c.metadata ?: return null
        val playback = c.playbackState

        return toMediaState(
            pkg = player.pkg,
            app = label(player.pkg),
            title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(),
            artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty(),
            album = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty(),
            playing = playback?.state == PlaybackState.STATE_PLAYING,
            position = currentPositionMs(player, playback),
            duration = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION),
        )
    }

    /**
     * Where the track actually is.
     *
     * A session refreshes its position only now and then, so it is advanced by
     * the time since the session last published its state. And after a seek a
     * session can go on reporting a stale zero for a while, so the target we
     * seeked to is used until the session catches up with it.
     */
    private fun currentPositionMs(player: Player, playback: PlaybackState?): Long {
        if (playback == null) return 0
        val now = android.os.SystemClock.elapsedRealtime()
        val sessionPosition = playback.position

        var position = sessionPosition
        val updatedAt = playback.lastPositionUpdateTime
        if (playback.state == PlaybackState.STATE_PLAYING && updatedAt in 1..now) {
            position = sessionPosition + (now - updatedAt)
        }

        val target = player.seekTargetMs
        if (target != null) {
            val ours = target + (now - player.seekTargetAt)
            if (now - player.seekTargetAt < SEEK_WINDOW_MS && position < ours) {
                // The session has not caught up with the seek yet: a session
                // often reports a reset position for a moment after one, and
                // publishing that would send the shell's clock back to zero.
                position = ours
            } else {
                player.seekTargetMs = null
            }
        }
        return position
    }

    /** Sends every state the computer can show. */
    private fun publish() {
        when (mode) {
            MediaPolicy.Mode.PerApp -> players.values.forEach { publish(it) }
            else -> chosen?.let { publish(it) }
        }
    }

    /** Sends the state of one app, when there is one worth sending. */
    private fun publish(player: Player) {
        // Never on the caller's thread: the callers are the main thread.
        work.execute { publishNow(player) }
    }

    private fun publishNow(player: Player) {
        val perApp = when (mode) {
            MediaPolicy.Mode.Waiting -> return
            MediaPolicy.Mode.Single -> if (player !== chosen) return else false
            MediaPolicy.Mode.PerApp -> if (!player.listed || players[player.pkg] !== player) return else true
        }
        val state = stateOf(player) ?: return
        lastPublishedPkg = state.pkg
        val cover = encodeArt(player)
        val payload = FeaturePayloads.mediaState(
            pkg = state.pkg,
            app = state.app,
            title = state.title,
            artist = state.artist,
            album = state.album,
            playing = state.playing,
            positionMs = state.positionMs,
            durationMs = state.durationMs,
            art = (cover as? Cover.Ready)?.base64,
            artCleared = cover is Cover.None,
            perApp = perApp,
        )

        val sent = send(payload)
        if (sent) player.shown = true
        // Only a cover that actually reached the computer counts as delivered.
        // Marking it sent while the computer was still connecting would leave
        // that track without art for its whole length. A placeholder does not
        // count: real art must still be able to replace it.
        if (sent && cover is Cover.Ready && cover.real) {
            player.lastCoverKey = player.pendingCoverKey
            Log.i(TAG, "sent the cover for ${player.pendingCoverKey}")
        }
    }

    /**
     * Tells the computer that nothing is playing any more.
     *
     * The phone used to send only states that had something in them, so after
     * the user stopped a video the shell's media panel kept the last track,
     * its cover and its clock for ever.
     */
    private fun publishIdleNow() {
        val payload = FeaturePayloads.mediaState(
            pkg = lastPublishedPkg,
            app = "",
            title = "",
            artist = "",
            album = "",
            playing = false,
            positionMs = 0,
            durationMs = 0,
            idle = true,
        )
        if (send(payload)) {
            // Whatever plays next is a new panel, cover included.
            players.values.forEach { it.forgetCover() }
        }
    }

    /** Artwork ready to send, and whether it is the track's own. */
    private class Art(val base64: String, val real: Boolean)

    /**
     * The cover as base64 JPEG, or null when there is nothing new to send.
     *
     * Three cases, in this order:
     *  - the session has artwork: send it, once per track;
     *  - it has none yet: send the playing app's own icon as a placeholder, so
     *    the shell shows the player instead of an empty box. The placeholder is
     *    not marked as the track's cover, so real artwork still replaces it;
     *  - nothing new: send nothing.
     */
    private fun encodeArt(player: Player): Cover {
        val metadata = player.controller.metadata ?: return Cover.None
        val key = "${metadata.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()}|" +
            "${metadata.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()}|" +
            "${metadata.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()}"

        // Already delivered this track's cover, or looked for it too recently.
        // A miss used to be final for the whole track, which is why a player
        // that attaches its artwork late showed an empty square until the next
        // song. The search is now retried; the announcement is not.
        val now = System.currentTimeMillis()
        if (!CoverPolicy.shouldLook(
                key = key,
                deliveredKey = player.lastCoverKey,
                attemptKey = player.lastCoverAttemptKey,
                lastAttemptAt = player.lastCoverAttemptAt,
                now = now,
                retryMs = COVER_RETRY_MS,
            )
        ) {
            return Cover.Unchanged
        }
        player.lastCoverAttemptAt = now
        player.lastCoverAttemptKey = key

        val artwork = coverBitmap(metadata)
        if (artwork != null) {
            player.pendingCoverKey = key
            return encodeJpeg(artwork)?.let { Cover.Ready(it, real = true) } ?: Cover.Unchanged
        }

        val icon = appIcon(player.pkg)
        if (icon != null) {
            Log.i(TAG, "no cover for this track; using the app's icon")
            return encodeJpeg(icon)?.let { Cover.Ready(it, real = false) } ?: Cover.Unchanged
        }

        // Looked, and there is nothing - not even an icon. The computer is told
        // so once, which is what stops it from keeping the previous track's
        // cover; saying it again on every retry would be noise.
        if (!CoverPolicy.shouldAnnounceMiss(key, player.lastCoverMissKey)) return Cover.Unchanged
        player.lastCoverMissKey = key
        return Cover.None
    }

    /**
     * What to say about the cover this time.
     *
     * Three answers, not two: "here is new art", "this track has no art" and
     * "nothing has changed". Only the first two are worth saying, and the
     * middle one has to be said explicitly - otherwise the computer cannot
     * tell a track without a cover from a state that simply did not carry one,
     * and it blanks artwork that was already right.
     */
    private sealed interface Cover {
        data class Ready(val base64: String, val real: Boolean) : Cover
        object None : Cover
        object Unchanged : Cover
    }

    /** Scales a bitmap down to a frame-friendly JPEG, as base64. */
    private fun encodeJpeg(bitmap: android.graphics.Bitmap): String? = try {
        val largest = maxOf(bitmap.width, bitmap.height)
        val scaled = if (largest > COVER_MAX_PX) {
            val ratio = COVER_MAX_PX.toFloat() / largest
            android.graphics.Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * ratio).toInt().coerceAtLeast(1),
                (bitmap.height * ratio).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            bitmap
        }
        val out = java.io.ByteArrayOutputStream()
        scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, COVER_QUALITY, out)
        android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
    } catch (e: Exception) {
        Log.w(TAG, "could not encode the cover: ${e.message}")
        null
    }

    /**
     * The artwork of the session, however the player offers it.
     *
     * There is no single key every player uses: YouTube Music hands over a
     * content URI and no bitmap, some players fill ALBUM_ART, and others only
     * describe the item through a MediaDescription. All of them are tried
     * before giving up and falling back to the app's icon.
     */
    private fun coverBitmap(metadata: MediaMetadata): android.graphics.Bitmap? {
        val bitmapKeys = listOf(
            MediaMetadata.METADATA_KEY_ALBUM_ART,
            MediaMetadata.METADATA_KEY_ART,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON,
        )
        for (key in bitmapKeys) {
            metadata.getBitmap(key)?.let { return it }
        }

        val uriKeys = listOf(
            MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
            MediaMetadata.METADATA_KEY_ART_URI,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI,
        )
        for (key in uriKeys) {
            val uri = metadata.getString(key) ?: continue
            decodeUri(uri)?.let { return it }
        }

        // A session that describes its item as a MediaDescription may carry the
        // artwork only there.
        metadata.description?.let { description ->
            description.iconBitmap?.let { return it }
            description.iconUri?.let { uri -> decodeUri(uri.toString())?.let { return it } }
        }
        return null
    }

    private fun decodeUri(uri: String): android.graphics.Bitmap? = try {
        context.contentResolver.openInputStream(android.net.Uri.parse(uri))?.use { stream ->
            android.graphics.BitmapFactory.decodeStream(stream)
        }
    } catch (e: Exception) {
        Log.w(TAG, "could not read the cover from $uri: ${e.message}")
        null
    }

    /**
     * The playing app's icon, drawn into a bitmap.
     *
     * The last resort for artwork: a player with no cover at all still has an
     * icon, and the shell's panel looks broken with an empty square.
     */
    private fun appIcon(pkg: String): android.graphics.Bitmap? {
        if (pkg.isEmpty()) return null
        return try {
            val drawable = context.packageManager.getApplicationIcon(pkg)
            val width = drawable.intrinsicWidth.takeIf { it > 0 } ?: FALLBACK_ICON_PX
            val height = drawable.intrinsicHeight.takeIf { it > 0 } ?: FALLBACK_ICON_PX
            val bitmap = android.graphics.Bitmap.createBitmap(
                width,
                height,
                android.graphics.Bitmap.Config.ARGB_8888,
            )
            val canvas = android.graphics.Canvas(bitmap)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            bitmap
        } catch (e: Exception) {
            Log.w(TAG, "could not read the icon of $pkg: ${e.message}")
            null
        }
    }

    /**
     * Runs one command against the app [pkg], or, for an older computer that
     * names none, against the app it is shown. An unknown command, or an app
     * that has gone away, is ignored.
     */
    fun command(command: String, positionMs: Long?, pkg: String?) {
        // A transport control call is a binder call into the player, which can
        // take a while. Doing it on the reader thread would stop the phone
        // answering the computer's pings, and the computer would drop the link.
        work.execute { commandNow(command, positionMs, pkg) }
    }

    private fun commandNow(command: String, positionMs: Long?, pkg: String?) {
        val player = (if (pkg.isNullOrEmpty()) chosen else players[pkg]) ?: return
        val controls = try {
            player.controller.transportControls
        } catch (e: Exception) {
            Log.w(TAG, "could not reach the session: ${e.message}")
            return
        } ?: return
        try {
            when (command) {
                "play" -> controls.play()
                "pause" -> controls.pause()
                "toggle" -> if (player.isPlaying) {
                    controls.pause()
                } else {
                    controls.play()
                }
                "next" -> controls.skipToNext()
                "previous" -> controls.skipToPrevious()
                "stop" -> controls.stop()
                "seek" -> if (positionMs != null) {
                    // The session may report a stale position for a moment
                    // after a seek, so remember where we sent it.
                    player.seekTargetMs = positionMs
                    player.seekTargetAt = android.os.SystemClock.elapsedRealtime()
                    controls.seekTo(positionMs)
                } else {
                    Log.i(TAG, "ignoring a seek without a position")
                }
            }
        } catch (e: Exception) {
            // A player that refuses a seek must not cost us the connection.
            Log.w(TAG, "the media command $command failed: ${e.message}")
        }
    }

    private fun startTicker() {
        if (ticker != null) return
        ticker = Thread({
            while (running) {
                try {
                    Thread.sleep(TICK_MS)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                if (!running) return@Thread

                if (mode == MediaPolicy.Mode.PerApp) tickPerApp() else tickSingle()
            }
        }, "companion-media").apply {
            isDaemon = true
            start()
        }
    }

    private fun rescanIfDue() {
        if (System.currentTimeMillis() - lastRescanAt >= IDLE_RESCAN_MS) rescan()
    }

    /**
     * One second for a computer with a player per app.
     *
     * Only what plays moves its clock, so only that is sent every second; a
     * paused app costs nothing until something about it changes.
     */
    private fun tickPerApp() {
        // An app whose session was already there and merely starts playing is
        // not announced by the system, whatever else is playing meanwhile.
        rescanIfDue()
        val now = System.currentTimeMillis()
        for (player in players.values) {
            if (player.listed && player.isPlaying) publish(player)
            val present = player.listed && stateOf(player) != null
            if (!player.quiet.isOver(present, now)) continue
            if (player.shown) work.execute { withdrawNow(player) } else drop(player)
        }
    }

    /** Tells the computer that an app is done. */
    private fun withdrawNow(player: Player) {
        if (!player.shown || players[player.pkg] !== player) return
        // It came back while this was waiting its turn.
        if (player.listed && stateOf(player) != null) return
        // Not sent means not connected, and then the computer has no player.
        sendOff(player.pkg)
        player.shown = false
        player.forgetCover()
        drop(player)
    }

    /** One second for an older computer, which is shown one app. */
    private fun tickSingle() {
        val current = chosen
        if (current != null && current.isPlaying) {
            // The position only moves while playing, so only then is a
            // per-second update worth the traffic.
            quiet.isOver(true, System.currentTimeMillis())
            idlePublished = false
            publish(current)
            return
        }
        // Nothing of ours is playing. Another app may have just started one,
        // and the system does not announce that when the session was already
        // active - which is exactly how an in-app YouTube video used to be
        // missed.
        rescanIfDue()
        for (player in players.values) if (!player.listed) drop(player)
        val now = System.currentTimeMillis()
        val showing = chosen
        val present = showing != null &&
            isWorthShowing(showing.controller.playbackState?.state, stateOf(showing) != null)
        if (!quiet.isOver(present, now)) {
            if (present) idlePublished = false
            return
        }
        if (idlePublished || mode != MediaPolicy.Mode.Single) return
        idlePublished = true
        work.execute { publishIdleNow() }
    }

    private fun label(pkg: String): String = try {
        val info = context.packageManager.getApplicationInfo(pkg, 0)
        context.packageManager.getApplicationLabel(info).toString()
    } catch (e: Exception) {
        pkg
    }

    companion object {
        private const val TAG = "AplusConnect"
        private const val TICK_MS = 1000L

        /** Covers are sent at most this wide/tall, to keep the frame small. */
        private const val COVER_MAX_PX = 512
        private const val COVER_QUALITY = 85

        /** How often a cover that is not there yet is looked for again. */
        private const val COVER_RETRY_MS = 10_000L

        /** How long after a seek the position we asked for is trusted. */
        private const val SEEK_WINDOW_MS = 10_000L

        /** How often the active sessions are looked at again while none plays. */
        private const val IDLE_RESCAN_MS = 2_000L

        /** How long nothing playing must last before the computer is told. */
        private const val IDLE_GRACE_MS = 3_000L

        /** Size used when a package reports no icon size of its own. */
        private const val FALLBACK_ICON_PX = 192

        /**
         * The pure mapping, so it can be tested without a device. A session
         * that describes no track maps to null rather than to an empty card.
         */
        fun toMediaState(
            pkg: String,
            app: String,
            title: String,
            artist: String,
            album: String,
            playing: Boolean,
            position: Long,
            duration: Long,
        ): MediaState? {
            if (title.isBlank() && artist.isBlank() && album.isBlank()) return null
            return MediaState(
                pkg = pkg,
                app = app,
                title = title,
                artist = artist,
                album = album,
                playing = playing,
                positionMs = position,
                durationMs = duration,
            )
        }

        /**
         * Which of the active sessions to follow, by position in the list.
         *
         * A playing session always beats a paused one, whatever order the
         * system hands them over in. The old rule took the first session that
         * was playing *or* paused, so a paused player listed first kept the
         * panel while a video was actually playing.
         */
        fun chooseIndex(states: List<Int?>): Int? {
            states.indexOfFirst { it == PlaybackState.STATE_PLAYING }
                .takeIf { it >= 0 }
                ?.let { return it }
            states.indexOfFirst { it == PlaybackState.STATE_PAUSED }
                .takeIf { it >= 0 }
                ?.let { return it }
            return null
        }

        /** Whether a session has a track worth drawing. */
        fun isWorthShowing(playbackState: Int?, hasText: Boolean): Boolean =
            hasText &&
                (playbackState == PlaybackState.STATE_PLAYING ||
                    playbackState == PlaybackState.STATE_PAUSED)
    }
}