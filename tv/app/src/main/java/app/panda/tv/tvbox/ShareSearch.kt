package app.panda.tv.tvbox

import app.panda.tv.model.Json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 网盘公开分享搜索（S2，§4.9 / §4.11.3）。
 *
 * 默认数据源 WPZSOU：`GET /api/search?q=&provider=quark&page=` 拿资源列表（只有 resourceId），
 * `POST /api/transfers` + 轮询 `GET /api/transfers/{jobId}` 把 resourceId 换成真实夸克分享链接。
 * 搜索 / 转链之外的所有转存动作都由宿主 `TvBoxManager.saveQuarkShare` → 内置插件完成，这里只读。
 */

/** 网盘分享搜索结果条目。 */
data class MediaHit(
    val id: String,
    val title: String,
    val is4K: Boolean,
    val score: Int,
    val size: String,
    val updatedAt: String,
    val linkStatus: String,
) {
    val shareUrl: String get() = "https://pan.quark.cn/s/$id"
}

/** 可替换的分享搜索源（单测可替身；默认 [WpzSouSearch]）。 */
interface ShareSearchSource {
    suspend fun search(query: String, page: Int = 1): Result<List<MediaHit>>
    suspend fun resolveLink(id: String): Result<String>
}

/** 「网盘分享」筛选行：综合 / 最新 / 体积（§4.11.3，无独立状态条）。 */
enum class ShareSort(val label: String) {
    GENERAL("综合"),
    LATEST("最新"),
    SIZE("体积"),
}

object ShareHitSort {
    private val SIZE_RE = Regex("(\\d+(?:\\.\\d+)?)\\s*([KMGT]?)B?", RegexOption.IGNORE_CASE)

    /** 标题里的体积（KB/MB/GB/TB）→ 字节数；取不到返回 0。 */
    fun sizeBytes(size: String): Long {
        val m = SIZE_RE.find(size.trim()) ?: return 0L
        val n = m.groupValues[1].toDoubleOrNull() ?: return 0L
        val unit = m.groupValues[2].uppercase()
        val mul = when (unit) {
            "K" -> 1024.0
            "G" -> 1024.0 * 1024 * 1024
            "T" -> 1024.0 * 1024 * 1024 * 1024
            else -> 1024.0 * 1024
        }
        return (n * mul).toLong()
    }

    fun apply(hits: List<MediaHit>, sort: ShareSort): List<MediaHit> = when (sort) {
        ShareSort.GENERAL -> hits.sortedWith(compareByDescending<MediaHit> { it.score }.thenByDescending { it.updatedAt })
        ShareSort.LATEST -> hits.sortedByDescending { it.updatedAt }
        ShareSort.SIZE -> hits.sortedByDescending { sizeBytes(it.size) }
    }
}

/** 纯解析：WPZSOU `/api/search` 响应 → 条目（滤掉失效项、去重、按画质分与时间降序）。 */
object ShareHitParser {
    fun parse(json: String): List<MediaHit> {
        val root = runCatching { Json.parseObject(json) }.getOrNull() ?: return emptyList()
        return Json.list(root["items"]).mapNotNull { raw ->
            val row = Json.row(raw)
            val id = Json.text(row["id"]) ?: return@mapNotNull null
            val title = Json.text(row["title"]) ?: return@mapNotNull null
            val score = qualityScore(title)
            MediaHit(
                id = id,
                title = title,
                is4K = score >= 100,
                score = score,
                size = extractSize(title),
                updatedAt = Json.text(row["updatedAt"]).orEmpty(),
                linkStatus = Json.text(row["linkStatus"]).orEmpty(),
            )
        }
            .filter { it.linkStatus.equals("available", ignoreCase = true) || it.linkStatus.isEmpty() }
            .sortedWith(compareByDescending<MediaHit> { it.score }.thenByDescending { it.updatedAt })
            .distinctBy { it.title }
    }

    /** 画质打分：4K 高权重，60FPS/HDR 加分，纯享/预告降权（仅用于排序，不是画质承诺）。 */
    fun qualityScore(title: String): Int {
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

    fun extractSize(title: String): String {
        val m = Regex("(\\d+(?:\\.\\d+)?\\s*[KMGT]B)", RegexOption.IGNORE_CASE).find(title)
        return m?.value ?: ""
    }
}

class WpzSouSearch(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build(),
) : ShareSearchSource {

    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    // 服务端要求 Content-Type 精确为 application/json（带 charset 会 415），故自定义 RequestBody。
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
            val body = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("搜索服务返回 ${resp.code}")
                resp.body?.string().orEmpty()
            }
            ShareHitParser.parse(body)
        }
    }

    /** 把 resourceId 换成真实夸克分享链接（异步任务：提交 → 2.5s 轮询，最长 120s）。 */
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
                if (resp.code != 202) throw IllegalStateException("这条分享暂时打不开（${resp.code}）")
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
                        val url = Json.text(result["url"]) ?: throw IllegalStateException("没有拿到有效的分享地址")
                        if (!url.startsWith("https://") || !url.contains("pan.quark.cn")) {
                            throw IllegalStateException("返回的不是夸克分享链接")
                        }
                        return@runCatching url
                    }
                    "failed" -> throw IllegalStateException("这条分享已失效")
                }
            }
            throw IllegalStateException("转链超时，这条分享响应太慢")
        }
    }

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    private companion object {
        const val BASE = "https://wpzsou.com"
    }
}

/** 夸克分享链接 / 口令解析（§4.11.1「添加分享」与分享搜索转存共用）。 */
object QuarkShareLinkParser {
    private val ID_RE = Regex("""pan\.quark\.cn/s/([A-Za-z0-9]+)""")
    private val PWD_RE = Regex("""(?:pwd|密码|提取码)[=:：]?\s*([A-Za-z0-9]{4})""")
    private val BARE_ID_RE = Regex("""^[A-Za-z0-9]{6,20}$""")

    /** 从链接或含链接的口令文本里取分享码；拿不到返回 null。 */
    fun shareId(text: String): String? {
        val clean = text.trim()
        ID_RE.find(clean)?.groupValues?.getOrNull(1)?.let { return it }
        return clean.takeIf { BARE_ID_RE.matches(it) }
    }

    /** 提取码（链接 `?pwd=xxxx` 或「提取码：xxxx」）；没有返回空串。 */
    fun passcode(text: String): String {
        val clean = text.trim()
        Regex("""[?&]pwd=([A-Za-z0-9]{4})""").find(clean)?.groupValues?.getOrNull(1)?.let { return it }
        PWD_RE.find(clean)?.groupValues?.getOrNull(1)?.let { return it }
        return ""
    }

    /** 整段文本是否是一条可识别的夸克分享（用于「添加分享」提交前校验）。 */
    fun looksValid(text: String): Boolean = shareId(text) != null
}
