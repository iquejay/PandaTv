package app.panda.tv.quarkspider

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 夸克网盘插件侧客户端（纯同步 OkHttp + org.json，不依赖 App 的任何类）。
 *
 * - 凭证：宿主 `SpiderContext.syncCloud` 会把已登录的 Cookie 写到插件私有 prefs / 文件；
 *   这里按 prefs → `.quark` → `quark_cookie.txt` → `TV/cloud_drives.json` 的顺序读取。
 * - 搜索：只用公开的分享搜索（WPZSOU），**不转存**。
 * - 取链：`playerContent` 时才转存（按 pwdId 去重缓存到 `quark-saved.json`），再定位文件取直链。
 */
internal class QuarkClient(private val context: Context) {

    class ShareHit(val resourceId: String, val title: String, val size: String, val score: Int, val updatedAt: String)

    /** 自己网盘里已转存的历史资源：fid 可直接取链，无需再转存。 */
    class OwnHit(val fid: String, val name: String, val path: String, val videoCount: Int, val isFolder: Boolean)

    class ShareFile(val fid: String, val name: String, val dir: Boolean, val size: Long, val category: Int)

    class PlayStream(val url: String, val cookie: String, val resolution: String, val format: String)

    class PlayResult(val url: String, val headers: Map<String, String>, val format: String)

    class NotLoggedIn : IllegalStateException("请先到云盘页扫码登录夸克网盘")

    // 转链服务（wpzsou）严格校验 Content-Type 必须为精确的 application/json；
    // OkHttp 的 String.toRequestBody() 会自动追加 "; charset=utf-8"，且 BridgeInterceptor 用 body.contentType() 覆盖 header，
    // 因此统一用自定义 RequestBody 精确返回（与原生 PanSouSearch 一致）。
    private val jsonMedia = "application/json".toMediaType()

    private fun exactJson(text: String): RequestBody = object : RequestBody() {
        override fun contentType() = jsonMedia
        override fun writeTo(sink: okio.BufferedSink) {
            sink.writeString(text, Charsets.UTF_8)
        }
    }
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
    private val saveLock = Any()
    private val playLock = Any()
    private val playCache = HashMap<String, Pair<PlayStream, Long>>()
    private val savedCacheLock = Any()

    // ---------------------------------------------------------------- 凭证

    private fun cookie(): String {
        val fromPrefs = runCatching {
            context.getSharedPreferences("${context.packageName}_preferences", Context.MODE_PRIVATE)
                .getString(".quark", null)
        }.getOrNull()?.trim().orEmpty()
        if (fromPrefs.isNotEmpty()) return fromPrefs
        val candidates = listOf(
            File(context.filesDir, ".quark"),
            File(context.filesDir, "quark_cookie.txt"),
            File(context.filesDir, "quark.txt"),
            File(context.filesDir, "TV/quark_cookie.txt"),
        )
        for (f in candidates) {
            val text = runCatching { if (f.isFile) f.readText().trim() else "" }.getOrDefault("")
            if (text.isNotEmpty()) return text
        }
        val combined = File(context.filesDir, "TV/cloud_drives.json")
        val fromCombined = runCatching {
            if (combined.isFile) JSONObject(combined.readText()).optString("quark_cookie", "").trim() else ""
        }.getOrDefault("")
        if (fromCombined.isNotEmpty()) return fromCombined
        throw NotLoggedIn()
    }

    fun hasCredential(): Boolean = runCatching { cookie() }.isSuccess

    // ---------------------------------------------------------------- 搜索（公开分享，只读）

    fun searchShares(query: String, page: Int = 1): List<ShareHit> {
        val url = "https://wpzsou.com/api/search?q=${enc(query)}&provider=quark&page=$page"
        val root = JSONObject(getText(url, mapOf("User-Agent" to UA_BROWSER)))
        val items = root.optJSONArray("items") ?: JSONArray()
        val out = ArrayList<ShareHit>(items.length())
        for (i in 0 until items.length()) {
            val row = items.optJSONObject(i) ?: continue
            val id = row.optString("id").trim()
            val title = row.optString("title").trim()
            if (id.isEmpty() || title.isEmpty()) continue
            val status = row.optString("linkStatus").trim()
            if (status.isNotEmpty() && !status.equals("available", ignoreCase = true)) continue
            out.add(ShareHit(id, title, extractSize(title), qualityScore(title), row.optString("updatedAt").trim()))
        }
        return out.sortedWith(compareByDescending<ShareHit> { it.score }.thenByDescending { it.updatedAt })
            .distinctBy { it.title }
    }

