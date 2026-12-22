package app.panda.tv.tvbox

import app.panda.tv.model.Json
import app.panda.tv.storage.writeAtomic
import java.io.File

/**
 * 详情页「夸克网盘 · 转存并播放」的本地转存记录。
 *
 * 为什么要持久化：转存后的分享目录常被资源方改名（拆字/谐音，如「H又欠印Lai龍岁…」），
 * 靠剧名回扫网盘根目录匹配不上；而转存任务返回的顶层 fid 是准确的。
 * 记下 `topFid + 是否目录`，下次进详情页直接按 fid 读网盘，不再重复让用户转存。
 *
 * 独立文件（本 fork 新增，零上游冲突），存于 `quark-transfers.json`，按豆瓣条目 id 索引。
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
    )

    private val lock = Any()
    private var records: Map<String, Record> = load()

    fun get(itemId: String): Record? = synchronized(lock) { records[itemId] }

    fun put(record: Record) {
        if (record.itemId.isBlank() || record.topFid.isBlank()) return
        synchronized(lock) {
            val next = records + (record.itemId to record)
            persist(next)
            records = next
        }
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
                )
            }
        }.toMap()
    }.getOrDefault(emptyMap())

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
            )
        }
        val bytes = Json.stringify(mapOf("version" to 1, "records" to rows)).toByteArray(Charsets.UTF_8)
        file.parentFile?.mkdirs()
        writeAtomic(file, bytes)
    }
}
