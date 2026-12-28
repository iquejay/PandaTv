# PandaTV 夸克网盘接入 · 最终设计（基于 master / 插件化 / 统一播放通道）

- 日期：2026-12-23；修订：2026-12-24～25（转存目录正名 `PandaTV转存` + 详情页公开分享转存失败自动顺延 + 「我的夸克」多级可展开目录树 + 已转存默认夸克 + 网盘搜片并入搜索页模式切换 + 网盘分享与「我的夸克」右栏均统一为 2:3 海报墙 + 转存后规范化命名与和谐风险边界 + 首页入口收口：撤「网盘搜片」按钮，「我的夸克」升顶栏一级入口 + 「添加分享」手机扫码提交分享链接 / 最近观看 / 转存历史与容量上限 / 空态与错误三段式 / 排序悬浮层 / 焦点与返回规范等补充，见 §4.11；2026-12-25 重排「我的夸克」信息架构：左栏固定「最近观看 / 已转存记录」两项视图 + 纯目录树，右栏三态一屏一件事，转存记录与转存管理合并于「已转存记录」整屏，分享导入动作「+ 添加分享」归到该屏页头，见 §4.7 / §4.11.2；2026-12-27 补手机端三态独立稿 S13（§4.11.1）与首页「短剧」一级 TAB（§4.12 / S14 / S15，补 6 条可切换线路与探测自动隐藏）；2026-12-27 细化技术预览一期边界（本机直连二期占位、家庭网关/云端线路共用最小协议契约与长按配置地址、只接明文可播直链），同日按「想要内置」将本机直连提为一期内置零配置，并经实测跑通后拆为 A（内置 `hongguo-web` 纯 JS 内核 + `nodejs-mobile`、`shortline:local-a`）与 B（`openhongguo` Android AAR + Kotlin 本机 Range 解密代理、`shortline:local-b`）两条零配置内置线路，与家庭网关 / 云端线路组成四条有序互备链（`ShortLineAutoFailover`），统一 `ShortLineSource` 契约与探测、显隐规则；添加分享一次性短期配对服务与 S0→S4 分阶段执行起点；2026-12-27 同步上游 `master` 至 `58c908d`（v1.2.19）并复核基线：搜索页已拆为 `SearchScreen` 输入页 + `SearchResultsScreen` 结果页，超时改为 `SEARCH/PLAY_PLUGIN_TIMEOUT_MS` 两常量，无 `DetailSourceHub` / `ShareSearchScreen`，§3.2 与 §4.9 落点据此修订；2026-12-27 将 S7 与 §4.9 改为与 v1.2.19 影视结果页完全同构（filters + featured + 横向结果卡）；2026-12-27 全文口径收口（超时 9s/25s、`openPlayer` 与 `pluginCallTimeoutMs` 签名、界面文案去「直读」、`saveToPandaTV(hit, item = null)` 参数顺序、首页顶栏插入「我的夸克」、S9 面板 C 改 S4 目录页排序、§4.12 探测取参/线路级失败计数/标签跟随当前线路）；2026-12-27 补齐 5 处实现方案空档（§4.12 预览线路 `shortline:*` 站点注册与 `ShortLinePlayBridge` 播放桥接 + 地址改手机扫码配置、§3.1/§3.4 宿主唯一转存执行主体与 `toPdirFid` 分类传递、§4.12 基础三线路单选互斥与取数边界、§4.9 海报高置信 80 分阈值与 `WpzSouSearch` 命名统一、§4.11.6 批量移动目标目录与 §4.11.2 `ql:` 历史筛选）；2026-12-27 在独立验证工程 `shortdrama-verify/` 完成 S0 验证并写入 §4.12 结论（A、B 两条内置线路模拟器跑通；VVC 样本经 420 部剧 1020 次取流命中《异域新序》第 1、110 集，实测 A 无 ffmpeg 返 `415 BVC2_ONLY`、B 仍出 `bytevc1` 可直接播；真机 arm64 待 ADB 恢复复验），同时把依赖坐标更正为 A = `node-bridge:0.2.0` + `node-runtime:24.22.1`、B = `openhongguo:0.4.2`，§6 S4 与 §8 新增 #29；2026-12-27 S0 插件基线已实现（`feat/s0-quark-baseline` 三个本地提交，见 `S0-开发清单.md` §9），并新增 §8.1 S0 实现效果截图；2026-12-28 补 S0 登录态实测（扫码登录→线路面板手选「夸克网盘」→`own:` 目录直读起播，修复手动源 9s 超时截断与带前缀目录名被二次过滤两处问题，见 §8.1.1）
- 基线（2026-12-27 复核）：`master` = `58c908d`（`v1.2.19`，TV 1.2.12，`upstream/master`），**干净上游**，不含旧分支的播放桥接、不含自建网盘 UI、不含 `asset://` 内置 JAR、`TvBoxSite` 无 `manualOnly`。已核实仍成立的主干接口：`nav.openPlayer(id, episode, episodeKey)`、`PlayerScreen` 5 参构造、`Theme.MediaCardView`（含内部 `fallbackTv` 渐变底 + 片名兜底）、`TitleSearchIndex` / `douban.titleHints()`、`Taxonomy.kt`、`MetadataStore`、`SpiderJarTrust.Approval(sha256, shareCloud)`、`PlaybackService.preferred` / `confirmPlayback` / `searchCustomRouteCandidates`；首页一级 TAB 现为 `首页 / 频道 / 直播 / 我的`、顶栏右侧为 `搜索 / 设置`。与原 v1.2.14 基线的关键差异（搜索页拆分、超时常量、无 `DetailSourceHub` / `ShareSearchScreen`）已在 §3.2、§4.9 落点中修订
- 状态：设计定稿；**S0 已实现**；**S1 转存与快路径已实现**；**S4 线路框架 + 内置 A/B + 短剧 TAB / 线路面板已实现**（2026-12-28 模拟器端到端跑通 B 线路起播；A 真机 arm64 待复验）；**S2 进行中**（网盘分享搜索、详情页网盘源面板、我的夸克屏、扫码配对 / 重命名 / 容量上限 / 短剧三条基础线路已落地，见 §4.13 S2 落地进度与 `S2-进展-2026-12-28.md`）；**S3 已写码并通过单测 + 模拟器 UI 实测**（同片折叠、批量选择删除/移动含目录内容区、同目录多版本切换、真实清晰度档位、episodePlan 分组，见 `S3-进展-2026-12-28.md`；未登录夸克的成功路径与真机待复验）；取代此前所有试错方案
- 取代关系：
  - 旧版播放桥接方案文档 → **作废**（不引入绕开 `PlaybackService` 的旧方案）
  - `DESIGN-夸克作为源.md` → 分层架构沿用，细节以本文为准
  - `feature/quark-as-source` 的 43 个提交 → 仅作**代码来源库**，按本文重新落地，不整体 cherry-pick

---

## 0. 三条铁律

1. **唯一播放通道**：`nav.openPlayer(id, episode, episodeKey)`（v1.2.19 签名，后两参可选；下文示例省略可选参）→ `PlayerScreen`（master 原版，5 参构造）→ `PlaybackService` → `TvBoxSpiderRuntime` → 自研内置插件 `csp_Quark`。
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
              nav.openPlayer(id, episode, episodeKey)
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
        TvBoxSpiderRuntime  ── pluginCallTimeoutMs(site, kind)：quark 统一 30s（search/detail/play 一致）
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
| 快路径 | 宿主按转存记录/目录名直接构造 `own:` vod，代替慢速 `searchOwn` | 播放页手选夸克原 9s 目录超时（S0 已改为手动源 30s，实测约 5.3s 切换）；快路径落地后不再扫盘 |
| 二次匹配回退 | `detail` 名匹配失败且 `vod === savedVod` 时用 `search` 项再判一次 | `35e0923` 真机 bug：目录名带前缀导致候选被静默丢弃 |
| 超时 | 夸克源 search/detail/play 统一 30s；其它源维持 `SEARCH_PLUGIN_TIMEOUT_MS = 9s` / `PLAY_PLUGIN_TIMEOUT_MS = 25s` | 旧分支 `play` 曾写死 15s；v1.2.19 已是 9s / 25s，见 §3.2 |
| 失败语义 | 失效转存记录自动移除；读取异常不删记录；手动选夸克失败给可读 OSD | `QuarkOwnLookup.find` 约定 |
| 我的夸克目录树 | 左栏多级可展开/折叠树（+ / − / ›），展开才 `listFiles` 懒加载；面包屑可点跳转；上/下遍历可见节点、左/右收放、OK 进入或播放 | 2026-12-24 新增，见 §4.7；旧分支仅支持整页逐级钻取、面包屑只读 |
| 已转存默认夸克 | 有**有效**转存记录时，详情页与播放页默认选中「夸克网盘」并走快路径直读；本质是写入 master 的 `preferred[item.id]` 偏好记忆，`manualOnly` 不变、不进自动选源、不搜索不转存；用户手动切源成功后覆写偏好 | 2026-12-24 新增，见 §4.8；兼顾「打开即直读」与「不抢自动选源」 |
| 搜索页模式切换与首页入口收口 | 「网盘搜片」并入搜索流程：搜索框下加「影视 / 网盘分享」切换，共用关键词与 D-pad 键盘但**结果不混排**；首页顶栏在 v1.2.19 现有 `搜索 / 设置` 间插入「我的夸克」，成为 `搜索 / 我的夸克 / 设置`；由「搜索」进 `SearchScreen` 输入页后页内切「网盘分享」，「我的夸克」直达 `MyQuarkScreen` | 2026-12-24 拍板、12-27 按 v1.2.19 校准，见 §4.9；两类数据源与主动作不同，混排会污染 master 搜索与 `manualOnly` 边界；不设「网盘搜片」独立按钮，搜索页也不再嵌套「我的夸克 ›」下钻 |
| 转存后规范化命名 | 转存成功后 best-effort 用 `POST /1/clouddrive/file/rename` 把顶层目录/单视频改成标准片名（豆瓣优先，否则清洗分享标题），只改 fid 对应的显示名，记 `originalName` 可回滚；失败不影响播放；「我的夸克」另有单条手动重命名 | 2026-12-24 新增，见 §4.10；分享方拆字/谐音导致名字乱；**改名只管可读性，不承诺防和谐**（平台按内容哈希与源头分享链清理） |
| 添加分享（扫码提交链接） | 「我的夸克 → 已转存记录」页头右上「+ 添加分享」弹出唯一形态弹窗：电视出二维码 → 手机扫码粘贴分享链接提交 → 电视进 S8 只读预览，确认才走 `saveToPandaTV`；电视端不做链接输入框（无剪贴板、遥控器输入长链接不可行）；二维码关闭即失效、不常驻局域网服务。搜索页「网盘分享」模式不放这个入口 | 2026-12-24 新增，2026-12-25 归位并收口为扫码单路径；分享链接最终是转存进自己的网盘，与转存记录/转存管理同屏闭环；搜索页只专注找片 |
| 转存容量与清理 | 默认上限 50 条可配；超限引导按时间 FIFO 清理，删除前二次确认，且只删 `QuarkTransferStore` 记录在案的顶层目录并同步清缓存 | 2026-12-24 新增，见 §4.11.2；避免长期用爆盘，同时不误删用户自建目录 |
| 空态与错误口径 | S4/S7/S8 空态「为什么空 + 限制 + 下一步」并带可聚焦动作；错误沿用 `QuarkShareFallback` 三段式「哪一环错了 + 缺什么 + 去哪补」；失败自动顺延 | 2026-12-24 新增，见 §4.11.4；TV 端不能出现只能返回的无助死文案 |
| 首页「短剧」TAB 与多线路切换 | 一级 TAB 扩为 `首页 / 频道 / 短剧 / 直播 / 我的`；筛选行新增「线路 ›」可切换 7 条来源（基础内容 3 条 + 红果技术预览 4 条）；红果「本机直连 A / B」双内置零配置、互为首选与备援，家庭网关/云端线路按需扫码配置地址；四条组成有序互备链，任一通过显示「红果」标签、全链不可用才隐藏；统一 6 列 2:3 海报墙，已转存优先并标角标 | 2026-12-27 新增、同日按「想要内置」及实测结果调整为双内置 + 互备，见 §4.12 / S14 / S15；自用技术预览阶段多方式并存可切换、自动故障转移，不内置平台账号凭据 |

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
| `playerContent(flag, id)` | **只接已转存 `own:` fid**：解析 fid → 查已转存缓存 → 定位文件 → `resolvePlay(fid)` → 返回 `{url, header:{Cookie,Referer,Origin,User-Agent}, format}`；**不再在插件侧自行 `saveShare`、不自行判分类**。`share:` id 仅供 `detailContent` 只读列文件（S8 预览），公开分享的转存统一由宿主 `saveToPandaTV(hit, item = null)` 执行（分类由宿主 `QuarkSaveLayout.categoryForTitle` 决定，按已算好的 `toPdirFid` 调插件 `saveShare(toPdirFid)`），避免宿主与插件两套转存/分类逻辑并存 |

**id 编码约定**：
- 已转存/我网盘：`own:<fid>|<base64url(name)>|<isFolder:1/0>`（`Base64.URL_SAFE or NO_PADDING or NO_WRAP`）
- 公开分享：`share:<shareId>|<pwd>|<fid>|<base64url(name)>`

**必须实现的纯 Kotlin 能力**（对应旧分支 `QuarkShareKit` + `QuarkClient`）：
`listRoot / listFiles / ensureDir / saveShare(toPdirFid) / inspectShare / searchOwn / inspectOwn / playOwn / resolvePlay / 响应头 Cookie 合并`。

### 3.2 宿主内置 JAR 加载（改 master 2 个文件，按 v1.2.19 落点）

- `SpiderJarTrust.kt`：v1.2.19 已有 `Approval(sha256, shareCloud)`、`approve(review, shareCloud)`、`cacheJar` 与 SHA-256 校验；仅新增 `assetPayload(name)` 识别 `asset://quark-spider.jar` → 复用 `cacheJar` 解包到 `tvbox-jars/<sha256>.jar` 并写入 `Approval(sha256, shareCloud = true)`，自研 JAR 不参与第三方 URL/MD5 审批流。
- `TvBoxSpiderRuntime.kt`：v1.2.19 的 `search` / `detail` 使用 `SEARCH_PLUGIN_TIMEOUT_MS = 9_000L`、`play` 使用 `PLAY_PLUGIN_TIMEOUT_MS = 25_000L`，均经 `plugins.call(..., timeoutMs)` 传入；新增按源判定 `pluginCallTimeoutMs(site, kind)` 替换这三处常量传参——`quark` 统一返回 30_000L（search / detail / play 一致），其余源维持 9_000L / 25_000L。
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

**单一保存入口与执行主体**：详情页夸克 tab、搜索页「网盘分享」模式与首页「短剧」网盘公开分享线路必须共用同一个 `saveToPandaTV(hit, item = null)`（有豆瓣条目时传 `item`，无条目时省略），**宿主是唯一转存执行主体**：`QuarkSaveLayout.resolveTargetForTitle` 计算分类并建「PandaTV转存/分类」→ 把目标目录 `toPdirFid` 交给插件 `saveShare(toPdirFid)` → 宿主写 `QuarkTransferStore`、清 `dirCache`、复用 `QuarkShareFallback` 自动顺延。插件侧 `playerContent` 只接已转存 `own:` fid，不自行转存、不自行判分类；避免再次出现旧分支「分享搜索页存根目录、失败不顺延」或宿主/插件两套 `saveShare` 并存的割裂。已存在的旧「Padas转存」目录继续通过 `QuarkTransferStore` 的 topFid 与 `pickRootDir` 兼容读取，用户无需手动迁移。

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
- 默认进入夸克 tab 时：优先读 `QuarkTransferStore` 恢复「我的网盘 · 匹配 N 个视频 / 已转存 · 默认夸克播放，不用再转存」；无记录则只读搜公开分享，展示「转存并播放」卡片（主按钮）。
- 点已转存视频或转存成功 → `nav.openPlayer(item.id, episode)`，并预置本片首选源 `tvbox:quark`；之后线路面板、弹幕、选集、历史全走统一路径。

