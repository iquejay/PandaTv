# PandaTV 夸克网盘接入 · 最终设计（基于 master / 插件化 / 统一播放通道）

- 日期：2026-12-23；修订：2026-12-24（转存目录正名 `PandaTV转存` + 详情页公开分享转存失败自动顺延 + 「我的夸克」多级可展开目录树 + 已转存默认夸克 + 网盘搜片并入搜索页模式切换 + 网盘分享与「我的夸克」右栏均统一为与影视一致的 2:3 海报墙 + 转存后规范化命名与和谐风险边界 + 首页入口收口：撤「网盘搜片」按钮，「我的夸克」升顶栏一级入口 + 分享链接直达 / 扫码输入 / 最近观看 / 转存历史与容量上限 / 空态与错误三段式 / 排序悬浮层 / 焦点与返回规范等补充，见 §4.11）
- 基线：`master` = `e1bd5cf`（`v1.2.14`，`upstream/master`），**干净上游**，不含旧分支的播放桥接、不含自建网盘 UI、不含 `asset://` 内置 JAR、`TvBoxSite` 无 `manualOnly`
- 状态：设计定稿（未写代码）；取代此前所有试错方案
- 取代关系：
  - 旧版播放桥接方案文档 → **作废**（不引入绕开 `PlaybackService` 的旧方案）
  - `DESIGN-夸克作为源.md` → 分层架构沿用，细节以本文为准
  - `feature/quark-as-source` 的 43 个提交 → 仅作**代码来源库**，按本文重新落地，不整体 cherry-pick

---

## 0. 三条铁律

1. **唯一播放通道**：`nav.openPlayer(item.id, episode)` → `PlayerScreen`（master 原版）→ `PlaybackService` → `TvBoxSpiderRuntime` → 自研内置插件 `csp_Quark`。
2. **播放链路唯一**：不新增 `PlayerScreen(playback=...)` 构造、不新增 11 参 `openPlayer` 重载、不在播放器里塞 `Playback` 直链、不维护第二套选集/线路/弹幕/历史状态机。
3. **不造假条目**：不生成 `db-<hash>` 替身 `MediaItem`；网盘文件若匹配不到豆瓣条目，以**本地条目** `ql:<fid-hash>` 注册进 `MetadataStore`，由统一播放器承载。

---

## 1. 目标架构

```
  详情页                        搜索 / 自动选源                 我的夸克 · 搜索（含网盘分享）
  ├─ 自动选源 ──────────┐      （不搜夸克，manualOnly）        ├─ 文件名匹配豆瓣条目 → 命中则同左
  └─ 夸克网盘 ─────┤                                      └─ 未命中 → 本地条目 ql:<fid-hash>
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
          ├─ 快路径 QuarkOwnLookup ── 命中 QuarkTransferStore / PandaTV 目录 → own: vod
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

**与旧分支的本质差别**：旧分支把「已持有 fid 的文件」绕开 PlaybackService 直接塞给 PlayerScreen；本文让所有播放都从 `item.id` 进入 PlaybackService，fid 只作为插件内部/线路面板的参数。这样弹幕、历史、续播、线路、选集自动只有一套。

---

## 2. 关键决策（已拍板 + 已实测固化）

| 决策 | 内容 | 依据 / 教训 |
|---|---|---|
| 插件形态 | 自研 `tv/quark-spider` 模块，打 `classes.dex` 进 `quark-spider.jar`，随 App 内置 `asset://` | 第三方 spider 不可控；drpy JS 沙箱无法做响应头级联 |
| 内置 JAR 授权 | `SpiderJarTrust` 视 assets 中的自研 JAR 为已批准，`shareCloud=true`；仍逐次校 SHA-256 | 免联网/免审批；与第三方 JAR 审批严格隔离 |
| 选源策略 | `manualOnly=true`：不进自动搜索、不进 `contest`、不自动转存；手动选后按作品记住 | 2026-12-21 拍板；避免自动模式抢播/偷偷占网盘 |
| 搜索/详情 | **只读**，绝不 `saveShare`；`searchOwn` 收紧，命中即止 | `QuarkClient.searchOwn` 实测调优 |
| 播放时才转存 | `playerContent` 内 `ensureSaved → locate → resolvePlay`；直链现取、短缓存 1–2 分钟 | 直链小时级过期且带 Cookie 校验 |
| 转存落点 | 「我的网盘 / PandaTV转存 / 分类」，分类按需创建；记录持久化 `files/quark-transfers.json`；旧拼写「Padas转存」仅作只读兼容识别，不再新建 | 真实转存实测；分享方常把文件名改拆字，按 fid 认；2026-12-24 正名，避免旧目录拼错扩散 |
| 公开分享失败顺延 | 详情页公开分享卡片按「画质分 → 更新时间」排序；某条转存失败时**自动顺延试下一条**，仅单条资源级失败可顺延，登录/网络等全局失败立即中止；转存成功即停并交回统一 `openPlayer` | 旧分支第 1 条失效只能手动逐条点；顺延只发生在转存前选源阶段，播放仍走统一 `openPlayer` |
| 快路径 | 宿主按转存记录/目录名直接构造 `own:` vod，代替慢速 `searchOwn` | 播放页选夸克原 9s 超时；现约 9s 含插件冷启动完成 |
| 二次匹配回退 | `detail` 名匹配失败且 `vod === savedVod` 时用 `search` 项再判一次 | `35e0923` 真机 bug：目录名带前缀导致候选被静默丢弃 |
| 超时 | 夸克源 search/detail/play 统一 30s；其它源维持 9s / 15s | `play` 曾写死 15s，与 search/detail 不一致 |
| 失败语义 | 失效转存记录自动移除；读取异常不删记录；手动选夸克失败给可读 OSD | `QuarkOwnLookup.find` 约定 |
| 我的夸克目录树 | 左栏多级可展开/折叠树（+ / − / ›），展开才 `listFiles` 懒加载；面包屑可点跳转；上/下遍历可见节点、左/右收放、OK 进入或播放 | 2026-12-24 新增，见 §4.7；旧分支仅支持整页逐级钻取、面包屑只读 |
| 已转存默认夸克 | 有**有效**转存记录时，详情页与播放页默认选中「夸克网盘」并走快路径直读；本质是写入 master 的 `preferred[item.id]` 偏好记忆，`manualOnly` 不变、不进自动选源、不搜索不转存；用户手动切源成功后覆写偏好 | 2026-12-24 新增，见 §4.8；兼顾「打开即直读」与「不抢自动选源」 |
| 搜索页模式切换与首页入口收口 | 「网盘搜片」并入 `SearchScreen`：搜索框下加「影视 / 网盘分享」切换，共用关键词与 D-pad 键盘但**结果不混排**；首页顶栏撤销「网盘搜片」按钮，由「搜索」按钮进 `SearchScreen` 后页内切「网盘分享」；「我的夸克」升为首页顶栏一级入口（替换原「网盘搜片」位置），直达 `MyQuarkScreen` | 2026-12-24 拍板，见 §4.9；两类数据源与主动作不同，混排会污染 master 搜索与 `manualOnly` 边界；首页不再保留「网盘搜片」独立按钮，搜索页也不再嵌套「我的夸克 ›」下钻 |
| 转存后规范化命名 | 转存成功后 best-effort 用 `POST /1/clouddrive/file/rename` 把顶层目录/单视频改成标准片名（豆瓣优先，否则清洗分享标题），只改 fid 对应的显示名，记 `originalName` 可回滚；失败不影响播放；「我的夸克」另有单条手动重命名 | 2026-12-24 新增，见 §4.10；分享方拆字/谐音导致名字乱；**改名只管可读性，不承诺防和谐**（平台按内容哈希与源头分享链清理） |
| 链接直达与扫码输入 | 「网盘分享」模式提供链接/提取码直达与一次性扫码输入；直达解析 shareId 后复用 S8 只读预览，确认才走 `saveToPandaTV`；二维码关闭即失效、不常驻局域网服务 | 2026-12-24 新增，见 §4.11.1；打通「群聊/手机拿到链接 → 电视上看」闭环，遥控器不便输入中文与长链接 |
| 转存容量与清理 | 默认上限 50 条可配；超限引导按时间 FIFO 清理，删除前二次确认，且只删 `QuarkTransferStore` 记录在案的顶层目录并同步清缓存 | 2026-12-24 新增，见 §4.11.2；避免长期用爆盘，同时不误删用户自建目录 |
| 空态与错误口径 | S4/S7/S8 空态「为什么空 + 限制 + 下一步」并带可聚焦动作；错误沿用 `QuarkShareFallback` 三段式「哪一环错了 + 缺什么 + 去哪补」；失败自动顺延 | 2026-12-24 新增，见 §4.11.4；TV 端不能出现只能返回的无助死文案 |

