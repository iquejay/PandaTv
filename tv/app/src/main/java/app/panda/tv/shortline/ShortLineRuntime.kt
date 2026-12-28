package app.panda.tv.shortline

import android.util.Log
import app.panda.tv.model.Json
import app.panda.tv.model.MediaItem
import app.panda.tv.tvbox.TvBoxSite

/**
 * 短剧技术预览线路运行时（§4.12）：统一持有线路配置、互备链状态机、探测调度与取流桥接。
 *
 * - 自建线路 `gateway` / `cloud` 走 [ShortLineHttpClient]（地址来自 [ShortLineConfigStore]）。
 * - 内置 `local-a` / `local-b` 由构造参数 [localSource] 注入（未接入时返回 null → 不注册站点、不入链，
 *   与设计「S0 验证未通过的 A 不注册站点、链自动降级」一致）。
 * - 播放桥接：`TvBoxManager.play()` 对 `shortline:` 前缀站点分流到这里，按互备链顺序以同一
 *   `remoteId + episode` 依次尝试，成功即返回明文直链；全部失败才抛错。
 */
class ShortLineRuntime(
    private val configStore: ShortLineConfigStore,
    private val prefs: android.content.SharedPreferences? = null,
    private val localSource: (ShortLineKey) -> ShortLineSource? = { null },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val failover = ShortLineFailover(
        registered = { key -> sourceAvailable(key) },
        clock = clock,
        initial = loadHealth(),
        persist = { saveHealth(it) },
    )

    init {
        // 恢复用户上次手动选择的红果线路（只恢复偏好，不恢复状态：状态由持久化的健康记录决定）。
        prefs?.getString(PREF_PREFERRED, null)?.let { ShortLineKey.fromKey(it) }?.let { failover.selectPreferred(it) }
    }

    fun failover(): ShortLineFailover = failover

    fun preferredKey(): ShortLineKey = failover.preferred

    fun sourceAvailable(key: ShortLineKey): Boolean = when {
        key.requiresConfig -> configStore.isConfigured(key)
        else -> runCatching { localSource(key) }.getOrNull() != null
    }

    fun sourceFor(key: ShortLineKey): ShortLineSource? = when {
        key.requiresConfig -> configStore.baseUrl(key).takeIf { it.isNotEmpty() }?.let { ShortLineHttpClient(key, it) }
        else -> runCatching { localSource(key) }.getOrNull()
    }

    fun status(key: ShortLineKey): ShortLineStatus = failover.status(key)

    /** 自建线路当前配置的地址（未配置为空串）。 */
    fun baseUrl(key: ShortLineKey): String = if (key.requiresConfig) configStore.baseUrl(key).orEmpty() else ""

    fun activeKey(): ShortLineKey? = failover.activeKey()

    /** 生效的 TvBoxSite 列表（运行时并入 `TvBoxConfig.sites`；`manualOnly` + 不进自动选源）。未接入 / 未配置的线路不注册。 */
    fun sites(): List<TvBoxSite> = ShortLineKey.ALL.filter { sourceAvailable(it) }
        .map { key ->
            TvBoxSite(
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

    /** 手动选择某条红果线路为偏好（面板 OK）：立即持久化。 */
    fun selectPreferred(key: ShortLineKey) {
        failover.selectPreferred(key)
        runCatching { prefs?.edit()?.putString(PREF_PREFERRED, failover.preferred.key)?.apply() }
    }

    /** 本地短剧条目 id → MediaItem（播放页恢复 / 非海报墙进入时按远端 id 重新取详情）。 */
    suspend fun detailItem(itemId: String): MediaItem? {
        val origin = ShortLineKey.fromKey(itemId.removePrefix("sl:").substringBefore('|')) ?: return null
        val remoteId = ShortLineProtocol.decodeRemoteId(itemId) ?: return null
        val source = sourceFor(origin) ?: activeKey()?.let { sourceFor(it) } ?: return null
        val detail = runCatching { source.detail(remoteId) }.getOrNull() ?: return null
        return ShortDramaRoute.toMediaItem(
            origin,
            ShortLineItem(id = remoteId, title = detail.title, cover = detail.cover, episodes = detail.episodes.size),
        )
    }

    /** 自建线路地址变更：写配置并清该线路状态（退避 / 失败计数），下次探测定胜负。 */
    fun updateBaseUrl(key: ShortLineKey, baseUrl: String) {
        configStore.put(key, baseUrl)
        if (configStore.baseUrl(key) != baseUrl.trim().trimEnd('/')) return
        failover.resetLine(key)
    }

    /** 串行探测互备链：命中第一条通过的线路即停（后续备用保留缓存态）。返回当前生效线路。 */
    suspend fun probeChain(keyword: String = "短剧"): ShortLineKey? {
        for (key in failover.probeCandidates()) {
            val source = sourceFor(key) ?: continue
            val result = ShortLineProbe.run(source, keyword, clock)
            if (result.ok) {
                failover.onProbeSuccess(key)
                Log.i(TAG, "[shortline] probe line=${key.key} ok durationMs=${result.durationMs}")
                return failover.activeKey()
            }
            failover.onLineFailure(key)
            Log.i(TAG, "[shortline] probe line=${key.key} fail reason=${result.reason} durationMs=${result.durationMs}")
        }
        return failover.activeKey()
    }

    /** 起播期切换：委派给 [ShortLinePlayBridge]（可单测的纯逻辑）。 */
    suspend fun play(rawId: String, fallbackEpisode: Int = 1): Pair<ShortLinePlay, ShortLineKey> =
        ShortLinePlayBridge(failover, ::sourceFor, clock) { Log.i(TAG, it) }.play(rawId, fallbackEpisode)

    private fun loadHealth(): Map<ShortLineKey, ShortLineHealth> {
        val raw = prefs?.getString(PREF_HEALTH, null) ?: return emptyMap()
        return runCatching {
            val root = Json.parseObject(raw)
            Json.row(root["lines"]).mapNotNull { (k, v) ->
                val key = ShortLineKey.fromKey(k) ?: return@mapNotNull null
                val row = Json.row(v)
                key to ShortLineHealth(
                    status = runCatching { ShortLineStatus.valueOf(Json.text(row["status"]).orEmpty()) }
                        .getOrDefault(ShortLineStatus.STANDBY)
                        .let { if (it == ShortLineStatus.ACTIVE || it == ShortLineStatus.PROBING) ShortLineStatus.STANDBY else it },
                    failures = (row["failures"] as? Number)?.toInt() ?: 0,
                    unavailableCount = (row["unavailableCount"] as? Number)?.toInt() ?: 0,
                    backoffUntil = (row["backoffUntil"] as? Number)?.toLong() ?: 0L,
                    checkedAt = (row["checkedAt"] as? Number)?.toLong() ?: 0L,
                )
            }.toMap()
        }.getOrDefault(emptyMap())
    }

    private fun saveHealth(health: Map<ShortLineKey, ShortLineHealth>) {
        val p = prefs ?: return
        val lines = health.mapValues { (_, h) ->
            mapOf(
                "status" to h.status.name,
                "failures" to h.failures,
                "unavailableCount" to h.unavailableCount,
                "backoffUntil" to h.backoffUntil,
                "checkedAt" to h.checkedAt,
            )
        }
        runCatching { p.edit().putString(PREF_HEALTH, Json.stringify(mapOf("lines" to lines))).apply() }
    }

    private companion object {
        const val TAG = "PandaTV"
        const val PREF_HEALTH = "shortline_health_v1"
        const val PREF_PREFERRED = "shortline_preferred_v1"
    }
}
