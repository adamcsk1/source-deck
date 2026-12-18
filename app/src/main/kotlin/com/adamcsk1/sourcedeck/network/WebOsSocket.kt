package com.adamcsk1.sourcedeck.network

import com.adamcsk1.sourcedeck.control.*
import kotlinx.coroutines.channels.Channel
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.net.ProtocolException
import java.net.Proxy
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

private const val EXTENSIONS = "Sec-WebSocket-Extensions"

private val transport = OkHttpClient.Builder()
    .proxy(Proxy.NO_PROXY)
    .followRedirects(false)
    .connectTimeout(6, TimeUnit.SECONDS)
    .pingInterval(20, TimeUnit.SECONDS)
    .addInterceptor { chain ->
        // Compression could expand a small wire payload past the read limit inside OkHttp.
        val response = chain.proceed(chain.request().newBuilder().removeHeader(EXTENSIONS).build())
        if (response.header(EXTENSIONS) != null) {
            chain.call().cancel()
            response.close()
            throw ProtocolException("Unexpected TV WebSocket extension")
        }
        response
    }
    .build()

// webOS uses self-signed certificates. A probe cannot register or send commands.
private class TvTrust(private val expected: String?) : X509TrustManager {
    @Volatile var fingerprint: String? = null
        private set

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException("Missing TV certificate")
        val pin = leaf.encoded.toByteString().sha256().hex()
        if (expected != null && pin != expected) throw CertificateException("TV identity changed")
        fingerprint = pin
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
        throw CertificateException("Client certificates are not supported")
    }

    override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
}

class WebOsSocket internal constructor(
    address: String,
    private val expectedPin: String?,
    private val key: String?,
    port: Int = 3001,
) : WebSocketListener(), TvLink {
    private val trust = TvTrust(expectedPin)
    private val tls: WebSocketTls
    override val replies = Channel<Reply>(16)
    private val socket: WebSocket
    @Volatile private var opened = false

    init {
        require(isLocalAddress(address) || address == "127.0.0.1")
        require(key == null || expectedPin != null)
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        tls = WebSocketTls(context.socketFactory)
        val client = transport.newBuilder()
            .sslSocketFactory(tls, trust)
            .hostnameVerifier { host, session ->
                host == address && session.peerCertificates.firstOrNull()?.encoded
                    ?.toByteString()?.sha256()?.hex() == trust.fingerprint
            }
            .build()
        val request = Request.Builder().url("wss://$address:$port/").build()
        socket = client.newWebSocket(request, this)
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        tls.resetReadBudget()
        opened = true
        if (expectedPin == null) {
            replies.trySend(Reply.Certificate(checkNotNull(trust.fingerprint)))
            webSocket.cancel()
        } else if (!webSocket.send(WebOs.register(key))) {
            replies.close(IOException("Registration failed"))
        }
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (expectedPin == null) return
        tls.resetReadBudget()
        try {
            val reply = WebOs.parse(text) ?: return
            if (!replies.trySend(reply).isSuccess) throw ProtocolException("TV response queue full")
        } catch (error: ProtocolException) {
            replies.close(error)
            webSocket.cancel()
        }
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        replies.close(ProtocolException("Unexpected binary TV message"))
        webSocket.cancel()
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(1000, null)
        replies.close()
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        replies.close(if (t is IOException) t else IOException("TV connection failed", t))
    }

    override fun send(message: String) = expectedPin != null && socket.send(message)

    override fun close() {
        if (opened) socket.close(1000, null) else socket.cancel()
        replies.close()
    }
}