**B. 搜索 / 自动选源**（`SearchScreen` 增「影视 / 网盘分享」模式切换，见 §4.9；首页顶栏为 v1.2.19 的 `搜索 / 设置` 并插入「我的夸克」，不设「网盘搜片」独立按钮）
- `manualOnly` 保证不搜夸克、不转存、不参与自动选源。用户在线路面板手动选「夸克网盘」**或本片存在有效已转存记录**时，均写入同一个 `preferred[item.id]` 按作品记住；已转存的片子从任意入口打开都默认夸克播放（§4.8）。
- 「影视」模式完全保持 master 原行为（本地标题索引 → `MediaItem` 海报网格），与网盘分享结果**不混排**。

**C. 我的夸克 / 网盘分享**（新功能，S2 落地，与播放器解耦）
- **入口路径（2026-12-24 定稿，12-27 按 v1.2.19 校准）**：首页顶栏右侧在 v1.2.19 现有 `搜索 / 设置` 基础上插入「我的夸克」，成为 `搜索 / 我的夸克 / 设置` 三颗按钮：「搜索」→ `SearchScreen` 输入页，页内切「网盘分享」模式后经 `openSearchResults(query, mode)` 进 `SearchResultsScreen`（§4.9，不新增独立 `ShareSearchScreen` 路由，也不设首页「网盘搜片」按钮）；「我的夸克」→ `MyQuarkScreen`，作为首页一级入口直达多级目录树（S4）。搜索页「网盘分享」模式不再嵌套「我的夸克 ›」下钻，右上角只保留「● 夸克已登录 / ○ 夸克未登录 · 点此扫码」登录态徽章（未登录点去云盘页扫码）；详情页「夸克网盘」tab 只负责本片已转存直读 / 公开分享转存，不直接跳「我的夸克」。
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
  for i in k..min(k+MAX_ATTEMPTS, hits.size)-1:      // MAX_ATTEMPTS = 6，hits ≤ 6，每条仅试一次
    status = "正在转存第 i+1/N 条：<标题> → PandaTV转存/<分类>"
    outcome = saveToPandaTV(hits[i], item = item)    // 宿主执行：resolveLink → QuarkSaveLayout 判分类并建目录 → saveShare(toPdirFid) → 定位视频 → resolvePlay → 写 QuarkTransferStore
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

### 4.7 「我的夸克」左栏视图与多级可展开目录树（2026-12-25 重排）

**信息架构（定稿）**：左栏「固定视图区 + 纯目录树」，右栏**一屏一件事**；视图区与目录区以细分隔线 + 小标题区隔，目录树到底即止，不挂任何功能项或动作行，也不再依赖「默认总览」或面包屑隐藏入口。1920×1080 下左栏 380px + 右栏内容区 1380px：

- **固定视图区（常驻左栏顶部，2 行）**：`最近观看`（行尾 `12 个视频`）、`已转存记录`（行尾 `48/50`）；选中态琥珀描边高亮，点选后右栏整屏切到对应视图，**不再展开二级菜单或子页面**。
- 细分隔线 +「目录」小标题。
- **纯目录区**：多级可展开目录树，展示 4 级缩进示例（`我的网盘 › PandaTV转存 › 电影 › 满江红.2023`），实际层级不限；`+ / −` 表示折叠/展开，行尾显示视频数，选中项琥珀描边高亮；**树尾不再挂「+ 添加分享」等动作**。

**右栏三态，一屏一件事**
- **态 A「最近观看」（S11，打开「我的夸克」默认落点）**：整屏 6 列 2:3 竖版海报墙，**按影片聚合去重**（同片多版本/多集只显示一张，取最近播放版本的海报与进度，左下角标「N 个版本」），按最近播放时间倒序，卡片带进度百分比 /「已看完」角标，页头「最近观看 · 共 N 部影片 · 仅展示视频 · 按最近播放倒序」，支持海报/列表切换；菜单键弹锚定浮层（切换版本 / 查看详情 / 移除记录，见 §4.11.2 与 S12）；**不混排转存表格**。
- **态 B「已转存记录」＝转存管理（S10）**：整屏承载转存管理，页头右上为「+ 添加分享」动作（琥珀色细描边，导入外部分享链接），下方依次容量条（已转存 48/50 +「清理最早记录 ›」）与转存历史表（原始名 → 整理名、转存时间、来源片名、状态、操作：重命名 / 删除 / 重新转存 / 批量选择）。「转存记录」（历史主体）、「转存管理」（容量、清理、单条操作）与「分享导入」在同一屏内闭环，不再拆成两个概念或叠词标题，详见 §4.11.2。
- **态 C「目录」（S4）**：路径行 `我的网盘 / PandaTV转存 / 电影`（每段可点跳转）+ 6 列 2:3 海报墙 + 海报/列表切换。

**「最近观看」的进入与返回路径**：首页顶栏「我的夸克」进入即默认落在「最近观看」（S11）；切到任意目录后，左栏顶部的「最近观看」始终可见，按上/下选中 + OK 即一步回到；从目录树按返回键逐层收起，退回目录根后焦点自动回到「最近观看」，再按返回才退出页面。路径行首段也可点回视图区，但不再作为唯一入口。

**节点模型与展开规则**
- 目录节点 `QuarkDirNode(fid, name, level, expanded, selected, loading, hasVideo, videoCount)`；根节点 `("0", "我的云盘")`，其下为「全部文件」与真实网盘目录；「最近观看」「已转存记录」是**独立于目录树的固定视图项**，不参与 `expanded` / 懒加载 / 缩进；左栏不再有任何动作行。
- 「+ 添加分享」位于「已转存记录」整屏页头右上，弹出「添加分享」二维码弹窗（手机扫码提交链接），见 §4.11.1；转存历史与容量清理见 §4.11.2。
- 默认展开到当前选中路径（如 `我的网盘 › PandaTV转存 › 电影`），其余折叠；`−` 表示已展开、`+` 表示可展开；选中项用琥珀色描边高亮，行尾显示视频数。
- **懒加载**：仅在展开时 `listFiles(fid)`，结果进 `dirCache[fid]`；折叠不丢缓存，转存成功/删除后清对应父节点缓存并刷新。空目录与非视频文件由 `QuarkVideoFilter` 隐藏，判定目录是否含视频的探测深度上限 4 层（到上限保守保留，不限制继续展开）。

**TV 焦点与按键语义**

| 按键 | 行为 |
|---|---|
| 上 / 下 | 在**「固定视图区 2 项 + 目录区当前可见节点」**构成的连贯序列中移动焦点，跨区不跳格 |
| 右 | 目录区：可展开且未展开 → 展开并聚焦首个子节点；已展开 → 进入首个子节点；固定视图区 → 等同 OK |
| 左 | 目录区：已展开 → 折叠；否则焦点回到父节点；固定视图区 → 无操作 |
| OK | 固定视图区 → 右栏整屏切「最近观看」/「已转存记录」；目录 → 选中并刷新右侧内容区；视频 → 走统一 `openPlayer`；在「已转存记录」屏焦点移至页头「+ 添加分享」→ 弹出「添加分享」弹窗 |
| 返回键 | 弹窗先关闭；目录树先收起最深层展开节点 / 退回上一级目录，到根后焦点回到固定视图区「最近观看」，再按返回退出页面 |

- 右侧顶部面包屑 `我的网盘 / PandaTV转存 / 电影` **每一段可点跳转**，同步树展开状态与焦点，替代旧分支「面包屑只读 + 返回键整页退一级」。
- 右侧内容区**默认 6 列 2:3 竖版海报墙**，与 S11 最近观看共用 `Theme.MediaCardView` 的卡片比例、圆角与焦点环（S7 网盘分享结果页已改为与 v1.2.19 影视结果页同构，见 §4.9）；复用 `QuarkPosterResolver` 从文件名清洗片名+年份 → 查 master `TitleSearchIndex` / `douban.titleHints()` 取真实海报，高置信命中显示竖版海报，未命中用 `MediaCardView` 自带渐变底 + 片名文字兜底（不留空白、不拉伸剧照）；海报下方为清洗后片名 + 体积/画质/匹配状态元信息。路径行右侧提供「海报 / 列表」切换（默认海报；列表视图保留原始文件名、体积、匹配状态与重命名入口），视图选择随页面记忆。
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
| 详情页线路行 | 「夸克网盘」默认选中高亮，默认进入夸克 tab，状态文案「已转存 · 默认夸克播放」；主按钮为「播放」 | 一键切「自动选源」回 master 原行为 |
| 播放页 / 任意入口起播 | `PlaybackService.preferredLineFor(item)` 返回 `"tvbox:quark"` → 快路径 `own:` vod → `detail` → `play`；线路面板首行显示「夸克网盘 ✓」 | 面板手动切其它源并成功起播后，master `confirmPlayback` 覆写 `preferred[item.id]`，此后以用户选择为准，不再抢回夸克 |
| 我的夸克 `ql:` 本地条目 | 本来就首选 `tvbox:quark`，统一纳入同一判据 | 同上 |

**关键约束（与铁律和既有决策一致）**

- **`manualOnly` 不变**：`candidates()` 自动模式仍排除夸克；默认夸克走 `from="tvbox:quark"` 放行 + `QuarkOwnLookup` 快路径，**不发起 `searchOwn`、不搜公开分享、不进 `contest`、不 `saveShare`**。无转存记录的片子绝不会被默认规则偷偷转存。
- **有效才默认**：记录失效、目录被删、未登录时，`shouldDefaultToQuark` 返回 false，静默回退自动选源；`QuarkTransferStore` 按既有约定移除失效记录，详情页 tab 显示「已转存记录失效，可重新转存」。
- **用户选择优先**：`preferred[item.id]` 一旦被用户手动切源成功覆写，默认判据不再介入；「自动选源」也是显式选择，切回后同样不再自动弹回夸克。
- **轻量告知**：首次因已转存而默认夸克时，详情页状态文案与播放页短暂 OSD 显示「已转存 · 默认夸克播放」，避免用户困惑为何不是自动选源；不弹模态框、不阻塞首帧。
- **统一播放链路**：默认夸克只改变首选线路的值，播放仍严格走 `nav.openPlayer(item.id, episode)` → master `PlayerScreen` → `PlaybackService` → 内置插件；弹幕、选集、历史、续播全部复用同一套状态机。

**实现落点**：新增纯逻辑 `QuarkDefaultRoute.kt`（`shouldDefaultToQuark(item, hasExplicitPref, store, lookup, loggedIn)`，可 JVM 单测）；`PlaybackService.preferredLineFor` 与 `DetailScreen` 的默认 tab / 线路行选中态共用该判据，页面进入时判一次并缓存，避免重复 IO。

### 4.9 搜索页模式切换与网盘搜片交互（2026-12-24 新增）

**结论（按 v1.2.19 完全同构）**：「网盘搜片」不作为独立全屏页，而是并入搜索流程的一个模式；**共用输入词、D-pad 键盘与结果页结构，结果不混排**。v1.2.19 已将搜索拆为 `SearchScreen`（输入页，`showTopBar = false`，`submit()` → `nav.openSearchResults(term)`）与 `SearchResultsScreen`（结果页，filters 行 + featured 大图 + `VerticalGridView`）；模式切换行放在 `SearchScreen` 关键词下方，模式经 `Navigator.openSearchResults(query, mode)` 透传到结果页，两页 `saveRoute()` 均记录 `mode`，返回重进保持。**结果页两模式共用 `SearchResultsScreen` 的 `buildFilters()` / `featuredTitle()` / `buildGrid()` 与焦点规范，只替换数据源与 OK/菜单动作绑定**（S7 视觉稿同步为同构布局；视觉稿按同屏尺度等比示意，海报均严格 2:3，实际 1920×1080 设备下 `Theme.dp` 为 `min(w/960, h/540) = 2`，即 1dp = 2px——featured 宽 496px、高随 body 约 794px，比例约 0.625 接近 2:3，小卡海报 128×192px 正好 2:3，不会出现细长裁切）。

| 模式 | 数据源 | 呈现（两模式完全同构） | 主动作 |
|---|---|---|---|
| `影视`（v1.2.19 原版） | `douban.searchResults()` / `TitleSearchIndex` → `MediaItem` | filters 行（46dp，`全部` + 分类）+ 结果数（titleRow 右侧）+ featured 大图（`featureWidth = 248dp`，底部渐变遮罩 + 片名/元信息，`solo` 或首条命中 `exactId` 时出现）+ 3 列（大字号 2 列；有 featured 时 `maxColumns - 1` = 2 列）横向结果卡（高 121dp，左侧 `64×96dp` 2:3 海报 + 右侧片名 15.5sp 两行与元信息 12.5sp） | 看详情 / 播放，参与自动选源 |
| `网盘分享`（S2 新增） | `WpzSouSearch.search(query)`（实现 `ShareSearchSource`，同在 `PanSouSearch.kt`）→ `MediaHit` | **与「影视」模式同一套 filters + featured + 横向结果卡结构**（前 30 条，按标题画质分降序 → 更新时间降序；结果数在 titleRow 右侧，无独立状态条）；filters 行映射为 `综合 / 最新 / 体积`（默认「综合」，与 `Copy.Channel.ALL` 同位的默认选中项），切换筛选不换页、不推走结果列表；featured 与结果卡的海报由 `QuarkPosterResolver` 清洗片名+年份后查 master 豆瓣索引取 `MediaItem.poster`，未命中用渐变底 + 片名文字兜底；卡片元信息为体积·日期·视频数，**不设徽章行**（不展示「分享有效」，也不展示「4K/HD」徽章，口径见下文）；焦点沿用 v1.2.19 `Theme.focusBox`（3dp 描边）+ `focusScale 1.018f` | 双入口：`OK` 直接「转存并播放」一步到位（featured 大图同样可聚焦并触发），`菜单键` 只读「预览内容」先看清单再确认转存到 `PandaTV转存/分类`；上/下/左/右与 filters → featured → 网格导航顺序均与「影视」模式一致 |

**入口与模式切换**
- 首页顶栏在 v1.2.19 现有 `搜索 / 设置` 基础上插入「我的夸克」，形成 `搜索 / 我的夸克 / 设置`；云盘页若有「网盘搜片」同名按钮一并撤掉。点「搜索」进 `SearchScreen` 输入页，在搜索框下切「网盘分享」；**不再新增独立 `ShareSearchScreen` 路由**。「我的夸克」升为首页顶栏一级入口，默认落在 `MyQuarkScreen` 的「最近观看」（S11），与「搜索」分工：搜索负责找片（影视 + 网盘分享两模式），我的夸克负责浏览自己已转存的文件，并通过「已转存记录」整屏页头右上「+ 添加分享」承接外部分享链接（手机扫码提交，§4.11.1）；左栏顶部固定「最近观看 / 已转存记录」两项视图（S11 / S10，转存管理与分享导入合并于「已转存记录」整屏），下方为纯目录树（S4），任意目录可一步回到最近观看。
- `SearchScreen` 搜索框下增模式切换行：`影视` / `网盘分享`；切换时保留当前关键词并立即以该词执行对应模式搜索，不丢输入、不丢搜索历史；提交时以 `nav.openSearchResults(query, mode)` 打开 `SearchResultsScreen`，两页 `saveRoute()` 均记录 `mode`（含 `category` 筛选与 `position` 焦点），返回重进保持该模式与筛选状态。
- 「网盘分享」模式右上角只保留登录状态徽章（「● 夸克已登录」/「○ 夸克未登录 · 点此扫码」，未登录点去云盘页扫码）；结果页与「影视」模式同构，**不设独立状态条**：结果数显示在 titleRow 右侧（`N 条`），排序筛选由 filters 行（`综合 / 最新 / 体积`）承担；不挂「我的夸克 ›」下钻，模式切换行与 filters 行也不放任何分享导入按钮。添加分享归位到「我的夸克 → 已转存记录 → + 添加分享」，且只保留手机扫码一条路径（§4.11.1）。

