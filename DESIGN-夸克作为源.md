# 设计：夸克网盘作为源 —— 自研 TVBox 插件 `csp_Quark`

- 日期：2026-12-21
- 分支：`feature/quark-as-source`
- 状态：待确认（先设计，未写代码）
- 前置：`feature/pandatv-quark-bridge` 已提交 `b223542`（详情页「网盘源」入口）
- 范围：本轮只做夸克；其他网盘仅做接口预留（见 §4.2）

---

## 一、要解决什么

前面几轮做下来的夸克能力（搜分享 → 转存 → 直链 → 选集/下一集/续播/综艺 Tab）功能本身可用，但接入方式是「外挂」的：

| | 原 App 的源模型 | 现在的夸克 |
|---|---|---|
| 入口 | 统一搜索 → 详情 → 播放；线路在播放页切换 | 顶栏「网盘搜片」「我的夸克」、详情页「网盘源」按钮+弹窗，三处独立 |
| 取流 | `PlaybackService` 聚合并选源、选线路、解析 | `PlayerScreen` 的 bypass 分支直接塞 `Playback`，跳过内容库/线路 |
| 历史 | 历史挂在条目 id 上，历史页/继续观看可用 | 用 `db-<hash>` 替身 id，历史页查不到豆瓣条目被过滤掉 |
| 选集 | 条目集数 + `Rules` | 平行的一套 `EpisodePlaybacks` / `QuarkEpisodeParser` |
| 搜索 | 搜片页聚合各源 | 搜片页搜不到夸克 |

结果：夸克看过的片，历史里没有；搜片搜不到；线路面板选不到；还额外维护一套播放器分支。**要把夸克收敛回原 App 的「源」里**。

### 方案选择

把夸克做成**我们自己实现的 TVBox 插件**（`csp_Quark`，DEX JAR），走 PandaTv 现成的插件通道（`TvBoxSpiderRuntime` + 自定义 TVBox 源），而不是在 `PlaybackService` 里塞一个 native provider：

- 插件协议天然就是「搜片 → 详情 → 播放」三步，正好对上网盘「搜分享 → 列文件 → 转存取链」；
- 作为 TVBox 源进入主链路后，搜索聚合、详情线路面板、`lineKey`/手动选择记忆、`confirmPlayback`、历史绑条目 id 全部自动复用，改动面比 native provider 小得多；
- 插件内部仍然是我们自己的 Kotlin 代码，复用已实测的 `QuarkShareKit` / `QuarkEpisodeParser` / `QuarkPlayPrepare` / `QuarkPlaybackMapper` / `QuarkSavedLocator`，不是交给第三方 spider；
- 原生能力（取链响应头 Cookie 合并、凭证注入、去重缓存）都还在我们手里，只是外壳换成了标准插件。

### 目标

1. 夸克以自研插件（显示名「夸克网盘」）成为一个普通的源，在播放页「线路」面板可选、可切。
2. 搜索、详情、历史、自动连播走原有通道，不再单独维护 bypass 主路径。
3. 选集与综艺分组**暂缓**：属于与源无关的通用能力（见 §3.5），本轮插件只保证集标题/顺序正确。
4. 对上游代码改动保持最小（插件独立模块 + 少量注册/钩子），方便后续合主分支。

### 非目标（本轮不做）

- 离线缓存/下载；
- 手机端/桌面端（只做 TV 端）；
- 百度/UC/阿里/115 等其他网盘（只预留 `CloudDrive` 抽象，见 §4.2）；
- 把夸克写进 `facat.json`；
- 综艺「正片 / 加更」Tab 迁到统一播放器（通用能力，另列）。

---

## 二、源码里的「源」是怎么走的

以现有 TVBox 配置（例如 `facat.json`，40 个 `sites`）为例，TV 端一条完整的取流链路：

