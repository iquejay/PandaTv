package app.panda.tv.tvbox

/**
 * 批量移动目标目录判定（S3 §4.11.6）：
 * - 目标限定在 `PandaTV转存` 子树（由调用方保证，从转存根开始导航）；
 * - 禁止移动到「自身」或「正在移动项的子目录」：目标 fid 属于移动项，或目标的祖先链里有移动项。
 */
object QuarkBatchPolicy {

    fun canMoveTo(targetFid: String, targetAncestors: List<String>, movingFids: Collection<String>): Boolean {
        if (targetFid.isBlank()) return false
        if (movingFids.isEmpty()) return false
        val moving = movingFids.toSet()
        if (targetFid in moving) return false
        return targetAncestors.none { it in moving }
    }

    /** 多选切换：返回加入后的集合（纯函数，便于单测）。 */
    fun toggle(selected: Set<String>, fid: String): Set<String> =
        if (fid in selected) selected - fid else selected + fid

    /** 底部动作条文案：`删除 3`。 */
    fun actionLabel(action: String, count: Int): String = "$action $count"

    /** 批量移动确认文案：`将 3 项移动到「电影」？`。 */
    fun confirmMoveText(count: Int, targetName: String): String = "将 $count 项移动到「${targetName.ifBlank { "目标目录" }}」？"
}