**网盘分享模式交互（卡片双入口：直接转存并播放 / 先预览再转存）**
1. 输入片名 → 搜索（复用搜索页 D-pad 键盘与提交逻辑）→ 状态文案「正在搜索『…』…」；
2. 结果按标题画质分降序、同分更新时间降序，取前 30 条，以**与「影视」模式完全同构的 filters + featured + 横向结果卡**展示（复用 `SearchResultsScreen` 的 `buildFilters()` / `featuredTitle()` / `buildGrid()`：filters 行 46dp、featured 大图 `featureWidth=248dp`、3 列〔大字号 2 列；有 featured 时 2 列〕横向卡，卡高 121dp、左 `64×96dp` 海报 + 右侧片名 15.5sp 两行与元信息 12.5sp；**不设独立状态条、不设徽章/有效性行**、每卡不塞按钮）；焦点自动落首卡（或 filters 首项），上/下/左/右切卡并遵循 `Theme.bindGridHeaderNavigation` 的 filters → featured → 网格导航，焦点卡沿用 v1.2.19 `Theme.focusBox`（3dp 描边）+ `focusScale 1.018f`，OK 执行主动作、菜单键执行次动作，返回键回退；
   - **长标题规则**：结果卡右侧展示清洗后的标准片名（非原始长串），`maxLines = 2` + 省略号，卡高 121dp 固定，不因标题长短导致网格抖动；要看完整分享标题走菜单键「预览内容」进入 S8（信息栏可折行显示完整标题，文件行文件名 `maxLines = 1` + 省略号）；
3. **入口 A · 转存并播放（OK 一步到位）**：按 OK 触发 `saveToPandaTV(hit, item = null)`（与详情页公开分享**同一保存入口**，搜索页无豆瓣条目时 `item` 为 null）：`resolveLink → QuarkSaveLayout.resolveTargetForTitle → saveShare(PandaTV转存/分类) → 写 QuarkTransferStore → 清目录树父节点缓存`；单条资源级失败由 `QuarkShareFallback` 自动顺延下一条，登录/网络等全局失败立即中止；成功后注册/命中 `ql:` 本地条目、写入 `preferred[item.id] = "tvbox:quark"`，统一走 `nav.openPlayer(item.id, episode)` 起播；起播失败只提示「已转存成功，可在『我的夸克』选集播放」，不再顺延转存下一条，避免重复占空间；
4. **入口 B · 预览内容（菜单键只读先看，再决定）**：按菜单键进入只读预览（对应视觉稿 S8），调用 `inspectShare(shareId)` 列出分享内文件清单（文件名、画质、体积），并在信息栏右侧展示该片海报缩略图；**不调用 `saveShare`、不写 `QuarkTransferStore`、不占网盘空间**；上/下选文件，返回键回结果列表（焦点回到原结果卡或 featured 大图）；预览阶段发现分享失效/违规即标记该卡「已跳过 · 原因」并按 `QuarkShareFallback` 顺延下一条，避免盲转存；预览页按「转存到 PandaTV转存/<分类>」才走同一 `saveToPandaTV` 转存，**不自动起播**，toast 引导「我的夸克」。

**海报来源与兜底口径（2026-12-24 修订）**
- **与影视模式统一**：`MediaHit` 无海报字段，但公开分享标题通常含片名与年份；新增纯逻辑 `QuarkPosterResolver.kt`，从标题清洗出候选片名+年份（去 `【4K HDR / 杜比视界 / 演员表】`、站点后缀、广告串），再查 master `TitleSearchIndex` / `douban.titleHints()` 取候选 `MediaItem.poster`，**采纳阈值 80 分且年份一致**（避免张冠李戴）。具体打分（归一化：去标点/空格、全半角与大小写统一；候选片名长度须 ≥ 2 字）：清洗片名与候选标题完全相等 = 100 分；包含关系且长度差 ≤ 2 字 = 85 分；字符重合率（交集/并集）≥ 0.85 且长度差 ≤ 2 字 = 80 分；其余 < 80 分。年份两侧均有时必须一致，一侧缺失时按片名分采纳；**最高分 ≥ 80 且与第二名差值 ≥ 10 才采纳**，否则判歧义走兜底。结果按清洗后标题缓存，避免 30 条每卡重复 IO；打分与阈值均为纯 JVM 可单测逻辑。
- **未命中兜底**：复用渐变底 + 片名文字兜底（与 `Theme.MediaCardView` 内部 `fallbackTv` 同一视觉语言），不留白框；S7 视觉稿第 5–6 张结果卡即为该兜底态示例。
- **只读展示边界**：海报反查**只用于展示**，不把 `MediaHit` 写入 `MediaItem` 索引、不进 `contest`、不参与自动选源、`manualOnly` 不变；S8 预览页信息栏复用同一海报结果。

**卡片不设「有效」与「4K」徽章的口径（2026-12-24 修订）**
- **不展示「● 分享有效」**：无效分享在列表阶段已剔除——`WpzSouSearch.search()` 仅保留 `linkStatus == "available"` 或空值项，新增纯逻辑 `QuarkShareFilter.availableShareHits()`（供详情页公开分享区与搜索结果页网盘分享模式共用）再按标题/状态关键词过滤「失效 / 违规 / 删除 / dead / invalid」；能进卡片的都是可用分享，逐卡再标「有效」纯属冗余且占一整行。少数在转链时才失效的分享由 `QuarkShareFallback` 单条资源级失败自动顺延兜底，无需在卡片上预告有效性。
- **不展示「4K / HD」徽章**：现有 `MediaHit.is4K = qualityScore(title) >= 100`，而 `qualityScore` 是纯标题关键词打分（`"4K" in title.uppercase()` 即 +100；1080P +30、60FPS +20、HDR/10BIT +15、臻彩 +10、中字 +5、纯享/预告/花絮 −20），**并非夸克实际分辨率或播放探测**，只是分享方自己在标题里写的字样，可能虚标。因此不把它渲染成画质承诺徽章，画质分保留**只用于排序**（4K 字样优先靠前）；标题本身通常已带 4K/HDR 等字样，识别信息不丢。真实清晰度以播放时夸克返回的 `resolution` 映射为准（`QuarkPlaybackMapper`，实测 `super`≈720p、`high`≈480p，不可用标签反推）。S8 文件行里的「4K · 8.4 GB」等规格同样来自文件名与体积，仅供参考，不作为画质承诺。
- 省下的徽章行空间让给海报与元信息；结果页与「影视」模式共用 `SearchResultsScreen` 的 filters / featured / 网格尺寸与焦点规范，不另造尺寸（「我的夸克」右栏 6 列 2:3 海报墙另按 §4.7 口径）。

**边界**
- 「影视」模式与自动选源完全不变；「网盘分享」结果不进 `MediaItem` 索引、不进 `contest`、不参与自动选源、`manualOnly` 不变；除用户按 OK 确认「转存并播放」或在预览页确认转存外绝不 `saveShare`。
- 两个模式共用 `SearchScreen` 输入页、D-pad 键盘与 `SearchResultsScreen` 结果页视图，**数据源、筛选标签、状态文案与主动作各自独立**；模式切换不串数据、不串 `searchJob`。
- 播放链路唯一、不造假 `db-` 条目；从「我的夸克」点播仍按 §4.2 C 统一走 `nav.openPlayer`。

**实现落点（按 v1.2.19 完全同构）**：`Screen.kt` 的 `Navigator.openSearchResults(query)` 增 `mode` 参数，`MainActivity.openSearchResults` 透传给 `SearchResultsScreen`；`SearchScreen.kt`（输入页）在搜索框下增「影视 / 网盘分享」模式切换行并透传 mode；`SearchResultsScreen.kt`（结果页）**两模式共用 `buildFilters()` / `featuredTitle()` / `buildGrid()` 与 `ResultAdapter` 布局**，仅按 mode 替换数据源与绑定：`影视` 走 `douban.searchResults()` + 分类筛选 + `MediaItem` 绑定（看详情 / 播放），`网盘分享` 走 `WpzSouSearch.search(query)`（接口 `ShareSearchSource`，同在 `PanSouSearch.kt`）+ `QuarkShareFilter.availableShareHits()` 过滤 + 标题画质分排序 + `QuarkPosterResolver` 海报映射到 `MediaItem` 展示模型 + `MediaHit` 绑定（OK 转存并播放 / 菜单键只读预览，featured 大图同样可聚焦并触发），filters 行传 `综合 / 最新 / 体积`、结果数文案为 `N 条`，预览弹层复用 `QuarkShareKit.inspectShare` 与 `QuarkShareFallback.classify`，**不新建 `ShareSearchScreen` 路由、不另造卡片或网格尺寸**；两页 `saveRoute()` 记录 mode（含 `category` 与 `position`）。`MainActivity` 首页顶栏在 `搜索 / 设置` 间插入「我的夸克」，`CloudDriveScreen` 撤销「网盘搜片」按钮，「我的夸克」直达 `MyQuarkScreen`；`saveToPandaTV`、`QuarkShareFilter` 与 `QuarkShareFallback` 由详情页与搜索结果页共用；「转存并播放」成功后与详情页一样以 `preferred[item.id] = "tvbox:quark"` 调 `nav.openPlayer`，与 §4.8 偏好记忆保持一致。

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

> 对应视觉稿 S9「补充交互与异常态」、S10「我的夸克 · 已转存记录 / 转存管理」、S11「我的夸克 · 最近观看」、S12「最近观看 · 菜单与版本切换」与 S13「添加分享 · 手机端提交页三态」；以下均为用户可感知的功能/界面层补充，不扩大播放主链路，§4.1 `PlayerScreen` 保持 master 原版不变。

#### 4.11.1 「添加分享」：手机扫码提交分享链接（S2；2026-12-25 定稿）

**取舍：去掉电视端「粘贴链接」。** 电视没有剪贴板，遥控器逐字符输入 `pan.quark.cn/s/xxxxxx` 加提取码不成立；「在电视上粘贴/输入链接」是伪需求。因此「添加分享」**只有一条路径**：电视出二维码 → 手机扫码后粘贴链接提交 → 电视打开 **S8 只读预览** → 确认才转存（S9 A 电视端弹窗 / B 手机端提交页；手机端三态独立稿见 S13）。

| 项 | 设计 |
|---|---|
| 入口 | 「我的夸克 → 已转存记录」整屏**页头右上**「+ 添加分享」（琥珀色细描边轻量动作，与容量条、历史表同属转存管理一屏）；**不挂在左栏目录树旁、不占用搜索页模式行**；不挤占海报墙主路径 |
| 电视端弹窗 | 单一形态（**不再有链接输入框**）：一次性二维码 + 三步提示「手机扫码 → 手机上粘贴夸克分享链接 → 回到电视确认要转存的内容」；底注「二维码仅本次有效，关闭弹窗后需重新打开」 |
| 回传通道（一次性短期配对服务） | 二维码内容为「本机局域网地址 + 一次性随机口令」的手机提交页地址；弹窗打开时临时启动仅监听本机局域网的轻量 HTTP 服务，**只接受携带当次口令的 `POST /share-link`**（body 为分享链接文本，长度与格式先校验）；电视端短轮询待提交队列，收到后即刻进入 S8 只读预览并停止轮询。弹窗关闭、二维码失效或提交成功后立即销毁服务、清除口令与待提交队列，**不常驻服务、不引入第三方中转、不暴露夸克凭证、不收集手机端账号**；只绑定该次弹窗生命周期，重开即换新口令 |
| 手机端提交页 | 扫码后打开的手机页面：一个链接输入框 +「提交到电视」，三态见下方与 S13。粘贴 `https://pan.quark.cn/s/xxxxxx`（自动识别提取码/口令）提交后，电视自动进入 S8 预览；纯逻辑 `QuarkShareLinkParser` 解析 shareId（去参数、去前后空白、校验格式）→ `inspectShare(shareId)`；未确认前不 `saveShare`、不写 `QuarkTransferStore`，确认后走同一 `saveToPandaTV` 转存到 `PandaTV转存/<分类>` |
| 未登录 | 电视端保持「先登录再添加」：提示用夸克 App 扫码登录（复用云盘页登录），登录后直接回到预览；不在手机端收集账号凭证 |
| 错误引导 | 非法链接、提取码错误、分享失效/违规统一按 §4.11.4 三段式、以用户口吻呈现（原因 / 影响 / 下一步），不进海报墙、不污染搜索结果 |

**手机端提交页三态（S13，2026-12-27 补齐独立稿）**：手机页面只承担「收链接 → 交到电视」，不含登录、不含转存、不含播放。
- **A · 输入链接**：页头「添加分享」+「粘贴夸克分享链接」+ 一个链接输入框（示例 `pan.quark.cn/s/4f9a2b1c`）+「已识别提取码 8k2m」+「提交到电视」；底注「提交后请看电视确认转存」「手机不登录夸克，也不转存文件」。链接框自动识别提取码/口令，无需单独输入框。
- **B · 链接有问题**：输入框红框标出，下方同一张说明卡按「原因 / 影响 / 下一步」三段式给出——「这条链接打不开 / 原因：链接不全，或分享已删除 / 过期 / 影响：电视上不会显示这条分享 / 下一步：复制完整链接再粘贴」；按钮「重新粘贴」，底注「电视上的二维码仍有效，可直接重试」。电视端不产生任何预览或历史记录。
- **C · 已提交到电视**：琥珀对勾 +「已提交到电视」+「电视正在打开分享内容预览」+「刚提交的链接」卡（显示所提交链接）；强调「请回到电视，确认要转存的内容」，次要按钮「再提交一条」，底注「关闭电视上的二维码后，本次提交失效」。此态**只表示链接已送达**，不等于已转存；电视确认前不写网盘。

#### 4.11.2 「我的夸克」最近观看、转存记录与转存管理（S2）

- **「最近观看」＝左栏顶部固定视图项（S11）**：打开「我的夸克」默认落点，整屏 6 列 2:3 海报墙，按最近播放时间倒序展示已播放过的网盘视频，卡片带进度百分比 /「已看完」角标；与首页「继续观看」共用 `MetadataStore` 同一份播放历史数据源，**展示层按 `itemId.startsWith("ql:")` 筛出网盘视频**（沿用 §4.8 / §8 的 `ql:` 本地条目约定，不新增历史记录字段），再按影片聚合；只展示视频、页头「共 N 部影片 · 仅展示视频 · 按最近播放倒序」，左栏计数同时给出「N 部 · M 个视频」。进入任意目录后仍可从左栏顶部一步返回，不占目录树节点。
- **去重口径（两层，2026-12-25 定稿）**：
  1. **同一文件去重**：以 `ql:` 条目的稳定 ID（由夸克 `fid` 或 `topFid` + 相对路径派生）为键；无论从目录、搜索、详情或历史哪个入口重播同一个文件，都只保留一条记录，仅刷新 `lastPlayedAt` 与播放进度 / 集数，不新增卡片、不堆叠重复历史。
  2. **同片多版本聚合**：`QuarkPosterResolver` 清洗片名 + 年份得到影片键，键相同的多版本（如 1080P 与 4K HDR）、多集数合并为一张海报卡，取**最近播放的那个版本**展示海报与进度，左下角标「N 个版本」；OK 直接续播最近版本，菜单弹出版本列表可切换其它版本 / 集数，各版本保留独立进度。不同影片（含同名不同年份）不去重。