    // ---------------------------------------------------------------- 搜索（自己网盘里已转存的历史资源，只读）

    /**
     * 在自己网盘里按文件名找已转存的资源。命中后直接对 fid 取链，不经过转存。
     * 广度优先下钻，但优先遍历「Padas转存」等转存目录，并收紧预算：
     * 最多访问 24 个目录 / 3 层，根目录只看转存相关夹 + 6 个其它夹，避免账号文件多时拖慢搜索。
     * （通常有转存记录的条目走宿主快路径，不进这里。）
     */
    fun searchOwn(query: String): List<OwnHit> {
        val needle = normalize(query)
        if (needle.isEmpty()) return emptyList()
        val root = listOwn("0") ?: return emptyList()
        val out = ArrayList<OwnHit>()
        val rootDirs = ArrayList<ShareFile>()
        for (f in root) {
            val matched = normalize(f.name).contains(needle)
            if (f.dir) {
                if (matched) {
                    val videos = collectOwnVideos(f.fid, 3)
                    if (videos.isNotEmpty()) out.add(OwnHit(f.fid, f.name, "", videos.size, true))
                } else {
                    rootDirs.add(f)
                }
            } else if ((f.category == 1 || QuarkEpisodes.isVideoName(f.name)) && matched) {
                out.add(OwnHit(f.fid, f.name, "", 0, false))
            }
            if (out.size >= 12) break
        }
        if (out.isNotEmpty()) return out.sortedWith(compareByDescending<OwnHit> { it.isFolder }.thenByDescending { it.videoCount })

        // 转存相关目录优先（尤其「Padas转存 / 分类 / 条目」新布局），其它根目录只取前几个
        val priority = rootDirs.sortedBy { f ->
            when {
                f.name.trim() == "Padas转存" -> 0
                f.name.contains("转存") || f.name.contains("来自") || f.name.contains("分享") -> 1
                else -> 2
            }
        }
        var otherRoots = 0
        val roots = ArrayList<ShareFile>()
        for (f in priority) {
            val related = f.name.trim() == "Padas转存" || f.name.contains("转存") || f.name.contains("来自") || f.name.contains("分享")
            if (!related) {
                if (otherRoots >= SEARCH_OWN_MAX_OTHER_ROOTS) continue
                otherRoots++
            }
            roots.add(f)
        }

        var visited = 1 // 根目录已读
        fun scan(seed: ShareFile, path: String, depth: Int, queue: java.util.ArrayDeque<Triple<String, String, Int>>) {
            if (visited >= SEARCH_OWN_MAX_DIRS || out.size >= 12) return
            val children = listOwn(seed.fid) ?: return
            visited++
            for (f in children) {
                val matched = normalize(f.name).contains(needle)
                if (f.dir) {
                    if (matched) {
                        val videos = collectOwnVideos(f.fid, 3)
                        if (videos.isNotEmpty()) out.add(OwnHit(f.fid, f.name, path, videos.size, true))
                    } else if (depth < 3) {
                        queue.add(Triple(f.fid, if (path.isEmpty()) f.name else "$path/${f.name}", depth + 1))
                    }
                } else if ((f.category == 1 || QuarkEpisodes.isVideoName(f.name)) && matched) {
                    out.add(OwnHit(f.fid, f.name, path, 0, false))
                }
                if (out.size >= 12) return
            }
        }

        // 先完整走完「Padas转存」这棵子树（分类 → 条目），再看其它根目录
        val ordered = roots.sortedBy { if (it.name.trim() == "Padas转存") 0 else 1 }
        for (seed in ordered) {
            if (visited >= SEARCH_OWN_MAX_DIRS || out.size >= 12) break
            val queue = java.util.ArrayDeque<Triple<String, String, Int>>()
            scan(seed, seed.name, 1, queue)
            while (queue.isNotEmpty() && visited < SEARCH_OWN_MAX_DIRS && out.size < 12) {
                val (fid, path, depth) = queue.removeFirst()
                val children = listOwn(fid) ?: continue
                visited++
                for (f in children) {
                    val matched = normalize(f.name).contains(needle)
                    if (f.dir) {
                        if (matched) {
                            val videos = collectOwnVideos(f.fid, 3)
                            if (videos.isNotEmpty()) out.add(OwnHit(f.fid, f.name, path, videos.size, true))
                        } else if (depth < 3) {
                            queue.add(Triple(f.fid, "$path/${f.name}", depth + 1))
                        }
                    } else if ((f.category == 1 || QuarkEpisodes.isVideoName(f.name)) && matched) {
                        out.add(OwnHit(f.fid, f.name, path, 0, false))
                    }
                    if (out.size >= 12) break
                }
            }
        }
        return out.sortedWith(compareByDescending<OwnHit> { it.isFolder }.thenByDescending { it.videoCount })
    }

