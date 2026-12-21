package app.panda.tv.tvbox

import app.panda.tv.model.Json
import app.panda.tv.storage.writeAtomic
import java.io.File

/**
 * 一次源体检的结果。`key` 为 `tvbox:<TvBoxSite.key>`，与播放源的 sourceKey 对齐。
 * 6 小时内有效，过期视为 UNKNOWN（未检测）。
 */
data class SiteHealth(
    val key: String,
    val state: State,
    val latencyMs: Int? = null,
    val checkedAt: Long = 0L,
    val detail: String = "",
    val failKind: FailKind? = null,
) {
    enum class State(val label: String) {
        OK("可用"),
        SLOW("慢"),
        DEAD("失效"),
        UNKNOWN("未检测"),
    }

    enum class FailKind(val label: String) {
        TIMEOUT("超时"),
        HTTP_4XX("拒绝访问"),
        HTTP_5XX("服务器错误"),
        BAD_PAYLOAD("无有效返回"),
        PLUGIN_FAIL("插件不可用"),
        JS_ERROR("脚本错误"),
        UNREACHABLE("无法连接"),
    }

    fun isFresh(now: Long = System.currentTimeMillis()): Boolean =
        state != State.UNKNOWN && checkedAt > 0 && now - checkedAt <= TTL_MS

    companion object {
        const val TTL_MS = 6 * 60 * 60 * 1000L
        const val SLOW_MS = 2_500
        const val MAX_ENTRIES = 2000

        /** 排序权重分档：OK（按延迟）→ UNKNOWN → SLOW → DEAD；DEAD 只在其余都失败后才会被尝试。 */
        const val UNKNOWN_ORDER = 1_000_000L
        const val SLOW_ORDER = 2_000_000L
        const val DEAD_ORDER = 3_000_000L

        fun weight(state: State, latencyMs: Int?): Long = when (state) {
            State.OK -> (latencyMs ?: 0).toLong().coerceIn(0L, 999_999L)
            State.UNKNOWN -> UNKNOWN_ORDER
            State.SLOW -> SLOW_ORDER + (latencyMs ?: 0).toLong().coerceIn(0L, 999_999L)
            State.DEAD -> DEAD_ORDER
        }
    }
}

/** 持久化到 `tvbox-source-health.json`，最多保留最近 2000 条，供排序与 UI 展示。 */
class TvBoxHealthStore(
    private val file: File,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val listeners = ArrayList<() -> Unit>()
    private var entries: Map<String, SiteHealth> = load()

    fun get(key: String): SiteHealth? = synchronized(lock) { entries[key]?.takeIf { it.isFresh(clock()) } }

    /** 不过期过滤（调试/统计用）。 */
    fun getRaw(key: String): SiteHealth? = synchronized(lock) { entries[key] }

    fun all(): Map<String, SiteHealth> = synchronized(lock) { entries }

    fun fresh(now: Long = clock()): Map<String, SiteHealth> = synchronized(lock) { entries.filterValues { it.isFresh(now) } }

    /** 排序键；无记录或已过 6 小时返回 null（调用方按 UNKNOWN 处理）。 */
    fun sortKeyIfFresh(key: String, now: Long = clock()): Long? {
        val health = synchronized(lock) { entries[key] } ?: return null
        return if (health.isFresh(now)) SiteHealth.weight(health.state, health.latencyMs) else null
    }

    fun subscribe(listener: () -> Unit): () -> Unit {
        synchronized(lock) { listeners.add(listener) }
        return { synchronized(lock) { listeners.remove(listener) } }
    }

    fun put(result: SiteHealth) = putAll(listOf(result))

    fun putAll(results: List<SiteHealth>) {
        if (results.isEmpty()) return
        val targets: List<() -> Unit>
        val now = clock()
        synchronized(lock) {
            val updated = entries.toMutableMap()
            for (result in results) updated[result.key] = result.copy(checkedAt = if (result.checkedAt > 0) result.checkedAt else now)
            val trimmed = if (updated.size > SiteHealth.MAX_ENTRIES) {
                updated.entries.sortedByDescending { it.value.checkedAt }.take(SiteHealth.MAX_ENTRIES).associate { it.key to it.value }
            } else updated
            entries = trimmed
            persistLocked(trimmed)
            targets = listeners.toList()
        }
        for (target in targets) target()
    }

    fun clear(key: String) {
        val targets: List<() -> Unit>
        synchronized(lock) {
            if (key !in entries) return
            val next = entries - key
            entries = next
            persistLocked(next)
            targets = listeners.toList()
        }
        for (target in targets) target()
    }

    fun clearAll() {
        val targets: List<() -> Unit>
        synchronized(lock) {
            if (entries.isEmpty()) return
            entries = emptyMap()
            persistLocked(entries)
            targets = listeners.toList()
        }
        for (target in targets) target()
    }

    private fun load(): Map<String, SiteHealth> {
        if (!file.exists()) return emptyMap()
        return try {
            val root = Json.parseObject(file.readText(Charsets.UTF_8))
            val out = LinkedHashMap<String, SiteHealth>()
            for (raw in Json.list(root["entries"])) {
                val row = Json.row(raw)
                val key = Json.text(row["key"]) ?: continue
                val state = runCatching { SiteHealth.State.valueOf(Json.text(row["state"]).orEmpty()) }.getOrNull() ?: continue
                val failKind = Json.text(row["failKind"])?.let { name -> runCatching { SiteHealth.FailKind.valueOf(name) }.getOrNull() }
                out[key] = SiteHealth(
                    key = key,
                    state = state,
                    latencyMs = (row["latencyMs"] as? Number)?.toInt(),
                    checkedAt = (row["checkedAt"] as? Number)?.toLong() ?: 0L,
                    detail = Json.text(row["detail"]).orEmpty(),
                    failKind = failKind,
                )
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun persistLocked(map: Map<String, SiteHealth>) {
        val payload = linkedMapOf<String, Any?>(
            "entries" to map.values.map { health ->
                linkedMapOf<String, Any?>(
                    "key" to health.key,
                    "state" to health.state.name,
                    "latencyMs" to health.latencyMs,
                    "checkedAt" to health.checkedAt,
                    "detail" to health.detail,
                    "failKind" to health.failKind?.name,
                )
            },
        )
        writeAtomic(file, Json.stringify(payload).toByteArray(Charsets.UTF_8))
    }
}
