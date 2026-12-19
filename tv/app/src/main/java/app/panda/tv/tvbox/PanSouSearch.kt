package app.panda.tv.tvbox

import app.panda.tv.model.Json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.LinkedHashMap
import java.util.concurrent.TimeUnit

/**
 * 方案 C 网盘搜索源。
 *
 * 默认数据源 WPZSOU（movie-4k-hub 技能已在用、实测可用），
 * 抽象为 [ShareSearchSource] 接口，可替换为 PanSou 或其他盘搜。
 *
 * 搜索分两步：
 *   1) GET  /api/search      → 资源列表（只有 resourceId，非真实链接）
 *   2) POST /api/transfers   → 转链任务；轮询 /api/transfers/{jobId} → 真实夸克链接
 *
 * 放置路径：tv/app/src/main/java/app/panda/tv/tvbox/PanSouSearch.kt
 */

/** 搜索结果条目。 */
data class MediaHit(
    val id: String,          // resourceId，用于换真实链接
    val title: String,
    val is4K: Boolean,
    val score: Int,
    val size: String,
    val updatedAt: String,
    val linkStatus: String,
) {
    val shareUrl: String get() = "https://pan.quark.cn/s/$id"
}

/** 可替换的搜索源接口。 */
interface ShareSearchSource {
    suspend fun search(query: String, page: Int = 1): Result<List<MediaHit>>
    suspend fun resolveLink(id: String): Result<String>
}

class WpzSouSearch(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build(),
) : ShareSearchSource {

    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    // 服务端严格校验 Content-Type 必须为精确的 application/json；
    // 带 "; charset=utf-8" 会返回 415 TRANSFER_INVALID_REQUEST。
    // OkHttp 的 String.toRequestBody() 会自动追加 "; charset=utf-8"，且 BridgeInterceptor
    // 会用 body.contentType() 覆盖手动 header，故必须自定义 RequestBody 精确返回。
    private val jsonMedia = "application/json".toMediaType()

    private fun jsonBody(text: String) = object : okhttp3.RequestBody() {
        override fun contentType() = jsonMedia
        override fun writeTo(sink: okio.BufferedSink) {
            sink.writeString(text, Charsets.UTF_8)
        }
    }

    override suspend fun search(query: String, page: Int): Result<List<MediaHit>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "$BASE/api/search?q=${enc(query)}&provider=quark&page=$page"
            val req = Request.Builder().url(url).header("User-Agent", ua).build()
            val root = client.newCall(req).execute().use { resp ->
                Json.parseObject(resp.body?.string().orEmpty())
            }
            val items = Json.list(root["items"]).map { Json.row(it) }
            items.mapNotNull { row ->
                val id = Json.text(row["id"]) ?: return@mapNotNull null
                val title = Json.text(row["title"]) ?: return@mapNotNull null
                MediaHit(
                    id = id,
                    title = title,
                    is4K = qualityScore(title) >= 100,
                    score = qualityScore(title),
                    size = extractSize(title),
                    updatedAt = Json.text(row["updatedAt"]).orEmpty(),
                    linkStatus = Json.text(row["linkStatus"]).orEmpty(),
                )
            }
                // 失效的不进列表；按画质分降序、更新时间降序
                .filter { it.linkStatus.equals("available", ignoreCase = true) || it.linkStatus.isEmpty() }
                .sortedWith(compareByDescending<MediaHit> { it.score }.thenByDescending { it.updatedAt })
                .distinctBy { it.title }
        }
    }

    /**
     * 把 resourceId 换成真实夸克分享链接。
     * 异步任务：POST /api/transfers → jobId → 轮询 /api/transfers/{jobId}。
     */
    override suspend fun resolveLink(id: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val postReq = Request.Builder()
                .url("$BASE/api/transfers")
                .header("User-Agent", ua)
                .header("Content-Type", "application/json")
                .header("Cache-Control", "no-store")
                .post(jsonBody(Json.stringify(linkedMapOf("resourceId" to id, "provider" to "quark"))))
                .build()
            val jobRoot = client.newCall(postReq).execute().use { resp ->
                if (resp.code != 202) throw IllegalStateException("转链请求失败 (${resp.code})")
                Json.parseObject(resp.body?.string().orEmpty())
            }
            val jobId = Json.text(jobRoot["jobId"]) ?: throw IllegalStateException("转链服务未返回任务号")

            val deadline = System.currentTimeMillis() + 120_000L
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(2500)
                val pollReq = Request.Builder()
                    .url("$BASE/api/transfers/$jobId")
                    .header("User-Agent", ua)
                    .header("Cache-Control", "no-store")
                    .build()
                val st = client.newCall(pollReq).execute().use { resp ->
                    if (!resp.isSuccessful) null else Json.parseObject(resp.body?.string().orEmpty())
                } ?: continue
                when (Json.text(st["status"])) {
                    "succeeded" -> {
                        val result = Json.row(st["result"])
                        if (Json.text(result["isDemo"]).equals("true", true)) {
                            throw IllegalStateException("演示链接不可用")
                        }
                        val url = Json.text(result["url"]) ?: throw IllegalStateException("未获得有效分享地址")
                        if (!url.startsWith("https://") || !url.contains("pan.quark.cn")) {
                            throw IllegalStateException("返回的不是夸克链接")
                        }
                        return@runCatching url
                    }
                    "failed" -> throw IllegalStateException("该资源分享已失效")
                }
            }
            throw IllegalStateException("转链超时，该资源响应过慢")
        }
    }

    /** 画质打分：4K 高权重，60FPS/HDR 加分，纯享/预告降权。 */
    private fun qualityScore(title: String): Int {
        val t = title.uppercase()
        var s = 0
        if ("4K" in t) s += 100
        if ("60FPS" in t || "60帧" in t) s += 20
        if ("HDR" in t || "10BIT" in t) s += 15
        if ("臻彩" in t) s += 10
        if ("中字" in t) s += 5
        if ("1080P" in t) s += 30
        if ("纯享" in t || "预告" in t || "花絮" in t) s -= 20
        return s
    }

    private fun extractSize(title: String): String {
        val m = Regex("(\\d+(?:\\.\\d+)?\\s*[KMG]B)", RegexOption.IGNORE_CASE).find(title)
        return m?.value ?: ""
    }

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    private companion object {
        const val BASE = "https://wpzsou.com"
    }
}