- **「最近观看」菜单键具体交互（S12）**：焦点落在某张影片海报卡时按菜单键，弹出锚定在该卡附近的轻量浮层，**海报墙不位移、不换页**；默认焦点落首项，上/下切换、OK 执行，返回键或再按菜单键关闭浮层且焦点回到原卡（默认焦点不落移除项）：
  1. `切换版本 / 集数（N）›`：仅多版本 / 多集卡出现（单版本卡直接从「查看详情」起），OK 打开版本列表子浮层，列出该片各已播放版本 / 集数的画质、体积、各自进度与所在网盘路径；选某一项 OK 即续播该版本并刷新其 `lastPlayedAt`（该聚合卡按最新播放时间重排），返回键退回主菜单；
  2. `查看详情`：只读弹层展示原始文件名、画质、体积、最近播放时间、续播进度与所在网盘路径，附「打开所在目录」动作跳到 S4 并定位该目录；
  3. `从最近观看移除`：只清除该影片的播放历史 / 最近观看记录，**不删网盘文件**，二次确认后 toast「已移除，文件仍在网盘」。
- **各屏菜单键口径统一**：S11 最近观看＝切换版本 / 查看详情 / 从最近观看移除；S4 目录＝视图切换 / 重命名 / 删除 / 查看详情；S10 已转存记录＝重命名 / 删除 / 重新转存 / 批量选择；S7 网盘分享＝预览内容（只读）。
- **「已转存记录」＝左栏第二行固定视图项，即转存管理整屏（S10）**：「转存记录」「转存管理」与「分享导入」不再分散，统一收在这一屏——页头右上「+ 添加分享」承接外部分享链接/扫码导入（§4.11.1），其下容量条（已转存 48/50 +「清理最早记录 ›」）负责容量与清理，再下方转存历史表负责记录与单条操作：展示原始文件名 / 当前名称、转存时间、来源片名、当前状态（正常 / 失效可重转）、体积；失效项给「重新转存」动作，单条给「删除」动作，并支持批量选择；与 §4.10 手动重命名共用菜单。不再把容量条和历史表平铺在「最近观看」下方。
- **转存容量上限与确认后 FIFO 清理**（归属「已转存记录」整屏）：默认上限 50 条可配；达到上限时给明确提示「已转存 N 条，删除最早记录后可继续」，按 `QuarkTransferStore` 转存时间排序供用户选择清理；**删除前二次确认，且只删 `QuarkTransferStore` 记录在案的顶层目录**并同步清 `dirCache` 与 `QuarkTransferStore` 记录，绝不递归删除用户自建目录。

#### 4.11.3 结果轻量排序与同片多版本（S2 / S3）

- **筛选与排序（S2）**：S7「网盘分享」按 v1.2.19 同构口径**直接在 filters 行切换「综合 / 最新 / 体积」**（无独立状态条与排序悬浮层），当前项显性可见，切换时结果列表不位移、焦点留在 filters 行；「综合」= 标题画质分降序 → 更新时间降序（默认，与现行排序一致），不叫「画质排序」（与 §4.9 不展示 4K 徽章口径一致）。S4「我的夸克」目录页保留「排序」悬浮层，OK 弹出贴近顶部的悬浮层、下方海报墙留原位不位移，`Escape` 或 OK 选中即收起；排序维度为「名称升序（默认，目录在前、文件在后）/ 名称降序 / 更新时间」，切换后焦点留在「排序」入口（S9 面板 C 为 S4 目录页排序示意）。
- **同片多版本（S3，默认关闭）**：同片公开分享常有多条不同后缀，提供可选「同片折叠」开关；开启后按清洗片名 + 年份折叠为「满江红 (2023) · 6 个分享版本」，OK 仍转存并播放最高分版本、菜单键展开版本列表；**默认关闭**，不改变已拍板的「OK 主动作 / 菜单键次动作」焦点模型。

#### 4.11.4 空态自带动作与错误文案三段式（S2）

- **空态三段式**（S4 空目录 / S7 无结果 / S8 空分享）：统一「为什么空 + 限制是什么 + 下一步做什么」+ 可聚焦动作按钮，不出现死文案——文案只讲用户看到的现象与能做的事——
  - S4 空目录：「这个目录里没有视频文件（只看视频，最多往里找 4 层），可以刷新或返回上一级」＋「刷新」；
  - S7 无结果：「没有找到匹配的公开分享」＋「只展示仍有效的公开分享，失效或违规的不会列出；可以换个关键词，或到『我的夸克 → 已转存记录 → 添加分享』导入」＋「换个关键词」；
  - S8 空分享：「这个分享里没有可播放的视频」＋「返回重选」。
- **错误文案三段式**（沿用 `QuarkShareFallback.classify`，表述以用户口吻为准）：「原因 + 影响 + 下一步」——失败卡片标「已跳过 · 这条分享已失效」，下接「可能原因：分享被删除、过期或被清理」「已自动尝试下一条可用分享」「若都不可用，可换个关键词重搜」；未登录直接给「去云盘页扫码」动作，不把 HTTP 码、模块名、调用链写进界面。
- **界面文案基线（2026-12-25 定稿）**：界面上只出现**帮用户做决定、做操作**的信息——操作提示（按什么键做什么）、状态（转存中 / 已转存 / 已失效）、结果（已移除，文件仍在网盘）。**不出现**内部实现、代码名、参数名、版本说明与口号式自评（如「唯一播放通道」「零绕行分支」「不造假条目」「直读」「saveShare」「manualOnly」等）；卡片元信息只留画质、体积、时长等用户会用来挑片的信息，不放「已匹配 / 本地条目」这类系统状态；规范板（S5 / S6）与真实界面同一口径。

#### 4.11.5 焦点、返回与续播告知（S2）

- **焦点三件套**：`2px 焦点环 + 1.06x 放大 + 投影`（适用于「我的夸克」海报墙；搜索结果页沿用 v1.2.19 `Theme.focusBox` 3dp 描边 + `focusScale 1.018f`，见 §4.9），「选中态」与「焦点态」分离；禁用/不可播项 `focusable = false`；弹窗默认焦点**不落「重置 / 删除」**，落在安全项或关闭按钮。
- **两级返回**：长列表先回到列表顶部、再按返回退出；S8 预览返回后焦点回到原结果卡（featured 大图或结果卡）；从播放页返回时焦点回到刚才那张卡（S4 / S7 / 首页一致）。
- **续播显性提示**：起播时短暂 toast「已定位到上次观看位置 00:xx」，首页「继续观看」海报卡带进度百分比角标；进度、集数、下一集、连播全部复用 master 实现，不改播放器内核。

#### 4.11.6 批量选择与真实清晰度档位（S3）

- **批量选择三件套**：「我的夸克」目录内容区 / 已转存记录按菜单键进入多选，顶部「已选 N 项」+「全选 / 取消全选」，底部动作条仅「删除」「移动」；与 §4.10「不提供批量改名」不冲突；删除沿用 §4.11.2 的安全边界（二次确认、只删记录在案的顶层目录）。
- **「移动」目标目录交互**：选「移动」后进入「选择目标目录」浮层（复用 `QuarkDirTree` 的目录树与面包屑，上/下遍历可见节点、左/右展开折叠、OK 进入子目录或选中当前目录为目的地、返回键逐级退回或取消）。目标限定在 `PandaTV转存` 子树内（含旧拼写目录只读兼容），**禁止移动到自身或其子目录**（不可聚焦并给简短提示）；选中后二次确认「将 N 项移动到 <目录>」，确认后调用夸克移动文件接口，同步更新 `QuarkTransferStore.topFid` 与 `dirCache`，toast「已移动到 <目录>」并退出多选；失败按 §4.11.4 三段式提示，不改动原位置。
- **真实清晰度档位展示**：在现有线路/版本面板文案中显示夸克返回的 `resolution` 映射档位（`QuarkPlaybackMapper`，实测 `super`≈720p、`high`≈480p），与标题 4K 字样（仅排序、非画质承诺）明确分离；不新增播放器控件。

#### 4.11.7 明确不引入

- 改 `PlayerScreen` 控件 / 双内核 / 长按倍速 / 片头片尾跳过（§4.1 保持 master 原版）；
- 多网盘品牌中心（本轮只做夸克，保留 `CloudProviderBackend` 扩展点，完整接入宜独立二期）；
- 追更「有更新」提醒（夸克秒传引用不会随上游分享自动长出新集，实际触发率存疑）；
- 多账号池 / 指纹伪装 / UA 轮换（平台风控与协议风险，列为红线）；
- 全局「网盘原画优先」偏好（与 `manualOnly` 语义冲突，已有 §4.8「已转存默认夸克」按作品记忆即可）。

### 4.12 首页「短剧」TAB 与多线路切换（2026-12-27 新增，仅设计）

> 对应视觉稿 S14「首页 · 短剧 TAB」与 S15「短剧 · 线路切换与探测状态」。首页一级 TAB 由 `首页 / 频道 / 直播 / 我的` 扩为 `首页 / 频道 / 短剧 / 直播 / 我的`，「短剧」为常驻一级入口。

**线路体系（七条，用户手动单选互斥 + 红果组内自动互备，一期全落地）**

| 分组 | 线路 | 内容说明 | 落地期 | 默认 |
|---|---|---|---|---|
| 基础内容 | 内置短剧源 | 已收录合规影视源中命中短剧分类/标签的内容（复用 `Taxonomy.kt` 的「短剧 / 迷你剧」标签与 `QuarkSaveLayout` 短剧分类判定） | 一期 | **默认选中** |
| 基础内容 | 我的夸克转存 | `PandaTV转存/短剧` 下已转存短剧（含旧拼写目录只读兼容） | 一期 | 可选 |
| 基础内容 | 网盘公开分享 | 搜索页「网盘分享」模式命中的短剧公开分享，按 §4.6 转存后播放 | 一期 | 可选 |
| 技术预览 · 红果 | 本机直连 A（内置内核） | App 内置 `hongguo-web` 纯 JS 解析内核 + `node-bridge` / `node-runtime`（Node 24，arm64-v8a），本机 `127.0.0.1` 服务直出明文 MP4，零配置 | 一期 | 关闭（探测通过可用，互备首选） |
| 技术预览 · 红果 | 本机直连 B（原生 SDK） | App 内置 `openhongguo` Android AAR + Kotlin 本机 Range 解密代理，零配置，A 故障自动接管 | 一期 | 关闭（探测通过可用，互备次选） |
| 技术预览 · 红果 | 家庭网关 | 由家中设备提供转接，电视只连局域网（对应自建网关方案） | 一期 | 关闭（已配置才进互备链） |
| 技术预览 · 红果 | 云端线路 | 在线解析服务提供，地址由用户配置 | 一期 | 关闭（已配置才进互备链） |

- **七条线路用户手动单选互斥**（S15 面板 OK 切换即替换当前海报墙数据源，不做叠加聚合），默认「内置短剧源」；四条红果线路构成**有序自动互备链 `local-a → local-b → gateway → cloud`**（自建两条仅当已配置地址才进入互备链），用户手动选择决定链的起点，当前生效线路失败时自动顺延下一条可用备用线路，无需用户操作。
- **三条基础线路的数据源与取数边界**：
  1. `内置短剧源`：master 已收录合规源中按 `Taxonomy.kt`「短剧 / 迷你剧」标签与 `QuarkSaveLayout` 短剧分类判定筛出的内容，取前 30 条，按热播/最新排序，参与自动选源；
  2. `我的夸克转存`：`QuarkDirTree` 列 `PandaTV转存/短剧`（旧拼写「Padas转存/短剧」只读兼容）下视频，经 `QuarkPosterResolver` 清洗片名+年份映射海报，按最近转存/名称排序，卡片全部标「已转存」角标，OK 直接 `nav.openPlayer`；
  3. `网盘公开分享`：以「短剧」为关键词走 `WpzSouSearch.search("短剧", page = 1)` → `QuarkShareFilter.availableShareHits()` → 短剧分类判定（`QuarkSaveLayout.categoryForTitle == "短剧"` 或标题含「短剧 / 迷你剧」）→ 按标题画质分降序 → 更新时间降序，取前 30 条；OK 走宿主 `saveToPandaTV(hit, item = null)` 转存并播放。
- 七条线路共用一套 6 列 2:3 竖版海报墙（复用 `Theme.MediaCardView` 与 `fallbackTv` 渐变底 + 片名兜底）；**已转存项优先并标「已转存」角标**，不混入非短剧内容；播放统一走 `nav.openPlayer`，不新增绕开播放链路的分支，红果线路仅作为来源切换，不改变播放页与播放服务。
- **筛选行联动**：筛选行只在当前线路数据源内过滤，不跨线路聚合；「已转存」标签仅「我的夸克转存」线路显示，「红果」标签跟随当前生效的红果线路（互备链内任一线路探测通过即显示）；切换线路后不适用的筛选标签自动隐藏、焦点留在「线路 ›」按钮。
- 技术预览为**自用技术预览**：内置开源解析内核承担签名、匿名设备身份轮换与 CENC 解密，**不内置任何平台账号凭据、不商用、不对外分发**；现成第三方客户端作为独立安装方案留作对照，不作为 App 内线路、不在界面出现。

**统一最小协议契约（四条技术预览线路共用，三种实现）**

`ShortLineSource` 接口定义四个方法（返回结构与下列 HTTP 契约同构）；A / B 两条内置线路在电视本机暴露同一套 `127.0.0.1` 四端点，自建两条通过用户配置地址访问，探测 / 映射 / 播放桥接 / 互备完全共用：

| 实现 | 线路 | 传输与超时 |
|---|---|---|
| `ShortLineLocalKernel`（A，内置内核） | `shortline:local-a` | 随 APK 打包 `hongguo-web` v1.5.0 纯 JS 内核（零第三方依赖，打包时剔除 `stream-cache` 约 508KB）+ `io.github.fellow99:node-bridge:0.2.0` 与 `node-runtime:24.22.1`（仅 `arm64-v8a`，`libnode.so` 81.5MB），按需在电视本机起 `127.0.0.1:<端口>`；服务端完成 V5 签名、匿名设备身份轮换、CENC AES-CTR 解密与剥信令，直出明文 MP4 206；普通请求 8s、播放探活 12s，无扫码、无地址配置 |
| `ShortLineLocalSdk`（B，原生 SDK） | `shortline:local-b` | 依赖 Maven Central `io.github.beilunyang:openhongguo:0.4.2`（gomobile AAR，minSdk 21，含 `arm64-v8a / armeabi-v7a / x86 / x86_64` 四份 `libgojni.so`）完成签名、匿名设备轮换、分集取流与 `contentKey` 派生；配套 Kotlin 本机 Range 解密代理（AES-128-CTR 按 contentKey 解密 + 剥 CENC 信令盒）在 `127.0.0.1` 输出明文 MP4 206；普通请求 8s、播放探活 12s，无扫码、无地址配置 |
| `ShortLineHttpClient`（自建） | `shortline:gateway` / `shortline:cloud` | 读 `ShortLineConfigStore` 的 `baseUrl`，HTTP(S) JSON 四端点；普通请求 8s、播放探活 12s |