---

## 3. 模块设计

### 3.1 `tv/quark-spider`（独立 Gradle 模块，纯 Kotlin）

不依赖 `app.panda.tv.*`（DexClassLoader 与宿主 ClassLoader 不同）；OkHttp + org.json；源码可从旧分支 `tv/quark-spider/src/main/java/app/panda/tv/quarkspider/QuarkClient.kt` 移植并补齐以下接口。

**主类**：`com.github.catvod.spider.Quark : Spider`

| 方法 | 行为 |
|---|---|
| `init(context)` | 从 `SpiderContext` 读 `.quark` / `quark` 凭证（`syncCloud` 已注入）；初始化私有缓存目录 |
| `searchContent(key, quick)` | 首页有「PandaTV转存」（含旧拼写「Padas转存」兼容）时 `searchOwn`（优先 PandaTV 子树 → 最多 6 个其它根目录 → 总上限 24 目录，命中即止）；否则搜公开分享并 `inspectShare`（只读 top 1–2，缓存 10 分钟） |
| `detailContent(id)` | `own:<fid>\|<b64url(name)>\|<1/0>` → 只读列目录；`share:<shareId>\|...` → 只读列分享文件；输出 `vod_play_from` / `vod_play_url`，每集保留原文件名标签（供 `episodePlan` 分组） |
| `playerContent(flag, id)` | 解析 fid → 查已转存缓存，未转存则 `saveShare` 到宿主指定的 `PandaTV转存/分类` → 定位文件 → `resolvePlay(fid)` → 返回 `{url, header:{Cookie,Referer,Origin,User-Agent}, format}` |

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
  - 沿用 master 的 `preferred[item.id]` 与首帧 `confirmPlayback` 记住 `lineKey`；`preferredLineFor(item)` 在**无用户显式偏好**且存在有效转存记录时返回 `"tvbox:quark"`（见 §4.8），不改动 `candidates()` 的自动模式排除规则。

### 3.4 宿主侧纯逻辑组件（新增，均可 JVM 单测）

| 组件 | 职责 | 来源 |
|---|---|---|
| `QuarkSaveLayout.kt` | `ROOT_DIR = "PandaTV转存"`；`categoryForTitle`（短剧 > 综艺/动漫/纪录片 > 电视剧 > 电影）、`resolveTargetForTitle`、按需建「PandaTV转存/分类」；`pickRootDir` 优先精确匹配 `PandaTV转存`，其次识别旧拼写「Padas转存」与其它含「转存」的目录（只读兼容，不新建） | 旧分支 `a2b8bc1` / `9dc081b` + 2026-12-24 正名 |
| `QuarkTransferStore.kt` | `files/quark-transfers.json`：`itemId → (topFid, isDir, hitId)`，失效移除、异常不删 | 旧分支 `d023dee` |
| `QuarkOwnLookup.kt` | `find(kit, store, itemId, title)`：记录 topFid 直定位 → 目录按 fid/名找视频 → 无记录按名扫 PandaTV 布局（兼容旧 Padas 目录名）；`scoreName` 标点容错 | 旧分支 `9dd40ea` |
| `QuarkShareFallback.kt`（新增纯逻辑） | 公开分享列表的「失败分类 + 顺延决策」：输入 `(hits, startIndex, attempt)`，输出 `继续下一条 / 中止 / 成功` 与可读原因；不依赖 Android UI，可 JVM 单测 | 见 §4.6 |
| `QuarkDefaultRoute.kt`（新增纯逻辑） | `shouldDefaultToQuark(item, hasExplicitPref, store, lookup, loggedIn)`：判定是否把「夸克网盘」设为该作品默认线路；仅依赖已有记录与快路径命中，可 JVM 单测 | 见 §4.8 |
| `QuarkNameNormalizer.kt`（新增纯逻辑） | `standardName(item, hit)`、`sanitize(name, keepExt)`：生成标准片名并过滤非法字符/长度/扩展名，供转存后自动整理与「我的夸克」手动重命名共用，可 JVM 单测 | 见 §4.10 |

**单一保存入口**：详情页夸克 tab 与搜索页「网盘分享」模式必须共用同一个 `saveToPandaTV(item, share)`，统一落「PandaTV转存/分类」，并复用 `QuarkShareFallback` 自动顺延；避免再次出现旧分支「分享搜索页存根目录、失败不顺延」的割裂。已存在的旧「Padas转存」目录继续通过 `QuarkTransferStore` 的 topFid 与 `pickRootDir` 兼容读取，用户无需手动迁移。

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

## 4. 统一播放与 UI（单一链路闭环）

### 4.1 `PlayerScreen` 保持 master 原版

构造仅 5 个参数（`ctx, nav, initialItem, initialEpisode, restored`）；`saveRoute()` 原样只存 `id / episode / episodeKey / play / position`。`DanmuView.load(item, episode)` 不需要 `meta` 参数——因为 `item` 一定是真实条目，`workId/title/year` 直接可用。

### 4.2 三个入口如何全部收敛

**A. 详情页**（master `DetailScreen.kt` 增一行，不引入旧分支的站点懒探测）
- 线路行固定两项：`自动选源`（master 原行为）、`夸克网盘`；**有有效已转存记录时默认选中后者**（见 §4.8），并可一键切回「自动选源」。
- 默认进入夸克 tab 时：优先读 `QuarkTransferStore` 恢复「我的网盘 · 匹配 N 个视频 / 已转存 · 直读播放，不用再转存」；无记录则只读搜公开分享，展示「转存并播放」卡片（主按钮）。
- 点已转存视频或转存成功 → `nav.openPlayer(item.id, episode)`，并预置本片首选源 `tvbox:quark`；之后线路面板、弹幕、选集、历史全走统一路径。

**B. 搜索 / 自动选源**（`SearchScreen` 增「影视 / 网盘分享」模式切换，见 §4.9；首页顶栏仅保留「搜索」按钮，不设「网盘搜片」独立按钮）
- `manualOnly` 保证不搜夸克、不转存、不参与自动选源。用户在线路面板手动选「夸克网盘」**或本片存在有效已转存记录**时，均写入同一个 `preferred[item.id]` 按作品记住；已转存的片子从任意入口打开都默认夸克直读（§4.8）。
- 「影视」模式完全保持 master 原行为（本地标题索引 → `MediaItem` 海报网格），与网盘分享结果**不混排**。

