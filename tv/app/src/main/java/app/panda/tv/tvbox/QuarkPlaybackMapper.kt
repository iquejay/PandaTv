package app.panda.tv.tvbox

import app.panda.tv.model.Quality

/**
 * 夸克返回的 `resolution` → 真实清晰度档位（S3 §4.11.6）。
 *
 * 夸克标签与像素并不一致（实测 `super`≈720p、`high`≈480p），这里按实测映射展示；
 * 与标题里的「4K / 1080P」字样（仅用于排序、不是画质承诺）明确区分。
 */
object QuarkPlaybackMapper {

    /** 原始 resolution → 档位枚举；未识别返回 null（界面不展示档位，不瞎猜）。 */
    fun quality(resolution: String?): Quality? = when (resolution?.trim()?.lowercase()) {
        "4k" -> Quality.Q4K
        "2k" -> Quality.Q1080P
        "super" -> Quality.Q720P
        "high", "normal", "low" -> Quality.Q480P
        else -> null
    }

    /** 界面文案用档位（如 `720P`）；未识别返回 null。 */
    fun tierLabel(resolution: String?): String? = quality(resolution)?.label

    /** 线路面板说明文案：`实际清晰度 720P`；未识别返回 null。 */
    fun describe(resolution: String?): String? = tierLabel(resolution)?.let { "实际清晰度 $it" }
}