统一四端点契约（A / B 的本机服务与自建服务完全同构）：

| 端点 | 请求 | 返回 |
|---|---|---|
| `probe` | `GET {baseUrl}/probe` | `{ ok: bool, version: string }`，仅判断服务连通（A 映射 `/health`、B 返回本机代理就绪态） |
| `search` | `GET {baseUrl}/search?keyword=&page=` | `{ list: [ { id, title, cover, year, episodes, playUrl? } ] }`（A 映射 `/browse` + `/search`） |
| `detail` | `GET {baseUrl}/detail?id=` | `{ id, title, cover, episodes: [ { number, label, playUrl } ] }`（A 映射 `/episodes`） |
| `play` | `GET {baseUrl}/play?id=&episode=` | `{ url, format, headers? }`，`url` 须为明文可播直链（A 映射 `/stream?vid=`，同机 206 MP4；B 映射本机解密代理） |

- `search` / `detail` 条目统一映射为海报墙卡片模型，复用 `Theme.MediaCardView` 与 `fallbackTv`；`cover` 缺失时按 §4.7 的 `QuarkPosterResolver` 兜底。
- **内置两条线路的实现边界**：A / B 随 App 打包，不内置任何平台账号凭据、不商用、不对外分发；内核负责签名、匿名设备身份轮换与 CENC 解密，只向播放器输出明文 MP4/HLS 直链。上游接口或加密格式变更导致失效时由探测自动切互备线路或隐藏入口（无需用户处理）。本机 `127.0.0.1` 地址仅 App 内部使用，不写入设置、不展示、不持久化。
- **地址配置入口（仅自建线路，手机扫码，电视不设文本输入框）**：沿用 §4.11.1「电视无剪贴板、遥控器输长链接不可行」的取舍，S15 线路面板内**长按「家庭网关」或「云端线路」行 →「线路设置」**，弹出一次性二维码（复用 `SharePairingService` 的同一套短期配对服务，新增 `POST /line-config`，body `{lineKey, baseUrl}`，仅接受当次口令并校验 `http(s)` 与长度）；手机扫码后在页面填写该线路地址并提交，电视端只显示「已配置 / 未配置」与线路状态，**没有地址输入框**。两行独立配置，地址仅保存在本机 `ShortLineConfigStore`、不上传、不随账号同步，随线路启停生效；弹窗关闭或提交成功即销毁服务与口令。**「本机直连 A / B」零配置，长按不弹「线路设置」、无地址可填**。面板行与界面文案不显示接口地址。

**播放桥接与站点注册（明确 `{url, headers}` 如何进入统一播放链路）**
- 预览线路条目由 `ShortDramaRoute` 映射为 `MediaItem` 本地条目（`id = "sl:<lineKey>|<b64url(remoteId)>"`，只写 `MetadataStore` 本地条目、不进豆瓣索引与 `contest`、不参与自动选源），其 `Episode` 携带 `tvBoxSiteKey = "shortline:<lineKey>"`、`tvBoxPlayFlag = ""`、`tvBoxRawId = "<b64url(remoteId)>|<episode>"`。
- `TvBoxManager.loadActiveConfig()` 在生效 `TvBoxConfig.sites` 中运行时并入四条内置 `TvBoxSite`（`key = "shortline:local-a"` / `"shortline:local-b"` / `"shortline:gateway"` / `"shortline:cloud"`、`manualOnly = true`、`searchable = false`、无 JAR）；`TvBoxManager.play(site, flag, id)` 对 `shortline:` 前缀前置分流到 `ShortLinePlayBridge.play(lineKey, rawId)`，其余仍走原 `TvBoxSpiderRuntime`，不改 `TvBoxSpiderRuntime` 与 `PlayerScreen`。
- `ShortLinePlayBridge` 解析 `rawId` → 按 `lineKey` 选择 `ShortLineSource` 实现（`local-a` 走 `ShortLineLocalKernel`、`local-b` 走 `ShortLineLocalSdk`、`gateway` / `cloud` 走 `{baseUrl}/play?id=<remoteId>&episode=<episode>`）→ 校验明文直链后返回 `TvBoxPlayResult(url, format, headers)`；其中 `headers` 由 `PlaybackService.probe()` 经 `source.mediaHeaders` 原样透传到 `probeMedia` 与最终播放请求，不丢鉴权头。
- 因此播放链路仍严格为 `nav.openPlayer(item.id, episode, episodeKey)` → `PlayerScreen` → `PlaybackService` → `customRoutes.play()`，选集 / 进度 / 下一集 / 历史状态机与基础内容完全一致。
- **S0 技术验证门槛（2026-12-27 已在独立验证工程 `shortdrama-verify/` 完成模拟器验证，见下）**：先在最小 APK 上验证 `node-bridge` + `node-runtime` 在 Android 的运行兼容性、包体增量与常驻内存；若 A 受阻，由 B 独立承担内置能力，互备链自动降级为 `local-b → gateway → cloud`，不影响交付。

**可播性边界**
- 技术预览线路**只接入 master `PlayerScreen` 可直接播放的明文 HTTP(S) 直链（标准 MP4 / HLS）**；加密流必须在 A 内核或 B 本机代理内完成解密与剥 CENC 信令后才交给播放器，不为技术预览线路增加独立播放器或绕开播放链路的分支。
- 探测阶段对 `play` 返回值做可播性校验：以 `search` 首条结果的 `id` 加 `episode=1` 调 `play`，返回非明文直链、需解密或播放器不支持的编码时，判该线路「暂不可用」并尝试互备下一条，不弹错误提示。
- ByteVC2 / VVC 分集（2026-12-27 实测《异域新序》第 1、110 集）：A 有 ffmpeg 时把 VVC 转 H.264 后输出（桌面实测首播转码 125s、输出 720p H.264 约 58MB，电视场景不可用）；无 ffmpeg 时 `/stream` 返 `415 BVC2_ONLY`、`/transcode/start` 返 `NO_FFMPEG` → 判该集不可播、跳过顺延（内容级失败，不计线路级）；B 的 `openhongguo` 对同一集仍解析出 360p~1080p 五档 `bytevc1`（HEVC）流，本机解密后为 `hvc1 + mp4a` 可直接播放，**VVC 集无需跳过**。
- 技术预览线路只作为内容来源切换，不改变播放页、播放服务、选集与历史状态机。

**探测、自动互备与入口自动隐藏（`ShortLineProbe` + `ShortLineAutoFailover`）**

**A. 互备链构建与线路状态**
- 全序固定为 `L = [local-a, local-b, gateway, cloud]`；`preferredLineKey` 记录**用户最后一次手动选中的红果线路**（默认 `local-a`），自动切换绝不改写它。
- 互备链按起点环序轮转一周：`chain = rotate(L, preferredLineKey)`，即 `[preferredLineKey] + L 中其后线路 + L 中其前线路`，最多 4 条、不重复。因此默认起点 `local-a` 时链为 `local-a → local-b → gateway → cloud`；若用户手选 `gateway`，链为 `gateway → cloud → local-a → local-b`，任一起点都有备用。
- 入链过滤：未配置地址的 `gateway` / `cloud` 不入链（面板标「未配置」）；S0 验证未通过的 A 不注册 `shortline:local-a` 站点、不入链，链自动降级为 `local-b → gateway → cloud`。A/B 零配置恒入链，进短剧 TAB 即自动探测。
- 每条线路维护独立状态机 `UNCONFIGURED → PROBING → ACTIVE / STANDBY / UNAVAILABLE`，并维护全局 `activeLineKey`（链内第一条探测通过的线路）。面板状态：生效线路「使用中」、其余通过线路「备用」、探测中「检测中」、退避中「暂不可用」、自建未填地址「未配置」。

**B. 探测调度**
- 触发时机：① 进入短剧 TAB；② 用户手动切换红果线路；③ 30 分钟探测缓存过期；④ 线路退避到期；⑤ 自建线路地址变更；⑥ A/B 本机服务重启。
- 探测三连（统一走 `ShortLineSource`，带超时）：`probe`（8s）→ `search`（8s）→ 取 `search` 首条 `id` 与 `episode=1` 调 `play`（12s）做明文可播性校验（HTTP(S) 直链、标准 MP4/HLS、无加密信令、播放器支持编码）。
- 按 `chain` 顺序**串行**探测：命中第一条通过即设 `ACTIVE`、停止后续探测（后续备用保留缓存态，需要时再探，避免无谓消耗匿名设备配额）；结果按线路独立缓存 30 分钟，自建线路缓存键含 `baseUrl` 指纹，改地址即失效。
- 单飞控制：同一时刻只允许一个探测协程，重复触发合入进行中的任务；离开短剧 TAB 或 App 进后台取消未完成探测。探测期间海报墙沿用当前生效线路数据不闪空，面板显示「检测中」。

**C. 失败分类与计数**
| 类别 | 明细 | 是否计入线路级连续失败 |
|---|---|---|
| 线路级失败 | `probe` / `search` / `play` 超时或连接失败、5xx、签名/匿名设备身份失效、探测返回加密或非明文不可播流、A 内核启动失败或进程崩溃、B 本机解密代理启动失败、起播期 `ShortLinePlayBridge` 返回连接失败/超时/5xx/设备配额耗尽/签名失效 | **计入** |
| 内容级失败 | 单条内容 404 / 下架 / 取流失败、VVC 等单集编码不支持（A 线路无 ffmpeg 时 `415 BVC2_ONLY` 跳过该集顺延；B 线路可解析出 bytevc1 流，不触发）、播放器解码失败但流本身合法、用户主动退出播放 | **不计入** |
| 全局与配置态 | 整机无网络（全局网络失败暂停探测、不计数）、自建线路「未配置」 | **不计入** |

- 每条线路独立计 `consecutiveFailures`，任一次探测或取流成功即清零；累计 **3 次线路级失败** → 标「暂不可用」，写入退避 `backoff = min(2^(n-1) × 60s, 30min)`（`n` 为该线路连续进入「暂不可用」的次数）。
- 失败次数与退避到期时间戳持久化在本机 `SharedPreferences`，重启 App 不清零、不对已挂线路无限重试；退避到期后自动重探一次，仍失败则退避翻倍，成功即清零并恢复。

**D. 切换触发点（三处，边界清晰）**
1. **探测期切换**：链首线路探测失败或处于退避期 → 按 `chain` 顺延探测下一条；链内第一条通过的成为 `activeLineKey`，其余通过线路标「备用」。
2. **起播期切换（核心，对播放层透明）**：`ShortLinePlayBridge` 以 `activeLineKey` 发起 `play`；若当次返回线路级错误、或该线路已标「暂不可用」，按 `chain` 顺序依次尝试下一条通过/可探测线路，始终用**同一个 `remoteId + episode`**，每条线路最多试一次，成功即返回 `TvBoxPlayResult(url, format, headers)` 给 `PlaybackService`。整个过程在**同一次 `nav.openPlayer` 调用内完成**，不二次进入播放页、不弹错误提示。全链试完仍失败才剔除该内容、顺延同线路下一条；全链无可播内容才回退基础内容（与 §4.6「单条资源级顺延、全局失败中止」语义一致）。
3. **播放中失败**：**不做播放页内跨线路热切源**，保证 `PlayerScreen` 与 `PlaybackService` 零改动。播放中的媒体错误由播放器既有重试处理；若同时判定为线路级失败则计入该线路并返回短剧页后生效，下次起播自动走备用线路。

**E. 内容 ID 与线路解耦（切备用不丢进度）**
- `MediaItem.id = "sl:<originLineKey>|<b64url(remoteId)>"` 中的 `originLineKey` 只标识海报墙首次来自哪条线路，**不决定取流线路**；`remoteId` 是跨 A/B/自建线路稳定的红果内容业务键。
- `ShortLinePlayBridge.play(originLineKey, rawId)` 一律以 `ShortLineAutoFailover.activeLineKey()` 选择 `ShortLineSource`，忽略 `originLineKey`；选集、进度、历史、收藏以 `remoteId` 聚合，切备用后进度连续、历史不重复、无需重写 `MediaItem` 或 `MetadataStore`。

**F. 恢复、回切与用户偏好**
- 自动切换只改 `activeLineKey`，不改 `preferredLineKey`；`UNAVAILABLE` 线路退避到期探测通过后恢复为 `STANDBY`、失败计数清零，**不打断在播、不重载海报墙**。
- 下一次起播时，若 `preferredLineKey` 已恢复可用，则按用户偏好回切到首选线路，仍以同一 `remoteId + episode` 起播（进度按 E 连续）。
- 用户在 S15 面板 OK 手选某条红果线路（「未配置」不可选）→ 立即改写 `preferredLineKey`、以其为链首重算链并触发探测；探测通过即生效并替换海报墙，探测失败按 `chain` 顺延；手动选择始终优先于自动状态。自建线路扫码提交新地址后清该线路缓存、失败计数与退避并立即重探，通过且用户偏好指向它则回切。

**G. 入口显隐、焦点与可观测性**
- 「红果」筛选标签在链内任一线路为 `ACTIVE` 时显示（只写「红果」，不显示线路名）；**只有全链不可用/未配置**时才隐藏标签并静默回退基础内容「内置短剧源」，不弹错误提示、不展示接口地址或失败原因，退避到期自动重探、恢复即重新显示标签与红果海报墙。
- 自动切换只更新 S15 面板状态与 `activeLineKey`，不夺焦点、不重载海报墙、不跳筛选；切换线路后焦点留在「线路 ›」、海报墙不位移、筛选条件保留；返回键先关线路面板，再按 TAB 返回逻辑。
- 仅本地日志：`chain` / `activeLineKey` / `attemptIndex` / `lineKey` / `failureClass` / `durationMs`，不上传、不进界面。

**页面与交互**
- 顶部一级 TAB：`首页 / 频道 / 短剧 / 直播 / 我的`，「短剧」选中态琥珀高亮，右侧账号状态「● 夸克已连接」。
- 筛选行：`全部 / 热播 / 最新 / 已转存` + 条件显示的「红果」标签（互备链任一线路探测通过即显示），右侧「线路 ›」「搜索 ›」；切换筛选不换页、焦点不跳到海报墙。
- 线路面板（S15）：分「基础内容」「技术预览 · 红果」两组，每行显示线路名称、一句用途说明与「使用中 / 备用 / 检测中 / 暂不可用 / 未配置」状态；OK 切换、长按「家庭网关 / 云端线路」行弹出「线路设置」二维码（手机填地址，电视不设输入框，只显示「已配置 / 未配置」；本机直连 A / B 长按无配置动作）、返回关闭。
- 入口显隐对比（S15）：互备链任一线路探测通过显示「红果」标签，当前线路失效自动切备用线路；全链不可用才隐藏标签、不弹错误提示、间隔后自动重试。
- 内容区：6 列 2:3 竖版海报墙，卡片元信息只显示集数与「已转存」角标，不显示「有效」「4K」等冗余徽章。
- 按键：上/下/左/右切卡与选线路；OK 播放（已转存直接播，未转存按当前线路播放，命中夸克公开分享则走转存并播放）；菜单键＝查看详情 / 加入收藏；返回键先回筛选行、再按退出 TAB。
- 文案口径同 §4.11.4「界面文案基线」：只放帮用户操作与判断的信息，不出现接口地址、代码名与自评口号。

