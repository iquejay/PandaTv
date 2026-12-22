package app.panda.tv.tvbox

import android.content.Context
import android.os.Environment
import android.util.Base64
import android.util.Log
import app.panda.tv.model.Json
import app.panda.tv.model.MediaItem
import app.panda.tv.net.PublicNetwork
import app.panda.tv.playback.RemoteManifest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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
    suspend fun loadActiveConfig(): TvBoxConfig?
    fun search(site: TvBoxSite, keyword: String, quick: Boolean = true): List<TvBoxVod>
    fun detail(site: TvBoxSite, vodId: String): TvBoxVod?
    fun play(site: TvBoxSite, flag: String, id: String): TvBoxPlayResult
    /** `key` 是否指向「仅手动可选」的源（如内置夸克网盘）：自动模式不搜它，只有手动选中才放行。 */
    fun isManualOnlySource(key: String): Boolean = false
    /** 线路面板里追加展示的手动源（sourceKey to 显示名），只在已登录对应网盘时返回。 */
    fun manualOnlySources(): List<Pair<String, String>> = emptyList()
    /** 源体检排序键（越小越先尝试）；null 表示未检测/已过期，按 UNKNOWN 档处理。 */
    fun sourceHealthOrder(key: String): Long? = null
    /**
     * 内置夸克网盘「我的网盘」快路径：按转存记录/网盘目录匹配返回 own: 前缀 vod（交给 detail 只读该目录），
     * 跳过插件全盘 searchOwn；无命中返回 null，调用方回退插件搜索。
     */
    suspend fun quarkSavedVod(item: MediaItem): TvBoxVod? = null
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
    // ---- 方案C：网盘搜片 + 转存（复用 cloudStore 里已登录的夸克 Cookie）----
    val quarkShareKit = QuarkShareKit(cloudStore)
    /** 详情页「转存并播放」记录（条目 → 转存顶层 fid），用于再次进入详情页时恢复「已转存」。 */
    val quarkTransferStore = QuarkTransferStore(File(baseDir, "quark-transfers.json"))
    val shareSearch: ShareSearchSource = WpzSouSearch()
    private val pluginProcess = TvBoxPluginProcess(appContext.applicationContext) { lanServer.startProxy() }
    private val runtime = TvBoxSpiderRuntime(
        appContext = appContext,
        jarCacheDir = File(baseDir, "tvbox-jars"),
        cloudStore = cloudStore,
        lanPortProvider = { lanServer.startProxy() },
        plugins = pluginProcess,
    )
    private val gatewayHost = lazy { TvBoxNativeHost(appContext.applicationContext, { lanServer.startProxy() }, "/api/spider/media/") }

    // ---- Phase 1：源体检 / 失效禁用 / 移除墓碑 / 直播测活（独立文件持久化） ----
    val sourceOverrides = SourceOverridesStore(File(baseDir, "tvbox-source-overrides.json"))
    val healthStore = TvBoxHealthStore(File(baseDir, "tvbox-source-health.json"))
    val liveHealthStore = LiveHealthStore(File(baseDir, "live-health.json"))
    private val healthProbe = TvBoxHealthProbe(runtime)
    private val liveHealthProbe = LiveHealthProbe()
    private val healthJobLock = Any()
    private var healthJob: Job? = null
    private var liveHealthJob: Job? = null
    private val healthProgressState = MutableStateFlow<HealthProgress?>(null)
    val healthProgress: StateFlow<HealthProgress?> = healthProgressState.asStateFlow()
    private val liveHealthProgressState = MutableStateFlow<HealthProgress?>(null)
    val liveHealthProgress: StateFlow<HealthProgress?> = liveHealthProgressState.asStateFlow()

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
        appScope.launch(Dispatchers.IO) {
            delay(5_000)
            runCatching { maybeRunDailyLiveCheck() }.onFailure { Log.w(TAG, "每日直播检测未执行", it) }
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
    )

    override fun hasActiveRoute(): Boolean = routeStore.get().enabledRouteOrder.any { it != null }

    override fun usesBuiltInRoutes(): Boolean = routeStore.get().builtInEnabled

    override fun enabledRouteOrder(): List<String?> = routeStore.get().enabledRouteOrder

    override fun configuredCloudProviders(): Set<CloudDriveProvider> = cloudStore.all().keys

    override fun isManualOnlySource(key: String): Boolean =
        key == "tvbox:$BUILTIN_QUARK_SITE_KEY" || key.startsWith("tvbox:$BUILTIN_QUARK_SITE_KEY/")

    override fun manualOnlySources(): List<Pair<String, String>> =
        if (cloudStore.get(CloudDriveProvider.QUARK) != null && !sourceOverrides.isExcluded(BUILTIN_QUARK_SITE_KEY)) {
            listOf("tvbox:$BUILTIN_QUARK_SITE_KEY" to "夸克网盘")
        } else emptyList()

    override fun sourceHealthOrder(key: String): Long? = healthStore.sortKeyIfFresh(key)

    /** 内置夸克网盘源：自研插件 csp_Quark（asset 内置 jar），不走 facat.json / routeStore。 */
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

    override suspend fun quarkSavedVod(item: MediaItem): TvBoxVod? {
        val saved = QuarkOwnLookup.find(quarkShareKit, quarkTransferStore, item.id, item.title) ?: return null
        val name64 = Base64.encodeToString(
            saved.name.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP,
        )
        val id = "own:${saved.fid}|$name64|${if (saved.isFolder) "1" else "0"}"
        Log.i(TAG, "[quark] saved-vod fast-path item=${item.id} fid=${saved.fid} folder=${saved.isFolder} name=${saved.name.take(30)}")
        return TvBoxVod(id = id, name = item.title, year = item.year?.toString().orEmpty())
    }

    override fun search(site: TvBoxSite, keyword: String, quick: Boolean): List<TvBoxVod> =
        runtime.search(site, keyword, quick)

    override fun detail(site: TvBoxSite, vodId: String): TvBoxVod? =
        runtime.detail(site, vodId)

    override fun play(site: TvBoxSite, flag: String, id: String): TvBoxPlayResult =
        runtime.play(site, flag, id)

    fun startPairing(provider: CloudDriveProvider? = null) = lanServer.startPairing(provider)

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

    // ---- Phase 1：源体检 / 失效禁用 / 移除墓碑（§4.0 + §4.1） ----

    /** 当前生效配置里的全部站点（含已禁用/已移除，供源体检页展示与恢复用）。 */
    fun allActiveSitesRaw(): List<TvBoxSite> {
        loadActiveConfigBlocking()
        return runtime.currentConfig()?.sites.orEmpty()
    }

    /** 启动一次站点体检（后台 appScope，退出页面不中断；重复触发会被忽略）。 */
    fun startSiteHealthCheck(sites: List<TvBoxSite>? = null, force: Boolean = true) {
        synchronized(healthJobLock) {
            if (healthJob?.isActive == true) return
            healthJob = appScope.launch(Dispatchers.IO) {
                try {
                    runSiteHealth(sites ?: allActiveSitesRaw(), force)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    Log.w(TAG, "源体检失败", error)
                } finally {
                    healthProgressState.value = null
                }
            }
        }
    }

    /** 导入线路后自动体检一次（同站 10 分钟内不重复探测）。 */
    private fun scheduleAutoHealthCheck() {
        appScope.launch(Dispatchers.IO) {
            delay(300)
            val sites = runCatching { allActiveSitesRaw() }.getOrNull() ?: return@launch
            synchronized(healthJobLock) {
                if (healthJob?.isActive == true) return@launch
                healthJob = appScope.launch(Dispatchers.IO) {
                    try {
                        runSiteHealth(sites, force = false)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        Log.w(TAG, "自动源体检失败", error)
                    } finally {
                        healthProgressState.value = null
                    }
                }
            }
        }
    }

    private fun isLowRamDevice(): Boolean =
        (appContext.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)?.isLowRamDevice == true

    private suspend fun runSiteHealth(targets: List<TvBoxSite>, force: Boolean) {
        val now = System.currentTimeMillis()
        val sites = targets.filter { site ->
            if (sourceOverrides.isRemoved(site.key)) return@filter false
            if (force) return@filter true
            val raw = healthStore.getRaw("tvbox:${site.key}") ?: return@filter true
            now - raw.checkedAt >= AUTO_SKIP_MS
        }
        if (sites.isEmpty()) return
        val total = sites.size
        healthProgressState.value = HealthProgress(0, total, true)
        val semaphore = Semaphore(if (isLowRamDevice()) 2 else 4)
        var done = 0
        val results = coroutineScope {
            sites.map { site ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val result = runCatching { healthProbe.probe(site) }.getOrElse { error ->
                            SiteHealth(
                                key = "tvbox:${site.key}",
                                state = SiteHealth.State.DEAD,
                                detail = error.message.orEmpty().take(80),
                                failKind = SiteHealth.FailKind.UNREACHABLE,
                                checkedAt = System.currentTimeMillis(),
                            )
                        }
                        synchronized(this@TvBoxManager) {
                            done += 1
                            healthProgressState.value = HealthProgress(done, total, true)
                        }
                        result
                    }
                }
            }.awaitAll()
        }
        applyProbeResults(sites, results)
    }

    private fun applyProbeResults(sites: List<TvBoxSite>, results: List<SiteHealth>) {
        healthStore.putAll(results)
        val byKey = results.associateBy { it.key }
        var newlyDisabled = false
        for (site in sites) {
            val result = byKey["tvbox:${site.key}"] ?: continue
            when (result.state) {
                SiteHealth.State.DEAD -> if (sourceOverrides.recordDead(site.key, site.name)) newlyDisabled = true
                SiteHealth.State.OK, SiteHealth.State.SLOW -> sourceOverrides.recordAlive(site.key, site.name)
                SiteHealth.State.UNKNOWN -> Unit
            }
        }
        if (newlyDisabled) onActiveRouteChanged?.invoke()
    }

    /** 单站检测（禁用中的站点也可检测；失败也不自动解禁，等用户点「启用」）。 */
    fun probeSiteNow(site: TvBoxSite) {
        appScope.launch(Dispatchers.IO) {
            val result = runCatching { healthProbe.probe(site) }.getOrNull() ?: return@launch
            applyProbeResults(listOf(site), listOf(result))
        }
    }

    /** 手动启用/禁用：禁用即不进候选（配置保留）；启用清标记并立即单站体检一次。 */
    fun setSiteEnabled(site: TvBoxSite, enabled: Boolean) {
        sourceOverrides.setEnabled(site.key, site.name, enabled)
        if (enabled) {
            healthStore.clear("tvbox:${site.key}")
            probeSiteNow(site)
        }
        onActiveRouteChanged?.invoke()
    }

    /** 移除：记墓碑，整仓重新导入不复活；可用 [restoreSite] 恢复、[purgeRemovedSites] 彻底清除。 */
    fun removeSite(site: TvBoxSite) {
        sourceOverrides.remove(site.key, site.name)
        onActiveRouteChanged?.invoke()
    }

    fun restoreSite(key: String) {
        sourceOverrides.restore(key)
        onActiveRouteChanged?.invoke()
    }

    fun purgeRemovedSites() {
        sourceOverrides.purgeRemoved()
        onActiveRouteChanged?.invoke()
    }

    // ---- Phase 1：直播测活 / 失效隐藏 / 延迟排序（§4.3） ----

    /** 启动一次直播频道测活（后台执行；重复触发忽略）。返回是否已启动。 */
    fun startLiveHealthCheck(sourceId: String? = null): Boolean {
        val id = sourceId ?: liveStore.get().activeSource()?.id ?: return false
        synchronized(healthJobLock) {
            if (liveHealthJob?.isActive == true) return false
            liveHealthJob = appScope.launch(Dispatchers.IO) {
                try {
                    val playlist = runCatching { loadLivePlaylistBlocking(id) }.getOrNull() ?: return@launch
                    if (playlist.channels.isEmpty()) return@launch
                    val total = playlist.channels.size
                    liveHealthProgressState.value = HealthProgress(0, total, true)
                    val result = liveHealthProbe.probePlaylist(id, playlist, if (isLowRamDevice()) 4 else 8) { done, count ->
                        liveHealthProgressState.value = HealthProgress(done, count, true)
                    }
                    liveHealthStore.save(result)
                    onLiveSourcesChanged?.invoke()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    Log.w(TAG, "直播测活失败", error)
                } finally {
                    liveHealthProgressState.value = null
                }
            }
        }
        return true
    }

    /** 展示用：按体检结果隐藏失效频道并重排线路（原始 playlist 不变）。 */
    fun displayLivePlaylist(sourceId: String?, raw: ParsedLivePlaylist?, showAll: Boolean = false): ParsedLivePlaylist? =
        raw?.let { liveHealthStore.apply(sourceId, it, showAll) }

    /** 每日自动检测（默认关，仅 Wi-Fi/有线，24 小时内最多一次）。 */
    fun maybeRunDailyLiveCheck() {
        if (!LiveHealthPrefs.autoDaily(appContext)) return
        val now = System.currentTimeMillis()
        if (now - LiveHealthPrefs.lastAutoAt(appContext) < DAILY_LIVE_CHECK_MS) return
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return
        @Suppress("DEPRECATION")
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val unmetered = caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true ||
            caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) == true
        if (!unmetered) return
        LiveHealthPrefs.markAuto(appContext, now)
        startLiveHealthCheck()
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
        if (result.hasRoute) {
            invalidateConfiguration()
            scheduleAutoHealthCheck()
        }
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
            runtime.activateConfigs(if (loaded.isEmpty()) loaded else loaded + builtinQuarkConfig())
            // 禁用/移除的站点不进候选（runtime 内部仍保留完整配置，便于体检页展示与恢复）。
            runtime.currentConfig()?.let { active ->
                val visible = active.sites.filterNot { sourceOverrides.isExcluded(it.key) }
                if (visible.size == active.sites.size) active else active.copy(sites = visible)
            }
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
        private const val AUTO_SKIP_MS = 10 * 60 * 1000L
        private const val DAILY_LIVE_CHECK_MS = 24 * 60 * 60 * 1000L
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
