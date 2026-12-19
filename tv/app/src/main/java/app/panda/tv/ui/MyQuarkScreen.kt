package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.panda.tv.model.Playback
import app.panda.tv.model.Quality
import app.panda.tv.tvbox.QuarkShareKit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「我的夸克」：浏览自己网盘里的文件并直接播放视频。
 *
 * 之前转存成功后提示去「线路 → 我的夸克」，但内置线路并没有浏览网盘的站点，
 * 这一页补上了闭环的最后一环：file/sort 列目录 → file/v2/play 取直链 → 主播放器 bypass 模式。
 */
class MyQuarkScreen(ctx: Context, nav: Navigator) : Screen(ctx, nav) {

    override val chromeFocusKey = "share"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val m = Theme.metrics(ctx)
    private val root = FrameLayout(ctx).apply { setBackgroundColor(Theme.INK_950) }
    private val listCol = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
    }
    private lateinit var statusTv: TextView
    private lateinit var pathTv: TextView
    private var loadJob: Job? = null

    /** 目录栈：[fid, 名称]，根为 ("0", "我的夸克")。 */
    private val stack = mutableListOf("0" to "我的夸克")

    override val view: View get() = root

    init {
        buildPage()
        load()
    }

    override fun onDestroy() {
        loadJob?.cancel()
        scope.cancel()
    }

    override fun onBackPressed(): Boolean {
        if (stack.size > 1) {
            stack.removeAt(stack.size - 1)
            load()
            return true
        }
        return false
    }

    private fun buildPage() {
        val page = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val p = Theme.dp(ctx, m.pageH)
            setPadding(p, Theme.dp(ctx, m.safeV + 22), p, Theme.dp(ctx, 18))
        }

        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titles = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(Theme.label(ctx, "我的夸克", sp = 32f, color = Theme.PAPER_100, bold = true))
        titles.addView(
            Theme.label(ctx, "已转存的文件 · 点视频直接播放，点目录继续浏览", sp = 14f, color = Theme.PAPER_52).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = Theme.dp(ctx, 6) }
            },
        )
        head.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Theme.pillButton(ctx, "返回上级", padH = 16, padV = 9).apply {
            setOnClickListener { if (!onBackPressed()) nav.back() }
        })
        page.addView(head, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = Theme.dp(ctx, 18) })

        pathTv = Theme.label(ctx, "我的夸克", sp = 13f, color = Theme.BAMBOO_300)
        page.addView(pathTv, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = Theme.dp(ctx, 10) })

        statusTv = Theme.label(ctx, "正在读取网盘…", sp = 13f, color = Theme.BAMBOO_300, maxLines = 2).apply {
            background = Theme.box(Theme.BAMBOO_SOFT, Theme.BAMBOO_LINE, radiusDp = 10, ctx = ctx)
            val p = Theme.dp(ctx, 12)
            setPadding(p, p, p, p)
        }
        page.addView(statusTv, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = Theme.dp(ctx, 14) })

        val scroll = Theme.focusScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        Theme.configureScrollView(ctx, scroll)
        scroll.addView(listCol, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        page.addView(scroll)

        page.addView(
            Theme.label(ctx, "方向键选择 · 确认键进入目录 / 播放 · 返回键回到上一级", sp = 12.5f, color = Theme.PAPER_32).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = Theme.dp(ctx, 12) }
            },
        )
        root.addView(page, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
    }

    private fun status(text: String) { statusTv.text = text }

    private fun load() {
        loadJob?.cancel()
        pathTv.text = stack.joinToString("  ›  ") { it.second }
        status("正在读取网盘…")
        listCol.removeAllViews()
        val fid = stack.last().first
        loadJob = scope.launch {
            val files = withContext(Dispatchers.IO) { nav.app.tvBox.quarkShareKit.listFiles(fid) }
                .getOrElse { e ->
                    status("读取失败：${e.message ?: "网络异常"}")
                    if (e.message?.contains("登录") == true) nav.openCloudDrives()
                    return@launch
                }
            val sorted = files.sortedWith(compareByDescending<QuarkShareKit.QuarkFile> { it.dir }.thenBy { it.name })
            status("共 ${sorted.size} 项 · 视频 ${sorted.count { nav.app.tvBox.quarkShareKit.isVideo(it) }} 个")
            if (sorted.isEmpty()) {
                listCol.addView(Theme.label(ctx, "这个目录是空的", sp = 15f, color = Theme.PAPER_52))
                return@launch
            }
            for (f in sorted) listCol.addView(buildRow(f))
            listCol.getChildAt(0)?.requestFocus()
        }
    }

    private fun cardBg(focused: Boolean) = Theme.box(
        if (focused) Theme.INK_800 else Theme.INK_850,
        if (focused) Theme.BAMBOO_LINE else Theme.LINE_2,
        radiusDp = 14,
        strokeDp = if (focused) 2 else 1,
        ctx = ctx,
    )

    private fun buildRow(f: QuarkShareKit.QuarkFile): View {
        val video = nav.app.tvBox.quarkShareKit.isVideo(f)
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            background = cardBg(false)
            val p = Theme.dp(ctx, 18)
            setPadding(p, Theme.dp(ctx, 15), p, Theme.dp(ctx, 15))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = Theme.dp(ctx, 10) }
            setOnFocusChangeListener { _, hasFocus -> background = cardBg(hasFocus) }
        }

        val badgeText = when {
            f.dir -> "目录"
            video -> "▶"
            else -> "文件"
        }
        val badgeColor = when {
            f.dir -> Theme.BAMBOO_300
            video -> Theme.AMBER_400
            else -> Theme.PAPER_52
        }
        card.addView(Theme.label(ctx, badgeText, sp = 12f, color = badgeColor, bold = true).apply {
            gravity = Gravity.CENTER
            background = Theme.box(Theme.BAMBOO_SOFT, Theme.LINE_2, radiusDp = 8, ctx = ctx)
            val ph = Theme.dp(ctx, 9)
            setPadding(ph, Theme.dp(ctx, 7), ph, Theme.dp(ctx, 7))
            layoutParams = LinearLayout.LayoutParams(
                Theme.dp(ctx, 62),
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = Theme.dp(ctx, 16) }
        })

        val mid = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        mid.addView(Theme.label(ctx, f.name, sp = 16f, color = Theme.PAPER_100, bold = true, maxLines = 2))
        val size = if (f.size > 0) "%.1f MB".format(f.size / 1024.0 / 1024.0) else ""
        mid.addView(Theme.label(ctx, buildString {
            if (f.dir) append("文件夹") else append("文件")
            if (size.isNotEmpty()) append("  ·  $size")
            append("  ·  夸克网盘")
        }, sp = 12.5f, color = Theme.PAPER_52).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = Theme.dp(ctx, 8) }
        })
        card.addView(mid)

        val action = when {
            f.dir -> "进入 ›"
            video -> "播放 ›"
            else -> ""
        }
        if (action.isNotEmpty()) {
            card.addView(Theme.label(ctx, action, sp = 13.5f, color = Theme.BAMBOO_300).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { leftMargin = Theme.dp(ctx, 16) }
            })
        }
        card.setOnClickListener {
            when {
                f.dir -> { stack.add(f.fid to f.name); load() }
                video -> play(f)
                else -> nav.toast("该文件不是可播放的视频")
            }
        }
        return card
    }

    private fun play(f: QuarkShareKit.QuarkFile) {
        loadJob?.cancel()
        loadJob = scope.launch {
            status("正在获取「${f.name}」的播放地址…")
            val list = withContext(Dispatchers.IO) { nav.app.tvBox.quarkShareKit.resolvePlay(f.fid, f.name) }
                .getOrElse { e ->
                    status("取链失败：${e.message ?: "网络异常"}")
                    nav.toast("取链失败：${e.message ?: "网络异常"}")
                    return@launch
                }
            status("已获取 ${list.size} 个清晰度，开始播放")
            // 历史 id 必须匹配 db-\d{1,16}（UserStore.VALID_ID）；用 fid 的稳定 hash 生成。
            val historyId = "db-" + (Math.abs(f.fid.hashCode().toLong()) % 1_000_000_000_000_000L)
            val playbacks = list.map { it.toPlayback(historyId) }
            nav.openPlayer(playbacks.first(), f.name, playbacks)
        }
    }

    /** 夸克直链 → 主播放器 Playback。sourceKey 承载合法历史 id（db-<数字>）。 */
    private fun QuarkShareKit.QuarkPlay.toPlayback(historyId: String): Playback {
        val q: Quality = when (resolution.lowercase()) {
            "4k" -> Quality.Q4K
            "2k", "super" -> Quality.Q1080P
            "high" -> Quality.Q720P
            else -> Quality.Q480P
        }
        return Playback(
            url = url,
            format = if (format.contains("m3u8", true) || url.contains(".m3u8", true)) "hls" else "mp4",
            headers = mapOf(
                "user-agent" to userAgent,
                "Referer" to referer,
                "Origin" to "https://pan.quark.cn",
                "Cookie" to cookie,
            ),
            quality = q,
            sourceKey = historyId,
        )
    }
}
