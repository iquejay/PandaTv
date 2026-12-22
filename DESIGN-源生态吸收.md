# 设计：吸收外部源生态的能力（源体检 / 我的网盘 / 直播治理 / 抗干扰 HTTP / 4K 体验）

- 日期：2026-12-21
- 分支：在 `feature/quark-as-source` 起草；实施时按 Phase 切分支
- 状态：§七 已全部拍板（2026-12-21 按推荐项）；**Phase 1（§4.0 / §4.1 / §4.3）已实现，`:app:assembleDebug` 通过、全量 328 单测通过；源治理/源体检/直播测活已在模拟器与小米电视真机验证**（见 §10.4）。**夸克源端到端未通过**：真机仅验证到「线路面板出现夸克网盘 + 插件进程启动 + 搜分享/详情聚合」，取链失败后回退，未出夸克画面（需有效分享资源才能验收）。账号历史资源已出画面（App 原生 bypass，见 §10.5）；插件 `own:` 分支数据链路已用真机凭证验证通过，但 GUI 端到端未验收（见 §10.6）。社区源已补做站点级体检（ok21/fail27/插件站211，见 §10.6）。2026-12-22 完成 qist/tvbox 仓库吸收评估并新增 13 条 `qist-*` 清单（见 §10.7、`resources/community/qist-tvbox.md`）。Phase 2–4 未开工
- 前置：`bf296a9` Phase 1 自研夸克插件 `csp_Quark` + 内置源接入
- 调研：2026-12-21 对网上 4K/高清插件、直播源、影视源的公开调研（见 §九）

---

## 一、结论先行

调研了一大圈（4K 插件、4K 影视源、直播源、聚合仓），**值得吸收的不是那些源本身，而是它们背后的工程能力**：

| 想吸收的 | 说白了的现实 | 我们该做的 |
|---|---|---|
| 4K 影视源 / 采集站（小盒子 4K、欧歌、牛虎、饭太硬……） | 全是未授权采集站，寿命以周计，还有版权风险 | **不进包预置**，但**整理成独立的清单文件**（`resources/community/community-sources.json`）由用户自行添加；再配「源体检、健康排序、失效禁用/移除」把它管好 |
| 4K 网盘源（`csp_MyQuark`/`csp_MyAli`/`csp_MyUc`、柒豪 4K） | 靠登录用户自己的网盘拿原画，质量最高、不依赖别人死活 | **这是真正能变成我们自己的**：把「我的网盘」从夸克扩到 UC / 阿里，再串上盘搜 → 转存 → 原画播放，就是自有的 4K 源闭环 |
| 直播源（zbds IPTV4、Qingyxiong、Lightconer、DailyIPTV） | 社区每小时测活、有台标和 EPG | 吸收「测活 + 延迟排序 + 失效隐藏 + 定时刷新」这套治理，源由用户导入，我们不预置第三方清单 |
| 插件/JAR（FongMi CatVodSpider、CatVodSpider-standalone） | 协议我们已兼容（`csp_*` + DEX） | 对齐 12 月新版协议、做兼容性回归；借鉴 zero-dependency HTTP 的几种抗干扰做法 |
| 聚合仓（tvbox-sync-config、tvyuan、mediasources） | GitHub Actions 每天测速去重合并 | 把「测活 → 排序 → 去死链」搬进客户端，作为产品能力，而不是维护一个订阅地址 |

原则：

1. **不预置任何第三方采集站 / 影视源 / 直播清单**到 APK 或默认配置（合规 + 必然失效，写进包的默认源坏了还会拖累口碑）。第三方源只以**仓库内独立清单文件**（`resources/community/community-sources.json` + `README.md`，不进 assets、不进默认配置）形式维护，用户按需自行添加；每条带 `status`（`untried/enabled/disabled/dead`）与 `lastChecked` 由用户维护；失效后在 App 里禁用或移除，清单里改状态或删条目。
2. 吸收的是**引擎、协议、治理、体验**，改造成我们自己的模块。
3. 对第三方源的依赖必须可体检、可降级、可替换；任何源进不来不能拖死整个播放链路。
4. 长期自有主线只有两条：**「我的网盘」+ 盘搜**（用户自己的 4K 原画），以及**可远程更新的官方线路清单**（`resources/drpy/official-routes.json` + remote manifest，只放我们自己维护或合法的源）。

---

## 二、调研清单摘录（2026-12-21）

### 2.1 4K / 高清插件（TVBox `type=3`、`csp_*` DEX JAR）

| 项目 | 关键点 | 参考价值 |
|---|---|---|
| **FongMi/CatVodSpider** | 官方插件工程（12-20 还在更新）；Java / Python / QuickJS；`custom_spider.jar` 含 `csp_PanSou`（盘搜）、`csp_Alist`、`csp_Bili` 等；12 月刚删掉 legacy file spiders、更新 QuickJS SDK | 协议基线；对照 `csp_Quark` 的接口签名；`csp_My*` 系（挂用户网盘）思路 |
| **CatVodSpider-standalone**（gongchuang1089） | 纯 Java 零第三方依赖 `spider.jar`：自写 Socket HTTP、DNS 多 IP 并行竞速、手写 chunked/gzip、绕过 WAF 挂起、三级缓存、首分片预取；早期含 4K/聚合站，11 月删剩约 5 站 | HTTP 抗干扰做法可移植 |
| **柒豪 4K.json**（SauronLi/TVConfig） | 混合源：drpy2 JS + `csp_MyAli` / `csp_MyQuark` / `csp_MyUc`，`ext` 指本地 token / cookie 文件 | 「我的网盘」系列最直接的对标 |
| **qist/tvbox、ym-tvbox、yangmi2026（9527.jar / 1.jar / xs.jar）** | 4K 配置 + 配套 jar | 主要是配置分发，不必跟 |

### 2.2 4K / 高清影视源（配置与聚合）

- 4K 专仓：小盒子 4K `xhztv.top/4k.json`、欧歌 4K `tv.nxog.top/m`、夏夏 `qk4k.json`、牛虎 `1.json`（197 站 / 38 个 4K 网盘源 / 每天两次测活）。
- 综合单仓：饭太硬、肥猫、王二小、老刘备、小马、摸鱼儿、高天流云等。
- 聚合仓（每天/每小时自动测速汇总）：`jovian-zhibai/tvbox-sync-config`（20/20）、`Lightconer/tvbox-ysc-config`（9/10）、`ReneT3/tvbox-ysc-config`、`YiMing918/ym-tvbox`、`25175/tvyuan`、`lebond2021/mediasources`（去重 + key 冲突 + csp 类名反查 jar + 按可用性排序）。

### 2.3 直播源

