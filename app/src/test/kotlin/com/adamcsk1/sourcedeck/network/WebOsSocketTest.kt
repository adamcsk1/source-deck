package com.adamcsk1.sourcedeck.network

import com.adamcsk1.sourcedeck.control.Reply
import com.adamcsk1.sourcedeck.control.WebOs
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.ProtocolException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException

class WebOsSocketTest {
    private val certificate = HeldCertificate.Builder().commonName("webOS TV").build()
    private val pin = certificate.certificate.encoded.toByteString().sha256().hex()
    private val messages = LinkedBlockingQueue<JSONObject>()
    private val closes = LinkedBlockingQueue<Int>()
    private val clock = AtomicLong()

    private fun MockWebServer.connect(expectedPin: String?, key: String?) =
        WebOsSocket("127.0.0.1", expectedPin, key, port, clock::get)

    private fun tv(compression: Boolean = false, onRequest: (WebSocket) -> Unit = {
        it.send("""{"type":"response","id":"inputs","payload":{"devices":[]}}""")
    }): MockWebServer {
        val tls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        return MockWebServer().apply {
            useHttps(tls.sslSocketFactory(), false)
            val upgrade = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    closes.add(code)
                    webSocket.close(1000, null)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val packet = JSONObject(text)
                    messages.add(packet)
                    when (packet.getString("type")) {
                        "register" -> {
                            webSocket.send("""{"type":"response","id":"pair","payload":{"returnValue":true}}""")
                            webSocket.send("""{"type":"registered","payload":{"client-key":"new"}}""")
                        }
                        "request" -> onRequest(webSocket)
                    }
                }
            })
            if (compression) upgrade.setHeader("Sec-WebSocket-Extensions", "permessage-deflate")
            enqueue(upgrade)
            start()
        }
    }

    @Test fun certificateProbeStopsAtTlsBeforeAnyHttpUpgrade() = runBlocking {
        tv().use { server ->
            server.connect(null, null).use { client ->
                assertEquals(Reply.Certificate(pin), withTimeout(5_000) { client.replies.receive() })
                assertFalse(client.send(WebOs.inputs()))
                val failure = withTimeout(5_000) { client.replies.receiveCatching().exceptionOrNull() }
                assertTrue(failure is SSLException)
            }
            assertTrue(server.takeRequest(500, TimeUnit.MILLISECONDS)?.requestLine.isNullOrEmpty())
            assertNull(messages.poll(100, TimeUnit.MILLISECONDS))
        }
    }

    @Test fun probeCannotBeConstructedWithCredentials() {
        assertThrows(IllegalArgumentException::class.java) {
            WebOsSocket("127.0.0.1", null, "stored")
        }
    }

    @Test fun oversizedAndBinaryMessagesTerminateTransport() = runBlocking {
        for (binary in listOf(false, true)) {
            tv { ws ->
                if (binary) ws.send(byteArrayOf(1).toByteString()) else ws.send("x".repeat(65_537))
            }.use { server ->
                server.connect(pin, null).use { client ->
                    withTimeout(5_000) {
                        assertTrue(client.replies.receive() is Reply.Registered)
                        assertTrue(client.send(WebOs.inputs()))
                        assertTrue(client.replies.receiveCatching().exceptionOrNull() is ProtocolException)
                    }
                }
            }
        }
    }

    @Test fun readLimitAppliesBeforeMessageDeliveryAndResetsBetweenReplies() = runBlocking {
        var requests = 0
        val valid = """{"type":"response","id":"inputs","payload":{"devices":[]}}""".padEnd(60_000)
        tv { it.send(if (++requests <= 4) valid else "x".repeat(256 * 1024)) }.use { server ->
            server.connect(pin, null).use { client ->
                withTimeout(5_000) {
                    assertTrue(client.replies.receive() is Reply.Registered)
                    repeat(4) {
                        assertTrue(client.send(WebOs.inputs()))
                        assertEquals(Reply.Sources(emptyList()), client.replies.receive())
                    }
                    assertTrue(client.send(WebOs.inputs()))
                    val failure = client.replies.receiveCatching().exceptionOrNull()
                    assertTrue(failure is ProtocolException)
                    assertEquals("TV WebSocket read limit exceeded", failure?.message)
                }
            }
        }
    }

    @Test fun compressionIsNeitherOfferedNorAcceptedBeforeRegistration() = runBlocking {
        tv(compression = true).use { server ->
            server.connect(pin, "stored").use { client ->
                val failure = withTimeout(5_000) { client.replies.receiveCatching().exceptionOrNull() }
                assertTrue(failure is ProtocolException)
                assertNull(server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("Sec-WebSocket-Extensions"))
                assertTrue(messages.isEmpty())
            }
        }
    }

    @Test fun firstPairAndInputListOverRealTlsWebSocket() = runBlocking {
        tv().use { server ->
            server.connect(pin, null).use { client ->
                withTimeout(5_000) {
                    assertEquals(Reply.Registered("new"), client.replies.receive())
                    assertFalse(messages.take().getJSONObject("payload").has("client-key"))
                    assertTrue(client.send(WebOs.inputs()))
                    assertEquals(Reply.Sources(emptyList()), client.replies.receive())
                }
            }
        }
    }

    @Test fun rejectionAndForegroundUseLocalSocketReceiptTime() = runBlocking {
        tv { socket ->
            socket.send("""{"type":"error","id":"switch-1","receivedAt":999}""")
            socket.send("""{"type":"response","id":"foreground","payload":{"appId":"console","receivedAt":999}}""")
        }.use { server ->
            server.connect(pin, "stored").use { client ->
                withTimeout(5_000) {
                    assertTrue(client.replies.receive() is Reply.Registered)
                    clock.set(123)
                    assertTrue(client.send(WebOs.switch("switch-1", "HDMI_1")))
                    assertEquals(Reply.Rejected("switch-1", receivedAt = 123), client.replies.receive())
                    assertEquals(Reply.Foreground("console", receivedAt = 123), client.replies.receive())
                }
            }
        }
    }

    @Test fun reconnectOnlyDisclosesKeyToPairedCertificate() = runBlocking {
        tv().use { server ->
            server.connect(pin, "stored").use { client ->
                assertEquals(Reply.Registered("new"), withTimeout(5_000) { client.replies.receive() })
                assertEquals("stored", messages.take().getJSONObject("payload").getString("client-key"))
            }
        }
    }

    @Test fun closingPairedConnectionCompletesNormalWebSocketHandshake() = runBlocking {
        tv().use { server ->
            server.connect(pin, "stored").use { client ->
                withTimeout(5_000) { assertTrue(client.replies.receive() is Reply.Registered) }
            }
            assertEquals(1000, closes.poll(5, TimeUnit.SECONDS))
        }
    }

    @Test fun changedCertificateAbortsBeforeRegistration() = runBlocking {
        tv().use { server ->
            server.connect("different", "stored").use { client ->
                val failure = withTimeout(5_000) { client.replies.receiveCatching().exceptionOrNull() }
                assertTrue(failure is SSLException)
                assertNull(messages.poll(100, TimeUnit.MILLISECONDS))
            }
        }
    }
}