```
SearchScreen / DetailScreen「播放」
        │  nav.openPlayer(item.id, episode, episodeKey)
        ▼
PlayerScreen ──► PlaybackService.resolve(item, episode, ...)
                        │
                        ├─ candidates(item)          候选聚合（带缓存）
                        │    ├─ searchBuiltInCandidates   内置规则源（CMS API）
                        │    └─ searchCustomRouteCandidates 自定义 TVBox 源（type 3 spider → CustomRouteResolver.search/detail）
                        │    → List<Candidate(source, vodId, lines: List<Line>, ...)>
                        │
                        ├─ attempts(item, ep)        把候选展开成 Attempt(source, line, Episode)
                        │
                        ├─ sources(item, ep)         → PlaySources(list, current) ──► 播放页「线路」面板
                        │
                        └─ choose(...) → resolveAtVersion(...)
                              ├─ 剧集带 tvBoxSiteKey → customRoutes.play(site, flag, id)
                              │      → TvBoxPlayResult(url, headers, format)
                              │      → Playback(url, format, headers…) → startExoPlayer
                              └─ 否则 probeMedia(Episode, source, ...) → Playback(url, format, headers…)
```

关键点（已核对源码）：

- 插件播放结果 `TvBoxPlayResult` 支持 `url`、`headers`、`format`（`TvBoxSpiderRuntime.parsePlayPayload` 解析 `header` / `headers` 字段），`PlaybackService.probe` 会把它原样放进 `Playback(headers = result.headers, publicMedia = …)`，最终由 `PlayerScreen.startExoPlayer` 的 `DefaultHttpDataSource` 下发 **Cookie / Referer / UA**。**播放内核不需要为夸克做任何事**。
- 历史：正常播放写历史的 id 是 `mediaItem.id`（豆瓣条目 id），历史页用 id 去内容库查条目展示。夸克现在用 `db-<hash>` 替身 id，所以历史页查不到 → 被过滤。
- 上游 `47a45e0` 变更（已同步）：`Playback` 增加 `lineKey`、`drpy`；首帧后 `confirmPlayback` 记住可播线路；线路面板首行是「自动选择」，手动源按作品记住；自动模式 `contest(...)` 会**并行**探测同组多条 Attempt。详见 §3.4。

---

## 三、目标架构

```
             ┌──────────────────────────────────────────────────────────────┐
 SearchScreen │  PlaybackService（不动主结构）                                  │
 DetailScreen │   candidates(item)                                            │
      │      │     ├─ 内置规则源                                          │
      │      │     ├─ 自定义 TVBox 源（facat 的 spider）                    │
      │      │     └─ 自定义 TVBox 源：csp_Quark（自研插件）                 │
      │      │            searchContent(title) → 分享搜索 + inspectShare（只读）│
      │      │            → vod 列表（vod_id=shareId，playUrl=各集 fid）      │
      │      │   sources(item, ep) ──► 线路面板：… / 夸克网盘（tvbox:quark）  │
      │      │   resolve(item, ep, from="tvbox:quark:…")                     │
      │      │     └─ customRoutes.play(site=quark, flag, id)                │
      │      │          → 插件 playerContent：ensureSaved → locate → resolvePlay│
      │      │          → 返回 { url, header:{Cookie,Referer,UA}, format }   │
      ▼      │          → TvBoxPlayResult → Playback(headers) → ExoPlayer    │
 PlayerScreen┴─► 统一播放器（Phase 3 删 bypass）                              │
             └──────────────────────────────────────────────────────────────┘
```

### 3.1 插件形态与注册