**S0 验证结论（2026-12-27，独立验证工程 `shortdrama-verify/`，未改 PandaTv 代码）**

| 项 | 环境 | 结果 | 关键数据 |
|---|---|---|---|
| 验证 1 · A `hongguo-web` + `node-bridge` | API 31 x86_64 模拟器（系统自带 ARM 转译层） | **PASS** | `node v24.22.1 / arch arm64` 起 `127.0.0.1:18080`；`/health` 就绪、`search` 返回真实剧目、`episodes` 64 集、`/stream?vid=` 返回 `206 video/mp4` 131072B（`Content-Range: bytes 0-131071/5886219`）、`ftypisom + moov`、无 `senc/tenc/pssh`；`/transcode/start` 返回 `NO_FFMPEG`。debug APK 81MB（`libnode.so` 81.5MB 未压缩），空跑 TOTAL PSS≈367MB（含模拟器转译开销）。 |
| 验证 2 · B `openhongguo` + Kotlin 解密代理 | API 31 x86_64 模拟器（原生，非转译） | **PASS** | `search("闪婚")` 5 条 820 集 → `resolvePlayback`：`protected=true`、360p~1080p `bytevc1 (hvc1) cenc-aes-ctr`、`contentKey` 16 字节；`Mp4Cenc` 解密 3583 视频 + 6175 音频样本 3.79s → 2,839,441B `hvc1 + mp4a`、`ftyp` 正常、`senc/tenc/pssh` 全 0；`LocalRangeServer` 代理后 `MediaPlayer` `duration=143338ms`、播 4s `position=3176ms`、`playing=true`。APK 33MB（4 ABI），TOTAL PSS≈78MB。 |
| 验证 3 · ByteVC2 / VVC 分集（A / B 对照） | 桌面端全量抽样 + 本地内核 / `openhongguo` 实测 | **PASS（找到样本）** | 扫描：全频道 90 部（每部首 / 中 / 尾 4 集，360 次）+「最新上架」翻页 / 今日上新 / 榜单再扩 330 部（首尾 2 集，660 次），共 420 部 1020 次 `/video_url`，命中唯一一部 ByteVC2 剧《异域新序》（`7712033187060255768`）第 1、110 集（均仅 1080p `bytevc2`）。**A**：有 ffmpeg（桌面）→ 自动转码 H.264 720p 58MB、首播耗时 **125s**、缓存命中即秒开；无 ffmpeg（≈ Android 内环境）→ `/stream` 返 `415 BVC2_ONLY`、`/transcode/start` 返 `NO_FFMPEG`。**B**：`openhongguo` 对同两集仍给出 5 档 `bytevc1`（360p 10.7MB ~ 1080p 25.9MB、`cenc-aes-ctr`、`protected=true`、有 `contentKey`）；360p 解密 7106 视频 + 5104 音频样本 → `hevc Main 640x360 + aac`、`senc/tenc/pssh` 全 0、ffmpeg 全量解码 rc=0。**结论：B 覆盖 VVC 集无需跳过；A 无 ffmpeg 时按「内容级失败」跳过顺延。** |
| 真机 arm64 复验 | Android TV `192.168.31.154:5555` | **待做** | 电视 ADB 当前不可达（`192.168.31.154:5555` Connection refused、`127.0.0.1:15555` offline）；恢复后按同两套验证工程各跑一次（装机 → 起服务 → `search`/`episodes`/`stream` → 起播）。 |

实现备注（S4 落地直接采用）：
- A：`node-bridge` 以 `require()` 加载入口，而 `hongguo-web` `main.js` 仅在 `require.main === module` 时自启 → assets `node-bridge/` 下加 `boot-server.js` 显式 `require('./server/src/main.js').main([])`，`appEntry` 指向它；重装 APK 后旧载荷带就绪标记不会覆盖，需 `pm clear` 再装。`hongguo-web` 打包剔除 `stream-cache`（约 508KB）。
- 模拟器：Intel 宿主机上 emulator 拒绝 arm64 镜像，只能用 x86_64 镜像 + 系统自带 ARM 转译层；**API 30 镜像在 `video_url` 阶段被 `ndk_translation: Undefined instruction` 打挂，API 31 正常**。以上均为模拟器结论，不等于真机表现。
- B：`openhongguo` 解出的是 HEVC(`hvc1`)，`resolvePlayback` 在 `protected=true` 时 `contentKey` 正常返回（`contentKeyError=null`），本地计算、无第三方服务依赖；`Mp4Cenc` 为整文件内存版解密（stsz/stsc/stco 算样本偏移、senc 8 字节 IV 放 AES-CTR 高 64 位、剥 senc/saio/saiz/sinf、`encv→hvc1` / `enca→mp4a`、逐级修盒尺寸与 stco 偏移），落地时改为「整集解密 + 预取」适配电视内存。

**S4 落地进度（2026-12-28，分支 `feat/s0-quark-baseline` 本地提交 `fd8c0b3` + `a95f8e2`，未 push）**
- 线路框架与契约、四端点客户端、互备状态机、`ShortLinePlayBridge` 见 §4.13 所列文件（`app/panda/tv/shortline/`）；`TvBoxManager` 注册 `shortline:local-a / local-b` 并前置分流 `play`。
- 内置 A：`ShortLineLocalKernel`（`NodeRuntime` 进程内加载 assets `node-bridge/` 的 `hongguo-web`；`PORT=18080`、`BIND_HOST=127.0.0.1`；`/health` 就绪后 `/api-key`、`/search`、`/episodes`、`/stream` 先 `Range: bytes=0-1` 探活）→ 经 `ShortLineLocalMediaServer` `/proxy?t=` 转发。`node-runtime` 仅 `arm64-v8a`，`abiFilters` 保持 `arm64-v8a / armeabi-v7a`。
- 内置 B：`ShortLineLocalSdk`（`OpenhongguoClient` + `ShortLineSdkPicker`「720p 优先的非 hls/dash 流」；明文直用 `stream.url`，加密流整集下载 → `ShortLineCenc.decryptAndStrip` → 缓存 MP4（`.part` 原子改名，单集上限 120MB，缓存上限 1.5GB LRU 清理））→ 本机 `ShortLineLocalMediaServer` 按 Range 206 输出。
- 短剧 TAB（`ShortDramaScreen`）：顶栏插入「短剧」；6 列海报墙、`红果` 筛选、`线路 ›` 面板（基础内容三行暂不可用占位 + 红果四线路行状态文本、确认键 `selectPreferred` 并重探、长按网关/云端提示）；卡片确认键 `nav.openPlayer("sl:…")`。
- 播放层改动：`ShortDramaRoute.candidate` 在 `PlaybackService.candidates()` 最前分支返回；`probe()` 对 `127.0.0.1:<port>/proxy` 本机代理直接返回 `Reached(Playback(url, format="mp4"))`；`PublicNetwork.isLoopbackProxy` / `openLoopbackProxy` + `PandaMediaDataSource` 仅对精确回环代理形态绕过公网校验（不经 DNS 校验与预热缓存，Range 原样透传）；`MainActivity.openPlayer` 与 `PlayerScreen` 对 `sl:` 条目改用空 `WorkHints()`（不再调用 `douban.workHints`）。
- 模拟器验证（Pixel_API_31，验证包临时加 `x86_64` 后已还原）：A 因模拟器无 `libnode_bridge.so` 不可用（真机 arm64 不受影响）；B `probe line=local-b ok` → 海报墙 6 卡 → 线路面板显示 A 备用 / B 使用中 / 网关、云端未配置 → 手选 A 失败自动回落 B 并重载 → 首卡起播 `play line=local-b ok` → 播放页画面推进（字幕出现）、下一集预取成功。证据 `PandaTv/evidence/s4/`。
- 未完成：网关/云端扫码配置二维码（`POST /line-config`）、三条基础内容线路（依赖 S2）、A 真机 arm64 复验、真实 `saveShare` 实测。

**S2 落地进度（2026-12-28，本地提交 `42370ff` + `e2fea34`，未 push）**
- 数据层：`tvbox/ShareSearch.kt`（`MediaHit`、`ShareSearchSource`、`WpzSouSearch`、`ShareHitParser`、`ShareHitSort` 综合/最新/体积、`QuarkShareLinkParser`）；`tvbox/QuarkNameNormalizer.kt`（转存顶层名清洗 + 年份，`saveQuarkShare` 成功后 best-effort `rename`，记录 `savedName` 同步更新）；插件新操作 `sharePreview`（只读预览公开分享，不转存）/ `rename` / `remove`（`QuarkClient` + `Quark.action`）。
- `TvBoxManager`：`shareSearch`、`quarkSharePreview`、`quarkRename`、`quarkRemove`、`quarkList`、`transferRecords`（过滤 `savedAt=0` 定位记录）、`rememberQuarkLocal`（目录点播写 `ql:` 定位记录）、`transferShare(shareId,pwd,title)` → `ShareTransfer(item=ql:<hash>, record)`、`localQuarkItemId`、`quarkDefaultSource`（默认夸克路由）。
- 播放链路：`PlaybackService.candidates()` 未手选源且 `quarkDefaultSource(item) != null` 时默认 `from=tvbox:quark`（缓存键带 `|m:`，不进自动候选缓存）；`sources()` 无手选/无按片偏好时当前源显示夸克；`ql:` 本地条目经 `DoubanDataSource.localItem/putLocalItem`（MetadataStore 持久化）解析，`openPlayer` 与 `PlayerScreen.workHintsOf` 对本地条目返回空 `WorkHints()`（不再触发豆瓣 ID 校验）。
- UI：详情页「网盘源」pill → `DetailQuarkPanel`（已转存首行「我的网盘 · 已转存」确认键直接 `openPlayer`；无记录则列出公开分享，确认键转存并播放，菜单键只读预览后确认才转存；未登录引导去云盘页扫码；返回键先关预览/面板）；搜索页 header「影视 / 网盘分享」模式切换（`submit` 走 `openSearchResults(term, share=true)`，不新增独立入口路由）；`ShareResultsScreen`（排序 综合/最新/体积、4 列海报卡、清洗片名+年份回查豆瓣海报 best-effort 回填、未命中渐变底片名兜底、确认键转存并播放、菜单键只读预览、错误三段式 + 重试/换关键词/去登录）；顶栏 搜索 / **我的夸克** / 设置，`MyQuarkScreen` 左栏 最近观看 / 已转存记录 / 我的网盘目录树（懒加载展开），右栏 最近观看海报墙（`ql:` 历史 + 进度）、转存管理列表（菜单键删除记录并删网盘顶层）、目录子项（面包屑、目录进入、视频按 fid 定位播放，>4 层/非视频不展示）。
- 单测：`ShareSearchTest` 6 条（解析去重排序、排序三态、链接/提取码解析、名称清洗与改名判定）；全量 413 条通过；APK 59,717,281 B。
- 未完成：添加分享扫码提交（一次性配对服务 + 手机端三态）、已转存容量上限 50 条与 FIFO 清理、目录/记录单条重命名 UI、同片多版本折叠（S3）、批量选择与移动（S3）、同目录版本切换与真实清晰度档位（S3）、短剧三条基础内容线路、模拟器/真机 S2 全链路实测（详情面板、分享搜索、我的夸克点播）。

---

## 5. 安全与授权边界

| JAR | 来源 | 审批 | 凭证共享 | 风险 |
|---|---|---|---|---|
| `asset://quark-spider.jar` | 本仓库自研，随 App 打包 | 视同已批准（SHA-256 校验） | `shareCloud=true`（仅给本插件） | 等同 App 本体 |
| 第三方 `spider.jar` | 用户导入的线路配置 | 人工 review + SHA-256 锁定 | 默认 `false`，用户显式勾选才开 | 同 UID 进程、可下发原生可执行（如实测 `Pizazz/pvideo-armeabi-v7a`、`LoadNiMa`）；撤销即卸载并清凭证 |

设计约束：**绝不把夸克凭证交给第三方 spider**；内置插件凭证同步只走 `SpiderContext.syncCloud`；第三方插件授权与夸克功能完全解耦，不授权第三方不影响夸克直读。

---

## 6. 实施分期（每期可编译、可装机验证）

**执行起点与节奏**：从 `master` `58c908d`（v1.2.19）新开分支重做，按 `S0 → S4` 分阶段交付；每阶段结束均保持可编译、可装机验证，并附真机证据，不一次性堆完全部改动。

| 阶段 | 内容 | 验收 |
|---|---|---|
| **S0 插件基线** | 从 `master 58c908d`（v1.2.19）建分支；搬入纯 Kotlin 夸克客户端 + `tv/quark-spider`；`asset://` 内置 JAR 加载；注册 `manualOnly` 源；凭证注入；`pluginCallTimeoutMs` | 插件进程起来；`detail(quark, own:...)` / `play(quark, ...)` 返回 m3u8；线路面板出现「夸克网盘」 |
| **S1 转存与快路径** | `QuarkSaveLayout`（`ROOT_DIR = "PandaTV转存"` + 旧 Padas 只读兼容）/ `QuarkTransferStore` / `QuarkOwnLookup`；`searchCustomRouteCandidates` 快路径 + 二次匹配回退；统一 `saveToPandaTV` | 播放页手选夸克 ≤10s 起播；详情转存落 `PandaTV转存/电影` 且重进恢复「已转存」 |
| **S2 UI 入口收敛** | 详情页两 tab（无站点探测）；公开分享排序 + `QuarkShareFallback` 自动顺延；搜索页「影视 / 网盘分享」模式切换（首页「搜索」进入后页内切「网盘分享」，首页顶栏「我的夸克」直达目录树）+ 与 v1.2.19 影视结果页完全同构的 filters + featured + 横向结果卡（两模式共用 `buildFilters()` / `featuredTitle()` / `buildGrid()`；`网盘分享` 用 `QuarkShareFilter` 过滤 + `QuarkPosterResolver` 海报映射，OK 转存播放 / 菜单键只读预览）+ 只读预览弹层；「我的夸克」左栏固定视图区「最近观看 / 已转存记录」+ 纯目录多级树（`QuarkDirTree`），右栏三态一屏一件事：最近观看整屏海报墙（S11）、已转存记录＝转存管理整屏（S10）、目录 6 列 2:3 海报墙（S4，复用 `QuarkPosterResolver` + `Theme.MediaCardView`，海报/列表切换）；已转存默认夸克（`QuarkDefaultRoute` + `preferredLineFor`）；「我的夸克」以 `ql:` 本地条目入统一 `openPlayer`、多级树单条重命名；转存后 best-effort 规范化顶层名称（`QuarkNameNormalizer` + `QuarkShareKit.renameFile`）；`MetadataStore` 扩展；§4.11.1–4.11.5 补充（添加分享扫码提交链接 + 一次性短期配对服务：弹窗开才启、关闭即销毁、不常驻不中转、最近观看、转存历史与容量上限、排序悬浮层、空态与错误三段式、焦点与返回规范、续播告知） | 各入口都能起播；第 1 条失效自动顺延至可用项、登录/网络错立即中止；两种搜索模式结果不混排、切换保词；网盘分享与影视结果页同构（filters 行 `综合 / 最新 / 体积` + featured 大图 + 横向结果卡，命中豆瓣显示海报、未命中渐变底+片名兜底），OK 可直接「转存并播放」并起播，菜单键可「预览内容」只读先看（无 `saveShare` / 无转存记录）再确认转存，返回后焦点回到原卡；目录树≥4 级展开/折叠、面包屑可点跳转；「我的夸克」右栏默认 6 列 2:3 海报墙（命中豆瓣显示真实竖版海报、未命中渐变底+片名兜底，无剧照拉伸），可切「列表」视图，OK 直接播放、菜单键操作；有已转存时详情页与播放页默认夸克、手动切源后不抢回；历史/继续观看/弹幕/选集/下一集正常；添加分享走 S8 只读预览且未确认前无 `saveShare`；左栏固定视图区常驻、选中任一目录后可一步回最近观看，转存记录与转存管理合并在「已转存记录」整屏，超容量先提示且删除只清记录在案目录；空态与错误给三段式与可聚焦动作；S4 目录页排序悬浮层不推走海报墙、S7 filters 行切换结果列表不位移；全仓无旧分支播放桥接代码与专属字段 |
| **S3 通用能力** | `episodePlan` 分组、同目录版本切换、真实清晰度档位展示、OSD 与失败态打磨；§4.11.3 同片多版本折叠（默认关闭）+ §4.11.6 批量选择与真实清晰度档位 | 同片折叠开关默认关闭、OK 主动作不变；多选只提供删除/移动且二次确认；线路面板显示夸克 `resolution` 映射档位；真机矩阵全过（§8）；`assembleDebug` + `testDebugUnitTest` 通过 |
| **S4 短剧 TAB 与多线路技术预览** | 首页一级 TAB 扩为 `首页 / 频道 / 短剧 / 直播 / 我的`；短剧页筛选行 +「线路 ›」+ 条件显示「红果」标签，6 列 2:3 海报墙（S14）；统一最小协议契约（§4.12 `probe` / `search` / `detail` / `play` 与 `ShortLineSource` 三种实现）、自建线路地址手机扫码配置（长按「家庭网关 / 云端线路」行弹二维码 → `POST /line-config` 本机保存）、`shortline:local-a` / `local-b` / `gateway` / `cloud` 四条内置站点注册与 `ShortLinePlayBridge` 播放桥接、探测与互备（`ShortLineProbe` + `ShortLineAutoFailover`：环序互备链、状态机、单飞串行探测与 30 分钟缓存、线路级/内容级失败分类、连续 3 次失败退避、起播期同 `remoteId` 静默重试、偏好回切、全链不可用才隐藏、明文可播性校验）；一期双内置全落地：A 为 `hongguo-web` 内核 + `node-bridge` / `node-runtime`（S0 已于 `shortdrama-verify/` 在模拟器验证通过，真机 arm64 待复验），B 为 `openhongguo` AAR + Kotlin 本机解密代理，均零配置（S15） | 7 条来源在 S15 可切换，基础内容 3 条直接可用；红果四条按 `chain = rotate([local-a, local-b, gateway, cloud], preferredLineKey)` 环序互备（自建仅已配置才入链），任一通过显示「红果」标签，全链不可用才隐藏且不弹错误提示；A / B 进短剧 TAB 即自动探测、无需扫码或配置地址；加密流在本机内核/代理内解密剥信令后才交播放器，只输出明文 MP4/HLS 直链；切换线路保留筛选与焦点、海报墙不位移；自建线路地址仅本机保存、界面不显示地址；`assembleDebug` + `testDebugUnitTest` 通过 |