- `live.zbds.top/tv/iptv4.txt`（实测 633 频道、可播率 86%，首选）。
- `Qingyxiong/live-sources`（每小时测活、带 EPG `epg.erw.cc/all.xml`）。
- `Lightconer/TVBox-Sources`（每 4 小时生成 live.m3u / live.txt / tvbox.json）。
- `mymsnn/DailyIPTV`（A/B/C 分级，140 个有效频道）、`Guovin/iptv-api`（自动测速）。
- 有魂直播（频道量大、死链多）。

### 2.4 网盘直连体验参考

- **Guobamao/tvbox-desktop**：只读列目录（零转存）→ 播放单集按需转存 → FIFO 清理缓存防爆盘；本地 HTTP 代理透传请求头；原画解码不了自动降级转码流；夸克 / UC / 阿里 / 百度。

---

## 三、现有能力盘点（代码锚点）

| 能力 | 现有位置 | 现状 |
|---|---|---|
| 配置导入与站点校验 | `tvbox/TvBoxConfigParser.kt`、`TvBoxVodImport.kt`、`TvBoxConfigScreen.kt` | 支持单仓/多仓、CMS `ac=list` 探测；`SiteStatus(Supported/Unsupported/Unavailable)` 只在导入时定点探测 |
| 选源与失败冷却 | `playback/PlaybackService.kt`（`candidates` / `selectTvBoxSites` / `prioritizeSites` / `failures`） | 只有「失败冷却（until）」+ 配置顺序；无延迟、无健康分、无画质权重 |
| 插件运行时 | `TvBoxSpiderRuntime.kt`、`TvBoxPluginProcess.kt`、`SpiderJarTrust.kt`、`TvBoxManager.kt` | DEX JAR、独立进程、审批 + `shareCloud` 授权；`asset://` 内置（本轮 `csp_Quark`） |
| 网盘凭证 | `CloudDriveStore.kt`、`CloudDriveAuth.kt`（夸克/UC/阿里/115 扫码）、`CloudDriveScopes.kt`、`SpiderContext.syncCloud` | 4 家可扫码，凭证注入插件链路已通；但**播放闭环只有夸克**（`QuarkShareKit`、`QuarkEpisodeParser`、`QuarkPlayPrepare`、`QuarkSavedLocator`、`quark-spider/QuarkClient`） |
| 盘搜 | `PanSouSearch.kt`（`WpzSouSearch` + `MediaHit`） | 已接入；目前只服务夸克 |
| 直播 | `LiveSourceStore.kt`、`LivePlaylistParser.kt`、`LiveGuide.kt`、`CctvChannels.kt` | 导入 m3u/txt/tvbox lives、EPG 匹配、内置央视；**无测活、无延迟排序、无失效隐藏** |
| 播放器 | `ui/PlayerScreen.kt`、`playback/PlaybackStartupBudget.kt` | 自动换源已有；无「原画失败降级转码」策略 |

**缺口**：

1. 源只在导入时验一次，之后坏了靠失败冷却，用户看不到「哪些源还活着、多快」。
2. 我的网盘只有夸克（可播），UC/阿里只有登录和凭证注入，不能当影视源用。
3. 直播源没有测活和排序，频道一多就是一堆死链。
4. 插件/App 的 HTTP 没有多 IP/多域名竞速与抗挂起处理。
5. 没有画质偏好（4K / 网盘原画优先）。
6. 转存只做去重缓存，没有容量/清理策略。

---

## 四、吸收方案

按优先级分 6 块，每块独立可交付。建议顺序：**§4.1 → §4.2 → §4.3 → §4.4 → §4.5 → §4.6**；§4.0 是随 §4.1 一起做的前置约定。

### 4.0 社区源清单：独立文件、用户自行添加、失效可禁用/移除（已拍板）

**定位**：第三方源不预置进 APK / 默认配置，但"整理好放哪、怎么加、坏了怎么办"由我们给出。

**清单文件（仓库内，非 assets）**
- `resources/community/community-sources.json`：`entries[] = { id, name, category(vod-4k / vod / aggregator / plugin / live), url, file?, tags[], notes, status, lastChecked }`；当前 25 条（4K 专仓 5、综合单仓 6、聚合仓 6、插件 2、直播 6）。
- `resources/community/README.md`：用法、状态含义（`untried/enabled/disabled/dead`）、提醒。
- 不打包：`resources/` 不在 `assets/`，App 运行时不读取该文件；后续如需 App 内"社区清单"页，再单独做「从 URL 拉清单 → 逐条预览 → 手动勾选导入」，本期不做。

**添加（用户单条/整仓导入）**
- 影视：把清单里的 `url` 粘到「线路管理 → 导入配置」（现有 `TvBoxVodImport`）；单条站点走现有手动添加；站点记录 `catalogId`（来自清单 `id`，可空）便于回查清单。
- 直播：把 `url` 粘到直播源管理（现有 `LiveSourceStore`）。
- 导入时照常定点探测，但**不再把不可用站点直接丢掉**——保留并标 `DEAD`，由用户决定禁用/移除（与 §4.1 一致）。

**失效处置（App 内，新增 `SourceOverrides` 持久化到 `tvbox-source-overrides.json`）**
```kotlin
data class SiteOverride(
    val disabled: Boolean = false,       // 手动禁用 或 自动失效禁用
    val disabledReason: String? = null,  // "manual" | "dead" | "removed"
    val updatedAt: Long = 0,
)
```
- **自动禁用**：连续 2 次体检为 `DEAD`（或播放失败 3 次且体检失败）→ 写入 `disabled=true, reason="dead"`，但不删除站点配置；`selectTvBoxSites` / `prioritizeSites` 直接排除。
- **手动禁用/启用**：线路管理每行一个开关；禁用即不进搜索/候选，配置保留；启用清 `disabled` 并立即单站体检一次。
- **移除**：从本地配置快照删掉该站，同时记 `reason="removed"` 墓碑，整仓更新/重新导入时不会自动复活；线路管理底部「已移除的源」可恢复或彻底清墓碑。
- **不自动删除**、不自动重新授权插件；「已失效」区灰显显示原因、最后检查时间，给「重新检测 / 启用 / 移除」三个动作。
- 与冷却的关系：`overrides` 是持久开关，`PlaybackService.failures` 仍是短期冷却；自动禁用只针对 `DEAD`，`SLOW` 只降权不禁用。

**验收**
- 从清单粘 1 个 4K 源 + 1 个直播源 → 正常导入可用；清单文件本身不出现在 APK 里（`unzip -l` 校验）。
- 线路管理对某站「禁用」→ 搜片不再命中它；「启用」→ 恢复。
- 模拟某站连续 2 次体检失败 → 自动标「已失效」且不再参与候选；手动「重新检测」成功后仍保持禁用直到点「启用」（不自动复活）。
- 「移除」后整仓重新导入同一配置 → 该站保持移除状态（墓碑生效）；点「恢复」后回来。
- 用户从清单删条目 / 改 `status=dead` 仅影响自己文件，App 无感。


