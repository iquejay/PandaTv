# 设计:夸克网盘播放支持选集

> 状态:**设计中,未实施**。用户 2026-12-20 确认先出文档评审,再决定是否动手。
> 目标:让网盘剧集(标准命名 `S01E01` / `第01集`)在播放页出现选集面板,切集零网络延迟,每集独立续播。
> 范围:只做选集。缓存单独立项(现有 `WarmMediaCache` 是 8MB 内存、重启即失,做不到离线)。

---

## 1. 现状与问题(源码实测)

当前网盘播放走 `PlayerScreen` 的 bypass 模式,但**没有选集**:

| 现象 | 源码位置 | 原因 |
|---|---|---|
| 选集按钮隐藏 | `PlayerScreen.kt:1450` | `episodesBtn.visibility = if ((episodeNumbers?.size ?: episodes ?: 0) > 1) VISIBLE else GONE`;surrogate `MediaItem` 只填 id/title/type/genres(`:262-267`),剧集字段全 null |
| 下一集按钮隐藏 | `PlayerScreen.kt:1623` | `nextEpisode()` 有 `if (bypass) return null` 守卫 |
| 切集无法工作 | `PlayerScreen.kt:921` | `loadAndStart()` 有 `if (bypass) { startBypass(); return }`,`startBypass()` 永远用传入的第一个 Playback |

真机截图佐证:OSD 只有 标题/画面比例/进度条/时间/播放/720P/倍速,无选集入口。

**结论**:网盘文件当前被当作单个视频处理,没有"剧集"概念。

---

## 2. 数据基础(都已具备,无需新增网络能力)

| 能力 | 来源 | 说明 |
|---|---|---|
| 剧集字段 | `Types.kt:65-74` `MediaItem` | `episodes` / `episodeNumbers` / `episodeTitles` / `episodeKeys` 原生支持 |
| 选集面板 | `PlayerScreen.kt:1813-1828` `Panel.EPISODES` | 用 `Rules.playableEpisodes(item)` 生成,`pick` 回调 `selectEpisode(N)` |
| 列目录 | `QuarkShareKit.kt:174 listFiles()` | 返回同目录 `QuarkFile(fid,name,dir,size,category)`,已实测可用 |
| 取直链 | `QuarkShareKit.kt:212 resolvePlay(fid,title)` | 已实测,返回按清晰度排序的 `List<QuarkPlay>` |
| 续播 | `Rules.kt:132 resumePosition` / `Rules.historyRecord` | 按 episode 或 episodeKey 记位置 |

---

## 3. 关键约束(踩过的坑,别再踩)

1. **`episodeKey` 必须是 64 位 hex** — `UserStore.kt:97` `EPISODE_KEY = Regex("[a-f0-9]{64}")`,写入历史时校验(`UserStore.kt:161`),不符抛 `INVALID_INPUT` → "保存失败" toast。
   - **对策**:夸克 fid 不塞进 `episodeKeys`;fid 只用于内存数组索引。历史 id 用 `historyId(fid)`(已是 `db-<数字>` 合法格式)。
2. **切集回调是同步的** — `Panel.EPISODES.pick = { selectEpisode(numbers[it]) }`(`PlayerScreen.kt:1827`),不能在这里做 suspend 取链。
   - **对策**:进入播放前并发预取全部集的直链,存内存;切集时纯内存切换。
3. **历史按 id 去重** — `UserStore.kt:116` `filter { it.id != e.id }`,一个 id 只存一条。
   - **对策**:每集独立 `historyId(fid)`,各自记进度,互不覆盖。
4. **正常播放路径零回归** — `PlayerScreen` 是 1948 行主业务类,所有改动必须在 `if (bypass)` 分支内。

---

## 4. 方案设计

### 4.1 数据流

```
我的夸克(目录浏览)
  └─ 点视频 f → 列同目录文件 → 解析集号 → 聚合成剧集列表(≥2集)
       └─ 并发 resolvePlay(每个 fid) → List<List<Playback>>(按集号索引)
            └─ openPlayer(第1集Playback, 剧名, 第1集清晰度, 剧集数组)
                 └─ PlayerScreen bypass:
                      surrogate.episodes = N, episodeNumbers = 1..N
                      selectEpisode(N) → 从内存数组取第N集 → startExoPlayer
```

