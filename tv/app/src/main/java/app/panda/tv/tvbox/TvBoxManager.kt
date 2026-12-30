package app.panda.tv.tvbox

import android.content.Context
import android.os.Environment
import android.util.Log
import app.panda.tv.model.Base64Codec
import app.panda.tv.model.Json
import app.panda.tv.model.MediaItem
import app.panda.tv.net.PublicNetwork
import app.panda.tv.playback.RemoteManifest
import app.panda.tv.shortline.ShortLineConfigStore
import app.panda.tv.shortline.ShortLineKey
import app.panda.tv.shortline.ShortLineLocalKernel
import app.panda.tv.shortline.ShortLineLocalMediaServer
import app.panda.tv.shortline.ShortLineLocalSdk
import app.panda.tv.shortline.ShortLineRuntime
import app.panda.tv.shortline.ShortLineSource
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * Pluggable interface allowing PlaybackService to resolve custom TVBox routes
 * transparently without requiring an Android Context in unit tests.
 */
interface CustomRouteResolver {
    fun hasActiveRoute(): Boolean
    fun usesBuiltInRoutes(): Boolean = !hasActiveRoute()
    fun enabledRouteOrder(): List<String?>? = null
    fun configuredCloudProviders(): Set<CloudDriveProvider> = emptySet()
    /** 仅手动可选的源（如内置夸克网盘）：不进自动选源，只在线路面板手选后按 `from` 放行。 */
    fun manualOnlySources(): List<Pair<String, String>> = emptyList()
    fun isManualOnlySource(key: String): Boolean = manualOnlySources().any { it.first == key }
    suspend fun loadActiveConfig(): TvBoxConfig?
    fun search(site: TvBoxSite, keyword: String, quick: Boolean = true): List<TvBoxVod>
    fun detail(site: TvBoxSite, vodId: String): TvBoxVod?
    fun play(site: TvBoxSite, flag: String, id: String): TvBoxPlayResult
    /** 夸克快路径（§3.5）：按转存记录 / 剧情目录名直接给出 `own:` vod；未命中返回 null（调用方回退插件搜索）。 */
    suspend fun quarkSavedVod(item: MediaItem): TvBoxVod? = null
    /** 默认夸克路由（S2 §4.8）：条目有有效转存记录且已登录夸克时给 `tvbox:quark`，否则 null（走自动选源）。 */
    fun quarkDefaultSource(item: MediaItem): String? = null
}

/**
 * Coordinates TVBox custom repository management, spider DEX runtime, same-WiFi QR push server,
 * and cloud drive authentication + credential synchronization.
 */