---

## 7. 文件清单与旧分支移植对照

**从 `feature/quark-as-source` 直接搬（纯逻辑，基本不改）**
`tv/quark-spider/…/QuarkClient.kt`、`QuarkOwnLookup.kt`、`QuarkSaveLayout.kt`（`ROOT_DIR` 改 `PandaTV转存`）、`QuarkTransferStore.kt`、`QuarkEpisodeParser.kt`、`QuarkPlayPrepare.kt`、`QuarkPlaybackMapper.kt`、`QuarkSavedLocator.kt`、`QuarkVideoFilter.kt`、`PanSouSearch.kt`、对应单测、`resources/community/` 体检工具与清单。

**新增**
`QuarkShareFallback.kt` + 单测（公开分享失败分类与顺延决策，见 §4.6）；`QuarkDirTree.kt` + 单测（多级目录树节点状态、可见序列、展开/折叠与焦点移动，见 §4.7）；`QuarkDefaultRoute.kt` + 单测（已转存默认夸克判定，见 §4.8）；`QuarkNameNormalizer.kt` + 单测（标准片名生成与非法字符/长度清洗，见 §4.10）；`QuarkPosterResolver.kt` + 单测（分享标题与网盘文件名清洗片名+年份、豆瓣索引 80 分阈值与年份一致/歧义判定、缓存，§4.7 与 §4.9 共用）；`QuarkShareLinkParser.kt` + 单测（分享链接/提取码解析与 shareId 校验，§4.11.1）；`QuarkShareFilter.kt` + 单测（公开分享有效性过滤，详情页与搜索结果页共用，§4.9）；`QuarkTransferGuard.kt` + 单测（转存条数上限与 FIFO 清理候选决策，§4.11.2）；`SharePairingService.kt` + 单测（一次性口令生成、局域网短期服务生命周期、`POST /share-link` 与 `POST /line-config` 两类提交校验、关闭即销毁，§4.11.1 与 §4.12 共用）；`ShortDramaRoute.kt` + 单测（三条基础线路单选互斥取数、已转存优先排序、预览条目 `sl:` 本地 `MediaItem` 映射，§4.12）、`ShortLineProtocol.kt` + 单测（`ShortLineSource` 接口与 `probe` / `search` / `detail` / `play` 契约解析、字段映射）、`ShortLineLocalKernel.kt` + 单测（`shortline:local-a` 内置 `hongguo-web` 内核 + `nodejs-mobile` 本机服务生命周期、四端点映射、明文 MP4 206 输出，无账号凭据，§4.12）、`ShortLineLocalSdk.kt` + 单测（`shortline:local-b` 内置 `openhongguo` AAR 取流与 `contentKey` 派生、Kotlin Range AES-CTR 解密与剥 CENC 信令代理、明文 MP4 206 输出，§4.12）、`ShortLineConfigStore.kt`（自建线路地址本机保存）、`ShortLinePlayBridge.kt` + 单测（按 `lineKey` 选 `ShortLineSource`、`rawId` 解析、`play` 明文直链与 `headers` 映射到 `TvBoxPlayResult`，§4.12）、`ShortLineProbe.kt` + 单测（30 分钟缓存、明文直链可播性校验、指数退避）、`ShortLineAutoFailover.kt` + 单测（按 `preferredLineKey` 环序构建互备链与自建未配置过滤、线路状态机、线路级/内容级/全局失败分类与连续 3 次计数、指数退避持久化、起播期按 `chain` 以同一 `remoteId + episode` 静默重试、全链不可用回退、退避到期恢复与偏好回切、自动切换不改 `preferredLineKey`，§4.12）。

**在 master 上小改**
`SpiderJarTrust.kt`（复用现有 `Approval` / `approve` / `cacheJar`，新增 `assetPayload` 批准）、`TvBoxSpiderRuntime.kt`（按源判定替换 `SEARCH_PLUGIN_TIMEOUT_MS` / `PLAY_PLUGIN_TIMEOUT_MS` 两处传参）、`TvBoxModels.kt`（`manualOnly`）、`TvBoxManager.kt`（内置夸克源注册 + 生效 config 并入 `shortline:local-a` / `local-b` / `gateway` / `cloud` 四条内置站点且 `manualOnly=true/searchable=false`，`play()` 对 `shortline:` 前缀分流到 `ShortLinePlayBridge`）、`PlaybackService.kt`（manualOnly 放行 + 快路径 + 二次匹配回退 + `preferredLineFor` 默认夸克；`probe()` 已透传 `TvBoxPlayResult.headers`，无需改动）、`DetailScreen.kt`（两 tab + 夸克资源区 + 自动顺延状态渲染 + 已转存默认选中）、`Screen.kt`（Navigator `openSearchResults(query, mode)` 透传）、`SearchScreen.kt`（输入页 `影视 / 网盘分享` 模式切换行 + 透传 mode）、`SearchResultsScreen.kt`（两模式共用 `buildFilters()` / `featuredTitle()` / `buildGrid()`；`网盘分享` 换数据源与 `saveToPandaTV` 顺延 + 只读预览 / 空态动作，`影视` 保持 v1.2.19 原版）、`MainActivity.kt` / `CloudDriveScreen.kt`（在现有 `搜索 / 设置` 间插入「我的夸克」，首页顶栏为「搜索 / 我的夸克 / 设置」，「搜索」进 `SearchScreen` 后页内切「网盘分享」，「我的夸克」直达 `MyQuarkScreen`）、`MyQuarkScreen.kt`（左栏顶部固定视图区「最近观看 / 已转存记录」+ 纯目录多级树与面包屑可点跳转，树尾不挂动作行；右栏三态一屏一件事：最近观看整屏海报墙 S11、已转存记录＝转存管理整屏 S10（页头右上「+ 添加分享」弹窗只保留二维码扫码提交链接并复用 S8 预览 + 容量条 + 历史表 + 重命名 / 删除 / 重新转存 / 批量选择）、目录海报墙 S4）、`QuarkShareKit.kt`（`renameFile` 串行改名）、`MetadataStore.kt`（本地条目）、`MainActivity.kt`（首页一级 TAB 扩为 `首页 / 频道 / 短剧 / 直播 / 我的`）、`ShortDramaScreen.kt`（短剧海报墙 + 筛选行 + 线路面板 S15，长按「家庭网关 / 云端线路」行弹出「线路设置」一次性二维码，手机填地址并复用 `SharePairingService.POST /line-config`；「本机直连 A / B」长按无配置动作）、`MERGE-UPSTREAM.md`（改动点清单）。

**彻底丢弃（不要移植）**
`PlayerScreen` 上所有绕开 `PlaybackService` 的分支及其专属字段、`surrogateItem` / `db-` 替身生成、`DanmuView.load(meta)` 补丁、`Screen.kt` / `MainActivity.kt` 的 11 参 `openPlayer` 重载、不引入 `DetailSourceHub` 等旧分支专属类与站点懒探测、旧分支专属的版本面板处理、`ShareSearchScreen.kt` 独立页与「分享搜索页存根目录」逻辑、旧版播放桥接方案文档。

---

## 8. 真机验收清单（每条给可观测信号）

