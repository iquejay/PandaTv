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
        val list = JSONArray()
        // 1) 账号里已转存的历史资源：命中后直接取链，不转存、不依赖公开分享有效性
        val own = runCatching { c.searchOwn(key) }.getOrDefault(emptyList())
        for (h in own.take(8)) {
            list.put(
                JSONObject()
                    .put("vod_id", "own:${h.fid}|${b64(h.name)}|${if (h.isFolder) "1" else "0"}")
                    .put("vod_name", h.name)
                    .put("vod_remarks", if (h.isFolder) "我的夸克 · ${h.videoCount} 集" else "我的夸克 · 文件")
                    .put("type_name", "夸克网盘·我的"),
            )
        }
        // 2) 公开分享（WPZSOU），只读
        val hits = runCatching { c.searchShares(key, 1) }.getOrElse {
            Log.w(TAG, "search failed: ${it.message}")
            return JSONObject().put("list", list).toString()
        }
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
        val inspected: Pair<String, List<QuarkClient.EpisodeRef>>
        val own: Boolean
        if (vodId.startsWith("own:")) {
            val parts = vodId.split('|')
            if (parts.size < 3) return ""
            val fid = parts[0].removePrefix("own:")
            val name = decode(parts[1])
            val isFolder = parts[2] == "1"
            inspected = runCatching { c.inspectOwn(fid, name, isFolder) }.getOrElse {
                Log.w(TAG, "detail own failed: ${it.message}")
                return ""
            }
            own = true
        } else {
            val resourceId = vodId.removePrefix("res:")
            inspected = runCatching { c.inspectShare(resourceId) }.getOrElse {
                Log.w(TAG, "detail failed: ${it.message}")
                return ""
            }
            own = false
        }
        val (title, episodes) = inspected
        if (episodes.isEmpty()) return ""
        val playUrl = episodes.joinToString("#") { e ->
            val label = e.label.replace('$', ' ').replace('#', ' ').replace("^", " ").trim().ifEmpty { "第${e.index + 1}集" }
            val token = if (own) {
                "qko|${e.shareFid}|${e.index}|${b64(e.fileName)}"
            } else {
                "qk|${e.pwdId}|${e.index}|${b64(e.fileName)}"
            }
            "$label\$$token"
        }
        val vod = JSONObject()
            .put("vod_id", vodId)
            .put("vod_name", title)
            .put("vod_play_from", if (own) "quark-own" else "quark")
            .put("vod_play_url", playUrl)
        return JSONObject().put("list", JSONArray().put(vod)).toString()
    }

    override fun playerContent(flag: String, id: String, vipFlags: List<String>?): String {
        val c = client ?: return ""
        val parts = id.split('|')
        val result = when (parts.firstOrNull()) {
            "qko" -> {
                if (parts.size < 2) return ""
                runCatching { c.playOwn(parts[1]) }.getOrElse {
                    Log.w(TAG, "play own failed: ${it.message}")
                    return ""
                }
            }
            "qk" -> {
                if (parts.size < 4) return ""
                val pwdId = parts[1]
                val index = parts[2].toIntOrNull() ?: 0
                val fileName = decode(parts[3])
                runCatching { c.play(pwdId, index, fileName) }.getOrElse {
                    Log.w(TAG, "play failed: ${it.message}")
                    return ""
                }
            }
            else -> return ""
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

    private fun decode(text: String): String = runCatching {
        String(Base64.decode(text, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP), Charsets.UTF_8)
    }.getOrDefault("")

    private companion object {
        const val TAG = "PandaQuarkSpider"
    }
}
