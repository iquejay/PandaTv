# 社区源清单（不随 App 打包，自行添加）

`community-sources.json` 是 2026-12-21 调研整理的第三方公开源目录。**它只放在仓库里**，不进 APK assets、不进默认配置、App 不自动读取。

## 怎么用

1. 打开 `community-sources.json`，按 `category` 挑：
   - `vod-4k` / `vod`：影视配置地址（粘贴到 App「线路管理 → 导入配置」）
   - `aggregator`：聚合仓仓库地址，进仓库取输出配置的 raw 地址再导入
   - `plugin`：插件工程/参考，不是配置地址
   - `live`：直播 m3u / txt 地址（粘贴到直播源管理）
2. 导入后在 App 里只保留你要用的；失效了就禁用或移除。

## 状态怎么记

`status` 由你自己维护，导入前都是 `untried`：

| status | 含义 |
|---|---|
| `untried` | 还没试过 |
| `enabled` | 我用着正常 |
| `disabled` | 我手动禁用（暂时不想用，但保留） |
| `dead` | 已失效（打不开/全挂），可删可留作记录 |

`lastChecked` 填最近一次确认日期（`YYYY-MM-DD`）。禁用/失效后的条目建议留在文件里当记录，不想留直接删整条即可。

## 提醒

- 全部是社区公开分享、**未实测**；地址可能已改，导入前先验证。
- 第三方采集站/直播源有版权与合规风险，仅自行判断使用。
- App 内的失效禁用/移除由 `DESIGN-源生态吸收.md` §4.0 的「源体检 + 禁用/移除」承接（Phase 1）。

## 2026-12-22 实测记录

用系统 python 对影视配置地址做 HTTP 直连体检，并在小米电视实挂验证：

| 源 | 结果 | 备注 |
|---|---|---|
| 小盒子 4K | ✅ 可用（已挂载第2顺位） | HTTP 200 |
| 夏夏影视 4K | ✅ 可用（第3顺位） | 含 spider.jar，App 标「待授权插件」 |
| 肥猫 | ✅ 可用（第4顺位） | 含 spider.jar，待授权 |
| 老刘备 | ✅ 可用（第5顺位） | 含 spider.jar，待授权 |
| 小马 | ✅ 可用（第6顺位） | 含 spider.jar，待授权 |
| 欧歌 4K | ❌ 失效 | ConnectionResetError |
| 巧技 | ❌ 失效 | DNS 解析失败 |
| 饭太硬 | ⚠️ 未测 | 中文域名需 IDNA 转码 |

挂载后 App 源体检页从 7 站扩展到 **384 个站点**（社区源被解析展开）；单站检测「爱看（官方）」返回 OK · 1301ms。「待授权插件」的源需在 App 内点一次授权才会加载其 JS/JAR，属预期行为。`status` 已同步到 `community-sources.json`。

## 站点级体检（2026-12-22 01:26）

`health_check.py` 是独立工具（不进 APK）：下载每个影视配置 → 展开 `sites[]` → 逐站点用 `?wd=来自星星的你&ac=vod` 探测，结果写入 `community-health-report.json`（独立文件，不覆盖清单、不自动改 status）。

重跑：`/usr/bin/python3 health_check.py --workers 10 --timeout 12 --per-source 60`

| 配置 | 配置可取 | 站点总数 | 探测结果（ok / fail / 插件站skip） |
|---|---|---|---|
| 小盒子 4K | ✅ | 53 | 3 / 11 / 39 |
| 夏夏影视 4K | ✅ | 46 | 11 / 1 / 34 |
| 肥猫 | ✅ | 40 | 0 / 0 / 40（全插件站） |
| 老刘备 | ✅ | 234 | 0 / 0 / 60（取前60，全插件站） |
| 小马 | ✅ | 62 | 7 / 15 / 38 |
| 欧歌 4K / 巧技 | ❌ 连接重置 / DNS 失败 | — | 配置不可取 |
| 柒豪/牛虎/高天流云/饭太硬 | ❌ 仓库地址或中文域名需手动取 raw / IDNA | — | 见 `notes` |

- 合计探测：**ok 21 / fail 27 / skip-plugin 211**（`per-source=60` 上限内）。
- `ok` 示例：小盒子「光速资源 1280ms」「豪华资源 2062ms」、夏夏「星源/音乐」系列、小马「爱奇艺/腾讯/优酷/芒果/百度/建安」。
- `skip-plugin` 是 `csp_*` / JS / 需 jar 的站点，纯 HTTP 无法判定，须在 App 内授权后由源体检页检测（已验证单站可用）。
- 报告仅记录，**不预置、不自动禁用/移除**；失效站点由使用者在 App「源体检」页自行禁用或移除。

## qist/tvbox 仓库吸收（2026-12-22 02:37–02:52）

仓库：<https://github.com/qist/tvbox>（OK 影视/TVBox 配置合集）。完整评估见 [`qist-tvbox.md`](qist-tvbox.md)；清单已加入 **13 条 `qist-*`**（7 个影视配置 + 1 个仓库 + 5 个直播清单，均 `untried`）。

- 订阅地址统一用 Cloudflare Pages 镜像 **`https://qist.wyfc.qzz.io/`**：实测 29/29 URL HTTP 200（配置/jar/直播/分享目录）；`raw.githubusercontent.com` 在本机全部 Connection reset。
- **可直接用**：配置里的 HTTP 采集站（jsm 17 个实测 9 ok）与直播 txt/m3u。
- **需插件授权**：`csp_*` 站依赖 `./jar/spider.jar`、`pg_spider.jar`、`custom_spider.jar`、`fan.txt`（zip 改后缀）；4 个 jar md5 与配置声明一致，dex 含 CatVod `Spider` 基类 → 导入后 App 显示「待授权插件」，线路页确认后下载运行。未真机实测。
- **不兼容**：`py/` 站（无 Python 运行时）；`js/` 的 ESM 模块脚本（`import ../lib/...`，与内置经典 `var rule` drpy 不兼容）。`rules` 代理 / `doh` / `ads` 字段 App 忽略。
- **不收录**：`9918.json`（17 个成人站）、`listx.*`（AV 清单）、`js/` 成人脚本、`yo21.txt`（依赖本机代理）、`live/*.txt`（仅本省运营商内网）、`zb.txt`（混公众号推广）。
- **参考项**：`json/quarkShare.json`（夸克 5 组 21 分享）、`json/ucShare.json`（UC 4 组 4 分享）——其插件「配置中心」用的分享目录格式，App 暂不消费，可作 Phase 2 UC / 网盘资源目录参考。
