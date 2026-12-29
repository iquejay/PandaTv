package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import app.panda.tv.model.Copy
import app.panda.tv.model.HistoryEntry
import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import app.panda.tv.model.StateAction
import app.panda.tv.tvbox.CloudDriveProvider
import app.panda.tv.shortline.ShortDramaCatalog
import app.panda.tv.tvbox.QrCodeRenderer
import app.panda.tv.tvbox.QuarkDirEntry
import app.panda.tv.tvbox.QuarkNameNormalizer
import app.panda.tv.tvbox.QuarkSaveLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「我的夸克」屏（S2 §4.2 C / §4.11.2）：只做文件浏览与转存管理，不构造 Playback。
 *
 * - 左栏：最近观看（固定）/ 已转存记录（固定）/ 我的网盘目录树（懒加载，点目录展开 / 进入）。
 * - 右栏：最近观看＝已看过的网盘视频海报墙；已转存记录＝转存管理列表（菜单键删除记录并删网盘顶层）；
 *   目录＝面包屑 + 子项列表（目录进入下一级，视频直接按 fid 播放 → 注册 ql: 本地条目 → 统一 openPlayer）。
 */
internal class MyQuarkScreen(ctx: Context, nav: Navigator) : Screen(ctx, nav) {
    override val showTopBar = false
    override val chromeFocusKey = "myquark"
    private val m = Theme.metrics(ctx)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val tvBox get() = nav.app.tvBox

