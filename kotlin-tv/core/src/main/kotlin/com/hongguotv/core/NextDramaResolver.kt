// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/** 自动连播下一部剧的命中原因，供界面向观众展示清晰的轻提示。 */
enum class NextDramaReason {
    NEXT_SEASON,
    RELATED_WORK,
    SIMILAR_GENRE,
    RECOMMENDED,
}

data class NextDramaPick(
    val series: Series,
    val reason: NextDramaReason,
    val label: String,
) {
    fun toastText(): String =
        when (reason) {
            NextDramaReason.NEXT_SEASON ->
                "本季已播完 · 自动连播${label.ifBlank { "下一季" }}《${series.title}》"
            NextDramaReason.RELATED_WORK ->
                "本剧已播完 · 自动连播相关剧《${series.title}》"
            NextDramaReason.SIMILAR_GENRE ->
                if (label.isNotBlank()) "本剧已播完 · 为您连播相似题材($label)《${series.title}》"
                else "本剧已播完 · 为您连播相似题材《${series.title}》"
            NextDramaReason.RECOMMENDED ->
                "本剧已播完 · 为您连播精选短剧《${series.title}》"
        }
}

/**
 * 整部剧播完后的「下一部」决策引擎（手机端与电脑端共用）：
 * 1. 优先通过官方相关作品识别同系列下一季（如第一季 → 第二季）；
 * 2. 若官方相关接口未挂载，用剧名主干搜索精确校验下一季（支持 第N季 / 第N部 / 末尾数字N）；
 * 3. 若没有下一季，依次尝试：官方同系列相关作品 → 按当前剧题材标签查 8 维分类相似剧 → 标签关键词搜索；
 * 4. 最后用同大类推荐流兜底，同时基于 [excludedIds] 严格去重防循环。
 */
