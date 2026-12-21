package app.panda.tv.ui

import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import app.panda.tv.model.Copy
import app.panda.tv.tvbox.CctvChannels
import app.panda.tv.tvbox.HealthProgress
import app.panda.tv.tvbox.LiveSourceEntry
import app.panda.tv.tvbox.SiteHealth
import app.panda.tv.tvbox.SiteOverride
import app.panda.tv.tvbox.TvBoxSite
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 源体检页（Phase 1 §4.0 + §4.1 + §4.3）：
 * - 点播站点：状态点/延迟、单站检测、禁用/启用、移除（墓碑，可恢复）。
 * - 直播源：整源测活（频道级首包探测），显示可用/失效数与延迟中位数。
 * - 已移除的源：恢复或清空墓碑。
 */
class SourceHealthScreen(ctx: Context, nav: Navigator) : Screen(ctx, nav) {
    override val showTopBar = false
    override val chromeFocusKey = "sourcehealth"
    override val view: View get() = root
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val manager = nav.app.tvBox
    private val m = Theme.metrics(ctx)
    private val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Theme.INK_950)
        setPadding(m.pageH, m.safeV, m.pageH, m.safeV)
    }
    private val back = Theme.pillButton(ctx, Copy.Action.BACK, icon = TvIcon.BACK, padH = 16, padV = 9).apply {
        id = View.generateViewId()
        tag = "back"
        setOnClickListener { nav.back() }
    }
    private val summary = Theme.label(ctx, "正在读取站点…", sp = 13.5f, color = Theme.PAPER_70, maxLines = 2)
    private val progress = Theme.label(ctx, "", sp = 13f, color = Theme.BAMBOO_300, maxLines = 2).apply {
        visibility = View.GONE
    }
    private val checkAll = Theme.pillButton(ctx, "体检全部", primary = true, padH = 16, padV = 8, sp = 13f).apply {
        id = View.generateViewId()
        tag = "health-check-all"
        setOnClickListener {
            manager.startSiteHealthCheck(force = true)
            nav.toast("开始体检全部站点…")
        }
    }
    private val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    private var sites: List<TvBoxSite> = emptyList()
    private var sitesLoaded = false
    private var siteProgress: HealthProgress? = null
    private var liveProgress: HealthProgress? = null
    private val unsubscribes = ArrayList<() -> Unit>()
    private val jobs = ArrayList<Job>()
    private var renderQueued = false

    init {
        val header = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(Theme.label(ctx, "源体检", sp = 21f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(back)
        root.addView(header)
        root.addView(divider(Theme.LINE_2), LinearLayout.LayoutParams(-1, Theme.dp(ctx, 1)).apply {
            topMargin = Theme.dp(ctx, 12)
            bottomMargin = Theme.dp(ctx, 12)
        })
        val top = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        top.addView(summary, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = Theme.dp(ctx, 12) })
        top.addView(checkAll)
        root.addView(top, LinearLayout.LayoutParams(-1, -2))
        root.addView(progress, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Theme.dp(ctx, 8) })
        root.addView(Theme.focusScrollView(ctx).apply {
            isFocusable = false
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            Theme.configureScrollView(ctx, this)
            addView(list)
        }, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = Theme.dp(ctx, 10) })
        back.nextFocusDownId = checkAll.id
        checkAll.nextFocusLeftId = back.id
        checkAll.nextFocusUpId = back.id
    }

    override fun saveRoute(): Bundle = Bundle().apply { putString("page", "sourcehealth") }

    override fun onShown() {
        if (unsubscribes.isEmpty()) {
            unsubscribes.add(manager.healthStore.subscribe { scheduleRender() })
            unsubscribes.add(manager.sourceOverrides.subscribe { scheduleRender() })
            unsubscribes.add(manager.liveHealthStore.subscribe { scheduleRender() })
            unsubscribes.add(manager.liveStore.subscribe { scheduleRender() })
            jobs.add(scope.launch {
                manager.healthProgress.collectLatest { value ->
                    siteProgress = value
                    updateProgress()
                }
            })
            jobs.add(scope.launch {
                manager.liveHealthProgress.collectLatest { value ->
                    liveProgress = value
                    updateProgress()
                }
            })
            jobs.add(scope.launch {
                val raw = withContext(Dispatchers.IO) { runCatching { manager.allActiveSitesRaw() }.getOrDefault(emptyList()) }
                sites = raw
                sitesLoaded = true
                render()
            })
        }
        render()
    }

    override fun onHidden() {
        for (unsubscribe in unsubscribes) unsubscribe()
        unsubscribes.clear()
        for (job in jobs) job.cancel()
        jobs.clear()
        siteProgress = null
        liveProgress = null
    }

    override fun onDestroy() {
        onHidden()
        scope.cancel()
    }

    private fun divider(color: Int = Theme.LINE) = View(ctx).apply { setBackgroundColor(color) }

    private fun scheduleRender() {
        if (renderQueued) return
        renderQueued = true
        scope.launch {
            renderQueued = false
            render()
        }
    }

    private fun updateProgress() {
        val parts = ArrayList<String>()
        siteProgress?.takeIf { it.running }?.let { parts.add("站点体检 ${it.done}/${it.total}") }
        liveProgress?.takeIf { it.running }?.let { parts.add("直播测活 ${it.done}/${it.total}") }
        progress.text = parts.joinToString("  ·  ")
        progress.visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun render() {
        val focused = focusKey(list.findFocus())
        val overrides = manager.sourceOverrides.get()
        val health = manager.healthStore.all()
        val visible = sites.filter { overrides[it.key]?.removed != true }
        renderSummary(visible, health, overrides)

        list.removeAllViews()
        val rows = ArrayList<List<View>>()
        val now = System.currentTimeMillis()

        // 站点列表（含已禁用，方便重新启用）
        if (!sitesLoaded) {
            list.addView(Theme.label(ctx, "正在读取当前线路的站点…", sp = 13f, color = Theme.PAPER_70).apply { setPadding(0, Theme.dp(ctx, 10), 0, 0) })
        } else if (visible.isEmpty()) {
            list.addView(Theme.label(ctx, "当前没有可体检的点播站点（请先导入或启用线路）", sp = 13f, color = Theme.PAPER_70).apply { setPadding(0, Theme.dp(ctx, 10), 0, 0) })
        } else {
            addSectionHeading("点播站点（${visible.size}）")
            visible.forEachIndexed { index, site ->
                val healthOfSite = health["tvbox:${site.key}"]?.takeIf { it.isFresh(now) }
                val row = addSiteRow(site, healthOfSite, overrides[site.key])
                rows.add(row)
                if (index != visible.lastIndex) list.addView(divider(), LinearLayout.LayoutParams(-1, Theme.dp(ctx, 1)))
            }
        }

        // 直播源（含内置 CCTV）
        val liveSources = manager.liveStore.get().sources
        if (liveSources.isNotEmpty()) {
            if (list.childCount > 0) list.addView(View(ctx), LinearLayout.LayoutParams(-1, Theme.dp(ctx, 14)))
            addSectionHeading("直播源（${liveSources.size}）")
            liveSources.forEachIndexed { index, entry ->
                rows.add(addLiveRow(entry))
                if (index != liveSources.lastIndex) list.addView(divider(), LinearLayout.LayoutParams(-1, Theme.dp(ctx, 1)))
            }
        }

        // 已移除的源（墓碑）
        val removed = overrides.filterValues { it.removed }
        if (removed.isNotEmpty()) {
            if (list.childCount > 0) list.addView(View(ctx), LinearLayout.LayoutParams(-1, Theme.dp(ctx, 14)))
            addSectionHeading("已移除的源（${removed.size}）")
            val removedList = removed.toList()
            removedList.forEachIndexed { index, entry ->
                rows.add(addRemovedRow(entry.first, entry.second))
                if (index != removedList.lastIndex) list.addView(divider(), LinearLayout.LayoutParams(-1, Theme.dp(ctx, 1)))
            }
            val purge = Theme.pillButton(ctx, "清空已移除", danger = true, padH = 14, padV = 7, sp = 13f).apply {
                id = View.generateViewId()
                tag = "purge-removed"
                setOnClickListener {
                    nav.confirm("将清空所有已移除的源记录（当前配置里已被移除的站点不会因此回来）。", "清空") {
                        manager.purgeRemovedSites()
                        nav.toast("已清空移除记录")
                    }
                }
            }
            list.addView(LinearLayout(ctx).apply {
                addView(purge)
                setPadding(0, Theme.dp(ctx, 10), 0, Theme.dp(ctx, 6))
            })
            rows.add(listOf(purge))
        }

        linkRows(rows, focused)
    }

    private fun renderSummary(visible: List<TvBoxSite>, health: Map<String, SiteHealth>, overrides: Map<String, SiteOverride>) {
        val now = System.currentTimeMillis()
        var ok = 0
        var slow = 0
        var dead = 0
        var unknown = 0
        var disabled = 0
        for (site in visible) {
            if (overrides[site.key]?.disabled == true) disabled += 1
            val h = health["tvbox:${site.key}"]?.takeIf { it.isFresh(now) }
            when (h?.state) {
                SiteHealth.State.OK -> ok += 1
                SiteHealth.State.SLOW -> slow += 1
                SiteHealth.State.DEAD -> dead += 1
                else -> unknown += 1
            }
        }
        summary.text = "站点 ${visible.size}" + (if (disabled > 0) "（禁用 $disabled）" else "") +
            " · 可用 $ok · 慢 $slow · 失效 $dead · 未检测 $unknown"
        checkAll.isEnabled = visible.isNotEmpty()
    }

    private fun addSectionHeading(title: String) {
        list.addView(Theme.label(ctx, title, sp = 14f, color = Theme.BAMBOO_400, bold = true).apply {
            setPadding(0, Theme.dp(ctx, 6), 0, Theme.dp(ctx, 4))
        })
    }

    private fun addSiteRow(site: TvBoxSite, health: SiteHealth?, override: SiteOverride?): List<View> {
        val disabled = override?.disabled == true
        val statusColor = when (health?.state) {
            SiteHealth.State.OK -> Theme.BAMBOO_400
            SiteHealth.State.SLOW -> Theme.PAPER_70
            SiteHealth.State.DEAD -> Theme.CINNABAR_400
            else -> Theme.PAPER_70
        }
        val names = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(Theme.label(ctx, site.name.ifBlank { site.key }, sp = 14f, color = if (disabled) Theme.PAPER_70 else Theme.PAPER_100, maxLines = 1))
            addView(Theme.label(ctx, if (disabled) "已禁用 · 不参与自动选源" else siteStatusText(health), sp = 12f, color = statusColor, maxLines = 1))
        }
        val detect = pill("检测", tag = "site-detect:${site.key}") {
            manager.probeSiteNow(site)
            nav.toast("正在检测「${site.name.ifBlank { site.key }}」…")
        }
        val toggle = pill(if (disabled) "启用" else "禁用", primary = disabled, danger = !disabled, tag = "site-toggle:${site.key}") {
            manager.setSiteEnabled(site, disabled)
            nav.toast(if (disabled) "已启用，正在检测…" else "已禁用，不再参与自动选源")
        }
        val remove = pill("移除", danger = true, tag = "site-remove:${site.key}") {
            nav.confirm("移除「${site.name.ifBlank { site.key }}」后，重新导入该线路也不会恢复；可在「已移除的源」里恢复。", "移除") {
                manager.removeSite(site)
                nav.toast("已移除")
            }
        }
        val buttons = listOf(detect, toggle, remove)
        val row = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = Theme.dp(ctx, 50)
            setPadding(0, Theme.dp(ctx, 6), Theme.dp(ctx, 2), Theme.dp(ctx, 6))
            addView(Theme.label(ctx, "●", sp = 11f, color = statusColor), LinearLayout.LayoutParams(-2, -2).apply {
                topMargin = Theme.dp(ctx, 1)
                rightMargin = Theme.dp(ctx, 8)
            })
            addView(names, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = Theme.dp(ctx, 10) })
            buttons.forEachIndexed { index, button ->
                addView(button, LinearLayout.LayoutParams(-2, -2).apply { if (index > 0) leftMargin = Theme.dp(ctx, 6) })
            }
        }
        list.addView(row, LinearLayout.LayoutParams(-1, -2))
        return buttons
    }

    private fun siteStatusText(health: SiteHealth?): String {
        if (health == null) return "未检测"
        return when (health.state) {
            SiteHealth.State.OK -> "可用 · ${health.latencyMs ?: 0}ms"
            SiteHealth.State.SLOW -> "慢 · ${health.latencyMs ?: 0}ms"
            SiteHealth.State.DEAD -> buildString {
                append("失效")
                health.failKind?.let { append(" · ").append(it.label) }
                if (health.detail.isNotBlank()) append(" · ").append(health.detail.take(36))
            }
            SiteHealth.State.UNKNOWN -> "未检测"
        }
    }

    private fun addLiveRow(entry: LiveSourceEntry): List<View> {
        val snapshot = manager.liveHealthStore.summary(entry.id)
        val active = entry.id == manager.liveStore.get().activeSourceId
        val name = entry.name.ifBlank { if (entry.id == CctvChannels.ID) "内置央视" else "直播源" } + if (active) " · 使用中" else ""
        val status = when {
            snapshot != null -> buildString {
                append("频道 ").append(snapshot.totalChannels)
                append(" · 可用 ").append(snapshot.aliveChannels)
                append(" · 失效 ").append(snapshot.deadChannels)
                snapshot.medianLatencyMs?.let { append(" · 中位 ").append(it).append("ms") }
                append(" · ").append(timeText(snapshot.checkedAt))
            }
            entry.channelCount > 0 -> "共 ${entry.channelCount} 频道 · 未检测"
            else -> "未检测"
        }
        val detect = pill("检测", tag = "live-detect:${entry.id}") {
            val started = manager.startLiveHealthCheck(entry.id)
            nav.toast(if (started) "正在检测「${entry.name}」…" else "已有检测在进行中…")
        }
        val row = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = Theme.dp(ctx, 50)
            setPadding(0, Theme.dp(ctx, 6), Theme.dp(ctx, 2), Theme.dp(ctx, 6))
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(Theme.label(ctx, name, sp = 14f, color = Theme.PAPER_100, maxLines = 1))
                addView(Theme.label(ctx, status, sp = 12f, color = Theme.PAPER_70, maxLines = 1))
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = Theme.dp(ctx, 10) })
            addView(detect)
        }
        list.addView(row, LinearLayout.LayoutParams(-1, -2))
        return listOf(detect)
    }

    private fun addRemovedRow(key: String, override: SiteOverride): List<View> {
        val restore = pill("恢复", primary = true, tag = "site-restore:$key") {
            manager.restoreSite(key)
            nav.toast("已恢复，可在点播站点中查看")
        }
        val row = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = Theme.dp(ctx, 46)
            setPadding(0, Theme.dp(ctx, 6), Theme.dp(ctx, 2), Theme.dp(ctx, 6))
            addView(Theme.label(ctx, override.name.ifBlank { key }, sp = 14f, color = Theme.PAPER_70, maxLines = 1), LinearLayout.LayoutParams(0, -2, 1f).apply {
                rightMargin = Theme.dp(ctx, 10)
            })
            addView(restore)
        }
        list.addView(row, LinearLayout.LayoutParams(-1, -2))
        return listOf(restore)
    }

    private fun pill(text: String, primary: Boolean = false, danger: Boolean = false, tag: String, onClick: () -> Unit) =
        Theme.pillButton(ctx, text, primary = primary, danger = danger, padH = 12, padV = 6, sp = 12.5f).apply {
            id = View.generateViewId()
            this.tag = tag
            setOnClickListener { onClick() }
        }

    private fun timeText(at: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(at))

    private fun linkRows(rows: List<List<View>>, previousFocus: String?) {
        rows.forEachIndexed { rowIndex, buttons ->
            val prevRow = rows.getOrNull(rowIndex - 1)
            val nextRow = rows.getOrNull(rowIndex + 1)
            buttons.forEachIndexed { colIndex, button ->
                val isLast = colIndex == buttons.lastIndex
                button.nextFocusUpId = when {
                    prevRow != null -> if (isLast) prevRow.last().id else prevRow.first().id
                    else -> checkAll.id
                }
                button.nextFocusDownId = when {
                    nextRow == null -> button.id
                    isLast -> nextRow.last().id
                    else -> nextRow.first().id
                }
                button.nextFocusLeftId = buttons.getOrNull(colIndex - 1)?.id ?: button.id
                button.nextFocusRightId = buttons.getOrNull(colIndex + 1)?.id ?: back.id
            }
        }
        val first = rows.firstOrNull()?.firstOrNull()
        if (first != null) {
            back.nextFocusDownId = first.id
            checkAll.nextFocusRightId = first.id
            checkAll.nextFocusDownId = first.id
        }
        val all = rows.flatten()
        val target = previousFocus?.let { tag -> all.firstOrNull { it.tag == tag } }
        if (target != null) {
            if (previousFocus == "health-check-all") checkAll.requestFocus() else target.requestFocus()
        } else if (!root.hasFocus()) {
            checkAll.requestFocus()
        }
    }
}
