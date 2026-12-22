// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DiscoveryFiltersTest {
    @Test
    fun genreSceneMatchesTaxonomyForInitialAndFollowingRequests() {
        for (genre in listOf("short_play", "comic_series", "ai_series")) {
            val selection = DiscoverySelection(mapOf("genre" to genre))
            val expected = if (genre == "short_play") "default" else genre
            for (cursor in listOf(null, DiscoveryCursor(24, "test-cursor", 2))) {
                val request = selection.request(cursor)
                assertEquals(expected, request.getString("req_scene"))
                assertEquals(
                    genre,
                    request.getJSONObject("select_items").getJSONArray("genre").getString(0),
                )
            }
        }
    }

    private fun response(offset: Int = 24, more: Boolean = true) =
        JSONObject()
            .put("code", 0)
            .put(
                "data",
                JSONObject()
                    .put(
                        "selector_rows",
                        JSONArray()
                            .put(JSONObject().put("type", "genre").put("items", JSONArray()))
                            .put(
                                JSONObject()
                                    .put("type", "category_dim_role")
                                    .put(
                                        "items",
                                        JSONArray()
                                            .put(
                                                JSONObject()
                                                    .put("selector_item_id", "cate_36")
                                                    .put("show_name", "重生")
                                            ),
                                    )
                            ),
                    )
                    .put(
                        "video_data",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("series_id", "123")
                                    .put("title", "作品")
                                    .put("episode_cnt", 20)
                            ),
                    )
                    .put("has_more", more)
                    .put("next_offset", offset)
                    .put("session_id", "test-cursor"),
            )

    @Test
    fun workMetadataNeverBecomesDiscoveryFilterOptions() {
        val raw = response()
        raw.getJSONObject("data").getJSONArray("video_data").getJSONObject(0)
            .put("category_schema", JSONArray()
                .put(JSONObject().put("name", "姜月初"))
                .put(JSONObject().put("name", "百花宗主")).toString())
        val parsed = FilteredDiscoveryParser.parse(raw.toString(), null)
        assertEquals("姜月初 · 百花宗主", parsed.items.single().tags)
        assertEquals(listOf("重生"), parsed.groups.flatMap { it.options }.map { it.label })
    }

    @Test
    fun conditionsCombineAndFemaleZeroIsNotAnAllSentinel() {
        val choice =
            DiscoverySelection()
                .choose("category_dim_role", "cate_36")
                .choose("category_dim_epoch", "cate_1")
                .choose("gender", "0")
        val request = choice.request(null).getJSONObject("select_items")
        assertEquals("cate_36", request.getJSONArray("category_dim_role").getString(0))
        assertEquals("cate_1", request.getJSONArray("category_dim_epoch").getString(0))
        assertEquals("0", request.getJSONArray("gender").getString(0))
        assertEquals(
            0,
            choice
                .choose("gender", "")
                .request(null)
                .getJSONObject("select_items")
                .getJSONArray("gender")
                .length(),
        )
        assertEquals(
            mapOf("genre" to "comic_series"),
            choice.choose("genre", "comic_series").values,
        )
        assertThrows(IllegalArgumentException::class.java) { choice.choose("unknown", "bad") }
    }

    @Test
    fun cursorIsServerIssuedAndInvalidOrMissingDataCannotPretendToBeComplete() {
        val first = FilteredDiscoveryParser.parse(response().toString(), null)
        assertEquals("共 20 集", first.items.single().badge)
        assertEquals(24, first.next!!.offset)
        val next = DiscoverySelection().request(first.next)
        assertEquals("test-cursor", next.getString("session_id"))
        assertFalse(next.getBoolean("need_selector_panel"))
        assertEquals("only_content", next.getString("req_type"))
        assertFalse(first.next.toString().contains("test-cursor"))
        assertThrows(IOException::class.java) {
            FilteredDiscoveryParser.parse(response().toString(), first.next)
        }
        val missing = response()
        missing.getJSONObject("data").remove("video_data")
        assertThrows(IOException::class.java) {
            FilteredDiscoveryParser.parse(missing.toString(), null)
        }
        val noPanel = response()
        noPanel.getJSONObject("data").remove("selector_rows")
        assertThrows(IOException::class.java) {
            FilteredDiscoveryParser.parse(noPanel.toString(), null)
        }
        assertNull(FilteredDiscoveryParser.parse(response(more = false).toString(), null).next)
    }

    @Test
    fun repositoryPostsSignedReadOnlyFilterBodyWithoutChangingWebsiteDiscovery() {
        val http =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    assertEquals("POST", req.method)
                    assertEquals("/reading/distribution/category/landpage/v/", req.url.encodedPath)
                    assertEquals("73532", req.url.queryParameter("version_code"))
                    assertNotNull(req.header("x-gorgon"))
                    val buffer = okio.Buffer()
                    req.body!!.writeTo(buffer)
                    assertEquals(
                        "cate_36",
                        JSONObject(buffer.readUtf8())
                            .getJSONObject("select_items")
                            .getJSONArray("category_dim_role")
                            .getString(0),
                    )
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(response().toString().toResponseBody())
                        .build()
                }
                .build()
        val result =
            ContentRepository(http)
                .filteredDiscovery(DiscoverySelection(mapOf("category_dim_role" to "cate_36")))
        assertEquals("123", result.items.single().id)
        assertEquals(
            "重生",
            result.groups.single { it.type == "category_dim_role" }.options.single().label,
        )
        assertTrue(
            result.groups.single { it.type == "genre" }.options.any {
                it.id == LongDramaCatalog.GENRE_ID && it.label == LongDramaCatalog.GENRE_LABEL
            }
        )
    }

    @Test
    fun longDramaDiscoveryAndSearchUseFilmTabAndFilterUnplayableCards() {
        val seenQueries = mutableListOf<Pair<String, String>>()
        val http =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    assertEquals("/reading/bookapi/search/tab/v", req.url.encodedPath)
                    seenQueries += req.url.queryParameter("tab_type").orEmpty() to req.url.queryParameter("query").orEmpty()
                    val body =
                        JSONObject()
                            .put("code", 0)
                            .put(
                                "search_tabs",
                                JSONArray()
                                    .put(
                                        JSONObject()
                                            .put("tab_type", 21)
                                            .put("has_more", true)
                                            .put("search_id", "sid-1")
                                            .put("next_offset", "20")
                                            .put(
                                                "data",
                                                JSONArray()
                                                    .put(
                                                        JSONObject()
                                                            .put(
                                                                "video_data",
                                                                JSONObject()
                                                                    .put("series_id", "7273762019407301693")
                                                                    .put("series_name", "红灯记")
                                                                    .put("episode_cnt", 31)
                                                                    .put("sub_title", "抗战谍战"),
                                                            )
                                                    )
                                                    .put(
                                                        JSONObject()
                                                            .put(
                                                                "video_data",
                                                                JSONObject()
                                                                    .put("series_id", "7659189790864067608")
                                                                    .put("series_name", "红灯记预告")
                                                                    .put("episode_cnt", 0),
                                                            )
                                                    )
                                                    .put(
                                                        JSONObject()
                                                            .put(
                                                                "video_data",
                                                                JSONObject()
                                                                    .put("series_id", "7273414820219587645")
                                                                    .put("series_name", "壮士出川")
                                                                    .put("episode_cnt", 35),
                                                            )
                                                    ),
                                            )
                                    ),
                            )
                            .toString()
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body.toResponseBody())
                        .build()
                }
                .build()
        val session = PlaybackDeviceSession { DeviceRegister.Registered("123456", "654321") }
        val repo = ContentRepository(http = http, playbackSession = session)

        val page =
            repo.filteredDiscovery(
                DiscoverySelection()
                    .choose("genre", LongDramaCatalog.GENRE_ID)
                    .choose("category_dim_theme", "war")
            )
        assertEquals(listOf("7273762019407301693", "7273414820219587645"), page.items.map { it.id })
        assertTrue(page.groups.any { it.type == "genre" && it.options.any { o -> o.id == LongDramaCatalog.GENRE_ID } })
        assertTrue(page.groups.any { it.type == "category_dim_theme" && it.options.any { o -> o.id == "war" } })
        assertNotNull(page.next)
        assertEquals("21" to "抗战剧", seenQueries.first())

        val searched = repo.searchLongDrama("红灯记")
        assertEquals(listOf("7273762019407301693"), searched.items.map { it.id })
        assertEquals("21" to "红灯记", seenQueries.last())
    }
}
