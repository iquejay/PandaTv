package app.panda.tv.ui

import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.recyclerview.widget.RecyclerView
import app.panda.tv.model.HistoryEntry
import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import app.panda.tv.model.Rules
import app.panda.tv.shortline.ShortDramaArtwork
import app.panda.tv.shortline.ShortDramaBlockLoader
import app.panda.tv.shortline.ShortDramaCatalog
import app.panda.tv.shortline.ShortDramaMoreKey
import app.panda.tv.shortline.ShortDramaRoute
import app.panda.tv.shortline.ShortLineRuntime
import app.panda.tv.tvbox.QuarkSaveLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 「更多」二级平铺页（设计稿 05）：热播榜 / 最新上线 / 猜你想看 / 类型 / 我的夸克转存 / 继续观看。 */
class ShortDramaMoreScreen(
    ctx: Context,
    nav: Navigator,
    val moreKey: ShortDramaMoreKey,
    saved: Bundle? = null,
) : Screen(ctx, nav) {
    override val activeTab: String = "shortdrama"

    private val m = Theme.metrics(ctx)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val root = FrameLayout(ctx).apply { setBackgroundColor(Theme.INK_950) }
    private val page = Theme.headerFirstColumn(ctx)
    private val headerWrap = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Theme.INK_950)
        setPadding(m.pageH, Theme.dp(ctx, 12), m.pageH, Theme.dp(ctx, 10))
    }
    private val contentBox = FrameLayout(ctx)
    private val backBtn = Theme.pillButton(ctx, "返回 · ${moreKey.title}", padH = 12, padV = 7, sp = 14f, quiet = true).apply {
        setOnClickListener { nav.back() }
    }
    private val searchBtn = Theme.pillButton(ctx, "搜索", padH = 14, padV = 7, sp = 13.5f, quiet = true).apply {
        setOnClickListener { nav.openShortDramaSearch() }
    }
    private val hint = Theme.label(ctx, "正在加载更多…", sp = 12.5f, color = Theme.PAPER_70).apply {
        background = Theme.box(Theme.INK_900, Theme.LINE_2, radiusDp = 999, ctx = ctx)
        setPadding(Theme.dp(ctx, 16), Theme.dp(ctx, 6), Theme.dp(ctx, 16), Theme.dp(ctx, 6))
        visibility = View.GONE
    }
    private val hideHint = Runnable { hint.visibility = View.GONE }
    private val grid = Theme.verticalGrid(ctx, contentBox).apply {
        setHorizontalSpacing(m.gridGapH)
        setVerticalSpacing(m.gridGapV)
        setPadding(m.pageH, Theme.dp(ctx, 12), m.pageH, Theme.dp(ctx, 10))
        Theme.bindGridHeaderNavigation(
            this,
            columns = COLUMNS,
            onReachEnd = { _, isNewPress -> if (isNewPress) loadMore() },
            onExitLeft = { nav.back() },
            header = { backBtn },
        )
    }

    private val runtime: ShortLineRuntime get() = nav.app.tvBox.shortLine()
    private val loader get() = ShortDramaBlockLoader(runtime)
    private val items = ArrayList<MediaItem>()
    private val history = HashMap<String, HistoryEntry>()
    private val adapter = GridAdapter()
    private var cursor = saved?.getString("cursor").orEmpty()
    private var destroyed = false
    private var loading = false
    private var loadingMore = false
    private var job: Job? = null
    private var local = false

    override val view: View get() = root

    init {
        headerWrap.addView(backBtn)
        if (moreKey == ShortDramaMoreKey.RANK) {
            headerWrap.addView(Theme.label(ctx, "TOP 20", sp = 12.5f, color = Theme.PAPER_52).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = Theme.dp(ctx, 8)
                }
            })
        }
        headerWrap.addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        headerWrap.addView(searchBtn)
        grid.adapter = adapter
        contentBox.addView(grid, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        page.addView(headerWrap)
        page.addView(contentBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(page, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(hint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = Theme.dp(ctx, 18)
        })
        grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || loading || loadingMore || local || adapter.itemCount == 0) return
                val last = (0 until grid.childCount).map { grid.getChildAdapterPosition(grid.getChildAt(it)) }.maxOrNull() ?: -1
                if (last >= adapter.itemCount - COLUMNS * 2) loadMore()
            }
        })
        load()
        grid.post { if (!destroyed) backBtn.requestFocus() }
    }

    override fun saveRoute() = super.saveRoute().apply {
        putString("page", "shortdramaMore")
        putString("moreKey", moreKey.encode())
        putString("cursor", cursor)
    }

    override fun onHidden() {
        job?.cancel()
        loading = false
        loadingMore = false
        hint.visibility = View.GONE
    }

    override fun onDestroy() {
        destroyed = true
        scope.cancel()
    }

    private fun load() {
        if (loading) return
        loading = true
        job?.cancel()
        job = scope.launch {
            try {
                when (moreKey) {
                    ShortDramaMoreKey.MY_QUARK -> {
                        local = true
                        cursor = ""
                        items.clear()
                        items.addAll(quarkItems())
                        val base = items.toList()
                        scope.launch { enrichQuarkPosters(base) }
                    }
                    ShortDramaMoreKey.CONTINUE -> {
                        local = true
                        cursor = ""
                        items.clear()
                        items.addAll(continueItems())
                    }
                    else -> {
                        val page = withContext(Dispatchers.IO) { runCatching { loader.page(moreKey) }.getOrNull() }
                        if (destroyed) return@launch
                        items.clear()
                        if (page != null) {
                            items.addAll(page.items)
                            cursor = page.cursor
                        } else cursor = ""
                    }
                }
                adapter.notifyDataSetChanged()
                if (items.isEmpty()) showEmpty() else clearOverlay()
                if (items.isNotEmpty() && !grid.hasFocus() && !headerWrap.hasFocus()) {
                    grid.post { if (!destroyed && !root.hasFocus()) grid.requestFocus() }
                }
            } finally {
                loading = false
            }
        }
    }

    private fun loadMore() {
        if (destroyed || loading || loadingMore || local || cursor.isEmpty()) return
        loadingMore = true
        showHint("正在加载更多…")
        val c = cursor
        job = scope.launch {
            var added = false
            try {
                val page = withContext(Dispatchers.IO) { runCatching { loader.page(moreKey, c) }.getOrNull() }
                if (destroyed) return@launch
                if (page == null || page.items.isEmpty()) {
                    cursor = ""
                    showHint("没有更多了")
                    return@launch
                }
                val existing = items.map { it.id }.toHashSet()
                val fresh = page.items.filter { it.id !in existing }
                items.addAll(fresh)
                cursor = page.cursor
                added = fresh.isNotEmpty()
                if (added) adapter.notifyDataSetChanged()
                if (cursor.isEmpty()) showHint("没有更多了")
            } finally {
                loadingMore = false
                hint.removeCallbacks(hideHint)
                hint.postDelayed(hideHint, if (added) 200L else 1200L)
            }
        }
    }

    private fun showHint(text: String) {
        hint.removeCallbacks(hideHint)
        hint.text = text
        hint.visibility = View.VISIBLE
    }

    /** 转存条目只有标题，后台按剧名补海报后局部刷新，不阻塞页面出现。 */
    private suspend fun enrichQuarkPosters(base: List<MediaItem>) {
        if (base.isEmpty() || base.all { !it.poster.isNullOrBlank() }) return
        val filled = ShortDramaArtwork.fill(nav.app, runtime, base)
        if (destroyed || moreKey != ShortDramaMoreKey.MY_QUARK) return
        val byId = filled.associateBy { it.id }
        var changed = false
        items.replaceAll { old -> byId[old.id]?.also { if (it.poster != old.poster) changed = true } ?: old }
        if (changed) adapter.notifyDataSetChanged()
    }

    private fun quarkItems(): List<MediaItem> = nav.app.tvBox.transferRecords()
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

    private fun continueItems(): List<MediaItem> {
        val entries = Rules.continuing(nav.app.userStore.get().history).filter { ShortDramaRoute.isShortDrama(it.id) }
        return entries.mapNotNull { h ->
            nav.app.douban.localItem(h.id)?.let { item ->
                history[item.id] = h
                item
            }
        }
    }

    private fun showEmpty() {
        clearOverlay()
        contentBox.addView(
            Theme.emptyOrErrorBox(ctx, "暂时没有${moreKey.title}内容", "返回", focusRetry = true) { nav.back() },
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

    private inner class GridAdapter : RecyclerView.Adapter<GridAdapter.VH>() {
        init { setHasStableIds(true) }
        override fun getItemId(position: Int): Long = items[position].id.hashCode().toLong()
        override fun getItemCount(): Int = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH = VH(MediaCardView(ctx, wide = false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val h = history[item.id]
            val sub = h?.let { Rules.progressText(item, it) }
                ?: listOfNotNull(item.episodes?.let { "$it 集" }, item.genres.firstOrNull()).joinToString(" · ").ifEmpty { null }
            val pct = h?.let { Rules.progressPercent(it) }
            val badge = when {
                h != null -> null
                moreKey == ShortDramaMoreKey.RANK -> "${position + 1}"
                moreKey == ShortDramaMoreKey.NEW && position < 3 -> "新"
                moreKey == ShortDramaMoreKey.MY_QUARK -> "已转存"
                else -> null
            }
            val external = moreKey == ShortDramaMoreKey.MY_QUARK
            holder.card.bind(nav.app, item, subtitleOverride = sub, progressPct = pct, statusOverride = badge, allowExternalImage = external)
            val play = View.OnClickListener { nav.openPlayer(item.id) }
            holder.card.setOnClickListener(play)
            holder.card.setOnLongClickListener { play.onClick(it); true }
        }

        inner class VH(val card: MediaCardView) : RecyclerView.ViewHolder(card)
    }

    private companion object {
        const val COLUMNS = 6
    }
}
