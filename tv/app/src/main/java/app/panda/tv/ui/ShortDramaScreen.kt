package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.text.InputFilter
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import app.panda.tv.tvbox.MediaHit
import app.panda.tv.tvbox.QrCodeRenderer
import app.panda.tv.shortline.ShortDramaCatalog
import app.panda.tv.shortline.ShortDramaRoute
import app.panda.tv.shortline.ShortLineKey
import app.panda.tv.shortline.ShortLineRuntime
import app.panda.tv.shortline.ShortLineStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * 首页「短剧」TAB（§4.12 / S14）。
 *
 * 当前实现：红果线路海报墙（互备链 `local-a → local-b → gateway → cloud` 探测通过后由生效线路取数）、
 * 「线路 ›」面板（S15：状态展示 + 确认键手选偏好线路 + 触发重探）、确认键直接走 `nav.openPlayer` 进统一播放链路。
 * 三条基础内容线路（内置短剧源 / 我的夸克转存 / 网盘公开分享）待 S2 就绪后接入，先在面板中以「暂不可用」占位。
 */
class ShortDramaScreen(ctx: Context, nav: Navigator) : Screen(ctx, nav) {
    override val activeTab: String = "shortdrama"

    private val m = Theme.metrics(ctx)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val runtime: ShortLineRuntime get() = nav.app.tvBox.shortLine()

