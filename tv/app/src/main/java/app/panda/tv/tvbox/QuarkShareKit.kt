package app.panda.tv.tvbox

import app.panda.tv.model.Json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 方案 C 核心：电视端转存引擎。
 *
 * 复用 PandaTv 已有的夸克 CAS 扫码 Cookie（CloudDriveStore），
 * 直接调用夸克官方网盘接口完成转存，无需 token / Mac / 桥接服务。
 *
 * 四步流程：
 *   share/token  →  share/detail  →  share/save  →  task 轮询
 *
 * 放置路径：tv/app/src/main/java/app/panda/tv/tvbox/QuarkShareKit.kt
 */
class QuarkShareKit(
    private val store: CloudDriveStore,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build(),
) {
    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    // 转存串行化，避免高频请求触发风控
    private val saveMutex = Mutex()

    /** 转存结果。ok=false 时 msg 为可读原因；topFids 为任务返回的顶层 fid（目录或视频），用于存完直接播放。 */
    data class SaveResult(
        val ok: Boolean,
        val title: String = "",
        val savedCount: Int = 0,
        val msg: String,
        val topFids: List<String> = emptyList(),
    )

    /** 未登录 / Cookie 失效时抛出，UI 应引导重新扫码。 */
    class NotLoggedInException : IllegalStateException("请先到云盘页扫码登录夸克网盘")

    /** 网盘文件条目。 */
    data class QuarkFile(
        val fid: String,
        val name: String,
        val dir: Boolean,
        val size: Long,
        val category: Int,
    )

    /**
     * 可播放直链。夸克 CDN 校验 Cookie / Referer / UA 与取链时的会话，
     * 且必须包含取链响应 Set-Cookie 下发的 Video-Auth 与轮换后的 __puus。
     * 因此 cookie 传的是「基准会话 + 响应新 Cookie」合并后的完整串。
     */
    data class QuarkPlay(
        val title: String,
        val url: String,
        val cookie: String,
        val userAgent: String,
        val referer: String,
        val resolution: String,
        val format: String,
    )

    /** 取当前夸克 Cookie；用项目已有的 CloudDriveScopes 做有效性校验。 */
    private fun requireCookie(): String {
        val account = store.get(CloudDriveProvider.QUARK)
        val credential = account?.credential.orEmpty().trim()
        if (credential.isEmpty() || !CloudDriveScopes.validCredential(CloudDriveProvider.QUARK, credential)) {
            throw NotLoggedInException()
        }
        return credential
    }

    /**
     * 转存整个分享链接到自己的网盘。
     * [toPdirFid] 目标目录 fid（默认 "0" 根目录）；[targetLabel] 仅用于成功文案（如「我的网盘 / Padas转存 / 电影」）。
     * 线程安全、串行执行；失效链接会在第一步被剔除并返回 ok=false。
     */
    suspend fun saveShare(
        shareUrl: String,
        passcode: String = "",
        toPdirFid: String = "0",
        targetLabel: String = "",
    ): SaveResult = withContext(Dispatchers.IO) {
        saveMutex.withLock {
            runCatching {
                val cookie = requireCookie()
                val pwdId = extractPwdId(shareUrl)
                    ?: return@runCatching SaveResult(false, msg = "分享链接无效：无法解析 short id")

                // 步骤 1：换取 stoken，同时校验分享是否失效
                val tokenRoot = postJson(
                    path = "$BASE/share/sharepage/token",
                    body = linkedMapOf("pwd_id" to pwdId, "passcode" to passcode),
                    cookie = cookie,
                    referer = shareUrl,
                )
                if (statusOf(tokenRoot) != 200) {
                    val reason = Json.text( Json.row(tokenRoot)["message"] )
                        ?: "分享已失效或需要提取码"
                    return@runCatching SaveResult(false, msg = "转存失败：$reason")
                }
                val stoken = Json.text(Json.row(Json.row(tokenRoot)["data"])["stoken"])
                    ?: return@runCatching SaveResult(false, msg = "转存失败：未获取到 stoken")

                // 步骤 2：列出分享内文件（顶层），拿 fid 与 share_fid_token
                val detailRoot = getJson(
                    url = "$BASE/share/sharepage/detail?pwd_id=$pwdId&stoken=${enc(stoken)}" +
                        "&pdir_fid=0&force=0&_page=1&_size=50&_fetch_total=1&_sort=file_type:asc,updated_at:desc",
                    cookie = cookie,
                    referer = shareUrl,
                )
                val files = Json.list(Json.row(detailRoot["data"])["list"])
                    .map { Json.row(it) }
                if (files.isEmpty()) {
                    return@runCatching SaveResult(false, msg = "分享内没有可转存的文件")
                }
                val title = files.mapNotNull { Json.text(it["file_name"]) }.firstOrNull().orEmpty()
                val fidList = files.mapNotNull { Json.text(it["fid"]) }
                val tokenList = files.mapNotNull { Json.text(it["share_fid_token"]) }
                if (fidList.isEmpty() || fidList.size != tokenList.size) {
                    return@runCatching SaveResult(false, msg = "分享文件信息不完整")
                }

                // 步骤 3：提交转存任务
                val saveRoot = postJson(
                    path = "$BASE/share/sharepage/save",
                    body = linkedMapOf(
                        "fid_list" to fidList,
                        "fid_token_list" to tokenList,
                        "to_pdir_fid" to toPdirFid.ifBlank { "0" },
                        "pwd_id" to pwdId,
                        "stoken" to stoken,
                        "pdir_fid" to "0",
                        "scene" to "link",
                    ),
                    cookie = cookie,
                    referer = shareUrl,
                )
                if (statusOf(saveRoot) != 200) {
                    val reason = Json.text(Json.row(saveRoot)["message"]) ?: "未知错误"
                    return@runCatching SaveResult(false, msg = "提交转存失败：$reason")
                }
                val taskId = Json.text(Json.row(Json.row(saveRoot)["data"])["task_id"])

                // 步骤 4：轮询任务（最多 30 次 × 600ms ≈ 18s）
                val taskData: Map<String, Any?> = if (taskId != null) {
                    pollTask(taskId, cookie)
                        ?: return@runCatching SaveResult(false, msg = "转存任务超时，请稍后在网盘中查看")
                } else emptyMap()
                val saveAs = Json.row(taskData["save_as"])
                val topFids = (Json.list(saveAs["save_as_top_fids"]) + Json.list(taskData["save_as_top_fids"]))
                    .mapNotNull { Json.text(it) }
                    .distinct()
                SaveResult(
                    ok = true,
                    title = title,
                    savedCount = fidList.size,
                    msg = "转存成功，已存入「${targetLabel.ifBlank { "我的网盘 / 来自:分享" }}」",
                    topFids = topFids,
                )
            }.getOrElse { e ->
                if (e is NotLoggedInException) throw e
                SaveResult(false, msg = "转存失败：${e.message ?: "网络异常"}")
            }
        }
    }

    /**
     * 确保 [parentFid] 下存在名为 [name] 的目录：已有则复用，没有则创建（按需建目录）。
     * POST /1/clouddrive/file —— 已用真机凭证实测（创建后 file/sort 可见）。
     */
    suspend fun ensureDir(parentFid: String, name: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val cookie = requireCookie()
            val existing = listFiles(parentFid).getOrThrow().firstOrNull { it.dir && it.name.trim() == name }
            if (existing != null) return@runCatching existing.fid
            val root = postJson(
                path = "$BASE/file",
                body = linkedMapOf(
                    "pdir_fid" to parentFid,
                    "file_name" to name,
                    "dir_path" to "",
                    "size" to 0,
                ),
                cookie = cookie,
                referer = "https://pan.quark.cn/",
            )
            if (statusOf(root) != 200) {
                error(Json.text(Json.row(root)["message"]) ?: "创建目录失败")
            }
            val created = Json.text(Json.row(root["data"])["fid"]).orEmpty()
            if (created.isNotBlank()) return@runCatching created
            // 少数情况下创建接口不回 fid：再列一次
            listFiles(parentFid).getOrThrow().firstOrNull { it.dir && it.name.trim() == name }?.fid
                ?: error("目录已创建但未找到「$name」")
        }
    }

    /**
     * 列出自己网盘某个目录下的文件（默认根目录）。
     * GET /1/clouddrive/file/sort —— 与转存同一域、同一 Cookie，已实测可用。
     */
    suspend fun listFiles(pdirFid: String = "0"): Result<List<QuarkFile>> = withContext(Dispatchers.IO) {
        runCatching {
            val cookie = requireCookie()
            val root = getJson(
                url = "$BASE/file/sort?pdir_fid=${enc(pdirFid)}&_page=1&_size=100" +
                    "&_fetch_total=1&_sort=file_type:asc,updated_at:desc",
                cookie = cookie,
                referer = "https://pan.quark.cn/",
            )
            if (statusOf(root) != 200) {
                error(Json.text(Json.row(root)["message"]) ?: "读取网盘目录失败（可能登录已过期）")
            }
            Json.list(Json.row(root["data"])["list"]).map { Json.row(it) }.mapNotNull { f ->
                val fid = Json.text(f["fid"]) ?: return@mapNotNull null
                val name = Json.text(f["file_name"]) ?: return@mapNotNull null
                QuarkFile(
                    fid = fid,
                    name = name,
                    dir = f["dir"] == true,
                    size = (f["size"] as? Number)?.toLong() ?: 0L,
                    category = (f["category"] as? Number)?.toInt() ?: 0,
                )
            }
        }
    }

    /** 视频文件后缀，用于判断列表项是否可播。 */
    private val videoExt = Regex("\\.(mp4|mkv|avi|mov|m4v|ts|flv|wmv|mpg|mpeg|rmvb|webm|iso)$", RegexOption.IGNORE_CASE)

    fun isVideo(f: QuarkFile): Boolean =
        !f.dir && (videoExt.containsMatchIn(f.name) || f.category == 1)

    /**
     * 取一个已转存视频的播放直链，按清晰度从高到低返回候选。
     * POST /1/clouddrive/file/v2/play —— 返回 super/high/low 等转码流或原画 raw。
     * 播放时必须携带取链时的 UA / Referer，以及**取链响应 Set-Cookie 里下发的
     * Video-Auth 与轮换后的 __puus**（合并进 Cookie），否则 CDN 远程鉴权返回 412。
     */
    suspend fun resolvePlay(fid: String, title: String): Result<List<QuarkPlay>> = withContext(Dispatchers.IO) {
        runCatching {
            val cookie = requireCookie()   // 基准会话
            val req = Request.Builder()
                .url(withDt("$BASE/file/v2/play"))
                .header("User-Agent", ua)
                .header("Cookie", cookie)
                .header("Referer", "https://pan.quark.cn/")
                .header("Origin", "https://pan.quark.cn")
                .header("Content-Type", "application/json")
                .post(
                    Json.stringify(
                        linkedMapOf(
                            "fid" to fid,
                            "resolutions" to "normal,low,high,super,2k,4k",
                            "supports" to "fmp4,m3u8",
                        ),
                    ).toRequestBody(jsonMedia),
                )
                .build()
            val root: Map<String, Any?>
            val playCookie: String
            client.newCall(req).execute().use { resp ->
                root = Json.parseObject(resp.body?.string().orEmpty())
                playCookie = mergeCookies(cookie, resp.headers("Set-Cookie"))
            }
            if (statusOf(root) != 200) {
                error(Json.text(Json.row(root)["message"]) ?: "获取播放地址失败")
            }
            val rank = mapOf("4k" to 6, "super" to 5, "2k" to 4, "high" to 3, "normal" to 2, "low" to 1)
            val list = Json.list(Json.row(root["data"])["video_list"])
                .map { Json.row(it) }
                .mapNotNull { v ->
                    val vi = Json.row(v["video_info"])
                    val url = Json.text(vi["url"]) ?: Json.text(v["url"]) ?: return@mapNotNull null
                    val res = Json.text(v["resolution"]).orEmpty()
                    QuarkPlay(
                        title = title,
                        url = url,
                        cookie = playCookie,
                        userAgent = ua,
                        referer = "https://pan.quark.cn/",
                        resolution = res,
                        format = Json.text(vi["format"]) ?: Json.text(vi["file_format"]).orEmpty(),
                    ) to (rank[res.lowercase()] ?: 0)
                }
                .sortedByDescending { it.second }
                .map { it.first }
            if (list.isEmpty()) error("该视频暂无可用清晰度（可能仍在转码）")
            list
        }
    }

    /** 轮询转存任务，完成时返回任务 data（含 save_as_top_fids），超时返回 null。 */
    private fun pollTask(taskId: String, cookie: String): Map<String, Any?>? {
        repeat(30) {
            val root = getJson(
                url = "$BASE/task?task_id=$taskId",
                cookie = cookie,
                referer = "https://pan.quark.cn/",
            )
            val data = Json.row(Json.row(root)["data"])
            if ((data["status"] as? Number)?.toInt() == 2) return data
            Thread.sleep(600)
        }
        return null
    }

    private fun postJson(
        path: String,
        body: Map<String, Any?>,
        cookie: String,
        referer: String,
    ): Map<String, Any?> {
        val url = withDt(path)
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", ua)
            .header("Cookie", cookie)
            .header("Referer", referer)
            .header("Content-Type", "application/json")
            .header("Origin", "https://pan.quark.cn")
            .post(Json.stringify(body).toRequestBody(jsonMedia))
            .build()
        return client.newCall(req).execute().use { resp ->
            Json.parseObject(resp.body?.string().orEmpty())
        }
    }

    private fun getJson(url: String, cookie: String, referer: String): Map<String, Any?> {
        val req = Request.Builder()
            .url(withDt(url))
            .header("User-Agent", ua)
            .header("Cookie", cookie)
            .header("Referer", referer)
            .build()
        return client.newCall(req).execute().use { resp ->
            Json.parseObject(resp.body?.string().orEmpty())
        }
    }

    /** 部分接口需要 __dt / __t 反爬参数。 */
    private fun withDt(url: String): String {
        val sep = if (url.contains("?")) "&" else "?"
        return "$url${sep}pr=ucpro&fr=pc&__dt=${UUID.randomUUID().toString().take(3)}&__t=${System.currentTimeMillis()}"
    }

    private fun statusOf(root: Map<String, Any?>): Int =
        (root["status"] as? Number)?.toInt() ?: -1

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    /** 把 Set-Cookie 里的新值（Video-Auth / __puus 等）合并进基准 Cookie 串。 */
    private fun mergeCookies(base: String, setCookies: List<String>): String {
        val map = LinkedHashMap<String, String>()
        fun put(pair: String) {
            val p = pair.trim()
            val i = p.indexOf('=')
            if (i > 0) map[p.substring(0, i).trim()] = p.substring(i + 1).trim()
        }
        base.split(';').forEach(::put)
        setCookies.forEach { put(it.substringBefore(';')) }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    /** 从 https://pan.quark.cn/s/XXXXXXXXXXXX 提取 pwd_id。 */
    private fun extractPwdId(url: String): String? {
        val match = Regex("pan\\.quark\\.cn/s/([A-Za-z0-9]+)").find(url)
        return match?.groupValues?.get(1)?.takeIf { it.length >= 8 }
    }

    private companion object {
        const val BASE = "https://drive-pc.quark.cn/1/clouddrive"
    }
}