### 4.2 新增文件(纯逻辑,零上游冲突)

**`tvbox/QuarkEpisodeParser.kt`**
- `fun parseEpisode(name: String): Int?` — 正则依次匹配:
  - `S\d{1,2}E(\d{1,3})`(大小写不敏感)
  - `第\s*(\d{1,3})\s*集`
  - `[Ee]p?[ _-]?(\d{1,3})`
  - 纯数字前缀/后缀兜底(如 `01.mkv`)
- `fun group(files: List<QuarkFile>): EpisodeGroup?` — 按"去掉集号后的剧名"聚合,≥2 集才返回;集数上限 100(`MAX_EPISODES`),超出截断并提示。
- `data class EpisodeGroup(val title: String, val episodes: List<Entry>)` / `Entry(val number: Int, val file: QuarkFile)`

### 4.3 改动文件(最小锚点)

| 文件 | 改动 | 行数估计 |
|---|---|---|
| `Screen.kt` | `Navigator.openPlayer` 加可选参数 `episodes: List<EpisodePlaybacks> = emptyList()` | +1 |
| `MainActivity.kt` | `openPlayer` override 透传新参数给 `PlayerScreen` | +1 |
| `MyQuarkScreen.kt` | `play()` 改为:列同目录 → `group()` → 并发取链 → 传剧集数组 | ~+30 |
| `PlayerScreen.kt` | 构造加 `bypassEpisodes`;surrogate 填剧集字段;`selectEpisode`/`nextEpisode`/`loadAndStart` 的 bypass 分支改为切内存数组 | ~+25 |

`EpisodePlaybacks` 定义在 `QuarkEpisodeParser.kt` 或独立 data class:`data class EpisodePlaybacks(val number: Int, val title: String, val historyId: String, val playbacks: List<Playback>)`。

### 4.4 PlayerScreen 内部改造细节

- 构造新增 `bypassEpisodes: List<EpisodePlaybacks> = emptyList()`,字段 `private val bypassEpisodes`
- surrogate item 构造时,若 `bypassEpisodes.size > 1`:
  - `episodes = N`,`episodeNumbers = (1..N).toList()`,`episodeTitles = 各集文件名`
  - **不填** `episodeKeys`(避开 hex 校验)
  - `id = bypassEpisodes.first().historyId`
- `startBypass()` 增加一个按集号取 Playback 的入口:`fun startBypassAt(episode: Int)` — 从 `bypassEpisodes` 取对应 `playbacks`,更新 `playbackData`,调 `startExoPlayer`。
- `selectEpisode(N)`:`if (bypass) { saveHistory(); episode = N; startBypassAt(N); return }` — 不调 `loadAndStart`(会走内容库)。
- `nextEpisode()`:`if (bypass) return if (bypassEpisodes.size > 1 && episode < bypassEpisodes.size) episode + 1 else null`
- `updateHeader` 里切集时更新 surrogate.id 为对应集的 `historyId`(续播按集命中)。

### 4.5 续播策略

- 每集独立 `historyId(fid)` → 各自进度,互不覆盖。
- 选集面板记住"当前看到第几集"靠 history 的 episode 字段(每个 historyId 下 episode 固定为该集号简化处理,或统一用 1 + episodeKey 区分——**待实施时定**)。
- **不进首页"继续观看"**:网盘 id 不在内容库,首页点进去无法解析。这是已知限制,不追求。

---

## 5. 风险与边界

| 项 | 处理 |
|---|---|
| 只有 1 个视频 / 命名不符 | `group()` 返回 null → 走现有单视频路径,行为完全不变,零回归 |
| 集数很多(>100) | 截断 + 状态提示,避免预取过多 |
| 预取耗时 | 并发 `resolvePlay`,进度条提示"正在准备 N 集";首播可能多等 1-2s |
| 直链时效 | 预取的直链若隔很久才切到,可能鉴权过期(412)→ 失败重试时对该集重新 `resolvePlay` 兜底 |
| 正常播放回归 | 所有分支在 `if (bypass)` 内;分步验证:① 网盘选集出画面 ② 正常剧集播放无回归 |

---

## 6. 验证计划(需电视唤醒 + 多集样本)

