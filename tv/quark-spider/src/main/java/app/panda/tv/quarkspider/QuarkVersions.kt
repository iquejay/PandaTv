package app.panda.tv.quarkspider

/**
 * 同目录多版本识别（S3 §4.11.6「同目录版本切换」）。
 *
 * 一个电影目录里常同时放 `片名.2024.4K.HDR.mkv` 与 `片名.2024.1080p.mkv` 这类同片不同版本，
 * 它们不应被当成两集，而应识别为同一部片子的多个版本，在播放页线路面板里作为版本项切换。
 *
 * 规则（保守，宁可不识别也不误判）：
 *  - 只看目录内视频文件，至少 2 个；
 *  - 去掉画质 / 编码 / 版本 / 语言标签后，剩余主体名必须完全一致，才视为同一部片子的多版本；
 *  - 任一文件去掉标签后主体为空，直接放弃；
 *  - 标签只做展示，顺序按清晰度（4K > 2K > 1080P > 720P > 480P > 原版）稳定排序。
 */
internal object QuarkVersions {

    class File(val fid: String, val name: String)

    class Version(val fid: String, val fileName: String, val label: String)

    private val videoExt = Regex("\\.(mp4|mkv|avi|mov|m4v|ts|flv|wmv|mpg|mpeg|rmvb|webm|iso)$", RegexOption.IGNORE_CASE)

    /** 画质 / 编码 / 版本 / 语言等修饰词（长词优先，避免「未删减版」只被吃掉「版」）。 */
    private val tags = listOf(
        "导演剪辑版", "导剪版", "加长版", "未删减版", "无删减版", "未删减", "无删减", "完整版", "修复版", "重制版", "公映版",
        "剧场版", "杜比视界", "中英双字", "中英字幕", "双语字幕", "简繁字幕", "简繁", "中字", "双语", "国语", "粤语", "英语",
        "高码率", "高帧率", "60帧", "蓝光", "原盘", "高清", "超清", "杜比", "顶配版", "抢先版", "枪版",
        "BluRay", "Blu-ray", "BDRip", "WEB-DL", "WEBRip", "HDTV", "REMUX", "HEVC", "H.265", "x265", "H.264", "x264", "AVC",
        "HDR10+", "HDR10", "HDR", "DV", "DoVi",
        "2160p", "2160P", "1440p", "1440P", "1080p", "1080P", "1080i", "720p", "720P", "480p", "480P",
        "4K", "8K", "2K", "4k", "8k", "2k",
    ).sortedByDescending { it.length }

    private val separators = Regex("[\\s._\\-—·~,，、\\[\\]【】()（）]+")

    private class Labeled(val parts: List<String>, val raw: String)

    /** 文件名去掉扩展名与修饰标签后的主体（小写、分隔符折叠成空格）。 */
    fun baseName(name: String): String {
        var s = name.trim()
        if (videoExt.containsMatchIn(s)) s = s.substringBeforeLast('.')
        var stripped = s
        for (tag in tags) {
            stripped = stripped.replace(tag, " ", ignoreCase = true)
        }
        stripped = stripped.replace(separators, " ").trim().lowercase()
        return stripped
    }

    private fun qualityRank(label: String): Int = when {
        label.contains("4K", true) || label.contains("2160") -> 5
        label.contains("2K", true) || label.contains("1440") -> 4
        label.contains("1080", true) -> 3
        label.contains("720", true) -> 2
        label.contains("480", true) -> 1
        else -> 0
    }

    private fun labelOf(name: String): String {
        val lower = name.lowercase()
        val parts = ArrayList<String>()
        when {
            lower.contains("导演剪辑") || lower.contains("导剪") -> parts.add("导演剪辑版")
            lower.contains("加长版") -> parts.add("加长版")
            lower.contains("未删减") || lower.contains("无删减") -> parts.add("未删减版")
            lower.contains("完整版") -> parts.add("完整版")
            lower.contains("修复版") -> parts.add("修复版")
            lower.contains("重制版") -> parts.add("重制版")
            lower.contains("公映版") -> parts.add("公映版")
            lower.contains("剧场版") -> parts.add("剧场版")
        }
        when {
            lower.contains("2160p") || lower.contains("4k") || lower.contains("4K".lowercase()) -> parts.add("4K")
            lower.contains("1440p") || lower.contains("2k") -> parts.add("2K")
            lower.contains("1080") -> parts.add("1080P")
            lower.contains("720") -> parts.add("720P")
            lower.contains("480") -> parts.add("480P")
        }
        if (lower.contains("hdr10+") || lower.contains("hdr10") || lower.contains("hdr")) parts.add("HDR")
        else if (lower.contains("dolby vision") || lower.contains("dovi") || lower.contains("杜比视界")) parts.add("杜比视界")
        if (lower.contains("国语")) parts.add("国语")
        if (lower.contains("粤语")) parts.add("粤语")
        if (lower.contains("中字") || lower.contains("中英双字") || lower.contains("中英字幕")) parts.add("中字")
        return parts.joinToString(" ").ifBlank { "原版" }
    }

    /**
     * 识别同目录多版本：全部文件去掉标签后主体一致且数量 ≥ 2 时返回版本列表（按清晰度降序、同名按文件名稳定排序），
     * 否则返回 null（调用方保持原有「按集」行为）。
     */
    fun detect(files: List<File>): List<Version>? {
        if (files.size < 2) return null
        val bases = files.map { baseName(it.name) }
        if (bases.any { it.isEmpty() }) return null
        if (bases.distinct().size != 1) return null
        val labeled = files.map { Labeled(listOf(labelOf(it.name)), it.name) }
        val used = HashMap<String, Int>()
        val out = ArrayList<Version>()
        for ((idx, labeledFile) in labeled.withIndex()) {
            val file = files[idx]
            var label = labeledFile.parts.first()
            val n = (used[label] ?: 0) + 1
            used[label] = n
            if (n > 1) label = "$label ${n}"
            out.add(Version(file.fid, file.name, label))
        }
        return out.sortedWith(compareByDescending<Version> { qualityRank(it.label) }.thenBy { it.fileName })
    }
}
