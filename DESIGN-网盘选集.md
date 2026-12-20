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