- **插件本体**：新增独立 Gradle 模块（建议 `tv/quark-spider/`，纯 Kotlin + OkHttp），实现 `com.github.catvod.crawler.Spider` 的 `init / searchContent / detailContent / playerContent`，编译打包成 `classes.dex` 放进 `quark-spider.jar`（沿用冷启动猫影视 spider 约定）。
- **复用的现有逻辑**：`QuarkShareKit`（`search` / `inspectShare` / `saveShare` / `listFiles` / `resolvePlay`）、`QuarkEpisodeParser`、`QuarkPlayPrepare`、`QuarkPlaybackMapper`、`QuarkSavedLocator`。插件内不建议直接依赖 App 的 `app.panda.tv.*` 类（DexClassLoader 的 classloader 不同），应把可复用部分抽成一个纯 Kotlin 共享模块（`:quark-core`，或插件模块内整合），App 与插件各自编译引用。
- **宿主注册**：不写进 `facat.json`，作为内置路线/内置站点注入自定义源列表（键 `quark`，名称「夸克网盘」），可开关、可调优先级。开关与优先级记在应用自己的源管理里。
- **JAR 来源（已定：B，随 App 内置）**：把 `quark-spider.jar` 打进 assets（`asset://quark-spider.jar`），给 `TvBoxSpiderRuntime` / `SpiderJarTrust` 加一个很小的「内置 JAR」入口：按 sha256 从 assets 解出到 `tvbox-jars/`，视同已批准且 `shareCloud=true`（免审批弹窗、免联网、免 MD5 校验）。改动点记入 `MERGE-UPSTREAM.md`。
  - 不采用 A（托管 URL + 首次审批）：需要联网下载 + 用户在线路页点确认；功能相同但体验差。
- **凭证注入**：扫码登录仍是 App 的 `CloudDriveStore`；本项目已有 `PanConfigCloud` 绑定（`quarkCookie` / `setQuarkCookie` / `clearQuarkCookie`）与 `shareCloud` 机制（审批通过后把云端凭证同步给插件、并给插件进程私有文件）。我们的插件在 `ext`/`pan` 声明自己消费 `quarkCookie`，即可免手填 Cookie。
- **插件返回值约定**：
  - `searchContent`：`vod_id` = 分享 ID（或 `shareId#pwd`）；`vod_name` 清洗掉画质/更新字样便于与豆瓣匹配；
  - `detailContent`：`vod_play_from` = `quark`（单线路）；`vod_play_url` 每集形如 `第1期上$<shareId>|<fid>|<label>`（具体编码自定）；若目录聚合出 N 集，按 `QuarkEpisodeParser` 的顺序输出；
  - `playerContent`：返回 JSON `{ "url": "<直链>", "header": {"Cookie": "...", "Referer": "...", "Origin": "...", "User-Agent": "..."}, "format": "mp4" }`（`parsePlayPayload` 已识别 `header`/`headers`）。

### 3.1.1 为什么是「自研插件」而不是第三方 spider 或 native provider

| 方案 | 优点 | 问题 |
|---|---|---|
| 用第三方现成 `csp_Quark` | 零开发 | 黑盒、依赖别人维护、可能绑 9978/PanConfig；把网盘 Cookie 交给外部代码；它返回什么 headers/怎样转存不受控；随时失效 |
| 在 `PlaybackService` 加 native provider（上一版方案） | 全在手里 | 要改 `PlaybackService` 选源/搜索/解析多处，和上游冲突面大；搜索匹配、线路、`lineKey`、`confirmPlayback` 都要自己再接一遍；本质上再造一套并行通道 |
| **自研 `csp_Quark` 插件（本方案）** | 执行代码仍是自己的（响应头 Cookie 合并、直链现取、去重缓存、解析规则）；外壳是标准 TVBox 插件，主链路全部复用；和上游冲突最小 | 需要 JAR 构建/分发/首次审批；插件 play 有 15s 超时（§3.3）；插件进程里状态要自己落盘 |

**原生能力不丢**：所谓「这不是配置 spider」——它不是别人写好的配置，而是我们自己的 Kotlin 逻辑包成插件；`/file/v2/play` 响应头 `Set-Cookie: Video-Auth=…` 与轮换 `__puus` 的合并、再作为播放请求头交给 ExoPlayer，全部在插件内用 OkHttp 完成。drpy JS 沙箱做不到响应头级联（`Set-Cookie` 多值会被 `joinToString(", ")` 拼坏，且 JS 通道当前拿不到宿主注入的云盘凭证），优先级排在 DEX 插件之后。

### 3.2 搜索阶段不落盘（只搜、不转存）

