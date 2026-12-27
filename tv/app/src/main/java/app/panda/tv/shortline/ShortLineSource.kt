package app.panda.tv.shortline

/** 四条技术预览线路实现的统一最小协议（§4.12）：probe / search / detail / play。 */
interface ShortLineSource {
    val key: ShortLineKey

    /** 只判断服务连通；失败按线路级失败计。 */
    suspend fun probe(): Boolean

    suspend fun search(keyword: String, page: Int = 1): List<ShortLineItem>

    suspend fun detail(id: String): ShortLineDetail

    suspend fun play(id: String, episode: Int): ShortLinePlay
}

/** 线路探测 + 可播性校验结果（探测三连：probe → search → 首条 play 可播性校验）。 */
data class ShortLineProbeResult(
    val ok: Boolean,
    val reason: String = "",
    val durationMs: Long = 0L,
)

object ShortLineProbe {

    /**
     * 探测三连：`probe`（8s）→ `search`（8s）→ 取 search 首条以 episode=1 调 `play`（12s，由 source 内部超时控制）
     * 并做明文可播性校验。任一环失败判该线路暂不可用（`ok=false`）。
     */
    suspend fun run(
        source: ShortLineSource,
        probeKeyword: String = "短剧",
        clock: () -> Long = System::currentTimeMillis,
    ): ShortLineProbeResult {
        val t0 = clock()
        fun fail(reason: String) = ShortLineProbeResult(false, reason, clock() - t0)
        val reachable = runCatching { source.probe() }.getOrElse { return fail("probe: ${it.message ?: "连接失败"}") }
        if (!reachable) return fail("probe: 服务不可达")
        val list = runCatching { source.search(probeKeyword, 1) }.getOrElse { return fail("search: ${it.message ?: "搜索失败"}") }
        val first = list.firstOrNull() ?: return fail("search: 无内容")
        val play = runCatching { source.play(first.id, 1) }.getOrElse { return fail("play: ${it.message ?: "取流失败"}") }
        if (!ShortLineProtocol.isDirectMediaUrl(play.url, play.format)) return fail("play: 非明文可播流")
        return ShortLineProbeResult(true, "", clock() - t0)
    }
}
