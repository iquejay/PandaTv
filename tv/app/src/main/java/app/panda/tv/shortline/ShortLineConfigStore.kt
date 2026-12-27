package app.panda.tv.shortline

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * 自建线路（家庭网关 / 云端线路）的 HTTP 客户端：读 `ShortLineConfigStore` 的 baseUrl，
 * 访问统一四端点 `probe / search / detail / play`（§4.12）。普通请求 8s、播放探活 12s。
 */
class ShortLineHttpClient(
    override val key: ShortLineKey,
    private val baseUrl: String,
    private val normalTimeoutMs: Int = 8_000,
    private val playTimeoutMs: Int = 12_000,
) : ShortLineSource {

    override suspend fun probe(): Boolean = withContext(Dispatchers.IO) {
        val body = get(ShortLineProtocol.probeUrl(baseUrl), normalTimeoutMs)
        ShortLineProtocol.parseProbe(body)
    }

    override suspend fun search(keyword: String, page: Int): List<ShortLineItem> = withContext(Dispatchers.IO) {
        val body = get(ShortLineProtocol.searchUrl(baseUrl, keyword, page), normalTimeoutMs)
        ShortLineProtocol.parseSearch(body)
    }

    override suspend fun detail(id: String): ShortLineDetail = withContext(Dispatchers.IO) {
        val body = get(ShortLineProtocol.detailUrl(baseUrl, id), normalTimeoutMs)
        ShortLineProtocol.parseDetail(body)
    }

    override suspend fun play(id: String, episode: Int): ShortLinePlay = withContext(Dispatchers.IO) {
        val body = get(ShortLineProtocol.playUrl(baseUrl, id, episode), playTimeoutMs)
        ShortLineProtocol.parsePlay(body)
    }

    private fun get(url: String, timeoutMs: Int): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Accept", "application/json")
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
            if (code !in 200..299) throw ShortLineException("HTTP $code", lineLevel = true)
            if (text.length > MAX_BODY) throw ShortLineException("响应过大", lineLevel = false)
            return text
        } finally {
            conn.disconnect()
        }
    }

    private companion object {
        const val MAX_BODY = 2 * 1024 * 1024
    }
}

/** 自建线路地址本机存储（§4.12）：仅存本机、不上传；`gateway` / `cloud` 各自独立。 */
class ShortLineConfigStore(private val prefs: android.content.SharedPreferences) {

    fun baseUrl(key: ShortLineKey): String = prefs.getString(prefKey(key), "").orEmpty().trim()

    fun isConfigured(key: ShortLineKey): Boolean = baseUrl(key).isNotEmpty()

    fun put(key: ShortLineKey, baseUrl: String) {
        val clean = baseUrl.trim()
        if (clean.isEmpty()) {
            prefs.edit().remove(prefKey(key)).apply()
            return
        }
        if (!clean.startsWith("http://", true) && !clean.startsWith("https://", true)) return
        prefs.edit().putString(prefKey(key), clean.trimEnd('/')).apply()
    }

    fun clear(key: ShortLineKey) {
        prefs.edit().remove(prefKey(key)).apply()
    }

    private fun prefKey(key: ShortLineKey): String = "shortline_base_url_${key.key}"
}
