package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import app.panda.tv.tvbox.MediaHit
import app.panda.tv.tvbox.QrCodeRenderer
import app.panda.tv.tvbox.QuarkSaveLayout
import app.panda.tv.shortline.ShortDramaCatalog
import app.panda.tv.shortline.ShortDramaMoreKey
import app.panda.tv.shortline.ShortDramaRoute
import app.panda.tv.shortline.ShortLineCategories
import app.panda.tv.shortline.ShortLineFeedPage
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
        Theme.bindGridHeaderNavigation(
            this,
            columns = COLUMNS,
            onReachEnd = { _, isNewPress -> if (isNewPress) loadMore() },
            onManualScroll = ::onGridScroll,
        ) { lineBtn }
    }
    private val homeRows = ShortDramaHomeRows(ctx, nav, scope, onOpenSearch = { nav.openShortDramaSearch() }, onOpenPanel = { openPanel() })

    private val items = ArrayList<MediaItem>()
    private val sourceItems = ArrayList<MediaItem>()
    private val adapter = GridAdapter()
    private val lineBtn = Theme.pillButton(ctx, "线路", padH = 14, padV = 7, sp = 13.5f).apply {
        setOnClickListener { openPanel() }
    }
    private val searchBtn = Theme.pillButton(ctx, "搜索", padH = 14, padV = 7, sp = 13.5f).apply {
        setOnClickListener { nav.openShortDramaSearch() }
    }
    private val allChip = Theme.pillButton(ctx, "全部", padH = 14, padV = 7, sp = 13.5f, quiet = true).apply {
        setOnClickListener {
            filterMode = FilterMode.ALL
            categoryFilter = ""
            if (sourceMode == MODE_LINE) {
                homeRows.focusFirst()
            } else {
                applyDisplay()
                refreshHeader()
                requestFocus()
            }
        }
    }
    private val moreTypesBtn = Theme.pillButton(ctx, "更多", padH = 14, padV = 7, sp = 13.5f, quiet = true).apply {
        setOnClickListener {
            // 「更多类型」直接滚到首页首个扩展题材行（战神），避免顶部 chip 行溢出屏幕。
            homeRows.focusBlock("cat:" + ShortLineCategories.EXTRA.first())
        }
    }
    private val filterChips = LinkedHashMap<FilterMode, LinearLayout>()
    private val categoryChips = LinkedHashMap<String, LinearLayout>()
    private val moreHint = Theme.label(ctx, "正在加载更多…", sp = 12.5f, color = Theme.PAPER_70).apply {
        background = Theme.box(Theme.INK_900, Theme.LINE_2, radiusDp = 999, ctx = ctx)
        setPadding(Theme.dp(ctx, 16), Theme.dp(ctx, 6), Theme.dp(ctx, 16), Theme.dp(ctx, 6))
        visibility = View.GONE
    }
    private val hideHint = Runnable { moreHint.visibility = View.GONE }

    private var loading = false
    private var loadingMore = false
    private var loadJob: Job? = null
    private var moreJob: Job? = null
    private var probeJob: Job? = null
    private var probedAt = 0L
    private var destroyed = false
    private var panel: View? = null
    private val panelStatus = LinkedHashMap<ShortLineKey, TextView>()
    private var sourceMode = MODE_LINE
    private var filterMode = FilterMode.ALL
    private var categoryFilter = ""
    private var searchQuery = ""
    private var feedCursor = ""
    private var feedHasMore = false
    private var searchPage = 0
    private var searchHasMore = false
    private var sharePage = 1
    private var shareHasMore = false
    private var qrOverlay: View? = null
    private val shareItems = HashMap<String, MediaHit>()
    private val posterCache = HashMap<String, String?>()

    override val view: View get() = root

    init {
        barRow.addView(allChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        for (mode in FilterMode.entries) {
            val chip = Theme.pillButton(ctx, mode.label, padH = 14, padV = 7, sp = 13.5f, quiet = true).apply {
                setOnClickListener {
                    filterMode = mode
                    categoryFilter = ""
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
        // 首屏类型 chip 用 KEYWORDS，其余 EXTRA 由「更多」展开；点任意题材进入同一二级平铺页。
        for (kw in ShortLineCategories.KEYWORDS + ShortLineCategories.EXTRA) {
            val chip = Theme.pillButton(ctx, kw, padH = 14, padV = 7, sp = 13.5f, quiet = true).apply {
                setOnClickListener { nav.openShortDramaMore(ShortDramaMoreKey.CATEGORY(kw)) }
            }
            categoryChips[kw] = chip
            barRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = Theme.dp(ctx, 8)
            })
        }
        barRow.addView(moreTypesBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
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
        contentBox.addView(homeRows.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        page.addView(headerWrap)
        page.addView(contentBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(page, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(moreHint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = Theme.dp(ctx, 18)
        })
        grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || loading || loadingMore || panel != null || adapter.itemCount == 0) return
                val last = (0 until grid.childCount).map { grid.getChildAdapterPosition(grid.getChildAt(it)) }.maxOrNull() ?: -1
                if (last >= adapter.itemCount - COLUMNS * 2) loadMore()
            }
        })
        refreshHeader()
    }

    override fun onShown() {
        refreshHeader()
        homeRows.onShown()
        val now = System.currentTimeMillis()
        if (probedAt == 0L || now - probedAt > PROBE_TTL_MS || runtime.activeKey() == null) probeAndLoad() else loadWall()
    }

    override fun onHidden() {
        loadJob?.cancel()
        moreJob?.cancel()
        loading = false
        loadingMore = false
        moreHint.visibility = View.GONE
        homeRows.onHidden()
    }

    override fun onDestroy() {
        destroyed = true
        loadJob?.cancel()
        moreJob?.cancel()
        probeJob?.cancel()
        homeRows.destroy()
        scope.cancel()
    }

    override fun onBackPressed(): Boolean {
        if (qrOverlay != null) {
            closeQr()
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
        // 线上短剧源为分块横滑：顶部只留类型 chip 与「搜索 / 线路」；其余线路沿用筛选行 + 6 列网格。
        val blockMode = sourceMode == MODE_LINE
        grid.visibility = if (blockMode) View.GONE else View.VISIBLE
        homeRows.view.visibility = if (blockMode) View.VISIBLE else View.GONE
        allChip.visibility = if (blockMode) View.VISIBLE else View.GONE
        styleChip(allChip, active = blockMode)
        moreTypesBtn.visibility = if (blockMode) View.VISIBLE else View.GONE
        (searchBtn.getChildAt(0) as? TextView)?.text = "搜索"
        if (!blockMode) categoryFilter = ""
        val visible = filterChips.filter { (mode, _) ->
            when (mode) {
                FilterMode.SAVED -> sourceMode == MODE_QUARK
                FilterMode.HOT, FilterMode.NEW -> sourceMode != MODE_QUARK
                else -> true
            }
        }
        if (filterMode !in visible) filterMode = FilterMode.ALL
        for ((mode, chip) in filterChips) {
            chip.visibility = if (!blockMode && mode in visible) View.VISIBLE else View.GONE
            styleChip(chip, active = !blockMode && filterMode == mode && categoryFilter.isEmpty())
        }
        val extraSet = ShortLineCategories.EXTRA.toHashSet()
        for ((kw, chip) in categoryChips) {
            chip.visibility = if (blockMode && kw !in extraSet) View.VISIBLE else View.GONE
            styleChip(chip, active = !blockMode && categoryFilter == kw)
        }
    }

    private fun styleChip(chip: LinearLayout, active: Boolean) {
        val tv = chip.getChildAt(0) as? TextView
        if (tv != null) tv.setTextColor(if (active) Theme.INK_950 else Theme.PAPER_70)
        chip.background = if (active) Theme.box(Theme.PAPER_100, Theme.PAPER_100, radiusDp = 999, ctx = ctx)
        else Theme.focusBox(ctx, normalBg = Color.TRANSPARENT, focusedBg = Theme.FILL_2, normalStroke = 0, radiusDp = 999)
    }

    /** 在当前线路数据源内按筛选条件（分类 / 热播 / 最新 / 已转存）与搜索词过滤，不跨线路聚合。 */
    private fun applyDisplay() {
        val savedTitles = if (filterMode == FilterMode.SAVED && categoryFilter.isEmpty()) {
            nav.app.tvBox.transferRecords().map { it.savedName }.toHashSet()
        } else emptySet()
        val filtered = when {
            categoryFilter.isNotEmpty() -> sourceItems.filter { categoryFilter in it.genres }
            filterMode == FilterMode.ALL -> sourceItems
            filterMode == FilterMode.HOT -> sourceItems.filter { ShortLineCategories.HOT in it.genres }.ifEmpty { sourceItems.take(24) }
            filterMode == FilterMode.NEW -> sourceItems.filter { ShortLineCategories.NEW in it.genres }.ifEmpty { sourceItems.asReversed() }
            else -> sourceItems.filter { item -> savedTitles.any { it.contains(item.title) || item.title.contains(it) } }
        }
        val shown = if (searchQuery.isEmpty()) filtered else filtered.filter { it.title.contains(searchQuery, ignoreCase = true) }
        items.clear()
        items.addAll(shown)
        adapter.notifyDataSetChanged()
        if (items.isEmpty()) showEmpty() else clearOverlay()
        refreshHeader()
    }

    /** 选中 / 取消选中分类 chip；分类暂无内容时按关键词补拉一页。 */
    private fun selectCategory(kw: String) {
        categoryFilter = if (categoryFilter == kw) "" else kw
        filterMode = FilterMode.ALL
        refreshHeader()
        applyDisplay()
        if (categoryFilter.isNotEmpty() && sourceItems.none { kw in it.genres }) ensureCategory(kw)
    }

    private fun ensureCategory(kw: String) {
        if (destroyed || sourceMode != MODE_LINE || loading || loadingMore) return
        val key = runtime.activeKey() ?: runtime.preferredKey()
        scope.launch {
            val source = runtime.sourceFor(key) ?: return@launch
            val list = withContext(Dispatchers.IO) { runCatching { source.search(kw, 1) }.getOrNull().orEmpty() }
            if (destroyed || sourceMode != MODE_LINE || searchQuery.isNotEmpty()) return@launch
            if (list.isEmpty()) return@launch
            val mapped = list.map { ShortDramaRoute.toMediaItem(key, it.copy(category = kw)) }
            mapped.forEach { ShortDramaCatalog.remember(it) }
            if (mergeItems(mapped) > 0) applyDisplay()
        }
    }

    /** 把新条目并入 sourceItems（按 id 去重、合并分类标签），返回新增条目数。 */
    private fun mergeItems(incoming: List<MediaItem>): Int {
        var added = 0
        for (item in incoming) {
            val idx = sourceItems.indexOfFirst { it.id == item.id }
            if (idx >= 0) {
                val old = sourceItems[idx]
                val merged = (old.genres + item.genres).distinct()
                if (merged != old.genres) sourceItems[idx] = old.copy(genres = merged)
            } else {
                sourceItems.add(item)
                added++
            }
        }
        return added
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
            loadWall(forceBlocks = true)
        }
    }

    private fun loadWall(forceBlocks: Boolean = false) {
        if (loading) return
        loadJob?.cancel()
        moreJob?.cancel()
        loadingMore = false
        moreHint.visibility = View.GONE
        if (sourceMode == MODE_LINE) {
            loading = false
            homeRows.onShown()
            // 从二级页返回时沿用已加载分块并补齐未完成通道，再把焦点交回原来那一行；首次 / 重试 / 重新探测才整体重拉。
            if (forceBlocks || homeRows.needsReload()) {
                homeRows.load()
            } else {
                homeRows.ensurePending()
                homeRows.restoreAfterReturn()
            }
            return
        }
        loading = true
        loadJob = scope.launch {
            try {
                val mapped: List<MediaItem> = when (sourceMode) {
                    MODE_QUARK -> withContext(Dispatchers.IO) {
                        // 只展示短剧类转存记录（PandaTV转存/短剧，兼容标题带短剧标记的旧记录），电影 / 电视剧 / 综艺不混入。
                        val list = nav.app.tvBox.transferRecords()
                            .filter { QuarkSaveLayout.isShortDramaTransfer(it) }
                            .map { r ->
                                MediaItem(
                                    id = r.itemId,
                                    title = r.itemTitle.ifBlank { r.savedName }.ifBlank { "未命名" },
                                    type = MediaType.TV,
                                    genres = listOf(QuarkSaveLayout.DIR_SHORT),
                                    year = null,
                                )
                            }
                        fillPosters(list)
                    }
                    MODE_SHARE -> {
                        val keyword = searchQuery.ifBlank { WALL_KEYWORD }
                        val raw = withContext(Dispatchers.IO) {
                            runCatching { nav.app.tvBox.shareSearch.search(keyword, 1).getOrNull() }.getOrNull().orEmpty()
                        }
                        val hits = raw.filter { QuarkSaveLayout.isShortDramaShareTitle(it.title) }
                        shareItems.clear()
                        hits.forEach { hit -> shareItems["share-tmp:${hit.id}"] = hit }
                        sharePage = 1
                        shareHasMore = hits.isNotEmpty()
                        fillPosters(hits.map { hit -> MediaItem(id = "share-tmp:${hit.id}", title = hit.title, type = MediaType.TV, genres = emptyList(), year = null) })
                    }
                    else -> {
                        val key = runtime.activeKey() ?: runtime.preferredKey()
                        val source = runtime.sourceFor(key)
                        val q = searchQuery
                        if (q.isNotEmpty()) {
                            val list = if (source == null) emptyList() else withContext(Dispatchers.IO) {
                                runCatching { source.search(q, 1) }.getOrNull().orEmpty()
                            }
                            searchPage = 1
                            searchHasMore = list.isNotEmpty()
                            feedCursor = ""
                            feedHasMore = false
                            list.map { ShortDramaRoute.toMediaItem(key, it) }
                        } else {
                            // 首页推荐：推荐流 + 热播榜 + 新剧 + 多个分类词聚合（原生 SDK 线路），可滚动继续加载。
                            val page = if (source == null) ShortLineFeedPage() else withContext(Dispatchers.IO) {
                                runCatching { source.feed("") }.getOrNull() ?: ShortLineFeedPage()
                            }
                            feedCursor = page.cursor
                            feedHasMore = page.cursor.isNotEmpty()
                            searchHasMore = false
                            page.items.map { ShortDramaRoute.toMediaItem(key, it) }
                        }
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

    // ------------------------------------------------------------------ 滚动加载更多

    /** 滚到底 / 方向键按到底时继续加载：短剧首页走推荐流游标，搜索走下一页，公开分享线路翻页。 */
    private fun loadMore() {
        if (destroyed || loading || loadingMore || panel != null) return
        when {
            sourceMode == MODE_LINE && searchQuery.isNotEmpty() && searchHasMore -> loadMoreLineSearch()
            sourceMode == MODE_LINE && searchQuery.isEmpty() && feedHasMore && feedCursor.isNotEmpty() -> loadMoreFeed()
            sourceMode == MODE_SHARE && shareHasMore -> loadMoreShare()
        }
    }

    private fun loadMoreFeed() {
        if (loadingMore) return
        loadingMore = true
        showMoreHint("正在加载更多…")
        val key = runtime.activeKey() ?: runtime.preferredKey()
        moreJob = scope.launch {
            var cursor = feedCursor
            var added = 0
            var exhausted = false
            try {
                val source = runtime.sourceFor(key)
                var rounds = 0
                while (rounds < MAX_EMPTY_BATCHES && added == 0 && cursor.isNotEmpty()) {
                    rounds++
                    val c = cursor
                    val page = if (source == null) null else withContext(Dispatchers.IO) { runCatching { source.feed(c) }.getOrNull() }
                    if (destroyed || sourceMode != MODE_LINE || searchQuery.isNotEmpty()) return@launch
                    if (page == null) { cursor = ""; exhausted = true; break }
                    val mapped = page.items.map { ShortDramaRoute.toMediaItem(key, it) }
                    mapped.forEach { ShortDramaCatalog.remember(it) }
                    added += mergeItems(mapped)
                    cursor = page.cursor
                    if (cursor.isEmpty()) exhausted = true
                }
                if (added == 0) { cursor = ""; exhausted = true }
                feedCursor = cursor
                feedHasMore = cursor.isNotEmpty()
                if (added > 0) applyDisplay()
                if (exhausted) showMoreHint("没有更多了")
            } finally {
                loadingMore = false
                hideMoreHintSoon(if (exhausted) 1200L else 200L)
            }
        }
    }

    private fun loadMoreLineSearch() {
        if (loadingMore) return
        loadingMore = true
        showMoreHint("正在加载更多…")
        val key = runtime.activeKey() ?: runtime.preferredKey()
        val q = searchQuery
        val next = searchPage + 1
        moreJob = scope.launch {
            var added = 0
            try {
                val source = runtime.sourceFor(key)
                val list = if (source == null) emptyList() else withContext(Dispatchers.IO) { runCatching { source.search(q, next) }.getOrNull().orEmpty() }
                if (destroyed || sourceMode != MODE_LINE || searchQuery != q) return@launch
                if (list.isEmpty()) { searchHasMore = false; return@launch }
                searchPage = next
                val mapped = list.map { ShortDramaRoute.toMediaItem(key, it) }
                mapped.forEach { ShortDramaCatalog.remember(it) }
                added = mergeItems(mapped)
                searchHasMore = added > 0
                if (added > 0) applyDisplay()
            } finally {
                loadingMore = false
                hideMoreHintSoon(if (added == 0) 0L else 200L)
            }
        }
    }

    private fun loadMoreShare() {
        if (loadingMore) return
        loadingMore = true
        showMoreHint("正在加载更多…")
        val keyword = searchQuery.ifBlank { WALL_KEYWORD }
        val next = sharePage + 1
        moreJob = scope.launch {
            var added = 0
            try {
                val raw = withContext(Dispatchers.IO) {
                    runCatching { nav.app.tvBox.shareSearch.search(keyword, next).getOrNull() }.getOrNull().orEmpty()
                }
                if (destroyed || sourceMode != MODE_SHARE || searchQuery.ifBlank { WALL_KEYWORD } != keyword) return@launch
                val hits = raw.filter { QuarkSaveLayout.isShortDramaShareTitle(it.title) && "share-tmp:${it.id}" !in shareItems }
                if (hits.isEmpty()) { shareHasMore = false; return@launch }
                sharePage = next
                hits.forEach { hit -> shareItems["share-tmp:${hit.id}"] = hit }
                val fresh = hits.map { hit -> MediaItem(id = "share-tmp:${hit.id}", title = hit.title, type = MediaType.TV, genres = emptyList(), year = null) }
                val withPosters = fillPosters(fresh)
                if (destroyed || sourceMode != MODE_SHARE) return@launch
                added = mergeItems(withPosters)
                if (added > 0) applyDisplay()
            } finally {
                loadingMore = false
                hideMoreHintSoon(if (added == 0) 0L else 200L)
            }
        }
    }

    private fun showMoreHint(text: String) {
        moreHint.removeCallbacks(hideHint)
        moreHint.text = text
        moreHint.visibility = View.VISIBLE
    }

    private fun hideMoreHintSoon(delayMs: Long) {
        moreHint.removeCallbacks(hideHint)
        moreHint.postDelayed(hideHint, delayMs)
    }

    private fun showLoading() {
        clearOverlay()
        if (sourceMode == MODE_LINE) return
        if (items.isEmpty()) contentBox.addView(Theme.loadingBox(ctx, "正在准备短剧线路…"), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun showEmpty() {
        clearOverlay()
        val msg = when {
            searchQuery.isNotEmpty() -> "没有找到「$searchQuery」相关的短剧，试试其他关键词"
            categoryFilter.isNotEmpty() -> "「$categoryFilter」分类暂时没有短剧，换个分类看看"
            sourceMode == MODE_QUARK -> "还没有转存的短剧：在「网盘公开分享」线路找到短剧转存后会出现在这里"
            sourceMode == MODE_SHARE -> "网盘分享里暂时没搜到短剧，稍后重试"
            else -> "短剧线路暂时不可用，稍后会自动重试"
        }
        val filtering = searchQuery.isNotEmpty() || categoryFilter.isNotEmpty()
        val action = if (filtering) "查看全部" else if (sourceMode == MODE_LINE) "重试" else "刷新"
        contentBox.addView(
            Theme.emptyOrErrorBox(ctx, msg, action, onRetry = {
                if (filtering) {
                    searchQuery = ""
                    categoryFilter = ""
                    filterMode = FilterMode.ALL
                    loadWall()
                } else {
                    if (sourceMode == MODE_LINE) probedAt = 0L
                    loadWall(forceBlocks = true)
                }
            }),
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
    }

    private fun clearOverlay() {
        var i = 0
        while (i < contentBox.childCount) {
            val child = contentBox.getChildAt(i)
            if (child !== grid && child !== homeRows.view) contentBox.removeViewAt(i) else i++
        }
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
            val n = nav.app.tvBox.transferRecords().count { QuarkSaveLayout.isShortDramaTransfer(it) }
            if (n == 0) "暂无短剧" else "$n 部"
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
            categoryFilter = ""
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
                // 红果线路属于线上短剧源：从夸克 / 公开分享线路或别的红果线路切过来时回到线上源并清筛选。
                sourceMode = MODE_LINE
                filterMode = FilterMode.ALL
                categoryFilter = ""
                searchQuery = ""
                closePanel()
                refreshHeader()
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
        if (!QuarkSaveLayout.isShortDramaShareTitle(hit.title)) {
            nav.toast("仅支持转存短剧分享")
            return
        }
        nav.toast("正在转存「${hit.title.take(16)}」…")
        scope.launch {
            // 分类按真实标题判定，不硬编码短剧目录，避免搜索「短剧」命中的电影 / 综艺混入。
            val result = withContext(Dispatchers.IO) {
                runCatching { nav.app.tvBox.transferShare(hit.id, "", hit.title) }
            }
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
        /** 一次滚动加载里最多连取几批全重复的推荐流，避免空转。 */
        const val MAX_EMPTY_BATCHES = 3
    }
}
