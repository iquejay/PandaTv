package app.panda.tv.tvbox

import app.panda.tv.model.Playback

/**
 * 网盘剧集解析：从同目录文件里识别集号并聚合成剧集。
 * 独立文件，纯逻辑，零上游冲突。
 *
 * 兼容真实网盘命名（不要求唯一固定格式）：
 *  - 连集：`来自星星的你 - S01E01E02 - 第1-2集.mkv`（一文件两集）
 *  - 单集：`S01E21`、`第21集`、`Ep03`、`01.mkv`
 *  - 综艺：`第1期上：…`、`2026.12.06.第9期下：…`、`第4期还有加更：…`、`第9期超前彩蛋：…`
 *  - 无编号：`先导片上：…`、`先导片下：…`
 * 同一期出现多个版本（上/下/加更/还有加更/超前彩蛋）时各算一条，并按时序排好。
 */
object QuarkEpisodeParser {

    /** 聚合上限，避免预取过多直链。 */
    const val MAX_EPISODES = 100

    /** number 为聚合后重排的连续序号（1..N），label 为按原文件名提炼的短标签（如"第1-2集"/"第9期下"）。 */
    data class Entry(val number: Int, val label: String, val main: Boolean, val file: QuarkShareKit.QuarkFile)
    data class EpisodeGroup(val title: String, val episodes: List<Entry>)

    /** 一集的候选直链（已按清晰度排序）。main=true 为正片（第N期上/下等），false 为衍生（先导片/加更/彩蛋/花絮等）。 */
    data class EpisodePlaybacks(
        val number: Int,
        val label: String,
        val fid: String,
        val title: String,
        val historyId: String,
        val playbacks: List<Playback>,
        val main: Boolean = true,
    )

    private data class Parsed(val number: Int, val order: Int, val label: String, val markerStart: Int, val main: Boolean)

    // S01E01 / S01E01E02 / S01E01-E02
    private val rxSxxExx = Regex("S\\d{1,2}\\s*E(\\d{1,3})(?:\\s*[-~]?\\s*E?(\\d{1,3}))?", RegexOption.IGNORE_CASE)
    // 第1-2集 / 第1~2期
    private val rxChineseRange = Regex("第\\s*(\\d{1,3})\\s*[-~至到]\\s*(\\d{1,3})\\s*([集期])")
    // 第01集 / 第03期
    private val rxChinese = Regex("第\\s*(\\d{1,3})\\s*([集期])")
    // 紧跟集号后面的版本限定词
    private val rxQualifier = Regex("^[\\s:：·_\\-]*((?:还有)?加更|超前彩蛋|精彩彩蛋|彩蛋|完整版|纯享版|未播|花絮|[上中下])")
    // 无编号特殊集
    private val rxSpecial = Regex("(先导片|先导|序章|番外)")
    // Ep03 / E04
    private val rxEp = Regex("(?:^|[^A-Za-z])[Ee]p?[ _-]?(\\d{1,3})")
    // 被分隔符/括号包围的 1-3 位数字（如 [01].mkv、-05-），排除年份(4位)/分辨率
    private val rxBracketNum = Regex("(?:^|[\\s\\[\\(【_.-])(\\d{1,3})(?:$|[\\s\\]\\)】_.-])")
    private val rxDate = Regex("\\d{4}[.\\-_/年]\\d{1,2}[.\\-_/月]\\d{1,2}日?")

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

    /** 从文件名解析集信息；失败返回 null（会被当普通单视频）。 */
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
            // 带「上/中/下」或无限定语的是正片；加更/彩蛋/花絮/纯享等算衍生。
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

    /**
     * 按目录内文件聚合成剧集，至少 2 个可识别条目才返回；超过 MAX_EPISODES 截断。
     * 返回的集号重排为 1..N（连续），展示用 label；只有 1 个或无法解析返回 null（走单视频路径，零回归）。
     */
    fun group(files: List<QuarkShareKit.QuarkFile>, fallbackTitle: String = ""): EpisodeGroup? {
        val parsed = files.mapNotNull { f ->
            if (f.dir) return@mapNotNull null
            val p = parse(f.name) ?: return@mapNotNull null
            p to f
        }
        if (parsed.size < 2) return null

        // 先按 (原集号, 版本时序, 名称) 排序；同集同版本重复文件只留体积最大的
        val sorted = parsed.sortedWith(
            compareBy({ it.first.number }, { it.first.order }, { it.second.name }),
        )
        val dedup = LinkedHashMap<String, Pair<Parsed, QuarkShareKit.QuarkFile>>()
        for (t in sorted) {
            val key = t.first.number.toString() + "#" + t.first.order
            val old = dedup[key]
            if (old == null || t.second.size > old.second.size) dedup[key] = t
        }
        val picked = dedup.values.take(MAX_EPISODES)
        if (picked.size < 2) return null

        val entries = picked.mapIndexed { i, (p, f) -> Entry(number = i + 1, label = p.label, main = p.main, file = f) }
        val title = deriveTitle(picked.map { it.first.markerStart to it.second.name }, fallbackTitle)
        return EpisodeGroup(title, entries)
    }

    /** 从文件名的"剧名前缀"推出剧集名；推不出就用目录名兜底。 */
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
        // 纯数字页码之类不算剧名
        return if (s.length < 2 || s.all { it.isDigit() }) "" else s
    }
}
