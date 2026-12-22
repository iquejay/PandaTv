# PandaTV 夸克网盘接入 · 最终设计（基于 master / 插件化 / 无 bypass）

- 日期：2026-12-23
- 基线：`master` = `e1bd5cf`（`v1.2.14`，`upstream/master`），**干净上游**，不含 bypass、不含夸克桥接、不含自建网盘 UI、不含 `asset://` 内置 JAR、`TvBoxSite` 无 `manualOnly`
- 状态：设计定稿（未写代码）；取代此前所有试错方案
- 取代关系：
  - `DESIGN-A-bypass.md` → **作废**（不引入 bypass）
  - `DESIGN-夸克作为源.md` → 分层架构沿用，细节以本文为准
  - `feature/quark-as-source` 的 43 个提交 → 仅作**代码来源库**，按本文重新落地，不整体 cherry-pick

---

## 0. 三条铁律

1. **唯一播放通道**：`nav.openPlayer(item.id, episode)` → `PlayerScreen`（master 原版）→ `PlaybackService` → `TvBoxSpiderRuntime` → 自研内置插件 `csp_Quark`。
2. **零 bypass**：不新增 `PlayerScreen(playback=...)` 构造、不新增 11 参 `openPlayer` 重载、不在播放器里塞 `Playback` 直链、不维护第二套选集/线路/弹幕/历史状态机。
3. **不造假条目**：不生成 `db-<hash>` 替身 `MediaItem`；网盘文件若匹配不到豆瓣条目，以**本地条目** `ql:<fid-hash>` 注册进 `MetadataStore`，由统一播放器承载。

---

## 1. 目标架构

```
  详情页                        搜索 / 自动选源                 我的夸克 · 网盘搜片
  ├─ 自动选源 ──────────┐      （不搜夸克，manualOnly）        ├─ 文件名匹配豆瓣条目 → 命中则同左
  └─ 夸克网盘 · 云 ─────┤                                      └─ 未命中 → 本地条目 ql:<fid-hash>
      转存/恢复后 ──────┼──────────────┬───────────────────────────────┘
                        ▼              ▼
              nav.openPlayer(item.id, episode)
                        │
                        ▼
        PlayerScreen（master 原版，5 个构造参数）
          ├─ 弹幕：DanmuView.load(item, episode)  ← item 必为真实条目
          ├─ 选集 / 分组：episodePlan（通用能力）
          ├─ 线路面板：sources() 首行「自动选择」+ 手动项「夸克网盘」+ 同目录版本文件
          └─ 历史 / 续播：item.id + episode
                        │
                        ▼
        PlaybackService（master 结构 + 少量钩子）
          ├─ candidates()  ─ 自动模式排除 manualOnly；手动 from="tvbox:quark" 时放行
          ├─ 快路径 QuarkOwnLookup ── 命中 QuarkTransferStore / Padas 目录 → own: vod
          ├─ sources()     ── 登录夸克后给固定手动项；选中后列同目录版本
          └─ resolve()     ── customRoutes.play(site=quark, flag, id)
                        │
                        ▼
        TvBoxSpiderRuntime  ── pluginCallTimeoutMs(quark)=30s（search/detail/play 一致）
                        │
                        ▼
   ┌────────────────────────────────────────────────────────────────────┐
   │ :tvbox_plugins 进程  │  asset://quark-spider.jar（自研，视同已批准）  │
   │  com.github.catvod.spider.Quark                                    │
   │  searchContent / detailContent / playerContent                     │
   │  own: 只读目录  ·  分享 inspectShare（只读）  ·  播放才 saveShare     │
   │  resolvePlay(fid) → { url, header:{Cookie,Referer,UA,Origin} }     │
   └────────────────────────────────────────────────────────────────────┘
```

**与旧分支的本质差别**：旧分支把「已持有 fid 的文件」绕开 PlaybackService 直接塞给 PlayerScreen（bypass）；本文让所有播放都从 `item.id` 进入 PlaybackService，fid 只作为插件内部/线路面板的参数。这样弹幕、历史、续播、线路、选集自动只有一套。

---

## 2. 关键决策（已拍板 + 已实测固化）

