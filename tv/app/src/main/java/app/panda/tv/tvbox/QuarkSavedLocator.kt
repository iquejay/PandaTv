package app.panda.tv.tvbox

import android.util.Log

/**
 * 转存成功后，在自己的夸克网盘里找回刚存下的目录 / 视频。
 *
 * 首选转存任务返回的顶层 fid（目录或视频文件可自判）；拿不到时退化为按名字匹配：
 * 先看根目录，再进「来自:分享」等转存目录里找一层。
 */
object QuarkSavedLocator {
    private const val TAG = "PandaQuark"

    sealed class Target {
        data class Dir(val fid: String, val name: String) : Target()
        data class Video(val file: QuarkShareKit.QuarkFile) : Target()
    }

    suspend fun locate(
        kit: QuarkShareKit,
        topFids: List<String>,
        savedTitle: String,
        query: String,
    ): Target? {
        val fallbackName = savedTitle.ifBlank { query }
        // 1) 顶层 fid 最准：按目录能列出子项就是目录，否则当视频文件。
        for (fid in topFids) {
            val children = kit.listFiles(fid).getOrNull()
            if (children != null && children.isNotEmpty()) {
                Log.i(TAG, "saved target fid=$fid is dir, children=${children.size}")
                return Target.Dir(fid, fallbackName)
            }
            Log.i(TAG, "saved target fid=$fid treated as video file (children=${children?.size})")
            return Target.Video(QuarkShareKit.QuarkFile(fid, fallbackName, dir = false, size = 0, category = 1))
        }
        // 2) 兜底：按名字找。
        return locateByName(kit, savedTitle, query)
    }

    private fun norm(s: String) = s.replace(Regex("[《》\\s·:：\\[\\]【】()（）]"), "").lowercase()

    private suspend fun locateByName(kit: QuarkShareKit, savedTitle: String, query: String): Target? {
        val keys = listOf(savedTitle, query).map(::norm).filter { it.length >= 2 }.distinct()
        if (keys.isEmpty()) return null
        fun match(name: String): Boolean {
            val n = norm(name)
            return keys.any { n.contains(it) || (n.length >= 2 && it.contains(n)) }
        }
        fun toTarget(f: QuarkShareKit.QuarkFile): Target? = when {
            f.dir -> Target.Dir(f.fid, f.name)
            kit.isVideo(f) -> Target.Video(f)
            else -> null
        }
        val root = kit.listFiles("0").getOrNull() ?: return null
        root.firstOrNull { match(it.name) }?.let { f -> toTarget(f)?.let { return it } }
        val stash = root.filter { it.dir && (it.name.contains("来自") || it.name.contains("分享")) }
        val others = root.filter { it.dir && it !in stash }.take(6)
        for (dir in (stash + others).distinctBy { it.fid }) {
            val kids = kit.listFiles(dir.fid).getOrNull() ?: continue
            kids.firstOrNull { match(it.name) }?.let { f -> toTarget(f)?.let { return it } }
        }
        return null
    }
}
