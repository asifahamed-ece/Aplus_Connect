package com.aplusconnect.companion.service

import com.aplusconnect.companion.data.Direction
import com.aplusconnect.companion.data.FileHistory
import com.aplusconnect.companion.data.SharedFileEntry
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.graphics.drawable.Icon
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.aplusconnect.companion.R
import com.aplusconnect.companion.clip.ClipboardReadActivity
import com.aplusconnect.companion.clip.ClipboardBridgeReceiver
import com.aplusconnect.companion.clip.KeyboardBridge
import com.aplusconnect.companion.data.CompanionSettings
import com.aplusconnect.companion.file.FileHash
import com.aplusconnect.companion.file.PhoneFileBrowser
import com.aplusconnect.companion.file.StorageSearch
import com.aplusconnect.companion.mirror.ScreenMirror
import com.aplusconnect.companion.net.AfterFailure
import com.aplusconnect.companion.net.CompanionClient
import com.aplusconnect.companion.net.DownloadDestination
import com.aplusconnect.companion.net.IncomingFile
import com.aplusconnect.companion.net.LinkGate
import com.aplusconnect.companion.net.LiveTransfers
import com.aplusconnect.companion.net.ReconnectPolicy
import com.aplusconnect.companion.net.VideoClient
import com.aplusconnect.companion.net.serviceBlockedReason
import com.aplusconnect.companion.protocol.ClipboardPayload
import com.aplusconnect.companion.protocol.ClipboardPayloads
import com.aplusconnect.companion.protocol.FeaturePayloads
import com.aplusconnect.companion.protocol.Protocol
import com.aplusconnect.companion.protocol.VideoFrameHeader
import org.json.JSONObject
import java.util.UUID

/**
 * Keeps the connection to the computer alive and carries the clipboard across.
 *
 * It runs as a foreground service because that is what keeps the process
 * alive while the phone is in the background - and a visible notification is
 * also what the platform wants to see from an app that is always running.
 */
class CompanionService : Service() {

    /** What the user sees: the live connection state. */
    object Status {
        @Volatile
        var state: String = "Not connected"

        @Volatile
        var isConnected: Boolean = false

        @Volatile
        var lastSyncedText: String? = null

        /** The last file that arrived from the computer. */
        @Volatile
        var lastReceivedFile: String? = null

        /** Bumped whenever the file history changes, so the UI re-reads it. */
        @Volatile
        var fileHistoryVersion: Int = 0

        /** The last text the computer copied, for the keyboard to offer. */
        @Volatile
        var lastPcClipboard: String? = null

        /** The newest notification the phone forwarded, for the app UI. */
        @Volatile
        var lastNotification: String? = null

        /** A short history of what the computer copied. */
        @Volatile
        var pcClipboardHistory: List<String> = emptyList()

        @Volatile
        var lastSyncedTime: Long = 0L

        @Volatile
        var lastDirection: String? = null // "phone_to_pc" or "pc_to_phone"

        /** Whether the screen is being mirrored right now, for the app's own UI. */
        @Volatile
        var mirroring: Boolean = false

        /** Last transfer error, consumed once by the UI. */
        @Volatile
        var lastTransferError: String? = null
    }

    private lateinit var settings: CompanionSettings
    private lateinit var incomingFile: IncomingFile
    private lateinit var destination: DownloadDestination
    private lateinit var fileHistory: FileHistory
    private lateinit var fileBrowser: PhoneFileBrowser
    /** Built on first search; the file thread is the only thread that touches it. */
    private var searcher: StorageSearch? = null
    @Volatile
    private var client: CompanionClient? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Shut by [shutDown]; nothing dials, retries or notifies after that. */
    private val gate = LinkGate(
        isOn = { settings.enabled },
        post = { runnable, delayMs -> mainHandler.postDelayed(runnable, delayMs) },
        unpost = { runnable -> mainHandler.removeCallbacks(runnable) },
    )

    /** Whether [wakeUp] has run. */
    private var awake = false

    /**
     * Set when the computer hung up on purpose.
     *
     * The reconnect loop exists for network drops. Retrying after a deliberate
     * hang-up would put the phone back within five seconds and make the
     * computer's Disconnect button look broken, so the loop stays off until
     * the user taps Reconnect on the phone.
     */
    private var hungUpByComputer = false

    /**
     * How the phone dials: fast for a dropped link, slow for a computer that
     * is switched off. See ReconnectPolicy.
     */
    private val reconnectPolicy = ReconnectPolicy()

    /**
     * Screen mirroring state.
     *
     * [mirrorRequest] is what the computer asked for, held while the user is
     * being asked for permission; [screenMirror] is the capture once it is
     * running; [videoSocket] is the second connection the frames leave on.
     */
    private var mirrorRequest: FeaturePayloads.MirrorRequest? = null
    private var screenMirror: ScreenMirror? = null
    private var videoSocket: VideoClient? = null

    /** The video connection while it is still being made. */
    @Volatile
    private var connectingVideo: VideoClient? = null

    /**
     * Where a mirror starts and stops.
     *
     * Not [sendThread]: starting an encoder and creating a virtual display are
     * binder calls that can take a moment, and the clipboard must not wait
     * behind them. Not the reader thread either, which has to keep answering
     * the computer's pings.
     */
    private val mirrorThread = quietWorker("companion-mirror")