| 决策 | 内容 | 依据 / 教训 |
|---|---|---|
| 插件形态 | 自研 `tv/quark-spider` 模块，打 `classes.dex` 进 `quark-spider.jar`，随 App 内置 `asset://` | 第三方 spider 不可控；drpy JS 沙箱无法做响应头级联 |
| 内置 JAR 授权 | `SpiderJarTrust` 视 assets 中的自研 JAR 为已批准，`shareCloud=true`；仍逐次校 SHA-256 | 免联网/免审批；与第三方 JAR 审批严格隔离 |
| 选源策略 | `manualOnly=true`：不进自动搜索、不进 `contest`、不自动转存；手动选后按作品记住 | 2026-12-21 拍板；避免自动模式抢播/偷偷占网盘 |
| 搜索/详情 | **只读**，绝不 `saveShare`；`searchOwn` 收紧，命中即止 | `QuarkClient.searchOwn` 实测调优 |
| 播放时才转存 | `playerContent` 内 `ensureSaved → locate → resolvePlay`；直链现取、短缓存 1–2 分钟 | 直链小时级过期且带 Cookie 校验 |
| 转存落点 | 「我的网盘 / Padas转存 / 分类」，分类按需创建；记录持久化 `files/quark-transfers.json` | 真实转存实测；分享方常把文件名改拆字，按 fid 认 |
| 快路径 | 宿主按转存记录/目录名直接构造 `own:` vod，代替慢速 `searchOwn` | 播放页选夸克原 9s 超时；现约 9s 含插件冷启动完成 |
| 二次匹配回退 | `detail` 名匹配失败且 `vod === savedVod` 时用 `search` 项再判一次 | `35e0923` 真机 bug：目录名带前缀导致候选被静默丢弃 |
| 超时 | 夸克源 search/detail/play 统一 30s；其它源维持 9s / 15s | `play` 曾写死 15s，与 search/detail 不一致 |
| 失败语义 | 失效转存记录自动移除；读取异常不删记录；手动选夸克失败给可读 OSD | `QuarkOwnLookup.find` 约定 |

---

## 3. 模块设计

### 3.1 `tv/quark-spider`（独立 Gradle 模块，纯 Kotlin）

不依赖 `app.panda.tv.*`（DexClassLoader 与宿主 ClassLoader 不同）；OkHttp + org.json；源码可从旧分支 `tv/quark-spider/src/main/java/app/panda/tv/quarkspider/QuarkClient.kt` 移植并补齐以下接口。

**主类**：`com.github.catvod.spider.Quark : Spider`

| 方法 | 行为 |
|---|---|
| `init(context)` | 从 `SpiderContext` 读 `.quark` / `quark` 凭证（`syncCloud` 已注入）；初始化私有缓存目录 |
| `searchContent(key, quick)` | 首页有「Padas转存」时 `searchOwn`（优先 Padas 子树 → 最多 6 个其它根目录 → 总上限 24 目录，命中即止）；否则搜公开分享并 `inspectShare`（只读 top 1–2，缓存 10 分钟） |
| `detailContent(id)` | `own:<fid>\|<b64url(name)>\|<1/0>` → 只读列目录；`share:<shareId>\|...` → 只读列分享文件；输出 `vod_play_from` / `vod_play_url`，每集保留原文件名标签（供 `episodePlan` 分组） |
| `playerContent(flag, id)` | 解析 fid → 查已转存缓存，未转存则 `saveShare` 到宿主指定的 `Padas转存/分类` → 定位文件 → `resolvePlay(fid)` → 返回 `{url, header:{Cookie,Referer,Origin,User-Agent}, format}` |

**id 编码约定**：
- 已转存/我网盘：`own:<fid>|<base64url(name)>|<isFolder:1/0>`（`Base64.URL_SAFE or NO_PADDING or NO_WRAP`）
- 公开分享：`share:<shareId>|<pwd>|<fid>|<base64url(name)>`

**必须实现的纯 Kotlin 能力**（对应旧分支 `QuarkShareKit` + `QuarkClient`）：
`listRoot / listFiles / ensureDir / saveShare(toPdirFid) / inspectShare / searchOwn / inspectOwn / playOwn / resolvePlay / 响应头 Cookie 合并`。

### 3.2 宿主内置 JAR 加载（改 master 2 个文件）