**C. 我的夸克 / 网盘分享**（新功能，S2 落地，与播放器解耦）
- **入口路径（2026-12-24 定稿）**：首页顶栏右侧为 `搜索 / 我的夸克 / 设置` 三颗按钮（替换原 `网盘搜片 / 搜索 / 设置`）：「搜索」→ `SearchScreen`，页内切「网盘分享」模式（§4.9，不再有独立 `ShareSearchScreen` 路由，也不再有首页「网盘搜片」按钮）；「我的夸克」→ `MyQuarkScreen`，作为首页一级入口直达多级目录树（S4）。搜索页「网盘分享」模式不再嵌套「我的夸克 ›」下钻，右上角只保留「● 夸克已登录 / ○ 夸克未登录 · 点此扫码」登录态徽章（未登录点去云盘页扫码）；详情页「夸克网盘」tab 只负责本片已转存直读 / 公开分享转存，不直接跳「我的夸克」。
- 「我的夸克」左栏采用多级可展开目录树 + 右栏内容区，懒加载与按键语义见 **§4.7**；这两个页面只做**文件浏览与转存管理**，不构造 `Playback`。
- 点视频：先按文件名/目录名匹配豆瓣条目 → 命中则 `nav.openPlayer(item.id, ...)` + 首选 `tvbox:quark`（走 `QuarkOwnLookup`）；
- 匹配不到 → 注册**本地条目** `MediaItem(id = "ql:<fid-hash>", title = 文件名, type = MOVIE/TV...)` 到 `MetadataStore`（带 `quarkFid` 映射），再 `nav.openPlayer(item.id)`：
  - 线路面板的夸克手动项直接用该 fid 取链（无需猜测标题）；
  - 首页「继续观看」与历史页通过 `MetadataStore` 正常解析 `ql:` 条目；
  - 弹幕因无豆瓣 `workId` 自然跳过，不报错；
  - **所有播放路径均收敛到统一入口**。

### 4.3 线路面板、版本与清晰度

- 沿用 master `sources()` 首行「自动选择」；登录夸克后追加手动项「夸克网盘」，选中后列出同一目录内的其它版本文件（如 `4K` / `1080p`）。
- 切换版本 = 用新 fid 重走 `playerContent → resolvePlay`，更新 `lineKey`、当前播放项；不假设固定清晰度档位（实际档位由夸克对该文件返回决定，可能只有 4K/720P 两档）。
- 失败时保持旧画面 + 短暂 OSD，显示插件返回的可读原因。

### 4.4 选集分组（通用能力，非网盘专属）

在 `Episode` / `Line` 上增加可选 `episodePlan = List<EpisodeSlot(number, label, main)>`，驱动「正片 / 加更·先导」Tab、集标签展示与「下一集同组」。插件 `vod_play_url` 保留原文件名标签作为输入；任何源都可提供 `episodePlan`，选集结构由统一数据模型驱动，不再需要旧分支专属选集字段。

### 4.5 历史与续播

统一按 `item.id + episode` 记录，`ql:` 与 `db-` 条目均由 `MetadataStore` 解析；进度、集数、下一集、连播全部复用 master 实现。

### 4.6 详情页「我的网盘」排序与公开分享失败自动顺延（2026-12-24 新增）

**列表排序（沿用旧分支已验证规则，仅作明确约定）**

| 区域 | 排序规则 |
|---|---|
| 我的网盘（已转存/直读） | 优先 `QuarkTransferStore.topFid` 恢复，其次按剧名匹配目录；能识别集号按 `(原集号, 版本时序, 文件名)` 排序，同集同版本留体积最大并重排 1..N；识别不出按文件名升序。版本时序：彩蛋/超前 < 上 < 中 < 下 < 完整版 < 加更 < 还有加更 |
| 公开分享卡片 | `WpzSouSearch` 只取 `page=1`；过滤 `linkStatus` 可用项 → 按画质分降序 → 同分按 `updatedAt` 降序 → 按标题去重 → 再过滤标题/状态含失效、违规、删除、dead、invalid → 最多 6 条。画质分：4K +100、1080P +30、60FPS +20、HDR/10BIT +15、臻彩 +10、中字 +5、纯享/预告/花絮 -20。界面按此顺序渲染，首条即画质最高且最新 |

**自动顺延状态机**

```
用户点第 k 条「▶ 转存并播放」
        │
        ▼
  for i in k..min(k+MAX_ATTEMPTS, hits.size)-1:      // hits ≤ 6，每条仅试一次
    status = "正在转存第 i+1/N 条：<标题> → PandaTV转存/<分类>"
    outcome = saveToPandaTV(item, hits[i])           // resolveLink → saveShare → 定位视频 → resolvePlay
    ├─ 成功 → 写 QuarkTransferStore → 恢复「我的网盘」区 → nav.openPlayer(item.id, episode) → 结束
    └─ 失败 → QuarkShareFallback.classify(outcome.msg)
         ├─ 单条资源级（转链失败 / 分享失效 / 演示链接 / saveShare ok=false /
         │   转存后无首个可播视频 / 取链失败）→ 标记该条「已跳过 · 原因」，i++ 继续
         └─ 全局级（未登录 / 凭证过期 / 网络异常 / 超时）→ 立即中止，提示扫码或检查网络
  全部失败 → "N 条分享均不可用，可点「搜更多资源」重试" + 最后一条可读原因
```

**关键约束**
- **成功即停**：一旦 `saveShare` 成功，不再顺延下一条；即使随后起播失败，也只提示「已转存成功；起播失败，可在上方『我的网盘』选集播放」，避免重复占用用户网盘空间。
- **不越过全局失败**：登录/网络错误顺延只会把 6 条依次点一遍且无意义，必须立即中止并给明确引导（「请先到云盘页扫码登录夸克网盘」）。
- **UI 状态**：当前项「转存中…」、后续项「等待中」、已跳过项「已跳过 · <简短原因>」且不可点、已转存项「▶ 播放第 1 集」；状态文案用 `quarkStatus` 统一呈现「第 i+1/N 条失败，自动尝试下一条…」。
- **可取消**：`destroyed` 或离开夸克 tab 时取消协程，不继续后台转存；`quarkSavingId` 保持互斥，顺延链路内不重复起并发任务。
- **手动入口**：「搜更多资源」用相同关键词重新搜 `page=1` 覆盖卡片列表并重置跳过状态；用户也可手动点任意未跳过卡片，从该条开始顺延。
- **与铁律一致**：顺延只发生在**转存前的公开分享选择阶段**；所有播放仍从 `nav.openPlayer(item.id, episode)` 进入统一 `PlayerScreen`，fid 只作插件与线路面板参数，播放链路唯一、不造假 `db-` 条目。

### 4.7 「我的夸克」多级可展开目录树（2026-12-24 新增）

**布局**：1920×1080 下左栏目录树 380px + 右栏内容区 1380px；树展示 4 级缩进示例（`我的网盘 › PandaTV转存 › 电影 › 满江红.2023`），实际层级不限。

**节点模型与展开规则**
- 节点 `QuarkDirNode(fid, name, level, expanded, selected, loading, hasVideo, videoCount)`；根节点 `("0", "我的夸克")`，另有「最近观看」「全部文件」「已转存记录」三个虚拟快捷入口（`›` 标记，无子目录）；「最近观看」按最近播放时间倒序展示网盘视频（带进度角标），「已转存记录」升级为可回溯转存历史（转存时间、来源片名、状态、单条删除与失效重转），见 §4.11.2。
- 默认展开到当前选中路径（如 `我的网盘 › PandaTV转存 › 电影`），其余折叠；`−` 表示已展开、`+` 表示可展开、`›` 表示快捷入口；选中项用琥珀色描边高亮，行尾显示视频数。
- **懒加载**：仅在展开时 `listFiles(fid)`，结果进 `dirCache[fid]`；折叠不丢缓存，转存成功/删除后清对应父节点缓存并刷新。空目录与非视频文件由 `QuarkVideoFilter` 隐藏，判定目录是否含视频的探测深度上限 4 层（到上限保守保留，不限制继续展开）。

**TV 焦点与按键语义**

