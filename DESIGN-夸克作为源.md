# 设计：夸克网盘作为「内置源」

- 日期：2026-12-21
- 分支：`feature/quark-as-source`
- 状态：待确认（先设计，未写代码）
- 前置：`feature/pandatv-quark-bridge` 已提交 `b223542`（详情页「网盘源」入口）

---

## 一、要解决什么

前面几轮做下来的夸克能力（搜分享 → 转存 → 直链 → 选集/下一集/续播/综艺 Tab）都是功能本身可用，但接入方式是「外挂」的：

| | 原 App 的源模型 | 现在的夸克 |
|---|---|---|
| 入口 | 统一搜索 → 详情 → 播放；线路在播放页切换 | 顶栏「网盘搜片」「我的夸克」、详情页「网盘源」按钮+弹窗，三处独立 |
| 取流 | `PlaybackService` 聚合并选源、选线路、解析 | `PlayerScreen` 的 bypass 分支直接塞 `Playback`，跳过内容库/线路 |
| 历史 | 历史挂在条目 id 上，历史页/继续观看可用 | 用 `db-<hash>` 替身 id，历史页查不到豆瓣条目被过滤掉 |
| 选集 | 条目集数 + `Rules` | 平行的一套 `EpisodePlaybacks` / `QuarkEpisodeParser` |
| 搜索 | 搜片页聚合各源 | 搜片页搜不到夸克 |

结果：夸克看过的片，历史里没有；搜片搜不到；线路面板选不到；还额外维护一套播放器分支。**要把夸克收敛回原 App 的「源」里**。

### 目标

1. 夸克成为原 App 的一个**内置源**（名字「夸克网盘」），在播放页「线路」面板可选，和其他源并列切换。
2. 搜索、详情页、历史、自动连播、选集全部走原有通道，不再需要 bypass。
3. 综艺的正片/加更分组、选集标签、下一集同组规则保留，不因收敛而退化。
4. 对上游代码的改动保持最小（新增逻辑放新文件，只留少量钩子），方便后续合主分支。

### 非目标（本轮不做）

- 离线缓存/下载；
- 手机端/桌面端（只做 TV 端）；
- 把夸克写成 facat.json 里的 `csp_*` 蜘蛛站点（见第四节）；
- 改动第三方网盘搜索源本身。

---

## 二、源码里的「源」是怎么走的

以现有 TVBox 配置（例如 `facat.json`，40 个 `sites`，每项 `key/name/type/api/ext`）为例，TV 端一条完整的取流链路：

```
SearchScreen / DetailScreen「播放」
        │  nav.openPlayer(item.id, episode, episodeKey)
        ▼
PlayerScreen ──► PlaybackService.resolve(item, episode, ...)
                        │
                        ├─ candidates(item)          候选聚合（带缓存）
                        │    ├─ searchBuiltInCandidates   内置规则源（SourceRules.sources，CMS API）
                        │    └─ searchCustomRouteCandidates 自定义 TVBox 源（type 3 spider → CustomRouteResolver.search/detail/play）
                        │    → List<Candidate(source, vodId, lines: List<Line>, ...)>
                        │
                        ├─ attempts(item, ep)        把候选展开成 Attempt(source, line, Episode)
                        │
                        ├─ sources(item, ep)         → PlaySources(list, current) ──► 播放页「线路」面板
                        │
                        └─ choose(...) → resolveAtVersion(...)
                              ├─ 剧集带 tvBoxSiteKey → customRoutes.play(site, flag, id) → Playback(url, format, headers…)
                              └─ 否则 probeMedia(Episode, source, ...) → Playback(url, format, headers…)
```

关键类型（`tv/app/src/main/java/app/panda/tv/playback/PlaybackService.kt`）：

| 类型 | 字段 |
|---|---|
| `PlaySource` | `key, name, api, enabled, priority, mediaHeaders…` |
| `Candidate` | `source, vodId, lines: List<Line>, dubbed, weak…` |
| `Line` | `name, episodes: List<Episode>` |
| `Episode` | `title, url, format("hls"|"mp4"|"tvbox"), number, tvBoxSiteKey, tvBoxPlayFlag, tvBoxRawId` |
| `Playback` | `url, format, sourceKey, quality, headers, publicMedia, mediaHeaderAddress…` |

