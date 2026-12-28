package app.panda.tv.tvbox

/**
 * 转存后顶层名称规范化（S2，§4.10）：公开分享的顶层名常带画质后缀 / 广告前缀
 * （如「【4K HDR】满江红.2023.2160p.60fps.H265-xxx」），转存成功后 best-effort 把顶层
 * 目录（或单文件）改名为干净的「片名（年份）」。纯逻辑、可单测；失败不影响转存结果。
 */
object QuarkNameNormalizer {

    private val VIDEO_EXT = setOf(
        "mp4", "mkv", "mov", "avi", "ts", "flv", "wmv", "m4v", "webm", "rmvb", "mpg", "mpeg", "3gp",
    )
    private val YEAR_RE = Regex("""(?:19|20)\d{2}""")

    /** 画质 / 编码 / 字幕等「文件属性词」（出现在括号里整段去掉，裸词也去掉）。 */
    private val TAG_WORDS = listOf(
        "4k", "2160p", "1080p", "720p", "480p", "hdr", "hdr10", "dv", "dolby", "vision", "60fps", "60帧",
        "120fps", "高码", "高码率", "原盘", "remux", "bluray", "bdrip", "webrip", "hdtv", "hd", "hq",
        "x264", "x265", "h264", "h265", "hevc", "avc", "10bit", "8bit", "aac", "dts", "ac3", "truehd",
        "atmos", "中字", "国语", "粤语", "双语", "中英", "双字", "特效字幕", "内封", "内嵌", "纯净版",
        "未删减", "无删减", "完整版", "高清", "超清", "抢先版", "tc", "ts", "cam", "ra",
    )
    private val BRACKET_RE = Regex("""[\[【(（{]([^\[\]【】()（）{}]*)[\]】)）}]""")
    private val SEP = charArrayOf(' ', '.', '_', '-', '—', '·', '|', '/', '\\', '+', ',', '，')

    private fun isVideoExt(ext: String) = ext.lowercase() in VIDEO_EXT

    private fun hasTag(text: String): Boolean {
        val t = text.lowercase()
        return TAG_WORDS.any { w -> t == w || t.contains(" $w ") || t.startsWith("$w ") || t.endsWith(" $w") || t.contains(".$w") || t.contains("$w.") || t.contains(w) && w.length >= 4 }
    }

    /** 取片名与扩展名（非视频扩展名按整体处理）。 */
    private fun splitExt(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return name to ""
        val ext = name.substring(dot + 1)
        return if (isVideoExt(ext)) name.substring(0, dot) to ext else name to ""
    }

    /** 提取年份（优先括号内，其次第一个出现的 4 位年份）。 */
    fun yearOf(raw: String): Int? {
        val inBracket = BRACKET_RE.findAll(raw).map { it.groupValues[1] }.flatMap { YEAR_RE.findAll(it) }
            .firstOrNull()?.value?.toIntOrNull()
        if (inBracket != null) return inBracket
        return YEAR_RE.findAll(raw).map { it.value }.firstOrNull { y ->
            // 排除像 2160 / 1900 这类分辨率数字误判（2160p 不会匹配 4 位年份规则，但保险起见限制 1920–2035）
            y.toIntOrNull()?.let { it in 1920..2035 } == true
        }?.toIntOrNull()
    }

    /** 清洗片名：去属性词与括号段、去年份之后的发布组尾巴、压缩分隔符。 */
    fun cleanTitle(raw: String): String {
        val (stem0, _) = splitExt(raw.trim())
        var s = stem0
        s = BRACKET_RE.replace(s) { m ->
            val inner = m.groupValues[1].trim()
            if (inner.isEmpty() || hasTag(inner) || YEAR_RE.matches(inner)) " " else " $inner "
        }
        // 年份及之后的发布组 / 编码尾巴整体去掉（如「满江红 2023 2160p WEB-DL」→「满江红」）
        val yearMatch = Regex("""(?:19|20)\d{2}""").find(s)
        if (yearMatch != null && yearMatch.range.first >= 2) {
            s = s.substring(0, yearMatch.range.first)
        }
        // 去掉裸属性词（按分隔符切段）
        val parts = s.split(Regex("""[\s._\-—·|]+""")).filter { it.isNotBlank() }
        val kept = parts.filter { !hasTag(it) && !YEAR_RE.matches(it) }
        val joined = (if (kept.isEmpty()) parts else kept).joinToString(" ")
        return joined.trim { it in SEP || it == '《' || it == '》' || it == '：' || it == ':' }
    }

    /**
     * 转存顶层改名目标；不需要改返回 null。
     * - 目录：干净片名，带年份时补「（年份）」；目录名常有「全40集」这类说明，不与原名做相等比较而是看是否被清洗过。
     * - 单文件：干净片名 + 原扩展名。
     * 清洗后为空或过短（< 2 字）时放弃改名，避免把文件改坏。
     */
    fun normalizedTopName(original: String, isDir: Boolean): String? {
        val clean = cleanTitle(original)
        if (clean.length < 2) return null
        val year = yearOf(original)
        return if (isDir) {
            val target = if (year != null && year.toString() !in clean) "$clean（$year）" else clean
            target.takeIf { it != original.trim() }
        } else {
            val (_, ext) = splitExt(original.trim())
            val target = if (ext.isEmpty()) clean else "$clean.$ext"
            target.takeIf { it != original.trim() }
        }
    }
}
