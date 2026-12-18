package com.adamcsk1.sourcedeck.network

import com.adamcsk1.sourcedeck.control.WebOs
import java.io.FilterInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ProtocolException
import java.net.Socket
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * OkHttp buffers even fragmented messages before onMessage. Limit decrypted bytes between
 * callbacks, allowing extra room for framing, control packets and buffered read-ahead.
 * One factory per WebSocket; reads and callbacks run on the same reader thread.
 */
internal class WebSocketTls(private val factory: SSLSocketFactory) : SSLSocketFactory() {
    private var remaining = READ_LIMIT

    fun resetReadBudget() {
        remaining = READ_LIMIT
    }

    private fun consume(count: Int) {
        remaining -= count
        if (remaining < 0) throw ProtocolException("TV WebSocket read limit exceeded")
    }

    override fun createSocket(s: Socket, host: String, port: Int, close: Boolean) =
        wrap(factory.createSocket(s, host, port, close))
    override fun createSocket(host: String, port: Int) = wrap(factory.createSocket(host, port))
    override fun createSocket(host: InetAddress, port: Int) = wrap(factory.createSocket(host, port))
    override fun createSocket(host: String, port: Int, local: InetAddress?, localPort: Int) =
        wrap(factory.createSocket(host, port, local, localPort))
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress?, localPort: Int) =
        wrap(factory.createSocket(host, port, local, localPort))
    override fun getDefaultCipherSuites() = factory.defaultCipherSuites
    override fun getSupportedCipherSuites() = factory.supportedCipherSuites

    private fun wrap(socket: Socket): SSLSocket = LimitedSocket(socket as SSLSocket)

    private inner class LimitedSocket(private val tls: SSLSocket) : SSLSocket() {
        override fun getInputStream(): InputStream = object : FilterInputStream(tls.inputStream) {
            override fun read() = super.read().also { if (it >= 0) consume(1) }
            override fun read(bytes: ByteArray, offset: Int, length: Int) =
                super.read(bytes, offset, length).also { if (it > 0) consume(it) }
        }

        override fun getOutputStream() = tls.outputStream
        override fun getSoTimeout() = tls.soTimeout
        override fun setSoTimeout(timeout: Int) { tls.soTimeout = timeout }
        override fun isInputShutdown() = tls.isInputShutdown
        override fun isOutputShutdown() = tls.isOutputShutdown
        override fun isClosed() = tls.isClosed
        override fun close() = tls.close()
        override fun startHandshake() = tls.startHandshake()
        override fun getSession() = tls.session
        override fun getSSLParameters() = tls.sslParameters
        override fun setSSLParameters(params: SSLParameters) { tls.sslParameters = params }
        override fun getSupportedCipherSuites() = tls.supportedCipherSuites
        override fun getEnabledCipherSuites() = tls.enabledCipherSuites
        override fun setEnabledCipherSuites(suites: Array<String>) { tls.enabledCipherSuites = suites }
        override fun getSupportedProtocols() = tls.supportedProtocols
        override fun getEnabledProtocols() = tls.enabledProtocols
        override fun setEnabledProtocols(protocols: Array<String>) { tls.enabledProtocols = protocols }
        override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener) =
            tls.addHandshakeCompletedListener(listener)
        override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener) =
            tls.removeHandshakeCompletedListener(listener)
        override fun getUseClientMode() = tls.useClientMode
        override fun setUseClientMode(mode: Boolean) { tls.useClientMode = mode }
        override fun getNeedClientAuth() = tls.needClientAuth
        override fun setNeedClientAuth(need: Boolean) { tls.needClientAuth = need }
        override fun getWantClientAuth() = tls.wantClientAuth
        override fun setWantClientAuth(want: Boolean) { tls.wantClientAuth = want }
        override fun getEnableSessionCreation() = tls.enableSessionCreation
        override fun setEnableSessionCreation(flag: Boolean) { tls.enableSessionCreation = flag }
    }

    private companion object {
        const val READ_LIMIT = 2 * WebOs.MAX_MESSAGE_BYTES
    }
}