| 按键 | 行为 |
|---|---|
| 上 / 下 | 在**当前可见节点序列**（父 + 已展开的子节点）中移动焦点 |
| 右 | 可展开且未展开 → 展开并聚焦首个子节点；已展开 → 进入首个子节点；快捷入口 → 等同 OK |
| 左 | 已展开 → 折叠；否则焦点回到父节点 |
| OK | 目录 → 选中并刷新右侧内容区；视频 → 走统一 `openPlayer` |
| 返回键 | 先收起最深层展开节点 / 退回上一级目录，到根后再退出页面 |

- 右侧顶部面包屑 `我的网盘 / PandaTV转存 / 电影` **每一段可点跳转**，同步树展开状态与焦点，替代旧分支「面包屑只读 + 返回键整页退一级」。
- 右侧内容区**默认 6 列 2:3 竖版海报墙**，与影视模式及 S7 网盘分享共用 `Theme.MediaCardView` 的卡片比例、圆角与焦点环；复用 `QuarkPosterResolver` 从文件名清洗片名+年份 → 查 master `TitleSearchIndex` / `douban.titleHints()` 取真实海报，高置信命中显示竖版海报，未命中用 `MediaCardView` 自带渐变底 + 片名文字兜底（不留空白、不拉伸剧照）；海报下方为清洗后片名 + 体积/画质/匹配状态元信息。路径行右侧提供「海报 / 列表」切换（默认海报；列表视图保留原始文件名、体积、匹配状态与重命名入口），视图选择随页面记忆。
- 排序沿用现有规则（目录在前、文件在后，各自按名称升序），匹配规则不变（命中豆瓣 `db-`，未命中注册 `ql:<fid-hash>` 本地条目）；上/下/左/右切卡，`OK` 统一走 `nav.openPlayer` 直接播放，菜单键打开操作菜单（视图切换 / 重命名 / 删除 / 查看详情）；播放链路唯一。

**实现落点**：新增纯逻辑 `QuarkDirTree.kt`（`visibleNodes / toggle / pathTo / focusMove`，可 JVM 单测）；`MyQuarkScreen.kt` 只做树渲染、`listFiles` 懒加载与右侧内容区联动。

### 4.8 「已转存默认夸克」（2026-12-24 新增）

**结论**：可以，且不需要放宽 `manualOnly`、也不需要额外播放通道。语义是**「用户偏好记忆」而非「自动选源选了夸克」**——用户此前转存过本片，等价于已表态偏好夸克直读，于是沿用 master 的 `preferred[item.id]` 机制把本片默认线路设为 `tvbox:quark`。

**触发条件（三条同时满足）**

1. `QuarkTransferStore` 中存在该 `item.id` 的有效记录（`topFid` 非空）；
2. `QuarkOwnLookup.find` 命中并能定位到至少一个可播视频（快路径可用，非失效目录）；
3. 夸克已登录且凭证有效（`syncCloud` 成功）。

**生效范围**

| 位置 | 默认行为 | 用户可覆盖 |
|---|---|---|
| 详情页线路行 | 「夸克网盘」默认选中高亮，默认进入夸克 tab，状态文案「已转存 · 默认夸克直读播放」；主按钮为「直读播放」 | 一键切「自动选源」回 master 原行为 |
| 播放页 / 任意入口起播 | `PlaybackService.preferredLineFor(item)` 返回 `"tvbox:quark"` → 快路径 `own:` vod → `detail` → `play`；线路面板首行显示「夸克网盘 ✓」 | 面板手动切其它源并成功起播后，master `confirmPlayback` 覆写 `preferred[item.id]`，此后以用户选择为准，不再抢回夸克 |
| 我的夸克 `ql:` 本地条目 | 本来就首选 `tvbox:quark`，统一纳入同一判据 | 同上 |

**关键约束（与铁律和既有决策一致）**

- **`manualOnly` 不变**：`candidates()` 自动模式仍排除夸克；默认夸克走 `from="tvbox:quark"` 放行 + `QuarkOwnLookup` 快路径，**不发起 `searchOwn`、不搜公开分享、不进 `contest`、不 `saveShare`**。无转存记录的片子绝不会被默认规则偷偷转存。
- **有效才默认**：记录失效、目录被删、未登录时，`shouldDefaultToQuark` 返回 false，静默回退自动选源；`QuarkTransferStore` 按既有约定移除失效记录，详情页 tab 显示「已转存记录失效，可重新转存」。
- **用户选择优先**：`preferred[item.id]` 一旦被用户手动切源成功覆写，默认判据不再介入；「自动选源」也是显式选择，切回后同样不再自动弹回夸克。
- **轻量告知**：首次因已转存而默认夸克时，详情页状态文案与播放页短暂 OSD 显示「已转存 · 默认夸克直读」，避免用户困惑为何不是自动选源；不弹模态框、不阻塞首帧。
- **统一播放链路**：默认夸克只改变首选线路的值，播放仍严格走 `nav.openPlayer(item.id, episode)` → master `PlayerScreen` → `PlaybackService` → 内置插件；弹幕、选集、历史、续播全部复用同一套状态机。

**实现落点**：新增纯逻辑 `QuarkDefaultRoute.kt`（`shouldDefaultToQuark(item, hasExplicitPref, store, lookup, loggedIn)`，可 JVM 单测）；`PlaybackService.preferredLineFor` 与 `DetailScreen` 的默认 tab / 线路行选中态共用该判据，页面进入时判一次并缓存，避免重复 IO。

### 4.9 搜索页模式切换与网盘搜片交互（2026-12-24 新增）

**结论**：「网盘搜片」不作为独立全屏页，而是并入 master `SearchScreen` 的一个模式；**共用输入词与 D-pad 键盘，结果不混排**。

| 模式 | 数据源 | 呈现 | 主动作 |
|---|---|---|---|
| `影视`（master 原版） | `TitleSearchIndex` → `MediaItem` | 海报网格 + 类型筛选 + 热词/发现 | 看详情 / 播放，参与自动选源 |
| `网盘分享`（S2 新增） | `ShareSearchSource.search(query)` → `MediaHit` | 与「影视」模式**完全一致的 6 列 2:3 海报墙**（复用 `Theme.MediaCardView`，前 30 条，按标题画质分降序 → 更新时间降序），不设「本次结果」统计栏、每卡不塞按钮；海报由标题清洗片名+年份后查 master 豆瓣索引取 `MediaItem.poster`，未命中用 `MediaCardView` 渐变底 + 片名文字兜底；海报下方为片名 + 体积·日期·视频数，**不设徽章行**（不展示「分享有效」，也不展示「4K/HD」徽章，口径见下文） | 双入口：`OK` 直接「转存并播放」一步到位，`菜单键` 只读「预览内容」先看清单再确认转存到 `PandaTV转存/分类`；上/下/左/右切卡，焦点模型与「影视」模式一致 |

**入口与模式切换**
- 首页顶栏按钮由 `网盘搜片 / 搜索 / 设置` 收口为 `搜索 / 我的夸克 / 设置`：**撤销首页「网盘搜片」按钮**（云盘页同名按钮一并撤掉），点「搜索」进 `SearchScreen`，在搜索框下切「网盘分享」；**不再保留独立 `ShareSearchScreen` 路由**。「我的夸克」升为首页顶栏一级入口，直达 `MyQuarkScreen`（S4），与「搜索」分工：搜索负责找片（影视 + 网盘分享两模式），我的夸克负责浏览自己已转存的文件。
- 搜索框下增模式切换行：`影视` / `网盘分享`；切换时保留当前关键词并立即以该词执行对应模式搜索，不丢输入、不丢搜索历史；路由 `saveRoute()` 记录 `mode`，返回重进保持该模式。
- 「网盘分享」模式右上角只保留登录状态徽章（「● 夸克已登录」/「○ 夸克未登录 · 点此扫码」，未登录点去云盘页扫码）；状态条右侧不再挂「我的夸克 ›」按钮，状态条只呈现当前结果信息。