### 4.1 源体检 SourceHealth（客户端「测活 + 排序」）

把聚合仓每天做的 GitHub Actions 测活搬进 App，变成用户可见、播放可用的本地能力。

**数据模型**

```kotlin
// tvbox/SourceHealthStore.kt（新）
data class SourceHealth(
    val key: String,          // "tvbox:<site.key>" 或 routeId
    val state: State,         // OK / SLOW / DEAD / UNKNOWN
    val latencyMs: Int?,
    val checkedAt: Long,
    val detail: String = "",  // 失败原因：超时 / 403 / 解析失败…
) { enum class State { OK, SLOW, DEAD, UNKNOWN } }
```

- 持久化 `File(baseDir, "tvbox-source-health.json")`，写入用现有 `writeAtomic`；TTL 6 小时，过期视为 `UNKNOWN`。
- 上限：只保留最近 N=2000 条，防止无限增长。

**探测策略（按站点类型）**

| 类型 | 探测方式 | 判活 |
|---|---|---|
| type 0/1（CMS 采集） | 复用 `TvBoxVodImport.probe`：`endpoint(api) + ?ac=list`（JSON/XML） | 返回 ≥1 条 `vod_id + vod_name`；记录首包延迟 |
| type 3 + `csp_*` | 已有 `customRoutes.search`/`detail` 的轻量路径会拉起插件，成本高 → **只对已批准且已缓存的 JAR** 用固定测试词调一次 `search`（超时 8s），失败算 `DEAD`，但**不自动重新授权** | 有返回即 OK；插件加载失败单独标 `PLUGIN_FAIL` |
| type 3 DRPY / JS | 现有 JS 运行时 `TvBoxJsRuntime` 调一次固定词搜索（超时 8s） | 有返回即 OK |
| type 4（远程解析/特殊） | 只校验 `api` HTTP 200（HEAD/GET 首包） | 200 即 OK，不深挖 |
| 直播源（见 §4.3） | 频道级测流，不走这里 | — |

- 并发 4（低端盒子 2）；单探测超时 8s；**只在 WiFi / 用户手动触发 / 导入完成后触发一次**，不后台常驻轮询。
- 失败分类枚举 `Timeout / Http4xx / Http5xx / BadPayload / PluginFail / JsError`，便于 UI 展示与统计。

**接入播放**

- `PlaybackService.prioritizeSites`：在现有「失败冷却」之后追加健康排序：
  `OK(按延迟升序) → UNKNOWN → SLOW → DEAD`；`DEAD` 不删除，只在 `OK/UNKNOWN` 全空时才参与（避免整仓失效时无源可用）。
- 冷却与体检合并：`failures` 记录实时失败；体检结果只做排序偏好，不替代冷却。
- 已有 `contest(...)` 并行探测不变。

**UI（`TvBoxConfigScreen` 线路管理）**

- 每条站点行右列显示状态点 + 延迟（`● 128ms` / `● 超时` / `— 未检测`）。
- 顶部按钮「体检全部」+ 单行「检测」；体检中显示进度（x/N）。
- 汇总：「可用 62 · 慢 8 · 失效 5」。

**验收**

- 导入一份 40 站配置 → 自动体检 → 10s 内出结果（并发 4，8s 超时上限）；不阻塞首页/播放。
- 关闭其中 3 个源（抓包/改 DNS 模拟）→ 体检后它们标 `DEAD`，`candidates` 排序掉到最后；全部 `OK` 源失败时仍会尝试 `DEAD` 源。
- 体检过程中退出页面不崩溃、不泄漏插件进程。

### 4.2 「我的网盘」扩展：UC → 阿里（真正自有的 4K 源）

把「登录 → 浏览/转存 → 直链播放 → 选集」从夸克扩到更多网盘，形成自有 4K 闭环，和 `csp_Quark` 同一套模式。

**抽象**（只描述接口，具体实现放独立文件，避免动上游）：

```kotlin
// tvbox/cloud/CloudProviderBackend.kt（新接口）
interface CloudProviderBackend {
    val provider: CloudDriveProvider
    fun listOwn(pdirFid: String): List<CloudFile>
    fun searchShares(query: String, page: Int): List<ShareHit>
    fun inspectShare(resourceId: String): ShareListing        // 只读列目录，不转存
    fun saveShare(shareUrl: String, pwdId: String): List<String> // 按需转存
    fun locateSaved(pwdId: String, shareUrl: String): CloudTarget
    fun resolvePlay(fid: String): CloudPlay                    // 直链 + headers + 候选清晰度
}
```

- `QuarkBackend`：包装现有 `QuarkShareKit` / `QuarkSavedLocator` / 插件侧 `QuarkClient` 逻辑（抽公共或插件内复用）。
- `UcBackend`（**优先做**）：UC 与夸克同为 `__pus/__puus` 体系，分享页与驱动接口同源，改 base host + 端点的成本最低；`CloudDriveAuth` 已有 UC 扫码。`CloudDriveScopes` 已有 UC cookie 注入。
- `AlipanBackend`（**评估后做**）：已有 refresh token 扫码与 `PanConfigCloud` 注入；阿里分享转存的官方接口限制多且易变，先做「列自己网盘 + 取直链」，分享搜索/转存确认可行再接。**115/百度不做**（风控严、限速、封号风险，调研结论）。
- 盘搜：`PanSouSearch` 返回结果按 provider 过滤，命中 UC/阿里就走对应 backend；`WpzSouSearch` 的 `provider` 参数已有，扩展即可。
- 插件侧：`quark-spider` 泛化为按 `ext.provider`（`quark`/`uc`）选择后端，类名保持 `csp_Quark`（或新增 `csp_MyUc`）；`quark-saved.json` 按 provider 分文件（`uc-saved.json`）。
- 入口：`ui/MyQuarkScreen.kt` 泛化为多网盘（或新增一个「我的网盘」入口：夸克 / UC / 阿里三张卡，未登录点扫码）。

**验收**

- UC 扫码登录 → 「我的网盘」浏览目录 → 选片 → 转存 → 直链播放（≥720p 实测）→ 选集/续播；线路面板「UC 网盘」手动项可选中并记住（复用 `manualOnly`）。
- 盘搜搜到 UC 分享 → 详情取链可播；未登录时给扫码提示，不阻塞其他源。
- 夸克链路不回归（改的是抽象边界，不是重写）。

### 4.3 直播源治理（测活 + 延迟排序 + 失效隐藏 + 定时刷新）

**探测**