1. 编译通过(`./gradlew assembleDebug`)
2. 装机,进入有多集剧集的目录 → 点播 → 确认选集按钮出现
3. 选集面板 → 切到第 2 集 → 确认出画面、标题/集号正确
4. 下一集按钮可用
5. 退出重进 → 各集续播位置独立
6. 正常剧集播放路径无回归(探测流程照常)
7. 单视频文件播放无回归(选集按钮仍隐藏)

---

## 7. 待用户确认的开放问题

1. 剧集命名规则是否覆盖你的实际文件?(已选"标准 S01E01 / 第01集",实施时按此正则)
2. 真机验证用哪个网盘目录的多集剧集?需要唤醒电视后指路。
3. 预取全部集 vs 切集时按需取链 — 本方案选预取(切集零延迟),若你更在意首播速度可改按需。

---

## 8. 追加设计决定(2026-12-20)

### 8.1 效果稿覆盖的全部页面
用户要求把夸克作为源融合进 App 的所有页面都出效果图。完整效果稿 `episode-mockup.html` / `episode-mockup.png`(6 屏):

| 屏 | 页面 | 关键改动 |
|---|---|---|
| 1 | App 通用搜索 | 新增「夸克网盘」筛选 Tab,夸克结果带竹青角标,与豆瓣结果混排,点选直接播放 |
| 2 | 网盘搜片 | 主按钮「▶ 转存并播放」= 转存→解析直链→自动播放,「仅转存」为次按钮 |
| 3 | 我的夸克 | 只显示视频 + 含视频目录(见 8.2) |
| 4 | 播放页·选集 | 选集面板(12 期网格/当前高亮/看过带进度/圆点=最新) |
| 5 | 播放页·下一集 | OSD 左侧「下一集 ▶」,零缓冲,末集隐藏 |
| 6 | 单视频 | 选集/下一集均隐藏,零回归 |

OSD 按钮真实布局(源码 `PlayerScreen.kt:665-704`):时间行=进度条+时间(时间在后);按钮行左组=播放/暂停→下一集,中间弹簧留白,右组=选集→线路→清晰度→倍速。效果稿必须对齐此顺序。

### 8.2 我的夸克:默认只显示视频(新需求)
**现状**:`MyQuarkScreen.load()`(`MyQuarkScreen.kt:153-165`)把 `listFiles()` 返回的**所有项**全列出——非视频文件(图片/文档/压缩包)和不含视频的目录都会显示。

**需求**:默认只显示 ① 视频文件 ② 含视频的目录;非视频文件、不含视频的目录一律隐藏;顶部标注已隐藏数量。

**实现要点(待实施)**:
- 目录"含视频"判断:对子目录递归/惰性 `listFiles()` 判断是否存在视频(注意层级深度与网络开销,可限制递归深度或加缓存)。
- 过滤在 `load()` 拿到 files 后、排序前做;status 文案改为"显示 N 项 · 已隐藏 M 个非视频"。
- 空目录判定随之变化:过滤后为空则提示"该目录没有可播放的视频"。
- 不改 `buildRow`,仅在数据层过滤,零回归。
- 可作为新文件 `tvbox/QuarkVideoFilter.kt` 承载过滤逻辑,降低冲突面。

---

## 九、实施修订（2026-12-20 真机联调后）

按真实网盘文件联调，推翻/修正了上文几处设计假设：

**9.1 命名必须兼容真实形态（不要固定格式）**
- 来自星星的你：`来自星星的你 - S01E01E02 - 第1-2集.mkv`（一文件两集，连集）
- 现在就出发：`第1期上：…`、`2026.12.06.第9期下：…`、`第4期还有加更：…`、`第9期超前彩蛋：…`、`先导片上：…`
- 解析器按"集号 + 版本限定词（超前彩蛋/上/中/下/完整版/加更/还有加更）"抽取，标签用文件名提炼（`第1-2集`、`第9期下`），同一期多版本各算一条并按时序排序；`先导片` 排最前。
- 集号在聚合后重排为 1..N（连续），规避上游 `Rules` 用 `episodeTitles[n-1]` 取值、要求连续的假设。