**网盘分享模式交互（卡片双入口：直接转存并播放 / 先预览再转存）**
1. 输入片名 → 搜索（复用搜索页 D-pad 键盘与提交逻辑）→ 状态文案「正在搜索『…』…」；
2. 结果按标题画质分降序、同分更新时间降序，取前 30 条，以与「影视」模式**完全一致的 6 列 2:3 海报墙**展示（直接复用 master `Theme.MediaCardView` 的尺寸、圆角、焦点环与行高，不显示「本次结果 N 个」统计栏、**不设徽章/有效性行**、每卡不塞按钮）；每卡自上而下为 2:3 海报 → 片名 → 体积 · 日期 · 视频数；焦点自动落首卡，上/下/左/右切卡，焦点卡 2px 琥珀描边 + 1.05x 缩放 + 投影，OK 执行主动作、菜单键执行次动作，返回键回退；
   - **长标题规则**：海报卡下方展示清洗后的标准片名（非原始长串），`maxLines = 2` + 省略号，卡高由 `Theme.metrics` 固定，不因标题长短导致网格抖动；要看完整分享标题走菜单键「预览内容」进入 S8（信息栏可折行显示完整标题，文件行文件名 `maxLines = 1` + 省略号）；
3. **入口 A · 转存并播放（OK 一步到位）**：按 OK 触发 `saveToPandaTV(hit, item = null)`（与详情页公开分享**同一保存入口**，搜索页无豆瓣条目时 `item` 为 null）：`resolveLink → QuarkSaveLayout.resolveTargetForTitle → saveShare(PandaTV转存/分类) → 写 QuarkTransferStore → 清目录树父节点缓存`；单条资源级失败由 `QuarkShareFallback` 自动顺延下一条，登录/网络等全局失败立即中止；成功后注册/命中 `ql:` 本地条目、写入 `preferred[item.id] = "tvbox:quark"`，统一走 `nav.openPlayer(item.id, episode)` 起播；起播失败只提示「已转存成功，可在『我的夸克』选集播放」，不再顺延转存下一条，避免重复占空间；
4. **入口 B · 预览内容（菜单键只读先看，再决定）**：按菜单键进入只读预览（对应视觉稿 S8），调用 `inspectShare(shareId)` 列出分享内文件清单（文件名、画质、体积），并在信息栏右侧展示该片海报缩略图；**不调用 `saveShare`、不写 `QuarkTransferStore`、不占网盘空间**；上/下选文件，返回键回结果列表（焦点回到原海报卡）；预览阶段发现分享失效/违规即标记该卡「已跳过 · 原因」并按 `QuarkShareFallback` 顺延下一条，避免盲转存；预览页按「转存到 PandaTV转存/<分类>」才走同一 `saveToPandaTV` 转存，**不自动起播**，toast 引导「我的夸克」。

**海报来源与兜底口径（2026-12-24 修订）**
- **与影视模式统一**：`MediaHit` 无海报字段，但公开分享标题通常含片名与年份；新增纯逻辑 `QuarkPosterResolver.kt`，从标题清洗出候选片名+年份（去 `【4K HDR / 杜比视界 / 演员表】`、站点后缀、广告串），再查 master `TitleSearchIndex` / `douban.titleHints()` 取候选 `MediaItem.poster`，高置信命中才采用（避免张冠李戴）。结果按清洗后标题缓存，避免 30 条每卡重复 IO。
- **未命中兜底**：复用 `Theme.MediaCardView` 既有渐变底 + 片名文字（`fallbackTv`），不留白框、不另造视觉语言；S7 视觉稿第 5–6 张即为该兜底态示例。
- **只读展示边界**：海报反查**只用于展示**，不把 `MediaHit` 写入 `MediaItem` 索引、不进 `contest`、不参与自动选源、`manualOnly` 不变；S8 预览页信息栏复用同一海报结果。

**卡片不设「有效」与「4K」徽章的口径（2026-12-24 修订）**
- **不展示「● 分享有效」**：无效分享在列表阶段已剔除——`WpzSouSearch.search()` 仅保留 `linkStatus == "available"` 或空值项，`DetailSourceHub.availableShareHits()` 再按标题/状态关键词过滤「失效 / 违规 / 删除 / dead / invalid」；能进卡片的都是可用分享，逐卡再标「有效」纯属冗余且占一整行。少数在转链时才失效的分享由 `QuarkShareFallback` 单条资源级失败自动顺延兜底，无需在卡片上预告有效性。
- **不展示「4K / HD」徽章**：现有 `MediaHit.is4K = qualityScore(title) >= 100`，而 `qualityScore` 是纯标题关键词打分（`"4K" in title.uppercase()` 即 +100；1080P +30、60FPS +20、HDR/10BIT +15、臻彩 +10、中字 +5、纯享/预告/花絮 −20），**并非夸克实际分辨率或播放探测**，只是分享方自己在标题里写的字样，可能虚标。因此不把它渲染成画质承诺徽章，画质分保留**只用于排序**（4K 字样优先靠前）；标题本身通常已带 4K/HDR 等字样，识别信息不丢。真实清晰度以播放时夸克返回的 `resolution` 映射为准（`QuarkPlaybackMapper`，实测 `super`≈720p、`high`≈480p，不可用标签反推）。S8 文件行里的「4K · 8.4 GB」等规格同样来自文件名与体积，仅供参考，不作为画质承诺。
- 省下的徽章行空间让给海报与元信息；海报墙与「影视」模式共用 `Theme.metrics` 卡宽/行高与焦点规范，不另造尺寸。

**边界**
- 「影视」模式与自动选源完全不变；「网盘分享」结果不进 `MediaItem` 索引、不进 `contest`、不参与自动选源、`manualOnly` 不变；除用户按 OK 确认「转存并播放」或在预览页确认转存外绝不 `saveShare`。
- 两个模式共用输入、键盘、结果视图与焦点顺序，**数据源、状态文案与主动作各自独立**；模式切换不串数据、不串 `searchJob`。
- 播放链路唯一、不造假 `db-` 条目；从「我的夸克」点播仍按 §4.2 C 统一走 `nav.openPlayer`。

**实现落点**：`SearchScreen.kt` 增 `mode` 参数、模式切换行、`mode=SHARE` 的 6 列 2:3 海报墙（复用 `Theme.MediaCardView` + `QuarkPosterResolver`，OK 主动作 / 菜单键次动作）与只读预览弹层（复用 `ShareSearchScreen.kt` 的搜索逻辑与插件 `inspectShare`，迁出独立页）；`Navigator.openShareSearch()` 改为 `openSearch(mode = SHARE)`；`MainActivity` / `CloudDriveScreen` 撤销「网盘搜片」按钮，首页顶栏改为「搜索 / 我的夸克 / 设置」，「我的夸克」直达 `MyQuarkScreen`、「搜索」进 `SearchScreen` 后页内切「网盘分享」；`saveToPandaTV` 与 `QuarkShareFallback` 由详情页与搜索页共用，预览阶段复用 `QuarkShareFallback.classify` 提前剔除失效分享；「转存并播放」成功后与详情页一样以 `preferred[item.id] = "tvbox:quark"` 调 `nav.openPlayer`，与 §4.8 偏好记忆保持一致。

### 4.10 转存后规范化命名与「和谐」风险边界（2026-12-24 新增）

**为什么需要**：公开分享目录/文件名常被资源方改成拆字、谐音、广告串（如「H又欠印Lai龍岁…」），导致「我的夸克」里难以辨认；现有实现是靠 `QuarkTransferStore.topFid` 绕过乱名，而不是整理名称。