- 新文件 `tvbox/LiveHealth.kt`：对解析后的 `LivePlaylist` 每条频道逐个 URL 做「首包探测」：
  - 请求首个分片/播放列表，`Range: bytes=0-1023`，超时 4s，并发 8（低端设备 4）。
  - 只对 m3u8/直链做 GET 首包（HEAD 很多源不支持）；200/206 且有数据 → 记录 TTFB。
  - 频道有多条 URL 时：保留全部，按（可用 → TTFB 升序）排序，标 `dead=true` 的放最后。
- 结果写进 `LiveSourceEntry` 的缓存快照（`LiveSourceStore.updateCounts` 旁加 `health` 字段或独立 `live-health.json`），TTL 6 小时。
- 全频道都失效的源：保留不删，UI 标「已失效」并提示重新导入/更新。

**刷新**

- 手动「更新并检测」；可选设置项「每日自动检测」（默认关，仅 WiFi）。
- 解析仍走 `LivePlaylistParser`，支持 m3u 的 `tvg-logo` / `group-title` / `tvg-id`（检查现有字段，缺的补上），EPG 沿用 `LiveGuide`。
- 不预置第三方直播清单；内置 `CctvChannels.source` 同样跑测活，死的央视线路自动隐藏。

**UI（`LiveScreen` / `ProgrammePanel`）**

- 频道列表只显示「至少有一条活线」的频道（可切「显示全部」）；分组统计「可用/失效」。
- 源管理页显示每条源：频道数、可用数、上次检测时间、延迟中位数。

**验收**

- 导入一份含 600 频道的 txt（zbds 实测样本）→ 测活 60s 内完成（并发 8）→ 死链不展示；某频道主线路断掉后自动切到排序第二的线路。
- 检测中断/退出页面不崩溃；耗流可控（只取首包）。

### 4.4 抗干扰 HTTP 层（吸收 CatVodSpider-standalone 的做法）

新增 `net/ResilientHttp.kt`（App 侧）与 `quark-spider` 内同名精简版（插件不能依赖 App 实现）：

1. **多 IP 竞速**：对目标 host 一次解析全部 A 记录，首包超时 1.5s 时换下一个 IP 重试（记忆优胜 IP，5 分钟 TTL）；应对运营商 DNS 污染与单 IP 偶发不可达。
2. **多备用域名**：配置 `hosts` 列表（如盘搜域名、夸克/UC API host 的备用域名），主域连续失败 2 次后切备用，1 小时后回探主域。
3. **首包超时 + 整体超时分离**：连接/首包 5–8s，整体按接口设；避免「连上了但一直不回包」拖死（standalone 重点解决的 Cloudflare/WAF 挂起问题）。
4. **响应头 Cookie 合并**：沿用现有 `mergeCookies`；再加「Set-Cookie 多值逐个处理、按 name 覆盖」的健壮性测试。
5. **缓存分层**：搜索级（60s）、详情级（5min）、直链级（现有 `playCache`，TTL 按过期时间）；避免重复打第三方接口触发风控。
6. 复用现有 OkHttp 连接池不另起一套；仅把上述策略做成拦截器/包装工具，对业务透明。

**验收**：构造「主域超时 / 单 IP 不可达 / 慢响应 12s」三种故障注入，请求在预算内自动切换成功；正常路径延迟无明显增加（<50ms）。

### 4.5 4K 偏好与网盘直连体验

1. **画质偏好**（`storage/PlaybackPreferences` 增加开关「网盘原画优先」，默认开）：
   - `candidates` 排序时：`tvbox:quark` 等网盘源（含未来 UC/阿里）+ 站点 `name` 带 `4K/蓝光/原画` 的权重提前；用户可关。
   - `quark-spider` 的 `playerContent` 返回时优先最高档（现有逻辑保留）；若扩展多档清晰度（见下），`Playback.qualities` 可切换。
2. **原画失败降级转码**（借鉴 tvbox-desktop）：`resolvePlay` 得到原画直链后，若 30s 内首帧失败/403/412，自动换转码流（`transcode` 参数）重试一次，并记住「此片降级」，下次直接转码。
3. **转存防爆盘**：`quark-saved.json` 现在只记 `pwdId → fid`，没有容量概念。补：
   - 记录每个已转存目标的 `savedAt / sizeBytes / dirName`；设置里可配「转存目录名（默认 `PandaTV`）」与「上限（默认 50 个 / 或按大小）」。
   - 超限按 FIFO 删除网盘里对应文件/目录（调用现有 delete API；需插件侧实现），并清理缓存记录。删除前给一次确认弹窗。
   - 注意：**不动用户自己网盘里非本 App 转存的文件**（只删记录在案的）。
4. **本地代理透传请求头**（评估项）：ExoPlayer 的 `DefaultHttpDataSource` 目前通过 `Playback.headers` 下发 Cookie/Referer/UA；若后续遇到只认特定请求头组合的 CDN，再评估本地代理（`127.0.0.1`）透传，不提前做。

**验收**：模拟原画 403 → 自动转码出画面且提示「已切换流畅」；转存 50+ 后新增一个自动清理最旧的并提示；删除后我的网盘里确实少了一项、缓存同步清掉。

### 4.6 插件兼容性（对齐 FongMi 12 月新版 + 兼容回归）

- 对一遍 `TvBoxSpiderRuntime` / `Spider.java` 接口与 FongMi 12 月的变更（删 legacy file spiders、QuickJS SDK 更新、`playId` 字段）；缺的接口方法补到我们 `com.github.catvod.crawler.Spider` 的兼容层里（只加不改）。
- 做「外部插件兼容性回归」：
  - 用测试桩 JAR 验证：`init / homeContent / categoryContent / searchContent / detailContent / playerContent` 六个入口全部可调、`ext` 传入正确、返回 `url/header/headers/format` 能被 `parsePlayPayload` 消费。
  - 拿公开的 `custom_spider.jar`（FongMi）在隔离环境做一次「能否加载 + 绑定站点」的 dry-run，不加载任何内容源。
- 凭证：确认 `SpiderContext.syncCloud` 注入的 `.uc` / `.aliyun` 与 FongMi 系插件（`csp_MyUc` / `csp_MyAli`）期望的文件名/键一致（现有 `legacyKeys` 已有 UC/ALI/BAIDU，对照一下 `SpiderCloudFiles` 写的文件名是否齐全）。
- 信任与隔离沿用现有：未审批 JAR 不自动加载、独立进程、`shareCloud` 单独授权。

**验收**：兼容性测试清单全绿；一份含 `csp_MyQuark` 的公开配置导入后，`init` 成功、`searchContent` 返回非空（登录后），失败时给出明确错误而非闪退。

---

## 五、分期与验收汇总