现有 `Playback` 已经支持带请求头的源：`PlayerScreen.startExoPlayer` 在 `!pb.publicMedia && pb.headers.isNotEmpty()` 时用 `DefaultHttpDataSource` 下发 UA 和额外头。夸克直链需要的 `Cookie`（含 `Video-Auth` 和轮换后的 `__puus`）、`Referer`、`Origin`、`User-Agent` 已经在 `QuarkPlaybackMapper.QuarkPlay.toPlayback()` 里组装好了。**播放内核这一层不需要为夸克做任何事**，bypass 只是绕过了前面的取源服务。

历史相关：正常播放写历史的 id 是 `mediaItem.id`（豆瓣条目 id），历史页用 id 去豆瓣库查条目展示；夸克现在用 `db-<hash>` 替身 id，所以历史页查不到 → 被过滤。

---

## 三、目标架构

```
                ┌────────────────────────────────────────────────────────┐
  SearchScreen  │  PlaybackService                                       │
  DetailScreen  │   candidates(item)                                     │
      │         │     ├─ 内置规则源（CMS）                               │
      │         │     ├─ 自定义 TVBox 源（spider）                       │
      │         │     └─ ★ QuarkSourceProvider.search(item, hints) ──┐   │
      │         │          WolfShareIndex.search(title) → inspectShare│  │
      │         │          → Candidate(source=quark, lines=[quark])   │  │
      │         │            Episode(format="quark", url="quark://…") │  │
      │         │   sources(item, ep) ──► 线路面板：… / 夸克网盘        │  │
      │         │   resolve(item, ep, from="quark:…")                  │  │
      │         │     └─ ★ resolveQuark(episode)  ◄────────────────────┘  │
      ▼         │          ensureSaved(share) → locate → 取该集 fid       │
  PlayerScreen ─┴─►        resolvePlay(fid) → 最高档流 → Playback(         │
   （统一播放器）             url, headers(Cookie/Referer/UA),              │
                             sourceKey="quark:<shareId>",                 │
                             episodePlan=[选集标签/分组] )                  │
                            → startExoPlayer（现有 header 分支）            │
```

### 3.1 夸克是内置源，不是 `csp_*` 站点

- 注册为**内置源**：`key = "quark"`，显示名 `夸克网盘`；不读 facat.json 的 `sites`，不需要 `spider` JAR，不依赖 `127.0.0.1:9978`。
- facat.json 里的 `PanMarket/米搜/盘搜` 等网盘站只是「搜分享」，播放要跳网盘 App，且依赖猫影视 DEX 蜘蛛；**它们照旧走 TVBox 通道，不参与我们的夸克播放**。
- 在源管理里的呈现：和外部站点一样的开关/排序项（内置源置顶，可关）。用户想关掉夸克源时一键关闭，搜索/线路就不再出现。

### 3.2 搜索阶段不落盘（只搜、不转存）

`QuarkShareKit` 现有 `saveShare()` 内部已经调了 `share/sharepage/detail` 拿文件列表。把它拆出一个**只读**方法：

```kotlin
// 新增：只看不转存
suspend fun inspectShare(shareUrl: String, dirFid: String = "0", page: Int = 1): Result<ShareListing>
// ShareListing(title, entries: List<ShareEntry(fid, name, dir, size, shareFidToken)>)
```

`QuarkSourceProvider.search(item, hints)`：

1. 用 `ShareSearchSource.search(item.title)` 拿分享命中（已有 `WpzSouSearch`，可多源）；
2. 过滤标题匹配的 top N（建议 ≤2 条，按 4K/大小/更新时间排序保留），逐条 `inspectShare` 看目录/文件；
3. 若是目录：列出目录内视频（必要时二级目录），交给 `QuarkEpisodeParser.group()` 得到集号、标签、`main` 分组；
4. 生成 `Candidate`：
   - `source = PlaySource(key="quark", name="夸克网盘", …)`
   - `vodId = shareId`
   - `lines = [Line("夸克网盘", episodes)]`，`Episode(format="quark", title=label, number=重排后的 1..N, url="quark://<shareId>?n=<number>", tvBoxPlayFlag=<main/extra>)`
