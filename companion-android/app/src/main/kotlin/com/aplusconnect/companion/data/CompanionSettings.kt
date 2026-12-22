package com.aplusconnect.companion.data

import android.content.Context
import android.content.SharedPreferences
import com.aplusconnect.companion.net.AfterFailure
import com.aplusconnect.companion.net.CompanionClient
import com.aplusconnect.companion.net.Dial
import com.aplusconnect.companion.protocol.Pairing
import com.aplusconnect.companion.protocol.Protocol
import org.json.JSONObject

/** One item in the phone's synced clipboard history. */
data class ClipHistoryEntry(
    val id: String,
    val text: String,
    val direction: String, // "phone_to_pc" or "pc_to_phone"
    val timestamp: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("text", text)
        .put("dir", direction)
        .put("ts", timestamp)

    companion object {
        fun fromJson(obj: JSONObject): ClipHistoryEntry = ClipHistoryEntry(
            id = obj.optString("id"),
            text = obj.optString("text"),
            direction = obj.optString("dir"),
            timestamp = obj.optLong("ts"),
        )
    }
}

/**
 * What the phone remembers about the computer it is paired with.
 *
 * The pairing is the computer's stable id and the fingerprint of its
 * certificate. After the first successful handshake both are stored, and
 * every later connection must present the same certificate.
 */