| 阶段 | 内容 | 改动面 | 验收 |
|---|---|---|---|
| **Phase 1** | §4.0 社区源清单（文件已建）+ 禁用/移除 + §4.1 源体检 + §4.3 直播治理 | 新增 `SourceHealthStore.kt` / `SourceOverrides.kt` / `LiveHealth.kt`；`TvBoxConfigScreen` / `LiveScreen` UI；`PlaybackService` 读 overrides + `prioritizeSites` 小改；`TvBoxVodImport` 保留 DEAD 站；`LiveSourceStore` 加 health | 40 站体检 10s 内出结果并影响排序；600 频道测活 60s 内完成、死链隐藏；禁用/移除/墓碑按 §4.0 验收 |
| **Phase 2** | §4.2 我的网盘：UC → 阿里（评估） | 新增 `cloud/` 抽象与 `UcBackend`；`MyQuarkScreen` 泛化；`PanSouSearch` 多 provider；插件 `ext.provider` | UC「登录→浏览→转存→直链→选集」全通；夸克不回归 |
| **Phase 3** | §4.4 抗干扰 HTTP + §4.5 4K 偏好/降级/清理 | 新增 `net/ResilientHttp.kt`、插件侧精简版；`PlaybackService` 权重；`quark-spider` 清理与降级 | 故障注入自动切换；原画 403 自动转码；转存超限自动清理 |
| **Phase 4** | §4.6 插件兼容性回归 | `Spider` 兼容层小补；测试桩 | 六个入口 + `parsePlayPayload` 全绿 |

依赖：Phase 1 无外部依赖可立即做；Phase 2 起在 Phase 1 的 `SourceHealth` 上展示网盘源状态；Phase 3 的插件改动需重打 `quark-spider.jar`。

---

## 六、风险与合规

| 风险 | 应对 |
|---|---|
| 版权/合规：预置或搬运第三方采集站/直播源 | **不预置**；所有第三方源由用户自行导入；我们只提供解析、测活、排序工具；官方远程清单只放自己维护/合法的源 |
| 体检会访问第三方站点 | 只在 WiFi 或手动触发；限并发与超时；频控（同站 10 分钟内不重复探测）；结果只本地存 |
| 插件执行任意代码 | 沿用 `SpiderJarTrust` 审批 + 独立进程 + `shareCloud` 单独授权；不自动加载未审批 JAR |
| 网盘风控/封号 | 提示用户仅用自己账号、勿多线程/多设备共享；转存清理只删自己记录在案的目录 |
| 第三方接口变动（UC/阿里/盘搜） | backend 抽象隔离 + 健康状态可观测；坏一个不影响其他 |
| 体检拖慢导入/播放 | 体检异步、可取消、不阻塞主流程；`prioritizeSites` 只读本地缓存不现场探测 |
| 上游同步冲突 | 新增文件为主；`PlaybackService`/`TvBoxConfigScreen` 改动点记入 `MERGE-UPSTREAM.md` |

---

## 七、拍板结果（2026-12-21，「继续吧」按推荐项全部确认）

0. ~~第三方源怎么放~~ **已拍板（2026-12-21）**：不进包预置；整理成仓库内独立文件 `resources/community/community-sources.json`（+ `README.md`），用户自行添加；失效时 App 内可禁用/移除（§4.0）。
1. **源体检触发**：**导入/刷新线路后自动体检一次** + 手动「体检全部」/单站「检测」。自动体检同站 10 分钟内不重复探测；并发默认 4（低内存设备 2），单站 8s 超时（内置 `asset://` 夸克插件放宽到 30s 冷启动）。仅导入完成时与用户手动触发，不做后台常驻轮询。
2. **我的网盘扩展顺序**：先 **UC** 后 **阿里**（115/百度按调研结论不做）。Phase 2 实施。
3. **直播测活频率**：**默认手动**（源体检页每源「检测」/ 线路页「刷新」后自动触发），设置里提供「每日自动检测直播源」开关（**默认关**，仅 Wi-Fi/有线，24 小时内最多一次）。
4. **画质偏好**：网盘原画优先**默认开、可关**（Phase 3 实施，放设置项）。
5. **转存清理上限**：默认 **50 条**、可配；**删除前每次确认**（Phase 3 实施）。
6. **文档拆分**：Phase 1 不拆独立实施单，实施记录并入本文 §十；Phase 2/3 开工时再各拆一份（仿 `DESIGN-夸克作为源.md`）。

---

## 八、涉及文件清单（预估）

**新增（已建 / 预计）**
- `resources/community/community-sources.json`、`resources/community/README.md`（已建，不进 APK）
- `tv/app/src/main/java/app/panda/tv/tvbox/SourceOverrides.kt`（已建：`SourceOverridesStore` + `SiteOverride`）
- `tv/app/src/main/java/app/panda/tv/tvbox/TvBoxHealthStore.kt`、`TvBoxHealthProbe.kt`（已建；原计划名 `SourceHealthStore.kt` 与既有 `state/SourceHealthStore.kt`（播放健康分）重名，改用 `TvBoxHealth*`；数据类型 `SiteHealth`）
- `tv/app/src/main/java/app/panda/tv/tvbox/LiveHealth.kt`（已建：`LiveHealthStore` / `LiveHealthProbe` / `LiveHealthPrefs`）
- `tv/app/src/main/java/app/panda/tv/ui/SourceHealthScreen.kt`（已建：源体检页，含站点治理与直播源检测）
- `tv/app/src/test/java/app/panda/tv/tvbox/SourceGovernanceTest.kt`（已建：9 个单测）
- `tv/app/src/main/java/app/panda/tv/tvbox/cloud/CloudProviderBackend.kt`（+ `UcBackend.kt` 等，Phase 2）
- `tv/app/src/main/java/app/panda/tv/net/ResilientHttp.kt`（Phase 3）
- `tv/quark-spider/.../ResilientHttp.kt`、`cloud/UcClient.kt`（Phase 2/3）

**修改（尽量小锚点，逐条记 `MERGE-UPSTREAM.md`）**
- `playback/PlaybackService.kt`：`prioritizeSites` 读 health；`selectTvBoxSites` / `candidates` 排除 `overrides.disabled`；候选权重（Phase 3）
- `tvbox/TvBoxVodImport.kt`、`TvBoxConfigScreen.kt`：导入保留 DEAD 站；线路管理开关/移除/已移除恢复
- `tvbox/TvBoxConfigScreen.kt`：体检按钮 / 状态点 / 汇总
- `tvbox/LiveSourceStore.kt`、`ui/LiveScreen.kt`、`ui/ProgrammePanel.kt`：健康字段、失效隐藏
- `ui/MyQuarkScreen.kt`、`CloudDriveScreen.kt`：多网盘入口（Phase 2）
- `tvbox/PanSouSearch.kt`：多 provider（Phase 2）
- `tvbox/SpiderCloudFiles.kt` / `SpiderContext.kt`：对齐 FongMi 凭证文件名（Phase 4，如有缺口）
- `tv/quark-spider/.../QuarkClient.kt`、`Quark.kt`：`provider` 参数、转存清理、降级（Phase 2/3）

