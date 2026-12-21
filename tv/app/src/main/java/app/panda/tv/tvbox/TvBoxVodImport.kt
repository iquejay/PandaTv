package app.panda.tv.tvbox

import app.panda.tv.model.Json
import app.panda.tv.net.PublicNetwork
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest

internal object TvBoxVodImport {
    private const val MAX_ADDRESSES = 8
    private val http = Regex("^https?://", RegexOption.IGNORE_CASE)
    private val partialPath = Regex("""^(.*?)(/api\.php)?/(provide|seacms|seaxml)(?:/vod)?(/(?:at(?:/(?:xml(?:sea)?|json))?|xml(?:sea)?|json))?$""", RegexOption.IGNORE_CASE)
    private val missingFamily = Regex("""^(.*?/api\.php)(?:/vod)?/(?:at/)?(xml(?:sea)?|json)$""", RegexOption.IGNORE_CASE)
    private val absolute = Regex("""(?:https?://|//)[^\s<>"'`]{1,4096}""", RegexOption.IGNORE_CASE)
    private val cmsPath = Regex("""/api\.php/(?:provide|seacms|seaxml)/vod(?:/|$)""", RegexOption.IGNORE_CASE)
    private val nonVodPath = Regex("""/api\.php/provide/(?:art|actor|role|manga|website|comment)(?:/|$)""", RegexOption.IGNORE_CASE)
    private val href = Regex("""\bhref\s*=\s*["']([^"'<>\s]+)["']""", RegexOption.IGNORE_CASE)
    private val helpPath = Regex("""(?:^|/)(?:help|api|caiji)(?:\.html)?/?(?:[?#]|$)""", RegexOption.IGNORE_CASE)
    private val amp = Regex("&amp;|&#38;", RegexOption.IGNORE_CASE)
    private val cmsParameters = setOf("ac", "wd", "ids", "pg")
    private enum class SiteStatus { Supported, Unsupported, Unavailable }

    data class Parsed(val sites: List<TvBoxSite>, val children: List<TvBoxSubRoute> = emptyList())

    data class Prepared(
        val baseSites: List<TvBoxSite>,
        val children: List<TvBoxSubRoute>,
        val child: TvBoxSubRoute?,
        val childSites: List<TvBoxSite>,
    ) {
        val sites = merge(listOf(baseSites, childSites))
    }

    fun addresses(input: String): List<String> {
        val lines = input.lineSequence().map(String::trim).filter(String::isNotEmpty).distinct().take(MAX_ADDRESSES + 1).toList()
        require(lines.size <= MAX_ADDRESSES) { "一条线路最多添加 8 个地址" }
        return lines.map { line ->
            require(line.length <= 4096 && line.none { it.isWhitespace() || it == '\\' }) { "请每行输入一个有效地址" }
            val raw = if (http.containsMatchIn(line)) line else "https://$line"
            val parsed = URI(raw)
            val authority = parsed.rawAuthority.orEmpty()
            val uri = if (parsed.host == null && '@' !in authority && authority.any { it.code > 127 }) {
                raw.toHttpUrlOrNull()?.toUri() ?: parsed
            } else parsed
            val host = uri.host
            require(uri.userInfo == null && host != null && (http.containsMatchIn(line) || host.contains('.') || host.contains(':'))) {
                "请输入有效的 HTTP 或 HTTPS 地址"
            }
            uri.toString().substringBefore('#')
        }.distinct()
    }

    fun isCmsAddress(address: String): Boolean {
        val path = URI(address).rawPath.trimEnd('/')
        return path.contains("/api.php", ignoreCase = true) ||
            path.endsWith("/inc", ignoreCase = true) || partialPath.matches(path)
    }