- `searchContent(key)`：用已有的分享搜索源（`WpzSouSearch` 等）搜片名 → 对 top 1–2 个候选调**新增的只读 `inspectShare`**（拆自 `saveShare` 里的 `share/sharepage/detail`）确认目录/视频存在 → 返回 vod 列表。
- `detailContent(vod_id)`：只读列出分享文件 → `QuarkEpisodeParser.group()` 聚合集号/标签 → 生成 `vod_play_url`（每集带 fid）。
- **绝不在搜索/详情阶段调用 `saveShare`**：避免一搜索就往用户网盘里塞东西。`inspectShare` 结果按 shareId 缓存（约 10 分钟）。

### 3.3 播放时才转存（`playerContent`）

```
playerContent(flag, id):
  1. 解析出 shareId / fid / label
  2. 查已转存缓存（shareId → 目标目录/视频 fid）；命中直接跳到 4
  3. 未转存：saveShare(shareUrl) → SaveResult(topFids…) → QuarkSavedLocator.locate(...) → 写缓存
  4. 目录型：在已转存目录里按 fid/集号定位该集文件；单视频型：直接就是该 fid
  5. resolvePlay(fid) → 选最高档流（沿用 QuarkPlaybackMapper，过滤 Q480P 等）
  6. 返回 { url, header: { Cookie, Referer, Origin, User-Agent }, format: "mp4" }
```

- **超时**：`PlaybackService.probe` 调 `customRoutes.play` 目前是 `withTimeout(15_000L)`；`saveShare` 的转存任务轮询最长约 18s（30×600ms），首次转存很可能超时。处理：插件内缩短轮询/限制重试，并把超时按源放宽（例如对 `tvbox:quark` 用 30s），或首次超时返回可重试错误由宿主重试一次（需改一处超时常量，写进 `MERGE-UPSTREAM.md`）。
- **直链时效**：直链必须每次播放现取，不缓存进剧集；同一集重复「线路探测」可能多次取链，插件内对 `fid → (url, 过期时间)` 做短缓存（1–2 分钟），过期重取。
- **转存去重**：同一 shareId 只转存一次（缓存文件放 App 私有目录，插件可写 `filesDir`/`cacheDir`；或经宿主传入路径）。
- 失败返回可读错误（未登录/转存失败/取链失败），宿主 `showError` 会带出。

### 3.4 线路面板与选源策略（对齐上游）

- 夸克是自定义 TVBox 源之一，`sourceKey = "tvbox:quark"`，`lineKey = "tvbox:quark:<线路名>"`；`winner.complete` 自动补 `lineKey`，首帧后 `confirmPlayback` 记住它，下一集/重试/连播沿用。
- **仅手动可选，不参与自动（已拍板）**：`TvBoxSite.manualOnly = true`。自动模式下 `selectTvBoxSites` 排除 `manualOnly` 站点——既不搜夸克分享、不 `inspectShare`、更不会 `contest` 并行探测或偷偷转存；也**没有**"自动失败后兜底夸克"这一步。
  - 线路面板：`sources()` 在登录夸克后追加固定选项「夸克网盘」（`sourceKey = "tvbox:quark"`），不需要预先搜索即可展示。
  - 手动选中（面板点「夸克网盘」，`from` 命中夸克）：`candidates(..., from)` 只放行 `manualOnly` 站点并只搜夸克 → 解析/转存/取链/播放；上游 `preferred[item.id] = from`（手动选择按作品记住）+ 首帧后 `confirmPlayback` 记住它，下一集/重试/连播沿用（`attempts(from = asked)` 继续只放行夸克）。
  - 切回其他源：面板里选别的源即走 `preferred` 覆盖；自动模式不会自己切回夸克。
- 集数对齐：`Episode.number` 用夸克自己的 1..N；豆瓣条目集数不同时，线路切换按数字对齐（对齐不到停第 1 集并提示），沿用现有 `PlaybackMatchers` 逻辑。
- 失败态：手动选了夸克但失败，显示上游 `MANUAL_LINE_FAILED` + 夸克的可读原因。

### 3.5 选集与综艺分组（暂缓，通用能力）