---

## 九、调研来源（仅参考，不引入为默认源）

- FongMi/CatVodSpider — https://github.com/FongMi/CatVodSpider
- CatVodSpider-standalone — https://github.com/gongchuang1089/CatVodSpider-standalone
- 柒豪 4K.json — https://github.com/SauronLi/TVConfig
- 牛虎 tvbox — https://github.com/niubihu1/tvbox
- 聚合参考：jovian-zhibai/tvbox-sync-config、Lightconer/tvbox-ysc-config、ReneT3/tvbox-ysc-config、YiMing918/ym-tvbox、25175/tvyuan、lebond2021/mediasources
- 直播参考：Qingyxiong/live-sources、Lightconer/TVBox-Sources、mymsnn/DailyIPTV、Guovin/iptv-api、live.zbds.top
- 网盘直连体验参考：Guobamao/tvbox-desktop

---

## 十、Phase 1 实施记录（2026-12-21，待提交）

### 10.1 源治理（§4.0）

- **持久化**：`tvbox-source-overrides.json`（`SourceOverridesStore`，键 = `TvBoxSite.key`，即 `routeId:siteKey` 或内置 `quark`）。字段 `disabled / disabledReason(manual|dead|removed) / deadStreak / name / updatedAt`。
- **自动失效禁用**：体检 `DEAD` 连续 2 次 → `disabled=true, reason=dead`；体检 `OK/SLOW` 只清零 `deadStreak`，**不自动解禁**；手动禁用期间失败只累计次数、原因保持 `manual`。
- **启用/禁用**：禁用即从 `TvBoxManager.loadActiveConfigBlocking()` 返回的配置里剔除（`runtime` 内部仍保留完整配置，便于体检页展示/恢复/重新检测）；启用清 `deadStreak` 并立即单站检测一次。
- **移除/恢复**：`remove` 写墓碑（`reason=removed`），重新导入/整仓刷新不复活；`restore` 清墓碑；`purgeRemoved` 清空全部墓碑；墓碑不参与自动禁用/体检。
- **入口**：线路与直播页顶部「源体检」按钮 → `SourceHealthScreen`；线路面板的「仅手动」源（内置夸克网盘）被禁用/移除后不再出现在可选列表（`manualOnlySources()` 已判断）。

### 10.2 源体检（§4.1）

- **探测策略**（`TvBoxHealthProbe`）：
  - type 0/1：`PublicNetwork.getText(TvBoxVodImport.probeUrl(api, type))`（`ac=list|detail&pg=1&pagesize=1`，连接 3.5s / 读取 5s / 1MB 上限），至少 1 条 `id+name` 才 `OK`。
  - type 3：在工作线程池里调 `runtime.search(site, "爱情", quick=false)`；第三方插件单站超时 8s，内置 `asset://` 插件 30s（冷启动 + 盘搜预算）；未审批/未缓存 JAR 直接 `PLUGIN_FAIL`（不触发重新授权）。
  - type 4：`PublicNetwork.openPublic` 只看 HTTP 200。
- **判定**：延迟 ≤ 2500ms 为 `OK`，> 2500ms 为 `SLOW`；失败按 `TIMEOUT / HTTP_4XX / HTTP_5XX / BAD_PAYLOAD / PLUGIN_FAIL / JS_ERROR / UNREACHABLE` 分类并记 `detail`。
- **存储**：`tvbox-source-health.json`（`TvBoxHealthStore`，键 `tvbox:<site.key>`，TTL 6h，上限 2000 条）。
- **并发/触发**：默认并发 4（低内存设备 2）；导入/刷新线路后自动体检（同站 10 分钟内跳过）；「体检全部」强制重测；单站「检测」随时可点。
- **接入播放**：`PlaybackService.prioritizeSites` 在现有失败冷却与近期失败分组之后，按 `OK(延迟升序) → 未检测 → SLOW → DEAD` 稳定排序；`DEAD` 不删除，其余都失败时仍会尝试。`CustomRouteResolver.sourceHealthOrder(key)` 提供排序键（默认 null）。

### 10.3 直播治理（§4.3）

- **探测**（`LiveHealthProbe`）：逐频道对每条线路 `PublicNetwork.openPublic(url, "GET", headers + Range: bytes=0-1023, connect 2.5s / read 3.5s)`，读最多 512 字节；200–206 且读到数据才算活，记录 TTFB。并发默认 8（低内存 4）。
- **存储**：`live-health.json`（频道级：`alive / latencyMs / aliveLines / totalLines / lineLatencyMs(url→ms，-1=死) / detail / checkedAt`；源级：`totalChannels / aliveChannels / deadChannels / medianLatencyMs / checkedAt`；TTL 6h）。
- **显示**：`LiveHealthStore.apply(sourceId, playlist, showAll)` 重排线路为「活线按延迟升序 → 未测 → 死线」，默认隐藏无活线的频道；全部频道失效时原样返回避免空白。
  - `LiveScreen`：切分组/订阅体检结果时动态应用；标签栏末尾加「显示全部 / 仅看可用」开关（默认只显示有活线的频道）。
  - `LivePlayerScreen`：加载时应用（默认隐藏失效频道），线路播放回退顺序也按延迟排序。
  - `TvBoxManager.displayLivePlaylist(...)` 统一出口。
- **触发**：线路页直播源「刷新」后自动启动测活；`SourceHealthScreen`「直播源」区每个源（含内置 CCTV）可点「检测」；设置项「每日自动检测直播源」默认关（仅 Wi-Fi/有线，24h 最多一次，冷启动 5s 后检查）。

### 10.4 构建与验证

- `:app:compileDebugKotlin`、`:app:assembleDebug` 通过；`:app:testDebugUnitTest` **全量 328/328 通过**（新增 `SourceGovernanceTest` 9 个；另把稀疏检出里的 `tv/app/src/test` 重新加入后，顺带修复了 Phase 1 遗留的 `SpiderJarTrustTest` 编译问题：`SpiderJarTrust` 的 `assetReader` 参数调到 `download` 之前，`TvBoxSpiderRuntime` 调用点改为命名参数 `assetReader=` / `download=`）。
- APK 校验：`unzip -l app-debug.apk` 含 `assets/quark-spider.jar`，不含 `community/*`（社区源清单不进包）。
- **模拟器冒烟（Pixel_API_30 / Android 11，`app-debug.apk`）**：
  - 设置 → 线路与直播 → 顶部「源体检」→ 源体检页正常渲染（2 站点：爱看（官方）、夸克网盘；1 直播源：央视频道 17 频道）。
  - 单站「检测」：爱看（官方）→「可用 · 1269ms」，汇总变「可用 1 · 未检测 1」，`tvbox-source-health.json` 落盘。
  - 直播源「检测」：央视频道 →「频道 17 · 可用 17 · 失效 0 · 中位 113ms」，`live-health.json` 落盘。
  - 「禁用」夸克网盘 → 汇总「禁用 1」、行变「已禁用 · 不参与自动选源」，`tvbox-source-overrides.json` 写 `disabledReason=manual`；「移除」→ 确认弹窗 → 站点列表只剩 1 条，底部「已移除的源（1）· 夸克网盘 · 恢复」；「恢复」→ 回到 2 条且 `sites:{}` 清空。全程无崩溃。
  - 设置页「每日自动检测直播源」开关已显示（默认关）。