| # | 场景 | 通过信号 |
|---|---|---|
| 1 | 详情页「自动选源」 | 日志无 `quark` 搜索/转存；选集与播放正常；无站点探测文案 |
| 2 | 详情页「夸克网盘」恢复已转存并点播 | 显示「已转存 · 默认夸克播放」；`[quark] saved-vod fast-path` → `detail(quark, own:...)` → `play` m3u8；画面起播 |
| 3 | 播放页线路面板手选「夸克网盘」（从其它源切入） | 手动源单次搜索超时 30s（`MANUAL_SOURCE_SEARCH_TIMEOUT_MS`，不再被 9s 目录超时截断）；S0 模拟器登录态实测 search 4.9s + detail 0.3s + play 0.2s ≈ 5.3s 切换成功；面板「夸克网盘 ✓」；若目录名带演员 / 年份前缀（如 `沈腾2023满江红（2023）`）也不静默失败（手动源信任插件命中，不做松匹配二次过滤） |
| 4 | 同目录其它版本文件 / 清晰度 | 面板列出版本项；选中后重新取链、画面与时长变化 |
| 5 | 弹幕 | 顶部有「弹幕」按钮；`[danmu] request done comments>0`；画面可见弹幕 |
| 6 | 选集 / 下一集 / 分组 Tab | 集标签正确；下一集取新直链；加更与正片分组切换正常 |
| 7 | 历史 / 继续观看 / 续播 | 历史页显示该片（含 `ql:` 本地条目）；重进同一集进度命中 |
| 8 | 我的夸克点播 | 匹配到豆瓣走 `db-` 条目，未匹配走 `ql:` 条目；播放链路唯一、无崩 |
| 9 | 未登录夸克 | 不卡自动选源；面板不显示/置灰夸克；手动选给扫码提示 |
| 10 | 第三方插件不授权 | 夸克直读不受影响；第三方线路报「请在线路页确认 TVBox 插件」属预期 |
| 11 | 详情页公开分享第 1 条转存失败 | 卡片显示「已跳过」，自动尝试第 2 条（`MAX_ATTEMPTS = 6`）；成功即停并落 `PandaTV转存/分类`、`nav.openPlayer` 起播；日志仅宿主 `saveToPandaTV` 执行转存并按 `toPdirFid` 调插件 `saveShare`，插件 `playerContent` 不自行转存/判分类；未登录/断网则立即中止不连点 |
| 12 | 目录名正名与旧目录兼容 | 新转存落「PandaTV转存/分类」；网盘已有「Padas转存」时旧记录仍能恢复直读，不新建 Padas 目录 |
| 13 | 我的夸克多级目录树 | 左栏 ≥4 级展开/折叠（+ / −），仅展开时列目录；左/右键收放、上/下遍历可见节点、OK 进入或播放；面包屑任一段可点跳转且树焦点同步 |
| 14 | 已转存默认夸克与覆写 | 有有效转存记录的片子：详情页默认选中「夸克网盘」并显示「已转存 · 默认夸克播放」，从搜索/历史/继续观看进入也默认夸克起播且日志无 `searchOwn` / `saveShare`；手动切到其它源并播放成功后，重进保持用户所选源，不抢回夸克；删掉网盘文件或未登录时回退自动选源 |
| 15 | 搜索页「影视 / 网盘分享」模式切换与双入口 | 首页顶栏为「搜索 / 我的夸克 / 设置」（无「网盘搜片」独立按钮，无搜索页内「我的夸克 ›」下钻）；首页「搜索」进入 `SearchScreen` 输入页后切「网盘分享」，经 `openSearchResults(query, mode)` 透传到 `SearchResultsScreen`，「我的夸克」直达目录树；两模式切换保留关键词、结果不混排、返回重进保持模式；两模式结果页完全同构（filters 行 46dp + featured 大图 248dp + 3 列〔大字号 2 列；有 featured 时 2 列〕横向结果卡，卡高 121dp、左 64×96dp 海报 + 右侧片名与元信息，焦点沿用 v1.2.19 `Theme.focusBox` 3dp 描边 + `focusScale 1.018f`）；网盘分享 filters 为 `综合 / 最新 / 体积`、结果数在 titleRow 右侧（无独立状态条），命中豆瓣显示海报（`QuarkPosterResolver` 80 分阈值 + 年份一致 + 与次名差值 ≥ 10 才采纳，低置信/歧义一律渐变底+片名兜底、不张冠李戴），无「有效」/「4K」徽章行，按标题画质分排序；filters → featured → 网格导航与切卡；OK 主动作一次转存落 `PandaTV转存/分类` 并统一 `openPlayer` 起播、首条失效自动顺延；菜单键次入口只读预览分享内文件清单（含海报缩略图，返回后焦点回原卡）（同样不显示有效性/画质徽章），日志无 `saveShare` / 无 `quark-transfers.json` 写入，失效分享在预览阶段即标「已跳过」并顺延，确认后转存不自动起播且 toast 引导「我的夸克」；「影视」模式无夸克日志 |
| 16 | 转存后规范化命名与手动重命名 | 转存拆字目录后，日志有 `POST /1/clouddrive/file/rename`，网盘顶层目录变为标准片名，`quark-transfers.json` 的 `topFid` 不变、`savedName` 更新、记录 `originalName`；重进详情页与「我的夸克」仍按 fid 直读/选集正常；人为模拟 rename 失败时仍正常起播并提示可手动重命名；「我的夸克」菜单键重命名后当前目录刷新且播放不受影响；文案不出现「防和谐 / 防失效」承诺 |
| 17 | 「我的夸克」海报墙与视图切换 | 右栏默认 6 列 2:3 竖版海报墙（与 S11 最近观看同款卡片与焦点环；S7 网盘分享结果页为 v1.2.19 结果页同构布局）；命中豆瓣显示真实竖版海报、未命中渐变底+片名文字兜底，无剧照拉伸与空白占位；路径行右侧「海报 / 列表」可切，列表视图保留原始文件名与匹配状态；OK 直接 `nav.openPlayer` 起播、菜单键出操作菜单；页头「共 N 个视频 · 仅展示视频」与实际视频数一致 |
| 18 | 添加分享：手机扫码提交链接 | 入口仅在「我的夸克 → 已转存记录」整屏页头右上「+ 添加分享」（左栏目录树无此入口），搜索页「网盘分享」模式无此按钮；电视弹窗里**没有链接输入框**，只有二维码 + 三步提示；手机扫码粘贴 `pan.quark.cn/s/...` 提交后电视进入 S8 只读预览，日志无 `saveShare` / 无 `quark-transfers.json` 写入；确认后才转存到 `PandaTV转存/分类`；手机端三态（S13）：输入链接（自动识别提取码）/ 链接有问题（原因·影响·下一步 + 重新粘贴）/ 已提交到电视（仅表示送达，提示回电视确认，不写网盘）；非法链接与失效分享按「原因 / 影响 / 下一步」呈现、电视端不产生预览或历史；二维码关闭后再次访问失效 |
| 19 | 左栏固定视图 + 右栏三态：最近观看与转存管理 | 打开「我的夸克」默认落在「最近观看」整屏海报墙（S11，按播放时间倒序、带进度角标）；重复播放同一 `ql:` 文件只刷新时间与进度、不新增卡片，同片多版本/多集合并为一张卡（标「N 个版本」，OK 续播最近版本、菜单键弹浮层：切换版本/集数 → 版本列表续播所选并刷新排序、查看详情只读含打开所在目录、从最近观看移除二次确认且不删网盘文件，返回/菜单键关闭回原卡）；左栏顶部「最近观看 / 已转存记录」常驻，选中任一目录后均可一步回到最近观看，返回键退至目录根后焦点自动回到「最近观看」；「已转存记录」整屏即转存管理（S10，容量条 + 转存时间/来源片名/状态，失效项可重转，重命名/删除/批量选择同屏）；达到默认 50 条上限时先提示并引导清理，确认删除后只移除 `QuarkTransferStore` 记录在案的顶层目录，用户自建目录不受影响 |
| 20 | 空态、错误三段式与筛选/排序 | S4 空目录 / S7 无结果 / S8 空分享均给「原因 + 限制 + 下一步」与可聚焦动作；失败卡显示「已跳过 · 原因」并顺延；S7 通过 filters 行直接切换「综合 / 最新 / 体积」，结果列表不位移、返回后焦点保持；S4 点「排序」出悬浮层切换排序时海报墙不位移、返回后焦点保持 |
| 21 | 焦点、返回与续播告知 | 焦点环 + 放大 + 投影生效，禁用项不可聚焦；弹窗默认焦点不落删除/重置；两级返回与播放页返回焦点回原卡；起播 toast「已定位到上次观看位置 00:xx」，首页「继续观看」带进度百分比角标 |
| 22 | 首页「短剧」TAB 与多线路切换 | 一级 TAB 为 `首页 / 频道 / 短剧 / 直播 / 我的`，「短剧」常驻；右侧「线路 ›」可切换 7 条来源且**用户手动单选互斥**（默认「内置短剧源」；基础 3 条 + 红果技术预览 4 条，「本机直连 A / B」均可选、零配置、无「暂未开放」态）；三条基础线路取数正确：内置短剧源只出短剧分类、我的夸克转存只出 `PandaTV转存/短剧` 且全标「已转存」、网盘公开分享以「短剧」关键词搜 + 过滤 + 分类判定前 30 条且 OK 走 `saveToPandaTV`；筛选行只在当前线路内过滤，「已转存」标签仅转存线路显示、「红果」标签跟随当前生效预览线路；6 列 2:3 海报墙只含短剧，切换线路保留筛选与焦点、海报墙不位移；播放走统一 `nav.openPlayer` |
| 23 | 技术预览线路探测、可播性校验、自动互备与隐藏 | 「本机直连 A / 本机直连 B / 家庭网关 / 云端线路」分别模拟「使用中 / 备用 / 检测中 / 暂不可用 / 未配置」状态：仅 `probe` + `search` + 以 `search` 首条 `id` 与 `episode=1` 调 `play` 的明文直链校验全部通过的线路进入互备链；返回仍加密或非标准编码的流时判该线路不可用，不交播放器；四条按 `local-a → local-b → gateway → cloud`（自建两条仅已配置才入链）有序互备，单条线路连续 3 次线路级失败（接口失败或探测不可播）后标「暂不可用」并**静默切下一条备用线路重试当前内容**，不弹错误提示、指数退避自动重试、恢复后按用户偏好回切且不打断正在播放的内容；「红果」标签在互备链任一线路通过时显示，**只有全链不可用才隐藏**；单条内容取流失败不计入线路级失败，只剔除该内容并顺延同线路下一条，同线路无可播内容才切互备下一条，全链不可播才回退基础内容；A / B 进短剧 TAB 即自动探测、无扫码与配置地址步骤；无平台账号凭据 |
| 24 | 添加分享一次性短期配对服务 | 弹窗打开时临时监听本机局域网，二维码含一次性口令 + 本机地址；仅接受带当次口令的 `POST /share-link`，提交后电视进入 S8 只读预览并停止轮询；关闭弹窗、二维码失效或提交成功后服务销毁、口令与队列清空，再次访问失效；重启弹窗生成新口令；无第三方中转、不暴露夸克凭证、手机端不收集账号 |
| 25 | 技术预览地址扫码配置与播放桥接 | 长按 S15「家庭网关 / 云端线路」行弹出「线路设置」一次性二维码，电视端**无地址输入框**、只显示「已配置 / 未配置」与线路状态；手机扫码提交 `POST /line-config` 后两行独立保存 baseUrl，重启后保留、不上传、不随账号同步，弹窗关闭即销毁服务与口令；长按「本机直连 A / B」行无「线路设置」、无地址可填；面板行与文案不出现接口地址；模拟 `play` 返回加密/不支持编码流时海报墙不出现该内容且不弹错误提示；点播时日志经 `customRoutes.play(shortline:...)` → `ShortLinePlayBridge`（`local-a` 走内置 `hongguo-web` 内核本机明文 MP4，`local-b` 走 `openhongguo` AAR + Kotlin 本机解密代理，`gateway` / `cloud` 走 HTTP baseUrl）返回明文直链与 `headers`，媒体请求携带 `headers` 且画面起播，选集 / 进度 / 下一集 / 历史状态机与基础内容完全一致，`TvBoxSpiderRuntime` 与 `PlayerScreen` 无新增分支 |
| 26 | 分阶段交付与基线 | 从 `master` `58c908d`（v1.2.19）新开分支按 S0→S4 分阶段提交，每阶段 `assembleDebug` + `testDebugUnitTest` 通过并可装机验证；全仓无旧分支播放桥接代码与专属字段，播放唯一入口为 `nav.openPlayer` |
| 27 | 批量选择「移动」目标目录 | 多选后选「移动」弹出「选择目标目录」浮层，复用目录树展开/折叠与面包屑；目标限 `PandaTV转存` 子树，自身与子目录不可聚焦；二次确认后文件落到目标目录，`QuarkTransferStore.topFid` 与 `dirCache` 同步更新、toast「已移动到 …」，退出多选；取消或失败则原位置不变 |
| 28 | 红果四条线路互备链细则 | 手选任一条红果线路后 `chain = rotate([local-a, local-b, gateway, cloud], preferredLineKey)` 环序轮转一周，自建未配置不入链，S0 若 A 受阻自动降级为 3 条；探测按链串行单飞、命中第一条通过即停并缓存 30 分钟，改自建地址即失效重探；仅线路级失败（接口失败/超时/5xx/签名或设备身份失效/探测不可播/本机内核或代理崩溃/起播 Bridge 线路级错误）计入连续失败，单条内容 404、VVC 单集跳过（仅 A 无 ffmpeg 时；B 对 VVC 集仍出 `bytevc1` 不触发）、整机无网、用户退出均不计入；单线路连续 3 次标「暂不可用」并按 `min(2^(n-1)×60s, 30min)` 指数退避，重启不清零；起播期 `ShortLinePlayBridge` 以 `activeLineKey` 按链顺延、用同一 `remoteId + episode` 逐条重试，整个过程在同一次 `nav.openPlayer` 内完成、不二次进播放页、不弹错误提示，进度与历史按 `remoteId` 连续；播放中不做跨线路热切源，`PlayerScreen` / `PlaybackService` 零改动；自动切换不改 `preferredLineKey`，退避到期恢复的线路在**下一次起播**按用户偏好回切且不打断在播；全链不可用才隐藏「红果」标签并静默回退基础内容、自动重探；切换期间焦点留在「线路 ›」、海报墙不位移、筛选保留，仅本地日志有互备记录 |
| 29 | S0 双内置真机复验（arm64） | 在 Android TV arm64 真机上用 `shortdrama-verify/` 两套验证工程复跑：A 起 `127.0.0.1` 后 `search` 有真实剧目、`episodes` 有集、`/stream?vid=` 返回 `206 video/mp4` 且 `ftypisom + moov`、无 `senc/tenc/pssh`；B `resolvePlayback` 得 `contentKey`、解密后 `hvc1 + mp4a` 无 `senc/tenc/pssh`、本机代理后 `MediaPlayer` `playing=true`；同时记录真机 APK 增量与 `dumpsys meminfo` TOTAL PSS（模拟器值仅作参考：A 81MB / ≈367MB，B 33MB / ≈78MB） |

---

### 8.1 S0 实现效果截图（2026-12-27 · API 31 模拟器）

> 证据类型：**GUI 端到端**。`feat/s0-quark-baseline`（`58c908d` 起）构建的 `app-debug.apk` 实装于 `Pixel_API_31`（x86_64）模拟器运行。S0 只做插件基线（内置 `asset://quark-spider.jar`、`manualOnly` 源注册、30s 超时），**界面与 v1.2.19 保持一致**；此图用于确认 S0 改动未破坏首页与一级导航、启动无崩溃、未登录态无 quark 调用。

![S0 基线首页（API 31 模拟器）](evidence/s0-home-api31.png)

- 图示：一级 TAB 仍为 `首页 / 频道 / 直播 / 我的`，顶栏右侧 `搜索 / 设置`，首页 hero + 「热播剧集」海报墙正常渲染；S0 的「短剧」TAB 属 S4，本图不含。
- 配套日志证据：`s0-evidence/logcat-launch.txt`（无 `FATAL EXCEPTION`，无 quark 相关调用）。
- 产物核对：APK 21,146,283 B，内含 `assets/quark-spider.jar`（30,557 B，`classes.dex` 67,912 B）。
- 复现步骤：`adb install -r app-debug.apk` → `adb shell am start -n app.panda.tv/.ui.MainActivity` → `adb exec-out screencap -p`。
- 说明：冷启动瞬间模拟器可能弹出系统 `System UI isn't responding` 对话框，点 `Wait` 后即恢复；该框属模拟器 SystemUI 自身，非 App 行为。

#### 8.1.1 S0 登录态补测：扫码登录 → 手选「夸克网盘」→ 目录直读起播（2026-12-28 · API 31 模拟器）

> 证据类型：**GUI 端到端 + 插件协议日志**。`feat/s0-quark-baseline` 之上的修复提交 `d49fa15` / `a48c10c` 构建的 `app-debug.apk`（含新 `quark-spider.jar`），在模拟器内通过夸克扫码登录（账号「萌菇凉123」，根目录含 `PandaTV转存/电影/沈腾2023满江红（2023）`），从播放页线路面板手选「夸克网盘」，经 `Plugin.searchContent`（`own:` 扫盘）→ `detailContent` → `playerContent` 取到 m3u8 直链并起播。

| 步骤 | 截图 | 说明 |
|---|---|---|
| 扫码登录 | ![夸克扫码登录二维码](evidence/quark-login-qr.png) | 云盘页发起夸克二维码登录（有效期 180s，过期重发） |
| 登录态 | ![夸克网盘已登录](evidence/quark-logged-in.png) | 云盘页显示「夸克网盘 [已登录 · 萌菇凉123]」，凭证落盘并同步给内置插件 |
| 线路面板出现手动项 | ![播放页线路面板含夸克网盘](evidence/player-sources-quark.png) | 播放页线路面板出现「夸克网盘」（仅登录后出现，`manualOnly` 不进自动选源） |
| 手选切换 | ![线路面板焦点在夸克网盘](evidence/panel-focus-quark.png) | 焦点「夸克网盘 ✓」，当前线路切至夸克网盘（带演员/年份前缀的网盘目录名仍被命中） |
| 目录直读起播 | ![夸克线路播放画面](evidence/quark-own-playing.png) | 播放页 `线路: 夸克网盘`，画面正常起播（m3u8 直链 + Cookie/Referer 头） |

- 协议日志（`s0-evidence/logcat-quark-own.txt`）：
  - `PandaQuarkSpider: search key=满江红 viaOwn=true n=1 in 4901ms` → `detail id=own:d2c4a518... ok=true in 303ms` → `play flag=quark id=qko|ad4a0fdb...`
  - `PandaTvBox: detail(quark, id=own:...) -> name=沈腾2023满江红（2023） playFrom=quark`
  - `PandaTvBox: play(quark, flag=quark) -> url=https://video-play-h-sz.drive.quark.cn/....m3u8 parse=false jx=false headers=[Cookie, Referer, Origin, User-Agent]`
  - 自动选源时间窗（00:25:01–00:25:09）仅见 `ikun / modu / hongniu / lzi / tvbox:official-drpy:ikanpp-official / wujin`，无任何 `quark` 调用 → D3 #4 通过。
- 本轮发现并修复的两处实现问题（提交 `d49fa15`）：
  1. **手动源被 9s 目录超时截断**：`PlaybackService.searchCustomRouteCandidates` 原用 `catalogueTimeoutMs = 9000` 包住所有源，而插件 `searchOwn` 需 5~6s；现对手动源改用 `MANUAL_SOURCE_SEARCH_TIMEOUT_MS = 30_000`（与插件 30s 对齐），其余源仍 9s。
  2. **带前缀目录名被二次过滤丢弃**：通用 `matchTvBoxTitleLoose` 匹配不了 `沈腾2023满江红（2023）`，导致已命中的候选在详情阶段被 `continue` 静默丢弃；现对手动源 `trustPluginHits=true`，命中一律采信插件结果（自动源保持原过滤规则）。
- 另附 `a48c10c`：`quark-spider` 增加 `search / detail / player` 三行诊断日志（tag `PandaQuarkSpider`），供后续真机验收直接过滤。
- 模拟器复验后已修 APK 21,492,316 B（`assets/quark-spider.jar` 30,800 B）；单测 `:app:testDebugUnitTest` 与 `:quark-spider:testDebugUnitTest` 仍全绿。

---

## 9. 维护约定

- 只本地提交，不 push / PR / 发布；每阶段一个提交，附真机证据（日志 + 截图归档）。
- `MERGE-UPSTREAM.md` 记录对 master 的最小改动点，方便后续同步上游。
- 每次验收后同步资料库报告页；严格区分「截图证据 / 日志证据 / API 链路验证 / GUI 端到端」。
