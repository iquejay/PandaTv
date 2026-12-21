# 合上游（7788dev/PandaTv）指引

本 fork 的全部功能改动都在分支 `feature/pandatv-quark-bridge`。
本文说明将来合并上游更新时如何把冲突面降到最低。

## 一、改动分类（决定冲突风险）

### A. 纯新增文件 —— 零冲突，直接保留

这些文件上游没有，合并时 Git 原样保留，永不冲突：

- `tv/app/src/main/java/app/panda/tv/tvbox/PanSouSearch.kt` — wpzsou 聚合搜索
- `tv/app/src/main/java/app/panda/tv/tvbox/QuarkShareKit.kt` — CAS Cookie 转存/列目录/v2-play 取链
- `tv/app/src/main/java/app/panda/tv/tvbox/QuarkPlaybackMapper.kt` — QuarkPlay→Playback 纯映射
- `tv/app/src/main/java/app/panda/tv/ui/ShareSearchScreen.kt` — 全屏搜片页
- `tv/app/src/main/java/app/panda/tv/ui/MyQuarkScreen.kt` — 我的夸克目录页
- `DESIGN-A-bypass.md` — 方案A设计文档

### B. 本机编译适配 —— 合上游时跳过这个 commit

commit `0b39253 build(tv): 本机编译适配` 包含：

- `tv/gradle.properties` — 禁用 SDK 自动下载
- `tv/settings.gradle.kts` — 国内镜像源
- `tv/gradlew` — 可执行权限位

这些**不是产品功能**，是为了在本机编译。上游的构建配置通常更通用。
合并时**跳过这个 commit**，用上游版本即可。

### C. 接线锚点 —— 少量、分散，冲突面小

这些是必须贴着上游类改的"钩子"，已完成最小化：

| 文件 | 改动 | 说明 |
|---|---|---|
| `Screen.kt` | +3 行 | Navigator 接口加 3 个方法声明 |
| `MainActivity.kt` | +27 行 | 3 个 override + 顶栏"网盘搜片"按钮 |
| `TvBoxManager.kt` | +3 行 | 新增 quarkShareKit / shareSearch 两个成员 |
| `CloudDriveScreen.kt` | +8 行 | 网盘登录中心里的"网盘搜片"入口按钮 |
| `PlayerScreen.kt` | +68 行 | bypass 模式（最大锚点，见下） |

`CloudDriveScreen` 原本有 175 行死代码弹窗搜片（方法从未被调用、功能已被
`ShareSearchScreen` 覆盖），已在 commit `adbbf5b` 删除，改动从 +175 降到 +8。

## 二、PlayerScreen bypass 冲突处理（最需留意）

`PlayerScreen.kt` 是 1948 行主业务类，bypass 改动分散在 6 处：

1. 构造函数参数（+4 可选参数）
2. 4 个 bypass 字段 + surrogate MediaItem（~14 行）
3. `init` 里 1 行分支
4. `startBypass()` 方法（~18 行）
5. `changeQuality` / `nextEpisode` / `syncDanmu` / `loadDanmu` 守卫（各 1-16 行）

这些无法抽成独立文件——必须访问 PlayerScreen 的私有状态（`playbackData`、
`startExoPlayer` 等）。**上游若改 PlayerScreen，冲突大概率落在这里。**

处理方式：合并时逐个核对这 6 处，保留上游其他改动，只把 bypass 钩子重新贴上。
参照 `DESIGN-A-bypass.md` 的"8 处 bypass 守卫"清单，逐条确认。

## 三、推荐合并流程

```bash
# 1. 确保本地 feature 分支干净、已提交
git checkout feature/pandatv-quark-bridge
git status   # 应为空

# 2. 抓取上游
git fetch upstream

# 3. 把上游更新合进 feature（注意方向：上游 → 你的分支）
git merge upstream/master

# 4. 解决冲突（按本文分类处理）
#    - A 类：保留
#    - B 类：若 gradle.properties/settings 冲突，用上游版本
#    - C 类：逐个核对钩子，保留上游改动 + 重新贴 bypass 钩子

# 5. 编译验证
cd tv && ./gradlew assembleDebug

# 6. 装机实测（见交接文档：adb-relay + install-apk.sh）
#    必测：网盘播放出画面 + 正常剧集探测 + 续播
```

