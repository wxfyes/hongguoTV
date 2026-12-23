// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.hongguotv.core.vod.VodUrlUtils
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jetbrains.skia.Image

/** 轻量级内存 LRU 图片加载器，宽容 TLS 派生 OkHttpClient，支持海报与扫码二维码解码。 */
class ImageLoader(baseHttp: OkHttpClient, maxEntries: Int = 320) {
    private val http: OkHttpClient = buildImageClient(baseHttp)

    private val cache: MutableMap<String, ImageBitmap> =
        Collections.synchronizedMap(
            object : LinkedHashMap<String, ImageBitmap>(64, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?): Boolean =
                    size > maxEntries
            }
        )

    fun cached(url: String): ImageBitmap? = cache[url]

    suspend fun load(url: String): ImageBitmap? {
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank()) return null
        cache[cleanUrl]?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val req =
                    Request.Builder()
                        .url(VodUrlUtils.toAsciiUrl(cleanUrl))
                        .header("User-Agent", VodUrlUtils.CHROME_UA)
                        .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val bytes = resp.body?.bytes() ?: return@use null
                    if (bytes.isEmpty() || bytes.size > 10 * 1024 * 1024) return@use null
                    val bmp = Image.makeFromEncoded(bytes).toComposeImageBitmap()
                    cache[cleanUrl] = bmp
                    bmp
                }
            }.getOrNull()
        }
    }

    fun decodeBytes(bytes: ByteArray): ImageBitmap? =
        runCatching { Image.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull()

    companion object {
        private fun buildImageClient(base: OkHttpClient): OkHttpClient {
            val builder = base.newBuilder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
            runCatching {
                val trustAll = object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                }
                val ctx = SSLContext.getInstance("TLS").apply {
                    init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
                }
                builder.sslSocketFactory(ctx.socketFactory, trustAll)
                builder.hostnameVerifier(HostnameVerifier { _, _ -> true })
            }
            return builder.build()
        }
    }
}
