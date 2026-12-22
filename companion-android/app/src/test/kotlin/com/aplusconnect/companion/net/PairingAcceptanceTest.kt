package com.aplusconnect.companion.net

import com.aplusconnect.companion.protocol.FrameCodec
import com.aplusconnect.companion.protocol.Handshake
import com.aplusconnect.companion.protocol.Protocol
import com.aplusconnect.companion.protocol.ProtocolMessage
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * When a freshly made pairing secret counts.
 *
 * The real client talks TLS to a stand-in computer here. The phone used to
 * save the secret as it was sent, so a refused pairing left it holding one the
 * computer had never stored, and every later connection was refused too.
 */
class PairingAcceptanceTest {

    /** What the service would have been told, in order. */
    private class Phone(port: Int, secret: String = SECRET, offers: Boolean = true) {
        val secrets = CopyOnWriteArrayList<String>()
        val paired = CopyOnWriteArrayList<String>()
        val ready = CountDownLatch(1)
        val closed = CountDownLatch(1)

        @Volatile
        var closeReason = ""

        val client = CompanionClient(
            host = "127.0.0.1",
            port = port,
            deviceId = "phone-1",
            deviceName = "Phone",
            code = "123456",
            pairing = null,
            sharedSecret = secret,
            offerSecret = offers,
            onSecretAccepted = { secrets.add(secret) },
            onPaired = { pcId, _, _ -> if (pcId.isNotEmpty()) paired.add(pcId) },
            onReady = { ready.countDown() },
            onClosed = { closeReason = it; closed.countDown() },
        ).also { it.connect() }

        fun awaitClosed() = assertTrue("the client never ended", closed.await(5, TimeUnit.SECONDS))
    }

    /** A computer that reads one hello and answers it with [answer]. */
    private fun computer(answer: (Socket, ProtocolMessage) -> Unit): ServerSocket {
        val server = tls.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        Thread {
            try {
                server.accept().use { answer(it, FrameCodec.readFrom(it.getInputStream())) }
            } catch (_: Exception) {
                // The phone hung up first; the test asserts on the phone.
            }
        }.apply { isDaemon = true }.start()
        return server
    }

    private fun Socket.reply(type: String, payload: JSONObject) {
        getOutputStream().write(FrameCodec.encode(ProtocolMessage(type, "hs", 1L, payload)))
        getOutputStream().flush()
    }

    private fun Socket.accept(hello: ProtocolMessage) = reply(
        Protocol.TYPE_HELLO_ACK,
        JSONObject()
            .put("pcId", "pc-1")
            .put("fingerprint", List(32) { "AB" }.joinToString(":"))
            .put("nonce", hello.payload.getString("nonce")),
    )

    @Test
    fun `a refused pairing hands over no secret`() {
        val server = computer { socket, _ ->
            socket.reply(Protocol.TYPE_HELLO_ERROR, JSONObject().put("reason", "bad-code"))
        }
        val phone = Phone(server.localPort)
        phone.awaitClosed()

        assertEquals(emptyList<String>(), phone.secrets)
        assertTrue(phone.closeReason, phone.closeReason.startsWith(CompanionClient.REASON_REFUSED))
    }

    @Test
    fun `a link that drops before the answer hands over no secret`() {
        val server = computer { _, _ -> }
        val phone = Phone(server.localPort)
        phone.awaitClosed()

        assertEquals(emptyList<String>(), phone.secrets)
        assertFalse(phone.closeReason, phone.closeReason.startsWith(CompanionClient.REASON_REFUSED))
    }

    @Test
    fun `an accepted pairing hands over the secret the computer was sent`() {
        val sent = CopyOnWriteArrayList<String>()
        val proven = CopyOnWriteArrayList<Boolean>()
        val done = CountDownLatch(1)
        val server = computer { socket, hello ->
            sent.add(hello.payload.getString("secret"))
            // The computer checks the proof before it looks at the code, which
            // is how a pairing whose answer was lost is recognised again.
            proven.add(
                Handshake.verifyProof(
                    java.util.Base64.getDecoder().decode(sent.single()),
                    "phone-1",
                    hello.payload.getString("nonce"),
                    hello.payload.getString("proof"),
                )
            )
            socket.accept(hello)
            done.await(5, TimeUnit.SECONDS)
        }
        val phone = Phone(server.localPort)

        assertTrue(phone.ready.await(5, TimeUnit.SECONDS))
        assertEquals(sent.toList(), phone.secrets.toList())
        assertEquals(1, phone.secrets.size)
        assertEquals(listOf(true), proven.toList())
        assertEquals(listOf("pc-1"), phone.paired.toList())
        done.countDown()
        phone.awaitClosed()
    }

    @Test
    fun `a returning phone proves its secret and is given no new one`() {
        val stored = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
        val hellos = CopyOnWriteArrayList<JSONObject>()
        val server = computer { socket, hello ->
            hellos.add(hello.payload)
            socket.accept(hello)
        }
        val phone = Phone(server.localPort, secret = stored, offers = false)
        phone.awaitClosed()

        assertEquals(emptyList<String>(), phone.secrets)
        assertTrue(hellos.single().has("proof"))
        assertFalse("the secret is sent once, when pairing", hellos.single().has("secret"))
    }

    /** Off means off for a connection that is still being made, too. */
    @Test
    fun `closing while still connecting ends the attempt`() {
        // Accepts the TCP connection and then never speaks TLS.
        val silent = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val phone = Phone(silent.localPort)
        silent.accept().use {
            Thread.sleep(200)
            phone.client.close()
            phone.awaitClosed()
        }

        assertEquals("closed", phone.closeReason)
        assertEquals(1L, phone.ready.count)
        silent.close()
    }

    companion object {
        private lateinit var tls: SSLContext
        private lateinit var store: File

        /** A throwaway certificate, made here so none is kept in the repo. */
        @BeforeClass
        @JvmStatic
        fun makeCertificate() {
            store = File.createTempFile("computer", ".p12").apply { delete() }
            val made = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/keytool").path,
                "-genkeypair", "-alias", "pc", "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=computer", "-storetype", "PKCS12",
                "-keystore", store.path, "-storepass", PASSWORD,
            ).redirectErrorStream(true).start()
            val output = made.inputStream.bufferedReader().readText()
            assertEquals(output, 0, made.waitFor())

            val keys = KeyStore.getInstance("PKCS12")
            store.inputStream().use { keys.load(it, PASSWORD.toCharArray()) }
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            managers.init(keys, PASSWORD.toCharArray())
            tls = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
        }

        @AfterClass
        @JvmStatic
        fun dropCertificate() {
            store.delete()
        }

        private val SECRET = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 3 })
        private const val PASSWORD = "throwaway"
    }
}
