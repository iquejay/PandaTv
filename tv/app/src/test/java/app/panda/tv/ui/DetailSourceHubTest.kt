package app.panda.tv.ui

import app.panda.tv.tvbox.CloudDriveProvider
import app.panda.tv.tvbox.CloudDriveStore
import app.panda.tv.tvbox.QuarkShareKit
import app.panda.tv.tvbox.QuarkTransferStore
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 详情页夸克资源区回归测试：
 * 分享目录被改名（如「H又欠印Lai龍岁 食 饣 官 (2026)」）时，按剧名匹配不到，
 * 必须靠持久化的转存记录（topFid）恢复「已转存」，而不是再次让用户转存。
 */
class DetailSourceHubTest {
    @get:Rule val temp = TemporaryFolder()

    private fun fileJson(vararg rows: Map<String, Any?>): String {
        val list = rows.joinToString(",") { row ->
            row.entries.joinToString(",", "{", "}") { (k, v) ->
                val value = when (v) {
                    is Boolean, is Number -> v.toString()
                    else -> "\"" + v.toString().replace("\"", "\\\"") + "\""
                }
                "\"$k\":$value"
            }
        }
        return """{"status":200,"data":{"list":[$list]}}"""
    }

    private fun row(fid: String, name: String, dir: Boolean, category: Int = if (dir) 0 else 1): Map<String, Any?> =
        mapOf("fid" to fid, "file_name" to name, "dir" to dir, "size" to 1024, "category" to category)

    private fun kit(responses: Map<String, String>, onRequest: (String) -> Unit = {}): QuarkShareKit {
        val store = CloudDriveStore(File(temp.root, "cloud-drives.json"))
        store.save(CloudDriveProvider.QUARK, "__puus=test-cookie", "tester")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val pdir = req.url.queryParameter("pdir_fid").orEmpty()
            onRequest(pdir)
            val body = responses[pdir] ?: """{"status":500,"message":"not found"}"""
            Response.Builder()
                .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(("application/json; charset=utf-8").toMediaType().let { body.toResponseBody(it) })
                .build()
        }.build()
        return QuarkShareKit(store, client)
    }

    @Test
    fun `transfer record survives reload and can be removed`() {
        val file = File(temp.root, "quark-transfers.json")
        val store = QuarkTransferStore(file)
        store.put(QuarkTransferStore.Record(
            itemId = "1001", itemTitle = "云初令", savedName = "H又欠印Lai龍岁 食 饣 官 (2026)",
            topFid = "fid-saved", isDir = true, hitId = "hit-1", hitTitle = "云初令 4K", savedAt = 42L,
        ))
        val reloaded = QuarkTransferStore(file).get("1001")
        assertNotNull(reloaded)
        assertEquals("fid-saved", reloaded!!.topFid)
        assertTrue(reloaded.isDir)
        assertEquals("hit-1", reloaded.hitId)
        store.remove("1001")
        assertNull(QuarkTransferStore(file).get("1001"))
    }

    @Test
    fun `renamed saved folder is restored from record instead of asking to transfer again`() = runBlocking {
        val obfuscated = "H又欠印Lai龍岁 食 饣 官 (2026)"
        val responses = mapOf(
            "0" to fileJson(row("dir-saved", obfuscated, dir = true)),
            "dir-saved" to fileJson(
                row("v1", "4K.mkv", dir = false),
                row("v2", "4K HDR 高码率.mkv", dir = false),
            ),
        )
        val q = kit(responses)

        // 复现：按剧名匹配不到（目录被改名），于是 UI 会继续让用户去转存
        assertNull(DetailSourceHub.diskMatch(q, "云初令"))

        // 修复：按持久化的转存记录 topFid 直接读盘，认出已转存内容
        val record = QuarkTransferStore.Record(
            itemId = "1001", itemTitle = "云初令", savedName = obfuscated,
            topFid = "dir-saved", isDir = true, hitId = "hit-1", savedAt = 42L,
        )
        val match = DetailSourceHub.savedMatch(q, record)
        assertNotNull(match)
        assertEquals(2, match!!.entries.size)
        assertEquals("视频", match.unitLabel)
        assertEquals(setOf("v1", "v2"), match.entries.map { it.file.fid }.toSet())
    }

    @Test
    fun `savedMatch returns null when saved folder was deleted from drive`() = runBlocking {
        val q = kit(mapOf("0" to fileJson(row("dir-saved", "某剧", dir = true))))
        val record = QuarkTransferStore.Record(itemId = "1001", itemTitle = "某剧", topFid = "gone-fid", isDir = true)
        assertNull(DetailSourceHub.savedMatch(q, record))
    }

    @Test
    fun `diskMatch finds title under Padas categorized folders`() = runBlocking {
        val responses = mapOf(
            "0" to fileJson(row("padas", "Padas转存", dir = true)),
            "padas" to fileJson(row("cat-movie", "电影", dir = true)),
            "cat-movie" to fileJson(row("film", "欢迎来龙餐馆 (2026)", dir = true)),
            "film" to fileJson(row("v1", "欢迎来龙餐馆.4K.mkv", dir = false)),
        )
        val match = DetailSourceHub.diskMatch(kit(responses), "欢迎来龙餐馆")
        assertNotNull(match)
        assertEquals("视频", match!!.unitLabel)
        assertEquals("v1", match.entries.first().file.fid)
    }

    @Test
    fun `diskMatch still finds normally named drama folder and aggregates episodes`() = runBlocking {
        val responses = mapOf(
            "0" to fileJson(row("dir-star", "来自星星的你 (2013)【2025-04-09】", dir = true)),
            "dir-star" to fileJson(row("season", "Season 1", dir = true)),
            "season" to fileJson(
                row("e1", "来自星星的你 - S01E01E02 - 第1-2集.mkv", dir = false),
                row("e2", "来自星星的你 - S01E03E04 - 第3-4集.mkv", dir = false),
                row("e3", "来自星星的你 - S01E05E06 - 第5-6集.mkv", dir = false),
            ),
        )
        val match = DetailSourceHub.diskMatch(kit(responses), "来自星星的你")
        assertNotNull(match)
        assertEquals("集", match!!.unitLabel)
        assertEquals(3, match.entries.size)
    }
}