- 结论：**这部分和夸克不是强绑定**。「正片 / 加更·先导」两 Tab、按组下一集、集标签展示，应该做成播放器/剧集模型的通用能力（例如给 `Playback` 或线路附加一个可选的 `episodePlan = List<EpisodeSlot(number, label, main)>`），任何源都能用；本轮**不做**。
- 本轮插件只保证：输出顺序正确、每集标题保留原文件名里的关键信息（`第1期上`、`第7期下`、`加更`、`先导片` 等），以后通用能力落地时直接拿来标注分组。
- 现有的 bypass 综艺 Tab 先保留（`feature/pandatv-quark-bridge` 上的实现不动），等通用 `episodePlan` 上了再迁到统一播放器并随 Phase 3 一起删。
- 普通剧集（如《来自星星的你》）在统一播放器里直接走 `Line.episodes` 选集面板即可，无需额外改动。

### 3.6 历史与续播

- 走插件/线路播放时，写历史的 id 就是 `mediaItem.id`（豆瓣条目 id），历史页正常显示、首页继续观看正常，**不需要 `db-` 替身**。
- 从「我的夸克 / 网盘搜片」点播：先按文件/目录名去目录搜同名条目 → 命中则进详情并切到夸克线路；匹配不到再保留 bypass 兜底。
- 每集进度：统一按 `item.id + episode` 记；从第 N 集进、下次从第 N 集续播。

### 3.7 入口收敛

| 现有入口 | 收敛后 |
|---|---|
| 顶栏「网盘搜片」 | 保留（网盘资源是独立场景）；点结果优先走「匹配豆瓣条目 → 详情 → 夸克线路」，匹配不到才 bypass |
| 顶栏「我的夸克」 | 保留为文件/转存管理；点视频同上去匹配 |
| 详情页「网盘源」按钮 | **已删除**（`7bba249`）；夸克只在播放器线路面板里手动选 |
| `PlayerScreen` bypass 分支 | Phase 3 删除 |
| `db-<hash>` 替身 MediaItem | 仅「匹配不到豆瓣条目」时兜底 |

---

## 四、和 `facat.json`、其他网盘的关系

### 4.1 与 `facat.json`

- 不改 `facat.json`，不往里加夸克站点。它是猫影视格式；我们的 `csp_Quark` 是自研插件，作为**内置自定义源**注册，不依赖 `facat.json` 的 `sites`/`spider`。
- 在用户看来它就是源列表里的一个源（线路面板可选、可开关）；实现上是自研插件，而不是 facat 里某个第三方 spider。
- facat 里的 `PanMarket / 米搜 / 盘搜` 等网盘站照旧走 TVBox 通道，与我们的夸克播放无关。

### 4.2 其他网盘（本轮只预留）

现状：项目只有「凭证层」覆盖多网盘（`CloudDriveProvider`：夸克/UC/阿里/115 原生扫码，百度/天翼/123/PikPak/移动手动或浏览器登录；`PanConfigCloud` 绑定各网盘 Cookie 字段），**播放链路只有夸克**。

预留方式：插件内部把网盘能力抽成 `CloudDrive` 接口（搜分享 / 只读探测 / 转存 / 列表 / 取直链+headers），`provider=quark` 为第一个实现，`ext` 里选 provider。

| 网盘 | 难度/建议 |
|---|---|
| 夸克（已有） | 本轮做 |
| UC | 与夸克同源（`__puus` 体系/接口形态接近），最容易复用，下一批首选 |
| 阿里云盘 / 123 | API 清晰、有成熟公开方案，中等 |
| 115 | 有成熟方案，认证略绕 |
| 天翼 / 移动 | 接口杂、资料少 |
| 百度 | 转存风控严、非会员限速狠，体验差，不建议做 |
| 迅雷 | 需逆向网页接口 + 验证码/设备指纹，脆弱，不建议做 |

---

## 五、分期与验收

### Phase 1：自研插件打通播放