    /** Stops mirroring when the screen goes dark, with an honest reason. */
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                Log.i(TAG, "the screen went off")
                stopMirror("screen-slept", tellComputer = true)
            }
        }
    }

    /** Guards the pending clipboard and the last sent hash. */
    private val stateLock = Any()

    /** Tracks bytes acknowledged for the current receive, so we ACK periodically. */
    private var lastAckAt = 0L

    /** When we last showed a transfer notification, to throttle updates. */
    private val notifiedAt = mutableMapOf<String, Long>()

    /**
     * Where clipboard sends happen.
     *
     * The keyboard's broadcast is delivered on the main thread, so the send
     * cannot run there (NetworkOnMainThreadException closes the session), and
     * it must not run on the reader thread either, which is blocked reading.
     */
    private val sendThread = quietWorker("companion-send")
    private var pendingPayload: ClipboardPayload? = null

    /**
     * Notifications waiting for the connection, oldest first.
     *
     * A notification that arrives while the computer is offline must still
     * reach it, once: the queue keeps the order, and a notification that is
     * updated replaces its own queued copy rather than piling up.
     */
    private val notificationQueue = ArrayDeque<Pair<String, JSONObject>>()

    /** What the phone is playing, and the controls for it. */
    private var mediaBridge: MediaSessionBridge? = null

    /**
     * Where the computer's file requests are served.
     *
     * Not the send thread: reading a folder, and especially streaming a whole
     * file, can take a long time, and the clipboard must not wait behind it.
     * Not the reader thread either, which must keep answering the computer's
     * pings or the computer drops the link.
     */
    private val fileThread = quietWorker("companion-files")

    /**
     * Searches have their own thread.
     *
     * The first search of a session may wait for the storage walk, and that
     * must never make a folder listing - which shares [fileThread] - sit behind
     * it. The index itself is shared and locked, so two threads are safe.
     */
    private val searchThread = quietWorker("companion-search")

    /**
     * Watches the phone's media database for files this app did not write.
     *
     * A download finishing in another app, a photo just taken, a document
     * saved by an editor - none of those go through this app, so the search
     * index would keep answering from names it gathered earlier. The database
     * change is the phone telling us something arrived.
     */
    private val mediaObserver = object : android.database.ContentObserver(
        // Looper.getMainLooper(), not mainLooper: property initialisers run
        // before the Service has a context attached, and this one would crash
        // the app on startup with a null Context.
        android.os.Handler(android.os.Looper.getMainLooper())
    ) {
        override fun onChange(selfChange: Boolean, uri: android.net.Uri?) {
            if (!gate.isOpen) return
            // A download posts hundreds of changes as it grows. Dropping the
            // walking of the whole storage after every one of them would keep
            // the CPU busy for the length of the download, so the rebuild waits
            // for the changes to settle.
            mediaSettled.removeCallbacks(mediaRebuild)
            mediaSettled.postDelayed(mediaRebuild, MEDIA_SETTLE_MS)
        }
    }

    /** Rebuilds the search index once the media database has stopped churning. */
    private val mediaRebuild = Runnable {
        searcher?.invalidate()
    }

    private val mediaSettled = android.os.Handler(android.os.Looper.getMainLooper())

    /** Publishes the phone's vitals every 60 s while connected. */
    private var deviceInfoTimer: java.util.concurrent.ScheduledExecutorService? = null

    override fun onCreate() {
        super.onCreate()
        settings = CompanionSettings(this)
        incomingFile = IncomingFile(java.io.File(cacheDir, "incoming"))
        destination = DownloadDestination(this)
        fileHistory = FileHistory(this)
        fileBrowser = PhoneFileBrowser(this)
        createNotificationChannels()

        // Switched off between being asked to start and starting: do nothing
        // here, and let onStartCommand stop the service again.
        if (gate.isOpen) wakeUp()
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "A+ Connect", NotificationManager.IMPORTANCE_LOW)
        )
        manager?.createNotificationChannel(
            NotificationChannel(TRANSFER_CHANNEL_ID, "File transfers", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Progress of files moving between this phone and the computer"
                setShowBadge(false)
            }
        )
    }

    /** Starts everything that runs while the phone is on. [shutDown] undoes it. */
    private fun wakeUp() {
        if (awake) return
        awake = true
        instance = this
        watchMediaDatabase()

        // Anything that arrived while the service was not running goes to the
        // front of the queue, so it still reaches the computer.
        val early = synchronized(earlyNotifications) {
            val copy = earlyNotifications.toList()
            earlyNotifications.clear()
            copy
        }
        synchronized(stateLock) { notificationQueue.addAll(early) }

        // Playback control needs notification access. Without that grant the
        // bridge's start() is a no-op and the feature simply stays absent.
        mediaBridge = MediaSessionBridge(
            context = this,
            listener = android.content.ComponentName(this, PhoneNotificationListener::class.java),
            // Synchronous, so the bridge knows whether the cover really went
            // out. Every caller of publish() is a background thread (the
            // ticker, the session callbacks, the send thread), which is what
            // makes a socket write legal here.
            send = { payload -> sendMedia(Protocol.TYPE_MEDIA_STATE, payload) },
            sendOff = { pkg -> sendMedia(Protocol.TYPE_MEDIA_OFF, FeaturePayloads.mediaOff(pkg)) },
        ).also { it.start() }

        // The foreground type is named explicitly, and it is the connection
        // type only. Declaring mediaProjection in the manifest is necessary
        // but not enough: Android refuses to start a mediaProjection service
        // until the user has actually granted a projection, so asking for that
        // type here crashes the app on launch (SecurityException from
        // ActiveServices.validateForegroundServiceType). The type is raised
        // when a capture begins, in beginMirroring().
        raiseForegroundWith(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            "Connecting…",
        )

        connect()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!gate.isOpen) {
            // Android restarted a sticky service (no intent), or the switch
            // moved after the start was asked for. The latter is a promise to
            // show a notification, and Android crashes an app that stops
            // without keeping it - so it is shown and taken away at once.
            if (intent != null) {
                showForeground(
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                    buildNotification("Phone connection is off"),
                )
            }
            leaveForeground()
            stopSelf()
            return START_NOT_STICKY
        }
        wakeUp()

        if (intent?.action == ACTION_STOP_MIRROR) {
            // The Stop sharing action on the foreground notification. It goes
            // through the same teardown as every other trigger.
            mirrorThread.execute { stopMirror("requested", tellComputer = true) }
        }
        if (intent?.action == ACTION_CONNECT) {
            if (client == null || client?.isReady != true) {
                connect()
            }
        }
        if (intent?.action == ACTION_CANCEL_TRANSFER) {
            intent.getStringExtra(EXTRA_TRANSFER_ID)?.let { id -> fileThread.execute { cancelTransferHere(id) } }
        }

        // A shared file from another app: hand it to the send thread so the
        // socket write never touches the main thread.
        intent?.getParcelableExtra<android.net.Uri>(EXTRA_FILE_URI)?.let { uri ->
            fileThread.execute { sendFile(this@CompanionService, uri, transferId = "", onProgress = {}, onComplete = { _, _ -> }) }
        }

        val text = intent?.getStringExtra(EXTRA_CLIPBOARD)
        if (text != null) {
            // The broadcast arrives on the main thread, and Android refuses a
            // socket write there: it would kill the connection. Every send
            // happens on this thread instead.
            sendThread.execute { send(text) }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        shutDown("Not connected")
        super.onDestroy()
    }

    /**
     * Stops everything this service started, because the user switched the
     * phone off or because the service is going away. Runs once.
     *
     * The gate shuts first. From then on no late callback - of the connection,
     * a retry, a mirror that is still starting - can dial again or put the
     * notification back, so what is taken down here stays down.
     */
    private fun shutDown(state: String) {
        if (!gate.close()) return
        // Asked to start and refused: there is nothing to undo.
        if (!awake) return
        // A start that follows at once belongs to a new service, not this one.
        if (instance === this) instance = null

        stopDeviceInfoTimer()
        client?.let { closeOffMainThread(it::close) }
        client = null

        // A projection left running with no service underneath it would keep
        // the phone's status bar chip up for ever. The computer is not told
        // why: the link that would carry the reason is already closing.
        connectingVideo?.let { closeOffMainThread(it::close) }
        stopMirror("requested", tellComputer = false)
        mirrorRequest = null

        try {
            contentResolver.unregisterContentObserver(mediaObserver)
        } catch (e: Exception) {
            Log.w(TAG, "could not stop watching the media database: ${e.message}")
        }
        mediaSettled.removeCallbacks(mediaRebuild)
        mediaBridge?.stop()
        mediaBridge = null

        // The rest of a half received file is not coming. Its progress
        // notification is ongoing, so the user could not swipe it away.
        val manager = getSystemService(NotificationManager::class.java)
        LiveTransfers.all()
            .filter { it.direction == LiveTransfers.Direction.Receiving }
            .forEach {
                LiveTransfers.cancel(it.id)
                incomingFile.cancel(it.id)
                manager?.cancel(transferNotificationId(it.id))
            }

        sendThread.shutdown()
        // Not shutdownNow: interrupting a capture that is being released would
        // pull the encoder out from under its own drain thread.
        mirrorThread.shutdown()
        fileThread.shutdownNow()
        searchThread.shutdownNow()

        Status.isConnected = false
        Status.mirroring = false
        Status.state = state
        leaveForeground()
    }

    /** Takes this service's own notifications away. */
    private fun leaveForeground() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        val manager = getSystemService(NotificationManager::class.java)
        manager?.cancel(NOTIFICATION_ID)
        manager?.cancel(MIRROR_NOTIFICATION_ID)
    }

    /**
     * Closes a connection from a thread of its own.
     *
     * Closing one on the main thread throws NetworkOnMainThreadException and
     * leaves it half open. The send thread is no place for it either: it may
     * be stuck in a write that only this close can end.
     */
    private fun closeOffMainThread(close: () -> Unit) {
        Thread(close, "companion-close").apply { isDaemon = true }.start()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun connect() = gate.whileOpen { dial() }

    /** Only through [connect], which keeps a phone that is off from dialling. */
    private fun dial() {
        if (client != null) return
        // This is the attempt a waiting retry was for.
        gate.cancelRetry()

        // Connecting is the user's word (Reconnect, or the service starting),
        // so a previous hang-up no longer applies.
        hungUpByComputer = false

        val host = settings.host
        if (host.isEmpty()) {
            Log.i(TAG, "no computer configured yet")
            Status.state = "No computer configured"
            return
        }

        val dial = settings.nextDial()
        if (dial == null) {
            Log.i(TAG, "not dialling: the phone has to be paired first")
            // Keep the more exact reason when a refusal has just given one.
            if (!AfterFailure.needsPairing(Status.state)) Status.state = AfterFailure.NotRecognised.status
            updateNotification(Status.state)
            return
        }

        Status.state = "Connecting to $host…"

        val oldClient = client
        client = null
        oldClient?.close()

        val customName = settings.deviceName
        val resolvedName = if (customName.isNotEmpty()) {
            customName
        } else {
            val systemName = try {
                android.provider.Settings.Global.getString(contentResolver, "device_name")
            } catch (_: Exception) { null }
            systemName?.ifEmpty { null } ?: android.os.Build.MODEL
        }

        var thisClient: CompanionClient? = null
        thisClient = CompanionClient(
            host = host,
            port = settings.port,
            deviceId = settings.deviceId.ifEmpty {
                UUID.randomUUID().toString().also { settings.deviceId = it }
            },
            deviceName = resolvedName,
            code = dial.code,
            pairing = settings.pairing,
            sharedSecret = dial.secret,
            offerSecret = dial.offers,
            clipboardAccess = isDefaultKeyboard(),
            onSecretAccepted = {
                gate.whileOpen {
                    if (client === thisClient) settings.pairingAccepted(dial)
                }
            },
            onFileStart = { id, name, size, mime ->
                if (incomingFile.start(id, name, size, mime)) {
                    LiveTransfers.start(id, name, LiveTransfers.Direction.Receiving, size)
                    lastAckAt = 0L
                    thisClient?.sendFileAck(id, 0, "progress")
                    showTransferNotification(id)
                } else {
                    thisClient?.sendFileAck(id, 0, "failed", "the phone is already receiving another file")
                }
            },
            onFileChunk = { id, _, bytes ->
                if (LiveTransfers.isCancelled(id)) {
                    // Cancelled here; computer informed
                } else if (incomingFile.chunk(id, bytes)) {
                    val got = incomingFile.received
                    LiveTransfers.progress(id, got)
                    if (got - lastAckAt >= ACK_EVERY_BYTES) {
                        lastAckAt = got
                        thisClient?.sendFileAck(id, got, "progress")
                    }
                    showTransferNotification(id)
                } else if (incomingFile.activeId == null && LiveTransfers.get(id) != null) {
                    val t = LiveTransfers.cancel(id)
                    thisClient?.sendFileAck(id, 0, "failed", "the phone could not write the file")
                    finishTransferNotification(id, "${t?.name ?: "File"} didn't arrive", "The phone could not write it")
                }
            },
            onFileDone = { id ->
                val live = LiveTransfers.get(id)
                when (val outcome = incomingFile.finish(id)) {
                    is IncomingFile.Outcome.Complete -> {
                        val received = outcome.received
                        val receivedBytes = received.file.length()
                        // A tree the app can no longer write is dropped, so the
                        // next file does not try it again and the Files page
                        // stops pointing at a folder that is not there.
                        if (!destination.canWrite(settings.downloadFolderUri)) {
                            settings.downloadFolderUri = ""
                        }
                        val result = destination.save(received.file, received.name, settings.downloadFolderUri)
                        received.file.delete()
                        LiveTransfers.finish(id)
                        when (result) {
                            is DownloadDestination.Result.Saved -> {
                                thisClient?.sendFileAck(id, receivedBytes, "saved")
                                Status.lastReceivedFile = received.name
                                fileHistory.add(
                                    SharedFileEntry(
                                        id = "received-$id",
                                        name = received.name,
                                        direction = Direction.Received,
                                        sizeBytes = receivedBytes,
                                        timestamp = System.currentTimeMillis(),
                                        uri = result.uri.toString(),
                                    )
                                )
                                Status.fileHistoryVersion++
                                Log.i(TAG, "saved ${received.name} to ${result.where}")
                                finishTransferNotification(id, "Received ${received.name}", "Saved to ${result.where}", openUri = result.uri.toString(), mime = received.mime)
                                searcher?.invalidate()
                            }
                            is DownloadDestination.Result.Failed -> {
                                thisClient?.sendFileAck(id, receivedBytes, "failed", result.reason)
                                Status.lastTransferError = "${received.name}: ${result.reason}"
                                finishTransferNotification(id, "Couldn't save ${received.name}", result.reason)
                            }
                        }
                    }
                    is IncomingFile.Outcome.Broken -> {
                        LiveTransfers.finish(id)
                        thisClient?.sendFileAck(id, 0, "failed", outcome.reason)
                        Status.lastTransferError = "${live?.name ?: "File"}: ${outcome.reason}"
                        finishTransferNotification(id, "${live?.name ?: "File"} didn't arrive", outcome.reason)
                    }
                    IncomingFile.Outcome.NotRunning -> Unit
                }
            },
            onFileCancel = { id ->
                val t = LiveTransfers.cancel(id)
                incomingFile.cancel(id)
                if (t != null) {
                    finishTransferNotification(id, "Cancelled ${t.name}", "Cancelled on the computer")
                }
            },
            onPaired = { pcId, fingerprint, pcName ->
                // Not for a connection that was replaced, or whose computer
                // the user has just told this phone to forget.
                gate.whileOpen {
                    if (client === thisClient) {
                        if (pcId.isNotEmpty()) settings.remember(pcId, fingerprint)
                        if (pcName.isNotEmpty()) settings.pcName = pcName
                    }
                }
            },
            onReady = {
                gate.whileOpen {
                    if (client === thisClient) {
                        Log.i(TAG, "connected to the computer")
                        // The computer is there: whatever the phone assumed while
                        // it was away is wrong now.
                        reconnectPolicy.onConnected()
                        Status.isConnected = true
                        Status.state = "Connected to ${settings.host}"
                        updateNotification("Connected to ${settings.host}")
                        sendThread.execute { flushPending(); flushNotifications() }
                        // A desktop that just connected wants what plays now,
                        // not what appears at the next state change. This also
                        // retries the case where
                        // notification access arrived after the service started.
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            mediaBridge?.onConnected()
                        }
                        // The storage walk is slow, so it starts now rather than on
                        // the user's first keystroke in the search box.
                        searchThread.execute { searcher()?.warm() }
                        // The computer's device cards want our vitals right away,
                        // and from then on every 60 s.
                        sendThread.execute { publishDeviceInfo() }
                        startDeviceInfoTimer()
                    }
                }
            },
            onClosed = { reason ->
                val next = settings.dialFailed(dial, reason)
                gate.whileOpen {
                    if (client === thisClient) {
                        Log.i(TAG, "disconnected: $reason")
                        stopDeviceInfoTimer()
                        // Clearing the slot is what lets the reconnect loop (and
                        // the Reconnect button) actually connect again: connect()
                        // refuses to run while a client is still recorded.
                        client = null
                        Status.isConnected = false
                        if (reason == CompanionClient.REASON_BYE) {
                            // A hang-up, not a drop. Retrying would undo the
                            // user's Disconnect on the computer within five
                            // seconds, so this waits for the phone's Reconnect.
                            hungUpByComputer = true
                            Status.state = "Disconnected by the computer"
                            updateNotification("Disconnected by the computer")
                        } else if (reason == CompanionClient.REASON_DORMANT) {
                            // The computer is switched off, not gone: keep looking
                            // for it, slowly, so it comes back on its own when the
                            // user switches it on.
                            reconnectPolicy.onDormant()
                            Status.state = "The computer is off · waiting"
                            updateNotification("The computer is off · waiting")
                            scheduleReconnect()
                        } else {
                            // A dropped link. If the computer keeps refusing, the
                            // policy slows the pace on its own - it is probably
                            // switched off and the phone never heard it say so.
                            if (next.redials) reconnectPolicy.onFailure()
                            Status.state = next.status
                            updateNotification(next.status)
                            // A refusal only the user can answer is not
                            // retried: they scan or type a new code.
                            if (next.redials) scheduleReconnect()
                        }
                    }
                }
            },
            onClipboardReceived = { text ->
                applyIncomingClipboard(text)
            },
            onNotificationAction = { id, action ->
                PhoneNotificationListener.handleRemote(id, action)
            },
            onMediaCommand = { command, positionMs, pkg ->
                mediaBridge?.command(command, positionMs, pkg)
            },
            onMediaStateRequest = { perApp ->
                // The desktop restarted or the link came back up: its player is
                // empty. Retry the listener grant, then publish what is playing.
                // This callback runs on the socket reader thread; the media
                // session listener needs the main thread's Looper.
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    mediaBridge?.onRequested(perApp)
                }
            },
            onFileListRequest = { path ->
                fileThread.execute { answerFileList(path) }
            },
            onFileSendRequest = { path, requestId ->
                fileThread.execute { answerFileSend(path, requestId) }
            },
            onFileSearchRequest = { query, fresh ->
                searchThread.execute { answerFileSearch(query, fresh) }
            },
            onFileHashRequest = { path, requestId ->
                // Hashing can walk a whole large file, so it runs on the file
                // thread rather than the reader thread that must stay free.
                fileThread.execute { answerFileHash(path, requestId) }
            },
            onMirrorStart = { request ->
                // Off the reader thread: starting an encoder is a binder call
                // that must not delay the answers the computer is waiting for.
                mirrorThread.execute { handleMirrorStart(request) }
            },
            onMirrorStop = {
                mirrorThread.execute { stopMirror("requested", tellComputer = false) }
            },
        )
        client = thisClient
        mediaBridge?.onDialling()
        thisClient.connect()
    }

    /** Drops the connection, if there is one, and dials again at once. */
    private fun redial() = gate.whileOpen {
        client?.let { closeOffMainThread(it::close) }
        client = null
        connect()
    }

    /**
     * The clipboard change listener.
     *
     * The platform only delivers this callback to an app that may actually
     * read the clipboard - which, for us, means while the app is the default
     * keyboard. So this is the seamless path: no accessibility service, no
     * tap, no focus steal.
     */
    private fun applyIncomingClipboard(text: String) {
        if (text.isEmpty()) return
        val payload = ClipboardPayloads.build(text)
        synchronized(stateLock) { lastSentHash = payload.hash }

        // The keyboard offers what the computer copied.
        Status.lastPcClipboard = payload.text
        Status.pcClipboardHistory = (listOf(payload.text) + Status.pcClipboardHistory)
            .distinct()
            .take(8)

        Status.lastSyncedText = payload.text
        Status.lastSyncedTime = System.currentTimeMillis()
        Status.lastDirection = "pc_to_phone"
        settings.addHistory(
            com.aplusconnect.companion.data.ClipHistoryEntry(
                id = UUID.randomUUID().toString(),
                text = payload.text,
                direction = "pc_to_phone",
                timestamp = System.currentTimeMillis()
            )
        )

        Handler(Looper.getMainLooper()).post {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = ClipData.newPlainText("A+ Connect", payload.text)
                cm.setPrimaryClip(clip)
                Log.i(TAG, "applied clipboard from PC (${payload.text.length} chars)")
            } catch (e: Exception) {
                Log.w(TAG, "failed to apply incoming clipboard: ${e.message}")
            }
        }
    }

    private fun scheduleReconnect() {
        // A deliberate hang-up is not a drop: the loop stays off until the
        // user taps Reconnect.
        if (hungUpByComputer) return
        // Fast for a dropped link, slow for a computer that is switched off.
        gate.scheduleRetry(reconnectPolicy.delayMs()) { connect() }
    }

    /** Sends the clipboard to the computer, or queues it if not connected yet. */
    private fun send(text: String) {
        val payload = ClipboardPayloads.build(text)
        if (payload.text.isEmpty()) return

        // The same content is only sent once. Without this, the write the
        // phone makes when the computer sends something comes straight back.
        if (payload.hash == lastSentHash) return

        val c = client
        if (c == null || !c.isReady) {
            synchronized(stateLock) { pendingPayload = payload }
            Log.i(TAG, "connection not ready; queued clipboard (${payload.text.length} chars)")
            return
        }

        // The write happens outside the lock: it can block, and holding the
        // lock would stall the rest of the service.
        val sent = try {
            c.sendClipboard(payload.text)
        } catch (e: Exception) {
            Log.w(TAG, "could not send the clipboard: ${e.message}")
            false
        }

        synchronized(stateLock) {
            if (sent) {
                lastSentHash = payload.hash
                pendingPayload = null
            } else {
                pendingPayload = payload
            }
        }

        if (sent) recordHistory(payload)
    }

    private fun recordHistory(payload: ClipboardPayload) {
        Status.lastSyncedText = payload.text
        Status.lastSyncedTime = System.currentTimeMillis()
        Status.lastDirection = "phone_to_pc"
        settings.addHistory(
            com.aplusconnect.companion.data.ClipHistoryEntry(
                id = UUID.randomUUID().toString(),
                text = payload.text,
                direction = "phone_to_pc",
                timestamp = System.currentTimeMillis()
            )
        )
    }

    private fun flushPending() {
        val pending = synchronized(stateLock) { pendingPayload } ?: return
        val c = client
        if (c == null || !c.isReady) return

        if (pending.hash == lastSentHash) {
            synchronized(stateLock) { pendingPayload = null }
            return
        }

        val sent = try {
            c.sendClipboard(pending.text)
        } catch (e: Exception) {
            Log.w(TAG, "could not flush the queued clipboard: ${e.message}")
            false
        }

        if (sent) {
            Log.i(TAG, "flushed queued clipboard (${pending.text.length} chars)")
            synchronized(stateLock) {
                lastSentHash = pending.hash
                pendingPayload = null
            }
        }
    }

    /** Forwards one notification, or queues it until the connection is up. */
    private fun sendNotification(id: String, payload: JSONObject) {
        Status.lastNotification = payload.optString("title")
        val c = client
        if (c == null || !c.isReady) {
            queueNotification(id, payload)
            Log.i(TAG, "connection not ready; queued notification $id")
            return
        }
        if (!c.sendMessage(Protocol.TYPE_NOTIFICATION, payload)) {
            queueNotification(id, payload)
        }
    }

    /** Says a notification has gone away, or queues that too. */
    private fun sendNotificationRemoved(id: String) {
        val payload = FeaturePayloads.notificationRemoved(id)
        val c = client
        if (c == null || !c.isReady) {
            queueNotification(id, payload)
            return
        }
        if (!c.sendMessage(Protocol.TYPE_NOTIFICATION_REMOVED, payload)) {
            queueNotification(id, payload)
        }
    }

    /**
     * Adds a notification to the queue, replacing any copy of it that is
     * already waiting: a notification that is updated twice while the computer
     * is offline must arrive once, with its latest text.
     */
    private fun queueNotification(id: String, payload: JSONObject) {
        synchronized(stateLock) {
            notificationQueue.removeAll { it.first == id }
            notificationQueue.addLast(id to payload)
        }
    }

    /** Sends the now-playing state, or drops it when the session is down. */
    private fun sendMedia(type: String, payload: JSONObject): Boolean {
        val c = client
        if (c == null || !c.isReady) return false
        return c.sendMessage(type, payload)
    }

    /**
     * Publishes the phone's vitals: battery, OS version, storage, model.
     *
     * Sent right after pairing and then every 60 s, so the desktop's device
     * cards stay current.
     */
    private fun publishDeviceInfo() {
        val c = client
        if (c == null || !c.isReady) return

        try {
            val batteryManager = getSystemService(Context.BATTERY_SERVICE) as? android.os.BatteryManager
            val batteryLevel = batteryManager?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 0
            val isCharging = batteryManager?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_STATUS) == android.os.BatteryManager.BATTERY_STATUS_CHARGING

            val androidVersion = Build.VERSION.RELEASE ?: "Unknown"
            val colorOsVersion = colorOsVersion()
            val model = Build.MODEL ?: "Unknown"

            val storagePath = android.os.Environment.getExternalStorageDirectory()
            val stat = if (storagePath != null) android.os.StatFs(storagePath.path) else null
            val blockSize = stat?.blockSizeLong ?: 0L
            val availableBlocks = stat?.availableBlocksLong ?: 0L
            val totalBlocks = stat?.blockCountLong ?: 0L
            val freeGb = if (blockSize > 0) (availableBlocks * blockSize) / (1024 * 1024 * 1024) else 0L
            val totalGb = if (blockSize > 0) (totalBlocks * blockSize) / (1024 * 1024 * 1024) else 0L

            val payload = FeaturePayloads.deviceInfo(
                batteryLevel = batteryLevel,
                isCharging = isCharging,
                androidVersion = androidVersion,
                colorOsVersion = colorOsVersion,
                storageFree = if (freeGb > 0) "$freeGb GB" else "Unknown",
                storageTotal = if (totalGb > 0) "$totalGb GB" else "Unknown",
                model = model,
            )

            c.sendMessage(Protocol.TYPE_DEVICE_INFO, payload)
        } catch (e: Exception) {
            Log.w(TAG, "could not publish device info: ${e.message}")
        }
    }

    /** Starts the device-info timer: publishes vitals every 60 s. */
    private fun startDeviceInfoTimer() {
        stopDeviceInfoTimer()
        deviceInfoTimer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "companion-device-info").apply { isDaemon = true }
        }
        deviceInfoTimer?.scheduleAtFixedRate(
            { publishDeviceInfo() },
            60L,
            60L,
            java.util.concurrent.TimeUnit.SECONDS
        )
    }

    /** Stops the device-info timer. */
    private fun stopDeviceInfoTimer() {
        deviceInfoTimer?.shutdownNow()
        deviceInfoTimer = null
    }

    /**
     * The ColorOS version, the way the OPPO build reports it ("V16.1.0").
     *
     * It lives in the system property `ro.build.version.oplusrom`, which has no
     * public API: reflection is the only way an ordinary app can read it, and a
     * device that blocks hidden APIs simply throws. When that happens the build
     * id still carries the major version - `CPH2737_16.0.10.601(EX01)` - so we
     * read that instead of showing a bare "ColorOS".
     */
    private fun colorOsVersion(): String {
        try {
            val cls = Class.forName("android.os.SystemProperties")
            val get = cls.getMethod("get", String::class.java, String::class.java)
            val value = get.invoke(null, "ro.build.version.oplusrom", "") as? String
            if (!value.isNullOrBlank()) return value
        } catch (_: Throwable) {
            // Hidden API blocked, or the class moved. The fallback below is
            // still honest, so this is not worth a log every minute.
        }

        val match = Regex("_(\\d+)\\.(\\d+)").find(Build.DISPLAY ?: "")
        if (match != null) return "ColorOS ${match.groupValues[1]}"
        return "ColorOS"
    }

    /**
     * Answers the computer's request for one folder.
     *
     * The computer asks with a relative path this phone handed out before, or
     * the empty string for the storage root. It always gets an answer: a
     * folder that cannot be read, or no access at all, answers with an empty
     * list rather than leaving the computer waiting.
     */
    private fun answerFileList(path: String) {
        val c = client
        if (c == null || !c.isReady) return

        val entries = fileBrowser.list(path)
        val safeEntries = entries ?: run {
            Log.i(TAG, "nothing to list: no access, or the folder cannot be read")
            emptyList()
        }

        if (!c.sendMessage(Protocol.TYPE_FILE_LIST, FeaturePayloads.fileList(path, safeEntries))) {
            Log.w(TAG, "could not send the file list")
        }
    }

    /**
     * Answers a search with names matching the query.
     *
     * The answer is an ordinary file list whose path marks it as a search, so
     * the computer resolves it with the same map it uses for folders. An empty
     * list is the honest answer for "nothing matches" and for "no access yet".
     *
     * [fresh] comes from the computer's Refresh button: the user has asked to
     * see what is on the phone now, so the storage is walked again before the
     * answer instead of being filtered from remembered names. A keystroke never
     * sets it, because a keystroke must not pay for a walk.
     */
    private fun answerFileSearch(query: String, fresh: Boolean) {
        val c = client
        if (c == null || !c.isReady) return

        val entries = if (query.isBlank() || !fileBrowser.isGranted()) {
            emptyList()
        } else {
            val search = searcher()
            if (fresh) search?.refreshNow()
            search?.results(query)?.map { hit ->
                PhoneFileBrowser.row(
                    id = hit.id,
                    name = hit.name,
                    size = hit.size,
                    mime = if (hit.isDir) "" else PhoneFileBrowser.mimeOf(hit.name),
                    isDir = hit.isDir,
                )
            } ?: emptyList()
        }

        val key = Protocol.searchKey(query)
        if (!c.sendMessage(Protocol.TYPE_FILE_LIST, FeaturePayloads.fileList(key, entries))) {
            Log.w(TAG, "could not send the search results")
        }
    }

    /**
     * The one search index, built on first use.
     *
     * Both the warm-up when the computer connects and the searches themselves
     * come through here, so the index is created exactly once. Null when this
     * phone has no shared storage to walk.
     */
    private fun searcher(): StorageSearch? = searcher ?: run {
        val root = fileBrowser.root() ?: return null
        StorageSearch(root).also { fresh ->
            fresh.onRebuild = { count -> Log.i(TAG, "indexed $count entries for search") }
            searcher = fresh
        }
    }

    /**
     * Starts watching the media database, so a file another app writes is
     * findable without the user pressing Refresh.
     *
     * MediaStore is the phone's own record of what is on its storage: a
     * download, a screenshot, a photo or a document saved by an editor all
     * land there. Watching it costs nothing while nothing changes, and the
     * rebuild it triggers is the same one [StorageSearch.invalidate] already
     * provides.
     */
    private fun watchMediaDatabase() {
        val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            android.provider.MediaStore.Files.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL)
        } else {
            android.net.Uri.parse("content://media/external/file")
        }
        try {
            contentResolver.registerContentObserver(uri, true, mediaObserver)
            Log.i(TAG, "watching the media database for new files")
        } catch (e: Exception) {
            // Without the observer search simply behaves as it did before:
            // the user presses Refresh. Not worth failing the service over.
            Log.w(TAG, "could not watch the media database: ${e.message}")
        }
    }

    // ---- screen mirroring ---------------------------------------------------

    /**
     * The computer asked to see the screen.
     *
     * Nothing captures yet: Android insists the user allows each session, and
     * that dialog can only be raised by an Activity. In the foreground it opens
     * at once; in the background the platform forbids it, so the phone posts a
     * notification that does exactly the same thing when tapped - which is the
     * only reliable route there is.
     */
    private fun handleMirrorStart(payload: JSONObject) {
        val request = FeaturePayloads.parseMirrorRequest(payload)
        if (request == null) {
            sendMirrorFailed("no-encoder")
            return
        }
        if (screenMirror != null) {
            sendMirrorFailed("already-mirroring")
            return
        }

        gate.whileOpen {
            mirrorRequest = request
            Status.state = "Waiting for screen-share permission"
            askForScreenCapture()
        }
    }

    /** Puts the permission request in front of the user, by both routes. */
    private fun askForScreenCapture() {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(MIRROR_NOTIFICATION_ID, buildMirrorRequestNotification())

        // Works when the app is in the foreground; silently does nothing when
        // the platform blocks a background activity start, and then the
        // notification is the path the user takes.
        try {
            startActivity(
                Intent(this, com.aplusconnect.companion.MainActivity::class.java)
                    .setAction(ACTION_MIRROR)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: Exception) {
            Log.i(TAG, "could not raise the app for the projection dialog: ${e.message}")
        }
    }

    /**
     * The user allowed (or refused) the capture.
     *
     * The foreground service must already be running with the projection type
     * before the system hands out a projection; getting that order wrong throws
     * on Android 14 and later.
     */
    private fun beginMirroring(resultCode: Int, data: Intent) {
        val request = mirrorRequest
        if (request == null) return

        val manager = getSystemService(android.media.projection.MediaProjectionManager::class.java)
        raiseForegroundWith(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        val granted = try {
            manager?.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            Log.w(TAG, "the projection was not granted: ${e.message}")
            null
        }
        if (granted == null) {
            mirrorRequest = null
            sendMirrorFailed("consent-refused")
            lowerForeground()
            return
        }

        lateinit var socket: VideoClient
        socket = VideoClient(
            host = settings.host,
            port = request.videoPort,
            deviceId = settings.deviceId,
            deviceName = resolvedDeviceName(),
            pairing = settings.pairing,
            sharedSecret = settings.sharedSecret,
            onClosed = { reason ->
                // The picture has nowhere to go: stop capturing rather than
                // encode for nobody.
                Log.i(TAG, "the video socket closed: $reason")
                if (videoSocket === socket) stopMirror("link-lost", tellComputer = false)
            },
        )
        socket.connect()

        // Recorded before the gate is asked, so a switch-off either finds this
        // connection to close or is seen here.
        connectingVideo = socket
        val usable = gate.isOpen && socket.awaitReady(VIDEO_READY_TIMEOUT_MS)
        connectingVideo = null
        if (!usable) {
            socket.close()
            granted.stop()
            videoSocket = null
            mirrorRequest = null
            sendMirrorFailed("video-connect-failed")
            lowerForeground()
            return
        }

        lateinit var capturing: ScreenMirror
        capturing = ScreenMirror(
            context = this,
            onFrame = { payload, keyframe, pts ->
                socket.sendFrame(VideoFrameHeader.encode(keyframe, pts, payload), keyframe)
            },
            onStopped = { reason ->
                // The system ends the projection for its own reasons: the user
                // tapped the status-bar chip, or the screen locked.
                if (screenMirror === capturing) stopMirror(reason, tellComputer = true)
            },
        )

        val started = capturing.start(
            granted = granted,
            fps = request.fps,
            bitrate = request.bitrate,
            keyframeSeconds = request.keyframeSeconds,
            maxLongSide = request.maxLongSide,
        )
        if (!started) {
            socket.close()
            videoSocket = null
            mirrorRequest = null
            sendMirrorFailed("no-encoder")
            lowerForeground()
            return
        }

        // Under stopMirror's lock: a switch-off during the start above either
        // is seen here, or waits and then finds a complete mirror to stop.
        val live = synchronized(this) {
            val open = gate.isOpen
            if (open) {
                videoSocket = socket
                screenMirror = capturing
                getSystemService(NotificationManager::class.java)?.cancel(MIRROR_NOTIFICATION_ID)
                raiseForegroundWith(
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                    "Mirroring the screen",
                    withStop = true,
                )
                registerScreenOff()
                Status.mirroring = true
                Status.state = "Mirroring the screen"
            }
            open
        }
        if (!live) {
            capturing.stop("requested")
            socket.close()
            return
        }

        sendThread.execute {
            client?.sendMessage(
                Protocol.TYPE_MIRROR_STARTED,
                FeaturePayloads.mirrorStarted(capturing.width, capturing.height, capturing.encoderName),
            )
        }
        Log.i(TAG, "mirroring started: ${capturing.width}x${capturing.height}")
    }

    /** The user said no, or dismissed the dialog. */
    private fun mirrorRefused() {
        mirrorRequest = null
        getSystemService(NotificationManager::class.java)?.cancel(MIRROR_NOTIFICATION_ID)
        sendMirrorFailed("consent-refused")
        lowerForeground()
    }

    /**
     * Ends mirroring, from any of the eight triggers.
     *
     * Idempotent and serialized. The triggers really do run on different
     * threads - the mirror thread, the video socket's read thread, the
     * projection callback, the main thread for a screen-off broadcast - and
     * without this lock two of them can both find `Status.mirroring` true and
     * tear down twice, double-lowering the foreground service and sending the
     * desktop two stop messages.
     */
    @Synchronized
    private fun stopMirror(reason: String, tellComputer: Boolean) {
        val capturing = screenMirror
        val socket = videoSocket
        val wasMirroring = Status.mirroring
        if (!wasMirroring && capturing == null && socket == null) return

        // State is cleared first, so a callback fired by any release below
        // finds nothing to re-enter.
        screenMirror = null
        videoSocket = null
        mirrorRequest = null
        Status.mirroring = false

        // Queue the reason before the video socket is touched. The desktop
        // learns *why* on the control channel; closing the picture first makes
        // it report a link loss for a stop the user asked for.
        if (tellComputer && wasMirroring) sendMirrorStopped(reason)

        capturing?.stop(reason)
        // Some of the triggers are on the main thread.
        socket?.let { closeOffMainThread(it::close) }
        unregisterScreenOff()

        getSystemService(NotificationManager::class.java)?.cancel(MIRROR_NOTIFICATION_ID)

        if (wasMirroring) {
            Status.state = "Connected to ${settings.host}"
            lowerForeground()
            Log.i(TAG, "mirroring stopped: $reason")
        }
    }

    private fun sendMirrorFailed(reason: String) {
        sendThread.execute {
            client?.sendMessage(Protocol.TYPE_MIRROR_FAILED, FeaturePayloads.mirrorFailed(reason))
        }
    }

    private fun sendMirrorStopped(reason: String) {
        sendThread.execute {
            client?.sendMessage(Protocol.TYPE_MIRROR_STOPPED, FeaturePayloads.mirrorStopped(reason))
        }
    }

    /**
     * Raises the foreground notification with a given service type.
     *
     * Android 14 and later refuse a projection unless the service is already
     * running with the media projection type, so this is called *before*
     * `getMediaProjection`, not after.
     */
    private fun raiseForegroundWith(
        type: Int,
        text: String = "Connected to ${settings.host}",
        withStop: Boolean = false,
    ) {
        gate.whileOpen { showForeground(type, buildNotification(text, withStop)) }
    }

    private fun showForeground(type: Int, notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, type)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.w(TAG, "could not raise the notification: ${e.message}")
        }
    }

    /** Back to the ordinary connected-only service. */
    private fun lowerForeground() {
        raiseForegroundWith(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }

    private fun registerScreenOff() {
        try {
            registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        } catch (e: Exception) {
            Log.w(TAG, "could not watch for the screen going off: ${e.message}")
        }
    }

    private fun unregisterScreenOff() {
        try {
            unregisterReceiver(screenOffReceiver)
        } catch (e: Exception) {
            // Not registered.
        }
    }

    /** The notification that asks for permission, when the app is not in front. */
    private fun buildMirrorRequestNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            3,
            Intent(this, com.aplusconnect.companion.MainActivity::class.java)
                .setAction(ACTION_MIRROR)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Screen sharing requested")
            .setContentText("Tap to let ${settings.host} see this screen")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
    }

    private fun resolvedDeviceName(): String =
        settings.deviceName.ifEmpty { android.os.Build.MODEL }

    /**
     * Stops everything, because the user switched this phone off.
     *
     * The mirror goes with it: a dormant phone must not be capturing anyone's
     * screen, and a projection nobody is watching is a privacy problem, not
     * a background service.
     */
    private fun goDormant() {
        shutDown("Off")
        stopSelf()
    }

    /**
     * Answers the computer's request for a file's SHA256.
     *
     * The desktop checks its preview cache against this before downloading, so
     * a file the user looked at before opens instantly instead of being pulled
     * again. A file that cannot be read answers with the reason.
     */
    private fun answerFileHash(path: String, requestId: String) {
        val file = fileBrowser.resolve(path)
        if (file == null || !file.isFile) {
            sendThread.execute {
                client?.sendFileHashError(path, "that file is not on the phone any more", requestId)
            }
            return
        }

        val digest = FileHash.sha256Of(file)
        if (digest == null) {
            Log.w(TAG, "could not hash ${file.name}")
            sendThread.execute {
                client?.sendFileHashError(path, "the phone could not read that file", requestId)
            }
            return
        }

        sendThread.execute {
            client?.sendFileHash(path, digest, file.length(), requestId)
        }
    }

    private fun answerFileSend(path: String, requestId: String) {
        // The transfer carries the request's own id, so the desktop can tie
        // the file that arrives to the click that asked for it.
        val transferId = requestId.ifEmpty { "" }

        val file = fileBrowser.resolve(path)
        if (file == null || !file.isFile) {
            Log.w(TAG, "the computer asked for a file we cannot read: $path")
            val name = path.substringAfterLast('/').ifEmpty { "the file" }
            sendThread.execute {
                client?.sendFileError(transferId, name, "that file is not on the phone any more")
            }
            return
        }

        sendFile(
            this,
            file,
            PhoneFileBrowser.mimeOf(file.name),
            transferId = transferId,
            onProgress = {},
            onComplete = { ok, error ->
                if (ok) {
                    Log.i(TAG, "sent the requested file to the computer")
                } else {
                    Log.w(TAG, "could not send the requested file: $error")
                    sendThread.execute {
                        client?.sendFileError(transferId, file.name, error ?: "the phone could not send it")
                    }
                }
            }
        )
    }

    /** Sends the queued notifications, oldest first, stopping on the first failure. */
    private fun flushNotifications() {
        val c = client
        if (c == null || !c.isReady) return
        while (true) {
            val next = synchronized(stateLock) {
                if (notificationQueue.isEmpty()) null else notificationQueue.removeFirst()
            } ?: return

            val type = next.second.optString("type", Protocol.TYPE_NOTIFICATION)
            if (!c.sendMessage(type, next.second)) {
                synchronized(stateLock) { notificationQueue.addFirst(next) }
                return
            }
        }
    }

    private fun buildNotification(text: String, withStop: Boolean = false): Notification {
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("A+ Connect")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setOngoing(true)
            .setContentIntent(openAppIntent())
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_aplus_clipboard),
                    "Copy to PC",
                    copyActionIntent(),
                ).build()
            )

        // While the screen is shared, the notification says so and stops it.
        // Android requires a notification for the projection service anyway;
        // this is that notification, doing something useful.
        if (withStop) {
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                    "Stop sharing",
                    stopMirrorActionIntent(),
                ).build()
            )
        }
        return builder.build()
    }

    /**
     * Tapping the notification itself opens the app.
     *
     * The same intent the launcher sends, so a task started from here is the
     * one the launcher icon returns to. CLEAR_TOP with SINGLE_TOP hands the
     * tap to the MainActivity that is already open: it uses the standard
     * launch mode, which would otherwise stack a second one on top.
     */
    private fun openAppIntent(): PendingIntent {
        val intent = Intent(this, com.aplusconnect.companion.MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        return PendingIntent.getActivity(
            this,
            5,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    /**
     * The "Stop sharing" action.
     *
     * A service intent rather than an activity: stopping must not need a window,
     * and it must work while the phone is locked or the app is in the
     * background.
     */
    private fun stopMirrorActionIntent(): PendingIntent {
        val intent = Intent(this, CompanionService::class.java).setAction(ACTION_STOP_MIRROR)
        return PendingIntent.getService(
            this,
            2,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    /**
     * The "Copy to PC" action.
     *
     * Tapping it raises the transparent reader, which takes focus for a moment
     * and can therefore read the clipboard. This is the path that needs no
     * accessibility service - and an accessibility service is what makes
     * Android block contactless payments.
     */
    private fun copyActionIntent(): PendingIntent {
        val intent = Intent(this, ClipboardReadActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        return PendingIntent.getActivity(
            this,
            1,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun updateNotification(text: String) {
        gate.whileOpen {
            val manager = getSystemService(NotificationManager::class.java)
            manager?.notify(NOTIFICATION_ID, buildNotification(text, withStop = screenMirror != null))
        }
    }

    internal fun cancelTransferHere(id: String) {
        val t = LiveTransfers.cancel(id) ?: return
        incomingFile.cancel(id)
        client?.sendFileCancel(id)
        CompanionService.finishTransferNotification(this, id, "Cancelled ${t.name}", "You cancelled it")
    }

    private fun showTransferNotification(id: String, force: Boolean = false) {
        CompanionService.showTransferNotification(this, id, force)
    }

    private fun finishTransferNotification(id: String, title: String, text: String, openUri: String? = null, mime: String? = null, icon: Int? = null) {
        CompanionService.finishTransferNotification(this, id, title, text, openUri, mime, icon)
    }

    private fun transferNotificationId(id: String): Int = CompanionService.transferNotificationId(id)

    /**
     * Whether the app is the default keyboard.
     *
     * That role is what lets it read the clipboard in the background, so it
     * is also what the computer is told - otherwise the desktop looks
     * connected while nothing can sync.
     */
    /**
     * Whether the phone's clipboard can actually reach the computer.
     *
     * Only the default keyboard may read the clipboard in the background
     * (ClipboardService.isDefaultIme reads
     * Settings.Secure.DEFAULT_INPUT_METHOD), so the clipboard can sync only
     * while the A+ Connect keyboard is the default one. The computer is told
     * this, so it can say why instead of looking broken.
     */
    private fun isDefaultKeyboard(): Boolean {
        val current = android.provider.Settings.Secure.getString(
            contentResolver,
            android.provider.Settings.Secure.DEFAULT_INPUT_METHOD,
        ) ?: return false
        return KeyboardBridge.PACKAGES.any { current.startsWith(it) }
    }

    companion object {
        const val TAG = "AplusConnect"
        private const val CHANNEL_ID = "aplus_connect"
        private const val NOTIFICATION_ID = 7
        const val EXTRA_CLIPBOARD = "clipboard"
        const val ACTION_CONNECT = "com.aplusconnect.companion.CONNECT"

        /** A file the user shared from another app (share sheet → PC). */
        const val ACTION_SEND_FILE = "com.aplusconnect.companion.SEND_FILE"

        /** The mirror notification says the computer wants to see this screen. */
        const val ACTION_MIRROR = "com.aplusconnect.companion.MIRROR"

        /** The "Stop sharing" action on the foreground notification. */
        const val ACTION_STOP_MIRROR = "com.aplusconnect.companion.STOP_MIRROR"

        /** Separate from the service notification, so it can be cancelled alone. */
        private const val MIRROR_NOTIFICATION_ID = 8

        /** How long to wait for the video socket's handshake before giving up. */
        private const val VIDEO_READY_TIMEOUT_MS = 6000L

        /** Transfer progress notifications (ongoing, cancellable). */
        private const val TRANSFER_CHANNEL_ID = "aplus_connect_transfers"
        private const val TRANSFER_NOTIFICATION_BASE = 1000
        private const val ACK_EVERY_BYTES = 256 * 1024
        const val ACTION_CANCEL_TRANSFER = "com.aplusconnect.companion.CANCEL_TRANSFER"
        const val EXTRA_TRANSFER_ID = "transfer_id"
        const val CANCELLED = "Cancelled"

        /** URI of a file to send to the PC, carried with ACTION_SEND_FILE. */
        const val EXTRA_FILE_URI = "file_uri"

        /**
         * The user granted capture. Called by MainActivity, which is the only
         * component that can raise the platform's dialog.
         */
        fun onProjectionGranted(context: Context, resultCode: Int, data: Intent) {
            val running = instance ?: return
            running.mirrorThread.execute { running.beginMirroring(resultCode, data) }
        }

        /** The user refused, or dismissed the dialog. */
        fun onProjectionRefused(context: Context) {
            val running = instance ?: return
            running.mirrorThread.execute { running.mirrorRefused() }
        }

        /** Whether a capture is waiting for the user to allow it. */
        fun hasPendingMirrorRequest(): Boolean = instance?.mirrorRequest != null
        private const val RECONNECT_DELAY_MS = 5000L

        /**
         * How long the media database must stay quiet before the index is
         * rebuilt. A download posts a change per chunk; walking 34,000 entries
         * after each one would cost more than the download.
         */
        private const val MEDIA_SETTLE_MS = 1500L

        @Volatile
        private var instance: CompanionService? = null
        private var lastSentHash: String? = null

        /** Notifications that arrived before the service was up. */
        private val earlyNotifications = ArrayDeque<Pair<String, JSONObject>>()

        /**
         * Why this phone may not talk to a computer right now, or null when it
         * may. Every way into the service asks this first, so that nothing
         * starts it, or queues for it, behind the user's back.
         */
        fun blockedReason(context: Context): String? {
            val settings = CompanionSettings(context)
            return serviceBlockedReason(settings.enabled, settings.host)
        }

        /**
         * Hands one notification to the service, starting it if it is not
         * running yet so that the queue has somewhere to live and flush from.
         * While the phone is off it is dropped: what arrived then must not
         * reach the computer later.
         */
        fun deliverNotification(context: Context, id: String, payload: JSONObject) {
            if (blockedReason(context) != null) return
            val running = instance
            if (running != null) {
                // onNotificationPosted is delivered on the main thread, and a
                // socket write there throws NetworkOnMainThreadException and
                // closes the session - the same trap the clipboard hit. Every
                // write goes through the send thread.
                running.sendThread.execute { running.sendNotification(id, payload) }
                return
            }
            synchronized(earlyNotifications) {
                earlyNotifications.removeAll { it.first == id }
                earlyNotifications.addLast(id to payload)
            }
            start(context)
        }

        /** Hands a notification removal to the service. */
        fun deliverNotificationRemoved(context: Context, id: String) {
            if (blockedReason(context) != null) return
            val running = instance
            if (running != null) {
                running.sendThread.execute { running.sendNotificationRemoved(id) }
                return
            }
            start(context)
        }

        /** Starts the service, so it connects to the computer. */
    /**
     * The kill switch, on the phone.
     *
     * Off means dormant: the service stops, the connection is closed, and
     * nothing is forwarded. The choice is remembered, so the phone stays off
     * until the user turns it back on - across a restart too.
     */
    fun setEnabled(context: Context, enabled: Boolean) {
        val settings = CompanionSettings(context)
        settings.enabled = enabled
        if (enabled) {
            Log.i(TAG, "switched on")
            start(context)
        } else {
            Log.i(TAG, "switched off")
            synchronized(earlyNotifications) { earlyNotifications.clear() }
            Status.state = "Off"
            instance?.goDormant()
        }
    }

        /**
         * Starts the service, unless the kill switch says this phone is off.
         *
         * A dormant phone does not run the service at all: no connection, no
         * foreground notification, nothing a user could mistake for "working".
         */
        fun start(context: Context) {
            blockedReason(context)?.let { reason ->
                Log.i(TAG, "not starting: $reason")
                return
            }
            val intent = Intent(context, CompanionService::class.java).apply {
                action = ACTION_CONNECT
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.w(TAG, "could not start the service: ${e.message}")
            }
        }

        /**
         * Hands the clipboard to the service, starting it if it is not
         * running yet. False when it was not taken; [blockedReason] says why.
         */
        fun deliverClipboard(context: Context, text: String): Boolean {
            if (blockedReason(context) != null) return false
            val running = instance
            if (running != null) {
                // The Send Text and Paste buttons call this from the UI thread,
                // and a socket write there throws NetworkOnMainThreadException
                // and drops the connection. Sends run on the send thread.
                running.sendThread.execute { running.send(text) }
                return true
            }
            val intent = Intent(context, CompanionService::class.java)
                .putExtra(EXTRA_CLIPBOARD, text)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.w(TAG, "could not start the service: ${e.message}")
                return false
            }
            return true
        }

        /**
         * Hands one shared file to the service, starting it if it is not
         * running yet. Used by ShareReceiver so the file transfer runs on the
         * send thread and outlives the transparent share activity.
         */
        fun deliverSendFile(context: Context, uri: android.net.Uri) {
            if (blockedReason(context) != null) return
            val running = instance
            if (running != null) {
                running.fileThread.execute {
                    deliverSendFileNow(context, uri)
                }
                return
            }
            // Attach the URI to both data and clipData with a read grant so the
            // background service can open the content:// URI after ShareReceiver
            // finishes. Without this, Android revokes the transient permission
            // and openInputStream throws SecurityException.
            val intent = Intent(context, CompanionService::class.java).apply {
                action = ACTION_SEND_FILE
                data = uri
                clipData = ClipData.newRawUri("shared_file", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.w(TAG, "could not start the service: ${e.message}")
            }
        }

        /**
         * Sends one shared file on the file thread with a stable transfer ID so
         * the ongoing status-bar notification, cancel action, and transfer
         * history all work for share-sheet sends (mirrors MainActivity.startSend).
         */
        private fun deliverSendFileNow(context: Context, uri: android.net.Uri) {
            val id = System.nanoTime()
            val transferWireId = "send_$id"
            var name = "file"
            var size = 0L
            // This runs on a pool thread, so an uncaught provider error would
            // take the whole process down - a share whose read grant was
            // revoked must fail one transfer, not the app.
            try {
                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val n = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    val s = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (cursor.moveToFirst()) {
                        if (n != -1) cursor.getString(n)?.let { name = it }
                        if (s != -1) size = cursor.getLong(s)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "share-sheet send could not read $uri: ${e.message}")
                return
            }
            CompanionService.sendFile(
                context = context,
                uri = uri,
                transferId = transferWireId,
                onProgress = { p ->
                    LiveTransfers.progress(transferWireId, (size * p.toLong()).coerceAtMost(size))
                },
                onComplete = { success, error ->
                    if (success) {
                        FileHistory(context).add(
                            SharedFileEntry(
                                id = "sent-$id",
                                name = name,
                                direction = Direction.Sent,
                                sizeBytes = size,
                                timestamp = System.currentTimeMillis(),
                                uri = uri.toString(),
                            )
                        )
                    } else if (error == CompanionService.CANCELLED) {
                        // Cancelled transfers leave no history row.
                    } else {
                        Log.w(TAG, "share-sheet send failed for $name: $error")
                    }
                },
            )
        }

        /** Manually re-establishes the connection to the computer. */
        fun reconnect(context: Context) {
            val running = instance
            if (running != null) {
                running.redial()
            } else {
                start(context)
            }
        }

        /** Cancels a transfer by id, from the computer or the phone. */
        fun cancelTransfer(context: Context, id: String) {
            instance?.fileThread?.execute { instance?.cancelTransferHere(id) }
        }

        private fun showTransferNotification(instance: CompanionService, id: String, force: Boolean = false) {
            val t = LiveTransfers.get(id) ?: return
            val now = System.currentTimeMillis()
            if (!force && now - (instance.notifiedAt[id] ?: 0L) < 500L) return
            instance.notifiedAt[id] = now
            val receiving = t.direction == LiveTransfers.Direction.Receiving
            val percent = t.progress?.let { (it * 100).toInt() }
            val cancel = PendingIntent.getService(
                instance,
                transferNotificationId(id),
                Intent(instance, CompanionService::class.java)
                    .setAction(ACTION_CANCEL_TRANSFER)
                    .putExtra(EXTRA_TRANSFER_ID, id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val open = PendingIntent.getActivity(
                instance,
                4,
                Intent(instance, com.aplusconnect.companion.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val title = (if (receiving) "Receiving " else "Sending ") + t.name
            val text = buildString {
                if (percent != null) append("$percent% · ")
                append(com.aplusconnect.companion.ui.humanBytes(t.doneBytes))
                if (t.totalBytes > 0) append(" of ").append(com.aplusconnect.companion.ui.humanBytes(t.totalBytes))
                val speed = t.speed(now)
                if (speed > 0) append(" · ").append(com.aplusconnect.companion.ui.humanBytes(speed)).append("/s")
            }
            val notification = Notification.Builder(instance, TRANSFER_CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(if (receiving) android.R.drawable.stat_sys_download else android.R.drawable.stat_sys_upload)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(100, percent ?: 0, percent == null)
                .setContentIntent(open)
                .addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(instance, android.R.drawable.ic_menu_close_clear_cancel),
                        "Cancel",
                        cancel,
                    ).build()
                )
                .build()
            try {
                instance.getSystemService(NotificationManager::class.java)?.notify(transferNotificationId(id), notification)
            } catch (e: SecurityException) {
                // The usual cause is a missing POST_NOTIFICATIONS grant; say so
                // instead of failing blind.
                Log.w(TAG, "transfer notification blocked: ${e.message}")
            }
        }

        private fun finishTransferNotification(instance: CompanionService, id: String, title: String, text: String, openUri: String? = null, mime: String? = null, icon: Int? = null) {
            instance.notifiedAt.remove(id)
            val manager = instance.getSystemService(NotificationManager::class.java) ?: return
            val tap = if (openUri != null) {
                val view = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(android.net.Uri.parse(openUri), mime?.ifEmpty { null } ?: "*/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                PendingIntent.getActivity(instance, transferNotificationId(id), view, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            } else null
            val builder = Notification.Builder(instance, TRANSFER_CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(icon ?: if (openUri != null) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
            if (tap != null) builder.setContentIntent(tap)
            try {
                manager.notify(transferNotificationId(id), builder.build())
            } catch (e: SecurityException) {
                Log.w(TAG, "transfer notification blocked: ${e.message}")
            }
        }

        private fun transferNotificationId(id: String): Int = TRANSFER_NOTIFICATION_BASE + (id.hashCode() and 0xFFFF)

        /** Disconnects and stops the background service. */
        fun stop(context: Context) {
            val running = instance ?: return
            running.shutDown("Stopped")
            running.stopSelf()
        }

        /**
         * Forgets the computer and hangs up on it.
         *
         * The connection goes first: one that is still being made could
         * otherwise save the pairing again right after it was cleared.
         */
        fun forgetPairing(context: Context) {
            stop(context)
            synchronized(earlyNotifications) { earlyNotifications.clear() }
            CompanionSettings(context).forget()
        }

        /** Streams a chosen file to the PC's Downloads directory over TLS. */
        fun sendFile(
            context: Context,
            uri: android.net.Uri,
            transferId: String = "",
            onProgress: (Float) -> Unit,
            onComplete: (Boolean, String?) -> Unit
        ) {
            val cr = context.contentResolver
            var fileName = "file_${System.currentTimeMillis()}"
            var fileSize = 0L
            val mimeType = cr.getType(uri) ?: "application/octet-stream"

            try {
                cr.query(uri, null, null, null, null)?.use { cursor ->
                    val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    val sizeIndex = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (cursor.moveToFirst()) {
                        if (nameIndex != -1) cursor.getString(nameIndex)?.let { fileName = it }
                        if (sizeIndex != -1) fileSize = cursor.getLong(sizeIndex)
                    }
                }
            } catch (e: Exception) {
                // A provider that cannot be queried still streams; only the
                // name and the size in the header are lost.
            }

            stream("file", fileName, fileSize, mimeType, { cr.openInputStream(uri) }, onProgress, onComplete, transferId)
        }

        /**
         * Streams a file from the phone's storage to the PC.
         *
         * Used by the file browser, where the file has a real path and no
         * content provider is involved.
         */
        fun sendFile(
            context: Context,
            file: java.io.File,
            mime: String,
            transferId: String = "",
            onProgress: (Float) -> Unit,
            onComplete: (Boolean, String?) -> Unit
        ) {
            stream(
                "file",
                file.name,
                file.length(),
                mime.ifEmpty { "application/octet-stream" },
                { java.io.FileInputStream(file) },
                onProgress,
                onComplete,
                transferId,
            )
        }

        /** The one place a file becomes file-start/chunk/done on the wire. */
        private fun stream(
            idPrefix: String,
            fileName: String,
            fileSize: Long,
            mimeType: String,
            open: () -> java.io.InputStream?,
            onProgress: (Float) -> Unit,
            onComplete: (Boolean, String?) -> Unit,
            transferIdOverride: String = "",
        ) {
            val active = instance?.client
            val inst = instance
            if (active == null || !active.isReady || inst == null) {
                onComplete(false, "Not connected to PC")
                return
            }

            Thread {
                val transferId = transferIdOverride.ifEmpty {
                    "${idPrefix}_${UUID.randomUUID().toString().take(8)}"
                }
                try {
                    val inputStream = open() ?: throw Exception("Could not open file")

                    LiveTransfers.start(transferId, fileName, LiveTransfers.Direction.Sending, fileSize)
                    CompanionService.showTransferNotification(inst, transferId, force = true)

                    if (!active.sendFileStart(transferId, fileName, fileSize, mimeType)) {
                        inputStream.close()
                        LiveTransfers.finish(transferId)
                        CompanionService.finishTransferNotification(inst, transferId, "Couldn't send $fileName", "PC rejected file transfer")
                        onComplete(false, "PC rejected file transfer")
                        return@Thread
                    }

                    val buffer = ByteArray(128 * 1024)
                    var bytesRead: Int
                    var totalSent = 0L
                    var chunkIndex = 0

                    while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                        if (LiveTransfers.isCancelled(transferId)) {
                            inputStream.close()
                            LiveTransfers.finish(transferId)
                            CompanionService.finishTransferNotification(inst, transferId, "Cancelled $fileName", "You cancelled it")
                            onComplete(false, CANCELLED)
                            return@Thread
                        }
                        val chunkBase64 = android.util.Base64.encodeToString(
                            buffer,
                            0,
                            bytesRead,
                            android.util.Base64.NO_WRAP
                        )
                        if (!active.sendFileChunk(transferId, chunkIndex++, chunkBase64)) {
                            LiveTransfers.finish(transferId)
                            CompanionService.finishTransferNotification(inst, transferId, "Couldn't send $fileName", "Connection broke while sending")
                            onComplete(false, "Connection broke while sending")
                            return@Thread
                        }
                        totalSent += bytesRead
                        LiveTransfers.progress(transferId, totalSent)
                        CompanionService.showTransferNotification(inst, transferId)
                        val progress = if (fileSize > 0) totalSent.toFloat() / fileSize else 0f
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            onProgress(progress)
                        }
                    }
                    inputStream.close()

                    active.sendFileDone(transferId)
                    // The file is on the computer, so the ongoing "Sending ..."
                    // has to become a real result. Without this it stays in the
                    // shade for as long as the service lives.
                    LiveTransfers.finish(transferId)
                    CompanionService.finishTransferNotification(
                        inst,
                        transferId,
                        "Sent $fileName",
                        if (fileSize > 0) com.aplusconnect.companion.ui.humanBytes(fileSize) else "Sent to the computer",
                        icon = android.R.drawable.stat_sys_upload_done,
                    )
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        onProgress(1f)
                        onComplete(true, null)
                    }
                } catch (e: Exception) {
                    LiveTransfers.finish(transferId)
                    CompanionService.finishTransferNotification(inst, transferId, "Couldn't send $fileName", e.message ?: "unknown error")
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        onComplete(false, e.message)
                    }
                }
            }.start()
        }
    }
}