class NextDramaResolver(
    private val fetchRelated: (String) -> List<RelatedWork>,
    private val searchSeries: (String) -> List<Series>,
    private val fetchDiscoveryGroups: () -> List<DiscoveryGroup>,
    private val fetchDiscoveryItems: (DiscoverySelection) -> List<Series>,
    private val fetchRecommended: (DramaCategory?) -> List<Series>,
) {
    fun resolve(
        current: Series,
        excludedIds: Set<String> = emptySet(),
    ): NextDramaPick? {
        val blocked = excludedIds + current.id
        val relatedRows = runCatching { fetchRelated(current.id) }.getOrDefault(emptyList())

        // 1. 官方相关作品直接定位下一季
        val officialNextSeason =
            runCatching {
                RelatedWorks.nextSeason(current, relatedRows) { id ->
                    runCatching { fetchRelated(id) }.getOrDefault(emptyList())
                }
            }.getOrNull()
        if (officialNextSeason != null && !officialNextSeason.upcoming && officialNextSeason.series.id !in blocked) {
            return NextDramaPick(
                series = officialNextSeason.series,
                reason = NextDramaReason.NEXT_SEASON,
                label = officialNextSeason.season.ifBlank { "下一季" },
            )
        }

        // 2. 搜索兜底寻找下一季（兼容短剧/漫剧、官方相关页未关联、命名含「第N部 / 括号 / 副标题 / 数字2」）
        val parsed = parseTitleSeason(current.title)
        if (parsed.stem.length >= 2) {
            val targetSeason = parsed.season + 1
            val searchQuery = parsed.rawBase.take(24).ifBlank { parsed.stem.take(24) }
            val candidates = runCatching { searchSeries(searchQuery) }.getOrDefault(emptyList())
            val matchedSeason =
                candidates.firstOrNull { candidate ->
                    candidate.id !in blocked && isExactNextSeason(parsed, targetSeason, candidate.title)
                }
            if (matchedSeason != null) {
                return NextDramaPick(
                    series = matchedSeason,
                    reason = NextDramaReason.NEXT_SEASON,
                    label = "第${targetSeason}季",
                )
            }
        }

        // 3a. 无下一季时：优先官方同 IP / 相关作品
        val playableRelated = relatedRows.filterNot { it.upcoming || it.series.id in blocked }
        val nextRelated = RelatedWorks.nextSeries(current, playableRelated)
        if (nextRelated != null && nextRelated.series.id !in blocked) {
            return NextDramaPick(
                series = nextRelated.series,
                reason = NextDramaReason.RELATED_WORK,
                label = nextRelated.season.ifBlank { "相关推荐" },
            )
        }

        // 3b. 按当前剧题材标签匹配 8 维分类筛选中的同类剧
        val currentTags = extractTags(current)
        if (currentTags.isNotEmpty()) {
            val groups = runCatching { fetchDiscoveryGroups() }.getOrDefault(emptyList())
            val matched = findByDiscoveryTags(currentTags, groups, blocked)
            if (matched != null) return matched

            // 3c. 分类维度未命中时，直接用前 1~2 个题材词搜索相似剧
            val keyword = currentTags.take(2).joinToString(" ").take(24)
            if (keyword.isNotBlank()) {
                val searched =
                    runCatching { searchSeries(keyword) }
                        .getOrDefault(emptyList())
                        .filterNot { it.id in blocked }
                val best = rankByTagOverlap(currentTags, searched).firstOrNull()
                if (best != null) {
                    return NextDramaPick(
                        series = best,
                        reason = NextDramaReason.SIMILAR_GENRE,
                        label = currentTags.first(),
                    )
                }
            }
        }

        // 4. 兜底推荐流（按当前剧大类匹配：AI剧 / 漫剧 / 综合推荐）
        val fallbackCategory = inferDramaCategory(current)
        val rec =
            runCatching { fetchRecommended(fallbackCategory) }
                .getOrDefault(emptyList())
                .firstOrNull { it.id !in blocked }
                ?: if (fallbackCategory != null) {
                    runCatching { fetchRecommended(null) }
                        .getOrDefault(emptyList())
                        .firstOrNull { it.id !in blocked }
                } else null
        return rec?.let {
            NextDramaPick(
                series = it,
                reason = NextDramaReason.RECOMMENDED,
                label = fallbackCategory?.label ?: "精选推荐",
            )
        }
    }

    /**
     * 详情页「相关季与同系列」增强查询：
     * 先读官方相关作品，再基于剧名主干跨短剧/漫剧搜索补齐官方漏挂的同系列其他季（如《凡骨》↔《凡骨第二季》），
     * 严格校验标题主干一致，避免混入无关剧集。
     */
    fun resolveRelatedWorks(current: Series): List<RelatedWork> {
        val official = runCatching { fetchRelated(current.id) }.getOrDefault(emptyList())
        val parsed = parseTitleSeason(current.title)
        if (parsed.stem.length < 2) return RelatedWorks.ordered(current, official)

        val query = parsed.rawBase.take(24).ifBlank { parsed.stem.take(24) }
        val searched = runCatching { searchSeries(query) }.getOrDefault(emptyList())
        val existingIds = official.mapTo(hashSetOf()) { it.series.id }.apply { add(current.id) }
        val supplemented =
            searched.mapNotNull { cand ->
                if (cand.id in existingIds) return@mapNotNull null
                val seasonNum = matchSameSeriesSeason(parsed, cand.title) ?: return@mapNotNull null
                existingIds += cand.id
                RelatedWork(
                    series = cand,
                    season = "第${seasonNum}季",
                    upcoming = false,
                    seasonIndex = seasonNum,
                    rawTag = "",
                )
            }
        return RelatedWorks.ordered(current, official + supplemented)
    }

    private fun findByDiscoveryTags(
        currentTags: List<String>,
        groups: List<DiscoveryGroup>,
        blocked: Set<String>,
    ): NextDramaPick? {
        if (groups.isEmpty()) return null

        // 先匹配大类（AI剧/漫剧/真人剧），再按 主题 > 设定 > 背景 匹配具体题材
        val genreGroup = groups.firstOrNull { it.type == "genre" }
        var baseSelection = DiscoverySelection()
        if (genreGroup != null) {
            val matchedGenre = matchFilterOption(currentTags, genreGroup.options)
            if (matchedGenre != null) {
                baseSelection = baseSelection.choose("genre", matchedGenre.id)
            }
        }

        val dimOrder = listOf("category_dim_theme", "category_dim_role", "category_dim_epoch")
        val matchedDims = mutableListOf<Pair<String, DiscoveryFilter>>()
        for (dimType in dimOrder) {
            val group = groups.firstOrNull { it.type == dimType } ?: continue
            val option = matchFilterOption(currentTags, group.options) ?: continue
            matchedDims += dimType to option
            if (matchedDims.size >= 2) break
        }
        if (matchedDims.isEmpty()) return null

        // 先尝试双维度交集；若过窄为空，则回退到主维度
        val selectionAttempts =
            buildList {
                if (matchedDims.size >= 2) {
                    var sel = baseSelection
                    matchedDims.forEach { (type, opt) -> sel = sel.choose(type, opt.id) }
                    add(sel to matchedDims.joinToString("·") { it.second.label })
                }
                val (firstType, firstOpt) = matchedDims.first()
                add(baseSelection.choose(firstType, firstOpt.id) to firstOpt.label)
            }

        for ((selection, label) in selectionAttempts) {
            val items =
                runCatching { fetchDiscoveryItems(selection) }
                    .getOrDefault(emptyList())
                    .filterNot { it.id in blocked }
            val best = rankByTagOverlap(currentTags, items).firstOrNull()
            if (best != null) {
                return NextDramaPick(
                    series = best,
                    reason = NextDramaReason.SIMILAR_GENRE,
                    label = label,
                )
            }
        }
        return null
    }

    internal data class ParsedTitle(
        val rawBase: String,
        val stem: String,
        val season: Int,
        val hadExplicitSeason: Boolean,
    )

    companion object {
        // 支持：第N季 / 第N部 / （第N季） / 第N季：副标题 / 末尾数字2~99 / 数字2~99：副标题 / （上/下）
        private val seasonMarkerRegex =
            Regex(
                """[\s·•:：\-—(（【\[]*(?:第\s*([0-9零〇一二两三四五六七八九十百]+)\s*[季部](?:\s*(?:完结篇|完結篇))?|([2-9]|[1-9][0-9]))[)）】\]]*(?:\s*[:：\-—·•]\s*.*)?$"""
            )
        private val upperLowerRegex =
            Regex("""[\s·•:：\-—(（【\[]*([上下])[部季篇]?[)）】\]]*$""")
        private val punctRegex = Regex("[\\p{P}\\p{Z}\\s]")
        private val tagSplitRegex = Regex("[·•/|｜,，、\\s]+")
        private val nonGenreTagRegex = Regex("^(?:全?\\d+集|共\\d+集|已完结|完结|更新中|连载中|待上线|热播|免费|短剧)$")

        @Volatile
        private var cachedGroups: List<DiscoveryGroup> = emptyList()

        fun fromRepository(
            repo: ContentRepository,
            accountProvider: () -> AccountCredentials? = { null },
            groupsProvider: () -> List<DiscoveryGroup> = { emptyList() },
        ): NextDramaResolver =
            NextDramaResolver(
                fetchRelated = { id -> repo.related(id) },
                searchSeries = { query ->
                    // 同时覆盖真人短剧与漫剧/AI剧，避免漫剧（如《凡骨》）第二季被单通道搜索漏掉
                    val shortItems = runCatching { repo.search(query, 1, ContentType.SHORT).items }.getOrDefault(emptyList())
                    val comicItems = runCatching { repo.search(query, 1, ContentType.COMIC).items }.getOrDefault(emptyList())
                    (shortItems + comicItems).distinctBy { it.id }
                },
                fetchDiscoveryGroups = {
                    val provided = groupsProvider()
                    if (provided.isNotEmpty()) {
                        cachedGroups = provided
                        provided
                    } else if (cachedGroups.isNotEmpty()) {
                        cachedGroups
                    } else {
                        val fetched = runCatching { repo.filteredDiscovery(DiscoverySelection()).groups }.getOrDefault(emptyList())
                        if (fetched.isNotEmpty()) cachedGroups = fetched
                        fetched
                    }
                },
                fetchDiscoveryItems = { selection ->
                    runCatching { repo.filteredDiscovery(selection).items }.getOrDefault(emptyList())
                },
                fetchRecommended = { category ->
                    runCatching {
                        RecommendationFeed(
                            http = repo.http,
                            account = accountProvider(),
                            cursor = RecommendationCursor(),
                            category = category,
                            playbackSession = PlaybackDeviceSession.shared,
                        ).page(1).items
                    }.getOrDefault(emptyList())
                },
            )

        internal fun parseTitleSeason(title: String): ParsedTitle {
            val trimmed = title.trim()
            val match = seasonMarkerRegex.find(trimmed)
            if (match != null && match.range.first > 0) {
                val rawNum = match.groupValues[1].ifBlank { match.groupValues[2] }
                val num = parseSeasonNum(rawNum)
                if (num != null) {
                    val rawBase = trimmed.substring(0, match.range.first).trim()
                    val stem = normalizeStem(rawBase)
                    if (stem.length >= 2) {
                        return ParsedTitle(
                            rawBase = rawBase,
                            stem = stem,
                            season = num,
                            hadExplicitSeason = true,
                        )
                    }
                }
            }
            val ulMatch = upperLowerRegex.find(trimmed)
            if (ulMatch != null && ulMatch.range.first > 0) {
                val rawBase = trimmed.substring(0, ulMatch.range.first).trim()
                val stem = normalizeStem(rawBase)
                if (stem.length >= 2) {
                    val season = if (ulMatch.groupValues[1] == "下") 2 else 1
                    return ParsedTitle(
                        rawBase = rawBase,
                        stem = stem,
                        season = season,
                        hadExplicitSeason = true,
                    )
                }
            }
            return ParsedTitle(
                rawBase = trimmed,
                stem = normalizeStem(trimmed),
                season = 1,
                hadExplicitSeason = false,
            )
        }

        internal fun matchSameSeriesSeason(
            current: ParsedTitle,
            candidateTitle: String,
        ): Int? {
            if (current.stem.length < 2) return null
            val cand = parseTitleSeason(candidateTitle)
            if (cand.stem != current.stem) return null
            // 至少其中一方带显式季号（避免两个重名但都不是分季的无关剧互相误连），
            // 或者季号明确不同（如《凡骨》season=1 与《凡骨第二季》season=2）
            if (!cand.hadExplicitSeason && !current.hadExplicitSeason) return null
            return cand.season
        }

        internal fun isExactNextSeason(
            current: ParsedTitle,
            targetSeason: Int,
            candidateTitle: String,
        ): Boolean {
            val cand = parseTitleSeason(candidateTitle)
            return cand.hadExplicitSeason &&
                cand.season == targetSeason &&
                cand.stem.isNotBlank() &&
                cand.stem == current.stem
        }

        internal fun extractTags(series: Series): List<String> {
            val raw =
                buildList {
                    if (series.tags.isNotBlank()) addAll(series.tags.split(tagSplitRegex))
                }
            return raw
                .map { it.trim() }
                .filter { it.length in 2..12 && !nonGenreTagRegex.matches(it) }
                .distinct()
        }

        internal fun inferDramaCategory(series: Series): DramaCategory? {
            val text = "${series.tags} ${series.badge} ${series.title}".uppercase()
            return when {
                text.contains("AI剧") || text.contains("AI 剧") || text.contains("AI短剧") -> DramaCategory.AI
                text.contains("漫剧") || text.contains("动态漫") || text.contains("漫画") -> DramaCategory.COMIC
                else -> null
            }
        }

        private fun normalizeStem(value: String): String =
            value.trim().replace(punctRegex, "").lowercase()

        private fun parseSeasonNum(value: String): Int? {
            value.toIntOrNull()?.let { return it.takeIf { n -> n in 1..99 } }
            val digits = "零一二三四五六七八九"
            var total = 0
            var digit = 0
            for (c in value) {
                when (c) {
                    '十', '百' -> {
                        total += maxOf(1, digit) * if (c == '十') 10 else 100
                        digit = 0
                    }
                    '两' -> digit = 2
                    '〇' -> digit = 0
                    else -> {
                        digit = digits.indexOf(c)
                        if (digit < 0) return null
                    }
                }
            }
            return (total + digit).takeIf { it in 1..99 }
        }

        private fun matchFilterOption(
            tags: List<String>,
            options: List<DiscoveryFilter>,
        ): DiscoveryFilter? {
            val normalizedOptions = options.filter { it.label.isNotBlank() && it.label != "全部" }
            // 先精确相等，再做包含匹配
            for (tag in tags) {
                normalizedOptions.firstOrNull { it.label.equals(tag, ignoreCase = true) }?.let { return it }
            }
            for (tag in tags) {
                normalizedOptions.firstOrNull { opt ->
                    opt.label.length >= 2 && (opt.label.contains(tag, ignoreCase = true) || tag.contains(opt.label, ignoreCase = true))
                }?.let { return it }
            }
            return null
        }

        private fun rankByTagOverlap(currentTags: List<String>, candidates: List<Series>): List<Series> {
            val tagSet = currentTags.map { it.lowercase() }.toSet()
            return candidates
                .mapIndexed { idx, s ->
                    val candTags = extractTags(s).map { it.lowercase() }.toSet()
                    val overlap = candTags.count { t -> t in tagSet || tagSet.any { cur -> t.contains(cur) || cur.contains(t) } }
                    val score = overlap * 100 - idx
                    s to score
                }
                .sortedByDescending { it.second }
                .map { it.first }
        }
    }
}