**技术上能改名**：夸克网页端提供 `POST https://drive-pc.quark.cn/1/clouddrive/file/rename?pr=ucpro&fr=pc&uc_param_str=`，body `{"fid": "...", "file_name": "..."}`，复用现有扫码 Cookie 即可调用（与 `QuarkShareKit.saveShare` 同一鉴权体系）。限制：非法字符 `\ / : * ? " < > |`、名称（含扩展名）≤255 字符、保留扩展名、不为空且不以点/空格结尾；命中风控或名称含违规词时返回失败。

**「改名后会被夸克和谐？」的准确口径**
1. **改名不会主动招来和谐**：拆字/谐音是资源方为了躲避**公开分享链接的标题审核**；转存到自己的私有网盘后不再走公开分享审核，把名字整理成正常片名不会重新触发该链路。
2. **改名也救不了已被盯上的文件**：平台清理主要依据**文件哈希 / 数字指纹**与源头分享链，转存多为秒传引用；若文件哈希进黑名单或源头被清，改成任何名字都会失效。因此「改名防和谐」不成立，UI 与文档**不承诺改名保命**，也不建议为了避审而改名。
3. **改名本身的风险**：仅在于新名称含违规词导致 rename 失败、或平台依用户协议对违规内容不通知处理；文件失效仍按既有 `QuarkShareFallback` 顺延 / 失效转存记录清理处理，与是否改名无关。

**交互设计（best-effort，不改变 fid 主键）**
| 项 | 规则 |
|---|---|
| 自动生成新名 | 转存成功后按优先级取：豆瓣 `item.title` (+ `year`) → `MediaHit` 标题清洗（去网址/站点后缀/广告词、折叠空白）→ 保留原名；仅作用于**顶层转存目录**，以及转存结果为单视频时的文件名（保留扩展名），**不递归批量改内部文件**，避免请求风暴与风控 |
| 名称清洗 | `QuarkNameNormalizer.sanitize(name, keepExt)`：过滤非法字符、去首尾空格与点、≤255 字符截断且保留扩展名；生成纯 JVM 单测 |
| 写入与回滚 | 复用 `QuarkShareKit` 的串行 `saveMutex` 限流；成功仅更新 `QuarkTransferStore.savedName` 并记录 `originalName`（可回滚），清目录树父节点缓存；`topFid` 不变，`QuarkOwnLookup` 快路径与播放链路完全不受影响 |
| 失败语义 | 改名失败**不阻断**转存与播放，保留原名并在状态条给轻提示「已转存，名称整理失败，可在『我的夸克』手动重命名」；用户未登录/网络异常时跳过改名 |
| 手动入口 | 「我的夸克」目录树节点与文件行支持菜单键 →「重命名」，输入走同一 `sanitize`，改完清缓存并刷新当前目录；不提供批量改名 |
| 文案口径 | 只写「整理名称，便于识别」，不写「防和谐 / 防失效」 |

**实现落点**：宿主侧 `QuarkShareKit.renameFile(fid, newName)` + 纯逻辑 `QuarkNameNormalizer.kt`；`saveToPandaTV` 在 `saveShare` 成功后 best-effort 调用；`QuarkTransferStore.Record` 增 `originalName` 字段（向后兼容，缺省为空）；`MyQuarkScreen` 增单条重命名菜单。

### 4.11 功能与交互补充（2026-12-24 调研并入）

> 对应视觉稿 S9「补充交互与异常态」与 S10「我的夸克 · 最近观看 / 转存历史与容量」；以下均为用户可感知的功能/界面层补充，不扩大播放主链路，§4.1 `PlayerScreen` 保持 master 原版不变。

#### 4.11.1 分享链接 / 提取码直达 + 手机扫码输入（S2）

| 项 | 设计 |
|---|---|
| 入口 | 「网盘分享」模式模式切换行右侧新增「链接直达」与「扫码输入」两颗轻量图标入口；焦点顺序在关键词输入之后、结果卡之前，不挤占海报卡主路径 |
| 链接直达 | 按 OK 弹出输入框，支持遥控器粘贴或扫码输入 `https://pan.quark.cn/s/xxxxxx` 与提取码；纯逻辑 `QuarkShareLinkParser` 解析 shareId（去参数、去短链前后空白、校验格式）→ **直接复用 S8 只读预览** `inspectShare(shareId)` → 确认后走同一 `saveToPandaTV` 转存到 `PandaTV转存/<分类>`；未确认前不 `saveShare`、不写 `QuarkTransferStore` |
| 扫码输入 | 弹出一次性二维码：手机扫码输入片名或粘贴分享链接，提交后回电视执行搜索或直达预览；使用**一次性口令、二维码关闭即失效**，不常驻局域网 HTTP 服务、不暴露夸克凭证；未登录夸克时仍可用于输入片名，但链接直达需先扫码登录 |
| 错误引导 | 非法链接、提取码错误、分享失效/违规统一按 §4.11.4 三段式呈现，不进海报墙、不污染搜索结果 |

#### 4.11.2 「我的夸克」最近观看、转存历史与容量上限（S2）

- **左树顶部新增「最近观看」快捷入口**（与「全部文件」「已转存记录」并列，同属虚拟快捷入口 `›`）：右栏按最近播放时间倒序展示已播放过的网盘视频，海报卡带进度百分比角标，与首页「继续观看」口径一致；只展示视频、页头「共 N 个视频 · 仅展示视频」。
- **「已转存记录」升级为可回溯的转存历史**：列表视图展示原始文件名 / 当前名称、转存时间、来源片名、当前状态（正常 / 失效可重转）、体积；失效项给「重新转存」动作，单条给「删除」动作；与 §4.10 手动重命名共用菜单。
- **转存容量上限与确认后 FIFO 清理**：默认上限 50 条可配；达到上限时给明确提示「已转存 N 条，删除最早记录后可继续」，按 `QuarkTransferStore` 转存时间排序供用户选择清理；**删除前二次确认，且只删 `QuarkTransferStore` 记录在案的顶层目录**并同步清 `dirCache` 与 `QuarkTransferStore` 记录，绝不递归删除用户自建目录。

#### 4.11.3 结果轻量排序与同片多版本（S2 / S3）

- **排序悬浮层（S2）**：「网盘分享」状态条右侧挂「排序」入口，OK 弹出贴近顶部的悬浮层，**下方海报墙留原位不位移**；维度仅「综合 / 最新 / 体积」三项，当前项显性可见；「综合」= 标题画质分降序 → 更新时间降序（默认，与现行排序一致），不叫「画质排序」（与 §4.9 不展示 4K 徽章口径一致）；`Escape` 或 OK 选中即收起。
- **同片多版本（S3，默认关闭）**：同片公开分享常有多条不同后缀，提供可选「同片折叠」开关；开启后按清洗片名 + 年份折叠为「满江红 (2023) · 6 个分享版本」，OK 仍转存并播放最高分版本、菜单键展开版本列表；**默认关闭**，不改变已拍板的「OK 主动作 / 菜单键次动作」焦点模型。

#### 4.11.4 空态自带动作与错误文案三段式（S2）

- **空态三段式**（S4 空目录 / S7 无结果 / S8 空分享）：统一「为什么空 + 限制是什么 + 下一步做什么」+ 可聚焦动作按钮，不出现死文案——
  - S4 空目录：「该目录仅展示视频文件（目录探测深度上限 4 层），可刷新重试或返回上级」＋「刷新」；
  - S7 无结果：「没有找到匹配的公开分享，可换个关键词或粘贴分享链接」＋「链接直达」；
  - S8 空分享：「分享内没有可播放的视频文件」＋「返回重选」。
- **错误文案三段式**（沿用 `QuarkShareFallback.classify`）：「哪一环错了 + 缺什么 + 去哪补」，网络错带 HTTP 状态码，未登录直接给「去云盘页扫码」动作；失败卡片标「已跳过 · 原因」后按 §4.6 自动顺延。

#### 4.11.5 焦点、返回与续播告知（S2）

