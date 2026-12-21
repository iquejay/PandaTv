package app.panda.tv.tvbox

import app.panda.tv.model.Json
import app.panda.tv.storage.writeAtomic
import java.io.File

/**
 * 单个源的治理开关（键为 TvBoxSite.key，如 `routeId:siteKey` 或内置 `quark`）。
 * - `disabled`：该源不进候选/搜索（配置保留，可随时启用）。
 * - `disabledReason`：`manual` 用户手动禁用 / `dead` 体检连续失败自动禁用 / `removed` 墓碑。
 * - `deadStreak`：连续体检失败次数，成功即清零。
 *
 * 与体检结果（TvBoxHealthStore）分开持久化：这里是长期开关，体检只提供 DEAD 信号。
 */
data class SiteOverride(
    val disabled: Boolean = false,
    val disabledReason: String? = null,
    val deadStreak: Int = 0,
    val name: String = "",
    val updatedAt: Long = 0L,
) {
    val removed: Boolean get() = disabledReason == REASON_REMOVED

    companion object {
        const val REASON_MANUAL = "manual"
        const val REASON_DEAD = "dead"
        const val REASON_REMOVED = "removed"
        const val AUTO_DISABLE_STREAK = 2
    }
}

/**
 * 持久化到 `tvbox-source-overrides.json`：
 * 自动失效禁用（连续 2 次 DEAD）、手动禁用/启用、移除墓碑（重新导入/整仓更新不复活）与恢复。
 */
class SourceOverridesStore(private val file: File) {
    private val lock = Any()
    private val listeners = ArrayList<() -> Unit>()
    private var entries: Map<String, SiteOverride> = load()

    fun get(): Map<String, SiteOverride> = synchronized(lock) { entries }

    fun get(key: String): SiteOverride? = synchronized(lock) { entries[key] }

    fun subscribe(listener: () -> Unit): () -> Unit {
        synchronized(lock) { listeners.add(listener) }
        return { synchronized(lock) { listeners.remove(listener) } }
    }

    /** 是否被禁用（手动或自动失效）——含移除，统一用于从配置/候选中剔除。 */
    fun isExcluded(key: String): Boolean = synchronized(lock) { entries[key]?.disabled == true }

    fun isRemoved(key: String): Boolean = synchronized(lock) { entries[key]?.removed == true }

    /** 手动启用：清掉禁用/失效标记并重新计数（不用于恢复墓碑，恢复走 [restore]）。 */
    fun setEnabled(key: String, name: String, enabled: Boolean, now: Long = System.currentTimeMillis()): Map<String, SiteOverride> =
        mutate { map ->
            val old = map[key]
            if (enabled) {
                if (old == null || old.removed) return@mutate map
                map - key
            } else {
                if (old?.removed == true) return@mutate map
                if (old?.disabled == true && old.disabledReason == SiteOverride.REASON_MANUAL) return@mutate map
                map + (key to SiteOverride(
                    disabled = true,
                    disabledReason = SiteOverride.REASON_MANUAL,
                    deadStreak = old?.deadStreak ?: 0,
                    name = name.ifBlank { old?.name.orEmpty() },
                    updatedAt = now,
                ))
            }
        }

