# 设计 A · PlayerScreen bypass 模式（网盘播放入主播放器）

> 目标：让夸克网盘播放复用官方 `PlayerScreen` 的 OSD/焦点/倍速/续播/片头片尾/清晰度/缓冲重试，
> 删除独立的 `DirectPlayerScreen`。状态：**已实施并在小米电视实测通过（2026-12-20）**。
>
> 实施修正（相对本文档初稿）：
> - §6 的 `quark:<fid>` 历史 id 会触发 `UserStore.VALID_ID = ^db-\d{1,16}$` 校验失败，导致「保存失败」toast。
>   实际改为 `db-<fid.hashCode 绝对值 % 1e15>`，复用主历史成功，续播实测从 00:14 恢复。
> - 接口最终形态：`openPlayer(playback, title, candidates)`，title 与 candidates 一并传入。
> - 三步（出画面/清晰度/续播）分 commit 实施：`1d1c514`、`2df97da`。

## 1. 核心结论（基于源码实测）

`PlayerScreen` 的数据源层**原生支持带鉴权头的直链**——`startExoPlayer()`（`PlayerScreen.kt:1064-1075`）：

```kotlin
val source = if (!pb.publicMedia && (pb.headers.isNotEmpty() || pb.sourceKey?.startsWith("tvbox:") == true)) {
    val ua = pb.headers.entries.firstOrNull { it.key.equals("user-agent", true) }?.value ?: ...
    val extraHeaders = pb.headers.filterKeys { !it.equals("user-agent", true) }
    val httpFactory = DefaultHttpDataSource.Factory()
        .setUserAgent(ua).setDefaultRequestProperties(extraHeaders)   // ← Cookie/Referer/Origin 全在这
    ...
}
```

`Playback`（`Types.kt:137-155`）有 `url/format/headers/quality/qualities`，**完全装得下** `QuarkPlay`。
所以 A 的技术障碍不在数据源，而在 `PlayerScreen` 围绕 `MediaItem` 的业务外壳。

> 交接文档 §8 两处过时：① `douban.subject()/prepareItem()` 在 `MainActivity.openPlayer`（:635-646），不在 PlayerScreen；
> ② 说 Playback 装不下是错的。设计以源码为准。

## 2. 接口设计

### 2.1 Navigator 新增（Screen.kt）
```kotlin
fun openPlayer(playback: Playback)   // bypass 入口；与现有 openPlayer(id, episode, episodeKey) 重载
```
保留 `openDirectPlay(candidates)` 直到切换完成；最终删除 `DirectPlayerScreen` 与 `openDirectPlay`。

### 2.2 MainActivity
```kotlin
override fun openPlayer(playback: Playback) {
    // 跳过 recovery 检查与 22s 线路探测，直接 push
    pushScreen(PlayerScreen(this, this, playback = playback))
}
```

### 2.3 PlayerScreen 构造（新增可选参数，不改现有签名）
```kotlin
class PlayerScreen(
    ctx, nav,
    initialItem: MediaItem? = null,        // 改为可空
    initialEpisode: Int = 1,
    restored: Bundle? = null,
    playback: Playback? = null,            // ★ bypass 入参
) : Screen(ctx, nav) {
    private val bypass = playback != null
}
```
- 正常路径：`initialItem` 非空、`playback == null`，行为与现在逐字一致。
- bypass 路径：`playback` 非空，`initialItem == null`。

## 3. QuarkPlay → Playback 映射（在 MainActivity 或新增 mapper）

```kotlin
private fun QuarkPlay.toPlayback(quality: Quality?): Playback = Playback(
    url = url,
    format = if (format.contains("m3u8") || url.contains(".m3u8")) "hls" else "mp4",
    headers = mapOf(
        "user-agent" to userAgent,
        "Referer" to referer,
        "Origin" to "https://pan.quark.cn",
        "Cookie" to cookie,        // 已含 Video-Auth + 轮换 __puus
    ),
    quality = quality,
    qualities = null,              // bypass 用自有候选列表，不走 pb.qualities（见 §5）
    sourceKey = "quark-bypass",    // 触发 DefaultHttpDataSource 分支（headers 非空已足够）
    publicMedia = false,           // 关键：为 false 才走带 header 的 HttpDataSource
)
```

清晰度映射（resolution → Quality）：
```
4k/2k → Q4K? 具体：4k→Q4K, 2k/super→Q1080P, high→Q720P, normal/low→Q480P
```
> 注意：夸克 quality 是**多直链**（每个清晰度一个 URL），而原生 qualityBtn 切的是**同一 URL 的不同 resolve 参数**。
> 见 §5 的 bypass 专属处理。

## 4. bypass 分支要跳过的逻辑（逐点，共 8 处）

