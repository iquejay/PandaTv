package app.panda.tv.tvbox

import app.panda.tv.net.PublicNetwork
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

data class HealthProgress(val done: Int, val total: Int, val running: Boolean = true)

/**
 * 源体检：对单个 TvBoxSite 做一次轻量探活（并发上限由调用方控制）。
 * - type 0/1：请求 `ac=list|detail&pg=1&pagesize=1`，至少 1 条带 id+name 的记录算活。
 * - type 3（csp_* 插件 / JS）：固定测试词调一次 search；插件未审批/未缓存直接算 PLUGIN_FAIL，不触发重新授权。
 * - type 4：只校验 HTTP 200。
 * 成功延迟 > [SiteHealth.SLOW_MS] 记 SLOW；失败按原因分类，供 UI 展示。
 */
internal class TvBoxHealthProbe(
    private val runtime: TvBoxSpiderRuntime,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val scripts = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "panda-site-probe").apply { isDaemon = true }
    }

    fun probe(site: TvBoxSite): SiteHealth {
        val key = "tvbox:${site.key}"
        val started = System.nanoTime()
        return try {
            when (site.type) {
                0, 1 -> probeCatalogue(site, key, started)
                3 -> probeScript(site, key, started)
                4 -> probeRemote(site, key, started)
                else -> dead(key, elapsedMs(started), "不支持的站点类型", SiteHealth.FailKind.BAD_PAYLOAD)
            }
        } catch (error: Throwable) {
            val kind = classify(error, site)
            dead(key, elapsedMs(started), error.message.orEmpty().ifBlank { kind.label }, kind)
        }
    }

    private fun probeCatalogue(site: TvBoxSite, key: String, started: Long): SiteHealth {
        val url = TvBoxVodImport.probeUrl(site.api, site.type)
        val (body, _) = PublicNetwork.getText(
            url,
            site.headers,
            connectTimeoutMs = 3_500,
            readTimeoutMs = 5_000,
            limitBytes = 1024 * 1024,
        )
        val latency = elapsedMs(started)
        val items = if (site.type == 0) TvBoxSpiderRuntime.parseXmlVodPayload(body, site.key).items
            else TvBoxSpiderRuntime.parseVodListPayload(body, site.key)
        if (items.none { it.id.isNotBlank() && it.name.isNotBlank() }) {
            return dead(key, latency, "返回为空或无法解析", SiteHealth.FailKind.BAD_PAYLOAD)
        }
        return alive(key, latency)
    }

    private fun probeRemote(site: TvBoxSite, key: String, started: Long): SiteHealth {
        val response = PublicNetwork.openPublic(
            site.api, "GET", site.headers, connectTimeoutMs = 3_500, readTimeoutMs = 5_000,
        )
        try {
            val latency = elapsedMs(started)
            val code = response.statusCode
            return if (code in 200..299) alive(key, latency) else dead(
                key, latency, "HTTP $code",
                when (code) {
                    in 400..499 -> SiteHealth.FailKind.HTTP_4XX
                    in 500..599 -> SiteHealth.FailKind.HTTP_5XX
                    else -> SiteHealth.FailKind.UNREACHABLE
                },
            )
        } finally {
            response.close()
        }
    }

    private fun probeScript(site: TvBoxSite, key: String, started: Long): SiteHealth {
        // 内置夸克插件走自研链路（盘搜搜索预算更长），给更宽的冷启动时间。
        val timeout = if (site.jar.startsWith("asset://")) BUILTIN_PLUGIN_TIMEOUT_MS else PROBE_TIMEOUT_MS
        val future = scripts.submit(Callable { runtime.search(site, PROBE_KEYWORD, quick = false) })
        val items = try {
            future.get(timeout, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            return dead(key, elapsedMs(started), "检测超时", SiteHealth.FailKind.TIMEOUT)
        } catch (execution: ExecutionException) {
            throw execution.cause ?: execution
        }
        val latency = elapsedMs(started)
        if (items.isEmpty()) return dead(key, latency, "搜索无结果", SiteHealth.FailKind.BAD_PAYLOAD)
        return alive(key, latency)
    }

    private fun elapsedMs(started: Long): Int = ((System.nanoTime() - started) / 1_000_000L).toInt()

    private fun alive(key: String, latencyMs: Int): SiteHealth {
        val state = if (latencyMs > SiteHealth.SLOW_MS) SiteHealth.State.SLOW else SiteHealth.State.OK
        return SiteHealth(key, state, latencyMs, clock(), "", null)
    }

    private fun dead(key: String, latencyMs: Int?, detail: String, kind: SiteHealth.FailKind): SiteHealth =
        SiteHealth(key, SiteHealth.State.DEAD, latencyMs, clock(), detail.take(120), kind)

    private fun classify(error: Throwable, site: TvBoxSite): SiteHealth.FailKind {
        val messages = generateSequence(error) { it.cause }.take(8).mapNotNull { it.message }.joinToString(" ")
        return when {
            error is TimeoutException || error is java.net.SocketTimeoutException ||
                error is java.io.InterruptedIOException ||
                messages.contains("超时", true) || messages.contains("timeout", true) -> SiteHealth.FailKind.TIMEOUT
            Regex("（4\\d\\d）|HTTP 4\\d\\d").containsMatchIn(messages) -> SiteHealth.FailKind.HTTP_4XX
            Regex("（5\\d\\d）|HTTP 5\\d\\d").containsMatchIn(messages) -> SiteHealth.FailKind.HTTP_5XX
            site.isJavaScript() -> SiteHealth.FailKind.JS_ERROR
            messages.contains("插件") || messages.contains("JAR") || messages.contains("TVBox 插件") ->
                SiteHealth.FailKind.PLUGIN_FAIL
            else -> SiteHealth.FailKind.UNREACHABLE
        }
    }

    companion object {
        const val PROBE_TIMEOUT_MS = 8_000L
        const val BUILTIN_PLUGIN_TIMEOUT_MS = 30_000L
        const val PROBE_KEYWORD = "爱情"
    }
}
