package com.aplusconnect.companion.data

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.aplusconnect.companion.net.CompanionClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which secret the phone dials with, and which outcomes change it. */
class PairingSettingsTest {

    private val settings = CompanionSettings(
        object : ContextWrapper(null) {
            private val prefs = MemoryPrefs()
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
    )

    private val refusedCode = "${CompanionClient.REASON_REFUSED}: bad-code"
    private val refusedProof = "${CompanionClient.REASON_REFUSED}: auth-failed"

    private fun pairedWith(secret: String) {
        settings.requestPairing("111111")
        settings.secretAccepted(secret, "111111")
    }

    @Test
    fun `an accepted secret is the one every later dial proves`() {
        pairedWith("first")
        assertEquals("first", settings.sharedSecret)
        assertEquals("first", settings.dialSecret)
    }

    @Test
    fun `a new code asks for a new secret and keeps the old one meanwhile`() {
        pairedWith("first")
        settings.requestPairing("222222")

        assertEquals("a fresh pairing must send a new secret", "", settings.dialSecret)
        assertEquals("first", settings.sharedSecret)
    }

    @Test
    fun `a refused new code goes back to the working secret`() {
        pairedWith("first")
        // The computer says auth-failed, not bad-code, to a phone it knows.
        for (reason in listOf(refusedCode, refusedProof)) {
            settings.requestPairing("999999")
            settings.dialFailed(usedSecret = "", usedCode = "999999", reason = reason)
            assertEquals("first", settings.dialSecret)
        }
    }

    @Test
    fun `a dropped pairing is tried again with the code`() {
        // The computer may have accepted and stored a secret the phone never
        // got to keep. Only another round with the code can agree on one.
        pairedWith("first")
        settings.requestPairing("222222")
        settings.dialFailed(usedSecret = "", usedCode = "222222", reason = "Connection reset")
        assertEquals("", settings.dialSecret)

        settings.secretAccepted("second", "222222")
        assertEquals("second", settings.dialSecret)
    }

    @Test
    fun `bad-code does not cost the phone its secret`() {
        pairedWith("first")
        settings.dialFailed(usedSecret = "first", usedCode = "111111", reason = refusedCode)
        assertEquals("first", settings.sharedSecret)
    }

    @Test
    fun `a refused proof forgets the secret that was refused, and no other`() {
        pairedWith("second")
        settings.dialFailed(usedSecret = "first", usedCode = "000000", reason = refusedProof)
        assertEquals("a late refusal of an older secret", "second", settings.sharedSecret)

        settings.dialFailed(usedSecret = "second", usedCode = "111111", reason = refusedProof)
        assertEquals("", settings.sharedSecret)
    }

    @Test
    fun `a refusal of the previous code leaves the new request alone`() {
        pairedWith("first")
        settings.requestPairing("222222")
        settings.requestPairing("333333")
        settings.dialFailed(usedSecret = "", usedCode = "222222", reason = refusedCode)
        assertEquals("", settings.dialSecret)
    }

    @Test
    fun `forgetting leaves nothing to reconnect with`() {
        settings.host = "192.168.1.2"
        settings.pcName = "laptop"
        settings.deviceId = "phone-1"
        settings.remember("pc-1", "AB")
        pairedWith("first")
        settings.requestPairing("222222")

        settings.forget()

        assertNull(settings.pairing)
        assertEquals("", settings.sharedSecret)
        assertEquals("", settings.pairingCode)
        assertEquals("", settings.host)
        assertEquals("Computer", settings.pcName)
        assertFalse(settings.isPaired)
        assertTrue("the phone is still the same phone", settings.deviceId == "phone-1")

        settings.requestPairing("333333")
        assertEquals("", settings.dialSecret)
    }

    /** SharedPreferences in memory: the android.jar here has no real one. */
    private class MemoryPrefs : SharedPreferences {
        private val values = HashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = values
        override fun getString(key: String, def: String?) = values[key] as String? ?: def
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, def: MutableSet<String>?) = values[key] as MutableSet<String>? ?: def
        override fun getInt(key: String, def: Int) = values[key] as Int? ?: def
        override fun getLong(key: String, def: Long) = values[key] as Long? ?: def
        override fun getFloat(key: String, def: Float) = values[key] as Float? ?: def
        override fun getBoolean(key: String, def: Boolean) = values[key] as Boolean? ?: def
        override fun contains(key: String) = key in values
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit() = object : SharedPreferences.Editor {
            private val changes = ArrayList<() -> Unit>()
            private fun change(block: () -> Unit) = apply { changes.add(block) }

            override fun putString(key: String, value: String?) = change { values[key] = value }
            override fun putStringSet(key: String, value: MutableSet<String>?) = change { values[key] = value }
            override fun putInt(key: String, value: Int) = change { values[key] = value }
            override fun putLong(key: String, value: Long) = change { values[key] = value }
            override fun putFloat(key: String, value: Float) = change { values[key] = value }
            override fun putBoolean(key: String, value: Boolean) = change { values[key] = value }
            override fun remove(key: String) = change { values.remove(key) }
            override fun clear() = change { values.clear() }
            override fun commit(): Boolean { changes.forEach { it() }; return true }
            override fun apply() { commit() }
        }
    }
}
