// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.tvbox

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.hongguotv.nativeapp.TvStyle
import com.hongguotv.nativeapp.TvTools
import java.util.concurrent.Executors

/**
 * TV 端独立「影视」点播大厅：
 * - 支持饭太硬等 TVBox 配置（type=3 JAR Spider 与 type=0/1 MacCMS 资源站）
 * - 支持顶部站点切换、分类浏览与翻页、多站并行聚合搜索、独立观看历史与手机扫码改源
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
    private val searchPool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "hongguotv-vod-search").apply { isDaemon = true }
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
    private var searchModeKeyword: String = ""

    private val siteLabel = TextView(activity).apply {
        textSize = 13f
        setTextColor(TvStyle.muted)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val statusText = TextView(activity).apply {
        textSize = 14f
        setTextColor(TvStyle.muted)
        setPadding(0, dp(16), 0, dp(16))
    }
    private val categoryRow = LinearLayout(activity).apply { orientation = HORIZONTAL }
    private val gridContainer = LinearLayout(activity).apply { orientation = VERTICAL }
    private val posterBindings = mutableListOf<Pair<ImageView, String>>()
    private var lastFocusedCard: View? = null
    private lateinit var firstFocusable: View

    init {
        orientation = VERTICAL
        TvBoxEngine.ensureInit(activity, activity)

        // 顶部栏
        val header = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(activity).apply {
            text = "影视"
            textSize = 22f
            setTextColor(TvStyle.text)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        header.addView(title, LayoutParams(-2, -2).apply { rightMargin = dp(12) })
        header.addView(siteLabel, LayoutParams(0, -2, 1f).apply { rightMargin = dp(10) })

        val siteBtn = pill("切换站点") { showSitePicker(it) }
        val searchBtn = pill("聚合搜索") { showSearchDialog() }
        val historyBtn = pill("观看历史") { showHistoryDialog(it) }
        val phoneBtn = pill("扫码配源") { onOpenPhoneConfig(it) }
        val refreshBtn = pill("刷新") { loadAll(forceConfig = true) }
        firstFocusable = siteBtn

        listOf(siteBtn, searchBtn, historyBtn, phoneBtn, refreshBtn).forEachIndexed { i, btn ->
            header.addView(btn, LayoutParams(-2, -2).apply { if (i < 4) rightMargin = dp(8) })
        }
        addView(header, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        // 分类栏
        val catScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            addView(categoryRow)
        }
        addView(catScroll, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        // 状态栏
        addView(statusText, LayoutParams(-1, -2))

        // 海报网格区
        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            addView(gridContainer, LayoutParams(-1, -2))
        }
        addView(scroll, LayoutParams(-1, 0, 1f))
    }

    fun entry(): View = firstFocusable

    fun start(focusNav: Boolean) {
        loadAll(forceConfig = false)
        if (!focusNav) post { firstFocusable.requestFocus() }
    }

    fun onHostResume() {
        if (closed) return
        // MainActivity.onStop() 会调用 artwork.cancelPage(clearMemory = true) 清空 ImageView，
        // 返回影视首页时从本地磁盘缓存瞬时重绘全部海报，保留当前列表、滚动位置与焦点。
        posterBindings.forEach { (poster, url) ->
            loadCover(poster, url)
        }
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
        searchPool.shutdownNow()
    }

    private fun loadAll(forceConfig: Boolean, targetSiteKey: String? = null) {
        val ticket = ++serial
        searchModeKeyword = ""

        // 命中启动后静默预加载缓存 -> 0 毫秒瞬间秒开影视首页！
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
                // 如果后台预加载刚好正在收尾，直接接管结果，绝不重复发起爬虫请求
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

                // 自动尝试首选站点；若未指定且首选失败，自动顺延最多 2 个直连站点，确保开箱即看。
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
                    statusText.text = "加载影视失败：${e.message ?: "请点击「切换站点」或「扫码配源」"}"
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
        siteLabel.text = "站点：${activeSite.name}（共 ${sites.size} 源）"
        statusText.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        if (items.isEmpty()) statusText.text = "该站点首页暂无片单，请点上方分类或切换其他站点"
        renderCategories()
        renderGrid()
        // 加载完片单后若焦点不在影视内容区内（例如从左栏刚切入或切站重建），焦点直接落回首张海报或顶部按钮
        if (!hasFocus()) {
            post {
                val firstCard = (gridContainer.getChildAt(0) as? LinearLayout)?.getChildAt(0)
                (firstCard ?: firstFocusable).requestFocus()
            }
        }
    }

    private fun loadCategory(tid: String, pageNum: Int) {
        val cfg = config ?: return
        val site = currentSite ?: return
        val ticket = ++serial
        searchModeKeyword = ""
        if (pageNum == 1) {
            selectedCategoryId = tid
            items = emptyList()
            gridContainer.removeAllViews()
            // 仅就地刷新分类按钮选中态，绝不 removeAllViews 导致焦点弹回左侧导航栏！
            updateCategoryChipVisuals()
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

    private fun executeAggregateSearch(keyword: String) {
        val clean = keyword.trim()
        if (clean.isEmpty()) return
        val cfg = config ?: return
        val ticket = ++serial
        searchModeKeyword = clean
        selectedCategoryId = "__search__"
        items = emptyList()
        hasMore = false
        categoryRow.removeAllViews()
        categoryRow.addView(pill("← 返回站点片单", accent = true) { loadAll(false, currentSite?.key) })
        gridContainer.removeAllViews()
        statusText.visibility = View.VISIBLE
        statusText.text = "正在多站聚合搜索「$clean」…"

        val targets = buildList {
            currentSite?.takeIf { it.searchable }?.let { add(it) }
            orderedSites.filter { it.searchable && it.isDirectPriority && it.key != currentSite?.key }
                .take(7)
                .forEach { add(it) }
        }
        if (targets.isEmpty()) {
            statusText.text = "当前配置没有支持搜索的站点"
            return
        }
        val merged = java.util.Collections.synchronizedList(mutableListOf<VodItem>())
        val remaining = java.util.concurrent.atomic.AtomicInteger(targets.size)

        targets.forEach { site ->
            searchPool.execute {
                if (closed || ticket != serial) return@execute
                val hits = runCatching {
                    TvBoxEngine.siteClient.search(site, cfg.spider, clean, 1)
                }.getOrDefault(emptyList())
                if (hits.isNotEmpty()) {
                    merged.addAll(hits)
                }
                val left = remaining.decrementAndGet()
                main.post {
                    if (closed || ticket != serial) return@post
                    val snapshot = synchronized(merged) { merged.distinctBy { "${it.siteKey}:${it.id}" } }
                    items = snapshot
                    if (left > 0) {
                        statusText.visibility = View.VISIBLE
                        statusText.text = "正在聚合搜索「$clean」…已找到 ${snapshot.size} 部（剩余 $left 个站点）"
                    } else {
                        statusText.visibility = if (snapshot.isEmpty()) View.VISIBLE else View.GONE
                        if (snapshot.isEmpty()) statusText.text = "未搜到「$clean」相关影视，可换关键词或切换影视配置"
                    }
                    if (snapshot.isNotEmpty() || left == 0) renderGrid()
                }
            }
        }
    }

    private fun renderCategories() {
        categoryRow.removeAllViews()
        val recommendChip = categoryChip("推荐", "") {
            if (selectedCategoryId.isNotEmpty()) loadCategory("", 1)
        }
        categoryRow.addView(recommendChip, LayoutParams(-2, -2).apply { rightMargin = dp(8) })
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
            textSize = 13f
            maxLines = 1
            isFocusable = true
            isClickable = true
            setPadding(dp(13), dp(7), dp(13), dp(7))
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
        if (hasMore && selectedCategoryId.isNotEmpty() && selectedCategoryId != "__search__") {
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
            tools.info("切换影视站点", "当前尚未加载到影视站点，请点击「扫码配源」检查 TVBox 接口地址。", anchor)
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

    private fun showSearchDialog() {
        val input = EditText(activity).apply {
            hint = "输入电影 / 电视剧 / 动画片名"
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setText(searchModeKeyword)
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF8A96A8.toInt())
        }
        val box = LinearLayout(activity).apply {
            orientation = VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(input, LayoutParams(-1, -2))
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("影视聚合搜索")
            .setView(box)
            .setPositiveButton("搜索") { _, _ -> executeAggregateSearch(input.text.toString()) }
            .setNegativeButton("取消", null)
            .create()
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                dialog.dismiss()
                executeAggregateSearch(input.text.toString())
                true
            } else false
        }
        dialog.show()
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
        }
        tools.choose("影视观看历史", labels, anchor, { idx ->
            val h = history[idx]
            openVodDetail(VodItem(h.vodId, h.title, h.cover, "", h.siteKey, h.siteName))
        })
    }

    private fun posterCard(item: VodItem, onClick: () -> Unit): LinearLayout {
        val card = LinearLayout(activity).apply {
            orientation = VERTICAL
            isFocusable = true
            isClickable = true
            setPadding(dp(6), dp(6), dp(6), dp(8))
        }
        val coverBox = FrameLayout(activity)
        val poster = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(TvStyle.raised)
        }
        coverBox.addView(poster, FrameLayout.LayoutParams(-1, dp(168)))
        if (item.remarks.isNotBlank() || searchModeKeyword.isNotBlank()) {
            val badgeText = buildString {
                if (searchModeKeyword.isNotBlank() && item.siteName.isNotBlank()) {
                    append(item.siteName.take(6))
                    if (item.remarks.isNotBlank()) append(" · ")
                }
                append(item.remarks)
            }
            val badge = TextView(activity).apply {
                text = badgeText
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
        card.addView(coverBox, LayoutParams(-1, dp(168)).apply { bottomMargin = dp(6) })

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
