package app.panda.tv.tvbox

import app.panda.tv.model.Json
import app.panda.tv.storage.writeAtomic
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

data class SpiderJarSpec(val url: String, val md5: String)

internal fun TvBoxConfig.jarFor(site: TvBoxSite): SpiderJarSpec? {
    if (site.type != 3 || site.isJavaScript()) return null
    val (url, md5) = if (site.jar.isBlank()) spider to spiderMd5 else TvBoxConfigParser.splitSpider(site.jar, sourceUrl)
    return url.takeIf { it.isNotBlank() }?.let { SpiderJarSpec(it, md5) }
}

internal fun TvBoxConfig.parserJar(): SpiderJarSpec? = spider.takeIf { it.isNotBlank() }?.let { SpiderJarSpec(it, spiderMd5) }

class SpiderJarReview internal constructor(
    internal val route: String,
    val spec: SpiderJarSpec,
    val sha256: String,
)

internal class SpiderJarTrust(
    private val approvalsFile: File,
    private val jarDir: File,
    private val download: (String) -> ByteArray,
    /** 读取随 App 内置的插件（`asset://<name>`）；内置插件视同已批准且共享云盘凭证。 */
    private val assetReader: ((String) -> ByteArray)? = null,
) {
    data class Approval(val sha256: String, val shareCloud: Boolean)
    data class AuthorizedJar(val file: File, val approval: Approval)

    private val lock = Any()
    private var approvals: Map<String, Approval> = readApprovals()
    private val assetJars = ConcurrentHashMap<String, Pair<String, ByteArray>>()

    fun reload() = synchronized(lock) { approvals = readApprovals() }

    private fun assetName(spec: SpiderJarSpec): String? =
        spec.url.takeIf { it.startsWith(ASSET_PREFIX, ignoreCase = true) }
            ?.substring(ASSET_PREFIX.length)?.substringBefore('?')?.trim()?.takeIf { it.isNotEmpty() }

    private fun assetPayload(name: String): Pair<String, ByteArray> {
        val reader = checkNotNull(assetReader) { "内置 TVBox 插件不可用" }
        return assetJars.getOrPut(name) {
            val payload = reader(name)
            require(payload.size in 1..MAX_JAR_BYTES) { "内置插件大小无效" }
            digest(payload) to payload
        }
    }

    private fun assetApproval(spec: SpiderJarSpec): Approval? {
        val name = assetName(spec) ?: return null
        return Approval(assetPayload(name).first, shareCloud = true)
    }

    fun current(route: String, spec: SpiderJarSpec): Approval? = assetApproval(spec) ?: synchronized(lock) {
        approvals = readApprovals()
        approvals[key(route, spec)]
    }

    fun sharedContextIds(): List<String> = synchronized(lock) {
        approvals = readApprovals()
        approvals.entries.filter { it.value.shareCloud }.map { (key, approval) -> contextId(key, approval.sha256) }
    }

    fun review(route: String, spec: SpiderJarSpec): SpiderJarReview {
        val payload = validatedPayload(spec)
        val sha256 = digest(payload)
        cacheJar(sha256, payload)
        return SpiderJarReview(route, spec, sha256)
    }

    fun approve(review: SpiderJarReview, shareCloud: Boolean) = synchronized(lock) {
        val jar = jarFile(review.sha256)
        require(isVerified(jar, review.sha256)) { "插件文件已改变，请重新检查" }
        update { it + (key(review.route, review.spec) to Approval(review.sha256, shareCloud)) }
    }

    fun revoke(route: String, spec: SpiderJarSpec) = synchronized(lock) {
        update { it - key(route, spec) }
    }

    fun authorizedJar(route: String, spec: SpiderJarSpec): AuthorizedJar {
        assetApproval(spec)?.let { approval ->
            val jar = jarFile(approval.sha256)
            if (!isVerified(jar, approval.sha256)) cacheJar(approval.sha256, assetPayload(checkNotNull(assetName(spec))).second)
            return AuthorizedJar(jar, approval)
        }
        val approval = current(route, spec) ?: throw IOException("请在线路页确认 TVBox 插件")
        val jar = jarFile(approval.sha256)
        if (!isVerified(jar, approval.sha256)) {
            val payload = validatedPayload(spec)
            require(digest(payload) == approval.sha256) { "插件已更新，请在线路页重新确认" }
            cacheJar(approval.sha256, payload)
        }
        require(approval == current(route, spec)) { "插件授权已改变" }
        return AuthorizedJar(jar, approval)
    }

    private fun validatedPayload(spec: SpiderJarSpec): ByteArray {
        require(spec.md5.isEmpty() || MD5.matches(spec.md5)) { "插件 MD5 格式无效" }
        val raw = download(spec.url)
        require(raw.size in 1..MAX_JAR_BYTES) { "插件文件大小无效" }
        val payload = TvBoxSpiderRuntime.extractZipPayload(raw)
        require(spec.md5.isEmpty() || digest(raw, "MD5") == spec.md5 || digest(payload, "MD5") == spec.md5) {
            "插件 MD5 校验失败"
        }
        return payload
    }

    private fun cacheJar(sha256: String, payload: ByteArray) = synchronized(lock) {
        val target = jarFile(sha256)
        if (isVerified(target, sha256)) return@synchronized
        if (!jarDir.isDirectory && !jarDir.mkdirs()) throw IOException("无法创建插件目录")
        val temporary = File.createTempFile("spider-", ".part", jarDir)
        try {
            FileOutputStream(temporary).use {
                require(temporary.setReadOnly()) { "无法保护插件文件" }
                it.write(payload)
                it.fd.sync()
            }
            ZipFile(temporary).use {
                require(it.getEntry("classes.dex")?.isDirectory == false) { "插件缺少 Android DEX" }
            }
            if (target.exists() && !target.delete()) throw IOException("无法替换损坏的插件文件")
            if (!temporary.renameTo(target)) throw IOException("无法保存插件文件")
        } finally {
            if (temporary.exists()) {
                temporary.setWritable(true)
                temporary.delete()
            }
        }
    }

    private fun jarFile(sha256: String) = File(jarDir, "$sha256.jar")

    private fun isVerified(file: File, sha256: String): Boolean = runCatching {
        if (!file.isFile || file.length() !in 1L..MAX_JAR_BYTES.toLong()) return@runCatching false
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use {
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val read = it.read(buffer)
                if (read < 0) break
                hash.update(buffer, 0, read)
            }
        }
        hash.digest().toHex() == sha256 && file.setReadOnly()
    }.getOrDefault(false)

    private fun readApprovals(): Map<String, Approval> = runCatching {
        Json.parseObject(approvalsFile.readText()).mapNotNull { (key, raw) ->
            val row = Json.row(raw)
            val sha256 = Json.text(row["sha256"]) ?: return@mapNotNull null
            if (SHA256.matches(key) && SHA256.matches(sha256)) key to Approval(sha256, row["shareCloud"] == true) else null
        }.toMap()
    }.getOrDefault(emptyMap())

    private fun save(next: Map<String, Approval>) {
        val rows = next.mapValues { (_, approval) -> mapOf("sha256" to approval.sha256, "shareCloud" to approval.shareCloud) }
        writeAtomic(approvalsFile, Json.stringify(rows).toByteArray(Charsets.UTF_8))
        approvals = next
    }

    private fun update(change: (Map<String, Approval>) -> Map<String, Approval>) {
        val guard = fileLocks.getOrPut(approvalsFile.canonicalPath) { Any() }
        synchronized(guard) {
            approvalsFile.parentFile?.mkdirs()
            // TV, the paired gateway and the plugin worker share this file across processes.
            RandomAccessFile(File(approvalsFile.path + ".lock"), "rw").use { file ->
                file.channel.use { channel ->
                    channel.lock().use { save(change(readApprovals())) }
                }
            }
        }
    }

    companion object {
        const val ASSET_PREFIX = "asset://"
        private val fileLocks = ConcurrentHashMap<String, Any>()
        const val MAX_JAR_BYTES = 48 * 1024 * 1024
        private val MD5 = Regex("[a-f0-9]{32}")
        private val SHA256 = Regex("[a-f0-9]{64}")

        fun contextId(route: String, spec: SpiderJarSpec, sha256: String): String =
            contextId(key(route, spec), sha256)

        private fun contextId(key: String, sha256: String): String =
            digest("$key:$sha256".toByteArray(Charsets.UTF_8))

        private fun key(route: String, spec: SpiderJarSpec) =
            digest("$route\n${spec.url}\n${spec.md5}".toByteArray(Charsets.UTF_8))

        private fun digest(bytes: ByteArray, algorithm: String = "SHA-256") =
            MessageDigest.getInstance(algorithm).digest(bytes).toHex()

        private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
    }
}
