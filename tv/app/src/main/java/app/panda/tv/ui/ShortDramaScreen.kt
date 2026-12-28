package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import app.panda.tv.model.MediaItem
import app.panda.tv.shortline.ShortDramaCatalog
import app.panda.tv.shortline.ShortDramaRoute
import app.panda.tv.shortline.ShortLineKey
import app.panda.tv.shortline.ShortLineRuntime
import app.panda.tv.shortline.ShortLineStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
    private val adapter = GridAdapter()
    private val lineBtn = Theme.pillButton(ctx, "线路 ›", padH = 14, padV = 7, sp = 13.5f).apply {
        setOnClickListener { openPanel() }
    }
    private val redChip = Theme.pillButton(ctx, "红果", padH = 14, padV = 7, sp = 13.5f, primary = true).apply {
        isFocusable = false
        isFocusableInTouchMode = false
    }
    private val allChip = Theme.pillButton(ctx, "全部", padH = 14, padV = 7, sp = 13.5f, quiet = true).apply {
        isFocusable = false
        isFocusableInTouchMode = false
    }

    private var loading = false
    private var loadJob: Job? = null
    private var probeJob: Job? = null
    private var probedAt = 0L
    private var destroyed = false
    private var panel: View? = null
    private val panelStatus = LinkedHashMap<ShortLineKey, TextView>()

    override val view: View get() = root

    init {
        barRow.addView(allChip)
        barRow.addView(redChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = Theme.dp(ctx, 8)
        })
        barRow.addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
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
        redChip.visibility = if (runtime.activeKey() != null) View.VISIBLE else View.GONE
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
                val key = runtime.activeKey() ?: runtime.preferredKey()
                val source = runtime.sourceFor(key)
                val list = if (source == null) emptyList() else withContext(Dispatchers.IO) {
                    runCatching { source.search(WALL_KEYWORD, 1) }.getOrNull().orEmpty()
                }
                if (destroyed) return@launch
                val mapped = list.map { ShortDramaRoute.toMediaItem(key, it) }
                mapped.forEach { ShortDramaCatalog.remember(it) }
                items.clear()
                items.addAll(mapped)
                adapter.notifyDataSetChanged()
                refreshHeader()
                if (items.isEmpty()) {
                    showEmpty()
                } else {
                    clearOverlay()
                    if (!grid.hasFocus() && !barRow.hasFocus()) grid.post { if (!destroyed && !root.hasFocus()) grid.requestFocus() }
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
        contentBox.addView(
            Theme.emptyOrErrorBox(ctx, "短剧线路暂时不可用，稍后会自动重试", "重试", onRetry = {
                probedAt = 0L
                probeAndLoad()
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
        card.addView(baseRow("内置短剧源", "已收录合规影视源里的短剧"))
        card.addView(baseRow("我的夸克转存", "PandaTV转存里的短剧"))
        card.addView(baseRow("网盘公开分享", "网盘分享命中的短剧"))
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

    private fun baseRow(name: String, desc: String): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = false
            setPadding(Theme.dp(ctx, 12), Theme.dp(ctx, 10), Theme.dp(ctx, 12), Theme.dp(ctx, 10))
            addView(Theme.label(ctx, name, sp = 15f, color = Theme.PAPER_70, bold = true))
            addView(Theme.label(ctx, desc, sp = 12.5f, color = Theme.PAPER_52).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = Theme.dp(ctx, 12) }
            })
            addView(Theme.label(ctx, "暂不可用", sp = 12.5f, color = Theme.PAPER_52))
        }
        return row
    }

    private fun lineRow(key: ShortLineKey, statusView: TextView): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = runtime.sourceAvailable(key)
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
                if (runtime.activeKey() == key && runtime.status(key) == ShortLineStatus.ACTIVE) {
                    closePanel()
                    return@setOnClickListener
                }
                runtime.selectPreferred(key)
                closePanel()
                probeAndLoad()
            }
            row.setOnLongClickListener {
                if (key.requiresConfig) nav.toast("网关与云端线路需要在手机端填写地址，暂未开放")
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
            holder.card.bind(nav.app, item)
            holder.card.setOnClickListener { nav.openPlayer(item.id) }
            holder.card.setOnLongClickListener {
                nav.openPlayer(item.id)
                true
            }
        }

        inner class VH(val card: MediaCardView) : RecyclerView.ViewHolder(card)
    }

    private companion object {
        const val COLUMNS = 6
        const val WALL_KEYWORD = "短剧"
        const val PROBE_TTL_MS = 30 * 60_000L
    }
}
