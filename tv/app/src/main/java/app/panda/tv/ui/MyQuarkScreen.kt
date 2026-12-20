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
import app.panda.tv.tvbox.QuarkPlaybackMapper
import app.panda.tv.tvbox.QuarkPlaybackMapper.toPlayback
import app.panda.tv.tvbox.QuarkEpisodeParser
import app.panda.tv.tvbox.QuarkShareKit
import app.panda.tv.tvbox.QuarkVideoFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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

    /** 目录含视频判断缓存，跨目录复用，避免重复列目录请求。 */
    private val dirVideoCache = mutableMapOf<String, Boolean>()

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
            status("正在筛选视频…")
            val kit = nav.app.tvBox.quarkShareKit
            val filtered = withContext(Dispatchers.IO) { QuarkVideoFilter.filter(files, kit, dirVideoCache) }
            val sorted = filtered.items.sortedWith(compareByDescending<QuarkShareKit.QuarkFile> { it.dir }.thenBy { it.name })
            val hidden = filtered.hiddenFiles + filtered.hiddenDirs
            status(buildString {
                append("显示 ${sorted.size} 项")
                if (hidden > 0) append(" · 已隐藏 $hidden 项非视频/空目录")
            })
            if (sorted.isEmpty()) {
                listCol.addView(Theme.label(ctx, "这个目录没有可播放的视频", sp = 15f, color = Theme.PAPER_52))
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

    /** 剧名兜底：向上找目录栈里第一个有意义的目录名（跳过 Season 1 / 特辑 之类）。 */
    private fun fallbackSeriesTitle(): String {
        val generic = Regex("(?i)^(season\\s*\\d+|s\\d+|special|特辑|正片|全集|高清|原画|\\d+|我的夸克)$")
        return stack.asReversed().firstOrNull { !generic.matches(it.second.trim()) }?.second?.trim().orEmpty()
    }

    /**
     * 转成候选直链并过滤低档流：夸克 low/normal/high 档转码在部分文件上是坏的
     * （能读数据但画面黑），有更高档可用时不把它们放进候选，避免用户选到黑屏。
     */
    private fun playbacksOf(list: List<QuarkShareKit.QuarkPlay>, historyId: String): List<Playback> {
        val all = list.map { it.toPlayback(historyId) }
        val better = all.filter { it.quality != Quality.Q480P }
        return better.ifEmpty { all }
    }

    private fun play(f: QuarkShareKit.QuarkFile) {
        loadJob?.cancel()
        loadJob = scope.launch {
            val kit = nav.app.tvBox.quarkShareKit
            status("正在获取「${f.name}」的播放地址…")

            // 1) 列当前目录，尝试聚合成剧集（≥2 集且命名规范）
            val group = withContext(Dispatchers.IO) {
                kit.listFiles(stack.last().first).getOrNull()?.let {
                    QuarkEpisodeParser.group(it, fallbackSeriesTitle())
                }
            }
            if (group == null || group.episodes.size < 2) {
                // 单视频：走原路径，零回归
                val list = withContext(Dispatchers.IO) { kit.resolvePlay(f.fid, f.name) }
                    .getOrElse { e ->
                        status("取链失败：${e.message ?: "网络异常"}")
                        nav.toast("取链失败：${e.message ?: "网络异常"}")
                        return@launch
                    }
                status("已获取 ${list.size} 个清晰度，开始播放")
                val playbacks = playbacksOf(list, QuarkPlaybackMapper.historyId(f.fid))
                nav.openPlayer(playbacks.first(), f.name, playbacks)
                return@launch
            }

            // 2) 多集剧集：并发预取全部集的直链，切集时纯内存切换
            status("检测到 ${group.episodes.size} 集，正在准备剧集…")
            val entries = group.episodes
            val resolved = withContext(Dispatchers.IO) {
                entries.map { entry ->
                    async {
                        val list = kit.resolvePlay(entry.file.fid, entry.file.name).getOrElse { emptyList() }
                        val historyId = QuarkPlaybackMapper.historyId(entry.file.fid)
                        QuarkEpisodeParser.EpisodePlaybacks(
                            number = entry.number,
                            label = entry.label,
                            fid = entry.file.fid,
                            title = entry.file.name,
                            historyId = historyId,
                            playbacks = playbacksOf(list, historyId),
                            main = entry.main,
                        )
                    }
                }.awaitAll()
            }.filter { it.playbacks.isNotEmpty() }

            if (resolved.isEmpty()) {
                status("剧集取链失败，请检查网络或重新登录夸克")
                nav.toast("剧集取链失败")
                return@launch
            }
            val startIndex = resolved.indexOfFirst { it.historyId == QuarkPlaybackMapper.historyId(f.fid) }.coerceAtLeast(0)
            val start = resolved[startIndex]
            status("已准备 ${resolved.size} 集，开始播放 ${start.label}")
            nav.openPlayer(start.playbacks.first(), group.title, start.playbacks, resolved, start.number)
        }
    }
}