**9.2 切集改为"切集时刷新该集直链"**
- 原方案"预取全部集直链、切集纯内存"实测失败：预取的直链/Cookie 有时效，切集时播到黑屏（时长/进度正常但无画面）。
- 现方案：`switchBypassAt()` 切集时异步重新 `resolvePlay`（约 1 秒）后再起播，失败回退预取结果。预取保留用于兜底与加速判断。

**9.3 点击哪一集就从哪一集开始**
- `openPlayer(..., startEpisode)` 透传到 `PlayerScreen.bypassStartEpisode`；`MyQuarkScreen.play()` 用被点文件的 fid 找起始集，不再总是从第 1 集播。

**9.4 清晰度映射与坏流规避**
- 夸克 `resolution` 标签与实际像素不符（实测 super≈720p、high≈480p），`QuarkPlaybackMapper` 按实测映射；切集一律优先最高档直链，不用按画面尺寸回填的 `actualQuality` 反选（会选到低档黑屏流）。
- `MyQuarkScreen.playbacksOf()` 在有更高档候选时过滤掉 Q480P（low/normal/high 转码实测黑屏）。

**9.5 已验证**
- 我的夸克视频过滤：根目录显示 6/隐藏 5；Season 1 显示 11 项。
- 来自星星的你：选集面板 11 项（第1-2集…第21集），点选切集出画面、下一集按钮切集出画面、每集独立续播、720P。
- 现在就出发（X现在JCF 第4季）：43 期，排序 先导片上/下 → 第1期上/下/加更/还有加更 → … → 第10期；点哪期播哪期、切集出画面、4K。

---

## 十、正片 / 加更·先导 区分（2026-12-21 新增，已实施）

**问题**：综艺目录里正片（第N期上/下）和衍生内容（先导片、加更、还有加更、超前彩蛋…）混在一个列表里，「共 43 期」把加更也算成一期，下一集还会从正片跳进加更。

**方案（用户选「面板顶部切 Tab」）**：
- **识别**：`QuarkEpisodeParser.parse()` 给每集加 `main` 标记。限定词为空或只有「上/中/下」→ 正片；先导片/先导/序章/番外、加更/还有加更、彩蛋/超前彩蛋、花絮、未播、完整版/纯享版 → 衍生。`Entry.main` → `EpisodePlaybacks.main`（默认 true）。
- **展示**：`PlayerScreen` 仅在「正片和衍生都有、且 ≥2 集」时，选集面板标题下方出现两个 Tab：`正片 N` / `加更·先导 M`。
  - 打开面板自动落在当前集所在 Tab（正在看先导/加更就落第二个 Tab），并高亮当前集。
  - 面板标题随 Tab 变：`正片 N 期` / `加更/先导 M 条`。
  - 操作：列表首行继续按 ↑ → 焦点到 Tab 行；← → 切 Tab（内容立即重建，焦点留在 Tab）；↓ 进入列表。Tab 焦点/选中态复用 `Theme.optionLabel`（白底=焦点，竹青=选中）。
  - 纯剧集（如《来自星星的你》）没有衍生内容 → 不显示 Tab，面板与之前完全一致。
- **下一集 / 自动连播**：`nextEpisode()` 只在当前集同组内取下一集——正片：第7期上 → 第7期下 → 第8期上，不再跳进加更；衍生：先导片上 → 先导片下 → 第1期加更 → …。最后一集正片时「下一集」隐藏。

**真机验证（X现在JCF 第4季，43 个视频）**：
- 面板 Tab：`正片 20` / `加更·先导 23`；正片 Tab 只列第1期上/下…第10期下；加更·先导 Tab 列先导片上/下、第1期加更、第1期还有加更…
- 正在看「第7期下」打开面板 → 自动停在正片 Tab 并高亮第7期下；正在看「先导片上」打开面板 → 自动停在加更·先导 Tab。
- ↑ 到 Tab、→ 切到加更·先导 Tab（焦点留在 Tab）、↓ 进列表、选中「第1期上」切集出画面（4K）。
- 「下一集」从第7期上 → 第7期下（跳过第7期加更）。
- 回归：《来自星星的你》面板无 Tab、列表与之前一致。

**未做 / 可调**：Tab 数量固定 2 个（正片 / 全部衍生）；若以后想再拆「先导」和「加更」为独立 Tab，只需在解析层细化 `kind` 枚举。
