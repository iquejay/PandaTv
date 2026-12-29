package app.panda.tv.tvbox

import app.panda.tv.model.Json
import app.panda.tv.storage.writeAtomic
import java.io.File

/**
 * 夸克转存记录（§3.4）：`files/quark-transfers.json`。
 *
 * 键为条目 id（豆瓣 `db-` 条目或分享搜索的 `share:` / 标题键），值为转存顶层 fid 与是否目录。
 * 转存后的目录常被资源方改名，靠剧名回扫匹配不上，但转存任务返回的顶层 fid 是准确的。
 * 失效（网盘里已删）由调用方 `remove`；文件读取异常时保留内存旧值、不删文件。
 */
class QuarkTransferStore(private val file: File) {

    data class Record(
        val itemId: String,
        val itemTitle: String = "",
        val savedName: String = "",
        val topFid: String = "",
        val isDir: Boolean = true,
        val hitId: String? = null,
        val hitTitle: String? = null,
        val savedAt: Long = 0L,
        /** 转存落点分类（`PandaTV转存/<分类>`），用于短剧页等按分类筛转存记录；旧记录为空串。 */
        val category: String = "",
    )

    private val lock = Any()
    private var records: Map<String, Record> = load()

    fun get(itemId: String): Record? = synchronized(lock) { records[itemId] }

    fun all(): List<Record> = synchronized(lock) { records.values.toList() }

    /** 写入记录；转存记录（savedAt > 0）超过上限时按 FIFO 淘汰最旧的，返回被淘汰的记录（没有则 null）。 */
    fun put(record: Record): Record? {
        if (record.itemId.isBlank() || record.topFid.isBlank()) return null
        var evicted: Record? = null
        synchronized(lock) {
            var next = records + (record.itemId to record)
            val saved = next.values.filter { it.savedAt > 0L }.sortedBy { it.savedAt }
            if (saved.size > MAX_TRANSFERS) {
                val drop = saved.take(saved.size - MAX_TRANSFERS)
                evicted = drop.lastOrNull()
                next = next - drop.map { it.itemId }.toSet()
            }
            persist(next)
            records = next
        }
        return evicted
    }

    fun remove(itemId: String) {
        synchronized(lock) {
            if (itemId !in records) return
            val next = records - itemId
            persist(next)
            records = next
        }
    }

    private fun load(): Map<String, Record> = runCatching {
        if (!file.isFile) return emptyMap()
        val root = Json.parseObject(file.readText(Charsets.UTF_8))
        val rows = Json.row(root["records"])
        rows.mapNotNull { (id, raw) ->
            val row = Json.row(raw)
            val topFid = Json.text(row["topFid"]) ?: return@mapNotNull null
            id.takeIf { it.isNotBlank() }?.let { key ->
                key to Record(
                    itemId = key,
                    itemTitle = Json.text(row["itemTitle"]).orEmpty(),
                    savedName = Json.text(row["savedName"]).orEmpty(),
                    topFid = topFid,
                    isDir = row["isDir"] != false,
                    hitId = Json.text(row["hitId"]),
                    hitTitle = Json.text(row["hitTitle"]),
                    savedAt = (row["savedAt"] as? Number)?.toLong() ?: 0L,
                    category = Json.text(row["category"]).orEmpty().ifBlank {
                        // 旧记录无分类字段时按标题惰性重判，避免迁移文件；不请求网络。
                        listOf(Json.text(row["hitTitle"]), Json.text(row["savedName"]), Json.text(row["itemTitle"]))
                            .firstOrNull { !it.isNullOrBlank() }
                            ?.let { QuarkSaveLayout.categoryForTitle(it) }
                            .orEmpty()
                    },
                )
            }
        }.toMap()
    }.getOrDefault(emptyMap())

    companion object {
        /** 已转存记录容量上限（§4.11.3）：超出后 FIFO 清理本机记录（不删网盘文件）。 */
        const val MAX_TRANSFERS = 50
    }

    private fun persist(next: Map<String, Record>) {
        val rows = next.mapValues { (_, r) ->
            mapOf(
                "itemTitle" to r.itemTitle,
                "savedName" to r.savedName,
                "topFid" to r.topFid,
                "isDir" to r.isDir,
                "hitId" to r.hitId,
                "hitTitle" to r.hitTitle,
                "savedAt" to r.savedAt,
                "category" to r.category,
            )
        }
        val bytes = Json.stringify(mapOf("version" to 1, "records" to rows)).toByteArray(Charsets.UTF_8)
        runCatching {
            file.parentFile?.mkdirs()
            writeAtomic(file, bytes)
        }
    }
}
