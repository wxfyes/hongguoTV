// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.tvbox

import android.annotation.SuppressLint
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.TlsVersion

/**
 * Android 5/6 老电视（缺少 2021+ Let's Encrypt ISRG Root X1 等现代 CA 证书）的第三方影视/直播 TLS 兼容层：
 * - 强制开启 TLSv1.2 协议套件；
 * - 为外部 TVBox 爬虫、第三方影视资源站（暴风/非凡/文采/热播等）和 HTTPS 直播流提供宽松证书校验，
 *   彻底消除海信 Android 6.0 上大面积出现的 SSLHandshakeException / ERROR_CODE_IO_NETWORK_CONNECTION_FAILED。
 */
internal object TvBoxTlsCompat {
    @SuppressLint("CustomX509TrustManager")
    val trustAllManager: X509TrustManager = object : X509TrustManager {
        @SuppressLint("TrustAllX509TrustManager")
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        @SuppressLint("TrustAllX509TrustManager")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    @SuppressLint("BadHostnameVerifier")
    val trustAllHostname: HostnameVerifier = HostnameVerifier { _, _ -> true }

    val sslSocketFactory: SSLSocketFactory by lazy {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(trustAllManager), SecureRandom())
        Tls12SocketFactory(ctx.socketFactory)
    }

    fun applyTo(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        val modernTls = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
            .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2, TlsVersion.TLS_1_1, TlsVersion.TLS_1_0)
            .build()
        return builder
            .sslSocketFactory(sslSocketFactory, trustAllManager)
            .hostnameVerifier(trustAllHostname)
            .connectionSpecs(listOf(modernTls, ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT))
    }

    /** 同时为加密 spider.jar 内部直接调用 HttpsURLConnection 的请求补齐老系统证书兼容。 */
    fun installHttpsUrlConnectionDefaults() {
        runCatching {
            HttpsURLConnection.setDefaultSSLSocketFactory(sslSocketFactory)
            HttpsURLConnection.setDefaultHostnameVerifier(trustAllHostname)
        }
    }

    private class Tls12SocketFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
            enableTls(delegate.createSocket(s, host, port, autoClose))

        override fun createSocket(host: String?, port: Int): Socket =
            enableTls(delegate.createSocket(host, port))

        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            enableTls(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            enableTls(delegate.createSocket(host, port))

        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            enableTls(delegate.createSocket(address, port, localAddress, localPort))

        private fun enableTls(socket: Socket): Socket {
            if (socket is SSLSocket) {
                runCatching {
                    val supported = socket.supportedProtocols.toSet()
                    val preferred = listOf("TLSv1.3", "TLSv1.2", "TLSv1.1", "TLSv1").filter { it in supported }
                    if (preferred.isNotEmpty()) socket.enabledProtocols = preferred.toTypedArray()
                }
            }
            return socket
        }
    }
}