5. 失败/未登录/没搜到 → 返回空列表，不报错、不弹窗，不阻塞其他源。

> 这一步只产生「候选」，不往用户网盘里塞任何东西。`inspectShare` 结果按 shareId 缓存（建议 10 分钟）。

### 3.3 播放时才转存（`resolveQuark`）

`resolveAtVersion` 在 `episode.format == "quark"` 时走新分支：

```
resolveQuark(episode, source):
  1. 查本地缓存 quark-saved.json：shareId → 已转存的目录 fid（没有则继续）
  2. 未转存：kit.saveShare(shareUrl) → SaveResult(topFids…) → QuarkSavedLocator.locate(...)
  3. 转存结果写入 quark-saved.json（shareId → targetFid/名称），下次免重复转存
  4. 取该集 fid：
       - 目录型：listFiles(目录) → QuarkEpisodeParser.group → 按 number 找 fid
         （若目录内容与搜索时一致，可直接用搜索阶段拿到的 fid；不一致再回退查一次）
       - 单视频型：直接是那个文件 fid
  5. kit.resolvePlay(fid, title) → 选流（沿用 QuarkPlaybackMapper 的映射与 Q480P 过滤，固定取最高档）
  6. 返回 Playback(url, format, headers=Cookie/Referer/Origin/UA, quality,
                  sourceKey="quark:<shareId>", episodePlan = 选集标签/分组)
```

- **失败兜底**：未登录 → 抛出 `Copy` 可读提示（“夸克网盘未登录，请在设置里扫码”），播放页走现有的错误/重试提示；转存失败/取链失败 → 抛可读原因，线路可切回其他源。
- **直链时效**：直链必须现取，不缓存进 Episode；`PlaybackService` 的解析缓存对 `quark:` 源设置更短 TTL（建议 1–2 分钟），超时重新 `resolveQuark`。
- **转存去重**：同一 shareId 只转存一次（`quark-saved.json` + 内存缓存）。
- **空间**：转存整目录（如 43 个文件）到「来自：分享」，与现在的行为一致。

### 3.4 线路面板里的呈现与选源策略

- 有夸克候选时，`sources(item, ep)` 自动多出「夸克网盘」一项（`From` 参数即可切，`selectSource` 走现有逻辑）。
- **默认不抢其他源**：夸克候选排在列表末尾，只有其它源都没有/都失败时才自动落到夸克；也可以在线路面板手动选「夸克网盘」。设置里加一个开关「优先使用夸克网盘」（默认关）。
- 记住用户上次选的线路（`selectedLines` / `selected` 已按 `item.id:episodeKey` 存）。
- 综艺集数：夸克解析出来的集数 N 可能多于/少于豆瓣条目的集数。`Episode.number` 使用**夸克自己的 1..N**；线路切换时 `PlaybackMatchers` 按数字对齐，豆瓣只标“全 20 集”时不受影响；若豆瓣集数少且用户从豆瓣选集点集，按数字序号对齐到夸克同一 number（对齐不到则停在第 1 集并提示）。

### 3.5 统一选集面板与「正片 / 加更」Tab

现在综艺 Tab 依赖 bypass 的 `bypassEpisodes`。收敛后不能再依赖它，所以给 `Playback` 增加一个**可选的选集方案**（新文件，字段带默认值，不影响其他源）：

```kotlin
data class EpisodeSlot(
    val number: Int,      // 1..N
    val label: String,    // “第1期上”“先导片下”
    val main: Boolean,    // 正片/衍生
)
// Playback 新增字段（默认 null）
val episodePlan: List<EpisodeSlot>? = null
```

`PlayerScreen` 的选集面板：当 `playbackData.episodePlan != null` 时，用它出标签、出 Tab、决定下一集同组规则；否则走原来的 `Rules.playableEpisodes` / `episodeTitles`。这样正片/加更 Tab、下一集只走同组的逻辑**原样保留**，只是数据源从 `bypassEpisodes` 换成 `Playback.episodePlan`。

