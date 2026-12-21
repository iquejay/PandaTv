package app.panda.tv.tvbox

import app.panda.tv.model.Playback
import app.panda.tv.model.Quality
import app.panda.tv.tvbox.QuarkPlaybackMapper.toPlayback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext

/**
 * 把「一个网盘目录 / 一个网盘视频」准备成主播放器 bypass 模式可直接播放的数据。
 * 详情页夸克源等新入口共用，逻辑与「我的夸克」播放路径保持一致：
 *   - 单视频：只取该文件直链；
 *   - 目录：≥2 集时按剧集聚合、并发预取全部直链（切集时再刷新），否则取选中/第一个视频当单视频播。
 */
object QuarkPlayPrepare {

    /** title：剧名或视频名；playbacks：起始播放候选；episodes：多集时的全部剧集（单视频为空）。 */
    data class Prepared(
        val title: String,
        val playbacks: List<Playback>,
        val episodes: List<QuarkEpisodeParser.EpisodePlaybacks> = emptyList(),
        val startEpisode: Int = 1,
    )

    /**
     * 转成候选直链并过滤低档流：夸克 low/normal/high 档转码在部分文件上是坏的
     * （能读数据但画面黑），有更高档可用时不把它们放进候选，避免用户选到黑屏。
     */
    fun playbacksOf(list: List<QuarkShareKit.QuarkPlay>, historyId: String): List<Playback> {
        val all = list.map { it.toPlayback(historyId) }
        val better = all.filter { it.quality != Quality.Q480P }
        return better.ifEmpty { all }
    }

    /** 单视频：只取这一个文件的直链。 */
    suspend fun single(kit: QuarkShareKit, file: QuarkShareKit.QuarkFile, title: String = file.name): Prepared? {
        val list = kit.resolvePlay(file.fid, file.name).getOrNull() ?: return null
        val pbs = playbacksOf(list, QuarkPlaybackMapper.historyId(file.fid))
        return if (pbs.isEmpty()) null else Prepared(title = title, playbacks = pbs)
    }

    /**
     * 目录：≥2 集时聚合成剧集并并发预取全部直链；否则把 start（或第一个视频）当单视频播。
     * start 为用户点选的那一项，决定从哪一集开始；null 时从第 1 集开始。
     */
    suspend fun dir(
        kit: QuarkShareKit,
        dirFid: String,
        seriesTitle: String,
        start: QuarkShareKit.QuarkFile? = null,
    ): Prepared? {
        val files = kit.listFiles(dirFid).getOrNull() ?: return null
        val group = QuarkEpisodeParser.group(files, seriesTitle)
        if (group == null || group.episodes.size < 2) {
            val f = start?.takeIf { kit.isVideo(it) } ?: files.firstOrNull { kit.isVideo(it) } ?: return null
            return single(kit, f, f.name)
        }
        val resolved = withContext(Dispatchers.IO) {
            group.episodes.map { entry ->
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
        if (resolved.isEmpty()) return null
        val startIndex = start
            ?.let { f -> resolved.indexOfFirst { it.historyId == QuarkPlaybackMapper.historyId(f.fid) } }
            ?.takeIf { it >= 0 } ?: 0
        val first = resolved[startIndex]
        return Prepared(
            title = group.title,
            playbacks = first.playbacks,
            episodes = resolved,
            startEpisode = first.number,
        )
    }
}
