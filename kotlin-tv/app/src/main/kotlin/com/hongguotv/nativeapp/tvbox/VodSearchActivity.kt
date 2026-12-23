// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.tvbox

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.github.catvod.utils.Util
import com.hongguotv.nativeapp.ArtworkLoader
import com.hongguotv.nativeapp.TvStyle
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * 优酷 + 爱奇艺双源中文影视拼音首字母联想服务（实测 133ms 秒回，支持输入 DPCQ -> 斗破苍穹等）。
 */
internal object VodSuggestApi {
    val HOT_DEFAULTS = listOf(
        "斗破苍穹", "凡人修仙传", "庆余年", "墨雨云间",
        "唐朝诡事录", "大奉打更人", "藏海传", "仙逆",
        "西游记", "甄嬛传", "狂飙", "三体",
        "吞噬星空", "遮天", "熊出没", "完美世界",
    )

    fun fetchSuggestions(http: OkHttpClient, query: String): List<String> {
        val clean = query.trim()
        if (clean.isEmpty()) return HOT_DEFAULTS
        val encoded = URLEncoder.encode(clean, "UTF-8")
        // 首选优酷联想（133ms，对 DPCQ 等拼音首字母支持极佳），失败再兜底爱奇艺
        val youku = runCatching {
            val req = Request.Builder()
                .url("https://tip.soku.com/search_tip_1?site=2&query=$encoded")
                .header("User-Agent", Util.CHROME)
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                parseYoukuJson(resp.body?.string().orEmpty())
            }
        }.getOrDefault(emptyList())
        if (youku.isNotEmpty()) return youku.take(18)

        val iqiyi = runCatching {
            val req = Request.Builder()
                .url("https://suggest.video.iqiyi.com/?if=mobile&key=$encoded")
                .header("User-Agent", Util.CHROME)
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                parseIqiyiJson(resp.body?.string().orEmpty())
            }
        }.getOrDefault(emptyList())
        return if (iqiyi.isNotEmpty()) iqiyi.take(18) else listOf(clean)
    }

    internal fun parseYoukuJson(raw: String): List<String> {
        val obj = runCatching { JSONObject(raw.trim()) }.getOrNull() ?: return emptyList()
        val arr = obj.optJSONArray("r") ?: return emptyList()
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val w = arr.optJSONObject(i)?.optString("w")?.trim().orEmpty()
            if (w.isNotEmpty()) out += w
        }
        return out.toList()
    }

    internal fun parseIqiyiJson(raw: String): List<String> {
        val obj = runCatching { JSONObject(raw.trim()) }.getOrNull() ?: return emptyList()
        val arr = obj.optJSONArray("data") ?: return emptyList()
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val w = arr.optJSONObject(i)?.optString("name")?.trim().orEmpty()
            if (w.isNotEmpty()) out += w
        }
        return out.toList()
    }
}

/**
 * OK影视同款三栏拼音首字母遥控器电视搜索页：
 * - 左栏：搜索历史（一键点搜 / 清空历史）
 * - 中栏：实时输入词 + 退格/清空/搜索/返回 + 6 列 A-Z / 0-9 大按键键盘
 * - 右栏：2 列实时中文影视联想建议（输入 DPCQ 即刻出「斗破苍穹」等，选词直接全屏多站并发聚合搜索）
 */
class VodSearchActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val suggestPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hongguotv-vod-suggest").apply { isDaemon = true }
    }
    private val searchPool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "hongguotv-vod-agg-search").apply { isDaemon = true }
    }
    private lateinit var artwork: ArtworkLoader

    private var queryText = ""
    private var suggestSerial = 0
    private var searchSerial = 0
    private var showingResults = false
    private var currentSiteKey = ""

    private lateinit var root: FrameLayout
    private lateinit var keyboardLayer: LinearLayout
    private lateinit var historyList: LinearLayout
    private lateinit var inputDisplay: TextView
    private lateinit var suggestGrid: LinearLayout
    private lateinit var firstKeyView: View

    // 聚合搜索结果层
    private lateinit var resultsLayer: LinearLayout
    private lateinit var resultTitle: TextView
    private lateinit var resultStatus: TextView
    private lateinit var resultGrid: LinearLayout
    private lateinit var backToKeyboardBtn: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TvBoxEngine.ensureInit(this, this)
        artwork = ArtworkLoader(this)
        currentSiteKey = intent.getStringExtra("siteKey").orEmpty()

        buildUi()
        renderHistory()
        renderSuggestions(VodSuggestApi.HOT_DEFAULTS)
        firstKeyView.post { firstKeyView.requestFocus() }
    }

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(TvStyle.background) }

        // ==================== 层 1：三栏拼音首字母搜索键盘 ====================
        keyboardLayer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(26), dp(22), dp(26), dp(20))
        }

        // 左栏（22%）：搜索历史
        val leftCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val leftHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val histHeading = TextView(this).apply {
            text = "历史"
            textSize = 20f
            setTextColor(TvStyle.text)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val clearHistBtn = pill("清空", compact = true) {
            TvBoxEngine.store.clearSearchHistory()
            renderHistory()
        }
        leftHeader.addView(histHeading, LinearLayout.LayoutParams(0, -2, 1f))
        leftHeader.addView(clearHistBtn, LinearLayout.LayoutParams(-2, -2))
        leftCol.addView(leftHeader, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        historyList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val histScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            addView(historyList, LinearLayout.LayoutParams(-1, -2))
        }
        leftCol.addView(histScroll, LinearLayout.LayoutParams(-1, 0, 1f))

        // 中栏（36%）：输入显示 + 快捷工具行 + 6 列 A-Z / 0-9 大按键
        val centerCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        inputDisplay = TextView(this).apply {
            text = "输入拼音首字母（如 DPCQ）"
            textSize = 20f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            setTextColor(TvStyle.muted)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = TvStyle.shape(this@VodSearchActivity, TvStyle.surface, border = TvStyle.outline, radius = 10)
        }
        centerCol.addView(inputDisplay, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        val toolRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val delBtn = keyBtn("⌫ 退格", accent = false) {
            if (queryText.isNotEmpty()) {
                queryText = queryText.dropLast(1)
                onQueryChanged()
            }
        }
        val clearBtn = keyBtn("清空", accent = false) {
            if (queryText.isNotEmpty()) {
                queryText = ""
                onQueryChanged()
            }
        }
        val goBtn = keyBtn("🔍 搜索", accent = true) {
            if (queryText.isNotBlank()) runAggregateSearch(queryText)
        }
        val closeBtn = keyBtn("返回", accent = false) { finish() }
        listOf(delBtn, clearBtn, goBtn, closeBtn).forEachIndexed { i, b ->
            toolRow.addView(b, LinearLayout.LayoutParams(0, dp(42), 1f).apply { if (i < 3) rightMargin = dp(6) })
        }
        centerCol.addView(toolRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        // 6 列 A-Z + 0-9 字母数字网格（共 36 键 = 6×6，遥控器按起来极其整齐顺手）
        val keys = ("ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789").map { it.toString() }
        var keyRow: LinearLayout? = null
        keys.forEachIndexed { idx, ch ->
            if (idx % 6 == 0) {
                keyRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                centerCol.addView(keyRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
            }
            val btn = keyBtn(ch, accent = false) {
                if (queryText.length < 20) {
                    queryText += ch
                    onQueryChanged()
                }
            }
            if (idx == 0) firstKeyView = btn
            keyRow!!.addView(
                btn,
                LinearLayout.LayoutParams(0, dp(44), 1f).apply { if (idx % 6 < 5) rightMargin = dp(6) },
            )
        }

        // 右栏（42%）：2 列中文联想建议
        val rightCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val suggestHeading = TextView(this).apply {
            text = "建议（选词直接多站聚合搜）"
            textSize = 20f
            setTextColor(TvStyle.text)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        rightCol.addView(suggestHeading, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        suggestGrid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val suggestScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            addView(suggestGrid, LinearLayout.LayoutParams(-1, -2))
        }
        rightCol.addView(suggestScroll, LinearLayout.LayoutParams(-1, 0, 1f))

        keyboardLayer.addView(leftCol, LinearLayout.LayoutParams(0, -1, 22f).apply { rightMargin = dp(18) })
        keyboardLayer.addView(centerCol, LinearLayout.LayoutParams(0, -1, 36f).apply { rightMargin = dp(18) })
        keyboardLayer.addView(rightCol, LinearLayout.LayoutParams(0, -1, 42f))
        root.addView(keyboardLayer, FrameLayout.LayoutParams(-1, -1))

        // ==================== 层 2：多站并发聚合搜索结果页 ====================
        resultsLayer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(26), dp(20), dp(26), dp(16))
            visibility = View.GONE
        }
        val resHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        backToKeyboardBtn = pill("← 重搜", accent = true) { showKeyboardLayer() }
        resultTitle = TextView(this).apply {
            textSize = 20f
            setTextColor(TvStyle.text)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        resHeader.addView(backToKeyboardBtn, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(14) })
        resHeader.addView(resultTitle, LinearLayout.LayoutParams(0, -2, 1f))
        resultsLayer.addView(resHeader, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        resultStatus = TextView(this).apply {
            textSize = 13f
            setTextColor(TvStyle.muted)
        }
        resultsLayer.addView(resultStatus, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        resultGrid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val resScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            addView(resultGrid, LinearLayout.LayoutParams(-1, -2))
        }
        resultsLayer.addView(resScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(resultsLayer, FrameLayout.LayoutParams(-1, -1))

        setContentView(root)
    }

    private fun onQueryChanged() {
        if (queryText.isEmpty()) {
            inputDisplay.text = "输入拼音首字母（如 DPCQ）"
            inputDisplay.setTextColor(TvStyle.muted)
            renderSuggestions(VodSuggestApi.HOT_DEFAULTS)
            return
        }
        inputDisplay.text = queryText
        inputDisplay.setTextColor(TvStyle.text)
        val ticket = ++suggestSerial
        val snapshot = queryText
        suggestPool.execute {
            val words = VodSuggestApi.fetchSuggestions(TvBoxEngine.http, snapshot)
            main.post {
                if (isDestroyed || ticket != suggestSerial) return@post
                renderSuggestions(words)
            }
        }
    }

    private fun renderHistory() {
        historyList.removeAllViews()
        val list = TvBoxEngine.store.loadSearchHistory()
        if (list.isEmpty()) {
            val empty = TextView(this).apply {
                text = "暂无搜索历史"
                textSize = 13f
                setTextColor(TvStyle.muted)
                setPadding(dp(4), dp(8), dp(4), dp(8))
            }
            historyList.addView(empty)
            return
        }
        list.take(12).forEach { word ->
            val btn = pill(word) { runAggregateSearch(word) }
            btn.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            btn.ellipsize = TextUtils.TruncateAt.END
            historyList.addView(btn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
        }
    }

    private fun renderSuggestions(words: List<String>) {
        suggestGrid.removeAllViews()
        var row: LinearLayout? = null
        words.take(18).forEachIndexed { idx, word ->
            if (idx % 2 == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                suggestGrid.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            }
            val chip = pill(word) { runAggregateSearch(word) }
            chip.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            chip.ellipsize = TextUtils.TruncateAt.END
            row!!.addView(
                chip,
                LinearLayout.LayoutParams(0, -2, 1f).apply { if (idx % 2 == 0) rightMargin = dp(8) },
            )
        }
        if (words.size % 2 == 1 && row != null) {
            row!!.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        }
    }

    private fun showKeyboardLayer() {
        searchSerial++
        showingResults = false
        resultsLayer.visibility = View.GONE
        keyboardLayer.visibility = View.VISIBLE
        renderHistory()
        firstKeyView.post { firstKeyView.requestFocus() }
    }

    private fun runAggregateSearch(keyword: String) {
        val clean = keyword.trim()
        if (clean.isEmpty()) return
        TvBoxEngine.store.saveSearchHistory(clean)
        showingResults = true
        keyboardLayer.visibility = View.GONE
        resultsLayer.visibility = View.VISIBLE
        resultTitle.text = "搜索「$clean」"
        resultStatus.text = "正在多站并发聚合搜索…"
        resultGrid.removeAllViews()
        backToKeyboardBtn.post { backToKeyboardBtn.requestFocus() }

        val ticket = ++searchSerial
        searchPool.execute {
            val cfg = runCatching { TvBoxEngine.loadConfig(forceReload = false) }.getOrNull()
            if (cfg == null) {
                main.post {
                    if (!isDestroyed && ticket == searchSerial) {
                        resultStatus.text = "影视配置尚未就绪，请返回刷新后重试"
                    }
                }
                return@execute
            }
            val ordered = TvBoxEngine.orderedSites(cfg)
            val currentSite = ordered.firstOrNull { it.key == currentSiteKey }
            val targets = buildList {
                currentSite?.takeIf { it.searchable }?.let { add(it) }
                ordered.filter { it.searchable && it.isDirectPriority && it.key != currentSite?.key }
                    .take(8)
                    .forEach { add(it) }
            }
            if (targets.isEmpty()) {
                main.post {
                    if (!isDestroyed && ticket == searchSerial) resultStatus.text = "当前配置暂无可搜索的影视站点"
                }
                return@execute
            }
            val merged = Collections.synchronizedList(mutableListOf<VodItem>())
            val remaining = AtomicInteger(targets.size)
            targets.forEach { site ->
                searchPool.execute {
                    if (isDestroyed || ticket != searchSerial) return@execute
                    val hits = runCatching {
                        TvBoxEngine.siteClient.search(site, cfg.spider, clean, 1)
                    }.getOrDefault(emptyList())
                    if (hits.isNotEmpty()) merged.addAll(hits)
                    val left = remaining.decrementAndGet()
                    main.post {
                        if (isDestroyed || ticket != searchSerial) return@post
                        val snapshot = synchronized(merged) {
                            merged.distinctBy { "${it.siteKey}:${it.id}" }
                        }
                        resultStatus.text = if (left > 0) {
                            "已搜到 ${snapshot.size} 部相关影片（剩余 $left 个站点）…"
                        } else if (snapshot.isEmpty()) {
                            "未找到「$clean」相关影视，可按返回键换词重试"
                        } else {
                            "共在多个站点找到 ${snapshot.size} 部相关影片"
                        }
                        if (snapshot.isNotEmpty() || left == 0) renderSearchResults(snapshot)
                    }
                }
            }
        }
    }

    private fun renderSearchResults(items: List<VodItem>) {
        resultGrid.removeAllViews()
        val cols = 5
        var row: LinearLayout? = null
        var firstCard: View? = null
        items.forEachIndexed { idx, item ->
            if (idx % cols == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                resultGrid.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
            }
            val card = resultCard(item)
            if (idx == 0) firstCard = card
            row!!.addView(
                card,
                LinearLayout.LayoutParams(0, -2, 1f).apply { if (idx % cols < cols - 1) rightMargin = dp(10) },
            )
        }
        val rem = items.size % cols
        if (rem != 0 && row != null) {
            for (i in rem until cols) {
                row!!.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { if (i < cols - 1) rightMargin = dp(10) })
            }
        }
        if (firstCard != null && backToKeyboardBtn.hasFocus()) {
            firstCard?.post { firstCard?.requestFocus() }
        }
    }

    private fun resultCard(item: VodItem): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = true
            isClickable = true
            setPadding(dp(6), dp(6), dp(6), dp(8))
        }
        val coverBox = FrameLayout(this)
        val poster = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(TvStyle.raised)
        }
        coverBox.addView(poster, FrameLayout.LayoutParams(-1, dp(164)))

        if (item.siteName.isNotBlank()) {
            val siteBadge = TextView(this).apply {
                text = item.siteName.take(8)
                textSize = 10f
                maxLines = 1
                setTextColor(Color.WHITE)
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = TvStyle.shape(this@VodSearchActivity, 0xCC1E293B.toInt(), radius = 5)
            }
            coverBox.addView(
                siteBadge,
                FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(4), dp(4), 0, 0) },
            )
        }
        if (item.remarks.isNotBlank()) {
            val noteBadge = TextView(this).apply {
                text = item.remarks
                textSize = 10f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(Color.WHITE)
                setPadding(dp(6), dp(2), dp(6), dp(2))
                setBackgroundColor(0xB8000000.toInt())
            }
            coverBox.addView(
                noteBadge,
                FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(dp(4), 0, dp(4), dp(4)) },
            )
        }
        card.addView(coverBox, LinearLayout.LayoutParams(-1, dp(164)).apply { bottomMargin = dp(6) })

        val name = TextView(this).apply {
            text = item.title
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(TvStyle.text)
        }
        card.addView(name, LinearLayout.LayoutParams(-1, -2))

        fun paint(focused: Boolean) {
            card.background = TvStyle.shape(
                this,
                if (focused) TvStyle.text else TvStyle.surface,
                border = if (focused) TvStyle.accent else Color.TRANSPARENT,
                radius = 10,
            )
            name.setTextColor(if (focused) TvStyle.background else TvStyle.text)
        }
        paint(false)
        card.setOnFocusChangeListener { _, focused -> paint(focused) }
        card.setOnClickListener {
            val intent = Intent(this, VodPlayerActivity::class.java)
                .putExtra("siteKey", item.siteKey)
                .putExtra("siteName", item.siteName)
                .putExtra("vodId", item.id)
                .putExtra("title", item.title)
                .putExtra("cover", item.cover)
            startActivity(intent)
        }
        if (item.cover.startsWith("http")) artwork.load(poster, item.cover)
        return card
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (showingResults) {
                showKeyboardLayer()
                return true
            }
            finish()
            return true
        }
        if (event.action == KeyEvent.ACTION_UP && event.keyCode == KeyEvent.KEYCODE_BACK) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        suggestSerial++
        searchSerial++
        main.removeCallbacksAndMessages(null)
        if (::artwork.isInitialized) artwork.close()
        suggestPool.shutdownNow()
        searchPool.shutdownNow()
        super.onDestroy()
    }

    private fun keyBtn(label: String, accent: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 16f
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            fun paint(focused: Boolean) {
                val fill = when {
                    focused -> TvStyle.text
                    accent -> TvStyle.accent
                    else -> TvStyle.surface
                }
                val ink = when {
                    focused -> TvStyle.background
                    accent -> Color.WHITE
                    else -> TvStyle.text
                }
                background = TvStyle.shape(this@VodSearchActivity, fill, border = if (focused) TvStyle.accent else TvStyle.outline, radius = 9)
                setTextColor(ink)
            }
            paint(false)
            setOnFocusChangeListener { _, focused -> paint(focused) }
            setOnClickListener { onClick() }
        }
    }

    private fun pill(label: String, accent: Boolean = false, compact: Boolean = false, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = if (compact) 12f else 14f
            maxLines = 1
            isFocusable = true
            isClickable = true
            setPadding(dp(if (compact) 10 else 13), dp(if (compact) 5 else 9), dp(if (compact) 10 else 13), dp(if (compact) 5 else 9))
            fun paint(focused: Boolean) {
                val fill = when {
                    focused -> TvStyle.text
                    accent -> TvStyle.accent
                    else -> TvStyle.surface
                }
                val ink = when {
                    focused -> TvStyle.background
                    accent -> Color.WHITE
                    else -> TvStyle.text
                }
                background = TvStyle.shape(this@VodSearchActivity, fill, border = if (focused) TvStyle.accent else TvStyle.outline, radius = 10)
                setTextColor(ink)
            }
            paint(false)
            setOnFocusChangeListener { _, focused -> paint(focused) }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