    private fun normalize(name: String): String =
        name.lowercase().replace(Regex("[\\s_·\\-]+"), "")

    private fun collectOwnVideos(fid: String, maxDepth: Int): List<ShareFile> {
        val videos = ArrayList<ShareFile>()
        val seen = HashSet<String>()
        fun walk(id: String, depth: Int) {
            if (depth > maxDepth || !seen.add(id)) return
            val children = listOwn(id) ?: return
            for (c in children) {
                if (c.dir) walk(c.fid, depth + 1)
                else if (c.category == 1 || QuarkEpisodes.isVideoName(c.name)) videos.add(c)
            }
        }
        walk(fid, 0)
        return videos
    }

    /** 自己网盘的目录/文件 → 剧集表； EpisodeRef 的 shareUrl/pwdId 留空，播放时走 playOwn。 */
    fun inspectOwn(fid: String, name: String, isFolder: Boolean): Pair<String, List<EpisodeRef>> {
        cookie()
        if (!isFolder) return name to listOf(EpisodeRef("", "", fid, 0, "正片", name, true))
        val videos = collectOwnVideos(fid, 3).sortedBy { it.name }
        check(videos.isNotEmpty()) { "目录内没有可播放的视频" }
        val group = QuarkEpisodes.group(videos.map { QuarkEpisodes.File(it.fid, it.name, it.dir, it.size) }, name)
        if (group != null) {
            return group.title to group.entries.mapIndexed { index, e ->
                EpisodeRef("", "", e.file.fid, index, e.label, e.file.name, e.main)
            }
        }
        val single = videos.size == 1
        return name to videos.mapIndexed { index, f ->
            EpisodeRef("", "", f.fid, index, if (single) "正片" else f.name.substringBeforeLast('.').trim().ifEmpty { "第${index + 1}集" }, f.name, true)
        }
    }

    /** 已转存的历史资源：fid 直接取链，跳过转存/定位。 */
    fun playOwn(fid: String): PlayResult {
        cookie()
        val stream = resolveStream(fid)
        val format = if (stream.format.contains("m3u8", true) || stream.url.contains(".m3u8", true)) "hls" else "mp4"
        return PlayResult(
            url = stream.url,
            headers = linkedMapOf(
                "Cookie" to stream.cookie,
                "Referer" to "https://pan.quark.cn/",
                "Origin" to "https://pan.quark.cn",
                "User-Agent" to UA_BROWSER,
            ),
            format = format,
        )
    }

