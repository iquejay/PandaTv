package app.panda.tv.tvbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuarkBatchPolicyTest {

    @Test fun cannotMoveItemIntoItself() {
        assertFalse(QuarkBatchPolicy.canMoveTo("f1", listOf("f1", "root"), listOf("f1")))
    }

    @Test fun cannotMoveDirectoryIntoItsSubdirectory() {
        // 目标目录的祖先链为 [root, f1, f1-child]（含目标自身）；f1 正在移动 → 目标在 f1 之下
        assertFalse(QuarkBatchPolicy.canMoveTo("grandchild", listOf("root", "f1", "f1-child"), listOf("f1")))
    }

    @Test fun canMoveIntoUnrelatedOrParentDirectory() {
        assertTrue(QuarkBatchPolicy.canMoveTo("root", listOf("root"), listOf("f1")))
        assertTrue(QuarkBatchPolicy.canMoveTo("other", listOf("root", "other"), listOf("f1", "f2")))
    }

    @Test fun emptyTargetOrSelectionIsRejected() {
        assertFalse(QuarkBatchPolicy.canMoveTo("", listOf("root"), listOf("f1")))
        assertFalse(QuarkBatchPolicy.canMoveTo("root", listOf("root"), emptyList()))
    }

    @Test fun toggleAddsAndRemoves() {
        var s = emptySet<String>()
        s = QuarkBatchPolicy.toggle(s, "a")
        s = QuarkBatchPolicy.toggle(s, "b")
        assertEquals(setOf("a", "b"), s)
        s = QuarkBatchPolicy.toggle(s, "a")
        assertEquals(setOf("b"), s)
    }

    @Test fun texts() {
        assertEquals("移动 3", QuarkBatchPolicy.actionLabel("移动", 3))
        assertEquals("将 2 项移动到「电影」？", QuarkBatchPolicy.confirmMoveText(2, "电影"))
        assertEquals("将 2 项移动到「目标目录」？", QuarkBatchPolicy.confirmMoveText(2, ""))
    }
}
