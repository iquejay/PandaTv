package app.panda.tv.shortline

import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import app.panda.tv.playback.Candidate
import app.panda.tv.playback.Episode
import app.panda.tv.playback.Line
import app.panda.tv.playback.PlaySource
import app.panda.tv.tvbox.TvBoxSite

/**
 * 短剧技术预览条目 → 本地 `MediaItem` → 播放候选（§4.12）：
 * - 条目 id 固定 `sl:<originLineKey>|<b64url(remoteId)>`，只保存在本机短剧数据里，不进豆瓣索引、不参与自动选源；
 * - 每集携带 `tvBoxSiteKey = shortline:<originLineKey>` 与 `tvBoxRawId = <b64url(remoteId)>|<episode>`，
 *   由 `PlaybackService.probe` 走既有 TVBox 本机分支 → `TvBoxManager.play` → `ShortLinePlayBridge`（互备链在起播期决定线路）；
 * - `originLineKey` 只记来源，取流一律以互备链当前生效线路为准，切备用后同一 `remoteId + episode` 进度连续。
 */
object ShortDramaRoute {

    const val PREFIX = "sl:"

    fun isShortDrama(itemId: String): Boolean = itemId.startsWith(PREFIX)

    fun toMediaItem(origin: ShortLineKey, item: ShortLineItem): MediaItem = MediaItem(
        id = ShortLineProtocol.encodeItemId(origin, item.id),
        title = item.title,
        type = MediaType.TV,
        genres = if (item.category.isBlank()) emptyList() else listOf(item.category),
        poster = item.cover.takeIf { it.isNotBlank() },
        year = item.year,
        episodes = item.episodes.takeIf { it > 0 },
        totalEpisodes = item.episodes.takeIf { it > 0 },
    )

    /** 把本地条目 id 还原为（来源线路, 远端内容 id）。 */
    fun decode(itemId: String): Pair<ShortLineKey, String>? {
        if (!isShortDrama(itemId)) return null
        val origin = ShortLineKey.fromKey(itemId.removePrefix(PREFIX).substringBefore('|')) ?: return null
        val remoteId = ShortLineProtocol.decodeRemoteId(itemId) ?: return null
        return origin to remoteId
    }

    /** 本地短剧条目的播放候选：单候选单线路，每集按 `remoteId|episode` 直指互备链。 */
    fun candidate(item: MediaItem): Candidate? {
        val (origin, remoteId) = decode(item.id) ?: return null
        val count = (item.episodes ?: 0).coerceIn(1, 2000)
        val episodes = (1..count).map { n ->
            Episode(
                title = "第${n}集",
                url = "shortline",
                format = "tvbox",
                number = n,
                tvBoxSiteKey = origin.sourceKey,
                tvBoxPlayFlag = "",
                tvBoxRawId = ShortLineProtocol.encodeRawId(remoteId, n),
            )
        }
        val source = PlaySource(
            key = origin.sourceKey,
            name = "短剧",
            api = "shortline",
            enabled = true,
            priority = 1,
            adPaths = emptyList(),
            fingerprints = emptyList(),
        )
        return Candidate(
            source = source,
            vodId = remoteId,
            lines = listOf(Line(name = origin.title, episodes = episodes)),
            dubbed = false,
            weak = false,
        )
    }

    /** 生效配置里若暂缺该 `shortline:*` 站点（如原来源线路临时不可用），给 `probe` 一个占位站点继续走互备链。 */
    fun siteFallback(siteKey: String?): TvBoxSite? {
        if (siteKey == null || !siteKey.startsWith(ShortLineKey.PREFIX)) return null
        val key = ShortLineKey.fromSourceKey(siteKey) ?: return null
        return TvBoxSite(
            key = key.sourceKey,
            name = key.title,
            type = 3,
            api = "shortline",
            searchable = false,
            quickSearch = false,
            manualOnly = true,
            crawlerKey = key.sourceKey,
        )
    }
}
