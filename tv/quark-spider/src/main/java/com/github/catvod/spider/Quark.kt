package com.github.catvod.spider

import android.content.Context
import android.util.Base64
import android.util.Log
import app.panda.tv.quarkspider.QuarkClient
import com.github.catvod.crawler.Spider
import org.json.JSONArray
import org.json.JSONObject

/**
 * 自研 TVBox 插件 `csp_Quark`：把夸克网盘做成一个可手动选择的源。
 *
 * - `searchContent`：公开分享搜索（WPZSOU），只读、不转存；`vod_id = res:<resourceId>`。
 * - `detailContent`：转链 → 只读探测分享目录 → 剧集聚合，输出单线路（`quark`）逐集列表。
 *   每集播放串为 `qk|<pwdId>|<index>|<base64url(文件名)>`。
 * - `playerContent`：首次播放才转存（按 pwdId 去重）→ 在自己的网盘定位该集 → 取直链，
 *   返回 `{ url, header, format }`（Cookie 已合并 `Video-Auth` / 轮换后的 `__puus`）。
 */
class Quark : Spider() {

    private var client: QuarkClient? = null

    override fun init(context: Context, extend: String?) {
        client = QuarkClient(context.applicationContext ?: context)
    }

    override fun searchContent(key: String, quick: Boolean): String {
        val c = client ?: return ""
        val hits = runCatching { c.searchShares(key, 1) }.getOrElse {
            Log.w(TAG, "search failed: ${it.message}")
            return ""
        }
        val list = JSONArray()
        for (h in hits.take(12)) {
            list.put(
                JSONObject()
                    .put("vod_id", "res:${h.resourceId}")
                    .put("vod_name", h.title)
                    .put("vod_remarks", listOf(h.size, h.updatedAt.take(10)).filter { it.isNotBlank() }.joinToString(" "))
                    .put("type_name", "夸克网盘"),
            )
        }
        return JSONObject().put("list", list).toString()
    }

    override fun detailContent(ids: List<String>?): String {
        val c = client ?: return ""
        val vodId = ids?.firstOrNull()?.trim().orEmpty()
        if (vodId.isEmpty()) return ""
        val resourceId = vodId.removePrefix("res:")
        val inspected = runCatching { c.inspectShare(resourceId) }.getOrElse {
            Log.w(TAG, "detail failed: ${it.message}")
            return ""
        }
        val (title, episodes) = inspected
        if (episodes.isEmpty()) return ""
        val playUrl = episodes.joinToString("#") { e ->
            val label = e.label.replace('$', ' ').replace('#', ' ').replace("^", " ").trim().ifEmpty { "第${e.index + 1}集" }
            val token = "qk|${e.pwdId}|${e.index}|${b64(e.fileName)}"
            "$label\$$token"
        }
        val vod = JSONObject()
            .put("vod_id", vodId)
            .put("vod_name", title)
            .put("vod_play_from", "quark")
            .put("vod_play_url", playUrl)
        return JSONObject().put("list", JSONArray().put(vod)).toString()
    }

    override fun playerContent(flag: String, id: String, vipFlags: List<String>?): String {
        val c = client ?: return ""
        val parts = id.split('|')
        if (parts.size < 4 || parts[0] != "qk") return ""
        val pwdId = parts[1]
        val index = parts[2].toIntOrNull() ?: 0
        val fileName = runCatching {
            String(Base64.decode(parts[3], Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP), Charsets.UTF_8)
        }.getOrDefault("")
        val result = runCatching { c.play(pwdId, index, fileName) }.getOrElse {
            Log.w(TAG, "play failed: ${it.message}")
            return ""
        }
        val header = JSONObject()
        for ((k, v) in result.headers) header.put(k, v)
        return JSONObject()
            .put("url", result.url)
            .put("header", header)
            .put("format", result.format)
            .toString()
    }

    private fun b64(text: String): String =
        Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    private companion object {
        const val TAG = "PandaQuarkSpider"
    }
}
