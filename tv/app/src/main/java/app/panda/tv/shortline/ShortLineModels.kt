package app.panda.tv.shortline

import app.panda.tv.model.Base64Codec
import app.panda.tv.model.Json

/**
 * 短剧技术预览线路（§4.12）：四条线路共用统一最小协议契约。
 *
 * 全序固定为 `local-a → local-b → gateway → cloud`，用户手动选择决定互备链起点（`preferred`），
 * 自动切换只改生效线路（active），不改用户偏好。
 */
enum class ShortLineKey(val key: String, val title: String, val requiresConfig: Boolean) {
    LOCAL_A("local-a", "本机直连 A（内置内核）", false),
    LOCAL_B("local-b", "本机直连 B（原生 SDK）", false),
    GATEWAY("gateway", "家庭网关", true),
    CLOUD("cloud", "云端线路", true);

    val sourceKey: String get() = "$PREFIX$key"

    companion object {
        const val PREFIX = "shortline:"
        val ALL = listOf(LOCAL_A, LOCAL_B, GATEWAY, CLOUD)

        fun fromSourceKey(value: String?): ShortLineKey? =
            value?.removePrefix(PREFIX)?.let { k -> ALL.firstOrNull { it.key == k } }

        fun fromKey(value: String?): ShortLineKey? = ALL.firstOrNull { it.key == value }
    }
}

enum class ShortLineStatus { UNCONFIGURED, PROBING, ACTIVE, STANDBY, UNAVAILABLE }

data class ShortLineItem(
    val id: String,
    val title: String,
    val cover: String = "",
    val year: Int? = null,
    val episodes: Int = 0,
    val playUrl: String? = null,
    /** 条目所属分类标签（首页推荐流用：热播 / 最新 / 分类词，空串=普通推荐）。 */
    val category: String = "",
)

/** 首页推荐流的一页：items 为本批新增条目，cursor 为继续加载下一页的游标（空串即没有更多）。 */
data class ShortLineFeedPage(
    val items: List<ShortLineItem> = emptyList(),
    val cursor: String = "",
)

/** 短剧首页推荐涉及的分类词（原生 SDK 线路按这些关键词聚合；界面分类 chip 与之对应）。 */
object ShortLineCategories {
    /** 首屏即可切换的 6 个分类。 */
    val KEYWORDS = listOf("霸总", "甜宠", "逆袭", "重生", "穿越", "复仇")

    /** 滚动加载时继续补充的分类。 */
    val EXTRA = listOf("战神", "闪婚", "萌宝", "神医", "虐恋", "悬疑", "豪门", "赘婿", "年代", "古装")

    const val HOT = "热播"
    const val NEW = "最新"
}

data class ShortLineEpisode(
    val number: Int,
    val label: String,
    val playUrl: String = "",
)

data class ShortLineDetail(
    val id: String,
    val title: String,
    val cover: String = "",
    val episodes: List<ShortLineEpisode> = emptyList(),
)

data class ShortLinePlay(
    val url: String,
    val format: String = "",
    val headers: Map<String, String> = emptyMap(),
)

/** 线路级失败（计入连续失败 / 触发互备顺延）用 [lineLevel] = true；内容级失败为 false。 */
class ShortLineException(message: String, val lineLevel: Boolean = true) : Exception(message)

/** 统一协议四端点的请求构造与返回解析（纯逻辑，可 JVM 单测）。 */
object ShortLineProtocol {

    private val DIRECT_FORMATS = setOf("mp4", "hls", "m3u8", "mov", "m4v", "mkv", "flv", "ts", "mpegts")
    private val REJECT_FORMATS = setOf("vvc", "bytevc2", "bvc2", "encrypted", "cenc", "drm")

