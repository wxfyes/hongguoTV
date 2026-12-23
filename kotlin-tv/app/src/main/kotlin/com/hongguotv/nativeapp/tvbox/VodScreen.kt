// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.tvbox

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import com.hongguotv.nativeapp.TvStyle
import com.hongguotv.nativeapp.TvTools
import java.util.concurrent.Executors

/**
 * TV 端经典 OK影视风格「影视」点播首页（无冗余直播入口）：
 * - 第 1 行：当前站点大标题（点击直接切换全部影视源）+ 右侧实时时间日期；
 * - 第 2 行：分类横栏（首页 / 电影 / 国产剧 / 美剧 / 韩剧…，就地刷新高亮不丢焦点）；
 * - 第 3 行：大卡片快捷功能行（🔍 搜索 / ☆ 收藏 / 🕒 历史 / 🔄 换源 / 📱 扫码推源 / 🔁 刷新）；
 * - 第 4 块（首页展示）：「最近观看」横排 5 列卡片（带左上角来源站点标 + 底部上次看到第几集）；
 * - 第 5 块：「更新推荐」5 列高清海报网格（或当前分类片单与翻页）。
 */
internal class VodScreen(
    private val activity: Activity,
    private val tools: TvTools,
    private val loadCover: (ImageView, String) -> Unit,
    private val onOpenPhoneConfig: (View) -> Unit,
) : LinearLayout(activity) {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hongguotv-vod-worker").apply { isDaemon = true }
    }
    @Volatile private var closed = false
    private var serial = 0

    private var config: TvBoxConfig? = null
    private var orderedSites: List<TvBoxSite> = emptyList()
    private var currentSite: TvBoxSite? = null
    private var categories: List<VodCategory> = emptyList()
    private var selectedCategoryId: String = ""
    private var items: List<VodItem> = emptyList()
    private var currentPage = 1
    private var hasMore = false

    private val siteTitleBtn = TextView(activity)
    private val statusText = TextView(activity).apply {
        textSize = 14f
        setTextColor(TvStyle.muted)
        setPadding(0, dp(10), 0, dp(10))
    }
    private val categoryRow = LinearLayout(activity).apply { orientation = HORIZONTAL }
    private val actionCardsRow = LinearLayout(activity).apply { orientation = HORIZONTAL }
    private val recentSection = LinearLayout(activity).apply { orientation = VERTICAL }
    private val recentRow = LinearLayout(activity).apply { orientation = HORIZONTAL }
    private val recommendHeading = TextView(activity).apply {
        text = "更新推荐"
        textSize = 17f
        setTextColor(TvStyle.text)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    private val gridContainer = LinearLayout(activity).apply { orientation = VERTICAL }
    private val posterBindings = mutableListOf<Pair<ImageView, String>>()
    private var lastFocusedCard: View? = null
    private lateinit var firstFocusable: View

    init {
        orientation = VERTICAL
        TvBoxEngine.ensureInit(activity, activity)

        // ==================== 第 1 行：站点大标题（点击换源）+ 右侧实时时间 ====================
        val header = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        siteTitleBtn.apply {
            text = "影视 · 加载中… ▾"
            textSize = 20f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            isFocusable = true
            isClickable = true
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(12), dp(6), dp(14), dp(6))
            fun paint(focused: Boolean) {
                background = TvStyle.shape(
                    activity,
                    if (focused) TvStyle.text else Color.TRANSPARENT,
                    border = if (focused) TvStyle.accent else Color.TRANSPARENT,
                    radius = 10,
                )
                setTextColor(if (focused) TvStyle.background else TvStyle.text)
            }
            paint(false)
            setOnFocusChangeListener { _, focused -> paint(focused) }
            setOnClickListener { showSitePicker(this) }
        }
        val clock = TextClock(activity).apply {
            format24Hour = "HH:mm  MM/dd E"
            format12Hour = "HH:mm  MM/dd E"
            textSize = 14f
            setTextColor(TvStyle.muted)
        }
        header.addView(siteTitleBtn, LayoutParams(0, -2, 1f).apply { rightMargin = dp(12) })
        header.addView(clock, LayoutParams(-2, -2))
        addView(header, LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        // ==================== 第 2 行：分类横栏（首页 / 电影 / 剧集 / …） ====================
        val catScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            addView(categoryRow)
        }
        addView(catScroll, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        // 主体滚动区：快捷大功能卡 + 最近观看 + 更新推荐/分类网格
        val contentBody = LinearLayout(activity).apply { orientation = VERTICAL }

        // ==================== 第 3 行：大卡片快捷功能行（去直播，对齐图 4） ====================
        val searchCard = bigActionCard("🔍", "搜索") { openSearchPage() }
        val favCard = bigActionCard("☆", "收藏") { showFavoritesDialog(it) }
        val histCard = bigActionCard("🕒", "历史") { showHistoryDialog(it) }
        val switchCard = bigActionCard("⇄", "换源") { showSitePicker(it) }
        val pushCard = bigActionCard("☁", "扫码推源") { onOpenPhoneConfig(it) }
        val refreshCard = bigActionCard("↻", "刷新") { loadAll(forceConfig = true) }
        firstFocusable = searchCard
        listOf(searchCard, favCard, histCard, switchCard, pushCard, refreshCard).forEachIndexed { i, card ->
            actionCardsRow.addView(
                card,
                LayoutParams(0, dp(52), 1f).apply { if (i < 5) rightMargin = dp(10) },
            )
        }
        contentBody.addView(actionCardsRow, LayoutParams(-1, -2).apply { bottomMargin = dp(16) })

        // ==================== 第 4 块：「最近观看」横排 5 列卡片 ====================
        val recentHeading = TextView(activity).apply {
            text = "最近观看"
            textSize = 17f
            setTextColor(TvStyle.text)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        recentSection.addView(recentHeading, LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        val recentScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            addView(recentRow)
        }
        recentSection.addView(recentScroll, LayoutParams(-1, -2))
        recentSection.visibility = View.GONE
        contentBody.addView(recentSection, LayoutParams(-1, -2).apply { bottomMargin = dp(16) })

        // ==================== 第 5 块：「更新推荐」/ 分类片单 ====================
        contentBody.addView(recommendHeading, LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        contentBody.addView(statusText, LayoutParams(-1, -2))
        contentBody.addView(gridContainer, LayoutParams(-1, -2))

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            addView(contentBody, LayoutParams(-1, -2))
        }
        addView(scroll, LayoutParams(-1, 0, 1f))
    }

    fun entry(): View = firstFocusable

    fun start(focusNav: Boolean) {
        renderRecentHistory()
        loadAll(forceConfig = false)
        if (!focusNav) post { firstFocusable.requestFocus() }
    }

    fun onHostResume() {
        if (closed) return
        // 返回影视首页时同步刷新「最近观看」，并从磁盘缓存瞬时重绘全部海报，保留滚动位置与焦点。
        renderRecentHistory()
        posterBindings.forEach { (poster, url) -> loadCover(poster, url) }
        lastFocusedCard?.takeIf { it.isAttachedToWindow }?.let { card ->
            card.post { card.requestFocus() }
        }
    }

    fun reloadFromConfig() {
        loadAll(forceConfig = true)
    }

    fun close() {
        closed = true
        serial++
        worker.shutdownNow()
    }

    private fun openSearchPage() {
        val intent = Intent(activity, VodSearchActivity::class.java)
            .putExtra("siteKey", currentSite?.key.orEmpty())
        activity.startActivity(intent)
    }

    private fun loadAll(forceConfig: Boolean, targetSiteKey: String? = null) {
        val ticket = ++serial

        if (!forceConfig) {
            val cached = TvBoxEngine.getPrefetchedHome(targetSiteKey)
            if (cached != null) {
                applyLoadedHome(cached.config, cached.orderedSites, cached.activeSite, cached.page)
                return
            }
        }

        statusText.visibility = View.VISIBLE
        statusText.text = if (forceConfig) "正在刷新影视配置与爬虫…" else "正在加载影视站点…"
        gridContainer.removeAllViews()
        categoryRow.removeAllViews()

        worker.execute {
            try {
                if (!forceConfig) {
                    val awaited = TvBoxEngine.awaitPrefetchedHome(targetSiteKey)
                    if (awaited != null) {
                        main.post {
                            if (closed || ticket != serial) return@post
                            applyLoadedHome(awaited.config, awaited.orderedSites, awaited.activeSite, awaited.page)
                        }
                        return@execute
                    }
                }
                val cfg = TvBoxEngine.loadConfig(forceReload = forceConfig)
                val sites = TvBoxEngine.orderedSites(cfg)
                if (sites.isEmpty()) throw IllegalStateException("该配置未包含支持的影视站点")
                val chosen = TvBoxEngine.resolveSite(cfg, targetSiteKey) ?: sites.first()
                TvBoxEngine.store.selectedSiteKey = chosen.key

                val candidates = if (targetSiteKey != null) listOf(chosen)
                else listOf(chosen) + sites.filter { it.isDirectPriority && it.key != chosen.key }.take(2)
                var loadedPage: VodPage? = null
                var activeSite = chosen
                var lastErr: Throwable? = null
                for (site in candidates) {
                    if (closed || ticket != serial) return@execute
                    try {
                        loadedPage = TvBoxEngine.siteClient.home(site, cfg.spider)
                        activeSite = site
                        if (loadedPage.items.isNotEmpty() || loadedPage.categories.isNotEmpty()) break
                    } catch (e: Throwable) {
                        lastErr = e
                    }
                }
                val page = loadedPage ?: throw (lastErr ?: IllegalStateException("加载站点失败"))
                TvBoxEngine.store.selectedSiteKey = activeSite.key
                TvBoxEngine.cacheVodHome(cfg, sites, activeSite, page)
                main.post {
                    if (closed || ticket != serial) return@post
                    applyLoadedHome(cfg, sites, activeSite, page)
                }
            } catch (e: Throwable) {
                main.post {
                    if (closed || ticket != serial) return@post
                    config = TvBoxEngine.currentConfig()
                    orderedSites = config?.let { TvBoxEngine.orderedSites(it) }.orEmpty()
                    statusText.visibility = View.VISIBLE
                    statusText.text = "加载影视失败：${e.message ?: "请点击「换源」或「扫码推源」"}"
                }
            }
        }
    }

    private fun applyLoadedHome(cfg: TvBoxConfig, sites: List<TvBoxSite>, activeSite: TvBoxSite, page: VodPage) {
        config = cfg
        orderedSites = sites
        currentSite = activeSite
        categories = page.categories
        selectedCategoryId = ""
        items = page.items
        currentPage = 1
        hasMore = false
        siteTitleBtn.text = "${activeSite.name}（共 ${sites.size} 源）▾"
        statusText.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        if (items.isEmpty()) statusText.text = "该站点首页暂无推荐片单，请点上方分类或「换源」"
        updateHomeSectionVisibility()
        renderCategories()
        renderRecentHistory()
        renderGrid()
        if (!hasFocus()) {
            post { firstFocusable.requestFocus() }
        }
    }

    private fun loadCategory(tid: String, pageNum: Int) {
        val cfg = config ?: return
        val site = currentSite ?: return
        val ticket = ++serial
        if (pageNum == 1) {
            selectedCategoryId = tid
            items = emptyList()
            gridContainer.removeAllViews()
            updateCategoryChipVisuals()
            updateHomeSectionVisibility()
        }
        statusText.visibility = View.VISIBLE
        statusText.text = if (pageNum == 1) "正在加载分类片单…" else "正在加载第 $pageNum 页…"

        worker.execute {
            try {
                val page = if (tid.isEmpty()) {
                    TvBoxEngine.siteClient.home(site, cfg.spider)
                } else {
                    TvBoxEngine.siteClient.category(site, cfg.spider, tid, pageNum)
                }
                main.post {
                    if (closed || ticket != serial) return@post
                    currentPage = pageNum
                    hasMore = tid.isNotEmpty() && page.hasMore
                    items = if (pageNum == 1) page.items else (items + page.items).distinctBy { "${it.siteKey}:${it.id}" }
                    statusText.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
                    if (items.isEmpty()) statusText.text = "该分类暂无影片，可切换其他分类或站点"
                    renderGrid()
                }
            } catch (e: Throwable) {
                main.post {
                    if (closed || ticket != serial) return@post
                    statusText.visibility = View.VISIBLE
                    statusText.text = "加载分类失败：${e.message ?: "请切换其他站点重试"}"
                }
            }
        }
    }

    private fun updateHomeSectionVisibility() {
        val isHome = selectedCategoryId.isEmpty()
        actionCardsRow.visibility = if (isHome) View.VISIBLE else View.GONE
        if (!isHome) {
            recentSection.visibility = View.GONE
            val catName = categories.firstOrNull { it.id == selectedCategoryId }?.name.orEmpty()
            recommendHeading.text = catName.ifBlank { "分类片单" }
        } else {
            recommendHeading.text = "更新推荐"
            renderRecentHistory()
        }
    }

    private fun renderRecentHistory() {
        recentRow.removeAllViews()
        if (selectedCategoryId.isNotEmpty()) {
            recentSection.visibility = View.GONE
            return
        }
        val history = TvBoxEngine.store.loadHistory().take(20)
        if (history.isEmpty()) {
            recentSection.visibility = View.GONE
            return
        }
        recentSection.visibility = View.VISIBLE
        history.forEachIndexed { idx, h ->
            val card = recentHistoryCard(h)
            recentRow.addView(
                card,
                LayoutParams(dp(156), -2).apply { if (idx < history.lastIndex) rightMargin = dp(10) },
            )
        }
    }

    private fun recentHistoryCard(h: VodHistoryEntry): LinearLayout {
        val card = LinearLayout(activity).apply {
            orientation = VERTICAL
            isFocusable = true
            isClickable = true
            setPadding(dp(5), dp(5), dp(5), dp(7))
        }
        val coverBox = FrameLayout(activity)
        val poster = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(TvStyle.raised)
        }
        coverBox.addView(poster, FrameLayout.LayoutParams(-1, dp(146)))

        // 左上角站点来源标（对齐图 4）
        if (h.siteName.isNotBlank()) {
            val siteBadge = TextView(activity).apply {
                text = h.siteName.take(8)
                textSize = 10f
                maxLines = 1
                setTextColor(Color.WHITE)
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = TvStyle.shape(activity, 0xCC1E293B.toInt(), radius = 5)
            }
            coverBox.addView(
                siteBadge,
                FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(4), dp(4), 0, 0) },
            )
        }

        // 海报底部半透明「上次看到 第X集」条（对齐图 4）
        val epLabel = h.episodeName.ifBlank { "第${h.episodeIndex + 1}集" }
        val progressBadge = TextView(activity).apply {
            text = "上次看到 $epLabel"
            textSize = 10f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.WHITE)
            setPadding(dp(6), dp(3), dp(6), dp(3))
            setBackgroundColor(0xC0000000.toInt())
        }
        coverBox.addView(progressBadge, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        card.addView(coverBox, LayoutParams(-1, dp(146)).apply { bottomMargin = dp(5) })

        val name = TextView(activity).apply {
            text = h.title
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(TvStyle.text)
        }
        card.addView(name, LayoutParams(-1, -2))

        fun paint(focused: Boolean) {
            card.background = TvStyle.shape(
                activity,
                if (focused) TvStyle.text else TvStyle.surface,
                border = if (focused) TvStyle.accent else Color.TRANSPARENT,
                radius = 10,
            )
            name.setTextColor(if (focused) TvStyle.background else TvStyle.text)
        }
        paint(false)
        card.setOnFocusChangeListener { _, focused -> paint(focused) }
        card.setOnClickListener {
            lastFocusedCard = card
            openVodDetail(VodItem(h.vodId, h.title, h.cover, "", h.siteKey, h.siteName))
        }
        if (h.cover.startsWith("http")) {
            loadCover(poster, h.cover)
        }
        return card
    }

    private fun renderCategories() {
        categoryRow.removeAllViews()
        val homeChip = categoryChip("首页", "") {
            if (selectedCategoryId.isNotEmpty()) loadCategory("", 1)
        }
        categoryRow.addView(homeChip, LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        categories.forEach { cat ->
            val chip = categoryChip(cat.name, cat.id) {
                if (selectedCategoryId != cat.id) loadCategory(cat.id, 1)
            }
            categoryRow.addView(chip, LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        }
    }

    private fun updateCategoryChipVisuals() {
        for (i in 0 until categoryRow.childCount) {
            val chip = categoryRow.getChildAt(i) as? TextView ?: continue
            val cid = chip.tag as? String ?: continue
            paintPill(chip, focused = chip.hasFocus(), selected = selectedCategoryId == cid, accent = false)
        }
    }

    private fun categoryChip(label: String, catId: String, onClick: () -> Unit): TextView {
        return TextView(activity).apply {
            tag = catId
            text = label
            textSize = 14f
            maxLines = 1
            isFocusable = true
            isClickable = true
            setPadding(dp(14), dp(7), dp(14), dp(7))
            paintPill(this, focused = false, selected = selectedCategoryId == catId, accent = false)
            setOnFocusChangeListener { _, focused ->
                paintPill(this, focused = focused, selected = selectedCategoryId == catId, accent = false)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun renderGrid() {
        gridContainer.removeAllViews()
        posterBindings.clear()
        lastFocusedCard = null
        if (items.isEmpty()) return
        val cols = 5
        var row: LinearLayout? = null
        items.forEachIndexed { idx, item ->
            if (idx % cols == 0) {
                row = LinearLayout(activity).apply { orientation = HORIZONTAL }
                gridContainer.addView(row, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
            }
            val card = posterCard(item) { openVodDetail(item) }
            row!!.addView(
                card,
                LayoutParams(0, -2, 1f).apply {
                    if (idx % cols < cols - 1) rightMargin = dp(10)
                },
            )
        }
        val rem = items.size % cols
        if (rem != 0 && row != null) {
            for (i in rem until cols) {
                row!!.addView(View(activity), LayoutParams(0, 1, 1f).apply {
                    if (i < cols - 1) rightMargin = dp(10)
                })
            }
        }
        if (hasMore && selectedCategoryId.isNotEmpty()) {
            val more = pill("加载更多（当前第 $currentPage 页）", accent = true) {
                loadCategory(selectedCategoryId, currentPage + 1)
            }
            gridContainer.addView(
                more,
                LayoutParams(-2, -2).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = dp(6)
                    bottomMargin = dp(16)
                },
            )
        }
    }

    private fun openVodDetail(item: VodItem) {
        val siteKey = item.siteKey.ifBlank { currentSite?.key.orEmpty() }
        val siteName = item.siteName.ifBlank { currentSite?.name.orEmpty() }
        if (siteKey.isBlank()) return
        val intent = Intent(activity, VodPlayerActivity::class.java)
            .putExtra("siteKey", siteKey)
            .putExtra("siteName", siteName)
            .putExtra("vodId", item.id)
            .putExtra("title", item.title)
            .putExtra("cover", item.cover)
        activity.startActivity(intent)
    }

    private fun showSitePicker(anchor: View) {
        if (orderedSites.isEmpty()) {
            tools.info("切换影视站点", "当前尚未加载到影视站点，请点击「扫码推源」检查 TVBox 接口地址。", anchor)
            return
        }
        val labels = orderedSites.map { site ->
            val currentMark = if (site.key == currentSite?.key) " · 当前" else ""
            val tag = if (site.isDirectPriority) "" else " [需配置/特殊]"
            "${site.name}$tag$currentMark"
        }
        tools.choose("选择影视站点（免登录直连优先）", labels, anchor, { idx ->
            loadAll(forceConfig = false, targetSiteKey = orderedSites[idx].key)
        })
    }

    private fun showFavoritesDialog(anchor: View) {
        val favs = TvBoxEngine.store.loadFavorites()
        if (favs.isEmpty()) {
            tools.info("影视收藏", "暂无收藏影片，点进影片详情页按「☆ 收藏」即可加入。", anchor)
            return
        }
        val labels = favs.map { f -> "${f.title}（${f.siteName}）" }
        tools.choose("影视收藏（${favs.size} 部）", labels, anchor, { idx ->
            val f = favs[idx]
            openVodDetail(VodItem(f.vodId, f.title, f.cover, f.remarks, f.siteKey, f.siteName))
        })
    }

    private fun showHistoryDialog(anchor: View) {
        val history = TvBoxEngine.store.loadHistory()
        if (history.isEmpty()) {
            tools.info("影视观看历史", "暂无影视观看记录，播放影片后会自动记录续播进度。", anchor)
            return
        }
        val labels = history.map { h ->
            val ep = h.episodeName.ifBlank { "正片" }
            "${h.title} · $ep（${h.siteName}）"
        } + "🗑 清空全部观看记录"
        tools.choose("影视观看历史", labels, anchor, { idx ->
            if (idx == history.size) {
                TvBoxEngine.store.clearHistory()
                renderRecentHistory()
            } else {
                val h = history[idx]
                openVodDetail(VodItem(h.vodId, h.title, h.cover, "", h.siteKey, h.siteName))
            }
        })
    }

    private fun bigActionCard(icon: String, label: String, onClick: (View) -> Unit): LinearLayout {
        val box = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val textTv = TextView(activity).apply {
            text = "$icon  $label"
            textSize = 15f
            maxLines = 1
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        box.addView(textTv, LayoutParams(-2, -2))
        fun paint(focused: Boolean) {
            box.background = TvStyle.shape(
                activity,
                if (focused) TvStyle.text else TvStyle.surface,
                border = if (focused) TvStyle.accent else TvStyle.outline,
                radius = 12,
            )
            textTv.setTextColor(if (focused) TvStyle.background else TvStyle.text)
        }
        paint(false)
        box.setOnFocusChangeListener { _, focused -> paint(focused) }
        box.setOnClickListener { onClick(box) }
        return box
    }

    private fun posterCard(item: VodItem, onClick: () -> Unit): LinearLayout {
        val card = LinearLayout(activity).apply {
            orientation = VERTICAL
            isFocusable = true
            isClickable = true
            setPadding(dp(5), dp(5), dp(5), dp(8))
        }
        val coverBox = FrameLayout(activity)
        val poster = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(TvStyle.raised)
        }
        coverBox.addView(poster, FrameLayout.LayoutParams(-1, dp(164)))
        if (item.remarks.isNotBlank()) {
            val badge = TextView(activity).apply {
                text = item.remarks
                textSize = 10f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(Color.WHITE)
                setPadding(dp(6), dp(2), dp(6), dp(2))
                setBackgroundColor(0xB8000000.toInt())
            }
            coverBox.addView(
                badge,
                FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                    setMargins(dp(4), 0, dp(4), dp(4))
                },
            )
        }
        card.addView(coverBox, LayoutParams(-1, dp(164)).apply { bottomMargin = dp(6) })

        val name = TextView(activity).apply {
            text = item.title
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(TvStyle.text)
        }
        card.addView(name, LayoutParams(-1, -2))

        fun paint(focused: Boolean) {
            card.background = TvStyle.shape(
                activity,
                if (focused) TvStyle.text else TvStyle.surface,
                border = if (focused) TvStyle.accent else Color.TRANSPARENT,
                radius = 10,
            )
            name.setTextColor(if (focused) TvStyle.background else TvStyle.text)
        }
        paint(false)
        card.setOnFocusChangeListener { _, focused -> paint(focused) }
        card.setOnClickListener {
            lastFocusedCard = card
            onClick()
        }
        if (item.cover.startsWith("http")) {
            posterBindings += poster to item.cover
            loadCover(poster, item.cover)
        }
        return card
    }

    private fun pill(label: String, selected: Boolean = false, accent: Boolean = false, onClick: (View) -> Unit): TextView {
        return TextView(activity).apply {
            text = label
            textSize = 13f
            maxLines = 1
            isFocusable = true
            isClickable = true
            setPadding(dp(13), dp(7), dp(13), dp(7))
            paintPill(this, focused = false, selected = selected, accent = accent)
            setOnFocusChangeListener { _, focused ->
                paintPill(this, focused = focused, selected = selected, accent = accent)
            }
            setOnClickListener { onClick(this) }
        }
    }

    private fun paintPill(view: TextView, focused: Boolean, selected: Boolean, accent: Boolean) {
        val fill = when {
            focused -> TvStyle.text
            accent -> TvStyle.accent
            selected -> TvStyle.raised
            else -> TvStyle.surface
        }
        val ink = when {
            focused -> TvStyle.background
            accent -> Color.WHITE
            selected -> TvStyle.accent
            else -> TvStyle.text
        }
        view.background = TvStyle.shape(activity, fill, border = if (selected) TvStyle.accent else TvStyle.outline, radius = 10)
        view.setTextColor(ink)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