    /**
     * 记录一次体检失败：连续 [SiteOverride.AUTO_DISABLE_STREAK] 次 DEAD 自动禁用（reason=dead）。
     * 返回本次是否「新触发」自动禁用。已移除的源（墓碑）不参与自动复活/改写。
     */
    fun recordDead(key: String, name: String, now: Long = System.currentTimeMillis()): Boolean {
        var autoDisabled = false
        mutate { map ->
            val old = map[key]
            if (old?.removed == true) return@mutate map
            val streak = (old?.deadStreak ?: 0) + 1
            val cleanName = name.ifBlank { old?.name.orEmpty() }
            // 手动禁用期间体检失败只累计次数，原因保持 manual。
            if (old?.disabled == true && old.disabledReason == SiteOverride.REASON_MANUAL) {
                return@mutate map + (key to old.copy(deadStreak = streak, name = cleanName, updatedAt = now))
            }
            if (streak >= SiteOverride.AUTO_DISABLE_STREAK) {
                autoDisabled = old?.disabled != true || old.disabledReason != SiteOverride.REASON_DEAD
                return@mutate map + (key to SiteOverride(
                    disabled = true,
                    disabledReason = SiteOverride.REASON_DEAD,
                    deadStreak = streak,
                    name = cleanName,
                    updatedAt = now,
                ))
            }
            map + (key to SiteOverride(
                disabled = old?.disabled ?: false,
                disabledReason = old?.disabledReason,
                deadStreak = streak,
                name = cleanName,
                updatedAt = now,
            ))
        }
        return autoDisabled
    }

    /** 体检成功：清零连续失败；已自动禁用的站点保持禁用（不自动复活），等用户点「启用」。 */
    fun recordAlive(key: String, name: String) {
        mutate { map ->
            val old = map[key] ?: return@mutate map
            if (old.removed) return@mutate map
            if (old.deadStreak == 0 && old.name == name) return@mutate map
            map + (key to old.copy(deadStreak = 0, name = name.ifBlank { old.name }))
        }
    }

    /** 移除：记墓碑（reason=removed），整仓重新导入时不复活。 */
    fun remove(key: String, name: String, now: Long = System.currentTimeMillis()): Map<String, SiteOverride> =
        mutate { map ->
            map + (key to SiteOverride(
                disabled = true,
                disabledReason = SiteOverride.REASON_REMOVED,
                name = name,
                updatedAt = now,
            ))
        }

    /** 恢复已移除的源（清墓碑）。 */
    fun restore(key: String): Map<String, SiteOverride> = mutate { map -> if (key in map) map - key else map }

    /** 彻底清除已移除的源（清空所有墓碑）。 */
    fun purgeRemoved(): Map<String, SiteOverride> = mutate { map -> map.filterValues { !it.removed } }

    private inline fun mutate(crossinline change: (Map<String, SiteOverride>) -> Map<String, SiteOverride>): Map<String, SiteOverride> {
        val targets: List<() -> Unit>
        val next: Map<String, SiteOverride>
        synchronized(lock) {
            next = change(entries)
            if (next == entries) return entries
            persistLocked(next)
            entries = next
            targets = listeners.toList()
        }
        for (target in targets) target()
        return next
    }

    private fun load(): Map<String, SiteOverride> {
        if (!file.exists()) return emptyMap()
        return try {
            val root = Json.parseObject(file.readText(Charsets.UTF_8))
            val sites = root["sites"] as? Map<*, *> ?: return emptyMap()
            val out = LinkedHashMap<String, SiteOverride>()
            for ((rawKey, rawValue) in sites) {
                val key = rawKey as? String ?: continue
                val row = Json.row(rawValue) ?: continue
                out[key] = SiteOverride(
                    disabled = row["disabled"] as? Boolean ?: false,
                    disabledReason = Json.text(row["disabledReason"]),
                    deadStreak = (row["deadStreak"] as? Number)?.toInt() ?: 0,
                    name = Json.text(row["name"]).orEmpty(),
                    updatedAt = (row["updatedAt"] as? Number)?.toLong() ?: 0L,
                )
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun persistLocked(map: Map<String, SiteOverride>) {
        val payload = linkedMapOf<String, Any?>(
            "sites" to map.mapValues { (_, value) ->
                linkedMapOf<String, Any?>(
                    "disabled" to value.disabled,
                    "disabledReason" to value.disabledReason,
                    "deadStreak" to value.deadStreak,
                    "name" to value.name,
                    "updatedAt" to value.updatedAt,
                )
            },
        )
        writeAtomic(file, Json.stringify(payload).toByteArray(Charsets.UTF_8))
    }
}