    fun endpoint(address: String): String {
        val uri = URI(address)
        val path = uri.rawPath.replace(Regex("""(/api\.php/[^/]+/vod(?:/[^/]+/[^/]+)*?)/ac/(?:list|detail|videolist)(?=/|$)""", RegexOption.IGNORE_CASE), "$1")
        val query = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() && it.substringBefore('=') !in cmsParameters }.joinToString("&")
        return withPath(uri, path, query)
    }

    private fun withPath(uri: URI, path: String, query: String = uri.rawQuery.orEmpty()): String =
        "${uri.scheme}://${uri.rawAuthority}$path" + if (query.isEmpty()) "" else "?$query"

    private fun fallbacks(uri: URI): List<String> {
        val path = uri.rawPath.trimEnd('/')
        val partial = partialPath.matchEntire(path)
        val family = missingFamily.matchEntire(path)
        fun standard(script: String) = listOf(
            "$script/provide/vod/", "$script/provide/vod/at/xml/", "$script/seaxml/vod/at/xml/",
            "$script/seacms/vod/at/xml/", "$script/Seacms/vod/",
        )
        val paths = when {
            partial != null -> {
                val (_, prefix, script, family, format) = partial.groupValues
                val complete = "$prefix${script.ifEmpty { "/api.php" }}/$family/vod/"
                val output = when {
                    format.endsWith("xmlsea", true) -> "xmlsea"
                    format.endsWith("json", true) -> "json"
                    else -> "xml"
                }
                val formatted = "${complete}at/$output/"
                when {
                    format.isEmpty() -> listOf(complete, formatted)
                    format.equals("/at", true) -> listOf(formatted, complete)
                    else -> listOf(formatted)
                }
            }
            family != null -> listOf("${family.groupValues[1]}/provide/vod/at/${family.groupValues[2].lowercase()}/")
            Regex("/api\\.php(?:/vod)?$", RegexOption.IGNORE_CASE).containsMatchIn(path) -> standard(path.replace(Regex("/vod$", RegexOption.IGNORE_CASE), ""))
            path.endsWith("/inc", ignoreCase = true) -> listOf("$path/api.php")
            path.substringAfterLast('/').contains('.') -> emptyList()
            else -> standard("$path/api.php") + listOf("$path/inc/api.php", "$path/api.php")
        }
        return paths.map { withPath(uri, it) }
    }

    fun catalogueType(body: String): Int? {
        val value = body.trim().removePrefix("\uFEFF").trimStart()
        if (Regex("^(?:<\\?xml\\b|<rss\\b)", RegexOption.IGNORE_CASE).containsMatchIn(value)) {
            if (!value.contains(Regex("""^(?:<\?xml[^>]*>\s*)?<rss\b""", RegexOption.IGNORE_CASE)) || value.contains("<!DOCTYPE", true)) return null
            val list = Regex("""<list\b([^>]*)(?:/>|>(.*?)</list>)""", RegexOption.DOT_MATCHES_ALL).find(value) ?: return null
            if (TvBoxSpiderRuntime.parseXmlVodPayload(value, "").items.any { it.id.isNotBlank() && it.name.isNotBlank() }) return 0
            if (list.groupValues[2].isBlank() && list.groupValues[1].contains(Regex("""\b(?:page|pagecount|recordcount)\s*="""))) return 0
            return null
        }
        val root = runCatching { Json.parseObject(value) }.getOrNull() ?: return null
        val list = root["list"] as? List<*> ?: return null
        if (list.any { value ->
                val row = Json.row(value)
                val id = row["vod_id"]
                (id is Number || id is String && id.isNotBlank()) && Json.text(row["vod_name"]) != null
            }) return 1
        val count = root["total"]?.toString() == "0" && (root["page"] != null || root["class"] is List<*>)
        return if (list.isEmpty() && (count || root["pagecount"]?.toString() == "0")) 1 else null
    }

    fun cmsSite(body: String, address: String): TvBoxSite? {
        if (nonVodPath.containsMatchIn(URI(address).path)) return null
        val type = catalogueType(body) ?: return null
        val url = endpoint(address)
        val host = URI(url).host ?: return null
        return TvBoxSite(key = url, name = host, type = type, api = url)
    }

    private fun probe(address: String, type: Int? = null, title: String? = null): String {
        val uri = URI(if (type == 4) address else endpoint(address))
        val xml = type == 0 || uri.path.contains("/at/xml", true) || uri.rawQuery.orEmpty().split('&').any {
            it.equals("at=xml", true) || it.equals("at=xmlsea", true)
        }
        val params = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() && it.substringBefore('=') !in setOf("wd", "pg", "pagesize") }
        val action = if (type == 4) emptyList() else listOf("ac=" + if (xml) "videolist" else "detail")
        val search = title?.let { listOf("wd=" + URLEncoder.encode(it.trim().take(64), "UTF-8")) }.orEmpty()
        return withPath(uri, uri.rawPath, (params + action + search + listOf("pg=1", "pagesize=1")).joinToString("&"))
    }

    /** 体外探活用的列表请求地址（`ac=list|detail&pg=1&pagesize=1`）。 */
    fun probeUrl(api: String, type: Int): String = probe(api, type, null)

    private fun advertised(body: String, address: String): List<String> {
        val links = absolute.findAll(body).map { it.value } + href.findAll(body).map { it.groupValues[1] }.filter { it.startsWith('/') }
        return links.filter { it.contains("/api.php/", ignoreCase = true) }.mapNotNull {
            val url = runCatching { URI(PublicNetwork.resolveUrl(address, it.replace(amp, "&"))) }.getOrNull() ?: return@mapNotNull null
            if (cmsPath.containsMatchIn(url.path.orEmpty())) endpoint(url.toString()) else null
        }.distinct().take(16).sortedByDescending { Regex("/provide/vod/?(?:\\?[^#]*)?$", RegexOption.IGNORE_CASE).containsMatchIn(it) }.take(4).toList()
    }

    private fun helpAddress(body: String, address: String): String? {
        val page = URI(address)
        return href.findAll(body).mapNotNull { match ->
            val target = match.groupValues[1]
            if (!helpPath.containsMatchIn(target)) return@mapNotNull null
            val resolved = runCatching { URI(PublicNetwork.resolveUrl(address, target.replace(amp, "&"))) }.getOrNull() ?: return@mapNotNull null
            resolved.toString().takeIf { resolved.scheme == page.scheme && resolved.rawAuthority == page.rawAuthority && resolved.path != page.path }
        }.firstOrNull()
    }

    private fun checkSite(site: TvBoxSite, read: (String, Map<String, String>) -> Pair<String, String>, title: String = "电影"): SiteStatus {
        val address = runCatching { PublicNetwork.validatePublicUrl(site.api) }.getOrNull() ?: return SiteStatus.Unsupported
        if (nonVodPath.containsMatchIn(address.path)) return SiteStatus.Unsupported
        val (body, finalUrl) = try { read(probe(site.api, site.type, title), site.headers) }
        catch (error: Exception) {
            return if (error.message?.contains(Regex("[（(](?:404|410)[）)]")) == true || PublicNetwork.unreachableHere(error)) {
                SiteStatus.Unsupported
            } else SiteStatus.Unavailable
        }
        if (nonVodPath.containsMatchIn(URI(finalUrl).path)) return SiteStatus.Unsupported
        val supported = catalogueType(body) != null || runCatching {
            val root = Json.parseObject(body)
            val entries = root["list"] as? List<*>
            entries?.isEmpty() == true || (site.type == 4 && Json.list(root["class"]).any { value ->
                val group = Json.row(value)
                group["type_id"] != null && Json.text(group["type_name"]) != null
            })
        }.getOrDefault(false)
        return if (supported) SiteStatus.Supported else SiteStatus.Unsupported
    }

    fun read(address: String, fetch: (String, Map<String, String>) -> Pair<String, String>): Parsed {
        if (nonVodPath.containsMatchIn(URI(address).path)) return Parsed(emptyList())
        var unusableCatalogue = false
        val verified = mutableSetOf<Pair<Int, String>>()
        fun identify(body: String, url: String): Parsed? {
            val site = cmsSite(body, url) ?: return null
            if (!verified.add(site.type to site.api)) return null
            val records = if (site.type == 0) TvBoxSpiderRuntime.parseXmlVodPayload(body, "").items
                else TvBoxSpiderRuntime.parseVodListPayload(body, "")
            val title = records.firstOrNull { it.name.isNotBlank() }?.name ?: "电影"
            when (checkSite(site, fetch, title)) {
                SiteStatus.Supported -> return Parsed(listOf(site))
                SiteStatus.Unsupported -> unusableCatalogue = true
                SiteStatus.Unavailable -> Unit
            }
            return null
        }
        val first = runCatching { fetch(address, emptyMap()) }.getOrNull()
        if (first != null) {
            identify(first.first, first.second)?.let { return it }
            val parsed = runCatching {
                val json = TvBoxConfigParser.decodePayloadText(first.first.toByteArray(Charsets.UTF_8))
                TvBoxConfigParser.parseJsonText(json, first.second)
            }.getOrNull()
            when (parsed) {
                is ParsedTvBoxPayload.MultiRepo -> return Parsed(emptyList(), parsed.subRoutes
                    .filter { runCatching { PublicNetwork.validatePublicUrl(it.url) }.isSuccess }.distinctBy { it.url }.take(50))
                is ParsedTvBoxPayload.SingleConfig -> if (parsed.config.sites.isNotEmpty()) {
                    val sites = parsed.config.sites.asSequence().filter { it.searchable && (it.type == 0 || it.type == 1 || it.type == 4) }
                        .take(32).filter { checkSite(it, fetch) != SiteStatus.Unsupported }.toList()
                    return Parsed(sites)
                }
                is ParsedTvBoxPayload.LiveOnly -> return Parsed(emptyList())
                null -> Unit
            }
        }
        val resolved = endpoint(first?.second ?: address)
        val uri = URI(resolved)
        val candidates = ArrayList<String>()
        if (uri.path.contains(".php", ignoreCase = true) || uri.path.trimEnd('/').endsWith("/vod", ignoreCase = true)) candidates.add(resolved)
        if (first != null && Regex("^\\s*<(?:!doctype\\s+html|html\\b)", RegexOption.IGNORE_CASE).containsMatchIn(first.first)) {
            val links = advertised(first.first, first.second)
            if (links.isNotEmpty()) candidates.addAll(links)
            else helpAddress(first.first, first.second)?.let { help ->
                val page = runCatching { fetch(help, emptyMap()) }.getOrNull()
                if (page != null && PublicNetwork.originOf(URI(page.second)) == PublicNetwork.originOf(URI(first.second))) {
                    candidates.addAll(advertised(page.first, page.second))
                }
            }
        }
        candidates.addAll(fallbacks(uri))
        for (candidate in candidates.distinct()) {
            val request = runCatching { probe(candidate) }.getOrNull() ?: continue
            if (request == address) continue
            val response = runCatching { fetch(request, emptyMap()) }.getOrNull() ?: continue
            // The preview's page size is only useful for this request.
            val target = URI(response.second)
            val originalLimit = URI(candidate).rawQuery.orEmpty().split('&').filter { it.substringBefore('=') == "pagesize" }
            val query = (target.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() && it.substringBefore('=') != "pagesize" } + originalLimit).joinToString("&")
            identify(response.first, withPath(target, target.rawPath, query))?.let { return it }
        }
        if (unusableCatalogue) return Parsed(emptyList())
        throw IllegalArgumentException("未识别到点播接口，请检查地址")
    }

    fun merge(groups: List<List<TvBoxSite>>): List<TvBoxSite> {
        val sites = LinkedHashMap<Triple<Int, String, Map<String, String>>, TvBoxSite>()
        for (index in 0 until 32) {
            for (group in groups) {
                val site = group.getOrNull(index) ?: continue
                val api = if (site.type == 4) site.api else endpoint(site.api)
                val identity = Triple(site.type, api, site.headers)
                if (identity in sites) continue
                val key = MessageDigest.getInstance("SHA-256")
                    .digest(Json.stringify(listOf(site.type, api, site.headers.toSortedMap())).toByteArray(Charsets.UTF_8))
                    .take(12).joinToString("") { "%02x".format(it) }
                sites[identity] = site.copy(key = key, api = api)
                if (sites.size == 32) return sites.values.toList()
            }
        }
        return sites.values.toList()
    }

    fun prepare(addresses: List<String>, preferredChild: String?, fetch: (String, Map<String, String>) -> Pair<String, String>): Prepared {
        val parsed = addresses.map { read(it, fetch) }
        require(parsed.all { it.sites.isNotEmpty() || it.children.isNotEmpty() }) { "线路中没有可用的点播站点" }
        val baseSites = merge(parsed.map { it.sites })
        val children = parsed.flatMap { it.children }.distinctBy { canonicalTvBoxUrl(it.url) }.take(50).toMutableList()
        val preferredUrl = preferredChild?.let(::canonicalTvBoxUrl)
        for (child in children.sortedByDescending { canonicalTvBoxUrl(it.url) == preferredUrl }) {
            val result = runCatching { read(child.url, fetch) }.getOrNull() ?: continue
            if (result.sites.isNotEmpty()) return Prepared(baseSites, children, child, result.sites)
            children.remove(child)
        }
        require(baseSites.isNotEmpty()) { "线路中没有可用的点播站点" }
        return Prepared(baseSites, children, null, emptyList())
    }

    fun savedSites(json: String?): List<TvBoxSite> = json?.let {
        (TvBoxConfigParser.parseJsonText(it, "") as? ParsedTvBoxPayload.SingleConfig)?.config?.sites
    }.orEmpty()

    fun encode(sites: List<TvBoxSite>): String = Json.stringify(mapOf("sites" to sites.map { site ->
        mapOf("key" to site.key, "name" to site.name, "type" to site.type, "api" to site.api, "headers" to site.headers)
    }))
}
