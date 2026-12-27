package app.panda.tv.tvbox

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SpiderJarTrustTest {
    @get:Rule val temp = TemporaryFolder()

    private val spec = SpiderJarSpec("https://plugins.example.org/spider.jar", "")

    @Test
    fun `independent TV and gateway trust stores merge approvals and observe revocations`() {
        val jar = jarBytes("approved")
        val file = File(temp.root, "trust.json")
        val cache = File(temp.root, "jars")
        val tv = SpiderJarTrust(file, cache) { jar }
        val gateway = SpiderJarTrust(file, cache) { jar }
        val tvReview = tv.review("tv-route", spec)
        val gatewayReview = gateway.review("gateway-route", spec)
        tv.approve(tvReview, false)
        gateway.approve(gatewayReview, false)
        assertEquals(tvReview.sha256, gateway.current("tv-route", spec)?.sha256)
        assertEquals(gatewayReview.sha256, tv.current("gateway-route", spec)?.sha256)
        gateway.revoke("tv-route", spec)
        assertNull(tv.current("tv-route", spec))
        assertNotNull(tv.current("gateway-route", spec))
    }

    @Test
    fun `cloud consent stays with one jar even when a parser uses identical bytes`() {
        val trust = SpiderJarTrust(File(temp.root, "trust.json"), File(temp.root, "jars")) { jarBytes("shared") }
        val route = "gateway:one"
        val parser = spec.copy(url = "https://plugins.example.org/parser.jar")
        val siteReview = trust.review(route, spec)
        val parserReview = trust.review(route, parser)
        trust.approve(siteReview, shareCloud = false)
        trust.approve(parserReview, shareCloud = false)
        trust.approve(siteReview, shareCloud = true)
        assertTrue(trust.authorizedJar(route, spec).approval.shareCloud)
        assertFalse(trust.authorizedJar(route, parser).approval.shareCloud)
        trust.approve(siteReview, shareCloud = false)
        assertFalse(trust.authorizedJar(route, spec).approval.shareCloud)
        assertTrue(trust.sharedContextIds().isEmpty())
    }

    @Test
    fun `verified byte identity and cloud approval survive restarts and stay scoped to a route`() {
        val jar = jarBytes("approved")
        val approvals = File(temp.root, "trust.json")
        val cache = File(temp.root, "jars")
        var download = jar
        val trust = SpiderJarTrust(approvals, cache) { download }
        assertThrows(java.io.IOException::class.java) { trust.authorizedJar("route-a", spec) }
        val review = trust.review("route-a", spec)
        assertEquals(hash(jar), review.sha256)
        assertNull(trust.current("route-a", spec))
        trust.approve(review, shareCloud = false)
        assertFalse(trust.authorizedJar("route-a", spec).approval.shareCloud)
        trust.approve(review, shareCloud = true)
        val reloaded = SpiderJarTrust(approvals, cache) { download }
        assertEquals(listOf(SpiderJarTrust.contextId("route-a", spec, review.sha256)), reloaded.sharedContextIds())
        val authorized = reloaded.authorizedJar("route-a", spec)
        assertArrayEquals(jar, authorized.file.readBytes())
        assertTrue(authorized.approval.shareCloud)
        assertThrows(java.io.IOException::class.java) { reloaded.authorizedJar("route-b", spec) }
        assertThrows(java.io.IOException::class.java) { reloaded.authorizedJar("route-a", spec.copy(url = "https://other.example.org/spider.jar")) }

        assertTrue(authorized.file.setWritable(true))
        authorized.file.writeBytes(jarBytes("modified"))
        assertArrayEquals(jar, reloaded.authorizedJar("route-a", spec).file.readBytes())
        authorized.file.setWritable(true)
        assertTrue(authorized.file.delete())
        download = jarBytes("new version")
        assertThrows(IllegalArgumentException::class.java) { reloaded.authorizedJar("route-a", spec) }
        val next = reloaded.review("route-a", spec)
        assertNotEquals(review.sha256, next.sha256)
        assertFalse(SpiderJarTrust.contextId("route-a", spec, review.sha256) == SpiderJarTrust.contextId("route-a", spec, next.sha256))
        reloaded.revoke("route-a", spec)
        assertNull(reloaded.current("route-a", spec))
        assertTrue(reloaded.sharedContextIds().isEmpty())
    }

    @Test
    fun `validates legacy digest announcements and refuses non-DEX files`() {
        val jar = jarBytes("dex")
        var download = byteArrayOf(0, 1, 2) + jar
        val trust = SpiderJarTrust(File(temp.root, "trust.json"), File(temp.root, "jars")) { download }
        for (md5 in listOf(hash(download, "MD5"), hash(jar, "MD5"))) {
            assertEquals(hash(jar), trust.review("route", spec.copy(md5 = md5)).sha256)
        }
        assertThrows(IllegalArgumentException::class.java) { trust.review("route", spec.copy(md5 = "0".repeat(32))) }
        assertThrows(IllegalArgumentException::class.java) { trust.review("route", spec.copy(md5 = "invalid")) }
        download = jarBytes("metadata", entry = "data.txt")
        assertThrows(IllegalArgumentException::class.java) { trust.review("route", spec) }
        assertNull(trust.current("route", spec))
    }

    @Test
    fun `cloud mirrors follow account removal and legacy cleanup preserves unrelated files`() {
        val root = temp.newFolder("plugin")
        val provider = CloudDriveProvider.QUARK
        val account = CloudDriveAccount(provider, "synthetic-token")
        val mirrors = provider.spiderFileNames.flatMap { listOf(File(root, it), File(root, "TV/$it")) }
        val combined = File(root, "TV/cloud_drives.json")
        val unrelated = File(root, "settings.json").apply { writeText("{}") }

        SpiderCloudFiles.sync(root, mapOf(provider to account))
        mirrors.forEach { assertEquals(account.credential, it.readText()) }
        assertTrue(combined.readText().contains(account.credential))
        SpiderCloudFiles.sync(root, emptyMap())
        assertTrue(mirrors.none { it.exists() })
        assertFalse(combined.exists())

        SpiderCloudFiles.sync(root, mapOf(provider to account))
        mirrors.first().writeText("viewer-configured")
        SpiderCloudFiles.clearLegacy(root, mapOf(provider to account))
        assertEquals("viewer-configured", mirrors.first().readText())
        assertTrue(mirrors.drop(1).none { it.exists() })
        assertFalse(combined.exists())
        assertEquals("{}", unrelated.readText())
    }

    @Test
    fun `builtin asset jar is trusted with cloud sharing without touching approvals`() {
        val jar = jarBytes("builtin-quark")
        val approvals = File(temp.root, "trust.json")
        val cache = File(temp.root, "jars")
        val assetSpec = SpiderJarSpec("asset://quark-spider.jar", "")
        val trust = SpiderJarTrust(approvals, cache, assetReader = { name ->
            if (name == "quark-spider.jar") jar else error("unexpected asset $name")
        }) { error("builtin asset must not be downloaded") }

        val approval = trust.current(BUILTIN_QUARK_SCOPE, assetSpec)
        assertNotNull(approval)
        assertEquals(hash(jar), approval!!.sha256)
        assertTrue(approval.shareCloud)
        assertFalse("asset approval must not be written to the third-party approvals file", approvals.exists())

        val authorized = trust.authorizedJar(BUILTIN_QUARK_SCOPE, assetSpec)
        assertArrayEquals(jar, authorized.file.readBytes())
        assertEquals(approval, authorized.approval)
        assertTrue(authorized.file.isFile)

        // 第三方 URL 插件仍走审批流，不因内置信任而放宽。
        assertThrows(java.io.IOException::class.java) { trust.authorizedJar("tv-route", spec) }
    }

    @Test
    fun `builtin asset jar is unavailable without an asset reader`() {
        val trust = SpiderJarTrust(File(temp.root, "trust.json"), File(temp.root, "jars")) { jarBytes("remote") }
        val assetSpec = SpiderJarSpec(BUILTIN_QUARK_JAR, "")
        assertThrows(IllegalStateException::class.java) { trust.authorizedJar(BUILTIN_QUARK_SCOPE, assetSpec) }
    }

    private fun jarBytes(text: String, entry: String = "classes.dex") = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use {
            it.putNextEntry(ZipEntry(entry))
            it.write(text.toByteArray())
            it.closeEntry()
        }
    }.toByteArray()

    private fun hash(bytes: ByteArray, algorithm: String = "SHA-256") =
        MessageDigest.getInstance(algorithm).digest(bytes).joinToString("") { "%02x".format(it) }
}
