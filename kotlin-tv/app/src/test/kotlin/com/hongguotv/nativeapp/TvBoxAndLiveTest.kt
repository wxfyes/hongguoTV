package com.hongguotv.nativeapp

import com.github.catvod.Proxy
import com.github.catvod.net.OkHttp
import com.hongguotv.nativeapp.live.LiveChannel
import com.hongguotv.nativeapp.live.LiveEpgService
import com.hongguotv.nativeapp.live.LiveGroup
import com.hongguotv.nativeapp.live.LiveHealthCache
import com.hongguotv.nativeapp.live.LiveParser
import com.hongguotv.nativeapp.live.LiveStream
import com.hongguotv.nativeapp.live.StreamHealth
import com.hongguotv.nativeapp.tvbox.TvBoxConfigLoader
import com.hongguotv.nativeapp.tvbox.TvBoxLocalProxy
import com.hongguotv.nativeapp.tvbox.TvBoxSiteClient
import com.hongguotv.nativeapp.tvbox.VodEpisode
import com.hongguotv.nativeapp.tvbox.VodRoute
import com.hongguotv.nativeapp.tvbox.VodRouteHealthCache
import com.hongguotv.nativeapp.tvbox.VodSkipConfig
import com.hongguotv.nativeapp.tvbox.VodSkipPolicy
import com.hongguotv.nativeapp.tvbox.VodStore
import com.hongguotv.nativeapp.tvbox.VodSuggestApi
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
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

    @Test
    fun smartAggregatesAllSourcesWithoutMissingCctvAndParsesEpg() {
        val srcA = listOf(
            LiveGroup("综合", listOf(
                LiveChannel("CCTV-5 体育高清", "综合", listOf(LiveStream("http://a.example.com/cctv5.m3u8"))),
                LiveChannel("浙江卫视", "综合", listOf(LiveStream("http://a.example.com/zj.m3u8"))),
            )),
        )
        val srcB = listOf(
            LiveGroup("央视", listOf(
                LiveChannel("CCTV1", "央视", listOf(LiveStream("http://b.example.com/cctv1.m3u8"))),
                LiveChannel("CCTV-02 财经", "央视", listOf(LiveStream("http://b.example.com/cctv2.m3u8"))),
                LiveChannel("CCTV3", "央视", listOf(LiveStream("http://b.example.com/cctv3.m3u8"))),
                LiveChannel("CCTV5", "央视", listOf(LiveStream("http://b.example.com/cctv5_bak.m3u8"))),
            )),
            LiveGroup("卫视", listOf(
                LiveChannel("湖南卫视", "卫视", listOf(LiveStream("http://b.example.com/hn.m3u8"))),
            )),
        )
        val merged = LiveParser.mergeAllSourcesSmart(listOf(srcA, srcB))
        assertEquals("央视频道", merged[0].name)
        assertEquals(
            listOf("CCTV-1 综合", "CCTV-2 财经", "CCTV-3 综艺", "CCTV-5 体育"),
            merged[0].channels.map { it.name },
        )
        // CCTV-5 合并了 srcA 和 srcB 两条线路，且 srcA 优排在前
        assertEquals(
            listOf("http://a.example.com/cctv5.m3u8", "http://b.example.com/cctv5_bak.m3u8"),
            merged[0].channels[3].streams.map { it.url },
        )
        assertEquals("卫视频道", merged[1].name)
        assertEquals(listOf("湖南卫视", "浙江卫视"), merged[1].channels.map { it.name })

        // EPG DIYP JSON 解析 + 去水印 + 当前/下档节目定位
        val epgJson = """{"channel_name":"CCTV-1综合","date":"2026-12-23","epg_data":[{"start":"12:00","end":"12:30","title":"新闻30分 --免费使用"},{"start":"12:30","end":"13:00","title":"今日说法"}]}"""
        val programs = LiveEpgService.parseDiypJson(epgJson)
        assertEquals(2, programs.size)
        assertEquals("新闻30分", programs[0].title)
        val nowNext = LiveEpgService.resolveNowNext(programs, nowMinutes = 12 * 60 + 15)
        assertEquals("新闻30分", nowNext?.current?.title)
        assertEquals("今日说法", nowNext?.next?.title)
        assertEquals("CCTV1", LiveEpgService.epgQueryName("CCTV-1 综合"))

        // 验证 m3u8 二级穿透 URL 相对/绝对路径解析
        val masterM3u = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=5000000\nhttps://168.sryze.cc/163189/cctv1\n"
        assertEquals(
            "https://168.sryze.cc/163189/cctv1",
            LiveHealthCache.extractFirstM3u8Entry(masterM3u, "http://cdn5.163189.xyz/163189/cctv1"),
        )
        val mediaM3u = "#EXTM3U\n#EXTINF:5,\nlive_1_1.ts?key=ok\n"
        assertEquals(
            "http://61.136.172.236:9901/tsfile/live/live_1_1.ts?key=ok",
            LiveHealthCache.extractFirstM3u8Entry(mediaM3u, "http://61.136.172.236:9901/tsfile/live/0001_1.m3u8"),
        )

        // 验证影视数组 URL / proxy:// / 管道请求头解析
        val arrUrl = JSONArray(listOf("超清", "https://cdn.example.com/1080.m3u8", "高清", "https://cdn.example.com/720.m3u8"))
        assertEquals("https://cdn.example.com/1080.m3u8", TvBoxSiteClient.extractPlayUrl(arrUrl))
        assertEquals("https://cdn.example.com/1080.m3u8", TvBoxSiteClient.extractPlayUrl(arrUrl.toString()))
        assertEquals("", TvBoxSiteClient.extractPlayUrl("null"))

        val (cleanUrl, pipeHeaders) = TvBoxSiteClient.splitPipeHeaders("https://v.example.com/a.m3u8|Referer=https://ref.com&User-Agent=MyUA")
        assertEquals("https://v.example.com/a.m3u8", cleanUrl)
        assertEquals("https://ref.com", pipeHeaders["Referer"])
        assertEquals("MyUA", pipeHeaders["User-Agent"])

        Proxy.set(18888)
        assertEquals(
            "http://127.0.0.1:18888/proxy?do=rebo&id=1",
            TvBoxSiteClient.rewriteProxyUrlIfNeeded("proxy://do=rebo&id=1"),
        )

        // 验证 file:// 与 data: Base64 去广告流地址放行 + OkHttp 请求头严格清洗
        val dataArr = JSONArray(listOf("去广告", "data:application/vnd.apple.mpegurl;base64,I0VYVE0zVQo="))
        assertEquals("data:application/vnd.apple.mpegurl;base64,I0VYVE0zVQo=", TvBoxSiteClient.extractPlayUrl(dataArr))
        val fileArr = JSONArray(listOf("file:///data/user/0/app/cache/clean.m3u8"))
        assertEquals("file:///data/user/0/app/cache/clean.m3u8", TvBoxSiteClient.extractPlayUrl(fileArr))

        val sanitized = TvBoxSiteClient.sanitizeHttpHeaders(
            mapOf(
                "User-Agent" to "Mozilla/5.0\r\nBad",
                "Referer" to "https://site.com/中文路径",
                "非法键" to "abc",
                "Empty" to "   ",
            ),
        )
        assertEquals("Mozilla/5.0Bad", sanitized["User-Agent"])
        assertEquals("https://site.com/", sanitized["Referer"])
        assertFalse(sanitized.containsKey("非法键"))
        assertFalse(sanitized.containsKey("Empty"))

        // 端到端验证本地代理绑定 9978..9999 端口、响应 /proxy?do=ck -> "ok" 及修复 127.0.0.1:-1
        TvBoxLocalProxy { null }.use { localProxy ->
            assertTrue("Expected port in 9978..9999, got ${localProxy.port}", localProxy.port in 9978..9999)
            assertEquals(localProxy.port, Proxy.getPort())
            val resp = OkHttpClient().newCall(
                Request.Builder().url("http://127.0.0.1:${localProxy.port}/proxy?do=ck").get().build(),
            ).execute().use { it.body?.string().orEmpty() }
            assertEquals("ok", resp)
            assertEquals(
                "http://127.0.0.1:${localProxy.port}/proxy?do=m3u8&id=1",
                TvBoxSiteClient.rewriteProxyUrlIfNeeded("http://127.0.0.1:-1/proxy?do=m3u8&id=1"),
            )
            // 验证 OkHttp 过滤空键 Header（修复文采秒播 name is empty 报错）
            val safeResp = OkHttp.string(
                "http://127.0.0.1:${localProxy.port}/proxy?do=ck",
                mapOf("" to "bad", "   " to "bad2", "User-Agent" to "Mozilla/5.0\r\nOK"),
            )
            assertEquals("ok", safeResp)
        }

        // 验证优酷/爱奇艺拼音首字母影视联想 JSON 解析
        val youkuWords = VodSuggestApi.parseYoukuJson("""{"q":"DPCQ","r":[{"w":"斗破苍穹"},{"w":"斗破苍穹年番"}]}""")
        assertEquals(listOf("斗破苍穹", "斗破苍穹年番"), youkuWords)
        val iqiyiWords = VodSuggestApi.parseIqiyiJson("""{"code":"A00000","data":[{"name":"斗破苍穹"},{"name":"斗破苍穹之大主宰"}]}""")
        assertEquals(listOf("斗破苍穹", "斗破苍穹之大主宰"), iqiyiWords)

        // 验证影视站点线路健康优选排序：近期秒播线路置顶、近期失败坏线沉底
        VodRouteHealthCache.clear()
        val routes = listOf(
            VodRoute("播放", listOf(VodEpisode("1", "u1"))),
            VodRoute("bf", listOf(VodEpisode("1", "u2"))),
            VodRoute("ff", listOf(VodEpisode("1", "u3"))),
            VodRoute("lz", listOf(VodEpisode("1", "u4"))),
        )
        VodRouteHealthCache.markFailure("rebo", "播放")
        VodRouteHealthCache.markSuccess("rebo", "ff", latencyMs = 220L)
        VodRouteHealthCache.markSuccess("rebo", "bf", latencyMs = 580L)
        assertEquals(listOf(2, 1, 3, 0), VodRouteHealthCache.orderedRouteIndices("rebo", routes))
    }

    @Test
    fun enforcesVodSkipIntroOutroPolicyAndPersistsPerSeries() {
        val skip = VodSkipConfig(introMs = 90_000L, outroMs = 120_000L)
        val epDuration = 45 * 60_000L

        // 多集剧从头播放自动跳片头
        assertEquals(
            90_000L,
            VodSkipPolicy.introSeekTargetMs(
                skip = skip,
                episodeCount = 24,
                durationMs = epDuration,
                currentPosMs = 500L,
                pendingResumeMs = 0L,
            ),
        )
        // 有历史续播进度时不被片头跳过覆盖
        assertNull(
            VodSkipPolicy.introSeekTargetMs(
                skip = skip,
                episodeCount = 24,
                durationMs = epDuration,
                currentPosMs = 0L,
                pendingResumeMs = 15 * 60_000L,
            ),
        )
        // 单集电影或总时长不足时不误跳
        assertNull(
            VodSkipPolicy.introSeekTargetMs(
                skip = skip,
                episodeCount = 1,
                durationMs = epDuration,
                currentPosMs = 0L,
                pendingResumeMs = 0L,
            ),
        )
        assertNull(
            VodSkipPolicy.introSeekTargetMs(
                skip = skip,
                episodeCount = 12,
                durationMs = 240_000L,
                currentPosMs = 0L,
                pendingResumeMs = 0L,
            ),
        )

        // 进入片尾剩余窗口触发自动切下一集
        assertTrue(
            VodSkipPolicy.shouldSkipOutroToNext(
                skip = skip,
                episodeIndex = 2,
                episodeCount = 24,
                durationMs = epDuration,
                currentPosMs = epDuration - 115_000L,
            ),
        )
        // 还未进入片尾窗口不切集
        assertFalse(
            VodSkipPolicy.shouldSkipOutroToNext(
                skip = skip,
                episodeIndex = 2,
                episodeCount = 24,
                durationMs = epDuration,
                currentPosMs = epDuration - 180_000L,
            ),
        )
        // 大结局最后一集不误跳片尾
        assertFalse(
            VodSkipPolicy.shouldSkipOutroToNext(
                skip = skip,
                episodeIndex = 23,
                episodeCount = 24,
                durationMs = epDuration,
                currentPosMs = epDuration - 60_000L,
            ),
        )

        // 持久化读写与清除校验
        val store = VodStore(RuntimeEnvironment.getApplication())
        store.saveSkipConfig("rebo", "vod_1001", VodSkipConfig(introMs = 95_000L, outroMs = 110_000L))
        assertEquals(VodSkipConfig(95_000L, 110_000L), store.skipConfigFor("rebo", "vod_1001"))
        assertEquals(VodSkipConfig(0L, 0L), store.skipConfigFor("rebo", "vod_other"))
        store.saveSkipConfig("rebo", "vod_1001", VodSkipConfig(0L, 0L))
        assertFalse(store.skipConfigFor("rebo", "vod_1001").hasAny)
    }
}