class TvBoxManager(
    private val appContext: Context,
    baseDir: File,
    private val appScope: CoroutineScope,
    private val builtInSourceNames: () -> List<String> = { emptyList() },
) : CustomRouteResolver {
    val routeStore = TvBoxStore(File(baseDir, "tvbox-routes.json"))
    private val drpy = RemoteManifest(appScope, File(baseDir, "default-drpy-v1.json"),
        "drpy/official-routes.json", 2 * 1024 * 1024, DrpyManifest::parse, DrpyManifest::version,
        report = { Log.i(TAG, "[drpy] $it") },
        bundled = { appContext.assets.open("official-routes.json").bufferedReader().use { it.readText() } },
        overrideFile = File(baseDir, "official-routes.json"),
        updated = { if (routeStore.get().drpyEnabled) onActiveRouteChanged?.invoke() })
    val liveStore = LiveSourceStore(File(baseDir, "live-sources.json"), builtIn = CctvChannels.source)
    private val viewedChannels = Channel<String>(Channel.CONFLATED)
    val cloudStore = CloudDriveStore(File(baseDir, "cloud-drives.json"))
    val cloudAuth = CloudDriveAuth()
    private val pluginProcess = TvBoxPluginProcess(appContext.applicationContext) { lanServer.startProxy() }
    private val runtime = TvBoxSpiderRuntime(
        appContext = appContext,
        jarCacheDir = File(baseDir, "tvbox-jars"),
        cloudStore = cloudStore,
        lanPortProvider = { lanServer.startProxy() },
        plugins = pluginProcess,
    )
    private val gatewayHost = lazy { TvBoxNativeHost(appContext.applicationContext, { lanServer.startProxy() }, "/api/spider/media/") }

    private val configs = java.util.concurrent.ConcurrentHashMap<String, Pair<TvBoxRouteEntry, TvBoxConfig>>()
    private val configurationLock = Any()
    private val phoneManagement = MutableStateFlow<TvBoxLanServer.ManagementAccess?>(null)
    val phoneManagementAccess = phoneManagement.asStateFlow()

    private val routeCacheDir = File(baseDir, "tvbox-route-cache").apply { mkdirs() }

    init {
        appScope.launch(Dispatchers.IO) {
            for (channel in viewedChannels) {
                delay(200)
                val latest = viewedChannels.tryReceive().getOrNull() ?: channel
                runCatching { liveStore.rememberChannel(latest) }
                    .onFailure { Log.w("PandaTV", "无法保存上次播放的直播频道", it) }
            }
        }
        val accounts = cloudStore.all()
        @Suppress("DEPRECATION")
        val legacyDirectories = listOfNotNull(baseDir, appContext.cacheDir, appContext.getExternalFilesDir(null),
            runCatching { Environment.getExternalStorageDirectory() }.getOrNull())
        for (dir in legacyDirectories) SpiderCloudFiles.clearLegacy(dir, accounts)
        SpiderContext.clearLegacyPreferences(appContext)
        cloudStore.subscribe {
            onActiveRouteChanged?.invoke()
            Thread { runCatching { runtime.syncActiveSpiderCloudCredentials() } }.start()
        }
    }

    fun rememberChannel(id: String) { viewedChannels.trySend(id) }

    @Volatile
    var onRemoteEvent: ((TvBoxRemoteEvent) -> Unit)? = null

    @Volatile
    var onActiveRouteChanged: (() -> Unit)? = null

    @Volatile
    var onLiveSourcesChanged: (() -> Unit)? = null

    private val pluginListeners = ArrayList<() -> Unit>()

    fun subscribePluginChanges(listener: () -> Unit): () -> Unit {
        synchronized(pluginListeners) { pluginListeners.add(listener) }
        return { synchronized(pluginListeners) { pluginListeners.remove(listener) } }
    }

    private fun notifyPluginChanges() {
        val targets = synchronized(pluginListeners) { pluginListeners.toList() }
        for (listener in targets) listener()
    }

    private val lanServer: TvBoxLanServer = TvBoxLanServer(
        tvBoxStore = routeStore,
        liveStore = liveStore,
        cloudStore = cloudStore,
        onPushRoute = { name, url, rawJson ->
            val result = importRouteBlocking(name, url, rawJson)
            onRemoteEvent?.invoke(TvBoxRemoteEvent.RoutePushed(result))
            result
        },
        onPushLive = { name, url, rawJson ->
            val source = importLiveBlocking(name, url, rawJson)
            onRemoteEvent?.invoke(TvBoxRemoteEvent.LiveSourcePushed(source))
            source
        },
        onActivateRoute = { routeId, subUrl ->
            selectStoredRoute(routeId, subUrl)
            val config = runCatching { loadActiveConfigBlocking(forceReload = true) }.getOrNull()
            val active = routeStore.get().activeRoute()
            if (config != null && active != null) syncRouteLivesAsync(active, loadRouteConfig(active))
            onActiveRouteChanged?.invoke()
            onRemoteEvent?.invoke(TvBoxRemoteEvent.RouteActivated(routeId))
        },
        onSetRouteEnabled = ::setRouteEnabled,
        onPromoteRoute = ::promoteRoute,
        pendingPluginCount = ::pendingPluginCount,
        onUseBuiltIn = {
            useBuiltInRoutes()
            onRemoteEvent?.invoke(TvBoxRemoteEvent.BuiltInActivated)
        },
        onDeleteRoute = { routeId ->
            deleteRoute(routeId)
            onRemoteEvent?.invoke(TvBoxRemoteEvent.RouteDeleted(routeId))
        },
        onActivateLive = { sourceId ->
            liveStore.setActive(sourceId)
            onLiveSourcesChanged?.invoke()
            onRemoteEvent?.invoke(TvBoxRemoteEvent.LiveSourceActivated(sourceId))
        },
        onDeleteLive = { sourceId ->
            deleteLiveSource(sourceId)
            onRemoteEvent?.invoke(TvBoxRemoteEvent.LiveSourceDeleted(sourceId))
        },
        onCloudSaved = { provider, credential, userName ->
            val resolvedName = userName.ifBlank { cloudAuth.verifyCredential(provider, credential) }
            val account = cloudStore.save(provider, credential, resolvedName)
            onRemoteEvent?.invoke(TvBoxRemoteEvent.CloudUpdated(account))
        },
        onCloudDeleted = { provider ->
            cloudStore.remove(provider)
            onRemoteEvent?.invoke(TvBoxRemoteEvent.CloudRemoved(provider))
        },
        onSearchPushed = { query ->
            onRemoteEvent?.invoke(TvBoxRemoteEvent.SearchPushed(query))
        },
        onSaveRoute = { id, name, url, raw -> importRouteBlocking(name, url, raw, id, activate = false) },
        onBuiltInSources = builtInSourceNames,
        onRouteDetail = detail@{ id ->
            if (id == BUILTIN_DRPY_ID) {
                val manifest = requireNotNull(drpy.local()) { "内置 DRPY 线路不可用" }
                return@detail mapOf("configText" to manifest.configText, "sites" to manifest.config.sites.map {
                    mapOf("name" to it.name, "api" to it.api)
                })
            }
            val route = routeStore.get().routes.firstOrNull { it.id == id } ?: error("线路已删除")
            val config = runCatching { loadRouteConfig(route) }.getOrNull()
            mapOf("sites" to config?.sites.orEmpty().map { mapOf("name" to it.name, "api" to it.api) },
                "plugins" to config?.let { cfg -> runtime.pluginSpecs(cfg).map { spec -> mapOf("url" to spec.url,
                    "md5" to spec.md5, "approval" to runtime.jarApproval(cfg.pluginScope, spec)) } }.orEmpty())
        },
        onRefreshRoute = { id -> refreshRouteBlocking(id).warning },
        onSelectChild = { id, url ->
            selectStoredRoute(id, url, activate = false)
            try {
                val route = routeStore.get().routes.firstOrNull { it.id == id } ?: error("线路已删除")
                importWithRouteLives(route, loadRouteConfig(route)).warning
            } finally {
                invalidateConfiguration()
            }
        },
        onSaveLive = { id, name, url, raw -> importLiveBlocking(name, url, raw, id) },
        onRefreshLive = { id -> refreshLiveSourceBlocking(id) },
        onPluginAction = { id, spec, action, sha, share, expectedScope ->
            val route = routeStore.get().routes.firstOrNull { it.id == id } ?: error("线路已删除")
            val config = loadRouteConfig(route)
            require(spec in runtime.pluginSpecs(config)) { "插件已更新，请重新查看" }
            when (action) {
                "review" -> {
                    val review = runtime.reviewJar(config.pluginScope, spec)
                    mapOf("sha256" to review.sha256, "scope" to config.pluginScope)
                }
                "approve" -> {
                    require(expectedScope == config.pluginScope && sha?.matches(Regex("[a-f0-9]{64}")) == true) { "插件已更新，请重新检查" }
                    runtime.approveJar(SpiderJarReview(config.pluginScope, spec, sha!!), share)
                    onActiveRouteChanged?.invoke()
                    notifyPluginChanges()
                    emptyMap()
                }
                "revoke" -> {
                    runtime.revokeJar(config.pluginScope, spec)
                    onActiveRouteChanged?.invoke()
                    notifyPluginChanges()
                    emptyMap()
                }
                else -> error("操作无效")
            }
        },
        onProxyRequest = { params -> runtime.handleProxy(params) },
        managementKeyFile = File(baseDir, "tv-phone-management-key"),
        onSpiderRequest = { operation, data -> gatewayHost.value.request(operation, data) },
        onSpiderMedia = { id, range -> gatewayHost.value.openMedia(id, range).let { arrayOf(it.status, it.mime, it.body, it.headers) } },
        onShareSubmitted = { link, pwd, title -> submitShare(link, pwd, title) },
        onLineConfig = { key, baseUrl -> applyLineConfig(key, baseUrl) },
    )

    override fun hasActiveRoute(): Boolean = routeStore.get().enabledRouteOrder.any { it != null }

    override fun usesBuiltInRoutes(): Boolean = routeStore.get().builtInEnabled

    override fun enabledRouteOrder(): List<String?> = routeStore.get().enabledRouteOrder

    override fun configuredCloudProviders(): Set<CloudDriveProvider> = cloudStore.all().keys

    override fun manualOnlySources(): List<Pair<String, String>> =
        if (cloudStore.get(CloudDriveProvider.QUARK) != null) {
            listOf("tvbox:$BUILTIN_QUARK_SITE_KEY" to "夸克网盘")
        } else emptyList()

    override fun isManualOnlySource(key: String): Boolean =
        key == "tvbox:$BUILTIN_QUARK_SITE_KEY" || key.startsWith("tvbox:$BUILTIN_QUARK_SITE_KEY/")

    /** 内置夸克网盘源：自研插件 csp_Quark（asset 内置 JAR），不走 facat.json / routeStore。 */
    private fun builtinQuarkConfig(): TvBoxConfig = TvBoxConfig(
        sourceUrl = BUILTIN_QUARK_SCOPE,
        pluginScope = BUILTIN_QUARK_SCOPE,
        sites = listOf(
            TvBoxSite(
                key = BUILTIN_QUARK_SITE_KEY,
                name = "夸克网盘",
                type = 3,
                api = "csp_Quark",
                jar = BUILTIN_QUARK_JAR,
                searchable = true,
                crawlerKey = BUILTIN_QUARK_SITE_KEY,
                manualOnly = true,
            ),
        ),
    )

    override suspend fun loadActiveConfig(): TvBoxConfig? = loadActiveConfig(forceReload = false)

    override fun search(site: TvBoxSite, keyword: String, quick: Boolean): List<TvBoxVod> =
        runtime.search(site, keyword, quick)

    override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? =
        runtime.detail(site, vodId)

    override fun play(site: TvBoxSite, flag: String, id: String): TvBoxPlayResult {
        // 短剧技术预览线路（§4.12）：shortline:* 前置分流到互备链取流，其余仍走原 TvBox 运行时。
        if (site.key.startsWith(ShortLineKey.PREFIX)) return shortLinePlay(site.key, id)
        return runtime.play(site, flag, id)
    }

    // ------------------------------------------------------------------ 短剧技术预览线路（S4 线路框架）

    private val shortLinePrefs by lazy { appContext.getSharedPreferences("shortline", Context.MODE_PRIVATE) }
    private val shortLineMedia by lazy { ShortLineLocalMediaServer() }
    private val shortLineKernel by lazy { ShortLineLocalKernel(appContext, shortLineMedia) }
    private val shortLineSdk by lazy { ShortLineLocalSdk(appContext, shortLineMedia) }
    private val shortLineRuntime by lazy {
        ShortLineRuntime(
            configStore = ShortLineConfigStore(shortLinePrefs),
            prefs = shortLinePrefs,
            localSource = { key ->
                when (key) {
                    // node-bridge 需 Android 7.0+（API 24）：更低版本不注册 A，互备链自动降级为 B 起。
                    // 仅 arm 设备注册 A：node-bridge/node-runtime 只带 arm64 原生库，x86 设备上启动会因转译崩溃。
                    ShortLineKey.LOCAL_A -> if (android.os.Build.VERSION.SDK_INT >= 24 && android.os.Build.SUPPORTED_ABIS.firstOrNull()?.startsWith("arm") == true) shortLineKernel else null
                    ShortLineKey.LOCAL_B -> shortLineSdk
                    else -> null
                } as ShortLineSource?
            },
        )
    }

    fun shortLine(): ShortLineRuntime = shortLineRuntime

    private fun shortLinePlay(sourceKey: String, rawId: String): TvBoxPlayResult {
        val origin = ShortLineKey.fromSourceKey(sourceKey) ?: error("未知的短剧线路")
        val t0 = System.currentTimeMillis()
        val (play, used) = runBlocking(Dispatchers.IO) { shortLineRuntime.play(rawId) }
        Log.i(TAG, "[shortline] play bridge origin=${origin.key} used=${used.key} durationMs=${System.currentTimeMillis() - t0}")
        val format = play.format.ifBlank { if (play.url.contains(".m3u8", true)) "hls" else "mp4" }
        return TvBoxPlayResult(url = play.url, headers = play.headers, format = format)
    }

    private fun builtinShortLineConfig(): TvBoxConfig? {
        val sites = runCatching { shortLineRuntime.sites() }.getOrDefault(emptyList())
        if (sites.isEmpty()) return null
        return TvBoxConfig(sourceUrl = "builtin:shortline", pluginScope = "builtin:shortline", sites = sites)
    }

    // ------------------------------------------------------------------ 夸克转存 / 快路径（S1）+ 网盘分享（S2）

    /** 网盘分享搜索源（WPZSOU，可替换）。 */
    val shareSearch: ShareSearchSource = WpzSouSearch()

    private val quarkTransferStore = QuarkTransferStore(File(baseDir, "quark-transfers.json"))

    /** 转存记录（只读列表，按转存时间倒序；不含 ql: 目录播放的定位记录）。 */
    fun transferRecords(): List<QuarkTransferStore.Record> =
        quarkTransferStore.all().filter { it.savedAt > 0L }.sortedByDescending { it.savedAt }

    /**
     * 目录 / 最近观看里点某个网盘文件时，为 `ql:` 本地条目写入 fid 定位记录（savedAt=0 表示定位而非转存），
     * 让 `quarkSavedVod` 快路径直接按 fid 取流，不再按剧名兜底搜。
     */
    fun rememberQuarkLocal(item: MediaItem, fid: String, isDir: Boolean, name: String) {
        quarkTransferStore.put(
            QuarkTransferStore.Record(
                itemId = item.id,
                itemTitle = item.title,
                savedName = name,
                topFid = fid,
                isDir = isDir,
                hitId = null,
                hitTitle = null,
                savedAt = 0L,
            ),
        )
    }

    fun transferRecord(itemId: String): QuarkTransferStore.Record? = quarkTransferStore.get(itemId)

    /** 记录改名（网盘改名成功后同步本机记录的 savedName）。 */
    fun renameTransferRecord(itemId: String, newName: String): Boolean {
        val rec = quarkTransferStore.get(itemId) ?: return false
        quarkTransferStore.put(rec.copy(savedName = newName, itemTitle = newName))
        return true
    }

    /** 只清本机转存记录（不删网盘文件）。 */
    fun forgetTransfer(itemId: String) = quarkTransferStore.remove(itemId)

    /** 批量删除网盘文件 / 目录后，清掉这些 fid 对应的本机转存记录（只动 savedAt>0 的记录）；返回清掉的条数。 */
    fun forgetTransfersByFids(fids: Collection<String>): Int {
        val set = fids.toSet()
        val hits = quarkTransferStore.all().filter { it.savedAt > 0 && it.topFid in set }
        hits.forEach { quarkTransferStore.remove(it.itemId) }
        return hits.size
    }

    override fun quarkDefaultSource(item: MediaItem): String? {
        if (cloudStore.get(CloudDriveProvider.QUARK) == null) return null
        val rec = quarkTransferStore.get(item.id) ?: return null
        if (rec.topFid.isBlank()) return null
        return "tvbox:$BUILTIN_QUARK_SITE_KEY"
    }

    /** 列出自己网盘某目录（S2 我的夸克目录树 / 转存管理用）；失败返回 null。 */
    suspend fun quarkList(fid: String): List<QuarkDirEntry>? = quarkDirOps.list(fid)

    data class QuarkSharePreview(
        val shareId: String,
        val pwd: String,
        val title: String,
        val episodes: List<String>,
    )

    /** 只读预览公开分享（S2 / S8）：不转存、不写记录。resourceId 与 shareId 二选一。 */
    suspend fun quarkSharePreview(resourceId: String? = null, shareId: String? = null, pwd: String = ""): QuarkSharePreview {
        val out = quarkAction(
            Json.stringify(
                if (!resourceId.isNullOrBlank()) mapOf("op" to "sharePreview", "resourceId" to resourceId)
                else mapOf("op" to "sharePreview", "shareId" to shareId.orEmpty(), "pwd" to pwd),
            ),
        )
        val eps = Json.list(out["episodes"]).mapNotNull { Json.text(Json.row(it)["label"]) ?: Json.text(Json.row(it)["name"]) }
        return QuarkSharePreview(
            shareId = Json.text(out["shareId"]).orEmpty(),
            pwd = Json.text(out["pwd"]).orEmpty(),
            title = Json.text(out["title"]).orEmpty(),
            episodes = eps,
        )
    }

    /** 重命名网盘里的文件 / 目录（best-effort：失败返回 false，不抛）。 */
    suspend fun quarkRename(fid: String, newName: String): Boolean = withContext(Dispatchers.IO) {
        runCatching { quarkAction(Json.stringify(mapOf("op" to "rename", "fid" to fid, "name" to newName))); true }
            .onFailure { Log.w(TAG, "[quark] rename fail: ${it.message}") }
            .getOrDefault(false)
    }

    /** 删除网盘里的文件 / 目录（只允许对转存记录在案的顶层 fid 调用）。 */
    suspend fun quarkRemove(fids: List<String>): Boolean = withContext(Dispatchers.IO) {
        if (fids.isEmpty()) return@withContext false
        runCatching { quarkAction(Json.stringify(mapOf("op" to "remove", "fids" to fids))); true }
            .onFailure { Log.w(TAG, "[quark] remove fail: ${it.message}") }
            .getOrDefault(false)
    }

    /** 移动网盘里的文件 / 目录到目标目录（S3 批量移动；只允许在 PandaTV转存 子树内移动，由界面侧校验）。 */
    suspend fun quarkMove(fids: List<String>, toFid: String): Boolean = withContext(Dispatchers.IO) {
        if (fids.isEmpty() || toFid.isBlank()) return@withContext false
        runCatching { quarkAction(Json.stringify(mapOf("op" to "move", "fids" to fids, "to" to toFid))); true }
            .onFailure { Log.w(TAG, "[quark] move fail: ${it.message}") }
            .getOrDefault(false)
    }

    private fun builtinQuarkSite(): TvBoxSite =
        runtime.activeSite(BUILTIN_QUARK_SITE_KEY)
            ?: runtime.currentConfig()?.sites?.firstOrNull { it.key == BUILTIN_QUARK_SITE_KEY }
            ?: builtinQuarkConfig().sites.first()

    private suspend fun quarkAction(payload: String): Map<String, Any?> = withContext(Dispatchers.IO) {
        fun invoke(): Map<String, Any?> {
            val raw = runtime.quarkWrite(builtinQuarkSite(), payload)
            val obj = runCatching { Json.parseObject(raw) }.getOrNull() ?: error("夸克网盘插件无响应")
            if (obj["ok"] != true) error(Json.text(obj["error"]) ?: "夸克网盘操作失败")
            return obj
        }
        // 配置尚未激活时（如冷启动直接进「我的夸克」）先补齐内置线路再重试，避免误报「线路已更新」。
        runCatching { invoke() }.getOrElse { err ->
            if (err.message == "线路已更新，请重试") {
                loadActiveConfigBlocking()
                invoke()
            } else throw err
        }
    }

    private val quarkDirOps = object : QuarkDirOps {
        override suspend fun list(fid: String): List<QuarkDirEntry>? = runCatching {
            val out = quarkAction(Json.stringify(mapOf("op" to "list", "fid" to fid)))
            Json.list(out["files"]).mapNotNull { raw ->
                val row = Json.row(raw)
                val id = Json.text(row["fid"]) ?: return@mapNotNull null
                val name = Json.text(row["name"]) ?: return@mapNotNull null
                QuarkDirEntry(id, name, row["dir"] == true, (row["size"] as? Number)?.toLong() ?: 0L, (row["updatedAt"] as? Number)?.toLong() ?: 0L)
            }
        }.onFailure { Log.w(TAG, "[quark] list fail: ${it.message}") }.getOrNull()

        override suspend fun ensureDir(parentFid: String, name: String): String? = runCatching {
            val out = quarkAction(Json.stringify(mapOf("op" to "ensureDir", "parent" to parentFid, "name" to name)))
            Json.text(out["fid"])
        }.getOrNull()
    }

    override suspend fun quarkSavedVod(item: MediaItem): TvBoxVod? {
        if (cloudStore.get(CloudDriveProvider.QUARK) == null) return null
        val saved = withContext(Dispatchers.IO) {
            runCatching { QuarkOwnLookup.find(quarkDirOps, quarkTransferStore, item.id, item.title) }.getOrNull()
        } ?: return null
        val token = Base64Codec.encodeUrl(saved.name.toByteArray(Charsets.UTF_8))
        Log.i(TAG, "[quark] saved-vod fast-path item=${item.id} fid=${saved.fid} folder=${saved.isFolder} name=${saved.name.take(30)}")
        return TvBoxVod(
            id = "own:${saved.fid}|$token|${if (saved.isFolder) "1" else "0"}",
            name = saved.name,
            typeName = "夸克网盘",
            siteKey = BUILTIN_QUARK_SITE_KEY,
        )
    }

    /**
     * 宿主唯一转存入口 `saveToPandaTV`（§3.4）：算分类 → 建目录 → 插件 `saveShare(toPdirFid)` → 写转存记录。
     * 分类由宿主 `QuarkSaveLayout` 决定，插件只执行转存。
     */
    suspend fun saveQuarkShare(
        shareId: String,
        pwd: String,
        title: String,
        item: MediaItem? = null,
        categoryOverride: String? = null,
    ): QuarkTransferStore.Record =
        withContext(Dispatchers.IO) {
            val target = when {
                categoryOverride != null -> QuarkSaveLayout.resolveTargetForCategory(quarkDirOps, categoryOverride)
                item != null -> QuarkSaveLayout.resolveTarget(quarkDirOps, item)
                else -> QuarkSaveLayout.resolveTargetForTitle(quarkDirOps, title)
            }
            val out = quarkAction(
                Json.stringify(
                    mapOf(
                        "op" to "saveShare",
                        "shareId" to shareId,
                        "pwd" to pwd,
                        "toPdirFid" to target.dirFid,
                    ),
                ),
            )
            val fids = Json.list(out["fids"]).mapNotNull { Json.text(it) }
            val top = fids.firstOrNull() ?: error("转存后未返回文件")
            val children = quarkDirOps.list(top)
            val isDir = fids.size > 1 || !children.isNullOrEmpty()
            // 转存后 best-effort 规范化顶层名称（§4.10）：失败不影响转存结果，记录仍写原名。
            var savedName = title
            QuarkNameNormalizer.normalizedTopName(title, isDir)?.let { target ->
                val renamed = runCatching {
                    quarkAction(Json.stringify(mapOf("op" to "rename", "fid" to top, "name" to target)))
                    true
                }.getOrDefault(false)
                if (renamed) {
                    savedName = target
                    Log.i(TAG, "[quark] normalized top name '$title' -> '$target'")
                }
            }
            val record = QuarkTransferStore.Record(
                itemId = item?.id ?: "share:$shareId",
                itemTitle = item?.title ?: title,
                savedName = savedName,
                topFid = top,
                isDir = isDir,
                hitId = shareId,
                hitTitle = title,
                savedAt = System.currentTimeMillis(),
                category = target.category,
            )
            val evicted = quarkTransferStore.put(record)
            if (evicted != null) {
                lastEvictedTransfer = evicted.savedName.ifBlank { evicted.itemTitle }
                Log.i(TAG, "[quark] transfer cap ${QuarkTransferStore.MAX_TRANSFERS} evicted=${evicted.itemId}")
            }
            Log.i(TAG, "[quark] saveToPandaTV share=$shareId target=${target.label} top=$top dir=$isDir")
            record
        }

    /** 转存公开分享 → 本地条目（S2）：`saveQuarkShare` 成功后返回 `ql:` 条目；调用方注册到元数据表后 `nav.openPlayer(item.id)`。 */
    data class ShareTransfer(val item: MediaItem, val record: QuarkTransferStore.Record)

    /** 分享搜索结果给的是 resourceId，须先解析出真实夸克 shareId / 提取码再转存。 */
    suspend fun transferShareResource(resourceId: String, title: String): ShareTransfer {
        val url = shareSearch.resolveLink(resourceId).getOrThrow()
        val shareId = QuarkShareLinkParser.shareId(url) ?: error("这条分享链接格式不对")
        return transferShare(shareId, QuarkShareLinkParser.passcode(url), title)
    }

    suspend fun transferShare(
        shareId: String,
        pwd: String,
        title: String,
        categoryOverride: String? = null,
    ): ShareTransfer = withContext(Dispatchers.IO) {
        val clean = title.trim().ifBlank { "未命名" }
        val display = QuarkNameNormalizer.cleanTitle(clean).ifBlank { clean }
        val category = categoryOverride ?: QuarkSaveLayout.categoryForTitle(clean)
        val type = when (category) {
            QuarkSaveLayout.DIR_TV, QuarkSaveLayout.DIR_SHORT -> app.panda.tv.model.MediaType.TV
            QuarkSaveLayout.DIR_VARIETY -> app.panda.tv.model.MediaType.VARIETY
            QuarkSaveLayout.DIR_ANIME -> app.panda.tv.model.MediaType.ANIME
            QuarkSaveLayout.DIR_DOC -> app.panda.tv.model.MediaType.DOC
            else -> app.panda.tv.model.MediaType.MOVIE
        }
        val item = MediaItem(
            id = localQuarkItemId(shareId, clean),
            title = display,
            type = type,
            genres = if (category == QuarkSaveLayout.DIR_SHORT) listOf(QuarkSaveLayout.DIR_SHORT) else emptyList(),
            year = QuarkNameNormalizer.yearOf(clean),
        )
        val record = saveQuarkShare(shareId, pwd, clean, item, categoryOverride = categoryOverride)
        ShareTransfer(item, record)
    }

    /** 转存成功后复用同一 `ql:` 条目（同分享同标题重复转存时幂等）。 */
    fun localQuarkItemId(shareId: String, title: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("quark|$shareId|${title.trim()}".toByteArray(Charsets.UTF_8))
        return "ql:" + digest.take(8).joinToString("") { "%02x".format(it) }
    }

    fun startPairing(provider: CloudDriveProvider? = null, kind: String = "cloud") =
        lanServer.startPairing(provider, kind).also { Log.i(TAG, "[pair] kind=${it.kind} url=${it.url}") }

    /** 「添加分享」扫码提交的待转存项（配对页 → 电视轮询消费）。 */
    data class PendingShare(val shareId: String, val pwd: String, val title: String)

    @Volatile
    var pendingShare: PendingShare? = null
        private set

    @Volatile
    var lastEvictedTransfer: String? = null

    fun consumePendingShare(): PendingShare? = pendingShare?.also { pendingShare = null }

    /** 配对页 POST /api/share/add：校验链接 → 待转存（实际转存与播放由电视端界面完成）。 */
    private fun submitShare(link: String, pwd: String, title: String): Map<String, Any?> {
        val shareId = QuarkShareLinkParser.shareId(link) ?: return mapOf("ok" to false, "error" to "没认出夸克分享链接")
        val code = pwd.ifBlank { QuarkShareLinkParser.passcode(link) }
        pendingShare = PendingShare(shareId, code, title.ifBlank { "分享 $shareId" }.take(80))
        Log.i(TAG, "[quark] share submitted pairing share=$shareId")
        return mapOf("ok" to true, "shareId" to shareId)
    }

    /** 配对页 POST /api/line-config：写入自建线路地址（gateway / cloud），随后界面会重新探测。 */
    private fun applyLineConfig(key: String, baseUrl: String): Map<String, Any?> {
        val line = when (key) {
            ShortLineKey.GATEWAY.key -> ShortLineKey.GATEWAY
            ShortLineKey.CLOUD.key -> ShortLineKey.CLOUD
            else -> return mapOf("ok" to false, "error" to "不支持的线路")
        }
        val url = baseUrl.trim().trimEnd('/')
        if (!url.startsWith("http://") && !url.startsWith("https://")) return mapOf("ok" to false, "error" to "地址需以 http(s):// 开头")
        shortLineRuntime.updateBaseUrl(line, url)
        Log.i(TAG, "[shortline] line config ${line.key} -> ${url.take(60)}")
        return mapOf("ok" to true)
    }

    fun closePairing(pairing: TvBoxLanServer.Pairing) = lanServer.closePairing(pairing)

    @Synchronized
    fun startPhoneManagement() {
        phoneManagement.value = runCatching { lanServer.startManagement() }
            .onFailure { Log.w(TAG, "无法启动手机管理", it) }.getOrNull()
        if (phoneManagement.value != null) TvBoxManagementService.start(appContext)
    }

    @Synchronized
    fun stopPhoneManagement() {
        lanServer.stopManagement()
        phoneManagement.value = null
    }

    @Synchronized
    fun resetPhoneManagementPairing() {
        phoneManagement.value = lanServer.resetManagementPairing()
    }

    fun setRouteEnabled(id: String?, enabled: Boolean) {
        synchronized(configurationLock) {
            val before = routeStore.get()
            if (routeStore.setEnabled(id, enabled) !== before) invalidateConfiguration()
        }
    }

    fun promoteRoute(id: String?) {
        synchronized(configurationLock) {
            val before = routeStore.get()
            if (routeStore.promoteRoute(id) !== before) invalidateConfiguration()
        }
    }

    fun pendingPluginCount(route: TvBoxRouteEntry): Int {
        if (route.vodOnly) return 0
        val cachedConfig = configs[route.id]?.takeIf { it.first == route }?.second ?: run {
            val url = route.effectiveUrl()
            val payload = runCatching {
                val saved = route.rawJson?.takeUnless { route.isMultiRepo }
                if (!saved.isNullOrBlank()) {
                    TvBoxConfigParser.parseJsonText(saved, url)
                } else {
                    val cache = routeCache(route, url)
                    val oldSingleRouteCache = File(routeCacheDir, "${route.id}.bin").takeUnless { route.isMultiRepo }
                    val file = listOfNotNull(cache, oldSingleRouteCache).firstOrNull { it.isFile && it.length() > 0 }
                        ?: return 0
                    TvBoxConfigParser.parse(file.readBytes(), url)
                }
            }.getOrNull()
            (payload as? ParsedTvBoxPayload.SingleConfig)?.config?.forRoute(route)
        } ?: return 0
        return runtime.pluginSpecs(cachedConfig).count { runtime.jarApproval(cachedConfig.pluginScope, it) == null }
    }

    suspend fun importRoute(name: String, url: String, rawJson: String? = null, editingId: String? = null, activate: Boolean = true): TvBoxImportResult =
        withContext(Dispatchers.IO) { importRouteBlocking(name, url, rawJson, editingId, activate) }

    suspend fun importLive(name: String, url: String, rawText: String? = null, editingId: String? = null): LiveSourceEntry =
        withContext(Dispatchers.IO) { importLiveBlocking(name, url, rawText, editingId) }

    fun importRouteBlocking(name: String, url: String, rawJson: String? = null, editingId: String? = null, activate: Boolean = true): TvBoxImportResult {
        val addresses = if (rawJson.isNullOrBlank()) TvBoxVodImport.addresses(url) else emptyList()
        if (addresses.size > 1) return importVodRoutes(name, url.trim(), addresses, editingId, activate)
        val address = addresses.singleOrNull() ?: url
        // TVBox configurations can also be hosted on a local NAS or a custom port.
        val publicFetch = addresses.singleOrNull()
            ?.takeIf { TvBoxVodImport.isCmsAddress(it) && runCatching { PublicNetwork.validatePublicUrl(it) }.isSuccess }
            ?.let { vodFetcher() }
        val downloaded = addresses.singleOrNull()?.let {
            runCatching { publicFetch?.invoke(it, emptyMap()) ?: (runtime.fetchText(it) to it) }
        }
        fun importVod(): TvBoxImportResult {
            val fetch = publicFetch ?: vodFetcher()
            return importVodRoutes(name, url.trim(), addresses, editingId, activate) { target, headers ->
                if (publicFetch != null && downloaded != null && target == address && headers.isEmpty()) downloaded.getOrThrow()
                else fetch(target, headers)
            }
        }
        val parsed = try {
            if (downloaded == null) runtime.fetchAndParseRoute(address, rawJson)
            else {
                val (body, finalUrl) = downloaded.getOrThrow()
                TvBoxConfigParser.parse(body.toByteArray(Charsets.UTF_8), finalUrl)
            }
        } catch (jsonError: Exception) {
            // A direct M3U/TXT live playlist pasted into the route box is imported as live.
            val raw = rawJson?.trim().orEmpty()
            if (raw.isNotEmpty() && looksLikeLivePlaylist(raw)) {
                require(editingId == null) { "请在直播源中添加此内容" }
                val source = importLiveBlocking(name, "", raw)
                return TvBoxImportResult(liveSource = source, channelCount = source.channelCount, groupCount = source.groupCount)
            }
            if (raw.isEmpty() && address.isNotBlank()) {
                val response = downloaded?.getOrNull()
                if (response != null && looksLikeLivePlaylist(response.first)) {
                    require(editingId == null) { "请在直播源中添加此地址" }
                    val playlist = buildLivePlaylistBlocking(response.second, response.first)
                    val source = saveLiveSource(name, address, rawText = null, playlist = playlist)
                    return TvBoxImportResult(liveSource = source, channelCount = source.channelCount, groupCount = source.groupCount)
                }
                return importVod()
            }
            throw jsonError
        }
        val result = when (parsed) {
            is ParsedTvBoxPayload.LiveOnly -> {
                require(editingId == null) { "请在直播源中添加此配置" }
                val source = importLiveSpecsBlocking(name, parsed.lives, address, rawJson)
                TvBoxImportResult(liveSource = source, channelCount = source.channelCount, groupCount = source.groupCount)
            }
            is ParsedTvBoxPayload.MultiRepo -> {
                val previous = routeStore.get().routes.firstOrNull { it.id == editingId || it.url == address }
                val firstSub = parsed.subRoutes.firstOrNull { it.url == previous?.activeSubRouteUrl } ?: parsed.subRoutes.first()
                var firstCount = 0
                var firstConfig: TvBoxConfig? = null
                runCatching {
                    val subPayload = runtime.fetchAndParseRoute(firstSub.url)
                    if (subPayload is ParsedTvBoxPayload.SingleConfig) {
                        firstCount = subPayload.config.sites.size
                        firstConfig = subPayload.config
                    }
                }
                val saved = routeStore.upsertRoute(
                    name = name,
                    url = address,
                    rawJson = rawJson,
                    isMultiRepo = true,
                    subRoutes = parsed.subRoutes,
                    activeSubRouteUrl = firstSub.url,
                    siteCount = firstCount,
                    activate = activate,
                    routeId = editingId,
                )
                firstConfig?.let { config ->
                    runtime.activateConfig(config.forRoute(saved))
                    importWithRouteLives(saved, config)
                } ?: run {
                    discardInactiveConfig(saved)
                    TvBoxImportResult(route = saved)
                }
            }
            is ParsedTvBoxPayload.SingleConfig -> {
                if (addresses.isNotEmpty() && (parsed.config.vodOnly || (parsed.config.sites.isEmpty() && parsed.config.lives.isEmpty()))) {
                    return importVod()
                }
                if (parsed.config.sites.isEmpty() && parsed.config.lives.isNotEmpty()) {
                    require(editingId == null) { "请在直播源中添加此配置" }
                    val source = importLiveSpecsBlocking(name, parsed.config.lives, address, rawJson)
                    TvBoxImportResult(liveSource = source, channelCount = source.channelCount, groupCount = source.groupCount)
                } else {
                    val saved = routeStore.upsertRoute(
                        name = name,
                        url = address,
                        rawJson = rawJson,
                        isMultiRepo = false,
                        subRoutes = emptyList(),
                        activeSubRouteUrl = null,
                        siteCount = parsed.config.sites.size,
                        activate = activate,
                        routeId = editingId,
                    )
                    downloaded?.getOrNull()?.first?.let { body ->
                        runCatching { app.panda.tv.storage.writeAtomic(routeCache(saved, saved.effectiveUrl()), body.toByteArray(Charsets.UTF_8)) }
                    }
                    runtime.activateConfig(parsed.config.forRoute(saved))
                    importWithRouteLives(saved, parsed.config)
                }
            }
        }
        if (result.hasRoute) invalidateConfiguration()
        return result
    }

    private fun vodFetcher(): (String, Map<String, String>) -> Pair<String, String> {
        val started = System.nanoTime()
        return { url, headers ->
            val timeout = minOf(3500, 16000 - ((System.nanoTime() - started) / 1_000_000).toInt())
            check(timeout > 0) { "线路请求超时" }
            PublicNetwork.getText(url, headers, connectTimeoutMs = timeout, readTimeoutMs = timeout, limitBytes = 2 * 1024 * 1024)
        }
    }

    private fun importVodRoutes(
        name: String, input: String, addresses: List<String>, editingId: String?, activate: Boolean,
        fetch: (String, Map<String, String>) -> Pair<String, String> = vodFetcher(),
    ): TvBoxImportResult {
        val previous = routeStore.get().routes.firstOrNull { it.vodOnly && (if (editingId != null) it.id == editingId else it.url == input) }
        val route = TvBoxVodImport.prepare(addresses, previous?.activeSubRouteUrl, fetch)
        val saved = routeStore.upsertRoute(
            name = name.ifBlank { TvBoxConfigParser.guessNameFromUrl(addresses.first()) }, url = input,
            rawJson = TvBoxVodImport.encode(route.baseSites), isMultiRepo = route.children.isNotEmpty(), subRoutes = route.children,
            activeSubRouteUrl = route.child?.url, siteCount = route.sites.size, vodOnly = true,
            vodChildJson = route.child?.let { TvBoxVodImport.encode(route.childSites) },
            activate = activate, routeId = editingId,
        )
        val config = TvBoxConfig(sourceUrl = saved.effectiveUrl(), sites = route.sites, vodOnly = true).forRoute(saved)
        runtime.activateConfig(config)
        syncRouteLivesBlocking(saved, config)
        invalidateConfiguration()
        return TvBoxImportResult(route = saved)
    }

    fun importLiveBlocking(name: String, url: String, rawText: String? = null, editingId: String? = null): LiveSourceEntry {
        val previous = editingId?.let { id ->
            liveStore.get().sources.firstOrNull { it.id == id && it.id != CctvChannels.ID } ?: error("直播源已删除")
        }
        val address = if (url.isBlank() && previous != null && rawText != null && previous.rawText?.trim() == rawText.trim()) {
            previous.url
        } else url
        return saveLiveSource(name, address, rawText, buildLivePlaylistBlocking(address, rawText), editingId)
    }

    private fun saveLiveSource(
        name: String, url: String, rawText: String?, playlist: ParsedLivePlaylist, editingId: String? = null,
    ): LiveSourceEntry {
        val sourceName = name.trim().ifBlank {
            if (url.isNotBlank()) TvBoxConfigParser.guessNameFromUrl(url) else "直播源"
        }
        val source = liveStore.upsertSource(
            name = sourceName,
            url = url.trim(),
            kind = if (rawText?.trimStart()?.trim()?.startsWith("{") == true) "tvbox" else "playlist",
            rawText = rawText,
            sourceId = editingId,
            channelCount = playlist.channelCount,
            groupCount = playlist.groupCount,
            activate = true,
            cacheJson = LivePlaylistParser.toCacheJson(playlist),
        )
        onLiveSourcesChanged?.invoke()
        return source
    }

    /** Fetches and parses a direct M3U/TXT playlist or a TVBox JSON whose `lives` describe streams. */
    fun buildLivePlaylistBlocking(url: String, rawText: String? = null): ParsedLivePlaylist {
        val targetUrl = LivePlaylistParser.expandProxyLiveUrl(url)
        val text = when {
            !rawText.isNullOrBlank() -> rawText
            url.isNotBlank() -> runtime.fetchText(targetUrl)
            else -> throw IllegalArgumentException("请提供直播源地址或内容")
        }
        val clean = text.trimStart('\uFEFF').trim()
        if (clean.startsWith("{") || clean.startsWith("//") || clean.startsWith("/*")) {
            val decoded = TvBoxConfigParser.decodePayloadText(text.toByteArray(Charsets.UTF_8))
            val root = Json.parseObject(TvBoxConfigParser.sanitizeTvBoxJson(decoded))
            val specs = TvBoxConfigParser.parseLives(root["lives"], targetUrl.ifBlank { url })
            if (specs.isEmpty()) throw IllegalStateException("该 TVBox 配置不含直播源（lives）")
            return buildFromLiveSpecsBlocking(specs, targetUrl.ifBlank { url }, depth = 0)
        }
        val playlist = LivePlaylistParser.parse(clean, targetUrl.ifBlank { url })
        if (playlist.channels.isEmpty()) throw IllegalStateException("未解析到直播频道，请检查直播源格式")
        return playlist
    }

    private fun looksLikeLivePlaylist(text: String): Boolean {
        val clean = text.trimStart('\uFEFF').trim()
        if (clean.startsWith("#EXTM3U", true) || clean.contains("#EXTINF") || clean.contains("#genre#")) return true
        val firstLine = clean.lineSequence().firstOrNull { it.isNotBlank() && !it.startsWith("#") }.orEmpty()
        val comma = firstLine.indexOf(',')
        return comma > 0 && firstLine.substring(comma + 1).trim().startsWith("http", true)
    }

    private fun importLiveSpecsBlocking(name: String, specs: List<TvBoxLiveSpec>, baseUrl: String, rawJson: String?): LiveSourceEntry {
        val playlist = buildFromLiveSpecsBlocking(specs, baseUrl, depth = 0)
        val source = liveStore.upsertSource(
            name = name.trim().ifBlank { specs.firstOrNull { it.name.isNotBlank() }?.name ?: "直播源" },
            url = baseUrl,
            kind = "tvbox",
            rawText = rawJson,
            channelCount = playlist.channelCount,
            groupCount = playlist.groupCount,
            activate = true,
            cacheJson = LivePlaylistParser.toCacheJson(playlist),
        )
        onLiveSourcesChanged?.invoke()
        return source
    }

    private fun syncRouteLivesAsync(route: TvBoxRouteEntry, config: TvBoxConfig) {
        Thread({
            runCatching { importWithRouteLives(route, config) }.getOrNull()?.warning?.let { message ->
                onRemoteEvent?.invoke(TvBoxRemoteEvent.LiveSourceWarning(message))
            }
        }, "panda-route-lives").apply { isDaemon = true }.start()
    }

    private fun importWithRouteLives(route: TvBoxRouteEntry, config: TvBoxConfig): TvBoxImportResult {
        return try {
            val live = syncRouteLivesBlocking(route, config)
            TvBoxImportResult(route, live, live?.channelCount ?: 0, live?.groupCount ?: 0)
        } catch (limit: LiveSourceLimit) {
            TvBoxImportResult(route = route, warning = limit.message)
        }
    }

    /**
     * A TVBox route owns its `lives`: importing or switching to a route with live content adds a
     * live source automatically; a route without `lives` removes only the source it previously
     * contributed, leaving manual live imports untouched.
     */
    private fun syncRouteLivesBlocking(route: TvBoxRouteEntry, config: TvBoxConfig): LiveSourceEntry? {
        val existing = liveStore.findOwnedByRoute(route.id)
        if (config.lives.isEmpty()) {
            if (existing != null) {
                liveStore.deleteSource(existing.id)
                onLiveSourcesChanged?.invoke()
            }
            return null
        }
        return try {
            val playlist = buildFromLiveSpecsBlocking(config.lives, config.sourceUrl, depth = 0)
            val source = liveStore.upsertSource(
                name = route.name,
                url = route.effectiveUrl(),
                kind = "route",
                rawText = liveSpecsJson(config.lives),
                channelCount = playlist.channelCount,
                groupCount = playlist.groupCount,
                ownerRouteId = route.id,
                activate = true,
                cacheJson = LivePlaylistParser.toCacheJson(playlist),
            )
            onLiveSourcesChanged?.invoke()
            source
        } catch (limit: LiveSourceLimit) {
            throw limit
        } catch (_: Exception) {
            existing
        }
    }

    private fun liveSpecsJson(specs: List<TvBoxLiveSpec>): String = Json.stringify(
        linkedMapOf(
            "lives" to specs.map { spec ->
                linkedMapOf<String, Any?>(
                    "name" to spec.name,
                    "type" to spec.type,
                    "url" to spec.url,
                    "ua" to spec.userAgent,
                    "header" to spec.headers,
                    "epg" to spec.epg,
                    "logo" to spec.logo,
                    "channels" to spec.inlineChannels.map { seed ->
                        linkedMapOf<String, Any?>(
                            "name" to seed.name,
                            "group" to seed.group,
                            "urls" to seed.urls,
                            "logo" to seed.logo,
                        )
                    },
                )
            },
        )
    )

    private fun buildFromLiveSpecsBlocking(specs: List<TvBoxLiveSpec>, baseUrl: String, depth: Int): ParsedLivePlaylist {
        val playlists = ArrayList<ParsedLivePlaylist>(specs.size)
        var lastError: Throwable? = null
        for (spec in specs) {
            try {
                playlistForSpecBlocking(spec, baseUrl, depth)?.let(playlists::add)
            } catch (error: Exception) {
                lastError = error
            }
        }
        if (playlists.isEmpty()) {
            throw lastError ?: IllegalStateException("未解析到直播频道，请检查直播源格式")
        }
        val merged = LivePlaylistParser.mergePlaylists(playlists)
        if (merged.channels.isEmpty()) {
            throw lastError ?: IllegalStateException("未解析到直播频道，请检查直播源格式")
        }
        return merged
    }

    private fun playlistForSpecBlocking(spec: TvBoxLiveSpec, baseUrl: String, depth: Int): ParsedLivePlaylist? {
        if (spec.inlineChannels.isNotEmpty()) {
            val channels = ArrayList<LiveChannel>()
            for (seed in spec.inlineChannels) {
                val group = seed.group.ifBlank { spec.name.ifBlank { "未分组" } }
                for (url in seed.urls) {
                    channels.add(
                        LiveChannel(
                            id = "",
                            name = seed.name,
                            group = group,
                            logo = seed.logo,
                            lines = listOf(
                                LiveStreamLine(
                                    url = url,
                                    userAgent = spec.userAgent,
                                    referer = spec.headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value.orEmpty(),
                                    headers = spec.headers.filterKeys { !it.equals("User-Agent", true) && !it.equals("Referer", true) },
                                )
                            ),
                        )
                    )
                }
            }
            return LivePlaylistParser.applyDefaults(LivePlaylistParser.fromChannels(channels), spec)
        }
        if (spec.url.isBlank()) return null
        val realUrl = LivePlaylistParser.expandProxyLiveUrl(spec.url)
        if (realUrl.isBlank()) throw IllegalStateException("直播源地址无法解析：${spec.url}")
        val text = runtime.fetchText(realUrl, spec.headers)
        val clean = text.trimStart('\uFEFF').trim()
        if (depth < 2 && (clean.startsWith("{") || clean.startsWith("//") || clean.startsWith("/*"))) {
            val decoded = TvBoxConfigParser.decodePayloadText(text.toByteArray(Charsets.UTF_8))
            val nested = TvBoxConfigParser.parseLives(Json.parseObject(TvBoxConfigParser.sanitizeTvBoxJson(decoded))["lives"], realUrl)
            if (nested.isNotEmpty()) return buildFromLiveSpecsBlocking(nested, realUrl, depth + 1)
        }
        val parsed = LivePlaylistParser.parse(clean, realUrl)
        return LivePlaylistParser.applyDefaults(parsed, spec)
    }

    fun loadLivePlaylistBlocking(sourceId: String? = null): ParsedLivePlaylist? {
        val state = liveStore.get()
        val source = sourceId?.let { id -> state.sources.firstOrNull { it.id == id && it.enabled } } ?: state.activeSource() ?: return null
        if (source.id == CctvChannels.ID) return CctvChannels.playlist
        liveStore.readCache(source.id)?.let { cached ->
            LivePlaylistParser.fromCacheJson(cached)?.let { if (it.channels.isNotEmpty()) return it }
        }
        return try {
            refreshLiveSourceBlocking(source.id)
        } catch (_: Exception) {
            null
        }
    }

    suspend fun loadLivePlaylist(sourceId: String? = null): ParsedLivePlaylist? =
        withContext(Dispatchers.IO) { loadLivePlaylistBlocking(sourceId) }

    fun refreshLiveSourceBlocking(sourceId: String): ParsedLivePlaylist? {
        if (sourceId == CctvChannels.ID) return CctvChannels.playlist
        val source = liveStore.get().sources.firstOrNull { it.id == sourceId } ?: return null
        val playlist = if (source.kind == "playlist" && source.url.isNotBlank() && source.rawText != null) {
            // Older imports could keep downloaded text alongside the address.
            runCatching { buildLivePlaylistBlocking(source.url) }
                .getOrElse { buildLivePlaylistBlocking(source.url, source.rawText) }
        } else buildLivePlaylistBlocking(source.url, source.rawText)
        if (liveStore.updateCounts(source, playlist.channelCount, playlist.groupCount, LivePlaylistParser.toCacheJson(playlist)) == null) {
            return liveStore.readCache(source.id)?.let(LivePlaylistParser::fromCacheJson)
        }
        onLiveSourcesChanged?.invoke()
        return playlist
    }

    suspend fun refreshLiveSource(sourceId: String): ParsedLivePlaylist? =
        withContext(Dispatchers.IO) { refreshLiveSourceBlocking(sourceId) }

    fun deleteLiveSource(sourceId: String) {
        liveStore.deleteSource(sourceId)
        onLiveSourcesChanged?.invoke()
    }

    suspend fun loadActiveConfig(forceReload: Boolean = false): TvBoxConfig? =
        withContext(Dispatchers.IO) { loadActiveConfigBlocking(forceReload) }

    fun loadActiveConfigBlocking(forceReload: Boolean = false): TvBoxConfig? {
        val state = routeStore.get()
        val routes = state.enabledRoutes().associateBy { it.id }
        val loaded = state.enabledRouteOrder.filterNotNull().mapNotNull { id ->
            if (id == BUILTIN_DRPY_ID) {
                val available = drpy.local()
                appScope.launch(Dispatchers.IO) { runCatching { drpy.load() } }
                available?.config
            } else routes[id]?.let { route -> runCatching { loadRouteConfig(route, forceReload) }.getOrNull() }
        }
        return synchronized(configurationLock) {
            if (routeStore.get() != state) return@synchronized null
            runtime.activateConfigs(loaded + builtinQuarkConfig() + listOfNotNull(builtinShortLineConfig()))
            runtime.currentConfig()
        }
    }

    private fun loadRouteConfig(route: TvBoxRouteEntry, forceReload: Boolean = false): TvBoxConfig {
        configs[route.id]?.takeIf { it.first == route && !forceReload }?.let { return it.second }
        val config = if (route.vodOnly) {
            val sites = TvBoxVodImport.merge(listOf(TvBoxVodImport.savedSites(route.rawJson), TvBoxVodImport.savedSites(route.vodChildJson)))
            TvBoxConfig(sourceUrl = route.effectiveUrl(), sites = sites, vodOnly = true)
        } else when (val payload = readRoute(route)) {
            is ParsedTvBoxPayload.SingleConfig -> payload.config
            is ParsedTvBoxPayload.MultiRepo -> {
                val child = payload.subRoutes.firstOrNull() ?: throw IllegalStateException("暂无可用子仓")
                (runtime.fetchAndParseRoute(child.url) as? ParsedTvBoxPayload.SingleConfig)?.config
                    ?: throw IllegalStateException("子仓暂无可用站点")
            }
            is ParsedTvBoxPayload.LiveOnly -> throw IllegalStateException("该配置仅包含直播源")
        }
        val scoped = config.forRoute(route).copy(sites = config.sites.map { site ->
            site.copy(key = "${route.id}:${site.key}", vodOnly = config.vodOnly || site.vodOnly)
        })
        configs[route.id] = route to scoped
        return scoped
    }

    private fun invalidateConfiguration() {
        synchronized(configurationLock) {
            configs.clear()
            onActiveRouteChanged?.invoke()
            runtime.destroyAll()
        }
    }

    fun refreshRouteBlocking(routeId: String): TvBoxImportResult {
        val route = routeStore.get().routes.firstOrNull { it.id == routeId } ?: error("线路已删除")
        return importRouteBlocking(route.name, route.url, if (route.url.isBlank()) route.rawJson else null, route.id, activate = false)
    }

    private fun readRoute(route: TvBoxRouteEntry, refresh: Boolean = true): ParsedTvBoxPayload {
        val url = route.effectiveUrl()
        val saved = route.rawJson?.takeUnless { route.isMultiRepo }
        if (!saved.isNullOrBlank()) return runtime.fetchAndParseRoute(url, saved)
        if (!refresh) {
            val current = runtime.currentConfig()
            if (current?.pluginScope == pluginScope(route, url)) return ParsedTvBoxPayload.SingleConfig(current)
        }
        val cache = routeCache(route, url)
        val oldSingleRouteCache = File(routeCacheDir, "${route.id}.bin").takeUnless { route.isMultiRepo }
        try {
            val bytes = runtime.fetchRawRouteBytes(url)
            val parsed = TvBoxConfigParser.parse(bytes, url)
            runCatching { app.panda.tv.storage.writeAtomic(cache, bytes) }
            return parsed
        } catch (error: Exception) {
            val fallback = listOfNotNull(cache, oldSingleRouteCache).firstOrNull { it.isFile && it.length() > 0 }
                ?: throw error
            Log.w(TAG, "Using cached TVBox route")
            return TvBoxConfigParser.parse(fallback.readBytes(), url)
        }
    }

    private fun routeCache(route: TvBoxRouteEntry, url: String): File {
        val key = MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(routeCacheDir, "${route.id}-$key.bin")
    }

    private fun pluginScope(route: TvBoxRouteEntry, url: String) = "${route.id}:$url"

    private fun TvBoxConfig.forRoute(route: TvBoxRouteEntry) = copy(pluginScope = pluginScope(route, sourceUrl))

    private fun discardInactiveConfig(route: TvBoxRouteEntry?) {
        val active = runtime.currentConfig() ?: return
        if (route == null || active.pluginScope != pluginScope(route, route.effectiveUrl())) runtime.destroyAll()
    }

    private fun selectStoredRoute(routeId: String, subRouteUrl: String?, activate: Boolean = true) {
        val previous = routeStore.get().routes.firstOrNull { it.id == routeId } ?: return
        if (previous.vodOnly && subRouteUrl != null && subRouteUrl != previous.activeSubRouteUrl) {
            require(previous.subRoutes.any { it.url == subRouteUrl }) { "该子仓已不存在" }
            val child = TvBoxVodImport.read(subRouteUrl, vodFetcher()).sites
            require(child.isNotEmpty()) { "该子仓没有可用的点播站点" }
            val sites = TvBoxVodImport.merge(listOf(TvBoxVodImport.savedSites(previous.rawJson), child))
            routeStore.selectRoute(routeId, subRouteUrl, TvBoxVodImport.encode(child), sites.size, expected = previous, activate = activate).activeRoute()
        } else routeStore.selectRoute(routeId, subRouteUrl, activate = activate).activeRoute()
        configs.remove(routeId)
        runtime.destroyAll()
    }

    suspend fun selectRoute(routeId: String, subRouteUrl: String? = null): TvBoxConfig? = withContext(Dispatchers.IO) {
        selectStoredRoute(routeId, subRouteUrl)
        val cfg = loadActiveConfigBlocking(forceReload = true)
        val active = routeStore.get().activeRoute()
        if (cfg != null && active != null) syncRouteLivesAsync(active, loadRouteConfig(active))
        onActiveRouteChanged?.invoke()
        cfg
    }

    fun useBuiltInRoutes() {
        routeStore.useBuiltIn()
        configs.clear()
        runtime.destroyAll()
        liveStore.deleteAllRouteOwned()
        onLiveSourcesChanged?.invoke()
        onActiveRouteChanged?.invoke()
    }

    fun deleteRoute(routeId: String) {
        routeStore.deleteRoute(routeId)
        liveStore.deleteOwnedByRoute(routeId)
        invalidateConfiguration()
        onLiveSourcesChanged?.invoke()
    }

    fun shutdown() {
        if (gatewayHost.isInitialized()) gatewayHost.value.close()
        lanServer.stop()
        runtime.destroyAll()
        pluginProcess.unbind()
    }

    companion object {
        private const val TAG = "PandaTvBox"
    }
}

sealed class TvBoxRemoteEvent {
    data class RoutePushed(val result: TvBoxImportResult) : TvBoxRemoteEvent()
    data class RouteActivated(val routeId: String) : TvBoxRemoteEvent()
    object BuiltInActivated : TvBoxRemoteEvent()
    data class RouteDeleted(val routeId: String) : TvBoxRemoteEvent()
    data class LiveSourcePushed(val source: LiveSourceEntry) : TvBoxRemoteEvent()
    data class LiveSourceWarning(val message: String) : TvBoxRemoteEvent()
    data class LiveSourceActivated(val sourceId: String) : TvBoxRemoteEvent()
    data class LiveSourceDeleted(val sourceId: String) : TvBoxRemoteEvent()
    data class CloudUpdated(val account: CloudDriveAccount) : TvBoxRemoteEvent()
    data class CloudRemoved(val provider: CloudDriveProvider) : TvBoxRemoteEvent()
    data class SearchPushed(val query: String) : TvBoxRemoteEvent()
}