- `SpiderJarTrust.kt`：新增 `assetPayload(name)`，识别 `asset://quark-spider.jar` → 解包到 `tvbox-jars/<sha256>.jar`，写 `Approval(sha256, shareCloud = true)`；自研 JAR 不参与第三方 URL/MD5 审批流。
- `TvBoxSpiderRuntime.kt`：`pluginCallTimeoutMs(site)` 对 `quark` 返回 30_000L，其余 search/detail 9_000L、play 15_000L；`search` / `detail` / `play` 三处统一调用它。
- **第三方插件边界不变**：仍走 URL + MD5 + SHA-256 审批，默认 `shareCloud=false`；内置夸克插件是唯一自动获得 `shareCloud=true` 的 JAR。

### 3.3 内置源注册与 `manualOnly`（改 master 3 个文件）

- `TvBoxModels.kt`：`TvBoxSite` 增 `val manualOnly: Boolean = false`。
- `TvBoxManager.kt`：运行时把 `TvBoxSite(key = "quark", name = "夸克网盘", type = 3, jar = "asset://quark-spider.jar", manualOnly = true)` 并入生效配置（不写入 `facat.json`、不污染用户线路）。
- `PlaybackService.kt`：
  - `selectTvBoxSites` / `candidates` 自动模式排除 `manualOnly`；`from="tvbox:quark"` 时只放行它；
  - `sources()` 在登录夸克后追加固定手动项「夸克网盘」（`sourceKey="tvbox:quark"`），并支持该源下同目录版本文件子项；
  - 沿用 master 的 `preferred[item.id]` 与首帧 `confirmPlayback` 记住 `lineKey`。

### 3.4 宿主侧三个纯逻辑组件（新增，均可 JVM 单测）

| 组件 | 职责 | 来源 |
|---|---|---|
| `QuarkSaveLayout.kt` | `categoryForTitle`（短剧 > 综艺/动漫/纪录片 > 电视剧 > 电影）、`resolveTargetForTitle`、按需建「Padas转存/分类」 | 旧分支 `a2b8bc1` / `9dc081b` |
| `QuarkTransferStore.kt` | `files/quark-transfers.json`：`itemId → (topFid, isDir, hitId)`，失效移除、异常不删 | 旧分支 `d023dee` |
| `QuarkOwnLookup.kt` | `find(kit, store, itemId, title)`：记录 topFid 直定位 → 目录按 fid/名找视频 → 无记录按名扫 Padas 布局；`scoreName` 标点容错 | 旧分支 `9dd40ea` |

**单一保存入口**：详情页夸克 tab 与「网盘搜片」必须共用同一个 `saveToPadas(item, share)`，避免再次出现旧分支「分享搜索页存根目录」的割裂。

### 3.5 快路径衔接（改 `PlaybackService.searchCustomRouteCandidates`）

```
site.key == "quark" 时：
  savedVod = runCatching { resolver.quarkSavedVod(item) }.getOrNull()   // QuarkOwnLookup
  list = if (savedVod != null && termIndex == 0) listOf(savedVod)
         else resolver.search(site, term, quick = true)
  ...
  raw = toRawVod(fullVod)
  match = matchTvBoxTitleLoose(item, raw, hints)
          ?: if (vod === savedVod) matchTvBoxTitleLoose(item, toRawVod(savedVod), hints) else null
          ?: continue
```

宿主把 `QuarkOwnLookup.find` 的结果包成 `own:` vod 交给插件，`detail` 只读该目录，彻底绕开 `searchOwn` 的 BFS 成本。

---

## 4. 统一播放与 UI（无 bypass 的闭环）

### 4.1 `PlayerScreen` 保持 master 原版

构造仅 5 个参数（`ctx, nav, initialItem, initialEpisode, restored`）；`saveRoute()` 原样只存 `id / episode / episodeKey / play / position`。`DanmuView.load(item, episode)` 不需要 `meta` 参数——因为 `item` 一定是真实条目，`workId/title/year` 直接可用。

### 4.2 三个入口如何全部收敛

**A. 详情页**（master `DetailScreen.kt` 增一行，不引入旧分支的站点懒探测）
- 线路行固定两项：`自动选源`（master 原行为）、`夸克网盘 · 云`。
- 点夸克 tab：优先读 `QuarkTransferStore` 恢复「我的网盘 · 匹配 N 个视频 / 已转存 · 直读播放，不用再转存」；无记录则只读搜公开分享，展示「转存并播放」卡片（主按钮）。
- 点已转存视频或转存成功 → `nav.openPlayer(item.id, episode)`，并预置本片首选源 `tvbox:quark`；之后线路面板、弹幕、选集、历史全走统一路径。

