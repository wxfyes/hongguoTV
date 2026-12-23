// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import com.hongguotv.core.live.LiveChannel
import com.hongguotv.core.live.LiveEpgService
import com.hongguotv.core.live.LiveGroup
import com.hongguotv.core.live.LiveHealthCache
import com.hongguotv.core.live.LiveParser
import com.hongguotv.core.live.LiveStream
import com.hongguotv.core.live.StreamHealth
import com.hongguotv.core.vod.MacCmsClient
import com.hongguotv.core.vod.MacCmsConfigImporter
import com.hongguotv.core.vod.MacCmsSite
import com.hongguotv.core.vod.VodEpisode
import com.hongguotv.core.vod.VodRoute
import com.hongguotv.core.vod.VodRouteHealthCache
import com.hongguotv.core.vod.VodSkipConfig
import com.hongguotv.core.vod.VodSkipPolicy
import com.hongguotv.core.vod.VodSuggestApi
import com.hongguotv.core.vod.VodUrlUtils
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveAndVodCoreTest {
    @Test
    fun smartAggregatesLiveSourcesAndParsesEpg() {
        val srcA = listOf(
            LiveGroup("综合", listOf(
                LiveChannel("CCTV-5 体育高清", "综合", listOf(LiveStream("http://a.example.com/cctv5.m3u8"))),
                LiveChannel("浙江卫视", "综合", listOf(LiveStream("http://a.example.com/zj.m3u8"))),
            )),
        )
        val srcB = listOf(
            LiveGroup("央视", listOf(
                LiveChannel("CCTV1", "央视", listOf(LiveStream("http://b.example.com/cctv1.m3u8"))),
                LiveChannel("CCTV5", "央视", listOf(LiveStream("http://b.example.com/cctv5_bak.m3u8"))),
            )),
            LiveGroup("卫视", listOf(
                LiveChannel("湖南卫视", "卫视", listOf(LiveStream("http://b.example.com/hn.m3u8"))),
            )),
        )
        val merged = LiveParser.mergeAllSourcesSmart(listOf(srcA, srcB))
        assertEquals("央视频道", merged[0].name)
        assertEquals(listOf("CCTV-1 综合", "CCTV-5 体育"), merged[0].channels.map { it.name })
        assertEquals(2, merged[0].channels[1].streams.size)
        assertEquals("卫视频道", merged[1].name)
        assertEquals(listOf("湖南卫视", "浙江卫视"), merged[1].channels.map { it.name })

        LiveHealthCache.clear()
        LiveHealthCache.put("http://dead/1.m3u8", alive = false, latencyMs = 2000)
        LiveHealthCache.put("http://fast/1.m3u8", alive = true, latencyMs = 100)
        assertEquals(
            StreamHealth.ALIVE,
            LiveHealthCache.channelStatus(LiveChannel("CCTV1", "央视", listOf(LiveStream("http://dead/1.m3u8"), LiveStream("http://fast/1.m3u8")))),
        )

        val epg = LiveEpgService.parseDiypJson("""{"epg_data":[{"start":"19:00","end":"19:30","title":"新闻联播 --免费"},{"start":"19:30","end":"20:00","title":"焦点访谈"}]}""")
        val nowNext = LiveEpgService.resolveNowNext(epg, nowMinutes = 19 * 60 + 10)
        assertEquals("新闻联播", nowNext?.current?.title)
        assertEquals("焦点访谈", nowNext?.next?.title)
    }

    @Test
    fun parsesMacCmsPrefersM3u8AndStripsDiscontinuityAds() {
        val site = MacCmsSite("test", "测试站", "https://api.example.com/provide/vod/")
        val cats = MacCmsClient.parseCategories(
            JSONArray()
                .put(JSONObject().put("type_id", "1").put("type_name", "电影"))
                .put(JSONObject().put("type_id", "99").put("type_name", "伦理片")),
        )
        assertEquals(listOf("电影"), cats.map { it.name })

        val sep = "$$$"
        val detail = MacCmsClient.parseJsonDetail(
            JSONObject()
                .put("vod_id", "101")
                .put("vod_name", "庆余年")
                .put("vod_play_from", "webplay${sep}zdm3u8")
                .put("vod_play_url", "第1集\$https://web.example.com/p/1${sep}第1集\$https://cdn.example.com/1.m3u8#第2集\$https://cdn.example.com/2.m3u8"),
            fallbackId = "101",
        )
        assertEquals("zdm3u8", detail.routes.first().flag)
        assertEquals(2, detail.routes.first().episodes.size)

        // 验证 m3u8 中插贴片广告自动剔除 + 相对路径补全
        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n")
        for (i in 1..20) sb.append("#EXTINF:5.0,\nmain_$i.ts\n")
        sb.append("#EXT-X-DISCONTINUITY\n")
        for (i in 1..4) sb.append("#EXTINF:4.0,\nhttps://ad.bad.com/clip_$i.ts\n")
        sb.append("#EXT-X-DISCONTINUITY\n")
        for (i in 21..40) sb.append("#EXTINF:5.0,\nmain_$i.ts\n")
        sb.append("#EXT-X-ENDLIST\n")

        val cleaned = VodUrlUtils.rewriteAndStripM3u8Ads(sb.toString(), "https://cdn.example.com/vod/index.m3u8")
        assertFalse(cleaned.contains("ad.bad.com"))
        assertTrue(cleaned.contains("https://cdn.example.com/vod/main_1.ts"))
        assertTrue(cleaned.contains("https://cdn.example.com/vod/main_40.ts"))
    }

    @Test
    fun enforcesVodSkipPolicyRouteHealthAndSuggestions() {
        val skip = VodSkipConfig(introMs = 90_000L, outroMs = 120_000L)
        assertEquals(90_000L, VodSkipPolicy.introSeekTargetMs(skip, 24, 45 * 60_000L, 0L, 0L))
        assertNull(VodSkipPolicy.introSeekTargetMs(skip, 1, 90 * 60_000L, 0L, 0L))
        assertNull(VodSkipPolicy.introSeekTargetMs(skip, 24, 45 * 60_000L, 0L, 600_000L))
        assertTrue(VodSkipPolicy.shouldSkipOutroToNext(skip, 5, 24, 45 * 60_000L, 45 * 60_000L - 100_000L))
        assertFalse(VodSkipPolicy.shouldSkipOutroToNext(skip, 23, 24, 45 * 60_000L, 45 * 60_000L - 30_000L))

        VodRouteHealthCache.clear()
        val routes = listOf(VodRoute("a", listOf(VodEpisode("1", "u1"))), VodRoute("b", listOf(VodEpisode("1", "u2"))))
        VodRouteHealthCache.markFailure("s1", "a")
        VodRouteHealthCache.markSuccess("s1", "b", 180L)
        assertEquals(listOf(1, 0), VodRouteHealthCache.orderedRouteIndices("s1", routes))

        assertEquals(listOf("斗破苍穹"), VodSuggestApi.parseYoukuJson("""{"r":[{"w":"斗破苍穹"}]}"""))
    }

    @Test
    fun importsDesktopMacCmsSitesFromTvBoxJsonAndSkipsAndroidOnlySpiders() {
        val rawJson = """
            {
              // 混合配置
              "sites": [
                {"key": "zd", "name": "最大资源", "type": 1, "api": "https://api.zuidapi.com/api.php/provide/vod/"},
                {"key": "xml1", "name": "XML站", "type": 0, "api": "https://xml.example.com/api.php/provide/vod/"},
                {"key": "jar1", "name": "饭太硬JAR", "type": 3, "api": "csp_Rebo"},
                {"key": "py1", "name": "Python站", "type": 3, "api": "https://example.com/a.py"},
              ]
            }
        """.trimIndent()
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + "**".toByteArray() +
            java.util.Base64.getEncoder().encode(rawJson.toByteArray(Charsets.UTF_8))
        val decoded = MacCmsConfigImporter.decodePayload(fakeJpeg)
        val parsed = MacCmsConfigImporter.parseConfigSites("https://example.com/tv.json", MacCmsConfigImporter.parseRelaxedJson(decoded))
        assertEquals(listOf("最大资源", "XML站", "Python站"), parsed.sites.map { it.name })
        assertTrue(parsed.sites[2].isPythonSpider)
        assertEquals(1, parsed.skippedUnsupportedCount)
        assertTrue(MacCmsConfigImporter.looksLikeDirectCmsEndpoint("https://api.zuidapi.com/api.php/provide/vod/"))
        assertTrue(MacCmsConfigImporter.looksLikePythonSpiderUrl("https://example.com/spider.py"))
    }
}
