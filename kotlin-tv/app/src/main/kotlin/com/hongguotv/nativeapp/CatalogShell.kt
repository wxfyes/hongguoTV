// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Color
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView

internal interface HandlesHorizontalKeys

/** Fixed navigation rail. Content geometry never changes when the rail gains focus. */
internal class CatalogShell(
    context: Context,
    private val phone: (View) -> Unit = {},
    topDestinations: List<Int> = emptyList(),
    private val navigate: (Int) -> Unit,
) : LinearLayout(context) {
    val body = LinearLayout(context).apply { orientation = VERTICAL }
    private val rail = LinearLayout(context).apply { orientation = VERTICAL }
    private lateinit var railScroll: ScrollView
    private val destinations: List<Pair<Int, String>> = run {
        val base = listOf(0 to "首页", 8 to "随心看", 1 to "找剧", 7 to "搜索", 2 to "排行榜", 3 to "我的", 10 to "影视", 11 to "直播", 9 to "扫码", 6 to "设置")
        if (topDestinations.isEmpty()) base
        else {
            val top = topDestinations.mapNotNull { id -> base.firstOrNull { it.first == id } }
            val rest = base.filterNot { item -> top.any { it.first == item.first } }
            top + rest
        }
    }
    private val buttons = mutableListOf<TextView>()
    private var remembered: View? = null
    private var selectedDestination = 0
    val navigation: List<TextView>
        get() = (0..11).map { index -> buttons[destinations.indexOfFirst { it.first == if (index in 3..5) 3 else index }] }

    val hasNavigationFocus: Boolean get() = rail.hasFocus()

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    init {
        val compact = resources.configuration.screenHeightDp < 480
        orientation = HORIZONTAL
        setBackgroundColor(TvStyle.background)
        rail.setPadding(dp(12), dp(if (compact) 8 else 16), dp(12), dp(if (compact) 8 else 14))
        rail.setBackgroundColor(TvStyle.background)
        rail.addView(ImageView(context).apply {
            setImageResource(R.drawable.brand_mark)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "hongguoTV"
            isFocusable = false
            (drawable as? android.graphics.drawable.BitmapDrawable)?.isFilterBitmap = false
        }, LayoutParams(-1, dp(if (compact) 30 else 48)).apply { bottomMargin = dp(if (compact) 6 else 16) })
        destinations.forEach { (index, label) ->
            if (index == 9) rail.addView(Space(context), LayoutParams(1, 0, 1f))
            val button = TextView(context).apply {
                id = View.generateViewId()
                text = label
                if (index == 9) contentDescription = "手机扫码控制"
                textSize = if (compact) 12f else 14f
                maxLines = 1
                isFocusable = true
                isClickable = true
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(if (compact) 3 else 8), dp(8), dp(if (compact) 3 else 8))
                compoundDrawablePadding = dp(9)
                val glyphKind = when (index) {
                    10 -> 20
                    11 -> 21
                    else -> index
                }
                setCompoundDrawablesWithIntrinsicBounds(TvGlyph(glyphKind, dp(if (compact) 16 else 18), TvStyle.muted), null, null, null)
                isSelected = index == selectedDestination
                fun paint() {
                    paintNavigation(this)
                }
                setOnFocusChangeListener { _, _ -> paint() }
                setOnClickListener { if (index == 9) phone(this) else if (index != selectedDestination) navigate(index) else restoreContent() }
                paint()
            }
            buttons += button
            rail.addView(button, LayoutParams(-1, dp(if (compact) 26 else 36)).apply { bottomMargin = dp(if (compact) 2 else 5) })
        }
        railScroll = ScrollView(context).apply {
            isFillViewport = true
            isFocusable = false
            isVerticalScrollBarEnabled = false
            addView(rail, FrameLayout.LayoutParams(-1, -2))
        }
        addView(railScroll, LayoutParams(dp(112), -1))
        body.setPadding(dp(24), dp(18), dp(24), dp(16))
        addView(body, LayoutParams(0, -1, 1f))
    }

    /** 直播原地全屏时隐藏左侧导航并去掉内容外边距，绝不 detach 子页面，零重载零卡死。 */
    fun setImmersiveContent(immersive: Boolean) {
        if (!::railScroll.isInitialized) return
        railScroll.visibility = if (immersive) View.GONE else View.VISIBLE
        if (immersive) body.setPadding(0, 0, 0, 0)
        else body.setPadding(dp(24), dp(18), dp(24), dp(16))
    }

    private fun paintNavigation(button: TextView) {
        val focused = button.hasFocus()
        val ink = if (focused) TvStyle.background else if (button.isSelected) TvStyle.accent else TvStyle.muted
        button.background = TvStyle.shape(context,
            if (focused) TvStyle.text else if (button.isSelected) TvStyle.raised else Color.TRANSPARENT,
            radius = 12)
        button.setTextColor(ink)
        button.typeface = if (button.isSelected || focused) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
        (button.compoundDrawables[0] as? TvGlyph)?.let { it.ink = ink; it.invalidateSelf() }
    }

    fun select(index: Int) {
        selectedDestination = if (index in 3..5) 3 else index
        buttons.forEachIndexed { i, button ->
            button.isSelected = destinations[i].first == selectedDestination
            paintNavigation(button)
        }
    }

    fun clearBody() {
        remembered = null
        body.removeAllViews()
    }

    private fun inContent(view: View?): Boolean {
        var current = view
        while (current != null) {
            if (current === body) return true
            current = current.parent as? View
        }
        return false
    }

    override fun requestChildFocus(child: View, focused: View) {
        if (inContent(focused)) remembered = focused
        super.requestChildFocus(child, focused)
    }

    fun restoreContent(): Boolean {
        val target = remembered?.takeIf { inContent(it) && it.isShown && it.isFocusable }
            ?: body.getFocusables(FOCUS_FORWARD).firstOrNull()
        return target?.requestFocus() == true
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val focused = findFocus()
        val index = buttons.indexOf(focused)
        if (index >= 0 && event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)) {
            if (event.action == KeyEvent.ACTION_DOWN) when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> buttons[(index - 1).coerceAtLeast(0)].requestFocus()
                KeyEvent.KEYCODE_DPAD_DOWN -> buttons[(index + 1).coerceAtMost(buttons.lastIndex)].requestFocus()
                KeyEvent.KEYCODE_DPAD_RIGHT -> restoreContent()
            }
            return true
        }
        // Resolve vertical movement inside the content first, independent of the rail's
        // geometry and stale nextFocus IDs. At the top, provide a direct route home.
        val vertical = event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN
        if (event.action == KeyEvent.ACTION_DOWN && vertical && inContent(focused) &&
            focused !is android.widget.AbsListView) {
            val direction = if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) FOCUS_UP else FOCUS_DOWN
            val next = focused?.focusSearch(direction)
            if (next == null || next === focused || !inContent(next)) {
                val contentTarget = android.view.FocusFinder.getInstance()
                    .findNextFocus(body, focused, direction)
                    ?.takeIf { it !== focused && inContent(it) }
                if (contentTarget != null) contentTarget.requestFocus()
                else if (direction == FOCUS_UP && selectedDestination != 10 && selectedDestination != 11) {
                    navigation[selectedDestination].requestFocus()
                }
                return true
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT &&
            inContent(focused) && focused !is android.widget.AbsListView && focused !is HandlesHorizontalKeys) {
            val next = focused?.focusSearch(FOCUS_LEFT)
            if (next == null || !inContent(next) || next === focused) {
                navigation[selectedDestination].requestFocus()
                return true
            }
        }
        val handled = super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && vertical && inContent(focused) && !inContent(findFocus())) {
            focused?.requestFocus()
            return true
        }
        return handled
    }
}
