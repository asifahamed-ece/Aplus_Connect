package com.aplusconnect.companion.clip

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import com.aplusconnect.companion.protocol.ClipboardPayloads
import com.aplusconnect.companion.service.CompanionService

/**
 * A transparent window whose only job is to take focus for a moment.
 *
 * The platform grants clipboard access to "the default keyboard or the app that
 * has focus", and the check is on the uid, so any window of ours being focused
 * is enough. The activity reads the clipboard in `onWindowFocusChanged` and
 * closes immediately - the user sees nothing.
 */
class ClipboardReadActivity : Activity() {

    private var read = false
    private val handler = Handler(Looper.getMainLooper())
    private val safetyTimeout = Runnable {
        if (!read) {
            Log.w(TAG, "reader timed out waiting for focus")
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyNoAnimation()

        window.setBackgroundDrawable(null)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        )

        handler.postDelayed(safetyTimeout, 1000L)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || read) return
        read = true
        handler.removeCallbacks(safetyTimeout)

        val payload = readClipboard()
        if (payload != null) {
            Log.i(TAG, "read ${payload.text.length} characters")
            if (!CompanionService.deliverClipboard(this, payload.text)) {
                val reason = CompanionService.blockedReason(this) ?: "Couldn't reach the computer"
                Toast.makeText(applicationContext, "A+ Connect: $reason", Toast.LENGTH_SHORT).show()
            }
        }
        finish()
    }

    override fun finish() {
        super.finish()
        applyNoAnimation()
    }

    override fun onDestroy() {
        handler.removeCallbacks(safetyTimeout)
        super.onDestroy()
    }

    private fun applyNoAnimation() {
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    /** The clipboard content, or null when there is none or it cannot be read. */
    private fun readClipboard(): com.aplusconnect.companion.protocol.ClipboardPayload? = try {
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = manager.primaryClip
        if (clip == null || clip.itemCount == 0) {
            null
        } else {
            ClipboardPayloads.build(clip.getItemAt(0).coerceToText(this).toString())
        }
    } catch (e: Exception) {
        Log.w(TAG, "could not read the clipboard: ${e.message}")
        null
    }

    companion object {
        const val TAG = "AplusConnect"

        /** Raises the transparent reader. */
        fun request(context: Context) {
            val intent = Intent(context, ClipboardReadActivity::class.java)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                )
            try {
                context.startActivity(intent)
            } catch (e: Exception) {
                Log.w(TAG, "could not raise the reader: ${e.message}")
            }
        }
    }
}
