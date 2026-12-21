package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.panda.tv.tvbox.CloudDriveProvider
import app.panda.tv.tvbox.MediaHit
import app.panda.tv.tvbox.QuarkPlayPrepare
import app.panda.tv.tvbox.QuarkSavedLocator
import app.panda.tv.tvbox.QuarkShareKit
import app.panda.tv.tvbox.ShareSearchSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 详情页「网盘源」面板：按片名搜索夸克公开分享 → 选中即转存到自己的夸克 → 自动取链并进入播放页。
 * 没搜到 / 未登录 / 转存失败时给出对应引导（去网盘搜片、扫码登录、我的夸克）。
 */
class DetailQuarkPanel(
    private val ctx: Context,
    private val nav: Navigator,
    private val query: String,
    private val onClosed: () -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val m = Theme.metrics(ctx)
    private var searchJob: Job? = null
    private var workJob: Job? = null
    private var busy = false
    private var closed = false

    private lateinit var statusTv: TextView
    private lateinit var listCol: LinearLayout
    private lateinit var actionRow: LinearLayout
    private lateinit var loginBtn: View
    private lateinit var searchPageBtn: View
    private lateinit var mineBtn: View
    private lateinit var closeBtn: View

    private val root = FrameLayout(ctx).apply {
        setBackgroundColor(Theme.SCRIM)
        isClickable = true
        isFocusable = false
    }

    val view: View get() = root

    init {
        build()
    }

    /** 面板挂到父容器后调用：开始搜索并接管焦点。 */
    fun open() {
        val logged = nav.app.tvBox.cloudStore.get(CloudDriveProvider.QUARK) != null
        if (!logged) {
            setStatus("夸克网盘未登录，先扫码登录才能转存并播放", warn = true)
            showActions(login = true, search = true, mine = false)
            root.post { if (!closed) loginBtn.requestFocus() }
            return
        }
        runSearch()
    }

    /** 返回键：面板打开时先收起面板。 */
    fun handleBack(): Boolean {
        if (root.parent == null) return false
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

    // ---------------- UI ----------------

    private fun build() {
        val cardW = minOf(Theme.dp(ctx, 800), m.innerW)
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.box(Theme.GLASS_STRONG, Theme.LINE_2, radiusDp = 18, ctx = ctx)
            val ph = Theme.dp(ctx, 22)
            setPadding(ph, Theme.dp(ctx, 18), ph, Theme.dp(ctx, 18))
            layoutParams = FrameLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
            clipChildren = false
            clipToPadding = false
        }

        // 标题行：标题 + 关闭
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
        }
        val titleCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(Theme.label(ctx, "网盘源 · 夸克网盘", sp = 19f, color = Theme.PAPER_100, bold = true))
        titleCol.addView(
            Theme.label(ctx, "《$query》· 搜索公开分享，选中即转存到你的夸克并播放", sp = 12.5f, color = Theme.PAPER_52, maxLines = 1).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = Theme.dp(ctx, 5) }
            },
        )
        head.addView(titleCol)
        closeBtn = Theme.pillButton(ctx, "关闭", padH = 15, padV = 7, sp = 13f).apply {
            setOnClickListener { dismiss() }
        }
        head.addView(closeBtn)
        card.addView(head, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = Theme.dp(ctx, 12) })

        // 状态条
        statusTv = Theme.label(ctx, "", sp = 12.5f, color = Theme.BAMBOO_300, maxLines = 2).apply {
            background = Theme.box(Theme.BAMBOO_SOFT, Theme.BAMBOO_LINE, radiusDp = 10, ctx = ctx)
            val p = Theme.dp(ctx, 10)
            setPadding(p, p, p, p)
        }
        card.addView(statusTv, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = Theme.dp(ctx, 10) })

        // 结果列表（固定高度，超出滚动）
        val scroll = Theme.focusScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Theme.dp(ctx, 252))
        }
        Theme.configureScrollView(ctx, scroll)
        listCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        scroll.addView(listCol, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        card.addView(scroll)

        // 引导按钮行（按场景显示）
        actionRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            visibility = View.GONE
        }
        loginBtn = Theme.pillButton(ctx, "扫码登录夸克", primary = true, padH = 16, padV = 8, sp = 13f).apply {
            setOnClickListener {
                dismiss()
                nav.openCloudDrives()
            }
        }
        searchPageBtn = Theme.pillButton(ctx, "去网盘搜片 ›", padH = 16, padV = 8, sp = 13f).apply {
            setOnClickListener {
                dismiss()
                nav.openShareSearch()
            }
        }
        mineBtn = Theme.pillButton(ctx, "去我的夸克 ›", padH = 16, padV = 8, sp = 13f).apply {
            setOnClickListener {
                dismiss()
                nav.openMyQuark()
            }
        }
        for (b in listOf(loginBtn, searchPageBtn, mineBtn)) {
            actionRow.addView(b, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = Theme.dp(ctx, 10) })
        }
        card.addView(actionRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = Theme.dp(ctx, 10) })

        root.addView(card)
    }

    private fun setStatus(text: String, warn: Boolean = false) {
        statusTv.text = text
        statusTv.setTextColor(if (warn) Theme.AMBER_400 else Theme.BAMBOO_300)
        statusTv.background = Theme.box(
            if (warn) 0x1AF4BD62.toInt() else Theme.BAMBOO_SOFT,
            if (warn) Theme.LINE_2 else Theme.BAMBOO_LINE,
            radiusDp = 10,
            ctx = ctx,
        )
    }

    private fun showActions(login: Boolean, search: Boolean, mine: Boolean) {
        actionRow.visibility = if (login || search || mine) View.VISIBLE else View.GONE
        loginBtn.visibility = if (login) View.VISIBLE else View.GONE
        searchPageBtn.visibility = if (search) View.VISIBLE else View.GONE
        mineBtn.visibility = if (mine) View.VISIBLE else View.GONE
    }

    private fun cardBg(focused: Boolean) = Theme.box(
        if (focused) Theme.INK_800 else Theme.INK_850,
        if (focused) Theme.BAMBOO_LINE else Theme.LINE_2,
        radiusDp = 12,
        strokeDp = if (focused) 2 else 1,
        ctx = ctx,
    )

    private fun buildHitRow(hit: MediaHit, source: ShareSearchSource): View {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            background = cardBg(false)
            val p = Theme.dp(ctx, 13)
            setPadding(p, Theme.dp(ctx, 10), p, Theme.dp(ctx, 10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = Theme.dp(ctx, 7) }
            setOnFocusChangeListener { _, hasFocus -> background = cardBg(hasFocus) }
        }

        val badge = Theme.label(
            ctx,
            if (hit.is4K) "4K" else "HD",
            sp = 11f,
            color = if (hit.is4K) Theme.AMBER_400 else Theme.BAMBOO_300,
            bold = true,
        ).apply {
            gravity = Gravity.CENTER
            background = Theme.box(
                if (hit.is4K) 0x26F4BD62.toInt() else Theme.BAMBOO_SOFT,
                if (hit.is4K) 0x59F4BD62.toInt() else Theme.BAMBOO_LINE,
                radiusDp = 7,
                ctx = ctx,
            )
            val ph = Theme.dp(ctx, 6)
            setPadding(ph, Theme.dp(ctx, 5), ph, Theme.dp(ctx, 5))
            layoutParams = LinearLayout.LayoutParams(
                Theme.dp(ctx, 42),
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = Theme.dp(ctx, 12) }
        }
        card.addView(badge)

        val mid = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        mid.addView(Theme.label(ctx, hit.title, sp = 14f, color = Theme.PAPER_100, bold = true, maxLines = 1))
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
        mid.addView(
            Theme.label(ctx, meta, sp = 11.5f, color = Theme.PAPER_52, maxLines = 1).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = Theme.dp(ctx, 4) }
            },
        )
        card.addView(mid)

        card.addView(
            Theme.label(ctx, "转存并播放 ›", sp = 12.5f, color = Theme.BAMBOO_300).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { leftMargin = Theme.dp(ctx, 12) }
            },
        )
        card.setOnClickListener { saveAndPlay(hit, source) }
        return card
    }

    // ---------------- 流程 ----------------

    private fun runSearch() {
        searchJob?.cancel()
        listCol.removeAllViews()
        showActions(login = false, search = false, mine = false)
        setStatus("正在搜索「$query」的网盘资源…")
        root.post { if (!closed) closeBtn.requestFocus() }
        searchJob = scope.launch {
            val source = nav.app.tvBox.shareSearch
            val hits = withContext(Dispatchers.IO) { source.search(query) }
                .getOrElse { e ->
                    if (!closed) {
                        setStatus("搜索失败：${e.message ?: "网络异常"}", warn = true)
                        showActions(login = false, search = true, mine = false)
                        searchPageBtn.requestFocus()
                    }
                    return@launch
                }
            if (closed) return@launch
            val list = hits.take(20)
            if (list.isEmpty()) {
                setStatus("没有找到「$query」的网盘资源，可去「网盘搜片」换个关键词试试", warn = true)
                showActions(login = false, search = true, mine = false)
                searchPageBtn.requestFocus()
                return@launch
            }
            for (hit in list) listCol.addView(buildHitRow(hit, source))
            setStatus("找到 ${list.size} 个网盘资源（其中 ${list.count { it.is4K }} 个 4K）· 确认键转存并播放")
            listCol.getChildAt(0)?.post { if (!closed) listCol.getChildAt(0)?.requestFocus() }
        }
    }

    private fun saveAndPlay(hit: MediaHit, source: ShareSearchSource) {
        if (busy || closed) return
        busy = true
        workJob?.cancel()
        workJob = scope.launch {
            try {
                setStatus("正在解析「${hit.title.take(24)}」的分享链接…")
                val url = withContext(Dispatchers.IO) { source.resolveLink(hit.id) }
                    .getOrElse { e ->
                        setStatus("转链失败：${e.message ?: "资源已失效"}", warn = true)
                        showActions(login = false, search = true, mine = false)
                        return@launch
                    }
                if (closed) return@launch
                setStatus("正在转存到你的夸克网盘…")
                val kit = nav.app.tvBox.quarkShareKit
                var needLogin = false
                val result = withContext(Dispatchers.IO) {
                    try {
                        kit.saveShare(url)
                    } catch (_: QuarkShareKit.NotLoggedInException) {
                        needLogin = true
                        null
                    } catch (e: Throwable) {
                        QuarkShareKit.SaveResult(false, msg = "转存失败：${e.message ?: "网络异常"}")
                    }
                }
                if (closed) return@launch
                if (needLogin) {
                    setStatus("夸克登录已失效，请重新扫码登录", warn = true)
                    showActions(login = true, search = true, mine = false)
                    loginBtn.requestFocus()
                    return@launch
                }
                if (result == null || !result.ok) {
                    val msg = result?.msg ?: "转存失败"
                    setStatus(msg, warn = true)
                    val login = msg.contains("登录")
                    showActions(login = login, search = true, mine = !login)
                    if (login) loginBtn.requestFocus() else searchPageBtn.requestFocus()
                    return@launch
                }
                setStatus("转存成功（${result.savedCount} 个文件），正在打开播放…")
                val target = withContext(Dispatchers.IO) {
                    QuarkSavedLocator.locate(kit, result.topFids, result.title, query)
                }
                if (closed) return@launch
                if (target == null) {
                    setStatus("已转存到网盘，但没找到刚存下的文件；请到「我的夸克」里播放", warn = true)
                    showActions(login = false, search = false, mine = true)
                    mineBtn.requestFocus()
                    return@launch
                }
                val prepared = withContext(Dispatchers.IO) {
                    when (target) {
                        is QuarkSavedLocator.Target.Dir ->
                            QuarkPlayPrepare.dir(kit, target.fid, target.name.ifBlank { query }, null)
                        is QuarkSavedLocator.Target.Video -> QuarkPlayPrepare.single(kit, target.file)
                    }
                }
                if (closed) return@launch
                if (prepared == null) {
                    setStatus("已转存，但取播放地址失败；请到「我的夸克」里重试", warn = true)
                    showActions(login = false, search = false, mine = true)
                    mineBtn.requestFocus()
                    return@launch
                }
                dismiss()
                nav.openPlayer(
                    prepared.playbacks.first(),
                    prepared.title,
                    prepared.playbacks,
                    prepared.episodes,
                    prepared.startEpisode,
                )
            } finally {
                busy = false
            }
        }
    }
}