- **真机实测（小米电视 MiTV-MFTR0 / Android 14，versionName 1.2.11，2026-12-21 晚）**：
  - 电视已登录真实夸克账号（`cloud-drives.json` 有 `accounts.quark.credential`），连电视走 `adb-relay.py 192.168.31.154 15555`（adb 直连电视 IP 会 No route to host）。备份现有包到工作区 `pandatv-backup-before-sourcegovernance.apk` 后安装最新 debug，启动无 FATAL。
  - 首页 → 云初令详情 → 继续播放：自动源（爱看/4K极速）出画面；ENTER 显 OSD → 线路面板滚动到底，**末尾出现「夸克网盘」手动项**（真实登录后才有）。
  - 选中夸克网盘：`ActivityManager` 真实启动 `app.panda.tv:tvbox_plugins`（`TvBoxPluginService`）；日志出现 `detail(quark, id=res:es.dGc6...) -> name=S01E01 4K HDR 60fps playFrom=quark`，说明 `detailContent` 返回了解析出的剧集条目。
  - 随后 `PandaQuarkSpider: detail failed: 分享内没有可播放的视频` / `该资源分享已失效`（公开分享失效），`playerContent` 取链未产出直链 → App 自动回退「光速资源」继续播放，无崩溃无卡死。
  - **结论（如实）：夸克源端到端未通过，未出夸克画面。** 已验证的只有「线路面板出现夸克网盘 + 插件进程启动 + 日志显示 detailContent 返回剧集条目」；取链阶段失败，最终线路仍是「光速资源」。要完成端到端验收，需要夸克账号内存在有效的公开分享资源（当前搜到的分享均已失效）。
  - **证据分级（避免误读）**：截图仅 4 张，存于工作区 `tv-verify/`，**只证明 UI 层面**——① 线路面板末尾有「夸克网盘」；② 该项可高亮待选；③ 选中后线路仍显示「光速资源」；④ 回到播放界面仍是「光速资源」。截图**没有**任何一张显示夸克源出画面（恰恰相反，显示的是回退）。而「插件进程启动 / detailContent 返回剧集 / 分享失效」这三条**只有 logcat 文本日志，没有截图佐证**。`00:26` 用户追问后已按此口径纠正此前"核心链路跑通/完成"的夸大表述。
  - 注意：app 内既有 `state/SourceHealthStore.kt` 写 `files/source-health-v1.json`（全局衰减统计），与 Phase 1 新增 `tvbox/TvBoxHealthStore.kt` 的 `tvbox-source-health.json` 是两套，勿混淆。
- 未做：导入线路后的自动体检实测、「体检全部」批量实测（384 站全测太慢）、`prioritizeSites` 排序与 `LiveScreen` 隐藏失效频道在真机的观感。验收项见 §4.0 / §4.1 / §4.3「验收」。

### 10.5 历史资源端到端 + 社区源挂载实测（2026-12-22 00:30–00:56）

- **历史资源出画面（有截图证据）**：用户提出「历史已有的也要支持，用《来自星星的你》」。核实账号网盘根目录有 `来自星星的你 (2013)【2025-04-09】`，内含 `Season 1` 共 11 个 mkv（S01E01E02 … S01E21）。用系统 python 带真机 Cookie 直接调 `file/v2/play` 验证首个文件可取 3 档直链（super/high/low）。电视上走 App 原生「网盘搜片 → 我的夸克」逐层进入 Season 1，选中第 1 集播放：**截图 `tv-verify/05-历史资源来自星星的你出画面.png` 显示《来自星星的你》第1-2集正在播放，进度 1:01:44 / 2:03:30，画面正常**（`VideoDecoder`/`PlayThreadMonitor` 日志佐证）。这条走的是 App 原生 bypass（`QuarkShareKit` → 播放器），证明「历史已有的资源可直接取链播放」，无需公开分享、无需转存。
- **夸克插件新增 `own:` 分支（代码已实现，编译进 dex，未真机单独验收）**：用户要「夸克源也要支持历史已有的」。在 `QuarkClient` 加 `searchOwn`（自己网盘按名搜索，深度≤3、最多 120 目录）、`inspectOwn`（目录/文件 → 剧集表）、`playOwn`（fid 直接取链，跳过转存）；`Quark.kt` 的 `searchContent` 把自己的网盘结果放前面（`vod_id=own:<fid>|<b64名称>|<是否目录>`），`detailContent` 产出 `qko|<fid>|...` 播放串，`playerContent` 识别 `qko` 走 `playOwn`。`:app:assembleDebug` 通过，APK 内 `quark-spider.jar` 的 dex 含 `searchOwn/playOwn/qko`；全量单测仍 328/328。**注意**：此分支依赖「播放页剧名 = 网盘文件名」触发，真机端到端未单独跑（当前播放页剧名是云初令/以他人之名，与网盘资源不匹配）；历史资源出画面走的是 App 原生 bypass 路径，非此插件分支。
- **社区源挂载（2026-12-22 00:51–00:55）**：用系统 python 对清单里 6 个非 GitHub 的影视配置地址做 HTTP 直连体检——5 个 200（小盒子4K、夏夏影视4K、肥猫、老刘备、小马），欧歌4K 连接重置、巧技 DNS 失败、饭太硬中文域名未转码。把 5 个可达源构造 `tvbox-routes.json` 写入电视（停 App 后 `adb push` + `run-as cp`，直写文件因 run-as shell 权限受限）：线路与直播页正确显示第2~6顺位（夏夏/肥猫/老刘备/小马标注「待授权插件」，因配置引用 spider.jar/JS）。源体检页识别出 **384 个点播站点**（社区源被解析展开），单站检测「爱看（官方）」→ `OK · 1301ms` 落盘 `tvbox-source-health.json`，证明体检链路对挂载后的站点可用。`community-sources.json` 已更新 8 条 status/lastChecked（5 enabled、2 dead、1 untried）。relay 频繁掉线导致部分 UI 抓取失败，但操作本身生效（结果文件可查）。
- **诚实结论**：夸克源「公开分享搜索→取链」端到端仍未通过（分享失效），但**账号历史资源可播已拿到出画面截图**；社区源已实际挂载并解析出站点、单站体检可用，未跑「体检全部」批量。

