package app.panda.tv.tvbox

import app.panda.tv.tvbox.QuarkShareKit.QuarkFile

/**
 * 「我的夸克」视频过滤：只保留视频文件 + 含视频的目录，
 * 隐藏非视频文件（图片/文档/压缩包）和不含视频的目录。
 *
 * 独立成文件，避免改动 1948 行主类 / 上游合并冲突。
 */
object QuarkVideoFilter {

    data class Filtered(
        val items: List<QuarkFile>,
        val hiddenFiles: Int,
        val hiddenDirs: Int,
    )

    /** 递归深度上限：网盘层级过深时到此为止，避免大量网络请求。 */
    private const val MAX_DEPTH = 4

    /**
     * 过滤当前目录的直接子项。
     *
     * @param files 当前目录列目录结果
     * @param kit 用于递归判断子目录是否含视频（列目录是网络请求）
     * @param cache fid -> 是否含视频，跨目录复用，避免重复请求
     */
    suspend fun filter(
        files: List<QuarkFile>,
        kit: QuarkShareKit,
        cache: MutableMap<String, Boolean>,
    ): Filtered {
        val kept = ArrayList<QuarkFile>(files.size)
        var hiddenFiles = 0
        var hiddenDirs = 0
        for (f in files) {
            when {
                kit.isVideo(f) -> kept.add(f)
                f.dir -> {
                    if (dirHasVideo(f.fid, kit, 1, cache)) kept.add(f) else hiddenDirs++
                }
                else -> hiddenFiles++
            }
        }
        return Filtered(kept, hiddenFiles, hiddenDirs)
    }

    /**
     * 递归判断目录是否含视频。
     * 到深度上限或读取失败时返回 true（保守保留，宁可多显示也不误隐藏含视频的目录）。
     */
    private suspend fun dirHasVideo(
        fid: String,
        kit: QuarkShareKit,
        depth: Int,
        cache: MutableMap<String, Boolean>,
    ): Boolean {
        cache[fid]?.let { return it }
        if (depth >= MAX_DEPTH) return true
        val children = kit.listFiles(fid).getOrElse { return true }
        val has = children.any { child ->
            when {
                kit.isVideo(child) -> true
                child.dir -> dirHasVideo(child.fid, kit, depth + 1, cache)
                else -> false
            }
        }
        cache[fid] = has
        return has
    }
}