### 3.6 历史与续播

- 从**豆瓣条目**进播放：`item.id` 就是豆瓣 id，历史正常写入、历史页正常显示、首页继续观看正常。夸克的 `db-` 替身 id 不再需要。
- 从**「我的夸克 / 网盘搜片」**点播：先按文件/目录名去豆瓣目录搜同名条目（复用搜片），命中则 `openDetail(匹配条目)` 并默认选夸克线路（可带 `q` 标记让播放直接落到夸克）；没命中时保留现在的 bypass 兜底（并记 `db-` 历史），后续再决定是否给历史页加「网盘记录」展示。
- 每集进度：统一播放器按 `item.id + episode` 写历史（与现在普通源一致）；用户从第 5 集进，下次进第 5 集续播。

### 3.7 入口收敛

| 现有入口 | 收敛后 |
|---|---|
| 顶栏「网盘搜片」 | 保留（网盘资源是独立场景），但点结果改走「匹配豆瓣条目 → 详情 → 夸克线路」；匹配不到才 bypass |
| 顶栏「我的夸克」 | 保留为文件/转存管理；点视频同样走匹配 → 详情 → 夸克线路 |
| 详情页「网盘源」按钮 | Phase 1 保留为快捷入口（等价于在线路里选夸克并播放）；Phase 3 删除或收成一个小角标 |
| `PlayerScreen` bypass 分支 | Phase 3 删除，只保留统一播放器 |
| `db-<hash>` 替身 MediaItem | 不再作为主路径；仅「匹配不到豆瓣条目」时兜底 |

---

## 四、和 `facat.json` 这类 TVBox 配置的关系

- 不动 `facat.json`，不往里加夸克站点。它是猫影视格式：`sites[].type=3 + api=csp_xxx` 走 DEX 蜘蛛（`TvBoxSpiderRuntime`），和我们的 native 夸克源是两套东西。
- 用户看到的「源」列表里，夸克内置源和 facat 的站点都叫「源」，都在线路面板可选，但实现上一个是 native provider、一个是 spider site。
- 若以后想支持「TVBox 配置里声明一个网盘源」，可以再抽象一层 provider 配置；本轮不做。

---

## 五、分期与验收

### Phase 1：播放（核心收敛）

- 新增：`QuarkSourceProvider.kt`（搜 → 候选）、`QuarkResolve.kt`（转存/定位/取链/Playback 组装 + 已转存缓存 `quark-saved.json`）、`QuarkShareKit.inspectShare()`。
- 修改（少量钩子）：
  - `PlaybackService`：构造参数加 `extraProviders: List<SourceProvider> = emptyList()`；`searchCandidates` 聚合内置/自定义之外加 provider；`resolveAtVersion` 在 `format=="quark"` 时走 `resolveQuark`；`Playback` 加 `episodePlan`（带默认值）或单独的侧通道。
  - `PlayerScreen`：选集面板/下一集支持 `episodePlan`。
  - `PandaTvApp`：把 `QuarkSourceProvider` 注入 `PlaybackService`。
- 验收（真机）：
  1. 搜「来自星星的你」→ 豆瓣详情 → 播放 → 线路面板出现「夸克网盘」；选它 → 转存+取链播放出画面（720P）。
  2. 线路切回豆瓣源或其他 TVBox 源正常；再切回夸克正常。
  3. 选集面板 1..N 标签正确；下一集出画面；退出重进同一集续播命中。
  4. 历史页出现该片，显示看到第几集/进度；首页继续观看可点回。
  5. 综艺（现在就出发）：选集面板有「正片 / 加更·先导」Tab；下一集只在同组走。
  6. 未登录夸克时：不出现夸克线路（或线路切换时给出扫码提示），其他源不受影响。
  7. 单视频/普通剧集/「我的夸克」回归正常；无 FATAL。

### Phase 2：搜索融合 + 入口归位

- 搜片页结果里加夸克网盘分组/角标（可以按需加载，不阻塞豆瓣主结果）。
- 「我的夸克 / 网盘搜片」点播 → 匹配豆瓣条目 → 详情 → 夸克线路；匹配不到的才 bypass。
- 详情页「网盘源」改为快捷入口（等价选夸克线路）或去掉。
- 验收：搜片页能直接看到夸克结果并进入详情播放；历史正常。

