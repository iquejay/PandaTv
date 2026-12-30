package app.panda.tv.ui

import android.content.Context
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import app.panda.tv.model.SearchScope
import app.panda.tv.model.StateAction
import app.panda.tv.shortline.ShortDramaBlock
import app.panda.tv.shortline.ShortDramaBlockLoader
import app.panda.tv.shortline.ShortDramaCatalog
import app.panda.tv.shortline.ShortDramaArtwork
import app.panda.tv.shortline.ShortDramaMoreKey
import app.panda.tv.shortline.ShortLineCategories
import app.panda.tv.shortline.ShortLineRuntime
import app.panda.tv.tvbox.MediaHit
import app.panda.tv.tvbox.QuarkNameNormalizer
import app.panda.tv.tvbox.QuarkSaveLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 短剧独立搜索页（设计稿 06 / 07）：
 * 入口态提供最近搜索（SHORT_DRAMA scope）、热门词、类型快捷入口与「猜你想看」；
 * 结果态按「全部 / 内置短剧源 / 我的夸克转存 / 网盘公开分享」分栏，各来源独立分页不混排。
 */
class ShortDramaSearchScreen(
    ctx: Context,
    nav: Navigator,
    initialQuery: String = "",
    saved: Bundle? = null,
) : Screen(ctx, nav) {
    override val activeTab: String = "shortdrama"

    private val m = Theme.metrics(ctx)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Theme.INK_950)
        setPadding(m.pageH, Theme.dp(ctx, 10), m.pageH, Theme.dp(ctx, 12))
        clipChildren = false
    }
    private val barRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val backBtn = Theme.pillButton(ctx, "返回", padH = 12, padV = 7, sp = 13.5f, quiet = true).apply {
        setOnClickListener { nav.back() }
    }
    private val input = EditText(ctx).apply {
        hint = "搜索短剧"
        setHintTextColor(Theme.PAPER_52)
        setTextColor(Theme.PAPER_50)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.textPx(ctx, 16f))
        isSingleLine = true
        filters = arrayOf(InputFilter.LengthFilter(100))
        inputType = InputType.TYPE_CLASS_TEXT
        imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        showSoftInputOnFocus = false
        setPadding(Theme.dp(ctx, 14), Theme.dp(ctx, 8), Theme.dp(ctx, 14), Theme.dp(ctx, 8))
        background = Theme.focusBox(ctx, Theme.INK_850, Theme.INK_850, Theme.LINE_2, radiusDp = 10)
    }
    private val searchBtn = Theme.pillButton(ctx, "搜索", primary = true, padH = 16, padV = 7, sp = 13.5f)
    private val clearBtn = Theme.pillButton(ctx, "清除", padH = 14, padV = 7, sp = 13.5f, quiet = true)
    private val filters = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
        setPadding(0, Theme.dp(ctx, 10), 0, Theme.dp(ctx, 4))
    }
    private val countTv = Theme.label(ctx, "", sp = 12.5f, color = Theme.PAPER_52)
    private val contentBox = FrameLayout(ctx)
    private val discovery = Theme.focusScrollView(ctx).apply {
        isFocusable = false
        isVerticalScrollBarEnabled = false
        descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        Theme.configureScrollView(ctx, this)
    }
    private val discoveryBody = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val grid = Theme.verticalGrid(ctx, contentBox).apply {
        setHorizontalSpacing(m.gridGapH)
        setVerticalSpacing(m.gridGapV)
        setPadding(0, Theme.dp(ctx, 12), 0, Theme.dp(ctx, 10))
        visibility = View.GONE
        Theme.bindGridHeaderNavigation(
            this,
            columns = COLUMNS,
            onReachEnd = { _, isNewPress -> if (isNewPress) loadMore() },
            header = { searchBtn },
        )
    }
    private val loadingBox = Theme.loadingBox(ctx, "正在搜索短剧…")

    private val runtime: ShortLineRuntime get() = nav.app.tvBox.shortLine()
    private val loader get() = ShortDramaBlockLoader(runtime)
    private val filterBtns = LinkedHashMap<Source, LinearLayout>()
    private val shareHits = HashMap<String, MediaHit>()
    private val lineItems = ArrayList<MediaItem>()
    private val quarkItems = ArrayList<MediaItem>()
    private val shareItems = ArrayList<MediaItem>()
    private val shown = ArrayList<MediaItem>()
    private val adapter = GridAdapter()
    private var source = Source.ALL
    private var query = ""
    private var lineCursor = ""
    private var linePage = 1
    private var sharePage = 1
    private var shareHasMore = false
    private var lineHasMore = false
    private var loading = false
    private var loadingMore = false
    private var destroyed = false
    private var discoverJob: Job? = null
    private var searchJob: Job? = null
    private var guessing: List<MediaItem> = emptyList()
    private var expandedTypes = false

    override val view: View get() = root

    init {
        barRow.addView(backBtn)
        barRow.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = Theme.dp(ctx, 10)
            rightMargin = Theme.dp(ctx, 10)
        })
        // 搜索在左、清除在右（设计稿 06 / 07）
        barRow.addView(searchBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = Theme.dp(ctx, 8)
        })
        barRow.addView(clearBtn)
        root.addView(barRow)
        root.addView(Theme.hairline(ctx))
        for (s in Source.entries) {
            val btn = Theme.pillButton(ctx, s.label, padH = 12, padV = 5, sp = 13f, quiet = true)
            filterBtns[s] = btn
            filters.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (filterBtns.size > 1) leftMargin = Theme.dp(ctx, 8)
            })
            btn.setOnClickListener {
                source = s
                refreshFilters()
                refreshShown()
            }
        }
        filters.addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        filters.addView(countTv)
        root.addView(filters)
        root.addView(Theme.hairline(ctx))
        root.addView(contentBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        contentBox.addView(discovery, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        discovery.addView(discoveryBody, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        grid.adapter = adapter
        contentBox.addView(grid, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || loading || loadingMore || shown.isEmpty()) return
                val last = (0 until grid.childCount).map { grid.getChildAdapterPosition(grid.getChildAt(it)) }.maxOrNull() ?: -1
                if (last >= shown.size - COLUMNS * 2) loadMore()
            }
        })
        searchBtn.setOnClickListener { submit() }
        clearBtn.setOnClickListener { clear() }
        input.setOnEditorActionListener { _, action, _ ->
            if (action == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH || action == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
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
        buildDiscovery()
        val initial = saved?.getString("query").orEmpty().ifBlank { initialQuery }.trim()
        if (initial.isEmpty()) {
            showDiscovery()
            post { input.requestFocus() }
        } else {
            input.setText(initial)
            input.setSelection(initial.length)
            submit()
        }
    }

    override fun saveRoute() = super.saveRoute().apply {
        putString("page", "shortdramaSearch")
        putString("query", query)
    }

    override fun onShown() {
        if (query.isEmpty()) refreshRecent()
    }

    override fun onHidden() {
        discoverJob?.cancel()
        searchJob?.cancel()
        loading = false
        loadingMore = false
    }

    override fun onDestroy() {
        destroyed = true
        scope.cancel()
    }

    override fun onBackPressed(): Boolean {
        if (query.isNotEmpty() && input.text.toString().trim().isEmpty()) {
            clear()
            return true
        }
        return false
    }

    private fun post(action: () -> Unit) = root.post { if (!destroyed) action() }

    // ------------------------------------------------------------------ 入口态

    private fun buildDiscovery() {
        discoveryBody.removeAllViews()
        discoveryBody.addView(section("最近搜索", clearAction = "清除") {
            nav.saveUser(StateAction.ClearSearches(SearchScope.SHORT_DRAMA)) { refreshRecent() }
        }.apply { tag = "recentHead" })
        val recentBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            tag = "recentBox"
        }
        discoveryBody.addView(recentBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = Theme.dp(ctx, 8)
            bottomMargin = Theme.dp(ctx, 14)
        })
        discoveryBody.addView(section("热门搜索"))
        val hotBox = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        discoveryBody.addView(hotBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = Theme.dp(ctx, 8)
            bottomMargin = Theme.dp(ctx, 14)
        })
        val hotWords = ShortLineCategories.KEYWORDS.take(HOT_LIMIT)
        hotWords.forEachIndexed { i, word ->
            val chip = Theme.pillButton(ctx, "${i + 1}  $word", padH = 14, padV = 7, sp = 13.5f, quiet = true)
            chip.setOnClickListener { searchWord(word) }
            hotBox.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (i > 0) leftMargin = Theme.dp(ctx, 8)
            })
        }
        discoveryBody.addView(section("按类型找", moreAction = if (expandedTypes) "收起" else "更多") {
            expandedTypes = !expandedTypes
            buildDiscovery()
        })
        val typesBox = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        discoveryBody.addView(typesBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = Theme.dp(ctx, 8)
            bottomMargin = Theme.dp(ctx, 14)
        })
        val types = if (expandedTypes) ShortLineCategories.KEYWORDS + ShortLineCategories.EXTRA else ShortLineCategories.KEYWORDS + ShortLineCategories.EXTRA.take(3)
        types.forEachIndexed { i, kw ->
            val chip = Theme.pillButton(ctx, kw, padH = 12, padV = 6, sp = 13f, quiet = true)
            chip.setOnClickListener { searchWord(kw) }
            typesBox.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (i > 0) leftMargin = Theme.dp(ctx, 6)
            })
        }
        discoveryBody.addView(section("猜你想看"))
        val guessRow = Theme.horizontalGrid(ctx, discoveryBody).apply {
            setItemSpacing(m.gridGapH)
        }
        val frame = Theme.framedHorizontalRow(ctx, guessRow, m.posterRowH, m.rowPadV, m.rowPadV)
        discoveryBody.addView(frame)
        guessRow.adapter = object : RecyclerView.Adapter<GuessVH>() {
            override fun getItemCount(): Int = guessing.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GuessVH = GuessVH(MediaCardView(ctx, wide = false))
            override fun onBindViewHolder(holder: GuessVH, position: Int) {
                val item = guessing[position]
                holder.card.bind(nav.app, item)
                holder.card.setOnClickListener { nav.openPlayer(item.id) }
            }
        }
        refreshRecent()
        if (guessing.isEmpty()) loadGuess()
    }

    private fun refreshRecent() {
        val box = discoveryBody.findViewWithTag<LinearLayout>("recentBox") ?: return
        val head = discoveryBody.findViewWithTag<LinearLayout>("recentHead")
        val recents = nav.app.userStore.get().searches.filter { it.scope == SearchScope.SHORT_DRAMA }.map { it.query }.take(8)
        (head?.getChildAt(1) as? TextView)?.visibility = if (recents.isEmpty()) View.GONE else View.VISIBLE
        box.removeAllViews()
        recents.forEachIndexed { i, word ->
            val chip = Theme.pillButton(ctx, word, padH = 12, padV = 6, sp = 13f, quiet = true)
            chip.setOnClickListener { searchWord(word) }
            box.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (i > 0) leftMargin = Theme.dp(ctx, 8)
            })
        }
        if (recents.isEmpty()) {
            box.addView(Theme.label(ctx, "暂无短剧搜索记录", sp = 12.5f, color = Theme.PAPER_52))
        }
    }

    private fun loadGuess() {
        discoverJob?.cancel()
        discoverJob = scope.launch {
            val page = withContext(Dispatchers.IO) { runCatching { loader.page(ShortDramaMoreKey.DISCOVER) }.getOrNull() }
            if (destroyed || page == null || query.isNotEmpty()) return@launch
            guessing = page.items.take(12)
            buildDiscovery()
            discoveryBody.getChildAt(discoveryBody.childCount - 1)?.let { frame ->
                val row = (frame as? FrameLayout)?.getChildAt(0) as? RecyclerView
                row?.adapter?.notifyDataSetChanged()
            }
        }
    }

    private fun section(title: String, moreAction: String? = null, clearAction: String? = null, onAction: () -> Unit = {}): LinearLayout {
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(View(ctx).apply {
            background = Theme.box(Theme.BAMBOO_400, radiusDp = 2, ctx = ctx)
            layoutParams = LinearLayout.LayoutParams(Theme.dp(ctx, 3), Theme.dp(ctx, 16)).apply { rightMargin = Theme.dp(ctx, 9) }
        })
        head.addView(Theme.label(ctx, title, sp = 16f, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val actionLabel = moreAction ?: clearAction
        if (actionLabel != null) {
            val btn = Theme.pillButton(ctx, actionLabel, padH = 10, padV = 4, sp = 12.5f, quiet = true)
            btn.setOnClickListener { onAction() }
            head.addView(btn)
        }
        return head
    }

    // ------------------------------------------------------------------ 提交与结果

    private fun searchWord(word: String) {
        input.setText(word)
        input.setSelection(word.length)
        submit()
    }

    private fun submit() {
        val q = input.text.toString().trim()
        if (q.isEmpty()) {
            clear()
            return
        }
        // 防止同一个确认键的 ACTION_UP 二次触发「搜索」按钮把结果焦点又拉回按钮。
        searchBtn.isClickable = false
        query = q
        source = Source.ALL
        showResults()
        nav.saveUser(StateAction.AddSearch(query, SearchScope.SHORT_DRAMA))
        load()
        post {
            searchBtn.isClickable = true
            if (!input.hasFocus()) input.clearFocus()
            grid.requestFocus()
        }
    }

    private fun clear() {
        query = ""
        lineItems.clear()
        quarkItems.clear()
        shareItems.clear()
        shareHits.clear()
        shown.clear()
        lineCursor = ""
        shareHasMore = false
        lineHasMore = false
        input.text.clear()
        showDiscovery()
        post { input.requestFocus() }
    }

    private fun showDiscovery() {
        contentBox.removeView(loadingBox)
        discovery.visibility = View.VISIBLE
        grid.visibility = View.GONE
        filters.visibility = View.GONE
        refreshRecent()
    }

    private fun showResults() {
        discovery.visibility = View.GONE
        grid.visibility = View.VISIBLE
        filters.visibility = View.VISIBLE
        refreshFilters()
        if (contentBox.indexOfChild(loadingBox) < 0) {
            contentBox.addView(loadingBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        loadingBox.visibility = View.VISIBLE
    }

    private fun refreshFilters() {
        for ((s, btn) in filterBtns) Theme.setPillSelected(btn, s == source)
        countTv.text = "${displayItems().size} 部"
    }

    private fun displayItems(): List<MediaItem> = when (source) {
        Source.ALL -> lineItems + quarkItems + shareItems
        Source.LINE -> lineItems
        Source.QUARK -> quarkItems
        Source.SHARE -> shareItems
    }

    private fun refreshShown() {
        shown.clear()
        shown.addAll(displayItems())
        adapter.notifyDataSetChanged()
        refreshFilters()
        loadingBox.visibility = View.GONE
        if (shown.isEmpty()) showEmpty() else clearOverlay()
    }

    private fun load() {
        searchJob?.cancel()
        loading = true
        loadingMore = false
        val q = query
        searchJob = scope.launch {
            lineItems.clear()
            quarkItems.clear()
            shareItems.clear()
            shareHits.clear()
            lineCursor = ""
            linePage = 1
            sharePage = 1
            lineHasMore = true
            shareHasMore = true
            val lineDeferred = launch(Dispatchers.IO) {
                val page = runCatching { loader.page(ShortDramaMoreKey.CATEGORY(q)) }.getOrNull()
                if (destroyed || query != q) return@launch
                lineItems.addAll(page?.items.orEmpty())
                lineCursor = page?.cursor.orEmpty()
                lineHasMore = lineCursor.isNotEmpty()
            }
            val quarkDeferred = launch(Dispatchers.IO) {
                val hits = nav.app.tvBox.transferRecords().filter { QuarkSaveLayout.isShortDramaTransfer(it) }
                    .filter { it.itemTitle.contains(q, ignoreCase = true) || it.savedName.contains(q, ignoreCase = true) }
                withContext(Dispatchers.Main.immediate) {
                    if (destroyed || query != q) return@withContext
                    quarkItems.addAll(ShortDramaBlock.quarkItems(hits))
                }
            }
            val shareDeferred = launch(Dispatchers.IO) {
                val raw = runCatching { nav.app.tvBox.shareSearch.search(q, 1).getOrNull() }.getOrNull().orEmpty()
                    .filter { QuarkSaveLayout.isShortDramaShareTitle(it.title) && it.title.contains(q, ignoreCase = true) }
                withContext(Dispatchers.Main.immediate) {
                    if (destroyed || query != q) return@withContext
                    raw.forEach { hit -> shareHits["share-tmp:${hit.id}"] = hit }
                    shareItems.addAll(raw.map { hit -> MediaItem(id = "share-tmp:${hit.id}", title = hit.title, type = MediaType.TV, genres = emptyList(), year = null) })
                    shareHasMore = raw.isNotEmpty()
                }
            }
            lineDeferred.join()
            quarkDeferred.join()
            shareDeferred.join()
            if (destroyed || query != q) return@launch
            loading = false
            refreshShown()
            // 转存 / 公开分享条目只有标题，先出结果，再后台按剧名补海报，避免搜索等待。
            enrichLocalPosters(q)
        }
    }

    private suspend fun enrichLocalPosters(q: String) {
        val local = quarkItems + shareItems
        if (local.isEmpty()) return
        val filled = ShortDramaArtwork.fill(nav.app, runtime, local)
        if (destroyed || query != q) return
        val byId = filled.associateBy { it.id }
        var changed = false
        quarkItems.replaceAll { old -> byId[old.id]?.also { if (it.poster != old.poster) changed = true } ?: old }
        shareItems.replaceAll { old -> byId[old.id]?.also { if (it.poster != old.poster) changed = true } ?: old }
        if (changed) adapter.notifyDataSetChanged()
    }

    private fun loadMore() {
        if (destroyed || loading || loadingMore) return
        loadingMore = true
        val q = query
        scope.launch {
            try {
                val added = when {
                    source == Source.LINE || (source == Source.ALL && lineHasMore && lineCursor.isNotEmpty()) -> {
                        val next = withContext(Dispatchers.IO) { runCatching { loader.page(ShortDramaMoreKey.CATEGORY(q), lineCursor) }.getOrNull() }
                        if (destroyed || query != q || next == null) false
                        else {
                            lineCursor = next.cursor
                            lineHasMore = lineCursor.isNotEmpty()
                            val existing = lineItems.map { it.id }.toHashSet()
                            val fresh = next.items.filter { it.id !in existing }
                            lineItems.addAll(fresh)
                            fresh.isNotEmpty()
                        }
                    }
                    source == Source.SHARE || (source == Source.ALL && shareHasMore) -> {
                        val nextPage = sharePage + 1
                        val raw = withContext(Dispatchers.IO) {
                            runCatching { nav.app.tvBox.shareSearch.search(q, nextPage).getOrNull() }.getOrNull().orEmpty()
                                .filter { QuarkSaveLayout.isShortDramaShareTitle(it.title) && "share-tmp:${it.id}" !in shareHits }
                        }
                        if (destroyed || query != q || raw.isEmpty()) {
                            shareHasMore = false
                            false
                        } else {
                            sharePage = nextPage
                            raw.forEach { hit -> shareHits["share-tmp:${hit.id}"] = hit }
                            shareItems.addAll(raw.map { hit -> MediaItem(id = "share-tmp:${hit.id}", title = hit.title, type = MediaType.TV, genres = emptyList(), year = null) })
                            true
                        }
                    }
                    else -> false
                }
                if (!destroyed && query == q && added) {
                    refreshShown()
                    enrichLocalPosters(q)
                }
            } finally {
                loadingMore = false
            }
        }
    }

    private fun showEmpty() {
        clearOverlay()
        contentBox.addView(
            Theme.emptyOrErrorBox(ctx, "没有找到「$query」相关的短剧，试试其他关键词", "清除", focusRetry = true) { clear() },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
    }

    private fun clearOverlay() {
        var i = 0
        while (i < contentBox.childCount) {
            val child = contentBox.getChildAt(i)
            if (child !== grid && child !== loadingBox) contentBox.removeViewAt(i) else i++
        }
    }

    /** 网盘公开分享：按真实标题判定分类后转存并播放。 */
    private fun playShare(itemId: String) {
        val hit = shareHits[itemId] ?: return
        if (!QuarkSaveLayout.isShortDramaShareTitle(hit.title)) {
            nav.toast("仅支持转存短剧分享")
            return
        }
        nav.toast("正在转存「${hit.title.take(16)}」…")
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { nav.app.tvBox.transferShareResource(hit.id, hit.title) } }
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

    private enum class Source(val label: String) {
        ALL("全部"), LINE("内置短剧源"), QUARK("我的夸克转存"), SHARE("网盘公开分享"),
    }

    private inner class GridAdapter : RecyclerView.Adapter<GridAdapter.VH>() {
        init { setHasStableIds(true) }
        override fun getItemId(position: Int): Long = shown[position].id.hashCode().toLong()
        override fun getItemCount(): Int = shown.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH = VH(MediaCardView(ctx, wide = false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = shown[position]
            val fromQuark = item.id in quarkItems.map { it.id }
            val fromShare = item.id in shareItems.map { it.id }
            val origin = when {
                fromQuark -> "我的夸克"
                fromShare -> "网盘分享"
                else -> "内置源"
            }
            val sub = listOfNotNull(origin, item.episodes?.let { "$it 集" }).joinToString(" · ")
            holder.card.bind(
                nav.app,
                item,
                subtitleOverride = sub,
                statusOverride = if (fromQuark) "已转存" else null,
                allowExternalImage = fromQuark || fromShare,
            )
            val click = View.OnClickListener {
                if (fromShare) playShare(item.id) else nav.openPlayer(item.id)
            }
            holder.card.setOnClickListener(click)
            holder.card.setOnLongClickListener { click.onClick(it); true }
        }

        inner class VH(val card: MediaCardView) : RecyclerView.ViewHolder(card)
    }

    private inner class GuessVH(val card: MediaCardView) : RecyclerView.ViewHolder(card)

    private companion object {
        const val COLUMNS = 6
        const val HOT_LIMIT = 6
    }
}
