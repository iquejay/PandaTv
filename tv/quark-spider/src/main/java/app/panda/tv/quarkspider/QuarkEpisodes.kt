package app.panda.tv.quarkspider

/**
 * 网盘剧集聚合（插件内自带一份，规则与 App 的 QuarkEpisodeParser 对齐）。
 *
 * 兼容真实网盘命名：
 *  - 连集：`来自星星的你 - S01E01E02 - 第1-2集.mkv`
 *  - 单集：`S01E21`、`第21集`、`Ep03`、`01.mkv`
 *  - 综艺：`第1期上：…`、`2026.12.06.第9期下：…`、`第4期还有加更：…`、`第9期超前彩蛋：…`
 * 同一期多个版本（上/下/加更/彩蛋）各算一条，按集号+版本时序重排为连续 1..N。
 */
internal object QuarkEpisodes {

    const val MAX_EPISODES = 100

    class File(val fid: String, val name: String, val dir: Boolean, val size: Long)

    class Entry(val number: Int, val label: String, val main: Boolean, val file: File)

    class Group(val title: String, val entries: List<Entry>)

    private class Parsed(val number: Int, val order: Int, val label: String, val markerStart: Int, val main: Boolean)

    private val rxSxxExx = Regex("S\\d{1,2}\\s*E(\\d{1,3})(?:\\s*[-~]?\\s*E?(\\d{1,3}))?", RegexOption.IGNORE_CASE)
    private val rxChineseRange = Regex("第\\s*(\\d{1,3})\\s*[-~至到]\\s*(\\d{1,3})\\s*([集期])")
    private val rxChinese = Regex("第\\s*(\\d{1,3})\\s*([集期])")
    private val rxQualifier = Regex("^[\\s:：·_\\-]*((?:还有)?加更|超前彩蛋|精彩彩蛋|彩蛋|完整版|纯享版|未播|花絮|[上中下])")
    private val rxSpecial = Regex("(先导片|先导|序章|番外)")
    private val rxEp = Regex("(?:^|[^A-Za-z])[Ee]p?[ _-]?(\\d{1,3})")
    private val rxBracketNum = Regex("(?:^|[\\s\\[\\(【_.-])(\\d{1,3})(?:$|[\\s\\]\\)】_.-])")
    private val rxDate = Regex("\\d{4}[.\\-_/年]\\d{1,2}[.\\-_/月]\\d{1,2}日?")

    private val videoExt = Regex("\\.(mp4|mkv|avi|mov|m4v|ts|flv|wmv|mpg|mpeg|rmvb|webm|iso)$", RegexOption.IGNORE_CASE)

    fun isVideoName(name: String): Boolean = videoExt.containsMatchIn(name)

    private fun qualifierOrder(q: String): Int = when {
        q.contains("超前") || q.contains("彩蛋") -> 0
        q == "上" -> 1
        q == "中" -> 2
        q == "下" -> 3
        q.contains("完整") || q.contains("纯享") -> 4
        q.contains("还有加更") -> 6
        q.contains("加更") -> 5
        else -> 7
    }

    private fun parse(name: String): Parsed? {
        val base = name.substringBeforeLast('.', name).trim()

        rxSxxExx.find(name)?.let { m ->
            val a = m.groupValues[1].toInt()
            val b = m.groupValues[2].toIntOrNull()
            val label = if (b != null && b > a) "第${a}-${b}集" else "第${a}集"
            return Parsed(a, 0, label, m.range.first, main = true)
        }
        rxChineseRange.find(name)?.let { m ->
            val a = m.groupValues[1].toInt()
            val b = m.groupValues[2].toInt()
            val u = m.groupValues[3]
            val label = if (b > a) "第${a}-${b}$u" else "第${a}$u"
            return Parsed(a, 0, label, m.range.first, main = true)
        }
        rxChinese.find(name)?.let { m ->
            val n = m.groupValues[1].toInt()
            val unit = m.groupValues[2]
            val tail = name.substring(m.range.last + 1)
            val q = rxQualifier.find(tail)?.groupValues?.get(1)?.trim().orEmpty()
            val isMain = q.isEmpty() || q == "上" || q == "中" || q == "下"
            return Parsed(n, qualifierOrder(q), "第${n}${unit}${q}", m.range.first, main = isMain)
        }
        rxSpecial.find(name)?.let { m ->
            val rest = name.substring(m.range.last + 1).trimStart()
            val q = when {
                rest.startsWith("上") -> "上"
                rest.startsWith("下") -> "下"
                else -> ""
            }
            return Parsed(0, if (q == "下") 1 else 0, m.groupValues[1] + q, m.range.first, main = false)
        }
        rxEp.find(name)?.let { m ->
            val n = m.groupValues[1].toIntOrNull()
            if (n != null && n in 1..999) return Parsed(n, 0, "第${n}集", m.range.first, main = true)
        }
        if (base.matches(Regex("\\d{1,3}"))) {
            val n = base.toIntOrNull()
            if (n != null && n >= 1) return Parsed(n, 0, "第${n}集", 0, main = true)
        }
        rxBracketNum.findAll(base).firstOrNull { m ->
            val n = m.groupValues[1].toIntOrNull()
            n != null && n in 1..999 && n !in 1900..2099
        }?.let { m ->
            val n = m.groupValues[1].toInt()
            return Parsed(n, 0, "第${n}集", m.range.first, main = true)
        }
        return null
    }

    /** 至少 2 个可识别条目才返回分组；返回的集号重排为连续 1..N，label 用于展示。 */
    fun group(files: List<File>, fallbackTitle: String = ""): Group? {
        val parsed = files.mapNotNull { f ->
            if (f.dir) return@mapNotNull null
            val p = parse(f.name) ?: return@mapNotNull null
            p to f
        }
        if (parsed.size < 2) return null
        val sorted = parsed.sortedWith(compareBy({ it.first.number }, { it.first.order }, { it.second.name }))
        val dedup = LinkedHashMap<String, Pair<Parsed, File>>()
        for (t in sorted) {
            val key = t.first.number.toString() + "#" + t.first.order
            val old = dedup[key]
            if (old == null || t.second.size > old.second.size) dedup[key] = t
        }
        val picked = dedup.values.take(MAX_EPISODES)
        if (picked.size < 2) return null
        val entries = picked.mapIndexed { i, (p, f) -> Entry(number = i + 1, label = p.label, main = p.main, file = f) }
        return Group(deriveTitle(picked.map { it.first.markerStart to it.second.name }, fallbackTitle), entries)
    }

    private fun deriveTitle(items: List<Pair<Int, String>>, fallback: String): String {
        for ((start, name) in items) {
            if (start <= 0) continue
            val t = cleanTitle(name.substring(0, start))
            if (t.isNotEmpty()) return t
        }
        return cleanTitle(fallback).ifEmpty { "剧集" }
    }

    private fun cleanTitle(raw: String): String {
        var s = rxDate.replace(raw, " ")
        s = s.replace(Regex("[\\[\\]()【】《》\\-_.:：,，、\\s]+"), " ").trim()
        return if (s.length < 2 || s.all { it.isDigit() }) "" else s
    }
}
