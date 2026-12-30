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
import app.panda.tv.shortline.ShortDramaMoreKey
import app.panda.tv.shortline.ShortLineCategories
import app.panda.tv.shortline.ShortLineKey
import app.panda.tv.shortline.ShortLineRuntime
import app.panda.tv.shortline.ShortLineStatus
import app.panda.tv.tvbox.QrCodeRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 首页「短剧」TAB（§4.12 / S14）。
 *
 * 内容区为分块横滑（继续观看 / 热播榜 / 最新上线 / 类型行），数据来自内置短剧源与本地播放历史；
 * 「线路 ›」面板展示内置短剧源（红果）各线路状态，确认键手选偏好线路并触发重探。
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
    private val homeRows = ShortDramaHomeRows(ctx, nav, scope, onOpenSearch = { nav.openShortDramaSearch() }, onOpenPanel = { openPanel() })

    private val lineBtn = Theme.pillButton(ctx, "线路", padH = 14, padV = 7, sp = 13.5f).apply {
        setOnClickListener { openPanel() }
    }
    private val searchBtn = Theme.pillButton(ctx, "搜索", padH = 14, padV = 7, sp = 13.5f).apply {
        setOnClickListener { nav.openShortDramaSearch() }
    }
    private val allChip = Theme.pillButton(ctx, "全部", padH = 14, padV = 7, sp = 13.5f, quiet = true).apply {
        setOnClickListener { homeRows.focusFirst() }
    }
    private val moreTypesBtn = Theme.pillButton(ctx, "更多", padH = 14, padV = 7, sp = 13.5f, quiet = true).apply {
        setOnClickListener {
            // 「更多类型」直接滚到首页首个扩展题材行（战神），避免顶部 chip 行溢出屏幕。
            homeRows.focusBlock("cat:" + ShortLineCategories.EXTRA.first())
        }
    }
    private val categoryChips = LinkedHashMap<String, LinearLayout>()

    private var probeJob: Job? = null
    private var probedAt = 0L
    private var destroyed = false
    private var panel: View? = null
    private val panelStatus = LinkedHashMap<ShortLineKey, TextView>()
    private var qrOverlay: View? = null

    override val view: View get() = root

    init {
        barRow.addView(allChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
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
        contentBox.addView(homeRows.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        page.addView(headerWrap)
        page.addView(contentBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(page, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        refreshHeader()
    }

    override fun restoreReturnFocus(): Boolean = homeRows.consumeReturnFocus()

    override fun onShown() {
        refreshHeader()
        homeRows.onShown()
        val now = System.currentTimeMillis()
        if (probedAt == 0L || now - probedAt > PROBE_TTL_MS || runtime.activeKey() == null) probeAndLoad() else loadWall()
    }

    override fun onHidden() {
        homeRows.onHidden()
    }

    override fun onDestroy() {
        destroyed = true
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

    /** 顶栏只留「全部」与首屏类型 chip（额外题材由「更多」滚到），「搜索 / 线路」固定在右侧。 */
    private fun refreshHeader() {
        styleChip(allChip, active = true)
        val extraSet = ShortLineCategories.EXTRA.toHashSet()
        for ((kw, chip) in categoryChips) {
            chip.visibility = if (kw !in extraSet) View.VISIBLE else View.GONE
            styleChip(chip, active = false)
        }
    }

    private fun styleChip(chip: LinearLayout, active: Boolean) {
        val tv = chip.getChildAt(0) as? TextView
        if (tv != null) tv.setTextColor(if (active) Theme.INK_950 else Theme.PAPER_70)
        chip.background = if (active) Theme.box(Theme.PAPER_100, Theme.PAPER_100, radiusDp = 999, ctx = ctx)
        else Theme.focusBox(ctx, normalBg = Color.TRANSPARENT, focusedBg = Theme.FILL_2, normalStroke = 0, radiusDp = 999)
    }

    private fun probeAndLoad() {
        if (probeJob?.isActive == true) return
        probeJob = scope.launch {
            withContext(Dispatchers.IO) { runCatching { runtime.probeChain(WALL_KEYWORD) } }
            if (destroyed) return@launch
            probedAt = System.currentTimeMillis()
            refreshPanelStatus()
            loadWall(forceBlocks = true)
        }
    }

    private fun loadWall(forceBlocks: Boolean = false) {
        homeRows.onShown()
        // 从二级页返回时沿用已加载分块并补齐未完成通道；首次 / 重试 / 重新探测才整体重拉。
        // 焦点恢复由 restoreContentFocus() 在返回后的布局帧里把焦点交回原行行尾「更多」。
        if (forceBlocks || homeRows.needsReload()) {
            homeRows.load()
        } else {
            homeRows.ensurePending()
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
        card.addView(sectionLabel("内置短剧源"))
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
        panel?.let { p -> p.post { (p as? ViewGroup)?.getChildAt(0)?.requestFocus() } }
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

    private companion object {
        const val WALL_KEYWORD = "短剧"
        const val PROBE_TTL_MS = 30 * 60_000L
    }
}
