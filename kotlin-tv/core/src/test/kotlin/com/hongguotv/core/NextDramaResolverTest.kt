// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class NextDramaResolverTest {

    @Test
    fun `prefers official next season from related works`() {
        val s1 = Series(id = "1001", title = "穿书后我成了白月光", tags = "古装 · 甜宠")
        val s2 = Series(id = "1002", title = "穿书后我成了白月光第二季", tags = "古装 · 甜宠")
        val resolver =
            NextDramaResolver(
                fetchRelated = {
                    listOf(
                        RelatedWork(series = s2, season = "第2季", upcoming = false, seasonIndex = 2, rawTag = "第2季"),
                    )
                },
                searchSeries = { emptyList() },
                fetchDiscoveryGroups = { emptyList() },
                fetchDiscoveryItems = { emptyList() },
                fetchRecommended = { emptyList() },
            )

        val pick = resolver.resolve(s1)
        assertNotNull(pick)
        assertEquals("1002", pick!!.series.id)
        assertEquals(NextDramaReason.NEXT_SEASON, pick.reason)
    }

    @Test
    fun `falls back to search for next season when related works miss it`() {
        val s1 = Series(id = "2001", title = "战神归来第一季", tags = "都市 · 战神")
        val unrelated = Series(id = "2099", title = "战神归来外传", tags = "都市 · 战神")
        val s2 = Series(id = "2002", title = "战神归来2", tags = "都市 · 战神")
        val resolver =
            NextDramaResolver(
                fetchRelated = { emptyList() },
                searchSeries = { listOf(unrelated, s2) },
                fetchDiscoveryGroups = { emptyList() },
                fetchDiscoveryItems = { emptyList() },
                fetchRecommended = { emptyList() },
            )

        val pick = resolver.resolve(s1)
        assertNotNull(pick)
        assertEquals("2002", pick!!.series.id)
        assertEquals(NextDramaReason.NEXT_SEASON, pick.reason)
        assertEquals("第2季", pick.label)
    }

    @Test
    fun `picks similar genre drama by tag overlap when no next season exists`() {
        val current = Series(id = "3001", title = "闪婚后大叔宠上天", tags = "都市 · 甜宠 · 闪婚")
        val lessSimilar = Series(id = "3002", title = "霸总追妻", tags = "都市 · 虐恋")
        val bestMatch = Series(id = "3003", title = "先婚后爱小娇妻", tags = "都市 · 甜宠 · 闪婚")
        val groups =
            listOf(
                DiscoveryGroup(
                    type = "category_dim_theme",
                    label = "主题",
                    options = listOf(DiscoveryFilter("sweet", "甜宠"), DiscoveryFilter("suspense", "悬疑")),
                ),
                DiscoveryGroup(
                    type = "category_dim_role",
                    label = "设定",
                    options = listOf(DiscoveryFilter("flash_marriage", "闪婚")),
                ),
            )
        val resolver =
            NextDramaResolver(
                fetchRelated = { emptyList() },
                searchSeries = { emptyList() },
                fetchDiscoveryGroups = { groups },
                fetchDiscoveryItems = { listOf(lessSimilar, bestMatch) },
                fetchRecommended = { emptyList() },
            )

        val pick = resolver.resolve(current)
        assertNotNull(pick)
        assertEquals("3003", pick!!.series.id)
        assertEquals(NextDramaReason.SIMILAR_GENRE, pick.reason)
    }

    @Test
    fun `respects excludedIds and falls back to same category recommendation`() {
        val current = Series(id = "4001", title = "AI觉醒纪元", tags = "AI剧 · 科幻")
        val seen = Series(id = "4002", title = "AI觉醒纪元第二季", tags = "AI剧 · 科幻")
        val fresh = Series(id = "4003", title = "赛博修仙录", tags = "AI剧 · 科幻")
        var requestedCategory: DramaCategory? = null
        val resolver =
            NextDramaResolver(
                fetchRelated = {
                    listOf(RelatedWork(series = seen, season = "第2季", upcoming = false, seasonIndex = 2, rawTag = "第2季"))
                },
                searchSeries = { emptyList() },
                fetchDiscoveryGroups = { emptyList() },
                fetchDiscoveryItems = { emptyList() },
                fetchRecommended = { cat ->
                    requestedCategory = cat
                    listOf(seen, fresh)
                },
            )

        val pick = resolver.resolve(current, excludedIds = setOf("4002"))
        assertNotNull(pick)
        assertEquals("4003", pick!!.series.id)
        assertEquals(NextDramaReason.RECOMMENDED, pick.reason)
        assertEquals(DramaCategory.AI, requestedCategory)
    }

    @Test
    fun `returns null when all candidates are excluded`() {
        val current = Series(id = "5001", title = "孤剧", tags = "")
        val resolver =
            NextDramaResolver(
                fetchRelated = { emptyList() },
                searchSeries = { emptyList() },
                fetchDiscoveryGroups = { emptyList() },
                fetchDiscoveryItems = { emptyList() },
                fetchRecommended = { listOf(current) },
            )

        assertNull(resolver.resolve(current))
    }

    @Test
    fun `supplements missing seasons bidirectionally in related works for dramas like Fangu`() {
        val s1 = Series(id = "6001", title = "凡骨", tags = "漫剧 · 修仙")
        val s2 = Series(id = "6002", title = "凡骨·第二季", tags = "漫剧 · 修仙")
        val s3 = Series(id = "6003", title = "凡骨（第三季）：破界", tags = "漫剧 · 修仙")
        val unrelated = Series(id = "6099", title = "凡骨修仙传", tags = "漫剧 · 修仙")
        val resolver =
            NextDramaResolver(
                fetchRelated = { emptyList() },
                searchSeries = { listOf(s1, s2, s3, unrelated) },
                fetchDiscoveryGroups = { emptyList() },
                fetchDiscoveryItems = { emptyList() },
                fetchRecommended = { emptyList() },
            )

        // 从第一季进详情页：应自动补齐第二季和第三季，不混入《凡骨修仙传》
        val fromS1 = resolver.resolveRelatedWorks(s1)
        assertEquals(listOf("6002", "6003"), fromS1.map { it.series.id })
        assertEquals("第2季", fromS1[0].season)
        assertEquals("第3季", fromS1[1].season)

        // 从第二季进详情页：应自动补齐第一季和第三季
        val fromS2 = resolver.resolveRelatedWorks(s2)
        assertEquals(listOf("6001", "6003"), fromS2.map { it.series.id })
        assertEquals("第1季", fromS2[0].season)
        assertEquals("第3季", fromS2[1].season)

        // 播完第一季自动无感连播应直接选中第二季
        val next = resolver.resolve(s1)
        assertNotNull(next)
        assertEquals("6002", next!!.series.id)
        assertEquals(NextDramaReason.NEXT_SEASON, next.reason)
    }
}
