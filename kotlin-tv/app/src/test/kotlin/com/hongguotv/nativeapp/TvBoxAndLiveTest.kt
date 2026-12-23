package com.hongguotv.nativeapp

import com.hongguotv.nativeapp.live.LiveChannel
import com.hongguotv.nativeapp.live.LiveHealthCache
import com.hongguotv.nativeapp.live.LiveParser
import com.hongguotv.nativeapp.live.LiveStream
import com.hongguotv.nativeapp.live.StreamHealth
import com.hongguotv.nativeapp.tvbox.TvBoxConfigLoader
import com.hongguotv.nativeapp.tvbox.TvBoxSiteClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TvBoxAndLiveTest {
    @Test
    fun decodesImageStegoTvBoxConfigWithCommentsAndPunycode() {
        assertEquals("http://www.xn--sss604efuw.net/tv", TvBoxConfigLoader.toAsciiUrl("http://www.饭太硬.net/tv"))
        val rawJson = """
            {
              // 饭太硬测试注释
              "spider": "https://cdn.example.org/fan.jpg;md5;abcd",
              "sites": [
                {"key": "csp_Appgz", "name": "瓜子┃不卡", "type": 3, "api": "csp_AppgzGuard", "searchable": 1},
                {"key": "csp_WoGG", "name": "玩偶哥哥┃4K", "type": 3, "api": "csp_WoGGGuard", "searchable": 1},
              ],
              "lives": [
                {"name": "国内直播", "type": 0, "url": "https://gh-proxy.org/live.txt"}
              ]
            }
        """.trimIndent()
        val fakeJpegHeader = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        val payload = fakeJpegHeader + "**".toByteArray() + Base64.getEncoder().encode(rawJson.toByteArray(Charsets.UTF_8))

        val decoded = TvBoxConfigLoader.decodePayload(payload)
        val json = TvBoxConfigLoader.parseRelaxedJson(decoded)
        val cfg = TvBoxConfigLoader.parseConfigJson("http://www.饭太硬.net/tv", "http://www.xn--sss604efuw.net/tv", json)

        assertEquals("https://cdn.example.org/fan.jpg;md5;abcd", cfg.spider)
        assertEquals(2, cfg.sites.size)
        assertTrue(cfg.sites[0].isDirectPriority)
        assertEquals(false, cfg.sites[1].isDirectPriority)
        assertEquals(1, cfg.lives.size)
        assertEquals("https://gh-proxy.org/live.txt", cfg.lives.single().url)
    }

    @Test
    fun parsesM3uAndTxtLivePlaylistsAndMergesDuplicateChannels() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 group-title="央视",CCTV-1
            #EXTVLCOPT:http-user-agent=MyUA
            http://live.example.org/cctv1_a.m3u8
            #EXTINF:-1 group-title="央视",CCTV-1
            http://live.example.org/cctv1_b.m3u8|Referer=https://ref.example.org
            #EXTINF:-1 group-title="卫视",湖南卫视
            http://live.example.org/hunan.m3u8
        """.trimIndent()
        val m3uGroups = LiveParser.parse(m3u)
        assertEquals(listOf("央视", "卫视"), m3uGroups.map { it.name })
        val cctv1 = m3uGroups[0].channels.single()
        assertEquals("CCTV-1", cctv1.name)
        assertEquals(2, cctv1.streams.size)
        assertEquals("MyUA", cctv1.streams[0].headers["User-Agent"])
        assertEquals("https://ref.example.org", cctv1.streams[1].headers["Referer"])

        val txt = """
            央视,#genre#
            CCTV-1,http://a.example.org/1.m3u8#http://b.example.org/1.m3u8
            CCTV-1,http://c.example.org/1.m3u8
            卫视,#genre#
            浙江卫视,http://a.example.org/zj.m3u8
        """.trimIndent()
        val txtGroups = LiveParser.parse(txt)
        assertEquals(2, txtGroups.size)
        assertEquals(3, txtGroups[0].channels.single().streams.size)
        assertEquals("浙江卫视", txtGroups[1].channels.single().name)
    }

    @Test
    fun parsesVodRoutesAndEpisodesCorrectly() {
        val sep = "$$$"
        val routes = TvBoxSiteClient.parseRoutes(
            "极速云${sep}蓝光线路",
            "第01集\$https://a/1.m3u8#第02集\$https://a/2.m3u8${sep}HD\$https://b/1.m3u8",
        )
        assertEquals(2, routes.size)
        assertEquals("极速云", routes[0].flag)
        assertEquals(listOf("第01集", "第02集"), routes[0].episodes.map { it.name })
        assertEquals("https://b/1.m3u8", routes[1].episodes.single().url)
    }

    @Test
    fun ordersLiveStreamsByHealthCacheAndNormalizesChannelNames() {
        assertEquals("CCTV1", LiveParser.normalizeChannelKey("CCTV-01 综合高清"))
        assertEquals("CCTV5+", LiveParser.normalizeChannelKey("CCTV-5+ HD"))
        assertEquals("湖南卫视", LiveParser.normalizeChannelKey("湖南卫视超清"))

        LiveHealthCache.clear()
        val dead = LiveStream("http://dead.example.org/1.m3u8")
        val slow = LiveStream("http://slow.example.org/2.m3u8")
        val fast = LiveStream("http://fast.example.org/3.m3u8")
        val unknown = LiveStream("http://unknown.example.org/4.m3u8")
        LiveHealthCache.put(dead.url, alive = false, latencyMs = 3000)
        LiveHealthCache.put(slow.url, alive = true, latencyMs = 800)
        LiveHealthCache.put(fast.url, alive = true, latencyMs = 120)

        val ordered = LiveHealthCache.orderedStreams(listOf(dead, unknown, slow, fast))
        assertEquals(listOf(fast.url, slow.url, unknown.url, dead.url), ordered.map { it.url })
        assertEquals(StreamHealth.ALIVE, LiveHealthCache.channelStatus(LiveChannel("CCTV1", "央视", listOf(dead, fast))))
        assertEquals(StreamHealth.DEAD, LiveHealthCache.channelStatus(LiveChannel("CCTV2", "央视", listOf(dead))))

        // 真流内容级校验：拒绝 HTML 报错页与空 m3u8，放行合法 m3u8 与 MPEG-TS
        val html = "<!DOCTYPE html><html><body>403</body></html>".toByteArray()
        assertFalse(LiveHealthCache.isValidMediaPrefix(html, html.size, "text/html", "http://x/live.m3u8"))
        val emptyM3u = "#EXTM3U\n#EXT-X-VERSION:3\n".toByteArray()
        assertFalse(LiveHealthCache.isValidMediaPrefix(emptyM3u, emptyM3u.size, "application/vnd.apple.mpegurl", "http://x/a.m3u8"))
        val validM3u = "#EXTM3U\n#EXTINF:6.0,\nseg01.ts\n".toByteArray()
        assertTrue(LiveHealthCache.isValidMediaPrefix(validM3u, validM3u.size, "application/vnd.apple.mpegurl", "http://x/a.m3u8"))
        val tsPacket = ByteArray(188).apply { this[0] = 0x47 }
        assertTrue(LiveHealthCache.isValidMediaPrefix(tsPacket, tsPacket.size, "video/mp2t", "http://x/live.ts"))

        // 过滤局域网私有 IP
        val filtered = LiveParser.parse("央视,#genre#\nCCTV1,http://192.168.1.10/1.m3u8#http://10.0.0.2/2.m3u8#http://ali.example.com/ok.m3u8")
        assertEquals(listOf("http://ali.example.com/ok.m3u8"), filtered.single().channels.single().streams.map { it.url })
    }
}
