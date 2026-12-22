package app.panda.tv.tvbox

import app.panda.tv.model.Json
import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 夸克转存目录布局单测：
 *  - 转存落点 = 我的网盘 / Padas转存 / <分类>（电影/电视剧/综艺/短剧/动漫/纪录片）
 *  - 分类目录按需创建：已有复用、没有才 POST /file 建
 *  - saveShare 把 to_pdir_fid 传成分分类目录 fid
 */
class QuarkSaveLayoutTest {
    @get:Rule val temp = TemporaryFolder()

    private fun item(title: String, type: MediaType, genres: List<String> = emptyList()) =
        MediaItem(id = "item-1", title = title, type = type, genres = genres)

    /** 内存版夸克网盘：按 pdir 维护目录列表，POST /file 会真的“建”目录。 */
    private class FakeDrive {
        val children = mutableMapOf<String, MutableList<Pair<String, QuarkShareKit.QuarkFile>>>()
        val mkdirCalls = mutableListOf<Pair<String, String>>()
        val saveBodies = mutableListOf<Map<String, Any?>>()
        private var seq = 0

        fun put(pdir: String, fid: String, name: String, dir: Boolean, category: Int = if (dir) 0 else 1) {
            children.getOrPut(pdir) { mutableListOf() }
                .add(fid to QuarkShareKit.QuarkFile(fid, name, dir, 1024, category))
        }

        fun list(pdir: String): String {
            val rows = children[pdir].orEmpty().map { (_, f) ->
                mapOf<String, Any?>(
                    "fid" to f.fid, "file_name" to f.name, "dir" to f.dir,
                    "size" to f.size, "category" to f.category,
                )
            }
            return Json.stringify(mapOf("status" to 200, "data" to mapOf("list" to rows)))
        }

        fun handle(req: Request): String {
            val path = req.url.encodedPath
            return when {
                path.endsWith("/file/sort") -> list(req.url.queryParameter("pdir_fid").orEmpty())
                path.endsWith("/file") && req.method == "POST" -> {
                    val body = Json.parseObject(req.bodyString())
                    val pdir = Json.text(body["pdir_fid"]).orEmpty()
                    val name = Json.text(body["file_name"]).orEmpty()
                    mkdirCalls.add(pdir to name)
                    val fid = "new-dir-${++seq}"
                    put(pdir, fid, name, dir = true)
                    Json.stringify(mapOf("status" to 200, "data" to mapOf("fid" to fid, "finish" to true)))
                }
                path.endsWith("/share/sharepage/token") ->
                    """{"status":200,"data":{"stoken":"st-1"}}"""
                path.endsWith("/share/sharepage/detail") ->
                    """{"status":200,"data":{"list":[{"fid":"share-f1","file_name":"资源名","share_fid_token":"tok-1"}]}}"""
                path.endsWith("/share/sharepage/save") -> {
                    val body = Json.parseObject(req.bodyString())
                    saveBodies.add(body)
                    val target = Json.text(body["to_pdir_fid"]).orEmpty()
                    // 转存完成后目标目录下出现一个新目录
                    put(target, "saved-f1", "资源名", dir = true)
                    """{"status":200,"data":{"task_id":"task-1"}}"""
                }
                path.endsWith("/task") ->
                    """{"status":200,"data":{"status":2,"save_as":{"save_as_top_fids":["saved-f1"]}}}"""
                else -> """{"status":404,"message":"unexpected ${req.method} $path"}"""
            }
        }

        private fun Request.bodyString(): String {
            val buf = Buffer()
            body?.writeTo(buf)
            return buf.readUtf8()
        }
    }

