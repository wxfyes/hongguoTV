// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalVideoServerTest {
    @Test
    fun parseRangeHandlesFullOpenEndedBoundedAndSuffixRanges() {
        val full = LocalVideoServer.parseRange(null, 1000L)!!
        assertEquals(0L, full.start)
        assertEquals(999L, full.end)
        assertFalse(full.partial)

        val open = LocalVideoServer.parseRange("bytes=100-", 1000L)!!
        assertEquals(100L, open.start)
        assertEquals(999L, open.end)
        assertTrue(open.partial)

        val bounded = LocalVideoServer.parseRange("bytes=100-199", 1000L)!!
        assertEquals(100L, bounded.start)
        assertEquals(199L, bounded.end)
        assertTrue(bounded.partial)

        val clamped = LocalVideoServer.parseRange("bytes=900-5000", 1000L)!!
        assertEquals(900L, clamped.start)
        assertEquals(999L, clamped.end)

        val suffix = LocalVideoServer.parseRange("bytes=-200", 1000L)!!
        assertEquals(800L, suffix.start)
        assertEquals(999L, suffix.end)
        assertTrue(suffix.partial)
    }

    @Test
    fun parseRangeRejectsInvalidRanges() {
        assertNull(LocalVideoServer.parseRange("bytes=1000-", 1000L))
        assertNull(LocalVideoServer.parseRange("bytes=500-400", 1000L))
        assertNull(LocalVideoServer.parseRange("items=0-10", 1000L))
        assertNull(LocalVideoServer.parseRange("bytes=-0", 1000L))
    }

    @Test
    fun proxiesNestedHlsKeyAndTsThroughLoopbackWithHeadersAndAdStrip() {
        val seenReferers = CopyOnWriteArrayList<String>()
        val upstream = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 8)
        val port = upstream.address.port
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=2000000
            /hls/sub.m3u8
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val sub = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:3")
            appendLine("#EXT-X-TARGETDURATION:4")
            appendLine("#EXTINF:3.0,")
            appendLine("/ad/ad1.ts")
            appendLine("#EXTINF:3.0,")
            appendLine("/ad/ad2.ts")
            appendLine("#EXT-X-DISCONTINUITY")
            appendLine("""#EXT-X-KEY:METHOD=AES-128,URI="http://127.0.0.1:$port/hls/key.key"""")
            for (i in 1..25) {
                appendLine("#EXTINF:3.0,")
                appendLine("http://127.0.0.1:$port/hls/seg$i.ts")
            }
            appendLine("#EXT-X-ENDLIST")
        }.toByteArray(Charsets.UTF_8)
        val keyBytes = ByteArray(16) { (it + 1).toByte() }
        val tsBytes = byteArrayOf(0x47, 0x40, 0x11, 0x10)

        upstream.createContext("/") { ex ->
            seenReferers += ex.requestHeaders.getFirst("Referer").orEmpty()
            val p = ex.requestURI.rawPath
            val (ct, body) = when (p) {
                "/master.m3u8" -> "application/vnd.apple.mpegurl" to master
                "/hls/sub.m3u8" -> "application/vnd.apple.mpegurl" to sub
                "/hls/key.key" -> "application/octet-stream" to keyBytes
                "/hls/seg1.ts" -> "video/mp2t" to tsBytes
                else -> "text/plain" to ByteArray(0)
            }
            ex.responseHeaders.set("Content-Type", ct)
            ex.sendResponseHeaders(if (body.isNotEmpty()) 200 else 404, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        upstream.start()

        val client = OkHttpClient()
        LocalVideoServer().use { proxy ->
            try {
                val entryUrl = proxy.mountProxyStream(
                    http = client,
                    url = "http://127.0.0.1:$port/master.m3u8",
                    headers = mapOf("Referer" to "https://ref.test/"),
                    stripM3u8Ads = true,
                )
                val masterBody = client.newCall(Request.Builder().url(entryUrl).build()).execute().use { it.body!!.string() }
                val subProxyUrl = masterBody.lines().first { it.startsWith("http://127.0.0.1:${proxy.port}/proxy/") }
                assertTrue(subProxyUrl.contains("sub.m3u8?u="))

                val subBody = client.newCall(Request.Builder().url(subProxyUrl).build()).execute().use { it.body!!.string() }
                assertFalse("ad segment should be stripped", subBody.contains("/ad/"))
                val keyLine = subBody.lines().first { it.startsWith("#EXT-X-KEY:") }
                val keyProxyUrl = Regex("""URI="([^"]+)"""").find(keyLine)!!.groupValues[1]
                assertTrue(keyProxyUrl.startsWith("http://127.0.0.1:${proxy.port}/proxy/"))
                assertTrue(keyProxyUrl.contains("sub.key?u="))

                val segProxyUrl = subBody.lines().first { it.startsWith("http://127.0.0.1:${proxy.port}/proxy/") }
                assertTrue(segProxyUrl.contains("sub.ts?u="))

                val gotKey = client.newCall(Request.Builder().url(keyProxyUrl).build()).execute().use { it.body!!.bytes() }
                assertEquals(16, gotKey.size)
                val gotTs = client.newCall(Request.Builder().url(segProxyUrl).build()).execute().use { it.body!!.bytes() }
                assertEquals(4, gotTs.size)
                assertTrue(seenReferers.size >= 4 && seenReferers.all { it == "https://ref.test/" })
            } finally {
                upstream.stop(0)
            }
        }
    }
}
