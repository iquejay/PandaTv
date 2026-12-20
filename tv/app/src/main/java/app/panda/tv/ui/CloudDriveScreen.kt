package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import app.panda.tv.model.Copy
import app.panda.tv.tvbox.CloudDriveAccount
import app.panda.tv.tvbox.CloudDriveProvider
import app.panda.tv.tvbox.QrCodeRenderer
import app.panda.tv.tvbox.QrPollResult
import app.panda.tv.tvbox.TvBoxLanServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * TV Cloud Drive Login Center:
 * - Native on-TV QR Code Login for Quark, UC, Alipan (AliyunDrive), and 115
 * - Same-WiFi Phone Push Cookie/Token for all 9 supported cloud drives
 * - Automatically syncs logged-in accounts into TVBox spider storage paths
 */
class CloudDriveScreen(ctx: Context, nav: Navigator) : Screen(ctx, nav) {
    override val chromeFocusKey = "settings"
    override val showTopBar = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val m = Theme.metrics(ctx)
    private val root = FrameLayout(ctx).apply { setBackgroundColor(Theme.INK_950) }
    private val scroll = Theme.focusScrollView(ctx).apply {
        isFocusable = false
        isVerticalScrollBarEnabled = false
        setBackgroundColor(Theme.INK_950)
    }
    private val col = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(m.pageH, m.safeV, m.pageH, Theme.dp(ctx, 40))
    }
    private val listContainer = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
    }
    private var modalOverlay: View? = null
    private var qrPollJob: Job? = null
    private var phonePairing: TvBoxLanServer.Pairing? = null
    private var unsubscribeCloud: (() -> Unit)? = null

    override val view: View get() = root

    init {
        Theme.configureScrollView(ctx, scroll)
        buildShell()
        scroll.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        unsubscribeCloud = nav.app.tvBox.cloudStore.subscribe { accounts ->
            root.post { renderProviders(accounts) }
        }
    }

    override fun saveRoute(): Bundle = Bundle().apply { putString("page", "cloud") }

    override fun onShown() {
        renderProviders(nav.app.tvBox.cloudStore.all())
    }

    override fun onDestroy() {
        closeModal()
        unsubscribeCloud?.invoke()
        unsubscribeCloud = null
        scope.cancel()
    }

    override fun onHidden() {
        if (phonePairing != null) closeModal()
    }

    override fun onBackPressed(): Boolean {
        if (modalOverlay != null) {
            closeModal()
            return true
        }
        return false
    }

    private fun buildShell() {
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = Theme.dp(ctx, 8)
            }
        }
        head.addView(
            Theme.label(ctx, "网盘登录中心", sp = 22f, color = Theme.PAPER_100, bold = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        // ---- 方案C新增：网盘搜片入口 ----
        val searchBtn = Theme.pillButton(ctx, "网盘搜片", primary = true, padH = 16, padV = 7, sp = 13.5f).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = Theme.dp(ctx, 8)
            }
            setOnClickListener { nav.openShareSearch() }
        }
        head.addView(searchBtn)
        val backBtn = Theme.pillButton(ctx, Copy.Action.BACK, icon = TvIcon.BACK, padH = 15, padV = 7, sp = 13.5f).apply {
            setOnClickListener { nav.back() }
        }
        head.addView(backBtn)
        col.addView(head)

        col.addView(listContainer)
    }

    private fun renderProviders(accounts: Map<CloudDriveProvider, CloudDriveAccount>) {
        listContainer.removeAllViews()
        var firstFocus: View? = null
        for (provider in CloudDriveProvider.values()) {
            val account = accounts[provider]
            val row = buildProviderCard(provider, account) { btn ->
                if (firstFocus == null) firstFocus = btn
            }
            listContainer.addView(row)
        }
        if (modalOverlay == null) {
            firstFocus?.post { firstFocus?.requestFocus() }
        }
    }

    private fun buildProviderCard(
        provider: CloudDriveProvider,
        account: CloudDriveAccount?,
        onFirstBtn: (View) -> Unit,
    ): View {
        val loggedIn = account != null
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Theme.dp(ctx, 20), Theme.dp(ctx, 14), Theme.dp(ctx, 20), Theme.dp(ctx, 14))
            background = Theme.box(
                if (loggedIn) Theme.BAMBOO_SOFT else Theme.INK_900,
                if (loggedIn) Theme.BAMBOO_LINE else Theme.LINE,
                radiusDp = 14,
                ctx = ctx,
            )
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = Theme.dp(ctx, 10)
            }
        }
        val infoCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = Theme.dp(ctx, 16)
            }
        }
        val statusSuffix = if (loggedIn) {
            val nick = account?.userName.orEmpty().takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
            "  [已登录$nick]"
        } else {
            "  [未登录]"
        }
        infoCol.addView(
            Theme.label(
                ctx,
                "${provider.displayName}$statusSuffix",
                sp = 15.5f,
                color = if (loggedIn) Theme.BAMBOO_300 else Theme.PAPER_100,
                bold = true,
                maxLines = 1,
            )
        )
        if (account != null) {
            infoCol.addView(
                Theme.label(ctx, "${provider.credentialKind}：${account.maskedCredential()}", sp = 12.5f, color = Theme.PAPER_70, maxLines = 1)
            )
        }
        card.addView(infoCol)

        val actions = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
        }
        if (provider.supportsQrLogin) {
            val qrBtn = Theme.pillButton(ctx, if (loggedIn) "重新扫码" else "扫码登录", primary = !loggedIn, padH = 14, padV = 7, sp = 13f).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = Theme.dp(ctx, 8)
                }
                setOnClickListener { openNativeQrLogin(provider) }
            }
            onFirstBtn(qrBtn)
            actions.addView(qrBtn)
        }
        val pushBtn = Theme.pillButton(ctx, "手机推送", primary = !provider.supportsQrLogin && !loggedIn, padH = 14, padV = 7, sp = 13f).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (loggedIn) rightMargin = Theme.dp(ctx, 8)
            }
            setOnClickListener { openPhonePushQr(provider) }
        }
        onFirstBtn(pushBtn)
        actions.addView(pushBtn)

        if (loggedIn) {
            val logoutBtn = Theme.pillButton(ctx, "退出", danger = true, padH = 14, padV = 7, sp = 13f).apply {
                setOnClickListener {
                    nav.confirm("退出「${provider.displayName}」登录？", "退出", destructive = true) {
                        nav.app.tvBox.cloudStore.remove(provider)
                        nav.toast("已清除 ${provider.displayName} 凭证")
                    }
                }
            }
            actions.addView(logoutBtn)
        }
        card.addView(actions)
        return card
    }

    private fun openNativeQrLogin(provider: CloudDriveProvider) {
        closeModal()
        val (scrim, qrImg, statusTv, closeBtn) = buildQrModalShell("${provider.displayName} 扫码登录", "正在获取登录二维码…")
        showModal(scrim, closeBtn)

        qrPollJob = scope.launch {
            try {
                val session = withContext(Dispatchers.IO) { nav.app.tvBox.cloudAuth.startQrLogin(provider) }
                val bmp = withContext(Dispatchers.Default) { QrCodeRenderer.render(session.qrContent, 420) }
                if (bmp != null) qrImg.setImageBitmap(bmp)
                statusTv.text = "请打开「${provider.displayName}」手机 App 扫描上方二维码"

                val deadline = System.currentTimeMillis() + 180_000L
                while (isActive && System.currentTimeMillis() < deadline) {
                    delay(2000L)
                    val poll = withContext(Dispatchers.IO) { nav.app.tvBox.cloudAuth.pollQrLogin(session) }
                    when (poll) {
                        QrPollResult.Waiting -> Unit
                        QrPollResult.Scanned -> statusTv.text = "已扫码，请在手机端点击确认登录…"
                        QrPollResult.Expired -> {
                            statusTv.text = "二维码已过期，请返回重试"
                            break
                        }
                        is QrPollResult.Failed -> {
                            statusTv.text = poll.message
                            break
                        }
                        is QrPollResult.Confirmed -> {
                            withContext(Dispatchers.IO) {
                                nav.app.tvBox.cloudStore.save(provider, poll.credential, poll.userName)
                            }
                            nav.toast("${provider.displayName}登录成功，已同步至线路")
                            closeModal()
                            break
                        }
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                statusTv.text = "二维码获取失败：${e.message ?: "请改用手机推送凭证"}"
            }
        }
    }

    private fun openPhonePushQr(provider: CloudDriveProvider) {
        closeModal()
        val (scrim, qrImg, statusTv, closeBtn) = buildQrModalShell("手机推送 ${provider.displayName} 凭证", "正在启动同 WiFi 推送服务…")
        showModal(scrim, closeBtn)
        val session = runCatching { nav.app.tvBox.startPairing(provider) }.getOrElse {
            statusTv.text = "局域网推送不可用，请检查电视网络"
            return
        }
        phonePairing = session
        qrPollJob = scope.launch {
            val bmp = withContext(Dispatchers.Default) { QrCodeRenderer.render(session.url, 420) }
            if (bmp != null) qrImg.setImageBitmap(bmp)
            statusTv.text = "同 WiFi 手机扫码后提交 ${provider.displayName} 的 ${provider.credentialKind}，二维码 5 分钟内有效。"
            delay(session.lifetimeMs)
            qrImg.setImageDrawable(null)
            statusTv.text = "配对已过期，请关闭后重新打开"
        }
    }

    private data class QrModalViews(val scrim: View, val qr: ImageView, val status: TextView, val closeBtn: View)

    private fun buildQrModalShell(title: String, initialStatus: String): QrModalViews {
        val scrim = FrameLayout(ctx).apply {
            setBackgroundColor(Theme.SCRIM)
            isClickable = true
        }
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(Theme.dp(ctx, 28), Theme.dp(ctx, 24), Theme.dp(ctx, 28), Theme.dp(ctx, 24))
            background = Theme.box(Theme.GLASS_STRONG, Theme.LINE_2, radiusDp = 18, ctx = ctx)
            layoutParams = FrameLayout.LayoutParams(minOf(Theme.dp(ctx, 460), m.innerW), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        card.addView(
            Theme.label(ctx, title, sp = 18f, color = Theme.PAPER_100, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = Theme.dp(ctx, 16)
                }
            }
        )
        val qrSize = Theme.dp(ctx, 220)
        val qr = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.WHITE)
            val p = Theme.dp(ctx, 10)
            setPadding(p, p, p, p)
        }
        card.addView(qr, LinearLayout.LayoutParams(qrSize, qrSize).apply { bottomMargin = Theme.dp(ctx, 14) })
        val status = Theme.label(ctx, initialStatus, sp = 13.5f, color = Theme.PAPER_70, maxLines = 4).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = Theme.dp(ctx, 16)
            }
        }
        card.addView(status)
        val closeBtn = Theme.pillButton(ctx, "关闭", padH = 20, padV = 8, sp = 13.5f).apply {
            setOnClickListener { closeModal() }
        }
        card.addView(closeBtn)
        scrim.addView(card)
        return QrModalViews(scrim, qr, status, closeBtn)
    }

    private fun showModal(scrim: View, initialFocus: View) {
        modalOverlay = scrim
        scroll.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        root.addView(scrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        initialFocus.post { initialFocus.requestFocus() }
    }

    private fun closeModal() {
        phonePairing?.let(nav.app.tvBox::closePairing)
        phonePairing = null
        qrPollJob?.cancel()
        qrPollJob = null
        val overlay = modalOverlay ?: return
        modalOverlay = null
        scroll.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        root.removeView(overlay)
    }
}