    private fun kit(drive: FakeDrive): QuarkShareKit {
        val store = CloudDriveStore(File(temp.root, "cloud-drives.json"))
        store.save(CloudDriveProvider.QUARK, "__puus=test-cookie", "tester")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = drive.handle(req)
            Response.Builder()
                .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
                .build()
        }.build()
        return QuarkShareKit(store, client)
    }

    @Test
    fun `category maps by media type and short drama`() {
        assertEquals("电影", QuarkSaveLayout.categoryFor(item("某电影", MediaType.MOVIE)))
        assertEquals("电视剧", QuarkSaveLayout.categoryFor(item("某电视剧", MediaType.TV)))
        assertEquals("综艺", QuarkSaveLayout.categoryFor(item("某综艺", MediaType.VARIETY)))
        assertEquals("动漫", QuarkSaveLayout.categoryFor(item("某动漫", MediaType.ANIME)))
        assertEquals("纪录片", QuarkSaveLayout.categoryFor(item("某纪录片", MediaType.DOC)))
        // 标题/标签命中短剧优先归「短剧」
        assertEquals("短剧", QuarkSaveLayout.categoryFor(item("霸道总裁 短剧", MediaType.TV)))
        assertEquals("短剧", QuarkSaveLayout.categoryFor(item("某剧", MediaType.TV, listOf("微短剧"))))
    }

    @Test
    fun `categoryForTitle heuristics`() {
        assertEquals("电影", QuarkSaveLayout.categoryForTitle("满江红 (2023) 4K HDR"))
        assertEquals("电视剧", QuarkSaveLayout.categoryForTitle("狂飙 全39集 1080p"))
        assertEquals("电视剧", QuarkSaveLayout.categoryForTitle("三体 第30集 更新至30"))
        assertEquals("电视剧", QuarkSaveLayout.categoryForTitle("某剧 第一季 完结"))
        assertEquals("短剧", QuarkSaveLayout.categoryForTitle("霸道总裁 短剧 全集"))
        assertEquals("综艺", QuarkSaveLayout.categoryForTitle("奔跑吧 综艺 2024"))
        assertEquals("动漫", QuarkSaveLayout.categoryForTitle("某番剧 01-12"))
        assertEquals("纪录片", QuarkSaveLayout.categoryForTitle("地球脉动 纪录片"))
    }

    @Test
    fun `resolveTargetForTitle creates and reuses category dir by title`() = runBlocking {
        val drive = FakeDrive()
        drive.put("0", "padas", "Padas转存", true)
        drive.put("padas", "cat-movie", "电影", true)
        val q = kit(drive)
        // 电影复用已有目录
        val movie = QuarkSaveLayout.resolveTargetForTitle(q, "满江红 (2023)")
        assertEquals("cat-movie", movie.dirFid)
        // 电视剧按需创建并复用
        val tv1 = QuarkSaveLayout.resolveTargetForTitle(q, "狂飙 全39集")
        assertEquals(listOf("padas" to "电视剧"), drive.mkdirCalls)
        val tv2 = QuarkSaveLayout.resolveTargetForTitle(q, "三体 第30集")
        assertEquals(tv1.dirFid, tv2.dirFid)
        assertEquals(1, drive.mkdirCalls.size)
        assertEquals("我的网盘 / Padas转存 / 电视剧", tv2.label)
    }

    @Test
    fun `pickRootDir prefers exact Padas directory`() {
        val files = listOf(
            QuarkShareKit.QuarkFile("a", "来自：分享", true, 0, 0),
            QuarkShareKit.QuarkFile("b", "老转存", true, 0, 0),
            QuarkShareKit.QuarkFile("c", "Padas转存", true, 0, 0),
        )
        assertEquals("c", QuarkSaveLayout.pickRootDir(files)?.fid)
        assertNull(QuarkSaveLayout.pickRootDir(listOf(QuarkShareKit.QuarkFile("a", "来自：分享", true, 0, 0))))
    }

    @Test
    fun `resolveTarget reuses existing category directory without creating`() = runBlocking {
        val drive = FakeDrive()
        drive.put("0", "padas", "Padas转存", true)
        drive.put("padas", "cat-movie", "电影", true)
        val target = QuarkSaveLayout.resolveTarget(kit(drive), item("某电影", MediaType.MOVIE))
        assertEquals("cat-movie", target.dirFid)
        assertEquals("我的网盘 / Padas转存 / 电影", target.label)
        assertTrue(drive.mkdirCalls.isEmpty())
    }

    @Test
    fun `resolveTarget creates category directory on demand only`() = runBlocking {
        val drive = FakeDrive()
        drive.put("0", "padas", "Padas转存", true)
        val target = QuarkSaveLayout.resolveTarget(kit(drive), item("某剧集", MediaType.TV))
        assertEquals(listOf("padas" to "电视剧"), drive.mkdirCalls)
        assertEquals("我的网盘 / Padas转存 / 电视剧", target.label)
        assertEquals("new-dir-1", target.dirFid)
        // 再转存同分类不重复建
        val second = QuarkSaveLayout.resolveTarget(kit(drive), item("另一部", MediaType.TV))
        assertEquals("new-dir-1", second.dirFid)
        assertEquals(1, drive.mkdirCalls.size)
    }

    @Test
    fun `resolveTarget recreates root directory when deleted`() = runBlocking {
        val drive = FakeDrive()
        val target = QuarkSaveLayout.resolveTarget(kit(drive), item("某电影", MediaType.MOVIE))
        assertEquals(listOf("0" to "Padas转存", "new-dir-1" to "电影"), drive.mkdirCalls)
        assertEquals("new-dir-2", target.dirFid)
        assertEquals("我的网盘 / Padas转存 / 电影", target.label)
    }

    @Test
    fun `saveShare posts to target directory fid`() = runBlocking {
        val drive = FakeDrive()
        drive.put("0", "padas", "Padas转存", true)
        drive.put("padas", "cat-movie", "电影", true)
        val q = kit(drive)
        val res = q.saveShare(
            "https://pan.quark.cn/s/abcdef123456",
            toPdirFid = "cat-movie",
            targetLabel = "我的网盘 / Padas转存 / 电影",
        )
        assertTrue(res.msg, res.ok)
        assertEquals("cat-movie", drive.saveBodies.last()["to_pdir_fid"])
        assertEquals(listOf("saved-f1"), res.topFids)
        assertEquals("转存成功，已存入「我的网盘 / Padas转存 / 电影」", res.msg)
    }

    @Test
    fun `ensureDir returns existing directory or creates missing one`() = runBlocking {
        val drive = FakeDrive()
        drive.put("padas", "cat-tv", "电视剧", true)
        val q = kit(drive)
        assertEquals("cat-tv", q.ensureDir("padas", "电视剧").getOrThrow())
        assertEquals("new-dir-1", q.ensureDir("padas", "综艺").getOrThrow())
        assertNotNull(drive.children["padas"]?.firstOrNull { it.second.name == "综艺" })
    }
}
