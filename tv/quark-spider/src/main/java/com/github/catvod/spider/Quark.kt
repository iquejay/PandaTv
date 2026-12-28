package com.github.catvod.spider

import android.content.Context
import android.util.Log
import app.panda.tv.quarkspider.QuarkClient
import app.panda.tv.quarkspider.QuarkCodec
import app.panda.tv.quarkspider.QuarkVersions
import com.github.catvod.crawler.Spider
import org.json.JSONArray
import org.json.JSONObject

/**
 * 自研 TVBox 插件 `csp_Quark`：把夸克网盘做成一个可手动选择的源（§3.1）。
 *
 * - `searchContent`：只读。根目录有「PandaTV转存」（含旧拼写「Padas转存」兼容）时只搜自己网盘
 *   （`vod_id = own:<fid>|<b64url(name)>|<1/0>`）；否则搜公开分享并对 top 1–2 只读探测
 *   （`vod_id = share:<shareId>|<pwd>|<fid>|<b64url(name)>`）。**任何分支都不转存。**
 * - `detailContent`：`own:` / `share:` 都只读列目录，输出单线路（`quark`）逐集列表；
 *   每集播放串为 `qko|fid|index|<b64url(文件名)>`（已转存）或 `qk|shareId|index|<b64url(文件名)>`（未转存）。
 * - `playerContent`：**只接已转存 `qko` token**，`resolvePlay(fid)` 取明文直链并返回 `{url, header, format}`
 *   （Cookie 已合并 `Video-Auth` / 轮换后的 `__puus`）。`qk`（公开分享）直接报错，不自行转存。
 */
class Quark : Spider() {

    private var client: QuarkClient? = null

    override fun init(context: Context, extend: String?) {
        client = QuarkClient(context.applicationContext ?: context)
    }

    override fun searchContent(key: String, quick: Boolean): String {
        val c = client ?: return ""
        val keyword = key.trim()
        if (keyword.isEmpty()) return JSONObject().put("list", JSONArray()).toString()
        val t0 = System.currentTimeMillis()
        val viaOwn = runCatching { c.hasPandaTvRoot() }.getOrDefault(false)
        val list = if (viaOwn) ownList(c, keyword) else shareList(c, keyword)
        Log.i(TAG, "search key=$keyword viaOwn=$viaOwn n=${list.length()} in ${System.currentTimeMillis() - t0}ms")
        return JSONObject().put("list", list).toString()
    }

    private fun ownList(c: QuarkClient, keyword: String): JSONArray {
        val list = JSONArray()
        val own = runCatching { c.searchOwn(keyword) }.getOrElse {
            Log.w(TAG, "searchOwn failed: ${it.message}")
            emptyList()
        }
        for (h in own.take(12)) {
            list.put(
                JSONObject()
                    .put("vod_id", QuarkCodec.encodeOwnId(h.fid, h.name, h.isFolder))
                    .put("vod_name", h.name)
                    .put("vod_remarks", if (h.isFolder) "我的夸克 · ${h.videoCount} 集" else "我的夸克 · 文件")
                    .put("type_name", "夸克网盘·我的"),
            )
        }
        return list
    }

    private fun shareList(c: QuarkClient, keyword: String): JSONArray {
        val list = JSONArray()
        val hits = runCatching { c.searchShares(keyword, 1) }.getOrElse {
            Log.w(TAG, "searchShares failed: ${it.message}")
            return list
        }
        for (h in hits.take(2)) {
            val preview = runCatching { c.inspectShareByResource(h.resourceId) }.getOrNull() ?: continue
            val title = preview.title.ifBlank { h.title }
            list.put(
                JSONObject()
                    .put("vod_id", QuarkCodec.encodeShareId(preview.shareId, preview.pwd, "", title))
                    .put("vod_name", title)
                    .put("vod_remarks", "夸克分享 · ${preview.episodes.size} 集")
                    .put("type_name", "夸克网盘"),
            )
        }
        return list
    }

