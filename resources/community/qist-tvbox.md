# qist/tvbox 仓库吸收评估（2026-12-22）

调研对象：<https://github.com/qist/tvbox>（OK 影视 / TVBox 配置合集）。结论按 PandaTv 现有能力逐项标注：**可直接用 / 需插件授权 / 不兼容**。本仓库里的东西同样**不预置进 APK**，只进 `community-sources.json` 由使用者自行添加、失效禁用/移除。

## 1. 仓库构成

| 部分 | 内容 | 规模 |
|---|---|---|
| 订阅配置 | `jsm.json`（家庭电视）、`dianshi.json`（自用电视）、`js.json`（drpy js 合集）、`0825.json`（小而精）、`0827.json`（FongMi 风格）、`0821.json`（大而全）、`0826.json` / `fty.json`（饭太硬）、`367.json`（摸鱼儿）、`XYQ.json`（香雅情，带 JSON5 注释）、`9918.json` | 各 32–222 站 |
| 插件 jar | `jar/spider.jar` 1.77MB、`jar/pg_spider.jar` 2.97MB、`jar/custom_spider.jar` 267KB、`jar/fan.txt` 1.41MB（实为 zip 改后缀）、`jar/XYQ.jar` 393KB、`jar/XBPQ_upgraded.jar` 659KB | 配置里以 `./jar/xxx;md5;...` 相对引用 |
| JS / PY 爬虫 | `js/` 171 个（drpy_js **ESM 模块**，`import ... from "../lib/dual.js"`）、`py/` 40 个 | 配置里以 `./js/xxx.js`、`./py/xxx.py` 引用 |
| 直播清单 | `list.txt` 205 行、`list.m3u` 1649 行、`ITV.txt` 647 行、`tvboxtv.txt` 1400 行、`tvlive.txt` 1430 行、`radio.txt` 1484 行、`zb.txt` 2880 行、`live/*.txt` 6 个省网文件 | txt（`频道,#genre#` 格式）与 m3u 都有 |
| 网盘分享目录 | `json/quarkShare.json`（5 组 / 21 个分享）、`json/ucShare.json`（4 组 / 4 个分享） | `[{name, folders:[{shareId, folder}]}]`，给其插件 `csp_Config`「配置中心」用 |
| 工具脚本 | `tools/`：`tvbox.py`、`build_local.py`、`hebing.py` 等 | 构建/合并脚本，不吸收 |

## 2. 订阅方式

- GitHub raw：`https://raw.githubusercontent.com/qist/tvbox/master/<文件名>`（README 给的默认方式）
- Cloudflare Pages 镜像：`https://qist.wyfc.qzz.io/<文件名>`（README 亦给出）

**2026-12-22 02:40 实测**：本机 `raw.githubusercontent.com` 全部 Connection reset；镜像 29/29 个 URL 全部 HTTP 200（配置、jar、直播、分享目录，约 0.8–2.3s）。因此清单里统一写**镜像地址**；README 提到的回源加速前缀（`ghproxy.net` 等）未逐一测。

## 3. 兼容性结论（对照 PandaTv 现状）

| 部分 | 数量 | PandaTv 现状 | 结论 |
|---|---|---|---|
| HTTP 采集站（type 0/1/4） | jsm 17、dianshi 17、0825 7、0827 6、9918 25 | 直接支持 | ✅ 可直接用；jsm 的 17 个实测 **9 ok / 8 fail**（星光4K、量子、尤酷、建安、百度、暴風、无尽、360、最大可用），其余连接重置/超时 |
| `csp_*` 插件站（type 3） | jsm 108、dianshi 108、js 71、0825 106、0827 26、fty 46、367 95 | 支持 CatVod DEX jar：导入后显示「待授权插件」，用户在线路页确认 → md5 校验 → DexClassLoader 加载 | ⚠️ 需插件授权后才可跑；`spider.jar` / `pg_spider.jar` / `custom_spider.jar` / `fan.txt` 四个 jar 的 md5 与配置声明**完全一致**，dex 含 `com/github/catvod/crawler/Spider`，理论上兼容；**未真机实测** |
| JS 站 | jsm 16、dianshi 17、js 151、0825 22 | 内置 drpy 是经典 `var rule = {...}`；配置解析器明确拒绝 `import/export`；qist 的 js 全是 ESM 模块（`import ../lib/...`），依赖其 `lib/dual.js`、`rulekit.js` | ❌ 不兼容（会 JS_ERROR），需后续支持 drpy_js 模块加载 |
| PY 站 | jsm 12、dianshi 12、9918 15、367 3 | 无 Python 运行时 | ❌ 不支持 |
| `rules` 代理 / `doh` / `ads` | 多数配置带 | PandaTv 无对应实现，解析器忽略未知字段 | ⚠️ 依赖代理的源会失败 |
| 367.json spider | `http://我不是.摸鱼儿.top/by/jar/moyu.php`（中文域名） | 与饭太硬同类 IDNA 风险 | ⚠️ 可能取不到 jar |

## 4. 已吸收进 `community-sources.json`（12 条，均 untried）

影视配置（category=`vod`）：

