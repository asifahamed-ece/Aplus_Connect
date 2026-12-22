package com.aplusconnect.companion.net

/**
 * What one connection attempt identifies itself with.
 *
 * @property offers true when pairing: [secret] is new and goes to the computer
 *   together with [code]. False for a paired phone, which only proves [secret]
 *   and has no business sending a code.
 */
data class Dial(val secret: String, val code: String, val offers: Boolean)

/** What the phone does after an attempt that failed. */
enum class AfterFailure(val status: String) {
    Retry("Disconnected · retrying"),

    /** A new code was refused, but the pairing from before still stands. */
    RetryOldPairing("New code not accepted · retrying the old pairing"),

    /**
     * The computer cancels its code after five wrong ones, so sending a refused
     * code again could use up the one the user is about to type.
     */
    CodeRefused("Pairing code not accepted · get a new one on the computer"),

    /** The computer has forgotten this phone, or is not the one it paired with. */
    NotRecognised("The computer doesn't recognise this phone · pair again");

    /** Whether the phone may dial again without the user. */
    val redials: Boolean
        get() = this == Retry || this == RetryOldPairing

    companion object {
        /** Whether [status] says that only the user can go on, by pairing. */
        fun needsPairing(status: String): Boolean = values().any { !it.redials && it.status == status }
    }
}
