package app.panda.tv.tvbox

import app.panda.tv.model.Playback

/**
 * 网盘剧集解析：从同目录文件里识别集号并聚合成剧集。
 * 独立文件，纯逻辑，零上游冲突。
 */
object QuarkEpisodeParser {

    /** 聚合上限，避免预取过多直链。 */
    const val MAX_EPISODES = 100

    data class Entry(val number: Int, val file: QuarkShareKit.QuarkFile)
    data class EpisodeGroup(val title: String, val episodes: List<Entry>)

    /** 一集的候选直链（已按清晰度排序）。 */
    data class EpisodePlaybacks(
        val number: Int,
        val title: String,
        val historyId: String,
        val playbacks: List<Playback>,
    )

    private val rxSxxExx = Regex("S\\d{1,2}E(\\d{1,3})", RegexOption.IGNORE_CASE)
    // 第01集 / 第03期（效果图里的综艺用"期"）
    private val rxChinese = Regex("第\\s*(\\d{1,3})\\s*[集期]")
    private val rxEp = Regex("[Ee]p?[ _-]?(\\d{1,3})")
    // 被分隔符/括号包围的 1-3 位数字（如 [01].mkv、01.mkv、-05-），排除年份(4位)/分辨率
    private val rxBracketNum = Regex("(?:^|[\\s\\[\\(【_.-])(\\d{1,3})(?:$|[\\s\\]\\)】_.-])")

    /** 从文件名解析集号；失败返回 null。 */
    fun parseEpisode(name: String): Int? {
        rxSxxExx.find(name)?.let { return it.groupValues[1].toIntOrNull() }
        rxChinese.find(name)?.let { return it.groupValues[1].toIntOrNull() }
        // Ep01 / E01 / ep 01，避免把分辨率 1080p 里的 1080 当集号（限 1-3 位且前置非数字）
        rxEp.find(name)?.let { v ->
            val n = v.groupValues[1].toIntOrNull()
            if (n != null && n in 1..999) return n
        }
        // 纯数字文件名（如 01.mkv）
        val base = name.substringBeforeLast('.').trim()
        if (base.matches(Regex("\\d{1,3}"))) return base.toIntOrNull()
        // 括号/分隔符包裹数字兜底（如 [01].mkv、-05-），排除年份区间
        rxBracketNum.findAll(name.substringBeforeLast('.'))
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .firstOrNull { it in 1..999 && it !in 1900..2099 }?.let { return it }
        return null
    }

    /**
     * 按"去掉集号后的剧名"聚合，至少 2 集才返回；超过 MAX_EPISODES 截断。
     * 只有 1 集或无法解析时返回 null（走单视频路径，零回归）。
     */
    fun group(files: List<QuarkShareKit.QuarkFile>): EpisodeGroup? {
        val entries = ArrayList<Entry>()
        val titles = ArrayList<String>()
        for (f in files) {
            if (f.dir) continue
            val n = parseEpisode(f.name) ?: continue
            if (n < 1 || n > 999) continue
            entries.add(Entry(n, f))
            titles.add(stripEpisode(f.name))
        }
        if (entries.size < 2) return null

        val title = titles.first().ifBlank { "剧集" }
        val sorted = entries.sortedBy { it.number }
            .distinctBy { it.number }   // 同集号只留第一个（去重）
        val capped = if (sorted.size > MAX_EPISODES) sorted.take(MAX_EPISODES) else sorted
        return EpisodeGroup(title, capped)
    }

    /** 去掉集号与常见扩展名，得到用于展示的剧名。 */
    private fun stripEpisode(name: String): String {
        var s = name.substringBeforeLast('.').trim()
        s = rxSxxExx.replace(s, "")
        s = rxChinese.replace(s, "")
        s = rxEp.replace(s, "")
        s = s.replace(Regex("[\\[\\]()【】\\-_.\\s]+"), " ").trim()
        return s
    }
}
