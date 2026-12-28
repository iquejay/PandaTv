package app.panda.tv.tvbox

/**
 * 同片多版本折叠（S3 §4.11.3，默认关闭）。
 *
 * 同片公开分享常有多条不同后缀（4K / 1080P / 杜比视界…）：开启折叠后按「清洗片名 + 年份」聚合，
 * 代表卡显示最高分版本，标题后缀「· N 个分享版本」；确认键仍走最高分版本，菜单键展开版本列表。
 * 排序结果由调用方传入（已按当前排序规则有序），组内顺序保持不变。
 */
object ShareFold {

    data class Group(
        val key: String,
        val title: String,
        val year: Int?,
        val hits: List<MediaHit>,
    ) {
        /** 最高分（有序列表首项）版本。 */
        val best: MediaHit get() = hits.first()
        val count: Int get() = hits.size
        val label: String
            get() = buildString {
                append(title)
                if (year != null) append(" (").append(year).append(")")
                append(" · ").append(count).append(" 个分享版本")
            }
    }

    fun keyOf(hit: MediaHit): String {
        val clean = QuarkNameNormalizer.cleanTitle(hit.title).ifBlank { hit.title }.trim().lowercase()
        return clean + "|" + (QuarkNameNormalizer.yearOf(hit.title)?.toString() ?: "")
    }

    /** 按 key 折叠，组的先后按首次出现（即最高分版本在前的顺序），组内保持原顺序。 */
    fun group(sortedHits: List<MediaHit>): List<Group> {
        val buckets = LinkedHashMap<String, MutableList<MediaHit>>()
        for (hit in sortedHits) buckets.getOrPut(keyOf(hit)) { ArrayList() }.add(hit)
        return buckets.map { (key, list) ->
            val first = list.first()
            Group(
                key = key,
                title = QuarkNameNormalizer.cleanTitle(first.title).ifBlank { first.title },
                year = QuarkNameNormalizer.yearOf(first.title),
                hits = list,
            )
        }
    }
}