## 四、为什么选 merge 而不是 rebase

- 本仓库是浅克隆（master 是 `grafted`），rebase 需要完整历史，可能失败
- merge 保留合并痕迹，将来若要把功能贡献回上游，一个 PR 就能看全改动
- 冲突处理方式一样，merge 更直观

## 五、若要给上游提 PR

只提交 A 类（新增文件）+ C 类（接线锚点），**不含 B 类本机适配**。
C 类里 `PlayerScreen` 的 bypass 改动是主要功能，PR 时重点说明其设计
（见 `DESIGN-A-bypass.md`）。

---

## 六、同步记录

### 2026-12-21：同步上游 `47a45e0`（TV 1.2.11 / Panda 1.2.17）

- 跨度：18 个上游提交、119 个文件；上游对选源做了重构（`Playback.lineKey/drpy`、`confirmPlayback`、线路面板「自动选择」+ `PlaySources.manual`、`resolve(..., automatic)`、`contest` 并行探测）、DRPY JS 规则导入、标题拼音/首字母索引、HLS 解码恢复重试。
- 合并结果：唯一冲突在 `PlayerScreen.changeQuality`（上游改成 `fromSource = null`，我们这里有 bypass 分支），保留两者。
- 同步方式：本机 git 协议连 github.com 超时，改用 `codeload.github.com` 下载 `47a45e0` 压缩包，按 `e1bd5cf` 为父在本地构造同步提交（`d171e36`）再 merge。压缩包导出忽略了 `.gitignore` 命中的 `tv/app/src/main/assets/cacerts.pem`，已单独恢复（`4b0b1cf`）。
- 验证：`:app:assembleDebug`、`:app:testDebugUnitTest` 均通过。
- 后续注意：`PlaybackService.choose` 的自动模式会**并行**跑同组 Attempt，新源（如夸克）若只靠 `priority` 排后面，仍可能被并发探测/抢播，需要显式分组（见 `DESIGN-夸克作为源.md` §3.4）。

---

## 七、Phase 1 宿主改动点（内置夸克插件 `csp_Quark`，2026-12-21）

> 目的：把自研夸克源做成标准 TVBox 插件（`tv/quark-spider` → `assets/quark-spider.jar`），主链路全部复用上游选源/线路面板/确认线路；上游文件只动了下面几个小锚点。

| 文件 | 改动 | 上游冲突风险 |
|---|---|---|
| `tv/settings.gradle.kts` / `tv/build.gradle.kts` | 新增 `:quark-spider` 模块（`com.android.library`，版本与 AGP 一致） | 低（各加一行） |
| `tv/app/build.gradle.kts` | `CopyQuarkSpiderJar`：把 `:quark-spider:quarkSpiderJar`（d8 出的 `classes.dex` 打成 jar）作为生成 assets 打进 APK | 低（纯新增任务） |
| `tvbox/TvBoxModels.kt` | `TvBoxSite` 新增 `manualOnly: Boolean = false`；常量 `BUILTIN_QUARK_SITE_KEY/SCOPE/JAR` | 低（字段带默认值） |
| `tvbox/SpiderJarTrust.kt` | 支持 `asset://<name>`：从 assets 读 jar、按 sha256 缓存，视同已批准且 `shareCloud=true`（走现有 `syncCloud` 注入凭证） | 低 |
| `tvbox/TvBoxSpiderRuntime.kt` | `SpiderJarTrust` 构造时传 `assetReader`（读 assets） | 低（1 行） |
| `tvbox/TvBoxManager.kt` | `CustomRouteResolver` 增加默认方法 `isManualOnlySource` / `manualOnlySources`；`loadActiveConfigBlocking` 把内置 `quark` 站点（`manualOnly`）并入配置 | 中（`loadActiveConfigBlocking` 1 行） |
| `playback/PlaybackService.kt` | ① `sources()` 末尾追加手动源选项；② `attempts()` 把 `from` 传入 `candidates()`；③ `candidates()`/`searchCandidates()`/`searchCustomRouteCandidates()` 透传 `from`，手动源用独立缓存键并只放行它自己；④ `selectTvBoxSites` 排除 `manualOnly`（手动选中时只放行它）；⑤ `probe()`/`contest()` 对 `tvbox:quark` 放宽到 30s（`QUARK_REACH_MS` / `QUARK_PLAY_PLUGIN_TIMEOUT_MS`） | 中（逐处标了 `// 手动源` 注释） |

