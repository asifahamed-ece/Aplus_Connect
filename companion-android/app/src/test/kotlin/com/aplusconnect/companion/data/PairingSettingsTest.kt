package com.aplusconnect.companion.data

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.aplusconnect.companion.net.AfterFailure
import com.aplusconnect.companion.net.CompanionClient
import com.aplusconnect.companion.net.Dial
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

    private fun dial() = settings.nextDial()!!

    /** Pairs with [code] and returns the secret agreed on. */
    private fun pair(code: String = "111111"): String {
        settings.requestPairing(code)
        val dial = dial()
        settings.pairingAccepted(dial)
        return dial.secret
    }

    @Test
    fun `a new secret is saved only once accepted`() {
        settings.requestPairing("111111")
        val dial = dial()
        assertTrue(dial.offers)
        assertEquals(32, java.util.Base64.getDecoder().decode(dial.secret).size)
        assertEquals("", settings.sharedSecret)

        settings.pairingAccepted(dial)
        assertEquals(dial.secret, settings.sharedSecret)
    }

    @Test
    fun `a used code is never sent again`() {
        val secret = pair("111111")
        // An ordinary drop: dial again, proving the secret, without the code.
        assertEquals(Dial(secret, code = "", offers = false), dial())
        assertEquals(AfterFailure.Retry, settings.dialFailed(dial(), "Connection reset"))
        assertEquals(Dial(secret, code = "", offers = false), dial())
    }

    @Test
    fun `a refused first pairing waits for the user`() {
        // The computer cancels its code after five wrong ones.
        settings.requestPairing("999999")
        val next = settings.dialFailed(dial(), refusedCode)

        assertEquals(AfterFailure.CodeRefused, next)
        assertFalse(next.redials)
        assertNull("the refused code would go out again", settings.nextDial())

        settings.requestPairing("222222")
        assertEquals("222222", dial().code)
    }

    @Test
    fun `a refused new code goes back to the working secret`() {
        val secret = pair()
        // The computer says auth-failed, not bad-code, to a phone it knows.
        for (reason in listOf(refusedCode, refusedProof)) {
            settings.requestPairing("999999")
            assertTrue("a pairing must offer a new secret", dial().offers)
            assertEquals("the old one stays meanwhile", secret, settings.sharedSecret)

            assertTrue(settings.dialFailed(dial(), reason).redials)
            assertEquals(Dial(secret, code = "", offers = false), dial())
        }
    }

    @Test
    fun `a pairing without an answer offers the same secret again`() {
        // The computer may have accepted it, which uses up the code: then only
        // this very secret still identifies the phone.
        settings.requestPairing("222222")
        val first = dial()
        assertEquals(AfterFailure.Retry, settings.dialFailed(first, "Connection reset"))
        assertEquals(first, dial())

        settings.requestPairing("222222")
        assertNotEquals("a pairing the user starts over is a new one", first.secret, dial().secret)
    }

    @Test
    fun `bad-code to a paired phone keeps the secret but waits`() {
        val secret = pair()
        val next = settings.dialFailed(dial(), refusedCode)
        assertEquals(AfterFailure.NotRecognised, next)
        assertFalse(next.redials)
        assertEquals(secret, settings.sharedSecret)
    }

    @Test
    fun `a refused proof forgets the secret that was refused, and no other`() {
        pair("111111")
        val old = dial()
        val newer = pair("222222")
        settings.dialFailed(old, refusedProof)
        assertEquals("a late refusal of an older secret", newer, settings.sharedSecret)

        assertFalse(settings.dialFailed(dial(), refusedProof).redials)
        assertEquals("", settings.sharedSecret)
        assertNull("the used code would go out again", settings.nextDial())
    }

    @Test
    fun `a refusal of the previous code leaves the new request alone`() {
        settings.requestPairing("222222")
        val old = dial()
        settings.requestPairing("333333")
        settings.dialFailed(old, refusedCode)
        assertEquals("333333", dial().code)
    }

    @Test
    fun `forgetting leaves nothing to reconnect with`() {
        settings.host = "192.168.1.2"
        settings.pcName = "laptop"
        settings.deviceId = "phone-1"
        settings.remember("pc-1", "AB")
        pair()
        settings.requestPairing("222222")

        settings.forget()

        assertNull(settings.pairing)
        assertEquals("", settings.sharedSecret)
        assertEquals("", settings.pairingCode)
        assertEquals("", settings.host)
        assertEquals("Computer", settings.pcName)
        assertFalse(settings.isPaired)
        assertTrue("the phone is still the same phone", settings.deviceId == "phone-1")
        assertNull(settings.nextDial())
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