**B. 搜索 / 自动选源**（master `SearchScreen`、`HomeScreen` 不变）
- `manualOnly` 保证不搜夸克、不转存、不参与自动选源。用户在线路面板手动选「夸克网盘」后按作品记住。

**C. 我的夸克 / 网盘搜片**（新功能，S2 落地，与播放器解耦）
- 这两个页面只做**文件浏览与转存管理**，不构造 `Playback`。
- 点视频：先按文件名/目录名匹配豆瓣条目 → 命中则 `nav.openPlayer(item.id, ...)` + 首选 `tvbox:quark`（走 `QuarkOwnLookup`）；
- 匹配不到 → 注册**本地条目** `MediaItem(id = "ql:<fid-hash>", title = 文件名, type = MOVIE/TV...)` 到 `MetadataStore`（带 `quarkFid` 映射），再 `nav.openPlayer(item.id)`：
  - 线路面板的夸克手动项直接用该 fid 取链（无需猜测标题）；
  - 首页「继续观看」与历史页通过 `MetadataStore` 正常解析 `ql:` 条目；
  - 弹幕因无豆瓣 `workId` 自然跳过，不报错；
  - **没有任何 bypass 分支**。

### 4.3 线路面板、版本与清晰度

- 沿用 master `sources()` 首行「自动选择」；登录夸克后追加手动项「夸克网盘」，选中后列出同一目录内的其它版本文件（如 `4K` / `1080p`）。
- 切换版本 = 用新 fid 重走 `playerContent → resolvePlay`，更新 `lineKey`、当前播放项；不假设固定清晰度档位（实际档位由夸克对该文件返回决定，可能只有 4K/720P 两档）。
- 失败时保持旧画面 + 短暂 OSD，显示插件返回的可读原因。

### 4.4 选集分组（通用能力，非网盘专属）

在 `Episode` / `Line` 上增加可选 `episodePlan = List<EpisodeSlot(number, label, main)>`，驱动「正片 / 加更·先导」Tab、集标签展示与「下一集同组」。插件 `vod_play_url` 保留原文件名标签作为输入；任何源都可提供 `episodePlan`，不再需要 bypass 专属 `bypassEpisodes`。

### 4.5 历史与续播

统一按 `item.id + episode` 记录，`ql:` 与 `db-` 条目均由 `MetadataStore` 解析；进度、集数、下一集、连播全部复用 master 实现。

---

## 5. 安全与授权边界

| JAR | 来源 | 审批 | 凭证共享 | 风险 |
|---|---|---|---|---|
| `asset://quark-spider.jar` | 本仓库自研，随 App 打包 | 视同已批准（SHA-256 校验） | `shareCloud=true`（仅给本插件） | 等同 App 本体 |
| 第三方 `spider.jar` | 用户导入的线路配置 | 人工 review + SHA-256 锁定 | 默认 `false`，用户显式勾选才开 | 同 UID 进程、可下发原生可执行（如实测 `Pizazz/pvideo-armeabi-v7a`、`LoadNiMa`）；撤销即卸载并清凭证 |

设计约束：**绝不把夸克凭证交给第三方 spider**；内置插件凭证同步只走 `SpiderContext.syncCloud`；第三方插件授权与夸克功能完全解耦，不授权第三方不影响夸克直读。

---

## 6. 实施分期（每期可编译、可装机验证）

| 阶段 | 内容 | 验收 |
|---|---|---|
| **S0 插件基线** | 从 master 建分支；搬入纯 Kotlin 夸克客户端 + `tv/quark-spider`；`asset://` 内置 JAR 加载；注册 `manualOnly` 源；凭证注入；`pluginCallTimeoutMs` | 插件进程起来；`detail(quark, own:...)` / `play(quark, ...)` 返回 m3u8；线路面板出现「夸克网盘」 |
| **S1 转存与快路径** | `QuarkSaveLayout` / `QuarkTransferStore` / `QuarkOwnLookup`；`searchCustomRouteCandidates` 快路径 + 二次匹配回退；统一 `saveToPadas` | 播放页手选夸克 ≤10s 起播；详情转存落 `Padas转存/电影` 且重进恢复「已转存」 |
| **S2 UI 入口收敛** | 详情页两 tab（无站点探测）；「我的夸克 / 网盘搜片」以 `ql:` 本地条目入统一 `openPlayer`；`MetadataStore` 扩展 | 三个入口都能起播；历史/继续观看/弹幕/选集/下一集正常；全仓 `grep bypass` 为 0 |
| **S3 通用能力** | `episodePlan` 分组、同目录版本切换、清晰度展示、OSD 与失败态打磨 | 真机矩阵全过（§8）；`assembleDebug` + `testDebugUnitTest` 通过 |