    /** WPZSOU 资源号 → 真实夸克分享链接（异步任务轮询）。 */
    fun resolveShareLink(resourceId: String): String {
        val body = JSONObject().put("resourceId", resourceId).put("provider", "quark").toString()
        val jobText = postRaw(
            "https://wpzsou.com/api/transfers",
            exactJson(body),
            mapOf("User-Agent" to UA_BROWSER, "Content-Type" to "application/json", "Cache-Control" to "no-store"),
        )
        val jobId = JSONObject(jobText).optString("jobId")
        check(jobId.isNotEmpty()) { "转链服务未返回任务号" }
        val deadline = System.currentTimeMillis() + 45_000L
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(2000)
            val st = JSONObject(getText("https://wpzsou.com/api/transfers/$jobId", mapOf("User-Agent" to UA_BROWSER, "Cache-Control" to "no-store")))
            when (st.optString("status")) {
                "succeeded" -> {
                    val result = st.optJSONObject("result") ?: JSONObject()
                    if (result.optString("isDemo").equals("true", true)) error("演示链接不可用")
                    val url = result.optString("url", "")
                    check(url.startsWith("https://") && url.contains("pan.quark.cn")) { "返回的不是夸克链接" }
                    return url
                }
                "failed" -> error("该资源分享已失效")
            }
        }
        error("转链超时，该资源响应过慢")
    }

    // ---------------------------------------------------------------- 分享只读（不转存）

    private class ShareSession(val pwdId: String, val shareUrl: String, val stoken: String)

    private fun shareSession(shareUrl: String): ShareSession {
        val pwdId = Regex("pan\\.quark\\.cn/s/([A-Za-z0-9]+)").find(shareUrl)?.groupValues?.get(1)
            ?.takeIf { it.length >= 8 } ?: error("分享链接无效")
        val passcode = Regex("[?&]pwd=([A-Za-z0-9]+)").find(shareUrl)?.groupValues?.get(1).orEmpty()
        val body = JSONObject().put("pwd_id", pwdId).put("passcode", passcode).toString()
        val root = JSONObject(
            postJson("$BASE/share/sharepage/token", body, shareUrl),
        )
        if (root.optInt("status") != 200) error(root.optString("message").ifBlank { "分享已失效或需要提取码" })
        val stoken = root.optJSONObject("data")?.optString("stoken").orEmpty()
        check(stoken.isNotEmpty()) { "未获取到 stoken" }
        return ShareSession(pwdId, shareUrl, stoken)
    }

    private fun shareChildren(session: ShareSession, pdirFid: String): List<ShareFile> {
        val url = "$BASE/share/sharepage/detail?pwd_id=${enc(session.pwdId)}&stoken=${enc(session.stoken)}" +
            "&pdir_fid=${enc(pdirFid)}&force=0&_page=1&_size=100&_fetch_total=1&_sort=file_type:asc,updated_at:desc"
        val root = JSONObject(getJson(url, session.shareUrl))
        val list = root.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
        val out = ArrayList<ShareFile>(list.length())
        for (i in 0 until list.length()) {
            val f = list.optJSONObject(i) ?: continue
            val fid = f.optString("fid").trim()
            val name = f.optString("file_name").trim()
            if (fid.isEmpty() || name.isEmpty()) continue
            out.add(ShareFile(fid, name, f.optBoolean("dir", false), f.optLong("size", 0L), f.optInt("category", 0)))
        }
        return out
    }

    /** 进分享目录收集视频文件：根目录 + 向下最多 3 层目录（剧集通常在分享里的一个文件夹中）。 */
    private fun collectShareVideos(session: ShareSession): List<ShareFile> {
        val videos = ArrayList<ShareFile>()
        val visited = HashSet<String>()
        fun walk(fid: String, depth: Int) {
            if (depth > 3 || !visited.add(fid)) return
            val children = shareChildren(session, fid)
            for (c in children) {
                if (c.dir) walk(c.fid, depth + 1)
                else if (c.category == 1 || QuarkEpisodes.isVideoName(c.name)) videos.add(c)
            }
        }
        walk("0", 0)
        return videos
    }

    /**
     * 只读探测分享并生成剧集表：返回 (标题, 集列表)。不调用转存。
     * 集列表至少 1 项；每项带上分享里的 fid 与文件名（转存后按文件名定位）。
     */
    fun inspectShare(resourceId: String): Pair<String, List<EpisodeRef>> {
        val shareUrl = resolveShareLink(resourceId)
        val session = shareSession(shareUrl)
        val videos = collectShareVideos(session)
        check(videos.isNotEmpty()) { "分享内没有可播放的视频" }
        val sorted = videos.sortedBy { it.name }
        val fallbackTitle = sorted.first().name.substringBeforeLast('.').trim()
        val group = QuarkEpisodes.group(sorted.map { QuarkEpisodes.File(it.fid, it.name, it.dir, it.size) }, fallbackTitle)
        if (group != null) {
            return group.title to group.entries.mapIndexed { index, e ->
                EpisodeRef(shareUrl, session.pwdId, e.file.fid, index, e.label, e.file.name, e.main)
            }
        }
        val single = sorted.size == 1
        return fallbackTitle to sorted.mapIndexed { index, f ->
            val label = if (single) "正片" else f.name.substringBeforeLast('.').trim().ifEmpty { "第${index + 1}集" }
            EpisodeRef(shareUrl, session.pwdId, f.fid, index, label, f.name, true)
        }
    }

    class EpisodeRef(
        val shareUrl: String,
        val pwdId: String,
        val shareFid: String,
        val index: Int,
        val label: String,
        val fileName: String,
        val main: Boolean,
    )

    // ---------------------------------------------------------------- 转存 + 定位 + 取链

    private class SavedTarget(val dirFid: String = "", val videoFid: String = "")

    private fun savedFile() = File(context.filesDir, "quark-saved.json")

    private fun loadSaved(): MutableMap<String, SavedTarget> {
        val out = HashMap<String, SavedTarget>()
        runCatching {
            val f = savedFile()
            if (!f.isFile) return@runCatching
            val root = JSONObject(f.readText())
            for (key in root.keys()) {
                val o = root.optJSONObject(key) ?: continue
                out[key] = SavedTarget(o.optString("dirFid", ""), o.optString("videoFid", ""))
            }
        }
        return out
    }

    private fun rememberSaved(pwdId: String, target: SavedTarget) {
        synchronized(savedCacheLock) {
            val map = loadSaved()
            map[pwdId] = target
            runCatching {
                val root = JSONObject()
                for ((k, v) in map) root.put(k, JSONObject().put("dirFid", v.dirFid).put("videoFid", v.videoFid))
                val tmp = File(savedFile().path + ".tmp")
                tmp.writeText(root.toString())
                tmp.renameTo(savedFile())
            }
        }
    }

    private fun listOwn(pdirFid: String): List<ShareFile>? {
        val url = "$BASE/file/sort?pdir_fid=${enc(pdirFid)}&_page=1&_size=200&_fetch_total=1&_sort=file_type:asc,updated_at:desc"
        val root = runCatching { JSONObject(getJson(url, "https://pan.quark.cn/")) }.getOrNull() ?: return null
        if (root.optInt("status") != 200) return null
        val list = root.optJSONObject("data")?.optJSONArray("list") ?: return null
        val out = ArrayList<ShareFile>(list.length())
        for (i in 0 until list.length()) {
            val f = list.optJSONObject(i) ?: continue
            val fid = f.optString("fid").trim()
            val name = f.optString("file_name").trim()
            if (fid.isEmpty() || name.isEmpty()) continue
            out.add(ShareFile(fid, name, f.optBoolean("dir", false), f.optLong("size", 0L), f.optInt("category", 0)))
        }
        return out
    }

    private fun saveShare(shareUrl: String, pwdId: String): List<String> {
        val cookie = cookie()
        val tokenBody = JSONObject().put("pwd_id", pwdId).put("passcode", "").toString()
        val tokenRoot = JSONObject(postJson("$BASE/share/sharepage/token", tokenBody, shareUrl))
        if (tokenRoot.optInt("status") != 200) error("分享已失效：" + tokenRoot.optString("message").ifBlank { "无法转存" })
        val stoken = tokenRoot.optJSONObject("data")?.optString("stoken").orEmpty()
        check(stoken.isNotEmpty()) { "未获取到 stoken" }
        val detailRoot = JSONObject(
            getJson(
                "$BASE/share/sharepage/detail?pwd_id=${enc(pwdId)}&stoken=${enc(stoken)}" +
                    "&pdir_fid=0&force=0&_page=1&_size=50&_fetch_total=1&_sort=file_type:asc,updated_at:desc",
                shareUrl,
            ),
        )
        val files = detailRoot.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
        val fids = ArrayList<String>()
        val tokens = ArrayList<String>()
        for (i in 0 until files.length()) {
            val f = files.optJSONObject(i) ?: continue
            fids.add(f.optString("fid"))
            tokens.add(f.optString("share_fid_token"))
        }
        check(fids.isNotEmpty() && fids.size == tokens.size) { "分享文件信息不完整" }
        val saveBody = JSONObject()
            .put("fid_list", JSONArray(fids))
            .put("fid_token_list", JSONArray(tokens))
            .put("to_pdir_fid", "0")
            .put("pwd_id", pwdId)
            .put("stoken", stoken)
            .put("pdir_fid", "0")
            .put("scene", "link")
            .toString()
        val saveRoot = JSONObject(postJson("$BASE/share/sharepage/save", saveBody, shareUrl))
        if (saveRoot.optInt("status") != 200) error("提交转存失败：" + saveRoot.optString("message").ifBlank { "未知错误" })
        val taskId = saveRoot.optJSONObject("data")?.optString("task_id").orEmpty()
        if (taskId.isEmpty()) return emptyList()
        repeat(30) {
            val task = JSONObject(getJson("$BASE/task?task_id=$taskId", "https://pan.quark.cn/"))
            val data = task.optJSONObject("data")
            if (data != null && data.optInt("status") == 2) {
                val out = LinkedHashSet<String>()
                val saveAs = data.optJSONObject("save_as")
                for (arr in listOf(saveAs?.optJSONArray("save_as_top_fids"), data.optJSONArray("save_as_top_fids"))) {
                    if (arr == null) continue
                    for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotEmpty() }?.let(out::add)
                }
                return out.toList()
            }
            Thread.sleep(600)
        }
        error("转存任务超时，请稍后在网盘里查看")
    }

    private fun locateSaved(pwdId: String, shareUrl: String): SavedTarget {
        val existing = synchronized(savedCacheLock) { loadSaved()[pwdId] }
        if (existing != null && (existing.dirFid.isNotEmpty() || existing.videoFid.isNotEmpty())) return existing
        val topFids = saveShare(shareUrl, pwdId)
        var result: SavedTarget? = null
        for (fid in topFids) {
            val children = listOwn(fid)
            if (children != null && children.isNotEmpty()) {
                result = SavedTarget(dirFid = fid)
                break
            }
            result = SavedTarget(videoFid = fid)
            break
        }
        val target = result ?: error("转存后未找到文件")
        if (target.dirFid.isNotEmpty() || target.videoFid.isNotEmpty()) rememberSaved(pwdId, target)
        return target
    }

    /**
     * 插件播放主流程：转存（去重）→ 在自己的网盘定位该集 → 取直链。
     * 编码：`qk|<pwdId>|<index>|<base64url(fileName)>`（shareUrl 由宿主从 detailContent 的 episode.url 之外不再提供，
     * 这里按 pwdId 拼回标准分享地址）。
     */
    fun play(pwdId: String, index: Int, fileName: String): PlayResult {
        cookie() // 未登录时尽早给出可读错误
        val shareUrl = "https://pan.quark.cn/s/$pwdId"
        val target = synchronized(saveLock) { locateSaved(pwdId, shareUrl) }
        val fid: String = if (target.videoFid.isNotEmpty()) {
            target.videoFid
        } else {
            val children = listOwn(target.dirFid) ?: error("读取转存目录失败")
            val videos = children.filter { !it.dir && (it.category == 1 || QuarkEpisodes.isVideoName(it.name)) }.sortedBy { it.name }
            check(videos.isNotEmpty()) { "转存目录中没有可播放的视频" }
            val byName = videos.firstOrNull { it.name == fileName }
                ?: videos.firstOrNull { it.name.substringBeforeLast('.').trim() == fileName.substringBeforeLast('.').trim() }
            (byName ?: videos[index.coerceIn(0, videos.size - 1)]).fid
        }
        val stream = resolveStream(fid)
        val format = if (stream.format.contains("m3u8", true) || stream.url.contains(".m3u8", true)) "hls" else "mp4"
        return PlayResult(
            url = stream.url,
            headers = linkedMapOf(
                "Cookie" to stream.cookie,
                "Referer" to "https://pan.quark.cn/",
                "Origin" to "https://pan.quark.cn",
                "User-Agent" to UA_BROWSER,
            ),
            format = format,
        )
    }

    private fun resolveStream(fid: String): PlayStream {
        val now = System.currentTimeMillis()
        synchronized(playLock) {
            playCache[fid]?.takeIf { now - it.second < 60_000L }?.let { return it.first }
        }
        val cookie = cookie()
        val url = withDt("$BASE/file/v2/play")
        val body = JSONObject()
            .put("fid", fid)
            .put("resolutions", "normal,low,high,super,2k,4k")
            .put("supports", "fmp4,m3u8")
            .toString()
        val req = Request.Builder().url(url)
            .header("User-Agent", UA_BROWSER)
            .header("Cookie", cookie)
            .header("Referer", "https://pan.quark.cn/")
            .header("Origin", "https://pan.quark.cn")
            .header("Content-Type", "application/json")
            .post(exactJson(body))
            .build()
        val root: JSONObject
        val playCookie: String
        client.newCall(req).execute().use { resp ->
            root = JSONObject(resp.body?.string().orEmpty())
            playCookie = mergeCookies(cookie, resp.headers("Set-Cookie"))
        }
        if (root.optInt("status") != 200) error(root.optString("message").ifBlank { "获取播放地址失败" })
        val list = root.optJSONObject("data")?.optJSONArray("video_list") ?: JSONArray()
        val rank = mapOf("4k" to 6, "super" to 5, "2k" to 4, "high" to 3, "normal" to 2, "low" to 1)
        val picked = ArrayList<Triple<PlayStream, Int, String>>()
        for (i in 0 until list.length()) {
            val v = list.optJSONObject(i) ?: continue
            val vi = v.optJSONObject("video_info") ?: JSONObject()
            val url = vi.optString("url").ifEmpty { v.optString("url") }
            if (url.isEmpty()) continue
            val res = v.optString("resolution").lowercase()
            val format = vi.optString("format").ifEmpty { v.optString("file_format") }
            picked.add(Triple(PlayStream(url, playCookie, res, format), rank[res] ?: 0, res))
        }
        check(picked.isNotEmpty()) { "该视频暂无可用清晰度（可能仍在转码）" }
        // 夸克 low/normal/high 档转码在部分文件上黑屏：有更高档就不用低档
        val better = picked.filter { it.second >= 4 || it.third == "4k" || it.third == "2k" || it.third == "super" }
        val stream = (better.ifEmpty { picked }).maxByOrNull { it.second }!!.first
        synchronized(playLock) { playCache[fid] = stream to System.currentTimeMillis() }
        return stream
    }

    // ---------------------------------------------------------------- HTTP helpers

    private fun postJson(path: String, jsonBody: String, referer: String): String {
        val cookie = cookie()
        return postRaw(
            withDt(path),
            exactJson(jsonBody),
            mapOf(
                "User-Agent" to UA_BROWSER,
                "Cookie" to cookie,
                "Referer" to referer,
                "Origin" to "https://pan.quark.cn",
                "Content-Type" to "application/json",
            ),
        )
    }

    private fun getJson(url: String, referer: String): String {
        val cookie = cookie()
        return getText(withDt(url), mapOf("User-Agent" to UA_BROWSER, "Cookie" to cookie, "Referer" to referer))
    }

    private fun getText(url: String, headers: Map<String, String>): String {
        val builder = Request.Builder().url(url)
        for ((k, v) in headers) builder.header(k, v)
        client.newCall(builder.build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("HTTP ${resp.code} ${text.take(160).replace('\n', ' ')}")
            return text
        }
    }

    private fun postRaw(url: String, body: okhttp3.RequestBody, headers: Map<String, String>): String {
        val builder = Request.Builder().url(url).post(body)
        for ((k, v) in headers) builder.header(k, v)
        client.newCall(builder.build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful && resp.code != 202) error("HTTP ${resp.code} ${text.take(160).replace('\n', ' ')}")
            return text
        }
    }

    private fun withDt(url: String): String {
        val sep = if (url.contains("?")) "&" else "?"
        return "$url${sep}pr=ucpro&fr=pc&__dt=${UUID.randomUUID().toString().take(3)}&__t=${System.currentTimeMillis()}"
    }

    /** 把 Set-Cookie 里的新值（Video-Auth / 轮换后的 __puus）合并进基准 Cookie 串。 */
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

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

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

    private fun extractSize(title: String): String =
        Regex("(\\d+(?:\\.\\d+)?\\s*[KMG]TB?)", RegexOption.IGNORE_CASE).find(title)?.value ?: ""

    companion object {
        private const val BASE = "https://drive-pc.quark.cn/1/clouddrive"
        private const val SEARCH_OWN_MAX_DIRS = 24
        private const val SEARCH_OWN_MAX_OTHER_ROOTS = 6
        const val UA_BROWSER =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    }
}