    private fun query(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")

    fun probeUrl(baseUrl: String): String = "${base(baseUrl)}/probe"
    fun searchUrl(baseUrl: String, keyword: String, page: Int): String =
        "${base(baseUrl)}/search?keyword=${query(keyword)}&page=${page.coerceAtLeast(1)}"
    fun detailUrl(baseUrl: String, id: String): String = "${base(baseUrl)}/detail?id=${query(id)}"
    fun playUrl(baseUrl: String, id: String, episode: Int): String =
        "${base(baseUrl)}/play?id=${query(id)}&episode=${episode.coerceAtLeast(1)}"

    private fun base(baseUrl: String): String = baseUrl.trim().trimEnd('/')

    fun parseProbe(body: String): Boolean =
        runCatching { Json.parseObject(body)["ok"] == true }.getOrDefault(false)

    fun parseSearch(body: String): List<ShortLineItem> {
        val root = runCatching { Json.parseObject(body) }.getOrNull() ?: return emptyList()
        return Json.list(root["list"]).mapNotNull { raw ->
            val row = Json.row(raw)
            val id = Json.text(row["id"])?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val title = Json.text(row["title"])?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            ShortLineItem(
                id = id,
                title = title,
                cover = Json.text(row["cover"]).orEmpty(),
                year = Json.positiveInt(row["year"]),
                episodes = Json.positiveInt(row["episodes"]) ?: 0,
                playUrl = Json.text(row["playUrl"]),
            )
        }
    }

    fun parseDetail(body: String): ShortLineDetail {
        val root = runCatching { Json.parseObject(body) }.getOrNull() ?: throw ShortLineException("详情返回格式错误")
        val id = Json.text(root["id"]).orEmpty()
        val episodes = Json.list(root["episodes"]).mapIndexedNotNull { index, raw ->
            val row = Json.row(raw)
            val number = Json.positiveInt(row["number"]) ?: (index + 1)
            val label = Json.text(row["label"]) ?: "第${number}集"
            ShortLineEpisode(number = number, label = label, playUrl = Json.text(row["playUrl"]).orEmpty())
        }
        return ShortLineDetail(
            id = id,
            title = Json.text(root["title"]).orEmpty(),
            cover = Json.text(root["cover"]).orEmpty(),
            episodes = episodes,
        )
    }

    fun parsePlay(body: String): ShortLinePlay {
        val root = runCatching { Json.parseObject(body) }.getOrNull() ?: throw ShortLineException("取流返回格式错误")
        val url = Json.text(root["url"]) ?: throw ShortLineException("取流未返回播放地址")
        val headers = Json.row(root["headers"]).mapNotNull { (k, v) ->
            val value = Json.text(v) ?: return@mapNotNull null
            k to value
        }.toMap()
        return ShortLinePlay(url = url, format = Json.text(root["format"]).orEmpty(), headers = headers)
    }

    /** 可播性校验：只接受明文 HTTP(S) 直链（标准 MP4 / HLS），加密或播放器不支持的编码判线路暂不可用。 */
    fun isDirectMediaUrl(url: String, format: String = ""): Boolean {
        val clean = url.trim()
        if (!clean.startsWith("https://", true) && !clean.startsWith("http://", true)) return false
        val fmt = format.trim().lowercase()
        if (fmt in REJECT_FORMATS) return false
        if (fmt.isNotEmpty() && fmt !in DIRECT_FORMATS) return false
        val path = clean.substringBefore('#').substringBefore('?').lowercase()
        if (path.endsWith(".m3u8") || path.endsWith(".mp4")) return true
        if (fmt in DIRECT_FORMATS) return true
        // 无扩展名的本机代理 / CDN 直链：只要不是加密信令（m3u8 key / cenc）就放行
        return !clean.contains("encrypted", true) && !clean.contains("cenc", true)
    }

    /** 条目本地 id：`sl:<originLineKey>|<b64url(remoteId)>`（originLineKey 只记来源，不决定取流线路）。 */
    fun encodeItemId(origin: ShortLineKey, remoteId: String): String =
        "sl:${origin.key}|${Base64Codec.encodeUrl(remoteId.toByteArray(Charsets.UTF_8))}"

    fun decodeRemoteId(itemId: String): String? {
        val rest = itemId.removePrefix("sl:")
        if (rest == itemId) return null
        val token = rest.substringAfter('|', "")
        if (token.isEmpty()) return null
        return runCatching { String(Base64Codec.decode(token), Charsets.UTF_8) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    /** 选集 rawId：`<b64url(remoteId)>|<episode>`。 */
    fun encodeRawId(remoteId: String, episode: Int): String =
        "${Base64Codec.encodeUrl(remoteId.toByteArray(Charsets.UTF_8))}|${episode.coerceAtLeast(1)}"

    /** 解析 rawId；兼容只给了 remoteId 的情况（集数用参数）。 */
    fun decodeRawId(rawId: String, fallbackEpisode: Int = 1): Pair<String, Int> {
        val idx = rawId.lastIndexOf('|')
        if (idx <= 0) return rawId to fallbackEpisode.coerceAtLeast(1)
        val token = rawId.substring(0, idx)
        val ep = rawId.substring(idx + 1).toIntOrNull() ?: return rawId to fallbackEpisode.coerceAtLeast(1)
        val decoded = runCatching { String(Base64Codec.decode(token), Charsets.UTF_8) }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return rawId to ep
        return decoded to ep.coerceAtLeast(1)
    }
}
