package app.panda.tv.tvbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class QuarkTransferCapTest {
    private fun rec(i: Int, savedAt: Long = 1_000L + i) = QuarkTransferStore.Record(
        itemId = "ql:$i", itemTitle = "片$i", savedName = "片$i", topFid = "fid$i", isDir = true, savedAt = savedAt,
    )

    @Test fun capFiftyEvictsOldestTransferAndReturnsIt() {
        val f = File.createTempFile("qt-cap", ".json").also { it.delete() }
        try {
            val store = QuarkTransferStore(f)
            for (i in 1..50) assertNull(store.put(rec(i)))
            assertEquals(50, store.all().count { it.savedAt > 0 })
            val evicted = store.put(rec(51))
            assertNotNull(evicted)
            assertEquals("ql:1", evicted!!.itemId)
            assertEquals(50, store.all().count { it.savedAt > 0 })
            assertNull(store.get("ql:1"))
            assertNotNull(store.get("ql:51"))
            // 重新加载持久化结果一致
            val reloaded = QuarkTransferStore(f)
            assertEquals(50, reloaded.all().size)
            assertNull(reloaded.get("ql:1"))
        } finally {
            f.delete()
        }
    }

    @Test fun locatorRecordsDoNotCountTowardsCap() {
        val f = File.createTempFile("qt-loc", ".json").also { it.delete() }
        try {
            val store = QuarkTransferStore(f)
            for (i in 1..50) store.put(rec(i))
            // savedAt=0 的定位记录不受上限影响，也不会挤掉转存记录
            assertNull(store.put(QuarkTransferStore.Record(itemId = "ql:loc", itemTitle = "本地", savedName = "a.mp4", topFid = "fl", isDir = false, savedAt = 0L)))
            assertEquals(51, store.all().size)
            assertEquals(50, store.all().count { it.savedAt > 0 })
        } finally {
            f.delete()
        }
    }
}
