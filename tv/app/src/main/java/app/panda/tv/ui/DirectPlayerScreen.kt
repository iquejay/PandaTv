package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.media3.common.MediaItem as Media3Item
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import app.panda.tv.tvbox.QuarkShareKit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * 夸克网盘直链播放器。
 *
 * 夸克 CDN 要求 Cookie / Referer / User-Agent 与取链时逐字一致，
 * 故全部由 QuarkShareKit.QuarkPlay 快照传入，并用 DefaultHttpDataSource 逐请求携带。
 * 多个清晰度候选会按清晰度从高到低自动降级重试。
 */
@UnstableApi
class DirectPlayerScreen(
    ctx: Context,
    nav: Navigator,
    private val candidates: List<QuarkShareKit.QuarkPlay>,
) : Screen(ctx, nav) {

    override val showTopBar = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val root = FrameLayout(ctx).apply { setBackgroundColor(Color.BLACK); keepScreenOn = true }
    private val surface = SurfaceView(ctx).apply { isFocusable = false }
    private val titleTv = Theme.label(ctx, "", sp = 20f, color = Theme.PAPER_100, bold = true)
    private val resTv = Theme.label(ctx, "", sp = 13f, color = Theme.BAMBOO_300)
    private val stateTv = Theme.label(ctx, "正在准备播放…", sp = 14f, color = Theme.PAPER_70)
    private val spinner = ProgressBar(ctx).apply {
        indeterminateTintList = android.content.res.ColorStateList.valueOf(Theme.BAMBOO_400)
    }
    private val playPauseBtn = Theme.pillButton(ctx, "暂停", primary = true, icon = TvIcon.PAUSE, padH = 20, padV = 9)
    private val nextResBtn = Theme.pillButton(ctx, "切换清晰度", padH = 16, padV = 9)
    private val backBtn = Theme.pillButton(ctx, "返回", padH = 16, padV = 9)

    private var player: ExoPlayer? = null
    private var index = 0
    private var released = false
    private var stateCard: View? = null

    override val view: View get() = root

    init {
        root.addView(surface, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))

        val top = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Theme.dp(ctx, 40), Theme.dp(ctx, 28), Theme.dp(ctx, 40), Theme.dp(ctx, 12))
            setBackgroundColor(0xB0070908.toInt())
        }
        titleTv.text = candidates.firstOrNull()?.title.orEmpty()
        top.addView(titleTv)
        top.addView(resTv)
        root.addView(top, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP,
        ))

        val center = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Theme.dp(ctx, 20), Theme.dp(ctx, 10), Theme.dp(ctx, 20), Theme.dp(ctx, 10))
            background = Theme.box(Theme.GLASS_STRONG, Theme.LINE_2, radiusDp = 999, ctx = ctx)
        }
        center.addView(spinner, LinearLayout.LayoutParams(Theme.dp(ctx, 22), Theme.dp(ctx, 22)))
        center.addView(stateTv.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = Theme.dp(ctx, 12) }
        })
        val centerLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER,
        )
        root.addView(center, centerLp)
        stateCard = center

        val bottom = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Theme.dp(ctx, 40), Theme.dp(ctx, 14), Theme.dp(ctx, 40), Theme.dp(ctx, 30))
            setBackgroundColor(0xB0070908.toInt())
        }
        playPauseBtn.setOnClickListener {
            player?.let { if (it.isPlaying) { it.pause(); buttonText(playPauseBtn, "播放") } else { it.play(); buttonText(playPauseBtn, "暂停") } }
        }
        nextResBtn.setOnClickListener { tryIndex(index + 1) }
        backBtn.setOnClickListener { nav.back() }
        bottom.addView(playPauseBtn)
        bottom.addView(nextResBtn.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = Theme.dp(ctx, 12) }
        })
        bottom.addView(View(ctx), LinearLayout.LayoutParams(0, 0, 1f))
        bottom.addView(backBtn)
        root.addView(bottom, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM,
        ))
        if (candidates.size < 2) nextResBtn.visibility = View.GONE
    }

    /** pillButton 返回 LinearLayout，文字在最后一个 TextView 子节点里。 */
    private fun buttonText(btn: LinearLayout, value: String) {
        for (i in 0 until btn.childCount) {
            val child = btn.getChildAt(i)
            if (child is android.widget.TextView) child.text = value
        }
    }

    private fun state(text: String, busy: Boolean = true) {
        stateTv.text = text
        spinner.visibility = if (busy) View.VISIBLE else View.GONE
        stateCard?.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun httpFactory(play: QuarkShareKit.QuarkPlay) = DefaultHttpDataSource.Factory()
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(15_000)
        .setReadTimeoutMs(25_000)
        .setUserAgent(play.userAgent)
        .setDefaultRequestProperties(
            mapOf(
                "Referer" to play.referer,
                "Cookie" to play.cookie,
                "Origin" to "https://pan.quark.cn",
            ),
        )

    private fun tryIndex(i: Int) {
        if (released || candidates.isEmpty()) return
        index = ((i % candidates.size) + candidates.size) % candidates.size
        val play = candidates[index]
        resTv.text = "清晰度：${play.resolution.ifEmpty { "自动" }}  ·  ${index + 1}/${candidates.size}"
        state("正在连接夸克 CDN…")
        player?.release()
        val p = ExoPlayer.Builder(ctx).build()
        player = p
        p.setVideoSurfaceView(surface)
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> state("缓冲中…")
                    Player.STATE_READY -> state("", busy = false)
                    Player.STATE_ENDED -> state("播放结束", busy = false)
                    else -> {}
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val next = index + 1
                if (next < candidates.size) {
                    state("当前清晰度不可用，自动切换…")
                    tryIndex(next)
                } else {
                    state("播放失败：${error.errorCodeName}（可能是直链鉴权或账号风控）", busy = false)
                }
            }
        })
        val item = Media3Item.fromUri(play.url)
        val source = if (play.format.contains("m3u8", true) || play.url.contains(".m3u8", true)) {
            HlsMediaSource.Factory(httpFactory(play)).createMediaSource(item)
        } else {
            DefaultMediaSourceFactory(httpFactory(play)).createMediaSource(item)
        }
        p.setMediaSource(source)
        p.prepare()
        p.playWhenReady = true
        buttonText(playPauseBtn, "暂停")
    }

    override fun onShown() {
        if (player == null) tryIndex(0)
        else player?.play()
    }

    override fun onHidden() {
        player?.pause()
    }

    override fun onBackPressed(): Boolean {
        nav.back()
        return true
    }

    override fun dispatchRemoteKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        return when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY -> {
                player?.let { if (it.isPlaying) it.pause() else it.play() }; true
            }
            else -> false
        }
    }

    override fun onDestroy() {
        released = true
        player?.release()
        player = null
        scope.cancel()
    }
}