### 10.6 own: 分支链路验证 + 社区源站点级体检（2026-12-22 01:05–01:35）

**① 夸克插件 own: 分支——真机凭证驱动的链路验证（非 GUI 端到端）**

- 先校正一个事实：真机 APK（00:35 构建 / 00:37 安装）**已含** `own:` 分支。解包 `assets/quark-spider.jar` 的 `classes.dex`，`strings` 可见 `searchOwn / inspectOwn / playOwn / qko|`；此前"安装早于提交故不含"的判断有误（git commit 时间晚于代码写入时间）。
- 尝试 GUI 触发失败并定位到根因：PandaTv 搜索页走 `TitleSearchIndex`（本地/豆瓣内容库）+ 豆瓣 `search/movie`，**不搜网盘文件**；用全拼 `laizixingdeni`、首字母 `lxzndn` 搜《来自星星的你》均返回"没有找到相关内容"。而"我的夸克"里该片的播放器是 App 原生 bypass（无线路面板），无法手选夸克源。=> **本 App 的 GUI 无法把播放页剧名设为纯网盘文件名，故 GUI 端到端触发 `own:` 分支在当前产品形态下不可行**。
- 改用真机凭证驱动链路验证：从电视插件进程 `tvbox-plugin-data/.../cache/TV/.quark` 导出真实 ctoken（账号「萌菇凉123」），用 `tv-verify/own_branch_check.py` 复刻 `QuarkClient` 的 own 链路：
  1. `file/sort` 列根目录 → 命中 `来自星星的你 (2013)【2025-04-09】`（fid 前缀 d4654580…）；
  2. 递归下钻 `来自星星的你 (2013)` → `Season 1`，聚合出 **11 个 mkv**（S01E01E02 …）；
  3. `file/v2/play` 取首个文件直链 → **super / high / low 三档均可取**（`https://video-play-c-zb.drive.quark.cn/...`）。
- **证据分级（如实）**：
  - ✅ 已证明：`own:` 分支依赖的三段 API 链路在**真实账号数据**上全部返回有效数据（脚本 + 输出可复现）。
  - ⚠️ 未证明：插件 `Quark.searchContent/detailContent/playerContent` 的 `own:` 分支在真机独立进程里被 GUI 调用并执行到出画面（受上述产品形态限制）。
  - 结论：`own:` 分支**数据链路验证通过，GUI 端到端未验收**；不宣称"端到端通过"。

**② 社区源站点级体检（从 HTTP 可达性细化到站点级）**

- 新增独立工具 `resources/community/health_check.py`（不进 APK）：下载每个影视配置 → 展开 `sites[]` → 逐站点 `?wd=来自星星的你&ac=vod` 探测，结果写 `resources/community/community-health-report.json`（独立文件，不覆盖清单、不自动改 status）。
- 修复配置解析：JSON5 `//` 注释、尾随逗号、UTF-8 BOM、JSON 裸控制字符（`strict=False`）、中文域名 IDNA（饭太硬）。
- 结果（2026-12-22 01:26，每源上限 60 站）：4 个配置可取，合计探测 **ok 21 / fail 27 / skip-plugin 211**。
  - 小盒子4K 53 站（ok3/fail11/插件39）、夏夏4K 46 站（ok11/fail1/插件34）、小马 62 站（ok7/fail15/插件38）、老刘备 234 站（前60全插件站）、肥猫 40 站（全插件站）。
  - 欧歌4K/巧技 配置不可取（连接重置/DNS）；柒豪/牛虎/高天流云/饭太硬为仓库地址或中文域名，需手动取 raw（README 已说明）。
  - `skip-plugin` 是 `csp_*`/JS/需 jar 站点，纯 HTTP 无法判定，须在 App 内授权后由源体检页检测（此前已验证单站 OK·1301ms）。
- 报告**只记录、不预置、不自动禁用/移除**；失效站由使用者在 App「源体检」页自行处理。README 与 `community-sources.json` 的 notes 已同步摘要。

### 10.7 qist/tvbox 仓库吸收评估（2026-12-22 02:37–02:52）

- 对象：`https://github.com/qist/tvbox`（OK 影视/TVBox 配置合集）。完整评估落独立文件 `resources/community/qist-tvbox.md`；`community-sources.json` 新增 **13 条 `qist-*`**（7 影视配置 + 1 仓库 + 5 直播清单，均 `untried`，不预置、不自动启用）。
- 订阅地址用 CF Pages 镜像 `https://qist.wyfc.qzz.io/`：实测 29/29 URL HTTP 200（12 配置 + 6 jar + 9 直播 + 2 分享目录）；本机 `raw.githubusercontent.com` 全部 Connection reset。
- 构成：`jsm/dianshi/js/0825/0827/0821/0826/fty/367` 等配置（32–222 站），混合 HTTP 采集站 + `csp_*` 插件站 + ESM JS 站 + PY 站；jar 通过 `./jar/spider.jar;md5;…`、`pg_spider.jar`、`custom_spider.jar`、`fan.txt`(zip 改后缀) 相对引用；直播 txt/m3u；`json/quarkShare.json` / `ucShare.json` 为网盘分享目录。
- 兼容结论（对照 PandaTv 现状）：
  - ✅ HTTP 采集站直接可用：`jsm.json` 17 站实测 **9 ok / 8 fail**；`0825.json` 3/7 ok；`0827.json` 3/6 ok。
  - ⚠️ `csp_*` 站：导入后标「待授权插件」，线路页确认后由 `SpiderJarTrust` 校验下载运行；4 个 jar md5 与配置声明一致，dex 含 `com/github/catvod/crawler/Spider`（CatVod 兼容基础）；**未真机实测**。
  - ❌ PY 站（无 Python 运行时）；❌ ESM JS 站（qist 的 `js/` 用 `import ../lib/dual.js` drpy_js 模块，App 内置 classic drpy 明确拒绝 `import/export`，会 JS_ERROR）。
  - ⚠️ `rules` 代理 / `doh` / `ads` 字段 App 忽略；`367.json` spider 为中文域名（IDNA 风险）。
- 不收录：`9918.json`（含 17 个成人站）、`listx.txt/listx.m3u`（AV）、`js/` 成人脚本、`yo21.txt`（依赖本机 127.0.0.1:9978 代理）、`live/*.txt`（仅本省运营商内网）、`zb.txt`（混公众号推广）。
- 参考项（暂不接入）：`json/quarkShare.json`（夸克 5 组 21 分享）、`json/ucShare.json`（UC 4 组 4 分享）——其插件配置中心的 `{name,folders:[{shareId,folder}]}` 格式，App 暂不消费，可作 Phase 2 UC / 网盘资源目录参考。
