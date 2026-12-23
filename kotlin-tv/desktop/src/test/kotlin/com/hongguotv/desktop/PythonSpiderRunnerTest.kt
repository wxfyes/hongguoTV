// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import com.hongguotv.core.vod.MacCmsSite
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonSpiderRunnerTest {
    @Test
    fun runsTvBoxPythonSpiderEndToEnd() {
        val samplePy = """
            from base.spider import Spider

            class Spider(Spider):
                def init(self, extend=""):
                    self.ext = extend
                def homeContent(self, filter):
                    print("noisy debug log that must not break json lines")
                    return {
                        "class": [{"type_id": "movie", "type_name": "电影"}],
                        "list": [{"vod_id": "v100", "vod_name": "测试大片", "vod_pic": "https://img/1.jpg", "vod_remarks": "HD"}]
                    }
                def categoryContent(self, tid, pg, filter, extend):
                    return {"page": int(pg), "pagecount": 2, "list": [{"vod_id": "v200", "vod_name": f"{tid}_p{pg}"}]}
                def searchContent(self, key, quick, pg="1"):
                    return {"list": [{"vod_id": "s1", "vod_name": f"结果:{key}"}]}
                def detailContent(self, ids):
                    return {"list": [{
                        "vod_id": ids[0],
                        "vod_name": "测试大片",
                        "vod_play_from": "极速线",
                        "vod_play_url": "第1集${'$'}ep_token_1#第2集${'$'}ep_token_2"
                    }]}
                def playerContent(self, flag, id, vipFlags):
                    return {
                        "parse": 0,
                        "url": f"正片${'$'}https://cdn.example.com/{id}.m3u8",
                        "header": {"Referer": "https://ref.example.com"}
                    }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 4)
        server.createContext("/demo.py") { ex ->
            ex.responseHeaders.set("Content-Type", "text/plain; charset=utf-8")
            ex.sendResponseHeaders(200, samplePy.size.toLong())
            ex.responseBody.use { it.write(samplePy) }
        }
        server.start()
        val tempDir: File = Files.createTempDirectory("hongguo-py-test").toFile()
        try {
            val site = MacCmsSite(
                key = "py_demo",
                name = "测试Python站",
                api = "http://127.0.0.1:${server.address.port}/demo.py",
                isCustom = true,
                siteType = 3,
                ext = "hello",
            )
            assertTrue(site.isPythonSpider)
            PythonSpiderRunner(OkHttpClient(), cacheDir = tempDir).use { runner ->
                val home = runner.fetchHome(site)
                assertEquals(listOf("电影"), home.categories.map { it.name })
                assertEquals(listOf("测试大片"), home.items.map { it.title })

                val cat = runner.fetchCategory(site, "movie", 2)
                assertEquals("movie_p2", cat.items.single().title)

                val searched = runner.searchSite(site, "庆余年")
                assertEquals("结果:庆余年", searched.single().title)

                val detail = runner.fetchDetail(site, "v100")
                assertEquals(2, detail.routes.single().episodes.size)

                val play = runner.resolvePlay(site, "极速线", "ep_token_1")
                assertEquals("https://cdn.example.com/ep_token_1.m3u8", play.url)
                assertEquals("https://ref.example.com", play.headers["Referer"])
            }
        } finally {
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }
}