---

## 7. 文件清单与旧分支移植对照

**从 `feature/quark-as-source` 直接搬（纯逻辑，基本不改）**
`tv/quark-spider/…/QuarkClient.kt`、`QuarkOwnLookup.kt`、`QuarkSaveLayout.kt`、`QuarkTransferStore.kt`、`QuarkEpisodeParser.kt`、`QuarkPlayPrepare.kt`、`QuarkPlaybackMapper.kt`、`QuarkSavedLocator.kt`、`QuarkVideoFilter.kt`、`PanSouSearch.kt`、对应单测、`resources/community/` 体检工具与清单。

**在 master 上小改**
`SpiderJarTrust.kt`（asset 批准）、`TvBoxSpiderRuntime.kt`（超时按源）、`TvBoxModels.kt`（`manualOnly`）、`TvBoxManager.kt`（内置源注册）、`PlaybackService.kt`（manualOnly 放行 + 快路径 + 二次匹配回退）、`DetailScreen.kt`（两 tab + 夸克资源区）、`MetadataStore.kt`（本地条目）、`MERGE-UPSTREAM.md`（改动点清单）。

**彻底丢弃（不要移植）**
`PlayerScreen` 全部 bypass 分支与 `bypass*` 字段、`surrogateItem` / `db-` 替身生成、`DanmuView.load(meta)` 补丁、`Screen.kt` / `MainActivity.kt` 的 11 参 `openPlayer` 重载、`DetailSourceHub` 中的 `probeSites / SiteLine / episodesOf`、`QuarkBypassVersions` 的 bypass 专属用法、`DESIGN-A-bypass.md`。

---

## 8. 真机验收清单（每条给可观测信号）

| # | 场景 | 通过信号 |
|---|---|---|
| 1 | 详情页「自动选源」 | 日志无 `quark` 搜索/转存；选集与播放正常；无站点探测文案 |
| 2 | 详情页「夸克网盘 · 云」恢复已转存并点播 | 显示「已转存 · 直读播放」；`[quark] saved-vod fast-path` → `detail(quark, own:...)` → `play` m3u8；画面起播 |
| 3 | 播放页线路面板手选「夸克网盘」（从其它源切入） | 约 9s 内切换成功；面板「夸克网盘 ✓」；若目录名带前缀也不静默失败 |
| 4 | 同目录其它版本文件 / 清晰度 | 面板列出版本项；选中后重新取链、画面与时长变化 |
| 5 | 弹幕 | 顶部有「弹幕」按钮；`[danmu] request done comments>0`；画面可见弹幕 |
| 6 | 选集 / 下一集 / 分组 Tab | 集标签正确；下一集取新直链；加更与正片分组切换正常 |
| 7 | 历史 / 继续观看 / 续播 | 历史页显示该片（含 `ql:` 本地条目）；重进同一集进度命中 |
| 8 | 我的夸克 / 网盘搜片点播 | 匹配到豆瓣走 `db-` 条目，未匹配走 `ql:` 条目；均无 bypass、无崩 |
| 9 | 未登录夸克 | 不卡自动选源；面板不显示/置灰夸克；手动选给扫码提示 |
| 10 | 第三方插件不授权 | 夸克直读不受影响；第三方线路报「请在线路页确认 TVBox 插件」属预期 |

---

## 9. 维护约定

- 只本地提交，不 push / PR / 发布；每阶段一个提交，附真机证据（日志 + 截图归档）。
- `MERGE-UPSTREAM.md` 记录对 master 的最小改动点，方便后续同步上游。
- 每次验收后同步资料库报告页；严格区分「截图证据 / 日志证据 / API 链路验证 / GUI 端到端」。