    private val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Theme.INK_950) }
    override val view: View get() = root

    private val back = Theme.pillButton(ctx, Copy.Action.BACK, icon = TvIcon.BACK, padH = 13, padV = 7).apply {
        setOnClickListener { nav.back() }
    }
    private val addShareBtn = Theme.pillButton(ctx, "＋ 添加分享", padH = 13, padV = 7, sp = 13.5f).apply {
        setOnClickListener { openAddShare() }
    }
    private val loginBadge = Theme.pillButton(ctx, "", padH = 12, padV = 6, sp = 12.5f, quiet = true).apply {
        setOnClickListener { nav.openCloudDrives() }
    }
    private var shareOverlay: View? = null
    private var overlayJob: Job? = null
    private val leftCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(Theme.dp(ctx, 8), Theme.dp(ctx, 8), Theme.dp(ctx, 8), Theme.dp(ctx, 20)) }
    private val leftScroll: ScrollView = Theme.focusScrollView(ctx).apply {
        isFocusable = false
        isVerticalScrollBarEnabled = false
        descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        Theme.configureScrollView(ctx, this)
        addView(leftCol, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    private val contentBox = FrameLayout(ctx).apply { clipChildren = true; clipToPadding = true }

    private sealed class ViewKind {
        object Recent : ViewKind()
        object Transfers : ViewKind()
        data class Dir(val fid: String, val path: List<Pair<String, String>>) : ViewKind()
    }

    private var kind: ViewKind = ViewKind.Recent
    private val expanded = LinkedHashSet<String>()
    private val dirCache = HashMap<String, List<QuarkDirEntry>>()
    private var treeNodes: List<Pair<String, String>> = emptyList() // fid to name, flattened visible tree

    private var loadJob: Job? = null
    /** 最近观看按「清洗片名 + 年份」聚合，同片多版本 / 多集合成一张卡。 */
    private data class RecentGroup(val key: String, val title: String, val entries: List<Pair<MediaItem, HistoryEntry>>)
    private val recentGroups = ArrayList<RecentGroup>()
    private var recentGrid: androidx.leanback.widget.VerticalGridView? = null
    private var recentAdapter: RecentAdapter? = null
    private var recentOverlay: FrameLayout? = null
    private var recentOverlayCard: LinearLayout? = null
    private var recentFocusTarget: View? = null
    private var currentKindButton: View? = null
    /** 左栏重绘后要恢复焦点的行键；保证「左栏切换右栏」时焦点不跳走。 */
    private var focusLeftKey: String? = null
    /** 仅从右栏内部动作（空态按钮、重试等）切视图时才把焦点交给右栏内容。 */
    private var focusContentOnRender = false
    private var destroyed = false
    // 批量选择（S3 §4.11.6）：「已转存记录」与「目录内容区」都可按菜单键进入多选；selected 存 fid（转存记录为 topFid，目录区为条目 fid）。
    private var selecting = false
    private val selected = LinkedHashSet<String>()
    private var moveOverlay: FrameLayout? = null
    private var moveJob: Job? = null
    private var moveCurFid: String? = null
    private val movePath = ArrayList<Pair<String, String>>()
    private var moveFids: List<String> = emptyList()
    // S4 目录页排序悬浮层（§4.11.3）：名称升序（默认，目录在前）/ 名称降序 / 更新时间。
    private enum class DirSort(val label: String) { NAME_ASC("名称升序"), NAME_DESC("名称降序"), UPDATED("更新时间") }
    private var dirSort: DirSort = DirSort.NAME_ASC
    private var sortOverlay: FrameLayout? = null
    private var sortFocusTarget: View? = null

    init {
        val header = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(m.pageH, m.safeV, m.pageH, Theme.dp(ctx, 12))
        }
        header.addView(back)
        header.addView(Theme.label(ctx, "我的夸克", sp = 22f, color = Theme.PAPER_100, bold = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = Theme.dp(ctx, 16)
        })
        header.addView(addShareBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = Theme.dp(ctx, 10)
        })
        header.addView(loginBadge)
        root.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val bodyRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        // §4.7：1920×1080 下左栏 380px（190dp × unit 2），右栏留给海报墙。
        bodyRow.addView(leftScroll, LinearLayout.LayoutParams(Theme.dp(ctx, 190), LinearLayout.LayoutParams.MATCH_PARENT))
        bodyRow.addView(View(ctx).apply { setBackgroundColor(Theme.LINE_2) }, LinearLayout.LayoutParams(1, LinearLayout.LayoutParams.MATCH_PARENT))
        bodyRow.addView(contentBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        root.addView(bodyRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        refreshLoginBadge()
        rebuildTree()
        renderLeft()
        showKind(ViewKind.Recent)
    }

    override fun onShown() {
        refreshLoginBadge()
        if (kind is ViewKind.Dir && (kind as ViewKind.Dir).fid == "0") dirCache.clear()
    }

    override fun saveRoute() = super.saveRoute().apply { putString("page", "myquark") }

    override fun onDestroy() {
        destroyed = true
        loadJob?.cancel()
        overlayJob?.cancel()
        moveJob?.cancel()
        scope.cancel()
    }

    override fun onBackPressed(): Boolean {
        if (sortOverlay != null) {
            closeSortOverlay()
            return true
        }
        if (recentOverlay != null) {
            closeRecentOverlay()
            return true
        }
        if (moveOverlay != null) {
            moveJob?.cancel()
            closeMoveOverlay()
            return true
        }
        if (shareOverlay != null) {
            overlayJob?.cancel()
            closeShareOverlay()
            return true
        }
        if (selecting) {
            exitSelection()
            showKind(kind)
            return true
        }
        return super.onBackPressed()
    }

    // ---------------------------------------------------------------- 添加分享（扫码一次性配对）
    private fun openAddShare() {
        if (shareOverlay != null || destroyed) return
        val pairing = runCatching { tvBox.startPairing(kind = "share") }.getOrNull()
        if (pairing == null) {
            nav.toast("无法启动扫码服务，请确认电视已连接局域网")
            return
        }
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
        card.addView(Theme.label(ctx, "添加网盘分享", sp = 17f, color = Theme.PAPER_100, bold = true))
        card.addView(Theme.label(ctx, "手机扫码提交夸克分享链接，电视自动转存到「PandaTV转存」", sp = 12.5f, color = Theme.PAPER_70, maxLines = 2).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = Theme.dp(ctx, 6) }
        })
        val qr = ImageView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(Theme.dp(ctx, 220), Theme.dp(ctx, 220)).apply { topMargin = Theme.dp(ctx, 14) }
            setBackgroundColor(Color.WHITE)
            setPadding(Theme.dp(ctx, 8), Theme.dp(ctx, 8), Theme.dp(ctx, 8), Theme.dp(ctx, 8))
        }
        card.addView(qr, LinearLayout.LayoutParams(Theme.dp(ctx, 220), Theme.dp(ctx, 220)).apply { topMargin = Theme.dp(ctx, 14) })
        card.addView(Theme.label(ctx, pairing.url, sp = 10.5f, color = Theme.PAPER_52, maxLines = 2))
        card.addView(Theme.label(ctx, "等待手机提交…（按返回键取消）", sp = 12f, color = Theme.BAMBOO_400).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = Theme.dp(ctx, 8) }
        })
        overlay.addView(card, FrameLayout.LayoutParams(Theme.dp(ctx, 520), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        (root.parent as? ViewGroup)?.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        shareOverlay = overlay
        overlayJob?.cancel()
        overlayJob = scope.launch {
            withContext(Dispatchers.Default) { QrCodeRenderer.render(pairing.url, 420) }?.let { bmp ->
                if (!destroyed && shareOverlay === overlay) qr.setImageBitmap(bmp)
            }
        }
        overlayJob = scope.launch {
            val deadline = System.currentTimeMillis() + pairing.lifetimeMs
            while (!destroyed && shareOverlay === overlay && System.currentTimeMillis() < deadline) {
                delay(800)
                val pending = tvBox.consumePendingShare() ?: continue
                runCatching { tvBox.closePairing(pairing) }
                closeShareOverlay()
                submitPendingShare(pending)
                return@launch
            }
            if (shareOverlay === overlay) {
                runCatching { tvBox.closePairing(pairing) }
                closeShareOverlay()
                nav.toast("二维码已过期，请重新打开")
            }
        }
    }
    private fun closeShareOverlay() {
        val overlay = shareOverlay ?: return
        shareOverlay = null
        (overlay.parent as? ViewGroup)?.removeView(overlay)
        addShareBtn.requestFocus()
    }
    private fun submitPendingShare(pending: app.panda.tv.tvbox.TvBoxManager.PendingShare) {
        nav.toast("正在转存「${pending.title.take(16)}」…")
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { tvBox.transferShare(pending.shareId, pending.pwd, pending.title) } }
            if (destroyed) return@launch
            val transfer = result.getOrNull()
            if (transfer == null) {
                nav.toast("转存失败：${result.exceptionOrNull()?.message?.take(40) ?: "请稍后再试"}")
                return@launch
            }
            runCatching { nav.app.douban.putLocalItem(transfer.item) }
            ShortDramaCatalog.remember(transfer.item)
            nav.toast("已转存并加入记录")
            showKind(ViewKind.Transfers)
        }
    }

    // ---------------------------------------------------------------- 单条重命名
    private fun promptRename(record: app.panda.tv.tvbox.QuarkTransferStore.Record) {
        if (shareOverlay != null) return
        val overlay = FrameLayout(ctx).apply { setBackgroundColor(Theme.SCRIM); isClickable = true }
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.box(Theme.INK_900, Theme.LINE_2, radiusDp = 18, ctx = ctx)
            setPadding(Theme.dp(ctx, 26), Theme.dp(ctx, 20), Theme.dp(ctx, 26), Theme.dp(ctx, 20))
        }
        card.addView(Theme.label(ctx, "重命名网盘文件", sp = 16f, color = Theme.PAPER_100, bold = true))
        val edit = EditText(ctx).apply {
            setText(record.savedName)
            setSelection(text.length)
            setTextColor(Theme.PAPER_100)
            setHintTextColor(Theme.PAPER_52)
            setBackgroundColor(Color.TRANSPARENT)
            textSize = 16f
            isSingleLine = true
        }
        card.addView(edit, LinearLayout.LayoutParams(Theme.dp(ctx, 420), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = Theme.dp(ctx, 12) })
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END; setPadding(0, Theme.dp(ctx, 12), 0, 0) }
        val cancel = Theme.pillButton(ctx, "取消", quiet = true, padH = 14, padV = 7, sp = 14f).apply { setOnClickListener { (overlay.parent as? ViewGroup)?.removeView(overlay); addShareBtn.requestFocus() } }
        val ok = Theme.pillButton(ctx, "确定", primary = true, padH = 16, padV = 7, sp = 14f).apply {
            setOnClickListener {
                val name = edit.text.toString().trim()
                if (name.isEmpty() || name == record.savedName) {
                    (overlay.parent as? ViewGroup)?.removeView(overlay); addShareBtn.requestFocus(); return@setOnClickListener
                }
                (overlay.parent as? ViewGroup)?.removeView(overlay)
                scope.launch {
                    val changed = withContext(Dispatchers.IO) { tvBox.quarkRename(record.topFid, name) }
                    if (destroyed) return@launch
                    if (changed) {
                        tvBox.renameTransferRecord(record.itemId, name)
                        nav.toast("已重命名")
                        showKind(ViewKind.Transfers)
                    } else nav.toast("重命名失败，请稍后再试")
                }
            }
        }
        row.addView(cancel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = Theme.dp(ctx, 8) })
        row.addView(ok)
        card.addView(row)
        overlay.addView(card, FrameLayout.LayoutParams(Theme.dp(ctx, 500), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        (root.parent as? ViewGroup)?.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        shareOverlay = overlay
        edit.post { edit.requestFocus() }
    }

    private fun refreshLoginBadge() {
        val logged = tvBox.cloudStore.get(CloudDriveProvider.QUARK) != null
        val tv = loginBadge.getChildAt(1) as? TextView ?: loginBadge.getChildAt(0) as? TextView ?: return
        tv.text = if (logged) "● 夸克已登录" else "○ 夸克未登录 · 去扫码"
        tv.setTextColor(if (logged) Theme.BAMBOO_300 else Theme.AMBER_400)
    }

    // ---------------------------------------------------------------- 左栏

    private fun leftRow(text: String, depth: Int, selected: Boolean, trailing: String? = null, onClick: () -> Unit): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setPadding(Theme.dp(ctx, 20) + Theme.dp(ctx, depth * 16), Theme.dp(ctx, 10), Theme.dp(ctx, 12), Theme.dp(ctx, 10))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = Theme.dp(ctx, 4)
            }
            background = if (selected) Theme.box(Theme.INK_800, Theme.BAMBOO_LINE, radiusDp = 10, ctx = ctx)
            else Theme.focusBox(ctx, normalBg = Color.TRANSPARENT, focusedBg = Theme.INK_850, normalStroke = 0, radiusDp = 10)
            addView(Theme.label(ctx, text, sp = 14.5f, color = if (selected) Theme.BAMBOO_300 else Theme.PAPER_100, bold = selected, maxLines = 1),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (trailing != null) addView(Theme.label(ctx, trailing, sp = 12f, color = Theme.PAPER_52))
            setOnClickListener { onClick() }
            // 触摸点选一次即切换右栏（不依赖第二次点击或确认键），同时保留 ACTION_DOWN 的焦点。
            setOnTouchListener { v, ev ->
                if (ev.action == android.view.MotionEvent.ACTION_UP) {
                    v.performClick()
                    true
                } else false
            }
        }
        return row
    }

    private fun kindKey(kind: ViewKind): String = when (kind) {
        ViewKind.Recent -> "recent"
        ViewKind.Transfers -> "transfers"
        is ViewKind.Dir -> "dir:${kind.fid}"
    }

    private fun focusLeftRow(key: String?) {
        focusLeftKey = key
        val target = leftCol.findViewWithTag<View>(key) ?: return
        target.post { if (!destroyed && target.isShown) target.requestFocus() }
    }

    private fun renderLeft() {
        val rows = ArrayList<Pair<String, View>>()
        leftCol.removeAllViews()
        val records = tvBox.transferRecords()
        fun add(key: String, text: String, depth: Int, selected: Boolean, trailing: String? = null, onKey: (Int) -> Boolean = { false }, onClick: () -> Unit) {
            val row = leftRow(text, depth, selected, trailing, onClick).apply {
                tag = key
                setOnKeyListener { _, code, event ->
                    if (event.action == KeyEvent.ACTION_DOWN && (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                        onKey(code)
                    } else false
                }
            }
            rows.add(key to row)
            leftCol.addView(row)
        }
        add("recent", "最近观看", 0, kind is ViewKind.Recent) { showKind(ViewKind.Recent) }
        add("transfers", "已转存记录", 0, kind is ViewKind.Transfers, trailing = records.size.toString().takeIf { it != "0" }) {
            showKind(ViewKind.Transfers)
        }
        leftCol.addView(Theme.label(ctx, "我的网盘", sp = 12.5f, color = Theme.PAPER_52, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(Theme.dp(ctx, 20), Theme.dp(ctx, 14), 0, Theme.dp(ctx, 6))
            }
        })
        for ((fid, name) in treeNodes) {
            val depth = if (fid == "0") 0 else 1 + (expandedDepth(fid))
            val isOpen = fid == "0" || fid in expanded
            val current = (kind as? ViewKind.Dir)?.fid == fid
            val arrow = if (fid == "0") "▾ " else if (isOpen) "▾ " else "▸ "
            val childFids = dirCache[fid].orEmpty().filter { it.dir }.map { it.fid }
            add("dir:$fid", "$arrow$name", depth, current, onKey = { code ->
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    if (!isOpen) {
                        expandDir(fid, focusFirstChild = true)
                    } else {
                        childFids.firstOrNull()?.let { focusLeftRow("dir:$it") }
                    }
                    true
                } else {
                    if (isOpen && fid != "0") {
                        expanded.remove(fid)
                        rebuildTree()
                        renderLeft()
                        focusLeftRow("dir:$fid")
                    } else if (fid != "0") {
                        parentOf(fid)?.let { focusLeftRow("dir:$it") }
                    }
                    true
                }
            }) {
                // OK 一步选中并刷新右侧内容区；未展开的目录同时展开，焦点留在左栏当前行。
                focusLeftKey = "dir:$fid"
                selectDir(fid, name)
            }
        }
        val selectedKey = focusLeftKey ?: kindKey(kind)
        currentKindButton = rows.firstOrNull { it.first == kindKey(kind) }?.second
        // 重绘后焦点回到原左栏行；若该行不存在（例如节点被折叠），退回到当前选中视图行。
        val restoreKey = selectedKey.takeIf { rows.any { r -> r.first == it } } ?: kindKey(kind)
        val restoreTarget = leftCol.findViewWithTag<View>(restoreKey)
        restoreTarget?.post { if (!destroyed && restoreTarget.isShown) restoreTarget.requestFocus() }
    }

    private fun expandedDepth(fid: String): Int {
        // 计算 fid 在 treeNodes 中的树深度：通过父链反推（treeNodes 按先序，父 fid 在缓存中）
        var d = 0
        var cur = fid
        while (true) {
            val parent = parentOf(cur) ?: break
            d++
            cur = parent
            if (d > 64) break
        }
        return d
    }

    private val parentOfCache = HashMap<String, String>()
    private fun parentOf(fid: String): String? = parentOfCache[fid]

    /** 按 expanded 展开集合重建可见树（先序遍历）。 */
    private fun rebuildTree() {
        val out = ArrayList<Pair<String, String>>()
        fun walk(fid: String, name: String, depth: Int) {
            if (depth > 24) return
            out.add(fid to name)
            if (fid == "0" || fid in expanded) {
                for (child in dirCache[fid].orEmpty()) {
                    if (!child.dir) continue
                    parentOfCache[child.fid] = fid
                    walk(child.fid, child.name, depth + 1)
                }
            }
        }
        walk("0", "全部文件", 0)
        treeNodes = out
    }

    private fun expandDir(fid: String, focusFirstChild: Boolean = false) {
        if (fid in expanded) {
            if (focusFirstChild) dirCache[fid].orEmpty().filter { it.dir }.firstOrNull()?.let { focusLeftRow("dir:${it.fid}") }
            return
        }
        expanded.add(fid)
        focusLeftKey = "dir:$fid"
        if (dirCache.containsKey(fid)) {
            rebuildTree()
            renderLeft()
            if (focusFirstChild) dirCache[fid].orEmpty().filter { it.dir }.firstOrNull()?.let { focusLeftRow("dir:${it.fid}") }
            return
        }
        scope.launch {
            val list = withContext(Dispatchers.IO) { tvBox.quarkList(fid) }
            if (destroyed) return@launch
            if (list == null) {
                expanded.remove(fid)
                nav.toast("目录读取失败，稍后再试")
                renderLeft()
                return@launch
            }
            dirCache[fid] = list
            rebuildTree()
            renderLeft()
            if (focusFirstChild) list.filter { it.dir }.firstOrNull()?.let { focusLeftRow("dir:${it.fid}") }
        }
    }

    private fun selectDir(fid: String, name: String, toContent: Boolean = false) {
        focusLeftKey = "dir:$fid"
        if (fid != "0" && fid !in expanded) {
            expanded.add(fid)
            scope.launch {
                if (!dirCache.containsKey(fid)) {
                    val list = withContext(Dispatchers.IO) { tvBox.quarkList(fid) }
                    if (list != null) dirCache[fid] = list
                }
                if (destroyed) return@launch
                rebuildTree()
                renderLeft()
            }
        }
        val path = buildPath(fid, name)
        showKind(ViewKind.Dir(fid, path), toContent = toContent)
    }

    private fun buildPath(fid: String, name: String): List<Pair<String, String>> {
        val chain = ArrayList<Pair<String, String>>()
        var cur: String? = fid
        var guard = 0
        while (cur != null && guard++ < 64) {
            val n = treeNodes.firstOrNull { it.first == cur }?.second ?: "全部文件"
            chain.add(cur to n)
            cur = if (cur == "0") null else parentOf(cur)
        }
        return chain.reversed()
    }

    // ---------------------------------------------------------------- 右栏

    private fun showKind(next: ViewKind, toContent: Boolean = false) {
        if (kind !== next) exitSelection()
        kind = next
        focusLeftKey = kindKey(next)
        focusContentOnRender = toContent
        renderLeft()
        loadJob?.cancel()
        contentBox.removeAllViews()
        when (next) {
            is ViewKind.Recent -> renderRecent()
            is ViewKind.Transfers -> renderTransfers()
            is ViewKind.Dir -> renderDir(next)
        }
        focusContentOnRender = false
    }

    private fun focusFirstContent(view: View?) {
        if (!focusContentOnRender) return
        view?.post { if (!destroyed && view.isShown) view.requestFocus() }
    }

    private fun renderRecent() {
        val history = nav.app.userStore.get().history.filter { it.id.startsWith("ql:") }
        val grouped = LinkedHashMap<String, MutableList<Pair<MediaItem, HistoryEntry>>>()
        for (h in history) {
            val item = nav.app.douban.localItem(h.id) ?: continue
            val clean = QuarkNameNormalizer.cleanTitle(item.title).ifBlank { item.title }
            val key = "$clean|${item.year ?: ""}"
            grouped.getOrPut(key) { ArrayList() }.add(item to h)
        }
        recentGroups.clear()
        for ((key, list) in grouped) {
            val sorted = list.sortedByDescending { it.second.at }
            recentGroups.add(RecentGroup(key, sorted.first().first.title, sorted))
        }
        recentGroups.sortByDescending { it.entries.first().second.at }
        if (recentGroups.isEmpty()) {
            contentBox.addView(emptyBox("还没有看过网盘视频", "从「已转存记录」或目录里选一个视频播放后，会出现在这里", "去已转存记录") {
                showKind(ViewKind.Transfers, toContent = true)
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            return
        }
        val cols = 5
        val grid = Theme.verticalGrid(ctx, contentBox).apply {
            setHorizontalSpacing(m.gridGapH)
            setVerticalSpacing(m.gridGapV)
            setPadding(m.pageH, Theme.dp(ctx, 8), m.pageH, Theme.dp(ctx, 10))
            Theme.bindGridHeaderNavigation(this, cols, onManualScroll = {}, onExitLeft = {
                currentKindButton?.let { btn -> if (btn.isAttachedToWindow) btn.requestFocus() }
            }) { currentKindButton }
            adapter = RecentAdapter().also { recentAdapter = it }
        }
        recentGrid = grid
        contentBox.addView(grid, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val videoCount = recentGroups.sumOf { it.entries.size }
        contentBox.addView(Theme.label(ctx, "共 ${recentGroups.size} 部 · $videoCount 个视频 · 仅展示网盘视频 · 按最近播放倒序", sp = 12.5f, color = Theme.PAPER_52).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                setMargins(0, Theme.dp(ctx, 10), m.pageH, 0)
            }
        })
        focusFirstContent(grid)
    }

    private fun recentBadge(group: RecentGroup, pct: Int?): String? {
        val parts = ArrayList<String>()
        if (group.entries.size > 1) parts.add("${group.entries.size} 个版本")
        if (pct != null) parts.add(if (pct >= 95) "已看完" else "$pct%")
        return parts.joinToString(" · ").takeIf { it.isNotEmpty() }
    }

    private fun closeRecentOverlay() {
        val overlay = recentOverlay ?: return
        recentOverlay = null
        recentOverlayCard = null
        root.removeView(overlay)
        val target = recentFocusTarget
        recentFocusTarget = null
        target?.post { if (!destroyed && target.isShown) target.requestFocus() }
    }

    /** 轻量浮层叠加在海报墙之上，不位移、不换页；默认焦点落首个安全项。 */
    private fun showRecentMenu(group: RecentGroup, anchor: View) {
        closeRecentOverlay()
        recentFocusTarget = anchor
        val overlay = FrameLayout(ctx).apply {
            setBackgroundColor(0xB3000000.toInt())
            isFocusable = true
            setOnClickListener { closeRecentOverlay() }
        }
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Theme.dp(ctx, 20), Theme.dp(ctx, 16), Theme.dp(ctx, 20), Theme.dp(ctx, 18))
            background = Theme.box(Theme.INK_900, Theme.LINE_2, radiusDp = 16, ctx = ctx)
            layoutParams = FrameLayout.LayoutParams(minOf(Theme.dp(ctx, 640), m.innerW), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        card.addView(Theme.label(ctx, group.title, sp = 17f, color = Theme.PAPER_100, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = Theme.dp(ctx, 12) }
        })
        val actions = ArrayList<Pair<String, () -> Unit>>()
        if (group.entries.size > 1) actions.add("切换版本 / 集数（${group.entries.size}）›" to { showRecentVersions(group) })
        actions.add("查看详情" to { showRecentDetail(group) })
        actions.add("从最近观看移除" to {
            nav.confirm("从最近观看移除「${group.title.take(18)}」？文件仍在网盘", "移除", destructive = true) {
                group.entries.forEach { nav.app.userStore.dispatch(StateAction.RemoveHistory(it.first.id)) }
                closeRecentOverlay()
                nav.toast("已移除，文件仍在网盘")
                showKind(ViewKind.Recent)
            }
        })
        val first = addRecentOverlayRows(card, actions, destructiveLast = true)
        overlay.addView(card)
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        recentOverlay = overlay
        recentOverlayCard = card
        first?.post { if (!destroyed) first?.requestFocus() }
    }

    private fun addRecentOverlayRows(card: LinearLayout, actions: List<Pair<String, () -> Unit>>, destructiveLast: Boolean = false): View? {
        var first: View? = null
        for ((idx, action) in actions.withIndex()) {
            val last = idx == actions.size - 1
            val btn = Theme.pillButton(ctx, action.first, primary = idx == 0, quiet = idx > 0, danger = destructiveLast && last, padH = 16, padV = 9, sp = 14f).apply {
                setOnClickListener { action.second() }
                setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_MENU) {
                        closeRecentOverlay()
                        true
                    } else false
                }
            }
            btn.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = Theme.dp(ctx, 8)
            }
            if (first == null) first = btn
            card.addView(btn)
        }
        return first
    }

    private fun showRecentVersions(group: RecentGroup) {
        val card = recentOverlayCard ?: return
        card.removeAllViews()
        card.addView(Theme.label(ctx, "${group.title} · 选择版本 / 集数", sp = 16f, color = Theme.PAPER_100, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = Theme.dp(ctx, 10) }
        })
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        var first: View? = null
        for ((item, h) in group.entries) {
            val pct = if (h.duration > 0) ((h.position / h.duration) * 100).toInt().coerceIn(0, 100) else null
            val meta = buildString {
                append("第 ${h.episode} 集")
                if (pct != null) append(" · ${if (pct >= 95) "已看完" else "已看 $pct%"}")
                append(" · ").append(fmt.format(Date(h.at)))
            }
            val row = listRow(item.title, meta, badge = if (pct != null && pct >= 95) "已看完" else null) {
                closeRecentOverlay()
                nav.openPlayer(item.id)
            }
            if (first == null) first = row
            card.addView(row)
        }
        first?.post { if (!destroyed) first?.requestFocus() }
    }

    private fun showRecentDetail(group: RecentGroup) {
        val card = recentOverlayCard ?: return
        card.removeAllViews()
        val (item, h) = group.entries.first()
        val rec = tvBox.transferRecord(item.id)
        val pct = if (h.duration > 0) ((h.position / h.duration) * 100).toInt().coerceIn(0, 100) else null
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        val lines = ArrayList<String>()
        lines.add("原始名称：${item.title}")
        lines.add("最近播放：${fmt.format(Date(h.at))} · 第 ${h.episode} 集")
        lines.add("续播进度：${if (pct == null) "未记录" else if (pct >= 95) "已看完" else "$pct%"}")
        if (rec != null) lines.add("所在网盘：${rec.savedName}")
        card.addView(Theme.label(ctx, "查看详情", sp = 16f, color = Theme.PAPER_100, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = Theme.dp(ctx, 10) }
        })
        for (line in lines) {
            card.addView(Theme.label(ctx, line, sp = 13.5f, color = Theme.PAPER_70).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = Theme.dp(ctx, 6) }
            })
        }
        val openDir = Theme.pillButton(ctx, "打开所在目录", primary = true, padH = 16, padV = 9, sp = 14f).apply {
            setOnClickListener {
                closeRecentOverlay()
                if (rec != null) showKind(ViewKind.Dir(rec.topFid, listOf("全部文件" to "0", rec.savedName to rec.topFid)))
                else showKind(ViewKind.Transfers)
            }
        }
        card.addView(openDir, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = Theme.dp(ctx, 8) })
        openDir.post { if (!destroyed) openDir.requestFocus() }
    }

    private fun exitSelection() {
        selecting = false
        selected.clear()
    }

    /** 切换一项的勾选并重绘（先算结果再改集合，避免清空后把自身当空集切换）。 */
    private fun toggleSelected(fid: String, rerender: () -> Unit) {
        val next = app.panda.tv.tvbox.QuarkBatchPolicy.toggle(selected, fid)
        selected.clear()
        selected.addAll(next)
        rerender()
    }

    /** 多选顶部提示：`已选 N 项` + 全选 / 取消全选 + 操作提示。 */
    private fun selectHeader(allIds: List<String>, rerender: () -> Unit): LinearLayout {
        val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val selectRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = Theme.dp(ctx, 8) }
        }
        selectRow.addView(Theme.label(ctx, "已选 ${selected.size} 项", sp = 15f, color = Theme.BAMBOO_300, bold = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val allSelected = allIds.isNotEmpty() && selected.size == allIds.size
        val toggleAll = Theme.pillButton(ctx, if (allSelected) "取消全选" else "全选", quiet = true, padH = 14, padV = 6, sp = 13.5f).apply {
            setOnClickListener {
                if (allSelected) selected.clear() else selected.addAll(allIds)
                rerender()
            }
        }
        selectRow.addView(toggleAll)
        box.addView(selectRow)
        box.addView(Theme.label(ctx, "确认键勾选 / 取消勾选 · 返回键退出多选", sp = 12f, color = Theme.PAPER_52).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = Theme.dp(ctx, 8) }
        })
        return box
    }

    /** 批量动作条（S3 §4.11.6）：仅「删除」「移动」+ 取消。 */
    private fun batchBar(onDelete: () -> Unit, onMove: () -> Unit, onCancel: () -> Unit): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Theme.dp(ctx, 6), 0, Theme.dp(ctx, 10))
        }
        val count = selected.size
        val deleteBtn = Theme.pillButton(ctx, app.panda.tv.tvbox.QuarkBatchPolicy.actionLabel("删除", count), padH = 16, padV = 8, sp = 14f).apply {
            isEnabled = count > 0
            setOnClickListener { if (selected.isNotEmpty()) onDelete() }
        }
        val moveBtn = Theme.pillButton(ctx, app.panda.tv.tvbox.QuarkBatchPolicy.actionLabel("移动", count), padH = 16, padV = 8, sp = 14f).apply {
            isEnabled = count > 0
            setOnClickListener { if (selected.isNotEmpty()) onMove() }
        }
        val cancel = Theme.pillButton(ctx, "取消", quiet = true, padH = 14, padV = 8, sp = 14f).apply {
            setOnClickListener { onCancel() }
        }
        row.addView(deleteBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = Theme.dp(ctx, 10) })
        row.addView(moveBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = Theme.dp(ctx, 10) })
        row.addView(cancel)
        return row
    }

    private fun renderTransfers() {
        // 直接重绘（多选切换 / 批量操作后）时先清空内容区，避免叠层。
        contentBox.removeAllViews()
        val records = tvBox.transferRecords()
        if (records.isEmpty()) {
            selecting = false
            selected.clear()
            contentBox.addView(emptyBox("还没有转存记录", "在详情页或网盘分享结果里转存后会出现在这里，转存容量上限 50 条", "去搜索网盘分享") {
                nav.openSearch()
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            return
        }
        selected.retainAll(records.map { it.topFid }.toSet())
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(m.pageH, Theme.dp(ctx, 8), m.pageH, Theme.dp(ctx, 20)) }
        val evicted = tvBox.lastEvictedTransfer
        if (evicted != null) tvBox.lastEvictedTransfer = null
        if (selecting) {
            col.addView(selectHeader(records.map { it.topFid }) { renderTransfers() })
        } else {
            val cap = app.panda.tv.tvbox.QuarkTransferStore.MAX_TRANSFERS
            val capBox = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = Theme.dp(ctx, 10) }
            }
            val capRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            capRow.addView(Theme.label(ctx, "已转存 ${records.size}/$cap", sp = 13.5f, color = Theme.PAPER_70, bold = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val cleanBtn = Theme.pillButton(ctx, "清理最早记录 ›", quiet = true, padH = 10, padV = 5, sp = 12.5f).apply {
                setOnClickListener {
                    val oldest = tvBox.transferRecords().minByOrNull { it.savedAt } ?: return@setOnClickListener
                    nav.confirm("删除最早转存的「${oldest.savedName.take(18)}」及其网盘目录？此操作不可恢复", "删除", destructive = true) {
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { tvBox.quarkRemove(listOf(oldest.topFid)) }
                            if (destroyed) return@launch
                            if (ok) {
                                tvBox.forgetTransfer(oldest.itemId)
                                dirCache.clear()
                                nav.toast("已清理最早记录")
                                showKind(ViewKind.Transfers)
                            } else {
                                nav.toast("删除失败，记录保留，请稍后再试")
                            }
                        }
                    }
                }
            }
            capRow.addView(cleanBtn)
            capBox.addView(capRow)
            val barRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Theme.dp(ctx, 4)).apply { topMargin = Theme.dp(ctx, 6) }
            }
            barRow.addView(View(ctx).apply { background = Theme.box(Theme.BAMBOO_400, 0, radiusDp = 99, ctx = ctx) },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, records.size.coerceAtLeast(1).toFloat()))
            barRow.addView(View(ctx).apply { background = Theme.box(Theme.LINE, 0, radiusDp = 99, ctx = ctx) },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, (cap - records.size).coerceAtLeast(0).toFloat()))
            capBox.addView(barRow)
            col.addView(capBox)
            val hintText = "确认键播放 · 长按重命名 · 菜单键多选 / 删除" +
                (evicted?.let { " · 已按先进先出清理最早的「${it.take(12)}」" } ?: "")
            col.addView(Theme.label(ctx, hintText, sp = 12.5f, color = Theme.PAPER_52).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = Theme.dp(ctx, 10)
                }
            })
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        var first: View? = null
        for (r in records) {
            val meta = buildString {
                if (r.hitTitle != null && r.hitTitle.isNotBlank() && r.hitTitle != r.savedName) append("来自《${r.hitTitle.take(20)}》 · ")
                append(if (r.isDir) "目录" else "单文件")
                if (r.savedAt > 0) append(" · ").append(fmt.format(Date(r.savedAt)))
            }
            val mark = if (selecting) (if (r.topFid in selected) "☑ " else "☐ ") else ""
            val row = listRow(mark + r.savedName.ifBlank { r.itemTitle.ifBlank { "未命名" } }, meta) {
                if (selecting) {
                    toggleSelected(r.topFid) { renderTransfers() }
                } else if (r.itemId.startsWith("db-") || nav.app.douban.localItem(r.itemId) != null) {
                    nav.openPlayer(r.itemId)
                } else {
                    nav.toast("这条记录还没有对应的本地条目，可在搜索里重新找到它")
                }
            }
            if (selecting) row.isSelected = r.topFid in selected
            row.setOnLongClickListener {
                if (!selecting) promptRename(r)
                true
            }
            row.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_MENU) {
                    if (selecting) {
                        toggleSelected(r.topFid) { renderTransfers() }
                    } else {
                        selecting = true
                        selected.clear()
                        selected.add(r.topFid)
                        renderTransfers()
                    }
                    true
                } else false
            }
            if (first == null) first = row
            col.addView(row)
        }
        if (selecting) {
            col.addView(batchBar(
                onDelete = {
                    val chosen = tvBox.transferRecords().filter { it.topFid in selected }
                    if (chosen.isEmpty()) return@batchBar
                    nav.confirm("删除选中的 ${chosen.size} 条转存记录，并从网盘删除对应文件 / 目录？", "删除", destructive = true) {
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { tvBox.quarkRemove(chosen.map { it.topFid }) }
                            if (destroyed) return@launch
                            if (ok) {
                                chosen.forEach { tvBox.forgetTransfer(it.itemId) }
                                dirCache.clear()
                                exitSelection()
                                nav.toast("已删除 ${chosen.size} 项")
                                showKind(ViewKind.Transfers)
                            } else {
                                nav.toast("删除失败，记录保留，请稍后再试")
                            }
                        }
                    }
                },
                onMove = { openMovePicker(selected.toList()) },
                onCancel = { exitSelection(); renderTransfers() },
            ))
        }
        contentBox.addView(scrollWrap(col), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // 多选重绘后焦点回到首行，避免方向键操作时焦点丢失（全选 / 删除 / 移动按上移可达）。
        focusFirstContent(first)
    }

    // ---------------------------------------------------------------- 批量移动：选择目标目录（S3 §4.11.6）

    private fun openMovePicker(fids: List<String>) {
        if (moveOverlay != null && moveOverlay?.parent == null) moveOverlay = null
        if (moveOverlay != null || destroyed || fids.isEmpty()) return
        moveFids = fids
        moveCurFid = null
        movePath.clear()
        val overlay = FrameLayout(ctx).apply {
            setBackgroundColor(Theme.SCRIM)
            isClickable = true
        }
        moveOverlay = overlay
        val host = root.parent as? ViewGroup ?: root
        host.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        moveJob?.cancel()
        moveJob = scope.launch {
            val rootFiles = runCatching { withContext(Dispatchers.IO) { tvBox.quarkList("0") } }.getOrNull()
            if (destroyed || moveOverlay !== overlay) return@launch
            val root = rootFiles?.let { QuarkSaveLayout.pickRootDir(it) }
            if (root == null) {
                closeMoveOverlay()
                nav.toast("没找到「PandaTV转存」目录，先转存一部影片后再试")
                return@launch
            }
            movePath.add(root.fid to root.name)
            moveCurFid = root.fid
            renderMovePicker()
        }
    }

    private fun closeMoveOverlay() {
        val overlay = moveOverlay ?: return
        moveOverlay = null
        (overlay.parent as? ViewGroup)?.removeView(overlay)
        moveFids = emptyList()
        moveCurFid = null
        movePath.clear()
        val fallback = contentBox.findFocus()
        fallback?.requestFocus()
    }

    private fun renderMovePicker() {
        val overlay = moveOverlay ?: return
        val fid = moveCurFid ?: return
        val movingFids = moveFids
        val ancestors = movePath.map { it.first }
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.box(Theme.INK_900, Theme.LINE_2, radiusDp = 18, ctx = ctx)
            setPadding(Theme.dp(ctx, 26), Theme.dp(ctx, 20), Theme.dp(ctx, 26), Theme.dp(ctx, 18))
        }
        card.addView(Theme.label(ctx, "选择目标目录", sp = 17f, color = Theme.PAPER_100, bold = true))
        card.addView(Theme.label(ctx, "将 ${moveFids.size} 项移动到 PandaTV转存 内的目录", sp = 12.5f, color = Theme.PAPER_52).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = Theme.dp(ctx, 6) }
        })
        card.addView(Theme.label(ctx, movePath.joinToString(" / ") { it.second }, sp = 13.5f, color = Theme.BAMBOO_300, bold = true, maxLines = 2).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Theme.dp(ctx, 10)
                bottomMargin = Theme.dp(ctx, 8)
            }
        })
        var first: View? = null
        val allowedHere = app.panda.tv.tvbox.QuarkBatchPolicy.canMoveTo(fid, ancestors, movingFids)
        val here = Theme.pillButton(ctx, "移动到当前目录", primary = true, padH = 18, padV = 8, sp = 14f).apply {
            isEnabled = allowedHere
            alpha = if (allowedHere) 1f else 0.4f
            if (allowedHere) {
                setOnClickListener {
                    val name = movePath.lastOrNull()?.second ?: "目标目录"
                    nav.confirm(app.panda.tv.tvbox.QuarkBatchPolicy.confirmMoveText(moveFids.size, name), "移动") {
                        performMove(fid, name)
                    }
                }
            }
        }
        if (allowedHere) first = here
        card.addView(here, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = Theme.dp(ctx, 8) })
        val dirs = dirCache[fid]?.filter { it.dir }?.sortedBy { it.name }
        if (dirs == null) {
            card.addView(Theme.label(ctx, "正在读取子目录…", sp = 13f, color = Theme.PAPER_70))
            moveJob?.cancel()
            moveJob = scope.launch {
                val list = withContext(Dispatchers.IO) { tvBox.quarkList(fid) }
                if (destroyed || moveOverlay !== overlay || moveCurFid != fid) return@launch
                if (list == null) {
                    card.addView(Theme.label(ctx, "子目录读取失败，返回键退出", sp = 13f, color = Theme.AMBER_400))
                } else {
                    dirCache[fid] = list
                    renderMovePicker()
                }
            }
        } else {
            for (d in dirs) {
                val allowed = app.panda.tv.tvbox.QuarkBatchPolicy.canMoveTo(d.fid, ancestors, movingFids)
                val row = Theme.pillButton(
                    ctx,
                    if (allowed) "▸ ${d.name}" else "▸ ${d.name}（自身或子目录，不可选）",
                    padH = 14, padV = 7, sp = 13.5f, quiet = true,
                ).apply {
                    isEnabled = allowed
                    alpha = if (allowed) 1f else 0.4f
                    if (allowed) {
                        setOnClickListener {
                            movePath.add(d.fid to d.name)
                            moveCurFid = d.fid
                            renderMovePicker()
                        }
                    }
                }
                card.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = Theme.dp(ctx, 4) })
                if (first == null && allowed) first = row
            }
            if (dirs.isEmpty()) {
                card.addView(Theme.label(ctx, "这里没有子目录，可直接移动到当前目录", sp = 12.5f, color = Theme.PAPER_52))
            }
        }
        if (movePath.size > 1) {
            val up = Theme.pillButton(ctx, "‹ 上一级", quiet = true, padH = 14, padV = 6, sp = 13f).apply {
                setOnClickListener {
                    movePath.removeAt(movePath.lastIndex)
                    moveCurFid = movePath.lastOrNull()?.first
                    renderMovePicker()
                }
            }
            card.addView(up, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = Theme.dp(ctx, 8) })
        }
        val cancel = Theme.pillButton(ctx, "取消", quiet = true, padH = 14, padV = 6, sp = 13f).apply { setOnClickListener { closeMoveOverlay() } }
        card.addView(cancel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = Theme.dp(ctx, 8) })

        val scroll = Theme.focusScrollView(ctx).apply {
            isFocusable = false
            addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        overlay.removeAllViews()
        overlay.addView(scroll, FrameLayout.LayoutParams(minOf(Theme.dp(ctx, 560), m.innerW), Theme.dp(ctx, 600), Gravity.CENTER))
        (first ?: cancel).post { if (moveOverlay === overlay) (first ?: cancel).requestFocus() }
    }

    private fun performMove(toFid: String, targetName: String) {
        val fids = moveFids
        val back = kind
        closeMoveOverlay()
        scope.launch {
            val ok = withContext(Dispatchers.IO) { tvBox.quarkMove(fids, toFid) }
            if (destroyed) return@launch
            if (ok) {
                dirCache.clear()
                exitSelection()
                rebuildTree()
                nav.toast("已移动到「$targetName」")
                when (back) {
                    is ViewKind.Dir -> {
                        // 目录区批量移动：留在原目录并重新拉取；若目标就在当前目录下无变化也安全。
                        renderLeft()
                        loadJob?.cancel()
                        contentBox.removeAllViews()
                        renderDir(back)
                    }
                    else -> showKind(ViewKind.Transfers)
                }
            } else {
                nav.toast("移动失败，原位置未改动，请稍后再试")
            }
        }
    }

    private fun renderDir(dir: ViewKind.Dir) {
        val toContent = focusContentOnRender
        contentBox.removeAllViews()
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(m.pageH, Theme.dp(ctx, 8), m.pageH, Theme.dp(ctx, 20)) }
        // 面包屑（多选时隐藏，避免误点切目录丢勾选）
        if (!selecting) {
            val crumbs = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            for ((fid, name) in dir.path) {
                val chip = Theme.pillButton(ctx, name, padH = 10, padV = 5, sp = 12.5f, quiet = fid != dir.fid).apply {
                    setOnClickListener { selectDir(fid, name, toContent = true) }
                }
                crumbs.addView(chip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = Theme.dp(ctx, 6)
                })
                if (fid != dir.fid) crumbs.addView(Theme.label(ctx, "›", sp = 14f, color = Theme.PAPER_52).apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = Theme.dp(ctx, 6) }
                })
            }
            col.addView(crumbs)
        }
        val cache = dirCache[dir.fid]
        if (cache == null) {
            val loading = Theme.label(ctx, "正在读取目录…", sp = 14f, color = Theme.PAPER_70).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = Theme.dp(ctx, 16) }
            }
            col.addView(loading)
            contentBox.addView(scrollWrap(col), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            loadJob = scope.launch {
                val list = withContext(Dispatchers.IO) { tvBox.quarkList(dir.fid) }
                if (destroyed) return@launch
                if (list == null) {
                    contentBox.addView(emptyBox("目录读取失败", "可能是网络问题，或夸克登录已失效", "重试") { showKind(dir, toContent = true) },
                        FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    return@launch
                }
                dirCache[dir.fid] = list
                rebuildTree(); renderLeft()
                showKind(dir, toContent = toContent)
            }
            return
        }
        val dirs = applyDirSort(cache.filter { it.dir })
        val videos = applyDirSort(cache.filter { !it.dir && isVideo(it.name) })
        val others = cache.filter { !it.dir && !isVideo(it.name) }
        if (dirs.isEmpty() && videos.isEmpty()) {
            exitSelection()
            contentBox.addView(emptyBox("这个目录里没有视频文件", "只看视频，最多往里找 4 层；可以刷新或返回上一级", "刷新") {
                dirCache.remove(dir.fid)
                showKind(dir, toContent = true)
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            return
        }
        val entryIds = dirs.map { it.fid } + videos.map { it.fid }
        selected.retainAll(entryIds.toSet())
        if (selecting) {
            if (entryIds.isEmpty()) {
                exitSelection()
            } else {
                col.addView(selectHeader(entryIds) { renderDir(dir) })
            }
        } else {
            val infoRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = Theme.dp(ctx, 10) }
            }
            infoRow.addView(Theme.label(ctx, "菜单键进入多选 · 长按 / 确认键播放或进入目录", sp = 12.5f, color = Theme.PAPER_52), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val sortBtn = Theme.pillButton(ctx, "排序 · ${dirSort.label}", quiet = true, padH = 10, padV = 4, sp = 12.5f).apply {
                setOnClickListener { showSortOverlay(this, dir) }
            }
            infoRow.addView(sortBtn)
            col.addView(infoRow)
        }
        var first: View? = null
        for (d in dirs) {
            val mark = if (selecting) (if (d.fid in selected) "☑ " else "☐ ") else ""
            val row = listRow("$mark▸ ${d.name}", "目录", badge = "目录") {
                if (selecting) {
                    toggleSelected(d.fid) { renderDir(dir) }
                } else {
                    expanded.add(d.fid)
                    selectDir(d.fid, d.name, toContent = true)
                }
            }
            if (selecting) row.isSelected = d.fid in selected
            row.setOnKeyListener(menuToSelect(d.fid, dir))
            if (first == null) first = row
            col.addView(row)
        }
        for (v in videos) {
            val clean = QuarkNameNormalizer.cleanTitle(v.name).ifBlank { v.name }
            val meta = buildString {
                if (clean != v.name.substringBeforeLast('.')) append("${v.name.take(36)}")
                if (v.size > 0) {
                    if (isNotEmpty()) append(" · ")
                    append(formatSize(v.size))
                }
            }
            val mark = if (selecting) (if (v.fid in selected) "☑ " else "☐ ") else ""
            val row = listRow(mark + clean, meta, badge = "视频") {
                if (selecting) toggleSelected(v.fid) { renderDir(dir) } else playEntry(v)
            }
            if (selecting) row.isSelected = v.fid in selected
            row.setOnKeyListener(menuToSelect(v.fid, dir))
            if (first == null) first = row
            col.addView(row)
        }
        if (others.isNotEmpty()) {
            col.addView(Theme.label(ctx, "其他文件（${others.size} 个，不展示）", sp = 12f, color = Theme.PAPER_52).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = Theme.dp(ctx, 8)
                }
            })
        }
        if (selecting) {
            col.addView(batchBar(
                onDelete = {
                    val fids = selected.toList()
                    if (fids.isEmpty()) return@batchBar
                    nav.confirm("删除选中的 ${fids.size} 项并从网盘永久移除？此操作不可恢复", "删除", destructive = true) {
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { tvBox.quarkRemove(fids) }
                            if (destroyed) return@launch
                            if (ok) {
                                tvBox.forgetTransfersByFids(fids)
                                dirCache.clear()
                                exitSelection()
                                rebuildTree()
                                nav.toast("已删除 ${fids.size} 项")
                                renderLeft()
                                showKind(dir, toContent = true)
                            } else {
                                nav.toast("删除失败，原位置未改动，请稍后再试")
                            }
                        }
                    }
                },
                onMove = { openMovePicker(selected.toList()) },
                onCancel = { exitSelection(); renderDir(dir) },
            ))
        }
        contentBox.addView(scrollWrap(col), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        focusFirstContent(first)
    }

    private fun <T : QuarkDirEntry> applyDirSort(list: List<T>): List<T> = when (dirSort) {
        DirSort.NAME_ASC -> list.sortedBy { it.name.lowercase(Locale.getDefault()) }
        DirSort.NAME_DESC -> list.sortedByDescending { it.name.lowercase(Locale.getDefault()) }
        DirSort.UPDATED -> list.sortedByDescending { it.updatedAt }
    }

    private fun closeSortOverlay() {
        val overlay = sortOverlay ?: return
        sortOverlay = null
        root.removeView(overlay)
        val target = sortFocusTarget
        sortFocusTarget = null
        target?.post { if (!destroyed && target.isShown) target.requestFocus() }
    }

    /** 贴近顶部的排序悬浮层，下方列表留原位不位移；选中即收起并把焦点留在排序入口。 */
    private fun showSortOverlay(anchor: View, dir: ViewKind.Dir) {
        closeSortOverlay()
        sortFocusTarget = anchor
        val overlay = FrameLayout(ctx).apply {
            setBackgroundColor(0x99000000.toInt())
            isFocusable = true
            setOnClickListener { closeSortOverlay() }
        }
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Theme.dp(ctx, 18), Theme.dp(ctx, 14), Theme.dp(ctx, 18), Theme.dp(ctx, 14))
            background = Theme.box(Theme.INK_900, Theme.LINE_2, radiusDp = 14, ctx = ctx)
            layoutParams = FrameLayout.LayoutParams(minOf(Theme.dp(ctx, 420), m.innerW), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = Theme.dp(ctx, 140)
            }
        }
        card.addView(Theme.label(ctx, "排序方式", sp = 15f, color = Theme.PAPER_100, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = Theme.dp(ctx, 8) }
        })
        var currentBtn: View? = null
        for (option in DirSort.values()) {
            val btn = Theme.pillButton(ctx, if (option == dirSort) "${option.label} ✓" else option.label, primary = option == dirSort, quiet = option != dirSort, padH = 14, padV = 8, sp = 14f).apply {
                setOnClickListener {
                    dirSort = option
                    closeSortOverlay()
                    renderDir(dir)
                }
            }
            btn.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = Theme.dp(ctx, 6) }
            if (option == dirSort) currentBtn = btn
            card.addView(btn)
        }
        overlay.addView(card)
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        sortOverlay = overlay
        val focus = currentBtn ?: card.getChildAt(1)
        focus?.post { if (!destroyed) focus.requestFocus() }
    }

    /** 目录区条目：菜单键进入多选 / 多选时切换勾选。 */
    private fun menuToSelect(fid: String, dir: ViewKind.Dir): View.OnKeyListener =
        View.OnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_MENU) {
                if (selecting) {
                    toggleSelected(fid) { renderDir(dir) }
                } else {
                    selecting = true
                    selected.clear()
                    selected.add(fid)
                    renderDir(dir)
                }
                true
            } else false
        }

    private fun playEntry(entry: QuarkDirEntry) {
        scope.launch {
            val clean = QuarkNameNormalizer.cleanTitle(entry.name).ifBlank { entry.name }
            val id = tvBox.localQuarkItemId(entry.fid, entry.name)
            val type = if (entry.dir) MediaType.TV else when (QuarkSaveLayout.categoryForTitle(entry.name)) {
                QuarkSaveLayout.DIR_TV, QuarkSaveLayout.DIR_SHORT -> MediaType.TV
                QuarkSaveLayout.DIR_VARIETY -> MediaType.VARIETY
                QuarkSaveLayout.DIR_ANIME -> MediaType.ANIME
                QuarkSaveLayout.DIR_DOC -> MediaType.DOC
                else -> MediaType.MOVIE
            }
            val item = MediaItem(
                id = id,
                title = clean,
                type = type,
                genres = emptyList(),
                year = QuarkNameNormalizer.yearOf(entry.name),
            )
            tvBox.rememberQuarkLocal(item, entry.fid, entry.dir, entry.name)
            nav.app.douban.putLocalItem(item)
            if (destroyed) return@launch
            nav.openPlayer(item.id)
        }
    }

    // ---------------------------------------------------------------- 控件

    private fun scrollWrap(col: LinearLayout): ScrollView = Theme.focusScrollView(ctx).apply {
        isFocusable = false
        isVerticalScrollBarEnabled = false
        descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        Theme.configureScrollView(ctx, this)
        addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun emptyBox(title: String, desc: String, action: String, onAction: () -> Unit): LinearLayout {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(m.pageH, 0, m.pageH, Theme.dp(ctx, 30))
        }
        box.addView(Theme.label(ctx, title, sp = 19f, color = Theme.PAPER_100, bold = true))
        box.addView(Theme.label(ctx, desc, sp = 13.5f, color = Theme.PAPER_70, maxLines = 2).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Theme.dp(ctx, 8)
            }
        })
        val btn = Theme.pillButton(ctx, action, primary = true, padH = 18, padV = 8, sp = 14f).apply { setOnClickListener { onAction() } }
        box.addView(btn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = Theme.dp(ctx, 16)
        })
        btn.post { if (!destroyed) btn.requestFocus() }
        return box
    }

    private fun listRow(title: String, meta: String, badge: String? = null, onClick: () -> Unit): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setPadding(Theme.dp(ctx, 14), Theme.dp(ctx, 10), Theme.dp(ctx, 14), Theme.dp(ctx, 10))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = Theme.dp(ctx, 6)
            }
            background = Theme.focusBox(ctx, normalBg = Theme.INK_900, focusedBg = Theme.INK_800, normalStroke = 1, radiusDp = 12)
            addView(Theme.label(ctx, title, sp = 14.5f, color = Theme.PAPER_100, bold = true, maxLines = 1), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (meta.isNotBlank()) {
                addView(Theme.label(ctx, meta, sp = 12f, color = Theme.PAPER_52, maxLines = 1).apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        leftMargin = Theme.dp(ctx, 12)
                    }
                })
            }
            if (badge != null) {
                addView(Theme.label(ctx, badge, sp = 11.5f, color = Theme.BAMBOO_300).apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        leftMargin = Theme.dp(ctx, 12)
                    }
                })
            }
            setOnClickListener { onClick() }
        }
        return row
    }

    private fun isVideo(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in setOf("mp4", "mkv", "mov", "avi", "ts", "flv", "wmv", "m4v", "webm", "rmvb", "mpg", "mpeg", "3gp")
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(Locale.US, "%.2fGB", bytes / 1073741824.0)
        bytes >= 1L shl 20 -> String.format(Locale.US, "%.0fMB", bytes / 1048576.0)
        bytes >= 1L shl 10 -> String.format(Locale.US, "%.0fKB", bytes / 1024.0)
        else -> "${bytes}B"
    }

    private inner class RecentAdapter : RecyclerView.Adapter<RecentAdapter.VH>() {
        override fun getItemCount(): Int = recentGroups.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH = VH(MediaCardView(ctx, wide = false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val group = recentGroups[position]
            val (item, h) = group.entries.first()
            val pct = if (h.duration > 0) ((h.position / h.duration) * 100).toInt().coerceIn(0, 100) else null
            holder.card.bind(nav.app, item, progressPct = pct, statusOverride = recentBadge(group, pct))
            holder.card.setOnClickListener { nav.openPlayer(item.id) }
            holder.card.setOnKeyListener { v, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_INFO)) {
                    showRecentMenu(group, v)
                    true
                } else false
            }
        }

        inner class VH(val card: MediaCardView) : RecyclerView.ViewHolder(card)
    }
}