class CompanionSettings(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("companion", Context.MODE_PRIVATE)

    var host: String
        get() = prefs.getString(KEY_HOST, "") ?: ""
        set(value) = prefs.edit().putString(KEY_HOST, value).apply()

    var port: Int
        get() = prefs.getInt(KEY_PORT, 24443)
        set(value) = prefs.edit().putInt(KEY_PORT, value).apply()

    /** The one time code the computer showed when pairing. */
    var pairingCode: String
        get() = prefs.getString(KEY_CODE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CODE, value).apply()

    var deviceId: String
        get() = prefs.getString(KEY_DEVICE_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DEVICE_ID, value).apply()

    /** Optional custom device name chosen by the user. */
    /**
     * The kill switch.
     *
     * Off means this phone is dormant: it does not dial the computer, nothing
     * is forwarded, and the keyboard's clipboard broadcasts are ignored.
     * Remembered, so a phone left off stays off across a restart - a switch
     * that reset itself would be worse than no switch at all.
     */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DEVICE_NAME, value).apply()

    /**
     * The computer's name from the pairing QR code, so the UI can say
     * "Connected to shadow-laptop" instead of "Computer".
     */
    var pcName: String
        get() = prefs.getString(KEY_PC_NAME, "Computer") ?: "Computer"
        set(value) = prefs.edit().putString(KEY_PC_NAME, value).apply()

    /**
     * The secret this phone shares with the computer, used to prove on every
     * later connection that it is the same phone. It is sent once, during the
     * pairing, and never again.
     */
    var sharedSecret: String
        get() = prefs.getString(KEY_SECRET, "") ?: ""
        set(value) = prefs.edit().putString(KEY_SECRET, value).apply()

    /**
     * The folder the user picked for files received from the computer, as a
     * document tree the app keeps a permission for. Empty means the app's own
     * downloads folder.
     */
    var downloadFolderUri: String
        get() = prefs.getString(KEY_DOWNLOAD_FOLDER, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DOWNLOAD_FOLDER, value).apply()

    /** True once the phone has been paired and holds the secret. */
    val isPaired: Boolean
        get() = sharedSecret.isNotEmpty()

    /**
     * The user gave a new pairing code, so the next connection pairs with it.
     *
     * Holding a secret already must not prevent that: the computer may have
     * forgotten this phone, or hold a secret from a pairing whose answer never
     * arrived, and it only learns a new one when it is sent with a valid code.
     */
    fun requestPairing(code: String) {
        offered = null
        prefs.edit()
            .putString(KEY_CODE, code)
            .putBoolean(KEY_PAIRING_REQUESTED, code.isNotEmpty())
            .apply()
    }

    /**
     * What to dial with, or null when only the user can go on, by pairing.
     *
     * A code goes out only for the pairing the user asked for. Until that has
     * an answer the same new secret is offered on every attempt: if the
     * computer did accept it and the answer was lost, it recognises the secret
     * although the code is used up by then.
     */
    fun nextDial(): Dial? {
        if (prefs.getBoolean(KEY_PAIRING_REQUESTED, false)) {
            val code = pairingCode
            val offer = offered?.takeIf { it.code == code }
                ?: Dial(newSecret(), code, offers = true).also { offered = it }
            return offer
        }
        return sharedSecret.takeIf { it.isNotEmpty() }?.let { Dial(it, code = "", offers = false) }
    }

    /** The computer accepted the pairing made with [dial]. */
    fun pairingAccepted(dial: Dial) {
        sharedSecret = dial.secret
        endPairingRequest(dial)
    }

    /** A dial ended: updates what the phone remembers, and says what is next. */
    fun dialFailed(dial: Dial, reason: String): AfterFailure {
        val refused = reason.startsWith(CompanionClient.REASON_REFUSED)
        if (dial.offers) {
            // No answer leaves the request standing, so it is tried again.
            if (!refused) return AfterFailure.Retry
            endPairingRequest(dial)
            return if (sharedSecret.isEmpty()) AfterFailure.CodeRefused else AfterFailure.RetryOldPairing
        }
        if (listOf("auth-failed", "fingerprint", "cert").any { reason.contains(it) }) {
            // The computer does not accept this secret any more. Only the one
            // it refused is forgotten; a newer pairing may have replaced it.
            if (sharedSecret == dial.secret) prefs.edit().remove(KEY_SECRET).apply()
            return AfterFailure.NotRecognised
        }
        // Said to a phone the computer has no record of. The secret stays: this
        // alone is no proof that it is worthless.
        if (refused && reason.contains(Protocol.REASON_BAD_CODE)) return AfterFailure.NotRecognised
        return AfterFailure.Retry
    }

    /** Unless the user has entered another code since. */
    private fun endPairingRequest(dial: Dial) {
        if (pairingCode != dial.code) return
        offered = null
        prefs.edit().remove(KEY_PAIRING_REQUESTED).apply()
    }

    private fun newSecret(): String {
        val bytes = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        return java.util.Base64.getEncoder().encodeToString(bytes)
    }

    /** The paired computer, or null when this phone is not paired yet. */
    var pairing: Pairing?
        get() {
            val pcId = prefs.getString(KEY_PC_ID, null) ?: return null
            val fingerprint = prefs.getString(KEY_FINGERPRINT, null) ?: return null
            return Pairing(pcId, fingerprint)
        }
        set(value) {
            val editor = prefs.edit()
            if (value == null) {
                editor.remove(KEY_PC_ID).remove(KEY_FINGERPRINT)
            } else {
                editor.putString(KEY_PC_ID, value.pcId)
                editor.putString(KEY_FINGERPRINT, value.fingerprint)
            }
            editor.apply()
        }

    /** Remembers the computer after the first handshake. */
    fun remember(pcId: String, fingerprint: String) {
        pairing = Pairing(pcId, fingerprint)
    }

    /**
     * Forgets the computer: who it is, where it is, and the secret and code
     * shared with it. Without the address the phone has nothing to dial, so it
     * waits for a new QR code instead of pairing itself again.
     */
    fun forget() {
        offered = null
        prefs.edit()
            .remove(KEY_PC_ID)
            .remove(KEY_FINGERPRINT)
            .remove(KEY_PC_NAME)
            .remove(KEY_HOST)
            .remove(KEY_SECRET)
            .remove(KEY_CODE)
            .remove(KEY_PAIRING_REQUESTED)
            .apply()
    }

    /**
     * Reads and parses the clipboard history. Up to 50 clips of any length, so
     * call it off the UI thread, and only when [historyVersion] has moved.
     */
    fun historySnapshot(): ClipHistorySnapshot {
        val version: Int
        val raw: String?
        synchronized(historyLock) {
            version = historyVersion
            raw = prefs.getString(KEY_HISTORY, null)
        }
        return ClipHistorySnapshot(version, ClipHistoryRules.decode(raw))
    }

    fun addHistory(entry: ClipHistoryEntry) {
        synchronized(historyLock) {
            val current = ClipHistoryRules.decode(prefs.getString(KEY_HISTORY, null))
            val next = ClipHistoryRules.add(current, entry) ?: return
            prefs.edit().putString(KEY_HISTORY, ClipHistoryRules.encode(next)).apply()
            historyVersion++
        }
    }

    /** Clears the history and returns the empty state, ready to show. */
    fun clearHistory(): ClipHistorySnapshot = synchronized(historyLock) {
        prefs.edit().remove(KEY_HISTORY).apply()
        ClipHistorySnapshot(++historyVersion, emptyList())
    }

    /** Appearance: "system", "light" or "dark". Local to the phone; no protocol change. */
    var themeMode: String
        get() = prefs.getString(KEY_THEME, "system") ?: "system"
        set(value) = prefs.edit().putString(KEY_THEME, value).apply()

    /** Swaps glass for solid surfaces (DESIGN.md §5.3). */
    var reduceTransparency: Boolean
        get() = prefs.getBoolean(KEY_REDUCE_TRANSPARENCY, false)
        set(value) = prefs.edit().putBoolean(KEY_REDUCE_TRANSPARENCY, value).apply()

    /** Settings > Bar transparency, 0 (solid) to 100 (clearest). Local to the phone. */
    var barClarity: Int
        get() = prefs.getInt(KEY_BAR_CLARITY, 60).coerceIn(0, 100)
        set(value) = prefs.edit().putInt(KEY_BAR_CLARITY, value.coerceIn(0, 100)).apply()

    /** In-app reduce motion, on top of the system animator scale (DESIGN.md §6.3). */
    var reduceMotion: Boolean
        get() = prefs.getBoolean(KEY_REDUCE_MOTION, false)
        set(value) = prefs.edit().putBoolean(KEY_REDUCE_MOTION, value).apply()

    /**
     * The Clipboard sync switch, remembered. Before step 4 the switch lived
     * only in memory and reset on every launch.
     */
    var clipboardSync: Boolean
        get() = prefs.getBoolean(KEY_CLIPBOARD_SYNC, true)
        set(value) = prefs.edit().putBoolean(KEY_CLIPBOARD_SYNC, value).apply()

    companion object {
        /**
         * The new secret of a pairing that has no answer yet. In memory only:
         * it is saved once the computer accepts it. Shared, because the
         * activity and the service each have their own CompanionSettings.
         */
        @Volatile
        private var offered: Dial? = null

        /**
         * Shared by every instance: the service and the UI each have their own,
         * over the same stored history.
         */
        private val historyLock = Any()

        /** Bumped whenever the clipboard history changes, so the UI re-reads it. */
        @Volatile
        var historyVersion: Int = 0
            private set

        private const val KEY_HOST = "host"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_PORT = "port"
        private const val KEY_CODE = "code"
        private const val KEY_PAIRING_REQUESTED = "pairing_requested"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_SECRET = "shared_secret"
        private const val KEY_DOWNLOAD_FOLDER = "download_folder"
        private const val KEY_PC_ID = "pc_id"
        private const val KEY_FINGERPRINT = "fingerprint"
        private const val KEY_HISTORY = "clip_history"
        private const val KEY_THEME = "theme_mode"
        private const val KEY_REDUCE_TRANSPARENCY = "reduce_transparency"
        private const val KEY_REDUCE_MOTION = "reduce_motion"
        private const val KEY_BAR_CLARITY = "bar_clarity"
        private const val KEY_CLIPBOARD_SYNC = "clipboard_sync"
        private const val KEY_PC_NAME = "pc_name"
    }
}