| # | 位置 | 正常逻辑 | bypass 处理 |
|---|---|---|---|
| 1 | `init :324-329` | `loadAndStart()` | 调 `startBypass()` |
| 2 | `loadAndStart :946-958` | `playbackService.resolve(item,…)` 取链 | **整段跳过**，直接用传入 playback |
| 3 | `loadAndStart :1006-1040` | 后台刷线路/剧集/可用性 | 跳过 |
| 4 | `loadAndStart :986-990` | 按 `$itemId:` 读片头片尾标记 | 跳过（或沿用，见 §6） |
| 5 | `saveHistory :1603-1614` | 写 `item.id` 到观看历史 | 跳过（避免污染；进度记忆见 §6） |
| 6 | `nextEpisode/advanceToNext :1571-1601` | 剧集/下一集 | 跳过（网盘单文件无剧集） |
| 7 | `syncDanmu/loadDanmu :1616-1624` | 弹幕 | 跳过（网盘无弹幕源） |
| 8 | `startExoPlayer :1058-1063` | `Rules.resumePosition(h, …)` / `mediaId=$itemId:…` | 用 bypass 自己的续播与 mediaId |

## 5. 清晰度切换（bypass 专属）

传入 `Playback` 改为**主候选**；另外把 `List<QuarkPlay>` 映射成 `qualities` 列表挂在 `Playback.qualities`，
但每个 Quality 对应的 URL 不同——原生 `changeQuality(next)`（`:1563-1569`）会调 `loadAndStart` 重新 resolve，
这对 bypass 无效。**方案**：在 PlayerScreen 增加一个 `bypassCandidates: List<Playback>` 字段，
`changeQuality` 在 bypass 下改为从 `bypassCandidates` 里按 `quality` 找到对应 Playback，直接 `startExoPlayer`。

- 保持 `qualityBtn` 走原生 `syncButtons`（`pb.qualities.size > 1` 才显示）——天然复用。
- 切换时保留当前播放位置（原生 `changeQuality` 已写 `resumeAtSec = currentPosition`，复用）。

## 6. 续播与进度记忆（A 的核心收益）

网盘文件没有 `MediaItem.id`/剧集，历史不能用 `Rules.historyRecord`（依赖 item.id）。
**方案**：bypass 模式用独立的 `MediaItem` 替身：
```kotlin
// 仅供 OSD 标题与续播 key 使用，不加入任何内容库
val surrogate = MediaItem(
    id = "quark:" + fid,            // 稳定 key（fid 从 MyQuarkScreen 一并传入）
    title = play.title,
    type = MediaType.MOVIE, genres = emptyList(),
)
```
- `mediaItem = surrogate`、`itemId = surrogate.id` → `saveHistory()`、`Rules.resumePosition()` 原样工作。
- 代价：观看历史里会出现 `quark:xxx` 条目（首页"继续观看"可能显示）。**取舍**：
  - 若不想污染主历史 → 改 `saveHistory()` bypass 时用独立 SharedPreferences（推荐，约 10 行）。
  - 若接受 → 直接用主历史，零额外代码，且续播/首页继续观看都自动生效。
- 建议：**先用主历史**（最小改动、最快验证），若实测污染首页再切独立存储。

## 7. 生命周期与状态（不变）

`onShown/onHidden/onBackPressed/dispatchRemoteKey` 里的通用逻辑（OSD、快进快退、菜单、播放/暂停、返回保存）**全部保留**——
这正是 A 要拿回的手感。仅 `saveHistory()` 用 §6 的 key 策略。

## 8. 改动文件清单

| 文件 | 改动 |
|---|---|
| `model/Types.kt` | 无（Playback 已够用） |
| `ui/Screen.kt` | +`openPlayer(playback: Playback)`；-`openDirectPlay`（切换后） |
| `ui/MainActivity.kt` | 实现新入口；+QuarkPlay→Playback mapper；openDirectPlay 改为委托新入口 |
| `ui/PlayerScreen.kt` | 构造加 `playback` 参数；`bypass` 守卫 §4 的 8 处；+`startBypass()`；+`bypassCandidates` 与 §5 清晰度切换 |
| `ui/MyQuarkScreen.kt` | 点视频由 `openDirectPlay(candidates)` 改为 `openPlayer(playback, candidates)` 或新签名 |
| `ui/DirectPlayerScreen.kt` | **删除**（或保留但不再接线） |
| `tvbox/QuarkShareKit.kt` | 不变（QuarkPlay 字段够用） |

## 9. 风险与回归

- **回归面**：PlayerScreen 是主业务（1948 行）。所有 bypass 分支用 `if (bypass)` 守卫，正常路径代码零改动。
- **必须回归**：① 常规剧集播放（含线路/剧集/片头片尾/倍速）；② 网盘播放出画面；③ 网盘清晰度切换；④ 网盘续播。
- **验证**：编译 → 装电视（debug 同签名 install -r）→ logcat 过滤 + 截图。
- **回滚**：删除 bypass 分支即可，或直接用 fork 的上一个 commit（`8aabc56`）。

## 10. 实施顺序（降风险）
1. 先加 `openPlayer(playback)` + 构造参数 + `startBypass()`，能出画面即停，编译装机验证正常播放无回归。
2. 再接清晰度切换（§5）。
3. 最后接续播（§6）。
4. 全部通过后删 `DirectPlayerScreen`。
