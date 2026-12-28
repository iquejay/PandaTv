package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import app.panda.tv.model.Copy
import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import app.panda.tv.tvbox.MediaHit
import app.panda.tv.tvbox.QuarkNameNormalizer
import app.panda.tv.tvbox.QuarkSaveLayout
import app.panda.tv.tvbox.ShareFold
import app.panda.tv.tvbox.ShareHitSort
import app.panda.tv.tvbox.ShareSort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「网盘分享」搜索结果页（S2 §4.9 / §4.11.3）：搜索页切到「网盘分享」后进入。
 *
 * - filters 行：综合 / 最新 / 体积（切换筛选不换页、不推走结果列表）；右上角夸克登录态。
 * - 卡片：清洗片名 + 年份，命中豆瓣则显示海报（未命中渐变底 + 片名兜底），元信息为 体积 · 日期。
 * - 确认键：转存并播放（解析链接 → 转存到 PandaTV转存 → 注册 ql: 条目 → 统一 openPlayer）。
 * - 菜单键：只读预览内容（不转存、不写记录），预览里确认后才转存。
 */
internal class ShareResultsScreen(
    ctx: Context,
    nav: Navigator,
    private val query: String,
    saved: Bundle? = null,
) : Screen(ctx, nav) {
    override val showTopBar = false
    override val chromeFocusKey = "search"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val m = Theme.metrics(ctx)
    private val columns = 4
    private val root = Theme.headerFirstColumn(ctx).apply { clipChildren = true }
    override val view: View get() = root

    private val back = Theme.pillButton(ctx, Copy.Action.BACK, icon = TvIcon.BACK, padH = 13, padV = 7).apply {
        setOnClickListener { nav.back() }
    }
    private val heading = Theme.label(ctx, query, sp = 22f, bold = true)
    private val count = Theme.label(ctx, sp = 14f, color = Theme.PAPER_70)
    private val loginBadge = Theme.pillButton(ctx, "", padH = 12, padV = 6, sp = 12.5f, quiet = true).apply {
        setOnClickListener { nav.openCloudDrives() }
    }
    private val filters = LinearLayout(ctx).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(m.pageH, 0, m.pageH, 0)
        visibility = View.GONE
    }
    private val body = FrameLayout(ctx).apply { clipChildren = true }
    private val grid: androidx.leanback.widget.VerticalGridView
    private val adapter = HitAdapter()
    private var sort: ShareSort = saved?.getString("sort")?.let { runCatching { ShareSort.valueOf(it) }.getOrNull() } ?: ShareSort.GENERAL
    private var folded: Boolean = saved?.getBoolean("folded") ?: false
    private val hits = ArrayList<MediaHit>()
    /** 当前展示卡对应的条目（未折叠＝全部；折叠＝每片最高分版本）。 */
    private val shown = ArrayList<MediaHit>()
    private val groupsByHit = HashMap<String, ShareFold.Group>()
    private val items = ArrayList<MediaItem>()
    private var versionOverlay: View? = null
    private val posterByTitle = HashMap<String, String?>()
    private var loadJob: Job? = null
    private var posterJob: Job? = null
    private var workJob: Job? = null
    private var busy = false
    private var destroyed = false
    private var previewOverlay: View? = null
    private var statusOverlay: View? = null

    private val selectedFilter: View get() = filters.findViewWithTag<View>(sort) ?: back

    init {
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Theme.INK_950)
        }
        val titleRow = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(m.pageH, m.safeV, m.pageH, Theme.dp(ctx, 10))
            addView(back)
            addView(heading, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(Theme.dp(ctx, 18), 0, Theme.dp(ctx, 10), 0)
            })
            addView(loginBadge)
            addView(count, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = Theme.dp(ctx, 12)
            })
        }
        header.addView(titleRow)
        header.addView(filters, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Theme.dp(ctx, 46)))
        root.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        grid = Theme.verticalGrid(ctx, body).apply {
            setHorizontalSpacing(m.gridGapH)
            setVerticalSpacing(m.gridGapV)
            setPadding(m.pageH, Theme.dp(ctx, 8), m.pageH, Theme.dp(ctx, 10))
            Theme.bindGridHeaderNavigation(this, columns, onManualScroll = ::onGridScroll) { selectedFilter }
            adapter = this@ShareResultsScreen.adapter
        }
        buildFilters()
        refreshLoginBadge()
        load()
    }

    private fun onGridScroll() {}

    override fun saveRoute() = super.saveRoute().apply {
        putString("page", "shareResults")
        putString("query", query)
        putString("sort", sort.name)
        putBoolean("folded", folded)
    }

    override fun onDestroy() {
        destroyed = true
        loadJob?.cancel()
        posterJob?.cancel()
        workJob?.cancel()
        scope.cancel()
    }

    override fun onBackPressed(): Boolean {
        versionOverlay?.let { closeVersions(); return true }
        previewOverlay?.let { removePreview(); return true }
        return super.onBackPressed()
    }

    override fun dispatchRemoteKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN -> if ((back.hasFocus() || loginBadge.hasFocus()) && filters.isShown) return selectedFilter.requestFocus()
            KeyEvent.KEYCODE_DPAD_DOWN -> if (filters.hasFocus() && items.isNotEmpty()) return grid.requestFocus()
            KeyEvent.KEYCODE_DPAD_UP -> if (grid.hasFocus()) return selectedFilter.requestFocus()
        }
        return false
    }

    private fun refreshLoginBadge() {
        val logged = nav.app.tvBox.cloudStore.get(app.panda.tv.tvbox.CloudDriveProvider.QUARK) != null
        val tv = loginBadge.getChildAt(1) as? TextView ?: loginBadge.getChildAt(0) as? TextView ?: return
        tv.text = if (logged) "● 夸克已登录" else "○ 夸克未登录 · 去扫码"
        tv.setTextColor(if (logged) Theme.BAMBOO_300 else Theme.AMBER_400)
    }

    private fun buildFilters() {
        filters.removeAllViews()
        filters.addView(Theme.label(ctx, "排序", sp = 13f, color = Theme.PAPER_52).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = Theme.dp(ctx, 10)
            }
        })
        for (option in ShareSort.values()) {
            val tab = Theme.optionLabel(ctx, sp = 14f).apply {
                setPadding(Theme.dp(ctx, 15), Theme.dp(ctx, 5), Theme.dp(ctx, 15), Theme.dp(ctx, 5))
                text = option.label
                tag = option
                isSelected = option == sort
                setOnClickListener {
                    if (option == sort) {
                        if (items.isNotEmpty()) grid.requestFocus()
                    } else {
                        selectedFilter.isSelected = false
                        sort = option
                        isSelected = true
                        setStatusHint("按「${option.label}」排序")
                        renderHits()
                    }
                }
            }
            filters.addView(tab, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = Theme.dp(ctx, 8)
            })
        }
        // 同片多版本折叠开关（S3 §4.11.3，默认关闭）：置灰不抢焦点，按确认键切换。
        filters.addView(Theme.label(ctx, "｜", sp = 14f, color = Theme.LINE_2).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(Theme.dp(ctx, 6), 0, Theme.dp(ctx, 8), 0)
            }
        })
        val foldToggle = Theme.optionLabel(ctx, sp = 13.5f).apply {
            text = if (folded) "同片折叠 开" else "同片折叠 关"
            isSelected = folded
            setOnClickListener {
                folded = !folded
                text = if (folded) "同片折叠 开" else "同片折叠 关"
                isSelected = folded
                setStatusHint(if (folded) "已按片名折叠同片多版本" else "已展开全部版本")
                renderHits()
                requestFocus()
            }
        }
        filters.addView(foldToggle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = Theme.dp(ctx, 8)
        })
        val hint = Theme.label(ctx, "确认键转存并播放 · 菜单键只看内容", sp = 12.5f, color = Theme.PAPER_52)
        filters.addView(hint, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
        })
        hint.gravity = Gravity.CENTER_VERTICAL or Gravity.END
        filters.visibility = View.VISIBLE
    }

    private var hintTv: TextView? = null
    private fun setStatusHint(text: String) {
        hintTv?.text = text
    }

    // ---------------------------------------------------------------- 加载

    private fun load() {
        if (loadJob?.isActive == true) return
        posterJob?.cancel()
        // 只移除状态视图（loading / 空态），保留结果网格：网格在 init 时已加入 body。
        for (i in body.childCount - 1 downTo 0) if (body.getChildAt(i) !== grid) body.removeViewAt(i)
        if (grid.parent == null) body.addView(grid, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        grid.visibility = View.GONE
        hintTv = null
        statusOverlay?.let { body.removeView(it) }
        statusOverlay = null
        val loading = Theme.loadingBox(ctx, "正在搜索「$query」的公开分享…")
        body.addView(loading, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        loadJob = scope.launch {
            val found = try {
                withContext(Dispatchers.IO) { nav.app.tvBox.shareSearch.search(query).getOrThrow() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!destroyed) showEmpty(
                    "搜索失败",
                    "公开分享搜索暂时连不上（${error.message ?: "网络异常"}）",
                    "重试",
                ) { load() }
                return@launch
            }
            if (destroyed) return@launch
            body.removeView(loading)
            val list = found.take(60)
            hits.clear()
            hits.addAll(list)
            if (hits.isEmpty()) {
                showEmpty(
                    "没有找到匹配的公开分享",
                    "只展示仍有效的公开分享，失效或违规的不会列出；可以换个关键词，或到「我的夸克 → 已转存记录 → 添加分享」导入",
                    "换个关键词",
                ) { nav.back() }
                return@launch
            }
            grid.visibility = View.VISIBLE
            renderHits()
            focusFirstCard()
            resolvePostersAsync()
        }
    }

    private fun showEmpty(title: String, desc: String, action: String, onAction: () -> Unit) {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(m.pageH, 0, m.pageH, Theme.dp(ctx, 40))
        }
        box.addView(Theme.label(ctx, title, sp = 20f, color = Theme.PAPER_100, bold = true))
        box.addView(Theme.label(ctx, desc, sp = 14f, color = Theme.PAPER_70, maxLines = 3).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Theme.dp(ctx, 10)
            }
        })
        val btn = Theme.pillButton(ctx, action, primary = true, padH = 20, padV = 9, sp = 14.5f).apply {
            setOnClickListener { onAction() }
        }
        box.addView(btn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = Theme.dp(ctx, 18)
        })
        body.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        btn.post { if (!destroyed) btn.requestFocus() }
    }

    private fun focusFirstCard() {
        grid.post { if (!destroyed && grid.isShown && !grid.hasFocus()) grid.requestFocus() }
    }

    private fun toMediaItem(hit: MediaHit): MediaItem {
        val clean = QuarkNameNormalizer.cleanTitle(hit.title).ifBlank { hit.title }
        val type = when (QuarkSaveLayout.categoryForTitle(hit.title)) {
            QuarkSaveLayout.DIR_TV, QuarkSaveLayout.DIR_SHORT -> MediaType.TV
            QuarkSaveLayout.DIR_VARIETY -> MediaType.VARIETY
            QuarkSaveLayout.DIR_ANIME -> MediaType.ANIME
            QuarkSaveLayout.DIR_DOC -> MediaType.DOC
            else -> MediaType.MOVIE
        }
        return MediaItem(
            id = "qt:${hit.id}",
            title = clean,
            type = type,
            genres = emptyList(),
            poster = posterByTitle[clean],
            year = QuarkNameNormalizer.yearOf(hit.title),
        )
    }

    private fun renderHits() {
        val sorted = ShareHitSort.apply(hits, sort)
        hits.clear()
        hits.addAll(sorted)
        shown.clear()
        groupsByHit.clear()
        items.clear()
        if (folded) {
            for (g in ShareFold.group(sorted)) {
                shown.add(g.best)
                for (h in g.hits) groupsByHit[h.id] = g
            }
        } else {
            shown.addAll(sorted)
        }
        for (hit in shown) items.add(toMediaItem(hit))
        adapter.notifyDataSetChanged()
        count.text = if (folded && shown.size < hits.size) "${shown.size} 组 · ${hits.size} 条" else "${hits.size} 条"
        grid.scrollToPosition(0)
    }

    /** 清洗片名 → 豆瓣搜索取竖版海报（best-effort，逐条回填；未命中保持渐变底 + 片名兜底）。 */
    private fun resolvePostersAsync() {
        posterJob?.cancel()
        posterJob = scope.launch {
            val pending = hits.map { QuarkNameNormalizer.cleanTitle(it.title).ifBlank { it.title } }.distinct()
            for (clean in pending) {
                if (destroyed) break
                if (clean in posterByTitle) continue
                val sample = hits.firstOrNull { QuarkNameNormalizer.cleanTitle(it.title).ifBlank { it.title } == clean }
                val poster = runCatching {
                    val results = nav.app.douban.search(clean)
                    val year = sample?.let { QuarkNameNormalizer.yearOf(it.title) }
                    val best = results.firstOrNull { year != null && it.year == year }
                        ?: results.firstOrNull { it.title.contains(clean) || clean.contains(it.title) }
                        ?: results.firstOrNull()
                    best?.poster
                }.getOrNull()
                posterByTitle[clean] = poster
                if (!destroyed && poster != null) {
                    var changed = false
                    for (index in shown.indices) {
                        val hit = shown[index]
                        if (QuarkNameNormalizer.cleanTitle(hit.title).ifBlank { hit.title } == clean) {
                            items[index] = toMediaItem(hit)
                            adapter.notifyItemChanged(index)
                            changed = true
                        }
                    }
                    if (!changed) continue
                }
            }
        }
    }

    // ---------------------------------------------------------------- 预览 / 转存 / 播放

    private fun showPreview(hit: MediaHit) {
        if (previewOverlay != null || destroyed) return
        showBusy(false, "正在读取《${QuarkNameNormalizer.cleanTitle(hit.title).ifBlank { hit.title }.take(20)}》的内容…")
        workJob?.cancel()
        workJob = scope.launch {
            val preview = runCatching {
                withContext(Dispatchers.IO) { nav.app.tvBox.quarkSharePreview(resourceId = hit.id) }
            }.getOrElse { e ->
                hideBusy()
                if (!destroyed) showError("这条分享暂时打不开", e.message ?: "可能已失效", hit)
                return@launch
            }
            hideBusy()
            if (destroyed) return@launch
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
            for ((i, name) in preview.episodes.take(8).withIndex()) {
                box.addView(Theme.label(ctx, name, sp = 12.5f, color = Theme.PAPER_70, maxLines = 1).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = if (i == 0) Theme.dp(ctx, 12) else Theme.dp(ctx, 4)
                    }
                })
            }
            if (preview.episodes.size > 8) {
                box.addView(Theme.label(ctx, "…等共 ${preview.episodes.size} 个", sp = 12f, color = Theme.PAPER_52).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = Theme.dp(ctx, 4)
                    }
                })
            }
            val row = LinearLayout(ctx).apply {
                clipChildren = false
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = Theme.dp(ctx, 14)
                }
            }
            val confirm = Theme.pillButton(ctx, "确认转存并播放", primary = true, padH = 18, padV = 9, sp = 14f).apply {
                setOnClickListener {
                    removePreview()
                    transferAndPlay(hit, preview.shareId, preview.pwd)
                }
            }
            val cancel = Theme.pillButton(ctx, "返回", padH = 14, padV = 9, sp = 14f, quiet = true).apply {
                setOnClickListener { removePreview() }
            }
            row.addView(confirm)
            row.addView(cancel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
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
        back.post { if (!destroyed) grid.requestFocus() }
    }

    /** 同片折叠时菜单键展开的版本列表（S3 §4.11.3）：按原排序逐个列出，确认后转存该版本并播放。 */
    private fun showVersions(group: ShareFold.Group) {
        if (versionOverlay != null || destroyed) return
        val overlay = FrameLayout(ctx).apply {
            setBackgroundColor(Theme.SCRIM)
            isClickable = true
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.box(Theme.INK_900, Theme.LINE_2, radiusDp = 18, ctx = ctx)
            setPadding(Theme.dp(ctx, 24), Theme.dp(ctx, 20), Theme.dp(ctx, 24), Theme.dp(ctx, 18))
            layoutParams = FrameLayout.LayoutParams(minOf(Theme.dp(ctx, 660), m.innerW), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        box.addView(Theme.label(ctx, "${group.label}", sp = 17f, color = Theme.PAPER_100, bold = true))
        box.addView(Theme.label(ctx, "按画质分与更新时间排序，确认键转存该版本并播放；返回键收起", sp = 12.5f, color = Theme.PAPER_52).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Theme.dp(ctx, 6)
                bottomMargin = Theme.dp(ctx, 8)
            }
        })
        var first: View? = null
        for ((i, h) in group.hits.withIndex()) {
            val text = "${i + 1}. ${h.title.take(42)}" + (if (h.size.isNotEmpty()) " · ${h.size}" else "")
            val row = Theme.pillButton(ctx, text, padH = 14, padV = 8, sp = 13.5f, quiet = true).apply {
                setOnClickListener {
                    closeVersions()
                    transferAndPlay(h)
                }
            }
            box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Theme.dp(ctx, 5)
            })
            if (first == null) first = row
        }
        val cancel = Theme.pillButton(ctx, "返回", padH = 14, padV = 8, sp = 13.5f).apply { setOnClickListener { closeVersions() } }
        box.addView(cancel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = Theme.dp(ctx, 12)
        })
        overlay.addView(box)
        versionOverlay = overlay
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        first?.post { if (versionOverlay === overlay) first.requestFocus() }
    }

    private fun closeVersions() {
        val overlay = versionOverlay ?: return
        versionOverlay = null
        root.removeView(overlay)
        back.post { if (!destroyed) grid.requestFocus() }
    }

    private fun showBusy(blockFocus: Boolean, text: String) {
        hideBusy()
        val overlay = FrameLayout(ctx).apply {
            setBackgroundColor(Theme.SCRIM)
            isClickable = blockFocus
            isFocusable = false
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = Theme.box(Theme.INK_900, Theme.LINE_2, radiusDp = 16, ctx = ctx)
            setPadding(Theme.dp(ctx, 26), Theme.dp(ctx, 18), Theme.dp(ctx, 26), Theme.dp(ctx, 18))
            layoutParams = FrameLayout.LayoutParams(minOf(Theme.dp(ctx, 620), m.innerW), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        box.addView(Theme.label(ctx, text, sp = 14.5f, color = Theme.PAPER_100, maxLines = 2).apply {
            gravity = Gravity.CENTER
        })
        overlay.addView(box)
        statusOverlay = overlay
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun hideBusy() {
        val overlay = statusOverlay ?: return
        statusOverlay = null
        root.removeView(overlay)
    }

    private fun showError(title: String, desc: String, hit: MediaHit?) {
        hideBusy()
        previewOverlay?.let { removePreview() }
        val overlay = FrameLayout(ctx).apply {
            setBackgroundColor(Theme.SCRIM)
            isClickable = true
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = Theme.box(Theme.INK_900, Theme.LINE_2, radiusDp = 18, ctx = ctx)
            setPadding(Theme.dp(ctx, 26), Theme.dp(ctx, 20), Theme.dp(ctx, 26), Theme.dp(ctx, 18))
            layoutParams = FrameLayout.LayoutParams(minOf(Theme.dp(ctx, 660), m.innerW), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        box.addView(Theme.label(ctx, title, sp = 18f, color = Theme.AMBER_400, bold = true))
        box.addView(Theme.label(ctx, desc, sp = 13.5f, color = Theme.PAPER_70, maxLines = 3).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Theme.dp(ctx, 8)
            }
        })
        val row = LinearLayout(ctx).apply {
            clipChildren = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Theme.dp(ctx, 16)
            }
        }
        val retry = Theme.pillButton(ctx, "重试", primary = true, padH = 18, padV = 9, sp = 14f).apply {
            setOnClickListener {
                hideError(overlay)
                if (hit != null) transferAndPlay(hit) else load()
            }
        }
        val change = Theme.pillButton(ctx, "换个关键词", padH = 14, padV = 9, sp = 14f, quiet = true).apply {
            setOnClickListener {
                hideError(overlay)
                nav.back()
            }
        }
        val isLogin = title.contains("登录")
        val login = Theme.pillButton(ctx, "去扫码登录", primary = true, padH = 18, padV = 9, sp = 14f).apply {
            setOnClickListener {
                hideError(overlay)
                nav.openCloudDrives()
            }
        }
        row.addView(if (isLogin) login else retry)
        row.addView(change, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = Theme.dp(ctx, 10)
        })
        box.addView(row)
        overlay.addView(box)
        overlay.tag = "share-error"
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val focusTarget = if (isLogin) login else retry
        focusTarget.post { focusTarget.requestFocus() }
    }

    private fun hideError(overlay: View) {
        root.removeView(overlay)
        back.post { if (!destroyed) grid.requestFocus() }
    }

    private fun transferAndPlay(hit: MediaHit, confirmedShareId: String? = null, confirmedPwd: String? = null) {
        if (busy || destroyed) return
        busy = true
        workJob?.cancel()
        workJob = scope.launch {
            try {
                val clean = QuarkNameNormalizer.cleanTitle(hit.title).ifBlank { hit.title }
                showBusy(true, "正在解析《${clean.take(20)}》的分享链接…")
                val shareId: String
                val pwd: String
                if (!confirmedShareId.isNullOrBlank()) {
                    shareId = confirmedShareId
                    pwd = confirmedPwd.orEmpty()
                } else {
                    val url = try {
                        withContext(Dispatchers.IO) { nav.app.tvBox.shareSearch.resolveLink(hit.id) }.getOrThrow()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        if (!destroyed) showError("这条分享暂时打不开", "${e.message ?: "可能已失效"}。已跳过这条，可以重试或换个关键词重搜。", hit)
                        return@launch
                    }
                    val parsed = app.panda.tv.tvbox.QuarkShareLinkParser.shareId(url)
                    if (parsed == null) {
                        if (!destroyed) showError("这条分享链接格式不对", "返回的地址不是有效的夸克分享。可以重试或换个关键词重搜。", hit)
                        return@launch
                    }
                    shareId = parsed
                    pwd = app.panda.tv.tvbox.QuarkShareLinkParser.passcode(url)
                }
                if (destroyed) return@launch
                showBusy(true, "正在转存到「PandaTV转存」…")
                val transfer = try {
                    withContext(Dispatchers.IO) { nav.app.tvBox.transferShare(shareId, pwd, hit.title) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    if (destroyed) return@launch
                    val msg = e.message.orEmpty()
                    if (msg.contains("登录") || msg.contains("Cookie", ignoreCase = true)) {
                        showError("夸克登录已失效", "请重新扫码登录夸克网盘，登录后再回来转存这条分享。", hit)
                    } else {
                        showError("转存失败", "${msg.ifBlank { "网络异常" }}。没有写入网盘，可以重试。", hit)
                    }
                    return@launch
                }
                if (destroyed) return@launch
                // 海报沿用已解析结果，注册本地条目后走统一播放入口。
                val poster = posterByTitle[clean]
                nav.app.douban.putLocalItem(if (poster != null) transfer.item.copy(poster = poster) else transfer.item)
                hideBusy()
                nav.openPlayer(transfer.item.id)
            } finally {
                busy = false
            }
        }
    }

    // ---------------------------------------------------------------- 网格

    private inner class HitAdapter : RecyclerView.Adapter<HitAdapter.VH>() {
        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(MediaCardView(ctx, wide = false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val hit = shown[position]
            val group = if (folded) groupsByHit[hit.id] else null
            val grouped = group != null && group.count > 1
            val item = if (grouped && group != null) items[position].copy(title = group.label) else items[position]
            val meta = buildString {
                if (hit.size.isNotEmpty()) append(hit.size)
                val date = hit.updatedAt.take(10)
                if (date.isNotEmpty()) {
                    if (isNotEmpty()) append(" · ")
                    append(date)
                }
                if (isEmpty()) append("夸克网盘")
            }
            holder.card.bind(nav.app, item, subtitleOverride = meta)
            holder.card.setOnClickListener { transferAndPlay(if (grouped && group != null) group.best else hit) }
            holder.card.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_MENU) {
                    if (grouped && group != null) showVersions(group) else showPreview(hit)
                    true
                } else false
            }
        }

        inner class VH(val card: MediaCardView) : RecyclerView.ViewHolder(card)
    }
}