### Phase 3：删 bypass

- 删 `PlayerScreen` 的 bypass 字段/分支、`DetailQuarkPanel` 弹窗、`db-` 主路径；`OpenPlayer` 接口收敛回 `nav.openPlayer(id, episode, episodeKey)`。
- 更新 `MERGE-UPSTREAM.md`：改动点/钩子清单、新增文件清单。
- 验收：全部 Phase 1 用例 + 无 bypass 路径；`assembleDebug` 干净。

---

## 六、风险与未决问题

| 风险 | 说明 | 应对 |
|---|---|---|
| 分享内容探测成本 | 每个候选要 `inspectShare`，可能多请求 | 只取 top 1–2、缓存 10 分钟、超时快速放弃 |
| 标题匹配不准 | 同名/多版本分享 | 沿用现有标题匹配过滤；多个候选可由线路面板/搜索结果让用户选 |
| 转存重复/占空间 | 每次都要存进「来自：分享」 | `quark-saved.json` 按 shareId 去重；已转存直接复用到目录 |
| 直链过期 | 夸克直链小时级，CDN 校验 Cookie/UA/Referer | 播放时现取；`quark:` 源解析缓存 TTL 调短；失败重取一次 |
| 豆瓣集数与夸克集数不一致 | 如豆瓣标 20 集、网盘 43 条 | Episode 用夸克自己的 1..N；豆瓣选集按 number 对齐，对齐不到提示并落第 1 集 |
| 上游合并冲突 | `PlaybackService`/`PlayerScreen` 有改动 | 新逻辑放新文件；`PlaybackService` 只加 provider 钩子与 quark 分派；字段带默认值；改动点写进 `MERGE-UPSTREAM.md` |
| 未登录/授权失效 | 扫码在设置里做 | 源不可用时静默返回空；resolve 时抛可读提示 |

**待用户确认的点**：

1. 默认策略：夸克只作为「可选线路 + 兜底」，还是设置里给「优先用夸克」开关？（建议前者默认，后者开关，默认关）
2. 「我的夸克 / 网盘搜片」点播：是否接受“先匹配豆瓣条目再进详情（历史更好）”，匹配不到才走原 bypass？
3. 详情页「网盘源」按钮：Phase 2 起是删掉（线路面板里就有）还是保留成快捷入口？
4. `Playback` 加 `episodePlan` 字段 vs 放侧通道 map：我倾向直接加带默认值的字段，但合并上游时 `Types.kt` 的改动比其他文件更容易冲突；如更在意零冲突，可换成 `PlaybackService.quarkPlan(sourceKey)` 侧通道。

---

## 七、涉及文件清单

**新增**
- `tv/.../tvbox/QuarkSourceProvider.kt` — 内置源：搜索分享 → 只读探测 → Candidate/Line/Episode
- `tv/.../tvbox/QuarkResolve.kt` — 转存/定位/取链/Playback 组装 + `quark-saved.json`
- `tv/.../tvbox/QuarkShareKit.kt` 内新增 `inspectShare()`（只读）
- `tv/.../ui/…` 或 `Playback.episodePlan` 的数据类（按第六节第 4 条定）

**改动**
- `tv/.../playback/PlaybackService.kt` — provider 钩子、`format=="quark"` 分派、缓存 TTL
- `tv/.../ui/PlayerScreen.kt` — 选集面板/下一集读 `episodePlan`；Phase 3 删 bypass
- `tv/.../model/Types.kt` — `Playback.episodePlan`（可选）
- `tv/.../PandaTvApp.kt` — 注入 provider
- `MERGE-UPSTREAM.md` — 更新改动点

**复用（不改或微调）**
- `QuarkShareKit`（saveShare/listFiles/resolvePlay）、`QuarkPlayPrepare`、`QuarkSavedLocator`、`QuarkEpisodeParser`、`QuarkPlaybackMapper`、`QuarkVideoFilter`、`WpzSouSearch`、`DetailQuarkPanel`（搜索逻辑）