- 回退方式：删掉 `manualOnly` 相关分支即可回到上游行为；插件本体与这些锚点解耦（`tv/quark-spider/` 为独立模块）。
- `PlayerScreen` 本轮未改；Phase 3 删 bypass 时一并清理。

---

## 八、模拟器验证修复（2026-12-21）

> 电视离线，用 Android 模拟器（Pixel_API_30，Android 11）安装 `app-debug.apk` 验证 Phase 1，顺带修了 3 个真机同样会遇到的问题。

| 文件 | 改动 | 原因 | 上游冲突风险 |
|---|---|---|---|
| `tv/quark-spider/.../QuarkClient.kt` | 新增 `exactJson()` 自定义 `RequestBody`（`contentType()` 精确返回 `application/json`），替换全部 `toRequestBody(jsonMedia)`；HTTP 错误信息带响应正文前缀（截 160 字） | OkHttp 的 `String.toRequestBody` 会追加 `; charset=utf-8` 且 `BridgeInterceptor` 用 body.contentType() 覆盖 header，WPZSOU `/api/transfers` 严格校验 `application/json`，原写法必返 415 `TRANSFER_INVALID_REQUEST` | 无（插件独立模块） |
| `tvbox/TvBoxPluginProcess.kt` | `connected()` 绑定插件进程等待 5s → 15s | 冷启动（模拟器/低端盒子首次绑定）实测 >5s，首次选源直接报「TVBox 插件进程未就绪」 | 低（1 行常量） |
| `playback/PlaybackService.kt` | `querySite()` 搜索预算：`tvbox:quark` 用 `QUARK_SEARCH_MS = 45_000`，其余源保持 `catalogueTimeoutMs(9s)` | 夸克要「转链任务轮询 + 只读列目录」，9s 预算下插件冷启动后只剩 1s | 低（逐源判断 2 行） |

- 模拟器实测：启动 → 设置 → 线路与直播 / 手机管理二维码（`http://10.0.2.15:9979/`）→ 自动源播放正常；注入测试夸克凭证后线路面板出现「夸克网盘」手动项，选中后日志确认走 `tvbox:quark` → 插件进程执行 `searchContent`/`detailContent`。
- 未验证：转存 → 定位 → 取链 → 出画面。2026-12-21 晚已在小米电视真机用**真实夸克登录态**验证（不仅是测试凭证）：线路面板出现「夸克网盘」、插件进程启动、`detailContent` 返回剧集条目，但搜到的公开分享均已失效（`分享内没有可播放的视频` / `该资源分享已失效`），取链未产出直链、App 回退其他线路。**端到端未通过**，需账号内有有效分享资源才能验收；截图与日志的证据分级见 `DESIGN-源生态吸收.md` §10.4。
- 回退：三处都是局部常量/请求体改动，可单独回退。

---

## 九、Phase 1 源治理改动点（§4.0 禁用/移除 + §4.1 源体检 + §4.3 直播治理，2026-12-21）

> 新增逻辑集中在独立文件；上游文件只加小锚点，逐条记在这里。设计见 `DESIGN-源生态吸收.md` §十。