    private val root = FrameLayout(ctx)
    private val page = Theme.headerFirstColumn(ctx).apply { clipChildren = true }
    private val headerWrap = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Theme.INK_950)
        clipChildren = false
        clipToPadding = false
    }
    private val barRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(m.pageH, Theme.dp(ctx, 12), m.pageH, Theme.dp(ctx, 10))
    }
    private val contentBox = FrameLayout(ctx).apply {
        clipChildren = true
        clipToPadding = true
    }
    private val grid = Theme.verticalGrid(ctx, contentBox).apply {
        setHorizontalSpacing(m.gridGapH)
        setVerticalSpacing(m.gridGapV)
        setPadding(m.pageH, Theme.dp(ctx, 12), m.pageH, Theme.dp(ctx, 10))
        Theme.bindGridHeaderNavigation(this, columns = COLUMNS, onManualScroll = ::onGridScroll) { lineBtn }
    }

    private val items = ArrayList<MediaItem>()
    private val sourceItems = ArrayList<MediaItem>()
    private val adapter = GridAdapter()
    private val lineBtn = Theme.pillButton(ctx, "线路 ›", padH = 14, padV = 7, sp = 13.5f).apply {
        setOnClickListener { openPanel() }
    }
    private val searchBtn = Theme.pillButton(ctx, "搜索 ›", padH = 14, padV = 7, sp = 13.5f).apply {
        setOnClickListener { openSearchOverlay() }
    }
    private val redChip = Theme.pillButton(ctx, "红果", padH = 14, padV = 7, sp = 13.5f, primary = true).apply {
        isFocusable = false
        isFocusableInTouchMode = false
    }
    private val filterChips = LinkedHashMap<FilterMode, LinearLayout>()

    private var loading = false
    private var loadJob: Job? = null
    private var probeJob: Job? = null
    private var probedAt = 0L
    private var destroyed = false
    private var panel: View? = null
    private var searchOverlay: View? = null
    private val panelStatus = LinkedHashMap<ShortLineKey, TextView>()
    private var sourceMode = MODE_LINE
    private var filterMode = FilterMode.ALL
    private var searchQuery = ""
    private var qrOverlay: View? = null
    private val shareItems = HashMap<String, MediaHit>()
    private val posterCache = HashMap<String, String?>()

    override val view: View get() = root

    init {
        for (mode in FilterMode.entries) {
            val chip = Theme.pillButton(ctx, mode.label, padH = 14, padV = 7, sp = 13.5f, quiet = true).apply {
                setOnClickListener {
                    filterMode = mode
                    applyDisplay()
                    refreshHeader()
                    requestFocus()
                }
            }
            filterChips[mode] = chip
            barRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (filterChips.size > 1) leftMargin = Theme.dp(ctx, 8)
            })
        }
        barRow.addView(redChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = Theme.dp(ctx, 8)
        })
        barRow.addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        barRow.addView(searchBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = Theme.dp(ctx, 8)
        })
        barRow.addView(lineBtn)
        headerWrap.addView(barRow)
        grid.adapter = adapter
        contentBox.addView(grid, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        page.addView(headerWrap)
        page.addView(contentBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(page, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        refreshHeader()
    }

    override fun onShown() {
        refreshHeader()
        val now = System.currentTimeMillis()
        if (probedAt == 0L || now - probedAt > PROBE_TTL_MS || runtime.activeKey() == null) probeAndLoad() else loadWall()
    }

    override fun onHidden() {
        loadJob?.cancel()
        loading = false
    }

    override fun onDestroy() {
        destroyed = true
        loadJob?.cancel()
        probeJob?.cancel()
        scope.cancel()
    }

    override fun onBackPressed(): Boolean {
        if (qrOverlay != null) {
            closeQr()
            return true
        }
        if (searchOverlay != null) {
            closeSearchOverlay()
            return true
        }
        if (panel != null) {
            closePanel()
            return true
        }
        return false
    }

    private fun onGridScroll() {
        if (destroyed || !grid.isShown || panel != null || grid.childCount == 0) return
        val first = grid.findViewHolderForAdapterPosition(0)?.itemView
        val offset = first?.let { grid.paddingTop - it.top } ?: Int.MAX_VALUE
        if (offset >= Theme.dp(ctx, 32)) setHeaderVisible(false)
        else if (offset <= Theme.dp(ctx, 3)) setHeaderVisible(true)
    }

    private fun setHeaderVisible(visible: Boolean) {
        headerWrap.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun refreshHeader() {
        // 筛选行只在当前线路数据源内过滤；「已转存」仅「我的夸克转存」显示，「热播 / 最新」仅在线上源显示。
        redChip.visibility = if (sourceMode == MODE_LINE && runtime.activeKey() != null) View.VISIBLE else View.GONE
        val visible = filterChips.filter { (mode, _) ->
            when (mode) {
                FilterMode.SAVED -> sourceMode == MODE_QUARK
                FilterMode.HOT, FilterMode.NEW -> sourceMode != MODE_QUARK
                else -> true
            }
        }
        if (filterMode !in visible) filterMode = FilterMode.ALL
        (searchBtn.getChildAt(0) as? TextView)?.text = if (searchQuery.isEmpty()) "搜索 ›" else "搜索「${searchQuery.take(6)}」×"
        for ((mode, chip) in filterChips) {
            chip.visibility = if (mode in visible) View.VISIBLE else View.GONE
            val active = filterMode == mode
            val tv = when (chip.getChildAt(0)) {
                is TextView -> chip.getChildAt(0) as TextView
                else -> null
            }
            if (tv != null) {
                tv.setTextColor(if (active) Theme.INK_950 else Theme.PAPER_70)
            }
            chip.background = if (active) Theme.box(Theme.PAPER_100, Theme.PAPER_100, radiusDp = 999, ctx = ctx)
            else Theme.focusBox(ctx, normalBg = Color.TRANSPARENT, focusedBg = Theme.FILL_2, normalStroke = 0, radiusDp = 999)
        }
    }

    /** 在当前线路数据源内按筛选条件与搜索词过滤，不跨线路聚合。 */
    private fun applyDisplay() {
        val savedTitles = if (filterMode == FilterMode.SAVED) {
            nav.app.tvBox.transferRecords().map { it.savedName }.toHashSet()
        } else emptySet()
        val filtered = when (filterMode) {
            FilterMode.ALL -> sourceItems
            FilterMode.HOT -> sourceItems.take(24)
            FilterMode.NEW -> sourceItems.asReversed()
            FilterMode.SAVED -> sourceItems.filter { item -> savedTitles.any { it.contains(item.title) || item.title.contains(it) } }
        }
        val shown = if (searchQuery.isEmpty()) filtered else filtered.filter { it.title.contains(searchQuery, ignoreCase = true) }
        items.clear()
        items.addAll(shown)
        adapter.notifyDataSetChanged()
        if (items.isEmpty()) showEmpty() else clearOverlay()
        refreshHeader()
    }

    /** 转存记录 / 公开分享没有自带封面时，按清洗片名 best-effort 回填豆瓣海报（带内存缓存）。 */
    private suspend fun fillPosters(source: List<MediaItem>): List<MediaItem> {
        val missing = source.indices.filter { source[it].poster.isNullOrBlank() }.take(12)
        if (missing.isEmpty()) return source
        val out = source.toMutableList()
        val gate = Semaphore(3)
        coroutineScope {
            val jobs = missing.map { idx ->
                async {
                    gate.withPermit {
                        val title = app.panda.tv.tvbox.QuarkNameNormalizer.cleanTitle(source[idx].title).ifBlank { source[idx].title }
                        val cached = synchronized(posterCache) { posterCache[title] }
                        if (synchronized(posterCache) { posterCache.containsKey(title) }) return@withPermit cached
                        val found = runCatching { nav.app.douban.suggest(title) }.getOrNull()
                            ?.firstOrNull { it.poster != null && (it.title.contains(title) || title.contains(it.title)) }?.poster
                        synchronized(posterCache) { posterCache[title] = found }
                        found
                    }
                }
            }
            missing.forEachIndexed { n, idx ->
                val poster = jobs[n].await()
                if (!poster.isNullOrBlank()) out[idx] = out[idx].copy(poster = poster)
            }
        }
        return out
    }

    private fun probeAndLoad() {
        if (probeJob?.isActive == true) return
        showLoading()
        probeJob = scope.launch {
            withContext(Dispatchers.IO) { runCatching { runtime.probeChain(WALL_KEYWORD) } }
            if (destroyed) return@launch
            probedAt = System.currentTimeMillis()
            refreshPanelStatus()
            refreshHeader()
            loadWall()
        }
    }

    private fun loadWall() {
        if (loading) return
        loading = true
        loadJob?.cancel()
        loadJob = scope.launch {
            try {
                val mapped: List<MediaItem> = when (sourceMode) {
                    MODE_QUARK -> withContext(Dispatchers.IO) {
                        val list = nav.app.tvBox.transferRecords().map { r ->
                            MediaItem(
                                id = r.itemId,
                                title = r.itemTitle.ifBlank { r.savedName }.ifBlank { "未命名" },
                                type = MediaType.TV,
                                genres = emptyList(),
                                year = null,
                            )
                        }
                        fillPosters(list)
                    }
                    MODE_SHARE -> {
                        val keyword = searchQuery.ifBlank { WALL_KEYWORD }
                        val hits = withContext(Dispatchers.IO) {
                            runCatching { nav.app.tvBox.shareSearch.search(keyword, 1).getOrNull() }.getOrNull().orEmpty()
                        }
                        shareItems.clear()
                        hits.forEach { hit -> shareItems["share-tmp:${hit.id}"] = hit }
                        fillPosters(hits.map { hit -> MediaItem(id = "share-tmp:${hit.id}", title = hit.title, type = MediaType.TV, genres = emptyList(), year = null) })
                    }
                    else -> {
                        val key = runtime.activeKey() ?: runtime.preferredKey()
                        val source = runtime.sourceFor(key)
                        val keyword = searchQuery.ifBlank { WALL_KEYWORD }
                        val list = if (source == null) emptyList() else withContext(Dispatchers.IO) {
                            runCatching { source.search(keyword, 1) }.getOrNull().orEmpty()
                        }
                        list.map { ShortDramaRoute.toMediaItem(key, it) }
                    }
                }
                if (destroyed) return@launch
                if (sourceMode == MODE_LINE) mapped.forEach { ShortDramaCatalog.remember(it) }
                sourceItems.clear()
                sourceItems.addAll(mapped)
                applyDisplay()
                if (items.isNotEmpty() && !grid.hasFocus() && !barRow.hasFocus()) {
                    grid.post { if (!destroyed && !root.hasFocus()) grid.requestFocus() }
                }
            } finally {
                loading = false
            }
        }
    }

    private fun showLoading() {
        clearOverlay()
        if (items.isEmpty()) contentBox.addView(Theme.loadingBox(ctx, "正在准备短剧线路…"), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun showEmpty() {
        clearOverlay()
        val msg = when {
            searchQuery.isNotEmpty() -> "没有找到「$searchQuery」相关的短剧，试试其他关键词"
            sourceMode == MODE_QUARK -> "还没有转存的短剧：在详情页「网盘源」或搜索「网盘分享」里转存后会出现在这里"
            sourceMode == MODE_SHARE -> "网盘分享里暂时没搜到短剧，稍后重试"
            else -> "短剧线路暂时不可用，稍后会自动重试"
        }
        val action = if (searchQuery.isNotEmpty()) "清除搜索" else if (sourceMode == MODE_LINE) "重试" else "刷新"
        contentBox.addView(
            Theme.emptyOrErrorBox(ctx, msg, action, onRetry = {
                if (searchQuery.isNotEmpty()) {
                    searchQuery = ""
                    filterMode = FilterMode.ALL
                    loadWall()
                } else {
                    if (sourceMode == MODE_LINE) probedAt = 0L
                    loadWall()
                }
            }),
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
    }

    private fun clearOverlay() {
        var i = 0
        while (i < contentBox.childCount) {
            val child = contentBox.getChildAt(i)
            if (child !== grid) contentBox.removeViewAt(i) else i++
        }
    }

    // ------------------------------------------------------------------ 短剧页内搜索

    private fun openSearchOverlay() {
        if (searchOverlay != null || destroyed) return
        val overlay = FrameLayout(ctx).apply {
            setBackgroundColor(Theme.SCRIM)
            isClickable = true
        }
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.box(Theme.INK_900, Theme.LINE_2, radiusDp = 18, ctx = ctx)
            setPadding(Theme.dp(ctx, 24), Theme.dp(ctx, 20), Theme.dp(ctx, 24), Theme.dp(ctx, 18))
        }
        card.addView(Theme.label(ctx, "搜索短剧", sp = 18f, color = Theme.PAPER_100, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = Theme.dp(ctx, 12)
            }
        })
        val input = EditText(ctx).apply {
            hint = "输入剧名关键词，确认键搜索"
            setHintTextColor(Theme.PAPER_52)
            setTextColor(Theme.PAPER_100)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, Theme.textPx(ctx, 16f))
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(50))
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setText(searchQuery)
            setSelection(searchQuery.length)
            setPadding(Theme.dp(ctx, 16), Theme.dp(ctx, 10), Theme.dp(ctx, 16), Theme.dp(ctx, 10))
            background = Theme.focusBox(ctx, Theme.INK_850, Theme.INK_850, Theme.LINE_2, radiusDp = 10)
        }
        card.addView(input, LinearLayout.LayoutParams(Theme.dp(ctx, 560), ViewGroup.LayoutParams.WRAP_CONTENT))
        val actions = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, Theme.dp(ctx, 14), 0, 0)
        }
        val submit = Theme.pillButton(ctx, "搜索", primary = true, padH = 18, padV = 7)
        val clear = Theme.pillButton(ctx, if (searchQuery.isEmpty()) "取消" else "清除搜索", padH = 16, padV = 7, quiet = true)
        actions.addView(clear, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = Theme.dp(ctx, 10) })
        actions.addView(submit)
        card.addView(actions)
        overlay.addView(card, FrameLayout.LayoutParams(Theme.dp(ctx, 660), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        searchOverlay = overlay

        fun submit() {
            searchQuery = input.text.toString().trim()
            filterMode = FilterMode.ALL
            // 提交后焦点交给结果海报墙：若还给「搜索」按钮，同一个确认键的 ACTION_UP 会把浮层重新点开。
            closeSearchOverlay(focusSearch = false)
            loadWall()
            grid.post { if (!destroyed && searchOverlay == null && grid.isAttachedToWindow) grid.requestFocus() }
        }
        submit.setOnClickListener { submit() }
        clear.setOnClickListener {
            val hadQuery = searchQuery.isNotEmpty()
            if (hadQuery) {
                searchQuery = ""
                filterMode = FilterMode.ALL
            }
            closeSearchOverlay()
            if (hadQuery) loadWall()
        }
        input.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH || action == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else false
        }
        input.setOnKeyListener { _, code, event ->
            if (event.action == KeyEvent.ACTION_DOWN && (code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_DPAD_CENTER)) {
                submit()
                true
            } else false
        }
        input.post { if (searchOverlay === overlay) input.requestFocus() }
    }

    private fun closeSearchOverlay(focusSearch: Boolean = true) {
        val overlay = searchOverlay ?: return
        searchOverlay = null
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(overlay.windowToken, 0)
        root.removeView(overlay)
        if (focusSearch) searchBtn.requestFocus()
    }

    // ------------------------------------------------------------------ 线路面板（S15）

    private fun openPanel() {
        if (panel != null) return
        val overlay = FrameLayout(ctx).apply {
            setBackgroundColor(Theme.SCRIM)
            isClickable = true
        }
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.box(Theme.INK_900, Theme.LINE_2, radiusDp = 18, ctx = ctx)
            setPadding(Theme.dp(ctx, 24), Theme.dp(ctx, 20), Theme.dp(ctx, 24), Theme.dp(ctx, 18))
        }
        card.addView(Theme.label(ctx, "线路", sp = 18f, color = Theme.PAPER_100, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = Theme.dp(ctx, 4)
            }
        })
        card.addView(sectionLabel("基础内容"))
        card.addView(baseRow("内置短剧源", "已收录合规影视源里的短剧", MODE_LINE, baseStatus(MODE_LINE)))
        card.addView(baseRow("我的夸克转存", "PandaTV转存里的短剧", MODE_QUARK, baseStatus(MODE_QUARK)))
        card.addView(baseRow("网盘公开分享", "网盘分享命中的短剧", MODE_SHARE, baseStatus(MODE_SHARE)))
        card.addView(sectionLabel("技术预览 · 红果"))
        panelStatus.clear()
        var firstRow: View? = null
        for (key in ShortLineKey.ALL) {
            val statusView = Theme.label(ctx, statusText(key), sp = 12.5f, color = Theme.BAMBOO_400)
            val row = lineRow(key, statusView)
            panelStatus[key] = statusView
            if (firstRow == null && runtime.sourceAvailable(key)) firstRow = row
            card.addView(row)
        }
        card.addView(Theme.label(ctx, "按确认键切换线路，返回键关闭；网关与云端线路长按查看说明", sp = 12f, color = Theme.PAPER_52, maxLines = 2).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Theme.dp(ctx, 10)
            }
        })
        overlay.addView(card, FrameLayout.LayoutParams(Theme.dp(ctx, 680), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        panel = overlay
        val focusTarget = firstRow ?: lineBtn
        focusTarget.post { if (panel === overlay) focusTarget.requestFocus() }
    }

    private fun closePanel() {
        val overlay = panel ?: return
        panel = null
        panelStatus.clear()
        root.removeView(overlay)
        lineBtn.requestFocus()
    }

    private fun sectionLabel(text: String): TextView = Theme.label(ctx, text, sp = 12.5f, color = Theme.PAPER_52, bold = true).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = Theme.dp(ctx, 12)
            bottomMargin = Theme.dp(ctx, 4)
        }
    }

    private fun baseStatus(mode: Int): String = when (mode) {
        MODE_LINE -> if (runtime.activeKey() != null) "可用" else "待探测"
        MODE_QUARK -> {
            val n = nav.app.tvBox.transferRecords().size
            if (n == 0) "暂无转存" else "$n 条"
        }
        else -> "在线"
    }

    private fun baseRow(name: String, desc: String, mode: Int, status: String): LinearLayout {
        val selected = sourceMode == mode
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setPadding(Theme.dp(ctx, 12), Theme.dp(ctx, 10), Theme.dp(ctx, 12), Theme.dp(ctx, 10))
            background = if (selected) Theme.box(Theme.INK_800, Theme.BAMBOO_LINE, radiusDp = 12, ctx = ctx)
            else Theme.focusBox(ctx, normalBg = Color.TRANSPARENT, focusedBg = Theme.FILL_2, normalStroke = 0, radiusDp = 12)
            addView(Theme.label(ctx, name, sp = 15f, color = if (selected) Theme.BAMBOO_300 else Theme.PAPER_100, bold = true))
            addView(Theme.label(ctx, desc, sp = 12.5f, color = Theme.PAPER_52).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = Theme.dp(ctx, 12) }
            })
            addView(Theme.label(ctx, if (selected) "当前 · $status" else status, sp = 12.5f, color = if (selected) Theme.BAMBOO_300 else Theme.PAPER_70))
        }
        row.setOnClickListener {
            if (sourceMode == mode) {
                closePanel()
                return@setOnClickListener
            }
            sourceMode = mode
            filterMode = FilterMode.ALL
            searchQuery = ""
            closePanel()
            refreshHeader()
            if (mode == MODE_LINE && runtime.activeKey() == null) probeAndLoad() else loadWall()
        }
        row.setOnKeyListener { _, code, event ->
            if (event.action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_CENTER) {
                row.performClick()
                true
            } else false
        }
        return row
    }

    private fun lineRow(key: ShortLineKey, statusView: TextView): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = runtime.sourceAvailable(key) || key.requiresConfig
            isFocusableInTouchMode = isFocusable
            isClickable = isFocusable
            setPadding(Theme.dp(ctx, 12), Theme.dp(ctx, 10), Theme.dp(ctx, 12), Theme.dp(ctx, 10))
            background = Theme.focusBox(ctx, normalBg = Color.TRANSPARENT, focusedBg = Theme.FILL_2, normalStroke = 0, radiusDp = 12)
            addView(Theme.label(ctx, key.title, sp = 15f, color = if (isFocusable) Theme.PAPER_100 else Theme.PAPER_52, bold = true))
            addView(Theme.label(ctx, descFor(key), sp = 12.5f, color = Theme.PAPER_52).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = Theme.dp(ctx, 12) }
            })
            addView(statusView)
        }
        if (row.isFocusable) {
            row.setOnClickListener {
                if (key.requiresConfig && !runtime.sourceAvailable(key)) {
                    showLineConfig(key)
                    return@setOnClickListener
                }
                if (runtime.activeKey() == key && runtime.status(key) == ShortLineStatus.ACTIVE) {
                    closePanel()
                    return@setOnClickListener
                }
                runtime.selectPreferred(key)
                closePanel()
                probeAndLoad()
            }
            row.setOnLongClickListener {
                if (key.requiresConfig) showLineConfig(key) else nav.toast("按确认键选为偏好线路")
                true
            }
            row.setOnKeyListener { _, code, event ->
                if (event.action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_CENTER) {
                    row.performClick()
                    true
                } else false
            }
        }
        return row
    }

    /** 自建线路（网关 / 云端）：弹出一次性配对二维码，手机扫码填地址，提交后自动重探。 */
    private fun showLineConfig(key: ShortLineKey) {
        if (qrOverlay != null || destroyed) return
        val pairing = runCatching { nav.app.tvBox.startPairing(kind = "line-" + key.key) }.getOrNull()
        if (pairing == null) {
            nav.toast("无法启动扫码服务，请确认电视已连接局域网")
            return
        }
        val before = runtime.baseUrl(key)
        val overlay = FrameLayout(ctx).apply {
            setBackgroundColor(Theme.SCRIM)
            isClickable = true
        }
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = Theme.box(Theme.INK_900, Theme.LINE_2, radiusDp = 18, ctx = ctx)
            setPadding(Theme.dp(ctx, 28), Theme.dp(ctx, 22), Theme.dp(ctx, 28), Theme.dp(ctx, 22))
        }
        card.addView(Theme.label(ctx, "配置${key.title}地址", sp = 17f, color = Theme.PAPER_100, bold = true))
        card.addView(Theme.label(ctx, "手机扫码填写线路地址（约 5 分钟内有效）", sp = 12.5f, color = Theme.PAPER_70).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = Theme.dp(ctx, 6) }
        })
        val qr = ImageView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(Theme.dp(ctx, 220), Theme.dp(ctx, 220)).apply { topMargin = Theme.dp(ctx, 14) }
            setBackgroundColor(Color.WHITE)
            setPadding(Theme.dp(ctx, 8), Theme.dp(ctx, 8), Theme.dp(ctx, 8), Theme.dp(ctx, 8))
        }
        card.addView(qr)
        val hint = Theme.label(ctx, pairing.url, sp = 10.5f, color = Theme.PAPER_52, maxLines = 2)
        card.addView(hint)
        card.addView(Theme.label(ctx, "按返回键关闭", sp = 12f, color = Theme.PAPER_52).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = Theme.dp(ctx, 8) }
        })
        overlay.addView(card, FrameLayout.LayoutParams(Theme.dp(ctx, 520), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        qrOverlay = overlay
        scope.launch {
            val bmp = withContext(Dispatchers.Default) { QrCodeRenderer.render(pairing.url, 420) }
            if (!destroyed && qrOverlay === overlay && bmp != null) qr.setImageBitmap(bmp)
        }
        scope.launch {
            val deadline = System.currentTimeMillis() + pairing.lifetimeMs
            while (!destroyed && qrOverlay === overlay && System.currentTimeMillis() < deadline) {
                delay(1000)
                val now = runtime.baseUrl(key)
                if (now.isNotEmpty() && now != before) {
                    runCatching { nav.app.tvBox.closePairing(pairing) }
                    closeQr()
                    nav.toast("已保存线路地址，正在重新探测")
                    closePanel()
                    probeAndLoad()
                    return@launch
                }
            }
            if (qrOverlay === overlay) {
                runCatching { nav.app.tvBox.closePairing(pairing) }
                closeQr()
                nav.toast("二维码已过期，请重新打开")
            }
        }
    }

    private fun closeQr() {
        val overlay = qrOverlay ?: return
        qrOverlay = null
        root.removeView(overlay)
        panel?.let { p -> p.post { (p as? android.view.ViewGroup)?.getChildAt(0)?.requestFocus() } }
    }

    private fun refreshPanelStatus() {
        for ((key, view) in panelStatus) view.text = statusText(key)
    }

    private fun statusText(key: ShortLineKey): String = when {
        key.requiresConfig && !runtime.sourceAvailable(key) -> "未配置"
        else -> when (runtime.status(key)) {
            ShortLineStatus.ACTIVE -> "使用中"
            ShortLineStatus.PROBING -> "检测中"
            ShortLineStatus.UNAVAILABLE -> "暂不可用"
            ShortLineStatus.STANDBY -> "备用"
            ShortLineStatus.UNCONFIGURED -> "未配置"
        }
    }

    private fun descFor(key: ShortLineKey): String = when (key) {
        ShortLineKey.LOCAL_A -> "本机内置解析内核，直出明文 MP4"
        ShortLineKey.LOCAL_B -> "本机原生解析，A 不可用时自动接管"
        ShortLineKey.GATEWAY -> "由家中设备转接，仅连局域网"
        ShortLineKey.CLOUD -> "在线解析服务，需填写地址"
    }

    private inner class GridAdapter : RecyclerView.Adapter<GridAdapter.VH>() {
        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long = items[position].id.hashCode().toLong()

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val card = MediaCardView(ctx, wide = false)
            return VH(card)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.card.bind(nav.app, item, allowExternalImage = true)
            holder.card.setOnClickListener {
                if (sourceMode == MODE_SHARE) playShare(item.id) else nav.openPlayer(item.id)
            }
            holder.card.setOnLongClickListener {
                if (sourceMode == MODE_SHARE) playShare(item.id) else nav.openPlayer(item.id)
                true
            }
        }

        inner class VH(val card: MediaCardView) : RecyclerView.ViewHolder(card)
    }

    /** 网盘公开分享：确认键转存该分享并直接进统一播放链路。 */
    private fun playShare(itemId: String) {
        val hit = shareItems[itemId] ?: return
        nav.toast("正在转存「${hit.title.take(16)}」…")
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { nav.app.tvBox.transferShare(hit.id, "", hit.title) } }
            if (destroyed) return@launch
            val transfer = result.getOrNull()
            if (transfer == null) {
                nav.toast("转存失败：${result.exceptionOrNull()?.message?.take(40) ?: "请稍后再试"}")
                return@launch
            }
            runCatching { nav.app.douban.putLocalItem(transfer.item) }
            ShortDramaCatalog.remember(transfer.item)
            nav.openPlayer(transfer.item.id)
        }
    }

    private enum class FilterMode(val label: String) {
        ALL("全部"), HOT("热播"), NEW("最新"), SAVED("已转存"),
    }

    private companion object {
        const val MODE_LINE = 0
        const val MODE_QUARK = 1
        const val MODE_SHARE = 2
        const val COLUMNS = 6
        const val WALL_KEYWORD = "短剧"
        const val PROBE_TTL_MS = 30 * 60_000L
    }
}
