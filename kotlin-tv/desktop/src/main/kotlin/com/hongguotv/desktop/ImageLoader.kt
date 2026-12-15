// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.util.Collections
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jetbrains.skia.Image

/** 轻量级内存 LRU 图片加载器，复用 OkHttpClient，支持海报与扫码二维码解码。 */
class ImageLoader(private val http: OkHttpClient, maxEntries: Int = 240) {
    private val cache: MutableMap<String, ImageBitmap> =
        Collections.synchronizedMap(
            object : LinkedHashMap<String, ImageBitmap>(64, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?): Boolean =
                    size > maxEntries
            }
        )

    fun cached(url: String): ImageBitmap? = cache[url]

    suspend fun load(url: String): ImageBitmap? {
        if (url.isBlank()) return null
        cache[url]?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val req =
                    Request.Builder()
                        .url(url)
                        .header("User-Agent", "Mozilla/5.0")
                        .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val bytes = resp.body?.bytes() ?: return@use null
                    if (bytes.isEmpty() || bytes.size > 10 * 1024 * 1024) return@use null
                    val bmp = Image.makeFromEncoded(bytes).toComposeImageBitmap()
                    cache[url] = bmp
                    bmp
                }
            }.getOrNull()
        }
    }

    fun decodeBytes(bytes: ByteArray): ImageBitmap? =
        runCatching { Image.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull()
}