- **焦点三件套**：`2px 焦点环 + 1.06x 放大 + 投影`，「选中态」与「焦点态」分离；禁用/不可播项 `focusable = false`；弹窗默认焦点**不落「重置 / 删除」**，落在安全项或关闭按钮。
- **两级返回**：长列表先回到列表顶部、再按返回退出；S8 预览返回后焦点回到原海报卡；从播放页返回时焦点回到刚才那张卡（S4 / S7 / 首页一致）。
- **续播显性提示**：起播时短暂 toast「已定位到上次观看位置 00:xx」，首页「继续观看」海报卡带进度百分比角标；进度、集数、下一集、连播全部复用 master 实现，不改播放器内核。

#### 4.11.6 批量选择与真实清晰度档位（S3）

- **批量选择三件套**：「我的夸克」目录内容区 / 已转存记录按菜单键进入多选，顶部「已选 N 项」+「全选 / 取消全选」，底部动作条仅「删除」「移动」；与 §4.10「不提供批量改名」不冲突；删除沿用 §4.11.2 的安全边界（二次确认、只删记录在案的顶层目录）。
- **真实清晰度档位展示**：在现有线路/版本面板文案中显示夸克返回的 `resolution` 映射档位（`QuarkPlaybackMapper`，实测 `super`≈720p、`high`≈480p），与标题 4K 字样（仅排序、非画质承诺）明确分离；不新增播放器控件。

#### 4.11.7 明确不引入

- 改 `PlayerScreen` 控件 / 双内核 / 长按倍速 / 片头片尾跳过（§4.1 保持 master 原版）；
- 多网盘品牌中心（本轮只做夸克，保留 `CloudProviderBackend` 扩展点，完整接入宜独立二期）；
- 追更「有更新」提醒（夸克秒传引用不会随上游分享自动长出新集，实际触发率存疑）；
- 多账号池 / 指纹伪装 / UA 轮换（平台风控与协议风险，列为红线）；
- 全局「网盘原画优先」偏好（与 `manualOnly` 语义冲突，已有 §4.8「已转存默认夸克」按作品记忆即可）。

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
| **S1 转存与快路径** | `QuarkSaveLayout`（`ROOT_DIR = "PandaTV转存"` + 旧 Padas 只读兼容）/ `QuarkTransferStore` / `QuarkOwnLookup`；`searchCustomRouteCandidates` 快路径 + 二次匹配回退；统一 `saveToPandaTV` | 播放页手选夸克 ≤10s 起播；详情转存落 `PandaTV转存/电影` 且重进恢复「已转存」 |
| **S2 UI 入口收敛** | 详情页两 tab（无站点探测）；公开分享排序 + `QuarkShareFallback` 自动顺延；搜索页「影视 / 网盘分享」模式切换（首页「搜索」进入后页内切「网盘分享」，首页顶栏「我的夸克」直达目录树）+ 与影视模式一致的 6 列 2:3 海报墙（`QuarkPosterResolver` + `Theme.MediaCardView`，OK 转存播放 / 菜单键只读预览）+ 只读预览弹层；「我的夸克」多级可展开目录树（`QuarkDirTree`）+ 右栏 6 列 2:3 海报墙（复用 `QuarkPosterResolver` + `Theme.MediaCardView`，海报/列表切换）；已转存默认夸克（`QuarkDefaultRoute` + `preferredLineFor`）；「我的夸克」以 `ql:` 本地条目入统一 `openPlayer`、多级树单条重命名；转存后 best-effort 规范化顶层名称（`QuarkNameNormalizer` + `QuarkShareKit.renameFile`）；`MetadataStore` 扩展；§4.11.1–4.11.5 补充（链接直达/扫码输入、最近观看、转存历史与容量上限、排序悬浮层、空态与错误三段式、焦点与返回规范、续播告知） | 各入口都能起播；第 1 条失效自动顺延至可用项、登录/网络错立即中止；两种搜索模式结果不混排、切换保词；网盘分享为 6 列 2:3 海报墙（命中豆瓣显示海报、未命中渐变底+片名兜底），OK 可直接「转存并播放」并起播，菜单键可「预览内容」只读先看（无 `saveShare` / 无转存记录）再确认转存，返回后焦点回到原海报卡；目录树≥4 级展开/折叠、面包屑可点跳转；「我的夸克」右栏默认 6 列 2:3 海报墙（命中豆瓣显示真实竖版海报、未命中渐变底+片名兜底，无剧照拉伸），可切「列表」视图，OK 直接播放、菜单键操作；有已转存时详情页与播放页默认夸克、手动切源后不抢回；历史/继续观看/弹幕/选集/下一集正常；链接直达与扫码输入均走 S8 只读预览且未确认前无 `saveShare`；最近观看与转存历史可查、超容量先提示且删除只清记录在案目录；空态与错误给三段式与可聚焦动作；排序悬浮层不推走海报墙；全仓无旧分支播放桥接代码与专属字段 |
| **S3 通用能力** | `episodePlan` 分组、同目录版本切换、真实清晰度档位展示、OSD 与失败态打磨；§4.11.3 同片多版本折叠（默认关闭）+ §4.11.6 批量选择与真实清晰度档位 | 同片折叠开关默认关闭、OK 主动作不变；多选只提供删除/移动且二次确认；线路面板显示夸克 `resolution` 映射档位；真机矩阵全过（§8）；`assembleDebug` + `testDebugUnitTest` 通过 |

---

## 7. 文件清单与旧分支移植对照

**从 `feature/quark-as-source` 直接搬（纯逻辑，基本不改）**
`tv/quark-spider/…/QuarkClient.kt`、`QuarkOwnLookup.kt`、`QuarkSaveLayout.kt`（`ROOT_DIR` 改 `PandaTV转存`）、`QuarkTransferStore.kt`、`QuarkEpisodeParser.kt`、`QuarkPlayPrepare.kt`、`QuarkPlaybackMapper.kt`、`QuarkSavedLocator.kt`、`QuarkVideoFilter.kt`、`PanSouSearch.kt`、对应单测、`resources/community/` 体检工具与清单。

**新增**
`QuarkShareFallback.kt` + 单测（公开分享失败分类与顺延决策，见 §4.6）；`QuarkDirTree.kt` + 单测（多级目录树节点状态、可见序列、展开/折叠与焦点移动，见 §4.7）；`QuarkDefaultRoute.kt` + 单测（已转存默认夸克判定，见 §4.8）；`QuarkNameNormalizer.kt` + 单测（标准片名生成与非法字符/长度清洗，见 §4.10）；`QuarkPosterResolver.kt` + 单测（分享标题与网盘文件名清洗片名+年份、豆瓣索引高置信海报匹配与缓存，§4.7 与 §4.9 共用）；`QuarkShareLinkParser.kt` + 单测（分享链接/提取码解析与 shareId 校验，§4.11.1）；`QuarkTransferGuard.kt` + 单测（转存条数上限与 FIFO 清理候选决策，§4.11.2）。

**在 master 上小改**
`SpiderJarTrust.kt`（asset 批准）、`TvBoxSpiderRuntime.kt`（超时按源）、`TvBoxModels.kt`（`manualOnly`）、`TvBoxManager.kt`（内置源注册）、`PlaybackService.kt`（manualOnly 放行 + 快路径 + 二次匹配回退 + `preferredLineFor` 默认夸克）、`DetailScreen.kt`（两 tab + 夸克资源区 + 自动顺延状态渲染 + 已转存默认选中）、`SearchScreen.kt`（`影视 / 网盘分享` 模式切换 + 网盘分享结果视图 + `saveToPandaTV` 顺延 + 链接直达 / 扫码输入 / 排序悬浮层 / 空态动作）、`MainActivity.kt` / `CloudDriveScreen.kt`（撤销「网盘搜片」按钮，首页顶栏改为「搜索 / 我的夸克 / 设置」，「搜索」进 `SearchScreen` 后页内切「网盘分享」，「我的夸克」直达 `MyQuarkScreen`）、`MyQuarkScreen.kt`（左栏多级树 + 面包屑可点跳转 + 最近观看 / 转存历史 / 容量提示与清理 / 单条重命名与批量选择）、`QuarkShareKit.kt`（`renameFile` 串行改名）、`MetadataStore.kt`（本地条目）、`MERGE-UPSTREAM.md`（改动点清单）。

