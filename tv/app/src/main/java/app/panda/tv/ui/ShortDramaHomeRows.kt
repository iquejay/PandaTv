package app.panda.tv.ui

import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import app.panda.tv.model.HistoryEntry
import app.panda.tv.model.MediaItem
import app.panda.tv.model.Rules
import app.panda.tv.shortline.ShortDramaArtwork
import app.panda.tv.shortline.ShortDramaBlock
import app.panda.tv.shortline.ShortDramaBlockLoader
import app.panda.tv.shortline.ShortDramaCatalog
import app.panda.tv.shortline.ShortDramaMoreKey
import app.panda.tv.shortline.ShortDramaRoute
import app.panda.tv.shortline.ShortLineCategories
import app.panda.tv.shortline.ShortLineRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * 短剧 Tab 首页的分块横滑内容区（设计稿 01 / 02）：
 * 继续观看 → 热播榜 → 最新上线 → 题材推荐行 ×16 → 我的夸克转存。
 * 每行保留来源标签与独立游标，行尾「更多」进二级平铺页，行内右滑到底可追加下一页。
 */
class ShortDramaHomeRows(
    private val ctx: Context,
    private val nav: Navigator,
    private val scope: CoroutineScope,
    private val onOpenSearch: () -> Unit,
    private val onOpenPanel: () -> Unit,
) {
    private val m = Theme.metrics(ctx)
    private val runtime: ShortLineRuntime get() = nav.app.tvBox.shortLine()
    private val loader get() = ShortDramaBlockLoader(runtime)
    private val posterPool = RecyclerView.RecycledViewPool().apply { setMaxRecycledViews(0, 18) }
    private val blocks = ArrayList<ShortDramaBlock>()
    private val cursors = HashMap<String, String>()
    private val history = HashMap<String, HistoryEntry>()
    private val ranked = HashMap<String, Boolean>()
    private val fresh = HashMap<String, Boolean>()
    private val blank = HashMap<String, Boolean>()
    private val adapter = BlockAdapter()
    private val loadJobs = HashMap<String, Job>()

    val view = Theme.homeVerticalList(ctx).apply {
        setVerticalSpacing(Theme.dp(ctx, 14))
        setPadding(0, Theme.dp(ctx, 4), 0, Theme.dp(ctx, 44))
        adapter = this@ShortDramaHomeRows.adapter
        setOnUnhandledKeyListener { event ->
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_UP && selectedPosition == 0) {
                onOpenSearch()
                true
            } else false
        }
    }

    private var destroyed = false
    private var visible = false
    private var mainJob: Job? = null
    private var returnKey: String? = null
    private var pendingMoreFocus: String? = null

    fun hasBlocks(): Boolean = blocks.isNotEmpty()

    /**
     * 从二级页返回：把焦点精确交回进入前那一行的「更多」按钮。
     * 行已可见时立即聚焦；若行被回收/尚未布局，则记下 pending，在行重新 attach 时聚焦。
     * 返回 true 表示目标行存在（即使焦点要等下一帧 attach），false 时交给页面默认焦点恢复。
     */
    fun consumeReturnFocus(): Boolean {
        val key = returnKey ?: return false
        returnKey = null
        if (view.visibility != View.VISIBLE) return false
        val idx = blocks.indexOfFirst { it.key == key }
        if (idx < 0) {
            pendingMoreFocus = null
            return false
        }
        pendingMoreFocus = key
        view.selectedPosition = idx
        view.scrollToPosition(idx)
        tryFocusPendingMore()
        return true
    }

    private fun tryFocusPendingMore(): Boolean {
        val key = pendingMoreFocus ?: return false
        val idx = blocks.indexOfFirst { it.key == key }
        if (idx < 0) {
            pendingMoreFocus = null
            return false
        }
        val vh = view.findViewHolderForAdapterPosition(idx) as? RowViewHolder ?: return false
        if (!vh.focusMore()) return false
        pendingMoreFocus = null
        return true
    }

    fun onShown() {
        visible = true
        refreshLocal()
    }

    fun onHidden() {
        visible = false
    }

    fun destroy() {
        destroyed = true
        pendingMoreFocus = null
        mainJob?.cancel()
        loadJobs.values.forEach { it.cancel() }
        loadJobs.clear()
    }

    /** 顶部「全部」chip 或回到首页后滚回第一行并把焦点交给内容区。 */
    fun focusFirst(): Boolean {
        pendingMoreFocus = null
        if (view.visibility != View.VISIBLE || adapter.itemCount == 0) return false
        view.scrollToPosition(0)
        view.selectedPosition = 0
        return view.requestFocus()
    }

    /** 「更多类型」等入口：把焦点定位到指定行（如 `cat:战神`）。 */
    fun focusBlock(key: String): Boolean {
        pendingMoreFocus = null
        if (view.visibility != View.VISIBLE) return false
        val idx = blocks.indexOfFirst { it.key == key }
        if (idx < 0) return false
        view.selectedPosition = idx
        return view.requestFocus()
    }

    /** 已尝试拉取过的分块（含返回空的分块），避免返回首页时重复请求。 */
    private val attempted = HashSet<String>()

    private fun onlineKeys(): List<ShortDramaMoreKey> =
        listOf(ShortDramaMoreKey.RANK, ShortDramaMoreKey.NEW, ShortDramaMoreKey.DISCOVER) +
            (ShortLineCategories.KEYWORDS + ShortLineCategories.EXTRA).map { ShortDramaMoreKey.CATEGORY(it) }

    /** 还没有任何线上行且所有通道都已试过（首轮全失败）时，返回首页需要整体重试。 */
    fun needsReload(): Boolean =
        blocks.none { it.key != "continue" && it.key != "myquark" } &&
            onlineKeys().all { it.encode() in attempted }

    /** 初始化 / 重新加载线上分块；本地行（继续观看 / 我的夸克转存）只做刷新，不触发网络。 */
    fun load(freshProbe: Boolean = false) {
        pendingMoreFocus = null
        mainJob?.cancel()
        loadJobs.values.forEach { it.cancel() }
        loadJobs.clear()
        cursors.clear()
        attempted.clear()
        val keepLocal = blocks.filter { it.key == "continue" || it.key == "myquark" }
        submit(keepLocal)
        launchFetch(freshProbe)
    }

    /** 补拉上次离开页面时尚未完成的线上分块，不重复请求已尝试过的通道。 */
    fun ensurePending() {
        if (destroyed) return
        if (onlineKeys().all { it.encode() in attempted }) return
        if (mainJob?.isActive == true) return
        launchFetch(false)
    }

    private fun launchFetch(freshProbe: Boolean) {
        mainJob = scope.launch {
            val gate = Semaphore(4)
            val pending = onlineKeys().filter { it.encode() !in attempted }
            // 并发 4 路拉取；离开页面不中断，回来后直接是完整分块。
            coroutineScope {
                pending.map { key -> async { gate.withPermit { fetchBlock(key) } } }.forEach { it.await() }
            }
            if (freshProbe && blocks.isEmpty()) {
                // 首轮失败时交由外层提示重试，不静默展示空白。
                nav.toast("短剧内容加载失败，请稍后重试")
            }
        }
    }

    /** 历史 / 转存记录更新时调用，不影响已加载的线上分块与焦点。 */
    fun refreshLocal() {
        if (destroyed) return
        val cont = continueItems()
        val quark = quarkItems()
        val next = ArrayList<ShortDramaBlock>()
        blocks.filter { it.key == "continue" || it.key == "myquark" }.forEach { next.add(it) }
        next.forEach { blocks.remove(it) }
        if (cont.isNotEmpty()) blocks.add(0, ShortDramaBlock.continueRow(cont))
        if (quark.isNotEmpty()) blocks.add(ShortDramaBlock.quarkRow(quark))
        submit(blocks.toList())
        enrichQuarkPosters(quark)
    }

    /** 转存行只有标题，后台按剧名补海报后局部刷新该行，不阻塞其他分块。 */
    private fun enrichQuarkPosters(base: List<MediaItem>) {
        if (base.isEmpty() || base.all { !it.poster.isNullOrBlank() }) return
        scope.launch {
            val filled = ShortDramaArtwork.fill(nav.app, runtime, base)
            if (destroyed) return@launch
            val idx = blocks.indexOfFirst { it.key == "myquark" }
            if (idx < 0) return@launch
            val byId = filled.associateBy { it.id }
            val updated = blocks[idx].copy(items = blocks[idx].items.map { byId[it.id] ?: it })
            if (updated == blocks[idx]) return@launch
            blocks[idx] = updated
            submit(blocks.toList())
        }
    }

    private suspend fun fetchBlock(key: ShortDramaMoreKey) {
        if (destroyed) return
        val page = runCatching { withContext(Dispatchers.IO) { loader.page(key) } }.getOrNull()
        // 被取消的协程不得写入 attempted，否则下一轮补拉会误以为该通道已成功尝试。
        coroutineContext.ensureActive()
        if (destroyed) return
        attempted.add(key.encode())
        if (page == null || page.items.isEmpty()) return
        val block = when (key) {
            ShortDramaMoreKey.RANK -> ShortDramaBlock.rankRow(page.items.take(RANK_LIMIT))
            ShortDramaMoreKey.NEW -> ShortDramaBlock.newRow(page.items.take(NEW_LIMIT))
            ShortDramaMoreKey.DISCOVER -> ShortDramaBlock.discoverRow(page.items)
            is ShortDramaMoreKey.CATEGORY -> ShortDramaBlock.categoryRow(key.keyword, page.items)
            else -> return
        }
        if (destroyed) return
        recordMeta(block, page.cursor)
        if (blocks.none { it.key == block.key }) {
            val next = ArrayList(blocks)
            next.add(block)
            // 分块按固定顺序展示，不受并发通道完成先后影响。
            next.sortBy(::displayOrder)
            submit(next)
        }
    }

    /** 首页行序：继续观看 → 热播榜 → 最新上线 → 猜你想看 → 题材行（KEYWORDS 优先，其次 EXTRA）→ 我的夸克转存。 */
    private fun displayOrder(block: ShortDramaBlock): Int = when {
        block.key == "continue" -> 0
        block.key == "rank" -> 1
        block.key == "new" -> 2
        block.key == "discover" -> 3
        block.key == "myquark" -> 100
        block.key.startsWith("cat:") -> {
            val kw = block.key.removePrefix("cat:")
            val kwIndex = ShortLineCategories.KEYWORDS.indexOf(kw)
            val extraIndex = ShortLineCategories.EXTRA.indexOf(kw)
            when {
                kwIndex >= 0 -> 10 + kwIndex
                extraIndex >= 0 -> 30 + extraIndex
                else -> 60
            }
        }
        else -> 90
    }

    private fun recordMeta(block: ShortDramaBlock, cursor: String) {
        cursors[block.key] = cursor
        ranked[block.key] = block.ranked
        fresh[block.key] = block.key == "new"
        blank[block.key] = block.key == "myquark"
        block.items.forEach { ShortDramaCatalog.remember(it) }
    }

    private fun continueItems(): List<MediaItem> {
        val entries = Rules.continuing(nav.app.userStore.get().history).filter { ShortDramaRoute.isShortDrama(it.id) }.take(14)
        if (entries.isEmpty()) return emptyList()
        return entries.mapNotNull { h ->
            nav.app.douban.localItem(h.id)?.let { item ->
                history[item.id] = h
                val ep = h.episode?.takeIf { it > 0 }
                val sub = if (ep != null) "看到第 $ep 集" else item.genres.firstOrNull().orEmpty()
                item.copy(tagline = sub)
            }
        }
    }

    private fun quarkItems(): List<MediaItem> = ShortDramaBlock.quarkItems(nav.app.tvBox.transferRecords())

    private fun submit(next: List<ShortDramaBlock>) {
        val old = blocks.toList()
        val sorted = next.sortedBy(::displayOrder)
        blocks.clear()
        blocks.addAll(sorted)
        if (!visible || destroyed) return
        val diff = object : DiffUtil.Callback() {
            override fun getOldListSize() = old.size
            override fun getNewListSize() = sorted.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int) = old[oldItemPosition].key == sorted[newItemPosition].key
            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int) = old[oldItemPosition].sameContent(sorted[newItemPosition])
        }
        adapter.submitDiff(diff)
    }

    /** 行尾按右或最后一卡再按右时，按该行自己的游标追加一页。 */
    private fun loadRowMore(block: ShortDramaBlock) {
        val key = block.key
        val cursor = cursors[key].orEmpty()
        if (cursor.isEmpty() || loadJobs.containsKey(key) || destroyed) return
        val moreKey = block.moreKey ?: return
        loadJobs[key] = scope.launch {
            try {
                val page = withContext(Dispatchers.IO) { loader.page(moreKey, cursor) }
                if (destroyed || page.items.isEmpty()) {
                    cursors[key] = ""
                    return@launch
                }
                val merged = (block.items + page.items).distinctBy { it.id }
                val updated = block.copy(items = merged)
                cursors[key] = page.cursor
                val idx = blocks.indexOfFirst { it.key == key }
                if (idx >= 0) {
                    val next = ArrayList(blocks)
                    next[idx] = updated
                    submit(next)
                }
            } finally {
                loadJobs.remove(key)
            }
        }
    }

    private inner class BlockAdapter : RecyclerView.Adapter<RowViewHolder>() {
        private var lastBlocks: List<ShortDramaBlock> = emptyList()

        init {
            setHasStableIds(true)
        }

        fun submitDiff(diff: DiffUtil.Callback) {
            val result = DiffUtil.calculateDiff(diff)
            lastBlocks = blocks.toList()
            result.dispatchUpdatesTo(this)
        }

        override fun getItemId(position: Int): Long = blocks[position].key.hashCode().toLong()
        override fun getItemCount(): Int = blocks.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowViewHolder = RowViewHolder()
        override fun onBindViewHolder(holder: RowViewHolder, position: Int) = holder.bind(blocks[position])
        override fun onBindViewHolder(holder: RowViewHolder, position: Int, payloads: MutableList<Any>) = holder.bind(blocks[position])
        override fun onViewAttachedToWindow(holder: RowViewHolder) = holder.attach()
        override fun onViewDetachedFromWindow(holder: RowViewHolder) = holder.detach()

        fun snapshot(): List<ShortDramaBlock> = lastBlocks
    }

    private inner class RowViewHolder : RecyclerView.ViewHolder(
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        },
    ) {
        private val root = itemView as LinearLayout
        private val moreBtn = Theme.pillButton(ctx, "更多", padH = 10, padV = 5, sp = 13f, quiet = true)
        private val head = Theme.sectionHeader(ctx, "", m.pageH, Theme.dp(ctx, 4), moreBtn)
        private val titleTv = head.getChildAt(1) as TextView
        private val rowGrid = Theme.horizontalGrid(ctx, root).apply {
            setItemSpacing(m.gridGapH)
            setRecycledViewPool(posterPool)
        }
        private val rowFrame = Theme.framedHorizontalRow(
            ctx,
            rowGrid,
            rowHeightPx = m.posterRowH,
            padTopPx = m.rowPadV,
            padBottomPx = m.rowPadV,
        )
        private val cards = CardRowAdapter()
        private var block: ShortDramaBlock? = null
        private var attached = false

        init {
            root.addView(head)
            rowGrid.adapter = cards
            root.addView(rowFrame)
            moreBtn.setOnKeyListener { _, code, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (code) {
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
                    KeyEvent.KEYCODE_DPAD_DOWN -> rowGrid.requestFocus()
                    else -> false
                }
            }
            rowGrid.setOnKeyInterceptListener { event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyInterceptListener false
                val current = block ?: return@setOnKeyInterceptListener false
                val count = cards.itemCount
                if (count == 0) return@setOnKeyInterceptListener false
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (rowGrid.selectedPosition == count - 1 && moreBtn.visibility == View.VISIBLE) {
                            moreBtn.requestFocus()
                            true
                        } else false
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (rowGrid.selectedPosition >= count - 1 && !cursors[current.key].isNullOrEmpty()) {
                            loadRowMore(current)
                        }
                        false
                    }
                    else -> false
                }
            }
        }

        fun bind(b: ShortDramaBlock) {
            block = b
            if (titleTv.text.toString() != b.title) titleTv.text = b.title
            moreBtn.visibility = if (b.moreKey == null) View.GONE else View.VISIBLE
            moreBtn.setOnClickListener {
                b.moreKey?.let { mk ->
                    returnKey = b.key
                    pendingMoreFocus = null
                    nav.openShortDramaMore(mk)
                }
            }
            cards.setItems(b)
        }

        fun attach() {
            attached = true
            block?.let { cards.setItems(it) }
            if (pendingMoreFocus != null && pendingMoreFocus == block?.key) {
                // 从二级页返回时该行刚滚入 / 重新 attach：此时按钮已挂到窗口，下一帧聚焦「更多」。
                this@ShortDramaHomeRows.view.post {
                    if (pendingMoreFocus == block?.key) tryFocusPendingMore()
                }
            }
        }

        /** 聚焦本行行尾「更多」按钮；行未挂载或按钮不可见时返回 false。 */
        fun focusMore(): Boolean {
            if (moreBtn.visibility != View.VISIBLE || !moreBtn.isShown) return false
            return moreBtn.requestFocus()
        }

        fun detach() {
            attached = false
        }

        inner class CardVH(val card: MediaCardView) : RecyclerView.ViewHolder(card)

        private inner class CardRowAdapter : RecyclerView.Adapter<CardVH>() {
            private var items: List<MediaItem> = emptyList()
            private var key = ""
            private var isRanked = false
            private var isNew = false
            private var isQuark = false

            init {
                setHasStableIds(true)
            }

            fun setItems(b: ShortDramaBlock) {
                key = b.key
                isRanked = ranked[b.key] == true
                isNew = fresh[b.key] == true
                isQuark = blank[b.key] == true
                if (items == b.items && attached) return
                items = b.items
                notifyDataSetChanged()
            }

            override fun getItemId(position: Int): Long = items[position].id.hashCode().toLong()
            override fun getItemCount(): Int = items.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardVH = CardVH(MediaCardView(ctx, wide = false))

            override fun onBindViewHolder(holder: CardVH, position: Int) {
                val item = items[position]
                val h = history[item.id]
                val sub = h?.let { Rules.progressText(item, it) }
                    ?: item.tagline?.takeIf { it.isNotBlank() }
                    ?: listOfNotNull(
                        item.episodes?.let { "$it 集" },
                        item.genres.firstOrNull { it != ShortLineCategories.HOT && it != ShortLineCategories.NEW },
                    ).joinToString(" · ").ifEmpty { null }
                val pct = h?.let { Rules.progressPercent(it) }
                val badge = when {
                    h != null -> null
                    isRanked -> "${position + 1}"
                    isNew && position < 3 -> "新"
                    isQuark -> "已转存"
                    else -> null
                }
                holder.card.bind(
                    nav.app,
                    item,
                    subtitleOverride = sub,
                    progressPct = pct,
                    statusOverride = badge,
                    allowExternalImage = isQuark,
                )
                val play = View.OnClickListener { nav.openPlayer(item.id) }
                holder.card.setOnClickListener(play)
                holder.card.setOnLongClickListener { play.onClick(it); true }
            }
        }
    }

    private companion object {
        const val RANK_LIMIT = 20
        const val NEW_LIMIT = 24
    }
}
