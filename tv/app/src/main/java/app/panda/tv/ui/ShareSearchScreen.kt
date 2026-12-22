package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.panda.tv.tvbox.CloudDriveProvider
import app.panda.tv.tvbox.MediaHit
import app.panda.tv.tvbox.QuarkSaveLayout
import app.panda.tv.tvbox.ShareSearchSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 方案C · 网盘搜片（一级入口全屏页）
 * 搜索全网公开分享 → 画质优先排序 → 转链 → 转存到夸克 → 现有网盘线路播放。
 * 复用 TvBoxManager 的 shareSearch / quarkShareKit，凭证由 CloudDriveStore 统一提供。
 */
class ShareSearchScreen(ctx: Context, nav: Navigator) : Screen(ctx, nav) {
    override val chromeFocusKey = "share"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val m = Theme.metrics(ctx)
    private val root = FrameLayout(ctx).apply { setBackgroundColor(Theme.INK_950) }
    private val resultCol = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
    }
    private lateinit var input: EditText
    private lateinit var statusTv: TextView
    private lateinit var countTv: TextView
    private lateinit var k4Tv: TextView
    private lateinit var loginTv: TextView
    private var searchJob: Job? = null
    private var workJob: Job? = null
    private var unsubscribe: (() -> Unit)? = null

    override val view: View get() = root

    init {
        buildPage()
        unsubscribe = nav.app.tvBox.cloudStore.subscribe { accounts ->
            root.post { renderLogin(accounts[CloudDriveProvider.QUARK] != null) }
        }
        renderLogin(nav.app.tvBox.cloudStore.get(CloudDriveProvider.QUARK) != null)
    }

    override fun onDestroy() {
        unsubscribe?.invoke()
        unsubscribe = null
        searchJob?.cancel()
        workJob?.cancel()
        scope.cancel()
    }

    private fun buildPage() {
        val page = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(m.pageH, Theme.dp(ctx, 8), m.pageH, Theme.dp(ctx, 18))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        // ---------- 标题区 ----------
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
        }
        val titles = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(Theme.label(ctx, "网盘搜片", sp = 32f, color = Theme.PAPER_100, bold = true))
        titles.addView(
            Theme.label(ctx, "全网公开分享 · 4K 优先 · 一键转存到夸克网盘", sp = 14f, color = Theme.PAPER_52).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = Theme.dp(ctx, 6) }
            },
        )
        head.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        loginTv = Theme.label(ctx, "", sp = 13f, color = Theme.PAPER_70).apply {
            val ph = Theme.dp(ctx, 16)
            val pv = Theme.dp(ctx, 9)
            setPadding(ph, pv, ph, pv)
        }
        head.addView(loginTv)
        page.addView(head, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = Theme.dp(ctx, 22) })

        // ---------- 搜索行 ----------
        val searchRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
        }
        input = EditText(ctx).apply {
            hint = "输入片名，例如：现在就出发"
            setHintTextColor(Theme.PAPER_52)
            setTextColor(Theme.PAPER_100)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, Theme.textPx(ctx, 17f))
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(80))
            background = Theme.box(Theme.INK_850, Theme.LINE_2, radiusDp = 12, ctx = ctx)
            val ph = Theme.dp(ctx, 18)
            val pv = Theme.dp(ctx, 13)
            setPadding(ph, pv, ph, pv)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEARCH) { doSearch(); true } else false
            }
        }
        searchRow.addView(input)
        val searchBtn = Theme.pillButton(ctx, "搜索", primary = true, icon = TvIcon.SEARCH, padH = 26, padV = 12, sp = 15f).apply {
            setOnClickListener { doSearch() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = Theme.dp(ctx, 12) }
        }
        searchRow.addView(searchBtn)
        page.addView(searchRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = Theme.dp(ctx, 14) })

        // ---------- 状态条（横跨整宽，避免侧栏高度裁切）----------
        val statusRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusTv = Theme.label(ctx, "输入片名开始搜索", sp = 13f, color = Theme.BAMBOO_300, maxLines = 2).apply {
            background = Theme.box(Theme.BAMBOO_SOFT, Theme.BAMBOO_LINE, radiusDp = 10, ctx = ctx)
            val p = Theme.dp(ctx, 12)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusRow.addView(statusTv)
        statusRow.addView(Theme.pillButton(ctx, "我的夸克 ›", padH = 16, padV = 9, sp = 13f).apply {
            setOnClickListener { nav.openMyQuark() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = Theme.dp(ctx, 12) }
        })
        page.addView(statusRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = Theme.dp(ctx, 16) })

        // ---------- 主体：左信息栏 + 右结果列表 ----------
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        val side = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.box(Theme.INK_900, Theme.LINE, radiusDp = 16, ctx = ctx)
            val p = Theme.dp(ctx, 22)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                Theme.dp(ctx, 296),
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = Theme.dp(ctx, 22) }
        }
        side.addView(Theme.label(ctx, "本次结果", sp = 13f, color = Theme.PAPER_52))
        countTv = Theme.label(ctx, "0", sp = 44f, color = Theme.PAPER_100, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = Theme.dp(ctx, 6) }
        }
        side.addView(countTv)
        k4Tv = Theme.label(ctx, "个可用资源 · 其中 0 个 4K", sp = 13.5f, color = Theme.PAPER_70).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = Theme.dp(ctx, 10) }
        }
        side.addView(k4Tv)

        body.addView(side)

        val scroll = Theme.focusScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }
        Theme.configureScrollView(ctx, scroll)
        scroll.addView(resultCol, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        body.addView(scroll)
        page.addView(body)

        page.addView(
            Theme.label(ctx, "搜索全网分享 → 画质优先 → 转链并转存夸克 → 在「我的夸克」播放（右侧按钮）   ·   方向键选择 / 确认键转存 / 返回键返回", sp = 12.5f, color = Theme.PAPER_32).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = Theme.dp(ctx, 14) }
            },
        )
        root.addView(page, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
    }

    private fun renderLogin(logged: Boolean) {
        loginTv.text = if (logged) "●  夸克已登录" else "○  夸克未登录 · 点此扫码"
        loginTv.setTextColor(if (logged) Theme.BAMBOO_300 else Theme.AMBER_400)
        loginTv.background = Theme.box(
            if (logged) Theme.BAMBOO_SOFT else 0x1AF4BD62.toInt(),
            if (logged) Theme.BAMBOO_LINE else Theme.LINE_2,
            radiusDp = 10,
            ctx = ctx,
        )
        loginTv.isFocusable = !logged
        loginTv.isClickable = !logged
        if (!logged) loginTv.setOnClickListener { nav.openCloudDrives() }
    }

    private fun setStatus(text: String) {
        statusTv.text = text
    }

    private fun doSearch() {
        val q = input.text.toString().trim()
        if (q.isEmpty()) {
            nav.toast("请输入片名")
            input.requestFocus()
            return
        }
        hideKeyboard()
        runSearch(q)
    }

    /** 搜索后收起 TV 输入法，让结果列表铺满屏幕。 */
    private fun hideKeyboard() {
        input.clearFocus()
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(input.windowToken, 0)
    }

    private fun runSearch(query: String) {
        searchJob?.cancel()
        resultCol.removeAllViews()
        countTv.text = "0"
        k4Tv.text = "个可用资源 · 其中 0 个 4K"
        setStatus("正在搜索「$query」…")
        searchJob = scope.launch {
            val source: ShareSearchSource = nav.app.tvBox.shareSearch
            val hits = withContext(Dispatchers.IO) { source.search(query) }
                .getOrElse { e ->
                    setStatus("搜索失败：${e.message ?: "网络异常"}")
                    nav.toast("搜索失败：${e.message ?: "网络异常"}")
                    return@launch
                }
            resultCol.removeAllViews()
            val list = hits.take(30)
            if (list.isEmpty()) {
                setStatus("没有找到可用资源，换个片名试试")
                return@launch
            }
            for (hit in list) resultCol.addView(buildHitCard(hit, source))
            countTv.text = list.size.toString()
            k4Tv.text = "个可用资源 · 其中 ${list.count { it.is4K }} 个 4K"
            setStatus("找到 ${list.size} 个资源，已按画质排序；确认键转存")
            resultCol.getChildAt(0)?.post { resultCol.getChildAt(0)?.requestFocus() }
        }
    }

    private fun cardBg(focused: Boolean) = Theme.box(
        if (focused) Theme.INK_800 else Theme.INK_850,
        if (focused) Theme.BAMBOO_LINE else Theme.LINE_2,
        radiusDp = 14,
        strokeDp = if (focused) 2 else 1,
        ctx = ctx,
    )

    private fun buildHitCard(hit: MediaHit, source: ShareSearchSource): View {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            background = cardBg(false)
            val p = Theme.dp(ctx, 18)
            setPadding(p, Theme.dp(ctx, 16), p, Theme.dp(ctx, 16))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = Theme.dp(ctx, 10) }
            setOnFocusChangeListener { _, hasFocus -> background = cardBg(hasFocus) }
        }

        val badge = Theme.label(
            ctx,
            if (hit.is4K) "4K" else "HD",
            sp = 12f,
            color = if (hit.is4K) Theme.AMBER_400 else Theme.BAMBOO_300,
            bold = true,
        ).apply {
            gravity = Gravity.CENTER
            background = Theme.box(
                if (hit.is4K) 0x26F4BD62.toInt() else Theme.BAMBOO_SOFT,
                if (hit.is4K) 0x59F4BD62.toInt() else Theme.BAMBOO_LINE,
                radiusDp = 8,
                ctx = ctx,
            )
            val ph = Theme.dp(ctx, 9)
            setPadding(ph, Theme.dp(ctx, 7), ph, Theme.dp(ctx, 7))
            layoutParams = LinearLayout.LayoutParams(
                Theme.dp(ctx, 48),
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = Theme.dp(ctx, 16) }
        }
        card.addView(badge)

        val mid = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        mid.addView(Theme.label(ctx, hit.title, sp = 16f, color = Theme.PAPER_100, bold = true, maxLines = 2))
        val meta = buildString {
            if (hit.size.isNotEmpty()) append(hit.size)
            val date = hit.updatedAt.take(10)
            if (date.isNotEmpty()) {
                if (isNotEmpty()) append("  ·  ")
                append(date)
            }
            append("  ·  夸克网盘")
        }
        mid.addView(
            Theme.label(ctx, meta, sp = 12.5f, color = Theme.PAPER_52).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = Theme.dp(ctx, 8) }
            },
        )
        card.addView(mid)

        card.addView(
            Theme.label(ctx, "转存 ›", sp = 13.5f, color = Theme.BAMBOO_300).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { leftMargin = Theme.dp(ctx, 16) }
            },
        )
        card.setOnClickListener { startSave(hit, source) }
        return card
    }

    private fun startSave(hit: MediaHit, source: ShareSearchSource) {
        workJob?.cancel()
        workJob = scope.launch {
            setStatus("正在获取分享链接…")
            val url = withContext(Dispatchers.IO) { source.resolveLink(hit.id) }
                .getOrElse { e ->
                    setStatus("转链失败：${e.message ?: "资源失效"}")
                    nav.toast("转链失败：${e.message ?: "资源失效"}")
                    return@launch
                }
            setStatus("正在确定转存目录…")
            val kit = nav.app.tvBox.quarkShareKit
            val target = withContext(Dispatchers.IO) {
                runCatching { QuarkSaveLayout.resolveTargetForTitle(kit, hit.title) }.getOrNull()
            } ?: QuarkSaveLayout.Target("0", QuarkSaveLayout.categoryForTitle(hit.title), "0", "我的网盘")
            setStatus("正在转存到「${target.label}」…")
            val result = withContext(Dispatchers.IO) {
                kit.saveShare(url, toPdirFid = target.dirFid, targetLabel = target.label)
            }
            if (!result.ok) {
                setStatus(result.msg)
                if (result.msg.contains("登录")) {
                    nav.toast("请先扫码登录夸克网盘")
                    nav.openCloudDrives()
                } else {
                    nav.toast(result.msg)
                }
                return@launch
            }
            setStatus("转存成功：${result.title.ifEmpty { hit.title }}（${result.savedCount} 个文件）→ ${target.label}")
            nav.toast("已存入「${target.label}」，点「我的夸克 ›」即可播放")
        }
    }
}