- 新增 `:quark-spider`（或等价目录）模块 + `csp_Quark`（searchContent / detailContent / playerContent）。
- 新增 `QuarkShareKit.inspectShare()`（只读）；插件内复用解析/取链/转存/定位逻辑。
- 宿主：内置 JAR（`asset://quark-spider.jar`，视同已批准 + `shareCloud`）、注册内置源 `quark`（`manualOnly`）、凭证注入（`SpiderContext.syncCloud` 写 `.quark` / `${packageName}_preferences`）、`PlaybackService` 仅在手动选中夸克时搜它并放宽 play 超时。
- 验收（真机）：
  1. 搜「来自星星的你」→ 豆瓣详情 → 播放（自动源，不搜夸克、不转存）→ 线路面板出现「夸克网盘」手动项；选它 → 转存+取链播放出画面（720P）。
  2. 线路切回豆瓣源 / 其他 TVBox 源正常；再切回夸克正常；去别的片再回来，记住之前选的夸克线路（按作品记住）。
  3. 选集 1..N 标签正确（普通剧集）；下一集出画面；退出重进同一集续播命中。
  4. 历史页出现该片、显示集数/进度；首页继续观看能点回。
  5. 未登录夸克时：自动模式不因夸克卡住/不偷偷转存；线路面板不显示（或置灰）夸克项，手动选夸克给出扫码提示；其他源不受影响。
  6. 单视频 / 《我的夸克》回归正常；无 FATAL。

### Phase 2：搜索融合 + 入口归位

- 搜片页结果里加夸克分组/角标（按需加载，不阻塞豆瓣主结果）。
- 「我的夸克 / 网盘搜片」点播 → 匹配豆瓣条目 → 详情 → 夸克线路；匹配不到才 bypass。
- （详情页「网盘源」按钮已在决策后直接删除。）

### Phase 3：删 bypass

- 删除 `PlayerScreen` bypass 字段/分支、`DetailQuarkPanel` 弹窗、`db-` 主路径；`nav.openPlayer` 收敛。
- 更新 `MERGE-UPSTREAM.md` 改动点清单。
- 回归 Phase 1 全部用例 + `assembleDebug`。

### 独立事项（不阻塞，通用能力）

- 统一播放器的「选集分组 / 正片-加更 Tab / 下集同组」：做成源无关能力（`episodePlan`），再把现有 bypass 的综艺 Tab 迁过来。

---

## 六、风险与待定

| 风险 | 说明 | 应对 |
|---|---|---|
| JAR 分发与首次审批 | 自定义源加载 JAR 目前只认 URL（`SpiderJarSpec(url, md5)`），且要过 `SpiderJarTrust` 审批（共享云盘凭证） | **已定 B**：内置 assets（`asset://quark-spider.jar`）+ 小改运行时/信任层，视同已批准 + `shareCloud` |
| play 超时 | 宿主 `customRoutes.play` 15s；转存轮询最长 18s | 缩短轮询 + 对 `tvbox:quark` 放宽到 30s / 超时自动重试一次 |
| 插件进程隔离 | 插件跑在独立进程/ClassLoader，不能直接用 App 类；缓存/凭证要落文件或由宿主传 | 抽出纯 Kotlin 共享模块；缓存路径通过 `ext`/宿主传入；凭证走 PanConfigCloud |
| 标题匹配 | 分享标题带 4K/更新至/全xx集 等噪音 | 清洗 + 现有匹配规则；命中不到再由用户在线路里手动选 |
| 分享探测成本 | 每个候选要 `inspectShare` | 只取 top 1–2、缓存 10 分钟、快速超时放弃 |
| 转存重复/占空间 | 每次都要存进「来自：分享」 | 按 shareId 去重缓存，已转存直接复用 |
| 直链过期 | 小时级，CDN 校验 Cookie/UA/Referer | `playerContent` 现取；短缓存 1–2 分钟；失败重取一次 |
| 自动模式被夸克抢播/偷偷转存 | `contest` 并行探测 | `manualOnly`：自动模式完全不搜/不探测夸克，只在线路面板手动选中时 resolve |
| 豆瓣集数与夸克集数不一致 | 豆瓣 20 集 vs 网盘 43 条 | Episode 用夸克 1..N，按数字对齐 |
| 上游合并冲突 | 自研插件方案下 `PlaybackService` 改动收敛为 `manualOnly` 放行、`from` 透传、超时与面板手动项，主要是注册点与 `PlayerScreen` bypass（Phase 3 删） | 改动点全部记进 `MERGE-UPSTREAM.md`；插件独立模块不进上游文件 |

