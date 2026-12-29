package app.panda.tv.tvbox

import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class QuarkTransferCoreTest {

    private class FakeOps(initial: Map<String, List<QuarkDirEntry>> = emptyMap()) : QuarkDirOps {
        val dirs = initial.toMutableMap()
        val created = ArrayList<Pair<String, String>>()
        var nextFid = 900
        var failList = false

        override suspend fun list(fid: String): List<QuarkDirEntry>? {
            if (failList) return null
            return dirs[fid] ?: emptyList()
        }

        override suspend fun ensureDir(parentFid: String, name: String): String? {
            created.add(parentFid to name)
            val fid = "dir-${nextFid++}"
            dirs[parentFid] = (dirs[parentFid] ?: emptyList()) + QuarkDirEntry(fid, name, dir = true)
            dirs[fid] = emptyList()
            return fid
        }
    }

    private fun item(id: String = "db-1", title: String = "满江红", type: MediaType = MediaType.MOVIE, genres: List<String> = listOf("剧情")) =
        MediaItem(id = id, title = title, type = type, genres = genres)

    @Test
    fun categoryPrefersShortDramaThenType() {
        assertEquals(QuarkSaveLayout.DIR_SHORT, QuarkSaveLayout.categoryFor(item(genres = listOf("短剧"))))
        assertEquals(QuarkSaveLayout.DIR_TV, QuarkSaveLayout.categoryFor(item(type = MediaType.TV)))
        assertEquals(QuarkSaveLayout.DIR_VARIETY, QuarkSaveLayout.categoryFor(item(type = MediaType.VARIETY)))
        assertEquals(QuarkSaveLayout.DIR_MOVIE, QuarkSaveLayout.categoryFor(item()))
    }

    @Test
    fun categoryForTitleUsesKeywords() {
        assertEquals(QuarkSaveLayout.DIR_SHORT, QuarkSaveLayout.categoryForTitle("总裁的替身新娘 短剧"))
        assertEquals(QuarkSaveLayout.DIR_VARIETY, QuarkSaveLayout.categoryForTitle("奔跑吧 综艺"))
        assertEquals(QuarkSaveLayout.DIR_ANIME, QuarkSaveLayout.categoryForTitle("海贼王 动漫"))
        assertEquals(QuarkSaveLayout.DIR_DOC, QuarkSaveLayout.categoryForTitle("蓝色星球 纪录片"))
        assertEquals(QuarkSaveLayout.DIR_TV, QuarkSaveLayout.categoryForTitle("狂飙 全39集"))
        assertEquals(QuarkSaveLayout.DIR_MOVIE, QuarkSaveLayout.categoryForTitle("满江红"))
    }

    @Test
    fun pickRootDirPrefersExactThenLegacyThenAnyTransfer() {
        val exact = QuarkDirEntry("1", "PandaTV转存", true)
        val legacy = QuarkDirEntry("2", "Padas转存", true)
        val other = QuarkDirEntry("3", "我的转存备份", true)
        val shared = QuarkDirEntry("4", "来自：分享", true)
        assertEquals(exact, QuarkSaveLayout.pickRootDir(listOf(shared, legacy, other, exact)))
        assertEquals(legacy, QuarkSaveLayout.pickRootDir(listOf(shared, other, legacy)))
        assertEquals(other, QuarkSaveLayout.pickRootDir(listOf(shared, other)))
        assertNull(QuarkSaveLayout.pickRootDir(listOf(shared, QuarkDirEntry("5", "电影", true))))
    }

    @Test
    fun resolveTargetCreatesRootAndCategoryOnDemand(): Unit = runBlocking {
        val ops = FakeOps()
        val target = QuarkSaveLayout.resolveTarget(ops, item())
        assertEquals("我的网盘 / PandaTV转存 / 电影", target.label)
        assertEquals(listOf("0" to "PandaTV转存", target.rootFid to "电影"), ops.created)

        // 再次解析：复用已有目录，不再新建
        val again = QuarkSaveLayout.resolveTarget(ops, item())
        assertEquals(target.dirFid, again.dirFid)
        assertEquals(2, ops.created.size)
    }

    @Test
    fun resolveTargetReusesLegacyRoot(): Unit = runBlocking {
        val legacy = QuarkDirEntry("legacy", "Padas转存", true)
        val movie = QuarkDirEntry("legacy-movie", "电影", true)
        val ops = FakeOps(mapOf("0" to listOf(legacy), "legacy" to listOf(movie), "legacy-movie" to emptyList()))
        val target = QuarkSaveLayout.resolveTargetForTitle(ops, "满江红")
        assertEquals("legacy", target.rootFid)
        assertEquals("legacy-movie", target.dirFid)
        assertTrue(ops.created.isEmpty())
    }

    @Test
    fun transferStoreRoundTripsAndRemoves() {
        val dir = Files.createTempDirectory("quark-store").toFile()
        val file = File(dir, "quark-transfers.json")
        val store = QuarkTransferStore(file)
        store.put(QuarkTransferStore.Record(itemId = "db-1", itemTitle = "满江红", savedName = "满江红 4K", topFid = "fid-1", isDir = true, savedAt = 123L))
        val reloaded = QuarkTransferStore(file)
        val record = reloaded.get("db-1")
        assertNotNull(record)
        assertEquals("fid-1", record!!.topFid)
        assertTrue(record.isDir)
        assertEquals(123L, record.savedAt)
        reloaded.remove("db-1")
        assertNull(QuarkTransferStore(file).get("db-1"))
        dir.deleteRecursively()
    }

    @Test
    fun lookupUsesRecordedTopFidDirectly(): Unit = runBlocking {
        val dir = Files.createTempDirectory("quark-lookup").toFile()
        val store = QuarkTransferStore(File(dir, "quark-transfers.json"))
        store.put(QuarkTransferStore.Record(itemId = "db-1", itemTitle = "满江红", savedName = "满江红 4K", topFid = "top-1", isDir = true))
        val ops = FakeOps(mapOf("top-1" to listOf(QuarkDirEntry("v1", "满江红 60帧.mp4", dir = false))))
        val saved = QuarkOwnLookup.find(ops, store, "db-1", "满江红")
        assertNotNull(saved)
        assertEquals("top-1", saved!!.fid)
        assertTrue(saved.isFolder)
        assertEquals("满江红 4K", saved.name)

        // 记录指向的目录已被删（空列表）→ 清掉失效记录
        val opsEmpty = FakeOps(mapOf("0" to emptyList()))
        assertNull(QuarkOwnLookup.find(opsEmpty, store, "db-1", "找不到的片子"))
        assertNull(store.get("db-1"))
        dir.deleteRecursively()
    }

    @Test
    fun lookupByNameFallsBackToTransferLayoutWithBonus(): Unit = runBlocking {
        val root = QuarkDirEntry("root", "PandaTV转存", true)
        val movie = QuarkDirEntry("cat", "电影", true)
        val target = QuarkDirEntry("hit", "沈腾2023满江红（2023）", true)
        val decoy = QuarkDirEntry("decoy", "满江红", true)
        val ops = FakeOps(
            mapOf(
                "0" to listOf(decoy, root),
                "root" to listOf(movie),
                "cat" to listOf(target),
                "hit" to emptyList(),
            ),
        )
        val saved = QuarkOwnLookup.find(ops, null, "missing", "满江红")
        assertNotNull(saved)
        assertEquals("hit", saved!!.fid)
        assertTrue(saved.isFolder)
    }

    @Test
    fun lookupKeepsRecordWhenListingFails(): Unit = runBlocking {
        val dir = Files.createTempDirectory("quark-lookup-fail").toFile()
        val store = QuarkTransferStore(File(dir, "quark-transfers.json"))
        store.put(QuarkTransferStore.Record(itemId = "db-1", savedName = "x", topFid = "top-1", isDir = true))
        val ops = FakeOps().also { it.failList = true }
        assertNull(QuarkOwnLookup.find(ops, store, "db-1", "无关标题"))
        assertNotNull(store.get("db-1"))
        dir.deleteRecursively()
    }

    @Test
    fun shortDramaTransferFilterExcludesNonShortDramaContent() {
        // 分类字段为「短剧」→ 短剧
        val savedShort = QuarkTransferStore.Record(itemId = "share:1", savedName = "闪婚后", topFid = "t1", category = QuarkSaveLayout.DIR_SHORT)
        assertTrue(QuarkSaveLayout.isShortDramaTransfer(savedShort))
        // 旧记录（无 category 字段）：标题带「短剧 / 微短剧」→ 短剧
        val legacyShort = QuarkTransferStore.Record(itemId = "share:2", savedName = "霸总的契约新娘 短剧", topFid = "t2")
        assertTrue(QuarkSaveLayout.isShortDramaTransfer(legacyShort))
        val legacyMicro = QuarkTransferStore.Record(itemId = "share:3", itemTitle = "微短剧合集", topFid = "t3")
        assertTrue(QuarkSaveLayout.isShortDramaTransfer(legacyMicro))
        // 电影 / 电视剧 / 综艺等非短剧转存一律不混入
        val movie = QuarkTransferStore.Record(itemId = "db-1", itemTitle = "满江红", savedName = "沈腾2023满江红（2023）", topFid = "t4", category = QuarkSaveLayout.DIR_MOVIE)
        assertFalse(QuarkSaveLayout.isShortDramaTransfer(movie))
        val legacyMovie = QuarkTransferStore.Record(itemId = "db-2", itemTitle = "满江红", savedName = "满江红 4K", topFid = "t5")
        assertFalse(QuarkSaveLayout.isShortDramaTransfer(legacyMovie))
        val tv = QuarkTransferStore.Record(itemId = "db-3", itemTitle = "九门", savedName = "九门(2026)全30集", topFid = "t6", category = QuarkSaveLayout.DIR_TV)
        assertFalse(QuarkSaveLayout.isShortDramaTransfer(tv))
    }

    @Test
    fun shareTitleShortDramaJudgement() {
        assertTrue(QuarkSaveLayout.isShortDramaShareTitle("【短剧】总裁的替身新娘 全80集"))
        assertTrue(QuarkSaveLayout.isShortDramaShareTitle("微短剧 甜宠合集"))
        assertFalse(QuarkSaveLayout.isShortDramaShareTitle("满江红 (2023) 4K60帧"))
        assertFalse(QuarkSaveLayout.isShortDramaShareTitle("九门 全30集"))
        assertFalse(QuarkSaveLayout.isShortDramaShareTitle(null))
    }

    @Test
    fun transferStorePersistsCategoryField() {
        val dir = Files.createTempDirectory("quark-store-cat").toFile()
        val file = File(dir, "quark-transfers.json")
        val store = QuarkTransferStore(file)
        store.put(
            QuarkTransferStore.Record(
                itemId = "share:9",
                itemTitle = "闪婚",
                savedName = "闪婚",
                topFid = "fid-9",
                savedAt = 99L,
                category = QuarkSaveLayout.DIR_SHORT,
            ),
        )
        val record = QuarkTransferStore(file).get("share:9")
        assertNotNull(record)
        assertEquals(QuarkSaveLayout.DIR_SHORT, record!!.category)
        dir.deleteRecursively()
    }

    @Test
    fun explicitCategoryOverridesShortDramaKeywordInTitle() {
        // 真实落点是电影，即使标题含「短剧」也不得混入短剧页
        val mislabeled = QuarkTransferStore.Record(
            itemId = "share:1",
            itemTitle = "满江红 短剧",
            savedName = "满江红 短剧 4K",
            topFid = "f1",
            category = QuarkSaveLayout.DIR_MOVIE,
        )
        assertFalse(QuarkSaveLayout.isShortDramaTransfer(mislabeled))
        assertFalse(QuarkSaveLayout.isShortDramaShareTitle("满江红 (2023) 4K60帧"))
    }

    @Test
    fun legacyTransferRecordsInferCategoryOnLoad() {
        val dir = Files.createTempDirectory("quark-store-legacy").toFile()
        val file = File(dir, "quark-transfers.json")
        file.writeText(
            """
            {"version":1,"records":{
              "db-1":{"itemTitle":"满江红","savedName":"沈腾2023满江红（2023）","topFid":"f1","isDir":true},
              "share:2":{"hitTitle":"霸总的契约新娘 短剧","savedName":"霸总的契约新娘","topFid":"f2","isDir":true},
              "db-3":{"itemTitle":"九门(2026)全30集","savedName":"九门(2026)全30集","topFid":"f3","isDir":true}
            }}
            """.trimIndent(),
            Charsets.UTF_8,
        )
        val store = QuarkTransferStore(file)
        assertEquals(QuarkSaveLayout.DIR_MOVIE, store.get("db-1")!!.category)
        assertFalse(QuarkSaveLayout.isShortDramaTransfer(store.get("db-1")!!))
        assertEquals(QuarkSaveLayout.DIR_SHORT, store.get("share:2")!!.category)
        assertTrue(QuarkSaveLayout.isShortDramaTransfer(store.get("share:2")!!))
        assertEquals(QuarkSaveLayout.DIR_TV, store.get("db-3")!!.category)
        assertFalse(QuarkSaveLayout.isShortDramaTransfer(store.get("db-3")!!))
        dir.deleteRecursively()
    }

    @Test
    fun scoreNameToleratesPunctuation() {
        assertEquals(3, QuarkOwnLookup.scoreName("满江红·2023", "满江红2023"))
        assertEquals(2, QuarkOwnLookup.scoreName("沈腾2023满江红（2023）", "满江红"))
        assertEquals(0, QuarkOwnLookup.scoreName("流浪地球", "满江红"))
        assertFalse(QuarkOwnLookup.isVideoName("readme.txt"))
        assertTrue(QuarkOwnLookup.isVideoName("第01集.mp4"))
    }
}