**纯新增（零冲突）**
- `tvbox/SourceOverrides.kt`、`tvbox/TvBoxHealthStore.kt`、`tvbox/TvBoxHealthProbe.kt`、`tvbox/LiveHealth.kt`
- `ui/SourceHealthScreen.kt`
- `app/src/test/java/app/panda/tv/tvbox/SourceGovernanceTest.kt`（9 个单测）

**锚点改动**

| 文件 | 改动 | 上游冲突风险 |
|---|---|---|
| `tvbox/TvBoxManager.kt` | 新增 `sourceOverrides/healthStore/liveHealthStore/healthProbe/...` 成员与进度 flow；`CustomRouteResolver` 加默认方法 `sourceHealthOrder`；`manualOnlySources()` 排除已禁用/移除的夸克；`loadActiveConfigBlocking` 返回前过滤 `isExcluded` 站点（runtime 内部保留完整配置）；`importRouteBlocking` 成功后 `scheduleAutoHealthCheck()`；新增 `allActiveSitesRaw / startSiteHealthCheck / probeSiteNow / setSiteEnabled / removeSite / restoreSite / purgeRemovedSites / startLiveHealthCheck / displayLivePlaylist / maybeRunDailyLiveCheck`；`init` 末尾 5s 后 `maybeRunDailyLiveCheck()` | 中（`loadActiveConfigBlocking` 返回块、文件末尾新增一大段方法，均为新增/局部包装） |
| `playback/PlaybackService.kt` | `prioritizeSites` 在冷却/近期失败分组后 `sortedBy { resolver.sourceHealthOrder("tvbox:${site.key}") ?: SiteHealth.UNKNOWN_ORDER }`（+import `SiteHealth`） | 低（函数体替换 8 行） |
| `tvbox/TvBoxVodImport.kt` | 暴露 `probeUrl(api, type)`（包装原私有 `probe`） | 低（纯新增 1 行函数） |
| `ui/Screen.kt` / `ui/MainActivity.kt` | Navigator 加 `openSourceHealth()`；MainActivity 实现 + `restoreNavigation` 加 `sourcehealth` 路由 | 低（各 +4~5 行） |
| `ui/TvBoxConfigScreen.kt` | 顶栏加「源体检」按钮；`changeLive` 刷新直播源后调用 `startLiveHealthCheck(id)`（toast 改为「已刷新，正在检测频道…」） | 低 |
| `ui/LiveScreen.kt` | 新增 `showAllChannels/healthUnsubscribe` 字段；`onShown` 订阅 `liveHealthStore` 动态重绘；标签栏末尾「显示全部/仅看可用」开关；`showGroup` 经 `displayLivePlaylist` 应用隐藏/排序 | 中（`showGroup` 重写 + 标签栏追加 1 个 pill） |
| `ui/LivePlayerScreen.kt` | `startPlaylistLoad` 中 `loadLivePlaylist` 结果经 `displayLivePlaylist(sourceId, it, false)` | 低（1 行） |
| `ui/SettingsScreen.kt` | 「线路与账号」区加「每日自动检测直播源」开关（`LiveHealthPrefs`，SharedPreferences `tv-live-health`） | 低 |

- 回退：新增文件可整体删除；锚点均为局部新增/包装，逐个回退即可回到上游行为。
- 行为提醒：`PlaybackService.prioritizeSites` 仅排序不删源，`DEAD` 源仍会在其余源都失败时被尝试。

**附：测试目录与 `SpiderJarTrust` 构造参数顺序（2026-12-21）**
- 稀疏检出补加 `tv/app/src/test`（`git sparse-checkout add tv/app/src/test`），全量单测 328 个可运行。
- `SpiderJarTrust` 构造参数顺序改为 `(approvalsFile, jarDir, assetReader = null, download)`，让上游旧测试的尾随 lambda 仍绑定 `download`；`TvBoxSpiderRuntime` 调用点同步改为命名参数（`assetReader = {...}, download = ::downloadJar`）。合上游时保留此顺序，否则 `SpiderJarTrustTest` 会编译失败。
