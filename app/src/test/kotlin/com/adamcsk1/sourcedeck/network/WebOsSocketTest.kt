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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

class WebOsSocketTest {
    private val certificate = HeldCertificate.Builder().commonName("webOS TV").build()
    private val pin = certificate.certificate.encoded.toByteString().sha256().hex()
    private val messages = LinkedBlockingQueue<JSONObject>()
    private val closes = LinkedBlockingQueue<Int>()

    private fun tv(): MockWebServer {
        val tls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        return MockWebServer().apply {
            useHttps(tls.sslSocketFactory(), false)
            enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    closes.add(code)
                    webSocket.close(1000, null)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val packet = JSONObject(text)
                    messages.add(packet)
                    when (packet.getString("type")) {
                        "register" -> webSocket.send("""{"type":"registered","payload":{"client-key":"new"}}""")
                        "request" -> webSocket.send("""{"type":"response","id":"inputs","payload":{"devices":[]}}""")
                    }
                }
            }))
            start()
        }
    }

    @Test fun certificateProbeCannotSendRegistrationOrCommands() = runBlocking {
        tv().use { server ->
            WebOsSocket("127.0.0.1", null, null, server.port).use { client ->
                assertEquals(Reply.Certificate(pin), withTimeout(5_000) { client.replies.receive() })
                assertFalse(client.send(WebOs.inputs()))
            }
            assertEquals(1000, closes.poll(5, TimeUnit.SECONDS))
            assertTrue(messages.isEmpty())
        }
    }

    @Test fun firstPairAndInputListOverRealTlsWebSocket() = runBlocking {
        tv().use { server ->
            WebOsSocket("127.0.0.1", pin, null, server.port).use { client ->
                withTimeout(5_000) {
                    assertEquals(Reply.Registered("new"), client.replies.receive())
                    assertFalse(messages.take().getJSONObject("payload").has("client-key"))
                    assertTrue(client.send(WebOs.inputs()))
                    assertEquals(Reply.Sources(emptyList()), client.replies.receive())
                }
            }
        }
    }

    @Test fun reconnectOnlyDisclosesKeyToPairedCertificate() = runBlocking {
        tv().use { server ->
            WebOsSocket("127.0.0.1", pin, "stored", server.port).use { client ->
                withTimeout(5_000) { client.replies.receive() }
                assertEquals("stored", messages.take().getJSONObject("payload").getString("client-key"))
            }
        }
    }

    @Test fun closingPairedConnectionCompletesNormalWebSocketHandshake() = runBlocking {
        tv().use { server ->
            WebOsSocket("127.0.0.1", pin, "stored", server.port).use { client ->
                withTimeout(5_000) { assertTrue(client.replies.receive() is Reply.Registered) }
            }
            assertEquals(1000, closes.poll(5, TimeUnit.SECONDS))
        }
    }

    @Test fun changedCertificateAbortsBeforeRegistration() = runBlocking {
        tv().use { server ->
            WebOsSocket("127.0.0.1", "different", "stored", server.port).use { client ->
                val failure = withTimeout(5_000) { client.replies.receiveCatching().exceptionOrNull() }
                assertTrue(failure is SSLException)
                assertNull(messages.poll(100, TimeUnit.MILLISECONDS))
            }
        }
    }
}
