package app.panda.tv.playback

import app.panda.tv.model.EpisodeSlot

/**
 * 选集分组（S3 §4.4 `episodePlan`，通用能力，任何源都可提供）。
 *
 * 由每集原始标签（TVBox 的 `vod_play_url` 文件名标签 / 夸克目录文件名）推导：
 * 含「加更 / 番外 / 特别篇 / 先导集 / 彩蛋 / 幕后 / 花絮」等字样的归入「加更·先导」，
 * 其余归入「正片」。两组都存在时才产出计划（只有一组时无需 Tab，保持平铺）。
 */
object EpisodePlanner {

    private val EXTRA_RE = Regex("加更|番外|特别篇|特别辑|先导集|彩蛋|幕后|花絮|精编|特辑|纯享")

    fun isExtra(label: String): Boolean = EXTRA_RE.containsMatchIn(label)

    /** 由集标签生成分组计划；无正片或全为正片时返回 null（保持平铺）。 */
    fun plan(titles: List<String>): List<EpisodeSlot>? {
        if (titles.isEmpty()) return null
        val slots = titles.mapIndexed { index, title ->
            val label = title.trim().ifEmpty { "第${index + 1}集" }
            EpisodeSlot(number = index + 1, label = label, main = !isExtra(label))
        }
        return slots.takeIf { line -> line.any { it.main } && line.any { !it.main } }
    }

    /** 计划中出现的分组，按固定顺序「正片」「加更·先导」。 */
    fun groups(plan: List<EpisodeSlot>?): List<String> {
        if (plan == null) return emptyList()
        return buildList {
            if (plan.any { it.main }) add(EpisodeSlot.GROUP_MAIN)
            if (plan.any { !it.main }) add(EpisodeSlot.GROUP_EXTRA)
        }
    }

    /** 当前分组下的集号（保持原顺序，1 基）。传入可播放集号集合时仅保留其中的。 */
    fun numbers(plan: List<EpisodeSlot>?, group: String, playable: List<Int>? = null): List<Int> {
        if (plan == null) return playable.orEmpty()
        val allowed = playable?.toSet()
        return plan.filter { it.group == group && (allowed == null || it.number in allowed) }.map { it.number }
    }

    /** 给定集号所属分组。 */
    fun groupOf(plan: List<EpisodeSlot>?, number: Int): String? =
        plan?.getOrNull(number - 1)?.group ?: EpisodeSlot.GROUP_MAIN
}
