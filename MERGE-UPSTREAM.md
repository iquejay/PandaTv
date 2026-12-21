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