**彻底丢弃（不要移植）**
`PlayerScreen` 上所有绕开 `PlaybackService` 的分支及其专属字段、`surrogateItem` / `db-` 替身生成、`DanmuView.load(meta)` 补丁、`Screen.kt` / `MainActivity.kt` 的 11 参 `openPlayer` 重载、`DetailSourceHub` 中的 `probeSites / SiteLine / episodesOf`、旧分支专属的版本面板处理、`ShareSearchScreen.kt` 独立页与「分享搜索页存根目录」逻辑、旧版播放桥接方案文档。

---

## 8. 真机验收清单（每条给可观测信号）

| # | 场景 | 通过信号 |
|---|---|---|
| 1 | 详情页「自动选源」 | 日志无 `quark` 搜索/转存；选集与播放正常；无站点探测文案 |
| 2 | 详情页「夸克网盘」恢复已转存并点播 | 显示「已转存 · 直读播放」；`[quark] saved-vod fast-path` → `detail(quark, own:...)` → `play` m3u8；画面起播 |
| 3 | 播放页线路面板手选「夸克网盘」（从其它源切入） | 约 9s 内切换成功；面板「夸克网盘 ✓」；若目录名带前缀也不静默失败 |
| 4 | 同目录其它版本文件 / 清晰度 | 面板列出版本项；选中后重新取链、画面与时长变化 |
| 5 | 弹幕 | 顶部有「弹幕」按钮；`[danmu] request done comments>0`；画面可见弹幕 |
| 6 | 选集 / 下一集 / 分组 Tab | 集标签正确；下一集取新直链；加更与正片分组切换正常 |
| 7 | 历史 / 继续观看 / 续播 | 历史页显示该片（含 `ql:` 本地条目）；重进同一集进度命中 |
| 8 | 我的夸克点播 | 匹配到豆瓣走 `db-` 条目，未匹配走 `ql:` 条目；播放链路唯一、无崩 |
| 9 | 未登录夸克 | 不卡自动选源；面板不显示/置灰夸克；手动选给扫码提示 |
| 10 | 第三方插件不授权 | 夸克直读不受影响；第三方线路报「请在线路页确认 TVBox 插件」属预期 |
| 11 | 详情页公开分享第 1 条转存失败 | 卡片显示「已跳过」，自动尝试第 2 条；成功即停并落 `PandaTV转存/分类`、`nav.openPlayer` 起播；未登录/断网则立即中止不连点 |
| 12 | 目录名正名与旧目录兼容 | 新转存落「PandaTV转存/分类」；网盘已有「Padas转存」时旧记录仍能恢复直读，不新建 Padas 目录 |
| 13 | 我的夸克多级目录树 | 左栏 ≥4 级展开/折叠（+ / −），仅展开时列目录；左/右键收放、上/下遍历可见节点、OK 进入或播放；面包屑任一段可点跳转且树焦点同步 |
| 14 | 已转存默认夸克与覆写 | 有有效转存记录的片子：详情页默认选中「夸克网盘」并显示「已转存 · 默认夸克直读播放」，从搜索/历史/继续观看进入也默认夸克起播且日志无 `searchOwn` / `saveShare`；手动切到其它源并播放成功后，重进保持用户所选源，不抢回夸克；删掉网盘文件或未登录时回退自动选源 |
| 15 | 搜索页「影视 / 网盘分享」模式切换与双入口 | 首页顶栏为「搜索 / 我的夸克 / 设置」（无「网盘搜片」独立按钮，无搜索页内「我的夸克 ›」下钻）；首页「搜索」进入后页内切「网盘分享」，「我的夸克」直达目录树；两模式切换保留关键词、结果不混排、返回重进保持模式；网盘分享与影视模式同为 6 列 2:3 海报墙（复用 `Theme.MediaCardView`，命中豆瓣显示海报、未命中渐变底+片名兜底；无「本次结果」统计栏、无「有效」/「4K」徽章行，按标题画质分排序），上/下/左/右切卡；OK 主动作一次转存落 `PandaTV转存/分类` 并统一 `openPlayer` 起播、首条失效自动顺延；菜单键次入口只读预览分享内文件清单（含海报缩略图，返回后焦点回原卡）（同样不显示有效性/画质徽章），日志无 `saveShare` / 无 `quark-transfers.json` 写入，失效分享在预览阶段即标「已跳过」并顺延，确认后转存不自动起播且 toast 引导「我的夸克」；「影视」模式无夸克日志 |
| 16 | 转存后规范化命名与手动重命名 | 转存拆字目录后，日志有 `POST /1/clouddrive/file/rename`，网盘顶层目录变为标准片名，`quark-transfers.json` 的 `topFid` 不变、`savedName` 更新、记录 `originalName`；重进详情页与「我的夸克」仍按 fid 直读/选集正常；人为模拟 rename 失败时仍正常起播并提示可手动重命名；「我的夸克」菜单键重命名后当前目录刷新且播放不受影响；文案不出现「防和谐 / 防失效」承诺 |
| 17 | 「我的夸克」海报墙与视图切换 | 右栏默认 6 列 2:3 竖版海报墙（与影视模式/S7 同款卡片与焦点环）；命中豆瓣显示真实竖版海报、未命中渐变底+片名文字兜底，无剧照拉伸与空白占位；路径行右侧「海报 / 列表」可切，列表视图保留原始文件名与匹配状态；OK 直接 `nav.openPlayer` 起播、菜单键出操作菜单；页头「共 N 个视频 · 仅展示视频」与实际视频数一致 |
| 18 | 分享链接 / 提取码直达与扫码输入 | 粘贴 `pan.quark.cn/s/...` 或扫码提交后进入 S8 只读预览，日志无 `saveShare` / 无 `quark-transfers.json` 写入；确认后才转存到 `PandaTV转存/分类`；非法链接与失效分享给三段式提示；二维码关闭后再次访问失效 |
| 19 | 最近观看、转存历史与容量上限 | 左树「最近观看」按播放时间倒序、带进度角标；「已转存记录」显示转存时间/来源片名/状态，失效项可重转；达到默认 50 条上限时先提示并引导清理，确认删除后只移除 `QuarkTransferStore` 记录在案的顶层目录，用户自建目录不受影响 |
| 20 | 空态、错误三段式与排序悬浮层 | S4 空目录 / S7 无结果 / S8 空分享均给「原因 + 限制 + 下一步」与可聚焦动作；失败卡显示「已跳过 · 原因」并顺延；点「排序」出悬浮层切换「综合 / 最新 / 体积」，海报墙不位移、返回后焦点保持 |
| 21 | 焦点、返回与续播告知 | 焦点环 + 放大 + 投影生效，禁用项不可聚焦；弹窗默认焦点不落删除/重置；两级返回与播放页返回焦点回原卡；起播 toast「已定位到上次观看位置 00:xx」，首页「继续观看」带进度百分比角标 |

---

## 9. 维护约定

- 只本地提交，不 push / PR / 发布；每阶段一个提交，附真机证据（日志 + 截图归档）。
- `MERGE-UPSTREAM.md` 记录对 master 的最小改动点，方便后续同步上游。
- 每次验收后同步资料库报告页；严格区分「截图证据 / 日志证据 / API 链路验证 / GUI 端到端」。