    override fun detailContent(ids: List<String>?): String {
        val c = client ?: return ""
        val vodId = ids?.firstOrNull()?.trim().orEmpty()
        if (vodId.isEmpty()) return ""
        val t0 = System.currentTimeMillis()
        val vod = when {
            vodId.startsWith("own:") -> detailOwn(c, vodId)
            vodId.startsWith("share:") -> detailShare(c, vodId)
            else -> null
        }
        Log.i(TAG, "detail id=${vodId.take(40)} ok=${vod != null} in ${System.currentTimeMillis() - t0}ms")
        if (vod == null) return ""
        return JSONObject().put("list", JSONArray().put(vod)).toString()
    }

    private fun detailOwn(c: QuarkClient, vodId: String): JSONObject? {
        val ref = QuarkCodec.parseOwnId(vodId) ?: return null
        // 同目录多版本（S3 §4.11.6）：一个电影目录里同时有 4K/1080P/导演剪辑版等版本文件时，
        // 不拆成多集，而是输出多条线路（flag = quark-<版本>），宿主线路面板按版本切换后重新取链。
        if (ref.isFolder) {
            val versions = runCatching { QuarkVersions.detect(c.ownDirectVideos(ref.fid).map { QuarkVersions.File(it.fid, it.name) }) }.getOrNull()
            if (versions != null && versions.size > 1) {
                Log.i(TAG, "detail own versions n=${versions.size} labels=${versions.joinToString("/") { it.label }}")
                val from = versions.joinToString("$$$") { "quark-" + it.label.replace('$', ' ').replace('#', ' ') }
                val url = versions.joinToString("$$$") { v ->
                    "正片\$qko|${v.fid}|0|${QuarkCodec.b64UrlEncode(v.fileName)}"
                }
                return JSONObject()
                    .put("vod_id", vodId)
                    .put("vod_name", ref.name)
                    .put("vod_play_from", from)
                    .put("vod_play_url", url)
            }
        }
        val inspected = runCatching { c.inspectOwn(ref.fid, ref.name, ref.isFolder) }.getOrElse {
            Log.w(TAG, "detail own failed: ${it.message}")
            return null
        }
        val (title, episodes) = inspected
        if (episodes.isEmpty()) return null
        val playUrl = episodes.joinToString("#") { e ->
            "${
                label(e.label, e.index)
            }\$qko|${e.shareFid}|${e.index}|${QuarkCodec.b64UrlEncode(e.fileName)}"
        }
        return JSONObject()
            .put("vod_id", vodId)
            .put("vod_name", title)
            .put("vod_play_from", "quark")
            .put("vod_play_url", playUrl)
    }

    private fun detailShare(c: QuarkClient, vodId: String): JSONObject? {
        val ref = QuarkCodec.parseShareId(vodId) ?: return null
        val preview = runCatching { c.inspectShareByCode(ref.shareId, ref.pwd) }.getOrElse {
            Log.w(TAG, "detail share failed: ${it.message}")
            return null
        }
        if (preview.episodes.isEmpty()) return null
        val playUrl = preview.episodes.joinToString("#") { e ->
            "${
                label(e.label, e.index)
            }\$qk|${preview.shareId}|${e.index}|${QuarkCodec.b64UrlEncode(e.fileName)}"
        }
        return JSONObject()
            .put("vod_id", vodId)
            .put("vod_name", preview.title)
            .put("vod_play_from", "quark")
            .put("vod_play_url", playUrl)
    }

    override fun playerContent(flag: String, id: String, vipFlags: List<String>?): String {
        val c = client ?: return ""
        Log.i(TAG, "play flag=$flag id=${id.take(40)}")
        val parts = id.split('|')
        if (parts.firstOrNull() != "qko") {
            // 公开分享（qk）的取流必须经宿主 saveToPandaTV 转存为 own: fid，插件不自作主张写网盘。
            Log.w(TAG, "reject non-own token: ${parts.firstOrNull()}")
            error("该内容尚未转存，无法直接播放")
        }
        if (parts.size < 2) return ""
        val result = runCatching { c.resolvePlay(parts[1]) }.getOrElse {
            Log.w(TAG, "resolvePlay failed: ${it.message}")
            return ""
        }
        val header = JSONObject()
        for ((k, v) in result.headers) header.put(k, v)
        return JSONObject()
            .put("url", result.url)
            .put("header", header)
            .put("format", result.format)
            .put("resolution", result.resolution)
            .toString()
    }

    /**
     * 宿主经插件 action 通道调用的写操作（JSON 单参）：
     * - `{"op":"list","fid":"0"}` → `{"ok":true,"files":[{"fid","name","dir","size"}]}`
     * - `{"op":"ensureDir","parent":"0","name":"电影"}` → `{"ok":true,"fid":"..."}`
     * - `{"op":"saveShare","shareId":"...","pwd":"","toPdirFid":"..."}` → `{"ok":true,"fids":[...]}`
     * 转存分类与目录布局完全由宿主决定，插件只执行。
     */
    override fun action(actionStr: String): String {
        val c = client ?: return JSONObject().put("ok", false).put("error", "插件未初始化").toString()
        val req = runCatching { JSONObject(actionStr) }.getOrElse {
            return JSONObject().put("ok", false).put("error", "参数格式错误").toString()
        }
        val op = req.optString("op")
        val t0 = System.currentTimeMillis()
        return runCatching {
            when (op) {
                "list" -> {
                    val files = c.listOwnEntries(req.optString("fid", "0").ifBlank { "0" })
                    val arr = JSONArray()
                    for (f in files) {
                        arr.put(
                            JSONObject()
                                .put("fid", f.fid)
                                .put("name", f.name)
                                .put("dir", f.dir)
                                .put("size", f.size)
                                .put("updatedAt", f.updatedAt),
                        )
                    }
                    JSONObject().put("ok", true).put("files", arr)
                }
                "ensureDir" -> {
                    val fid = c.ensureDir(req.optString("parent", "0").ifBlank { "0" }, req.optString("name"))
                    JSONObject().put("ok", true).put("fid", fid)
                }
                "saveShare" -> {
                    val fids = c.saveShare(req.optString("shareId"), req.optString("pwd"), req.optString("toPdirFid", "0").ifBlank { "0" })
                    JSONObject().put("ok", true).put("fids", JSONArray(fids))
                }
                "sharePreview" -> {
                    // 只读预览公开分享（S2 / S8）：resourceId（网盘搜索资源号）或 shareId(+pwd)；未确认前不转存。
                    val resourceId = req.optString("resourceId").trim()
                    val preview = if (resourceId.isNotEmpty()) c.inspectShareByResource(resourceId)
                    else c.inspectShareByCode(req.optString("shareId").trim(), req.optString("pwd"))
                    val eps = JSONArray()
                    for (e in preview.episodes) {
                        eps.put(JSONObject().put("label", e.label).put("name", e.fileName))
                    }
                    JSONObject()
                        .put("ok", true)
                        .put("shareId", preview.shareId)
                        .put("pwd", preview.pwd)
                        .put("title", preview.title)
                        .put("episodes", eps)
                }
                "rename" -> {
                    c.renameFile(req.optString("fid"), req.optString("name"))
                    JSONObject().put("ok", true)
                }
                "remove" -> {
                    val arr = req.optJSONArray("fids") ?: JSONArray()
                    val fids = ArrayList<String>(arr.length())
                    for (i in 0 until arr.length()) arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(fids::add)
                    c.deleteFiles(fids)
                    JSONObject().put("ok", true)
                }
                "move" -> {
                    val arr = req.optJSONArray("fids") ?: JSONArray()
                    val fids = ArrayList<String>(arr.length())
                    for (i in 0 until arr.length()) arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(fids::add)
                    c.moveFiles(fids, req.optString("to").trim())
                    JSONObject().put("ok", true)
                }
                else -> return JSONObject().put("ok", false).put("error", "不支持的操作").toString()
            }
        }.fold(
            onSuccess = { out ->
                Log.i(TAG, "action op=$op ok=true in ${System.currentTimeMillis() - t0}ms")
                out.toString()
            },
            onFailure = { t ->
                Log.w(TAG, "action op=$op ok=false: ${t.message}")
                JSONObject().put("ok", false).put("error", t.message ?: "操作失败").toString()
            },
        )
    }

    private fun label(raw: String, index: Int): String =
        raw.replace('$', ' ').replace('#', ' ').replace("^", " ").trim().ifEmpty { "第${index + 1}集" }

    private companion object {
        const val TAG = "PandaQuarkSpider"
    }
}
