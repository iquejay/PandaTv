package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.panda.tv.model.MediaItem
import app.panda.tv.tvbox.CloudDriveProvider
import app.panda.tv.tvbox.MediaHit
import app.panda.tv.tvbox.QuarkShareLinkParser
import app.panda.tv.tvbox.ShareSearchSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 详情页「网盘源 · 夸克」面板（S2 §4.2 / §4.11.4）。
 *
 * - 已有有效转存记录：首行「我的网盘 · 已转存《…》直接播放」，确认键关闭面板走统一 `openPlayer`（默认夸克路由）。
 * - 没有记录：按片名搜公开分享；确认键「转存并播放」= 解析链接 → `saveQuarkShare`（唯一转存入口）→ 关闭面板起播；
 *   菜单键只读预览内容（不转存、不写记录），预览内确认后才转存。
 * - 未登录：提示先扫码登录，给「去扫码登录」动作。
 */
class DetailQuarkPanel(
    private val ctx: Context,
    private val nav: Navigator,
    private val item: MediaItem,
    private val onClosed: () -> Unit,
) {
    private val m = Theme.metrics(ctx)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var searchJob: Job? = null
    private var workJob: Job? = null
    private var busy = false
    private var closed = false
    private var previewOverlay: View? = null

    private lateinit var statusTv: TextView
    private lateinit var listCol: LinearLayout
    private lateinit var actionRow: LinearLayout
    private lateinit var loginBtn: View
    private lateinit var closeBtn: View
    private var firstFocus: View? = null

    private val root = FrameLayout(ctx).apply {
        setBackgroundColor(Theme.SCRIM)
        isClickable = true
        isFocusable = false
    }

    val view: View get() = root

    init {
        build()
    }

    /** 面板挂到父容器后调用：恢复已转存记录 / 开始搜索并接管焦点。 */
    fun open() {
        if (nav.app.tvBox.cloudStore.get(CloudDriveProvider.QUARK) == null) {
            setStatus("夸克网盘还没登录，先在云盘页扫码登录，再回来转存播放", warn = true)
            showLogin(true)
            root.post { if (!closed) loginBtn.requestFocus() }
            return
        }
        runSearch()
    }

    /** 返回键：预览浮层先关预览；否则关面板。面板未挂载返回 false。 */
    fun handleBack(): Boolean {
        if (root.parent == null) return false
        previewOverlay?.let { removePreview(); return true }
        dismiss()
        return true
    }

    fun dismiss() {
        if (closed) return
        closed = true
        searchJob?.cancel()
        workJob?.cancel()
        scope.cancel()
        (root.parent as? ViewGroup)?.removeView(root)
        onClosed()
    }

    // ---------------------------------------------------------------- 构建

    private fun build() {
        val cardW = minOf(Theme.dp(ctx, 820), m.innerW)
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.box(Theme.INK_900, Theme.LINE_2, radiusDp = 18, ctx = ctx)
            setPadding(Theme.dp(ctx, 24), Theme.dp(ctx, 20), Theme.dp(ctx, 24), Theme.dp(ctx, 18))
            layoutParams = FrameLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(Theme.label(ctx, "网盘源 · 夸克网盘", sp = 19f, color = Theme.PAPER_100, bold = true))
        titleCol.addView(Theme.label(ctx, "《${item.title.take(24)}》· 已转存直读，或搜公开分享转存后播放", sp = 12.5f, color = Theme.PAPER_52, maxLines = 1))
        head.addView(titleCol)
        closeBtn = Theme.pillButton(ctx, "关闭", padH = 13, padV = 6, sp = 13f, quiet = true).apply {
            setOnClickListener { dismiss() }
        }
        head.addView(closeBtn)
        card.addView(head)

        statusTv = Theme.label(ctx, "", sp = 13f, color = Theme.BAMBOO_300, maxLines = 3).apply {
            setPadding(Theme.dp(ctx, 12), Theme.dp(ctx, 8), Theme.dp(ctx, 12), Theme.dp(ctx, 8))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Theme.dp(ctx, 12)
                bottomMargin = Theme.dp(ctx, 10)
            }
        }
        card.addView(statusTv)

        listCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
        val scroll: ScrollView = Theme.focusScrollView(ctx).apply {
            isFocusable = false
            isVerticalScrollBarEnabled = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            Theme.configureScrollView(ctx, this)
            addView(listCol, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        card.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Theme.dp(ctx, 430)))

        actionRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Theme.dp(ctx, 12)
            }
        }
        loginBtn = Theme.pillButton(ctx, "去扫码登录", primary = true, padH = 16, padV = 8, sp = 13.5f).apply {
            setOnClickListener {
                dismiss()
                nav.openCloudDrives()
            }
        }
        actionRow.addView(loginBtn)
        card.addView(actionRow)

        root.addView(card)
        setStatus("", warn = false)
    }

    // ---------------------------------------------------------------- 状态

    private fun setStatus(text: String, warn: Boolean = false) {
        statusTv.text = text
        statusTv.setTextColor(if (warn) Theme.AMBER_400 else Theme.BAMBOO_300)
        statusTv.background = Theme.box(
            if (warn) 0x1AF4BD62.toInt() else Theme.BAMBOO_SOFT,
            if (warn) Theme.LINE_2 else Theme.BAMBOO_LINE,
            radiusDp = 10,
            ctx = ctx,
        )
        statusTv.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun showLogin(show: Boolean) {
        actionRow.visibility = if (show) View.VISIBLE else View.GONE
        loginBtn.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun cardBg(focused: Boolean) = Theme.box(
        if (focused) Theme.INK_800 else Theme.INK_850,
        if (focused) Theme.BAMBOO_LINE else Theme.LINE_2,
        radiusDp = 12,
        strokeDp = if (focused) 2 else 1,
        ctx = ctx,
    )

    // ---------------------------------------------------------------- 搜索

    private fun runSearch() {
        if (searchJob?.isActive == true) return
        listCol.removeAllViews()
        showLogin(false)
        setStatus("正在查找《${item.title.take(20)}》的网盘资源…")
        root.post { if (!closed) closeBtn.requestFocus() }
        searchJob = scope.launch {
            val record = nav.app.tvBox.transferRecord(item.id)
            if (closed) return@launch
            if (record != null) {
                listCol.addView(savedRow(record.savedName.ifBlank { item.title }))
            }
            val source = nav.app.tvBox.shareSearch
            val hits = withContext(Dispatchers.IO) { source.search(item.title) }.getOrElse { e ->
                if (!closed) {
                    if (record != null) setStatus("公开分享暂时搜不了，可以直接播已转存的那份", warn = true)
                    else {
                        setStatus("搜索失败：${e.message ?: "网络异常"}，稍后再试", warn = true)
                        showLogin(false)
                    }
                }
                return@launch
            }
            if (closed) return@launch
            val list = hits.take(15)
            for (hit in list) listCol.addView(buildHitRow(hit, source))
            if (list.isEmpty() && record == null) {
                setStatus("没有找到匹配的公开分享；可以换个关键词重搜，或到「我的夸克 → 已转存记录 → 添加分享」导入", warn = true)
            } else if (record != null) {
                setStatus("已转存过 · 确认键直接播放；下面 ${list.size} 条公开分享是其他版本", warn = false)
            } else {
                setStatus("找到 ${list.size} 条公开分享 · 确认键转存并播放，菜单键只看内容", warn = false)
            }
            val target = firstFocus ?: listCol.getChildAt(0)
            target?.post { if (!closed) target.requestFocus() }
        }
    }

    private fun savedRow(savedName: String): View {
        val title = "我的网盘 · 已转存《$savedName》"
        val row = rowBase(title, "不用再转存，确认键直接播放", "播放 ›", primary = true)
        firstFocus = row
        row.setOnClickListener {
            if (closed) return@setOnClickListener
            dismiss()
            nav.openPlayer(item.id)
        }
        return row
    }

    private fun buildHitRow(hit: MediaHit, source: ShareSearchSource): View {
        val meta = buildString {
            if (hit.size.isNotEmpty()) append(hit.size)
            val date = hit.updatedAt.take(10)
            if (date.isNotEmpty()) {
                if (isNotEmpty()) append("  ·  ")
                append(date)
            }
            if (isNotEmpty()) append("  ·  ")
            append("夸克网盘")
        }
        val row = rowBase(hit.title, meta, "转存并播放 ›", primary = false)
        row.setOnClickListener { saveAndPlay(hit, source) }
        row.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_MENU) {
                showPreview(hit, source)
                true
            } else false
        }
        return row
    }

    private fun rowBase(title: String, meta: String, action: String, primary: Boolean): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            background = cardBg(false)
            setPadding(Theme.dp(ctx, 13), Theme.dp(ctx, 10), Theme.dp(ctx, 13), Theme.dp(ctx, 10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = Theme.dp(ctx, 7)
            }
            setOnFocusChangeListener { _, hasFocus -> background = cardBg(hasFocus) }
        }
        row.addView(Theme.label(ctx, if (primary) "已转存" else "分享", sp = 11f,
            color = if (primary) Theme.BAMBOO_300 else Theme.PAPER_52, bold = true).apply {
            gravity = Gravity.CENTER
            background = Theme.box(if (primary) Theme.BAMBOO_SOFT else Theme.INK_800, if (primary) Theme.BAMBOO_LINE else Theme.LINE_2, radiusDp = 7, ctx = ctx)
            val ph = Theme.dp(ctx, 6)
            setPadding(ph, Theme.dp(ctx, 5), ph, Theme.dp(ctx, 5))
            layoutParams = LinearLayout.LayoutParams(Theme.dp(ctx, 50), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = Theme.dp(ctx, 12) }
        })
        val mid = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        mid.addView(Theme.label(ctx, title, sp = 14f, color = Theme.PAPER_100, bold = true, maxLines = 1))
        mid.addView(Theme.label(ctx, meta, sp = 11.5f, color = Theme.PAPER_52, maxLines = 1).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Theme.dp(ctx, 4)
            }
        })
        row.addView(mid)
        row.addView(Theme.label(ctx, action, sp = 12.5f, color = Theme.BAMBOO_300).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = Theme.dp(ctx, 12)
            }
        })
        return row
    }

    // ---------------------------------------------------------------- 预览（S8 只读）

    private fun showPreview(hit: MediaHit, source: ShareSearchSource) {
        if (previewOverlay != null || closed) return
        setStatus("正在读取《${hit.title.take(20)}》的内容…")
        workJob?.cancel()
        workJob = scope.launch {
            val preview = withContext(Dispatchers.IO) {
                runCatching { nav.app.tvBox.quarkSharePreview(resourceId = hit.id) }
            }.getOrElse { e ->
                if (!closed) setStatus("这条分享暂时打不开：${e.message ?: "可能已失效"}", warn = true)
                return@launch
            }
            if (closed) return@launch
            val overlay = FrameLayout(ctx).apply {
                setBackgroundColor(Theme.SCRIM)
                isClickable = true
            }
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = Theme.box(Theme.INK_900, Theme.LINE_2, radiusDp = 18, ctx = ctx)
                setPadding(Theme.dp(ctx, 24), Theme.dp(ctx, 20), Theme.dp(ctx, 24), Theme.dp(ctx, 18))
                layoutParams = FrameLayout.LayoutParams(minOf(Theme.dp(ctx, 680), m.innerW), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
            }
            box.addView(Theme.label(ctx, "预览内容 · 还没转存", sp = 17f, color = Theme.PAPER_100, bold = true))
            box.addView(Theme.label(ctx, "《${preview.title.ifBlank { hit.title }}》共 ${preview.episodes.size} 个视频", sp = 12.5f, color = Theme.PAPER_52).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = Theme.dp(ctx, 6)
                }
            })
            val names = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            for ((i, name) in preview.episodes.take(8).withIndex()) {
                names.addView(Theme.label(ctx, name, sp = 12.5f, color = Theme.PAPER_70, maxLines = 1).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = if (i == 0) Theme.dp(ctx, 12) else Theme.dp(ctx, 4)
                    }
                })
            }
            if (preview.episodes.size > 8) {
                names.addView(Theme.label(ctx, "…等共 ${preview.episodes.size} 个", sp = 12f, color = Theme.PAPER_52).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = Theme.dp(ctx, 4)
                    }
                })
            }
            box.addView(names)
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = Theme.dp(ctx, 14)
                }
            }
            val confirm = Theme.pillButton(ctx, "确认转存并播放", primary = true, padH = 18, padV = 9, sp = 14f).apply {
                setOnClickListener {
                    removePreview()
                    saveAndPlay(hit, source, confirmedShareId = preview.shareId, confirmedPwd = preview.pwd)
                }
            }
            val backBtn = Theme.pillButton(ctx, "返回", padH = 14, padV = 9, sp = 14f, quiet = true).apply {
                setOnClickListener { removePreview() }
            }
            row.addView(confirm)
            row.addView(backBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = Theme.dp(ctx, 10)
            })
            box.addView(row)
            overlay.addView(box)
            previewOverlay = overlay
            root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            confirm.post { if (previewOverlay === overlay) confirm.requestFocus() }
        }
    }

    private fun removePreview() {
        val overlay = previewOverlay ?: return
        previewOverlay = null
        root.removeView(overlay)
        (listCol.getChildAt(0))?.requestFocus()
    }

    // ---------------------------------------------------------------- 转存并播放

    private fun saveAndPlay(hit: MediaHit, source: ShareSearchSource, confirmedShareId: String? = null, confirmedPwd: String? = null) {
        if (busy || closed) return
        busy = true
        workJob?.cancel()
        workJob = scope.launch {
            try {
                setStatus("正在解析《${hit.title.take(20)}》的分享链接…")
                val shareId: String
                val pwd: String
                if (!confirmedShareId.isNullOrBlank()) {
                    shareId = confirmedShareId
                    pwd = confirmedPwd.orEmpty()
                } else {
                    val url = withContext(Dispatchers.IO) { source.resolveLink(hit.id) }.getOrElse { e ->
                        if (!closed) setStatus("这条分享暂时打不开：${e.message ?: "可能已失效"}", warn = true)
                        return@launch
                    }
                    shareId = QuarkShareLinkParser.shareId(url) ?: run {
                        if (!closed) setStatus("这条分享链接格式不对，换一条试试", warn = true)
                        return@launch
                    }
                    pwd = QuarkShareLinkParser.passcode(url)
                }
                if (closed) return@launch
                setStatus("正在转存到「PandaTV转存」…")
                val record = try {
                    withContext(Dispatchers.IO) { nav.app.tvBox.saveQuarkShare(shareId, pwd, hit.title, item) }
                } catch (e: Exception) {
                    if (!closed) {
                        val msg = e.message.orEmpty()
                        if (msg.contains("登录") || msg.contains("Cookie", ignoreCase = true)) {
                            setStatus("夸克登录已失效，请重新扫码登录", warn = true)
                            showLogin(true)
                            loginBtn.requestFocus()
                        } else {
                            setStatus("转存失败：${msg.ifBlank { "网络异常" }}", warn = true)
                        }
                    }
                    return@launch
                }
                if (closed) return@launch
                setStatus("已转存《${record.savedName.ifBlank { hit.title }}》，正在打开播放…")
                dismiss()
                nav.openPlayer(item.id)
            } finally {
                busy = false
            }
        }
    }
}