**已拍板（2026-12-21）**：

1. 默认策略：**手动可选、选了后记住**——夸克不进自动模式（也不做自动兜底）；线路面板手动选「夸克网盘」后按作品记住。
2. 「我的夸克 / 网盘搜片」点播：接受「先按片名/目录名匹配豆瓣条目 → 进详情 → 夸克线路；匹配不到才 bypass」。bypass = 现有的直连播放分支（`PlayerScreen(playback=…)`，见 `DESIGN-A-bypass.md`），跳过豆瓣条目直接放夸克直链，会在 Phase 3 删除。
3. 详情页「网盘源」按钮：**删掉**（已完成 `7bba249`）。
4. JAR 分发：**B. 打进 App assets**，小改加载器/信任层免审批。

---

## 七、涉及文件清单

**新增**
- `tv/quark-spider/`（独立 Gradle 模块，Android library → d8 出 `classes.dex` → `quark-spider.jar` 进 App assets）— `com.github.catvod.spider.Quark`：`init / searchContent / detailContent / playerContent`；自带纯 Kotlin 夸克 API 客户端（OkHttp 同步 + org.json，不依赖 `app.panda.tv.*`）、`inspectShare` 只读探测、转存去重缓存（`context.filesDir/quark-saved.json`）、直链短缓存。
- 既有 `QuarkShareKit` / `QuarkEpisodeParser` / `QuarkSavedLocator` 继续服务「我的夸克」；插件不直接依赖它们（DexClassLoader 进程内不依赖 App 实现，避免 R8 影响）。共享逻辑如需收敛，后续抽 `:quark-core`。

**宿主改动（尽量少）**
- 内置 JAR：`SpiderJarTrust` / `TvBoxSpiderRuntime` 识别 `asset://` → 解到 `tvbox-jars/<sha256>.jar`，视同已批准 + `shareCloud=true`
- 内置源注册：`TvBoxManager.loadActiveConfigBlocking` 把 `TvBoxSite(quark, manualOnly=true)` 并入首个配置
- `PlaybackService.kt`：`manualOnly` 站点自动排除、`sources()` 面板手动项、`from` 透传到 `candidates/searchCandidates/searchCustomRouteCandidates`、`tvbox:quark` play 超时放宽（30s）
- 凭证：沿用 `SpiderContext.syncCloud`（`.quark` 文件 + `${packageName}_preferences` 的 `.quark` / `quark` 键 + `TV/cloud_drives.json`）
- `PlayerScreen.kt`：Phase 3 删 bypass；综艺 Tab 暂留
- `MERGE-UPSTREAM.md`：记录改动点

---

## 八、上游同步记录

- **2026-12-21 同步 `7788dev/PandaTv@47a45e0`（TV 1.2.11 / Panda 1.2.17）**，跨越 18 个上游提交、119 个文件。
  - 与夸克直接相关的上游变化：选源重构（`lineKey`/`drpy`、`confirmPlayback`、「自动选择」行、手动线路按作品记住、`automatic` 参数）、DRPY JS 规则导入与线路保留、标题搜索拼音/首字母索引、HLS 解码恢复重试、弹幕分轨。
  - 合并方式：因 github.com git 端口不可达，用 `codeload.github.com` 拉取压缩包，在本地按 `e1bd5cf` 父提交构造同步提交 `d171e36` 后 `git merge`；唯一冲突在 `PlayerScreen.changeQuality`（保留上游 `fromSource = null` + 我们的 bypass 分支）。
  - 补充：压缩包导出忽略了被 `.gitignore` 命中的 `tv/app/src/main/assets/cacerts.pem`，已从上游 blob 恢复（`4b0b1cf`），哈希与上游一致。
  - 验证：`:app:assembleDebug`、`:app:testDebugUnitTest` 通过。
  - 分支状态：`feature/pandatv-quark-bridge` → `1fe7906` + `4b0b1cf`；`feature/quark-as-source` 已合入，均未 push。
