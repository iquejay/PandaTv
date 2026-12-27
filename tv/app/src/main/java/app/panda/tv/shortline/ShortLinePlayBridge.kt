package app.panda.tv.shortline

/**
 * 起播期切换（§4.12 D-2，对播放层透明）：以当前生效线路起，按互备链顺序依次尝试下一条可用线路，
 * 始终用同一个 `remoteId + episode`，每条线路最多试一次；成功返回 `(play, 实际使用线路)`。
 */
class ShortLinePlayBridge(
    private val failover: ShortLineFailover,
    private val sourceFor: (ShortLineKey) -> ShortLineSource?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    suspend fun play(rawId: String, fallbackEpisode: Int = 1): Pair<ShortLinePlay, ShortLineKey> {
        val (remoteId, episode) = ShortLineProtocol.decodeRawId(rawId, fallbackEpisode)
        val order = failover.playOrder()
        var last: ShortLineException? = null
        var attempt = 0
        for (key in order) {
            val source = sourceFor(key) ?: continue
            val t0 = clock()
            try {
                val play = source.play(remoteId, episode)
                if (!ShortLineProtocol.isDirectMediaUrl(play.url, play.format)) {
                    throw ShortLineException("非明文可播流", lineLevel = true)
                }
                failover.onPlaySuccess(key)
                log("[shortline] play line=${key.key} attempt=$attempt ok durationMs=${clock() - t0}")
                return play to key
            } catch (t: Throwable) {
                val lineLevel = (t as? ShortLineException)?.lineLevel ?: true
                log("[shortline] play line=${key.key} attempt=$attempt fail lineLevel=$lineLevel msg=${t.message}")
                if (lineLevel) failover.onLineFailure(key)
                last = ShortLineException(t.message ?: "线路不可用", lineLevel = lineLevel)
                attempt++
            }
        }
        throw last ?: ShortLineException("红果线路均不可用")
    }
}
