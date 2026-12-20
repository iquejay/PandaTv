package app.panda.tv.tvbox

import app.panda.tv.model.Playback
import app.panda.tv.model.Quality

/**
 * 夸克网盘直链 → 主播放器 Playback 的纯映射逻辑。
 *
 * 独立成文件的目的：这是本 fork 新增的适配代码，与上游任何类都不耦合。
 * 将来合并上游时，这个文件是纯新增、零冲突；屏幕类里只留一个函数调用作为锚点。
 */
object QuarkPlaybackMapper {

    /**
     * 生成合法的历史 id。UserStore.VALID_ID = ^db-\d{1,16}$，
     * 用 fid 的稳定 hash 生成 db-<数字>，保证同一文件每次进入得到相同 id（续播才能命中）。
     */
    fun historyId(fid: String): String =
        "db-" + (Math.abs(fid.hashCode().toLong()) % 1_000_000_000_000_000L)

    /** 夸克直链 → 主播放器 Playback；sourceKey 承载合法历史 id。 */
    fun QuarkShareKit.QuarkPlay.toPlayback(historyId: String): Playback {
        // 夸克的 resolution 标签与实际像素不完全一致（实测 super≈720p、high≈480p），按实测映射
        val q: Quality = when (resolution.lowercase()) {
            "4k" -> Quality.Q4K
            "2k" -> Quality.Q1080P
            "super" -> Quality.Q720P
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