| id | 名称 | URL | 站构成 / 备注 |
|---|---|---|---|
| `qist-jsm` | qist · jsm 家庭电视配置 | `https://qist.wyfc.qzz.io/jsm.json` | 153 站：HTTP 17 / csp 108 / ESM JS 16 / PY 12；spider=`./jar/spider.jar`；5 直播 + 8 解析 |
| `qist-dianshi` | qist · dianshi 自用电视配置 | `.../dianshi.json` | 154 站：HTTP 17 / csp 108 / JS 17 / PY 12；spider.jar；1 直播 |
| `qist-0825` | qist · 0825 小而精配置 | `.../0825.json` | 135 站：HTTP 7 / csp 106 / JS 22；pg_spider.jar 2.97MB |
| `qist-0827` | qist · 0827 FongMi 风格 | `.../0827.json` | 32 站：HTTP 6 / csp 26；custom_spider.jar 267KB |
| `qist-fty` | qist · fty 饭太硬接口 | `.../fty.json` | 49 站：csp 46 / JS 3；fan.txt（zip 1.41MB） |
| `qist-367` | qist · 367 摸鱼儿配置 | `.../367.json` | 106 站：csp 95 / JS 8 / PY 3；spider 中文域名见上 |
| `qist-js` | qist · js drpy(js) 合集 | `.../js.json` | 222 站：csp 71 / ESM JS 151；**JS 与内置 drpy 不兼容**，仅作记录 |

直播清单（category=`live`）：

| id | 名称 | URL | 备注 |
|---|---|---|---|
| `qist-live-list` | qist · 直播 list.txt | `.../list.txt` | 205 行 txt，CCTV / 央卫视 |
| `qist-live-m3u` | qist · 直播 list.m3u | `.../list.m3u` | 1649 行 m3u，带 group-title |
| `qist-live-itv` | qist · 直播 ITV.txt | `.../ITV.txt` | 647 行，央视频道（itv.cmvideo.cn） |
| `qist-live-radio` | qist · 电台 radio.txt | `.../radio.txt` | 1484 行，央广 / 地方电台 |
| `qist-live-tvboxtv` | qist · 直播 tvboxtv.txt | `.../tvboxtv.txt` | 1400 行，多省移动/联通源，含 IPv6 组播，需 IPv6 网络 |

## 5. 未吸收 / 不推荐

- `9918.json` 含 17 个成人站（Netflav/JavBus/Missav/91porn/Pornhub 等）→ 不收录。
- `listx.txt` / `listx.m3u` 为 AV 清单 → 不收录；`js/` 内含 91porn/Missav 等成人脚本 → 不收录。
- `yo21.txt` 依赖本机 `127.0.0.1:9978` 代理调 YouTube → 不收录。
- `live/*.txt` 为各省移动/联通内网单播（辽宁/山东/河南/广东），非本地运营商大概率不可播 → 仅记录，不收录。
- `zb.txt` 2880 行但混有「公众号 xxx」推广视频条目 → 不收录。
- `0821.json`、`0826.json` 为 `jsm.json` / `fty.json` 的变体（0821：77 站，HTTP7/csp42/JS28；0826：54 站，csp48/JS6），未单列条目，需要时按 URL 直接导入。

## 6. 参考项（暂不接入）

`json/quarkShare.json` / `json/ucShare.json` 是给 qist 插件 `csp_Config`（配置中心）用的**网盘分享目录**，结构为：

```json
[{"name":"电影合集","folders":[{"shareId":"49ab75d52e00","folder":"0"}]}]
```

- 夸克 5 组 21 个分享：我的网盘 / 幼儿教育 / 短剧合集(2) / 电影合集(8) / 电视剧合集(9)
- UC 4 组 4 个分享：我的网盘 / 豆瓣TOP250部 / 日剧 / 韩剧

PandaTv 当前不消费这种格式（我们走「WPZSOU 搜索 / 账号直连 `own:` / 详情页夸克 tab 转存」）。它可作为 Phase 2（UC 网盘）或「网盘资源目录」的参考输入；分享 ID 是否仍有效未验证。

## 7. 添加方式与注意

1. App「线路与直播」添加配置，填上面镜像 URL（`https://qist.wyfc.qzz.io/...`）。
2. 首次导入后，配置引用的 jar 会显示「待授权插件」；在线路页确认授权后才会下载运行（`SpiderJarTrust`，md5 校验）。
3. 直播清单粘贴到直播源管理。
4. 使用中失效/太慢的站点，在「源体检」页禁用或移除。

## 8. 本次实测记录（2026-12-22 02:37–02:52）

- 镜像 `https://qist.wyfc.qzz.io/` 下配置 12 个 + jar 6 个 + 直播 9 个 + 分享目录 2 个，共 **29/29 HTTP 200**。
- `spider.jar`、`pg_spider.jar`、`custom_spider.jar`、`fan.txt` 四个 jar 下载后 md5 与配置声明一致（`203eca88…` / `68c5f352…` / `41c87635…` / `59126ce8…`）。
- 配置内 HTTP 采集站逐站探测（`?wd=来自星星的你&ac=vod`）：`jsm.json` 17 站 **9 ok / 8 fail**；`0825.json` 7 站 **3 ok / 4 fail**；`0827.json` 6 站 **3 ok / 3 fail**。
- 未做：真机导入 + 插件授权后 `csp_*` 站点实测（会下载 1.7–3MB jar 并在电视上跑插件）。需要时按之前社区源同样的挂载流程验证。
