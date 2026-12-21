#!/usr/bin/env python3
"""社区源站点级体检（独立工具，不进 APK）。

对 community-sources.json 里 category=vod/vod-4k 且配置地址可达的源：
  1) 下载配置（JSON5 风格：剥离 // 行注释与尾随逗号）；
  2) 展开 sites[]，逐站点探测可用性；
  3) 结果写入 community-health-report.json（独立文件，不覆盖清单）。

站点探测规则：
  - type 0/1 且 api 为 http(s) URL：GET api + 搜索参数(?wd=测试片名)，
    返回含合法 JSON/视频列表(有 vod_list/list 字段)视为 ok；HTTP 错误/超时/空视为 fail。
  - type 3(csp_/js 插件) / 需 jar+ext：标记 skip-plugin（需 App 内插件环境，无法纯 HTTP 判定）。
  - 非 http 的 api（如 csp_XXX）：skip-plugin。

用法：/usr/bin/python3 health_check.py [--workers 8] [--timeout 10] [--per-source 40]
"""
import argparse
import concurrent.futures
import json
import re
import ssl
import sys
import time
import urllib.parse
import urllib.request
from datetime import datetime, timezone, timedelta

HERE = __file__.rsplit("/", 1)[0]
SOURCES = HERE + "/community-sources.json"
REPORT = HERE + "/community-health-report.json"
UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36"
CTX = ssl.create_default_context()
CTX.check_hostname = False
CTX.verify_mode = ssl.CERT_NONE

PROBE_TITLE = "来自星星的你"  # 用账号历史资源同名片做探测，命中率高


def normalize_url(url):
    """中文域名做 IDNA  punycode 编码（饭太硬.net 等）。"""
    parsed = urllib.parse.urlsplit(url)
    try:
        host = parsed.hostname.encode("idna").decode("ascii") if parsed.hostname else ""
    except Exception:
        host = parsed.hostname or ""
    if parsed.port:
        host = "%s:%d" % (host, parsed.port)
    return urllib.parse.urlunsplit((parsed.scheme, host, parsed.path, parsed.query, parsed.fragment))


def http_get(url, timeout):
    req = urllib.request.Request(normalize_url(url), headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=timeout, context=CTX) as r:
        return r.status, r.read()


def strip_json5(s):
    # 剥离 // 行注释（不动 http:// 里的 //）：行首空白后跟 // 才是注释
    out = []
    for line in s.splitlines():
        # 去掉行尾 // 注释，但保留 URL 中的 http(s)://
        tmp = re.sub(r'(?<!:)//.*$', "", line)
        out.append(tmp)
    s = "\n".join(out)
    s = re.sub(r",\s*([}\]])", r"\1", s)  # 尾随逗号
    return s


def fetch_config(url, timeout):
    status, raw = http_get(url, timeout)
    text = raw.decode("utf-8-sig", "ignore")  # 去 BOM
    try:
        data = json.loads(text, strict=False)
    except Exception:
        data = json.loads(strip_json5(text), strict=False)
    return data


def probe_site(site, timeout):
    key = str(site.get("key", "")).strip()
    name = str(site.get("name", "")).strip()
    typ = site.get("type", 0)
    api = str(site.get("api", "")).strip()
    rec = {"key": key, "name": name, "type": typ, "api": api[:200]}

    if not api.lower().startswith(("http://", "https://")):
        rec.update(result="skip-plugin", detail="非 HTTP api（csp_/js 插件，需 App 环境）")
        return rec
    # 拼搜索参数
    sep = "&" if "?" in api else "?"
    url = api + sep + urllib.parse.urlencode({"wd": PROBE_TITLE, "ac": "vod"})
    t0 = time.time()
    try:
        status, raw = http_get(url, timeout)
        ms = int((time.time() - t0) * 1000)
        text = raw.decode("utf-8-sig", "ignore")
        ok = False
        detail = ""
        if status == 200:
            try:
                d = json.loads(text, strict=False)
                ok = isinstance(d, dict) and any(k in d for k in ("list", "vod_list", "class", "data"))
                detail = "JSON 含视频列表字段" if ok else "JSON 但无视频列表字段"
            except Exception:
                ok = ("<video" in text.lower() or "vod_" in text.lower()) and len(text) > 200
                detail = "HTML/XML 含视频结构" if ok else "非结构化响应"
        else:
            detail = "HTTP %d" % status
        rec.update(result="ok" if ok else "fail", ms=ms, detail=detail, bytes=len(raw))
    except Exception as e:
        rec.update(result="fail", ms=int((time.time() - t0) * 1000), detail=type(e).__name__ + ": " + str(e)[:80])
    return rec


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--workers", type=int, default=8)
    ap.add_argument("--timeout", type=int, default=10)
    ap.add_argument("--per-source", type=int, default=40, help="每源最多探测站点数（避免过慢）")
    args = ap.parse_args()

    with open(SOURCES, encoding="utf-8") as f:
        cfg = json.load(f)

    targets = [e for e in cfg["entries"] if e.get("category") in ("vod", "vod-4k")]
    report = {
        "checkedAt": datetime.now(timezone(timedelta(hours=8))).strftime("%Y-%m-%d %H:%M:%S +08:00"),
        "probeTitle": PROBE_TITLE,
        "perSourceLimit": args.per_source,
        "notes": "站点级体检：展开配置 sites[] 逐站点探测。ok=返回视频列表；fail=超时/HTTP错误/空；skip-plugin=需 App 插件环境。仅记录，不预置、不自动禁用。",
        "sources": [],
    }

    for entry in targets:
        src = {
            "id": entry["id"],
            "name": entry["name"],
            "url": entry["url"],
            "configStatus": "unreachable",
            "sitesTotal": 0,
            "sites": [],
        }
        print("[%s] fetch %s" % (entry["name"], entry["url"]), file=sys.stderr)
        try:
            data = fetch_config(entry["url"], args.timeout)
            sites = data.get("sites", [])
            src["configStatus"] = "ok"
            src["sitesTotal"] = len(sites)
            probe_list = sites[: args.per_source]
            with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as ex:
                results = list(ex.map(lambda s: probe_site(s, args.timeout), probe_list))
            src["sites"] = results
            c = {}
            for r in results:
                c[r["result"]] = c.get(r["result"], 0) + 1
            src["summary"] = c
            print("    sites=%d %s" % (len(sites), c), file=sys.stderr)
        except Exception as e:
            src["configStatus"] = "fail"
            src["error"] = type(e).__name__ + ": " + str(e)[:120]
            print("    ERR %s" % src["error"], file=sys.stderr)
        report["sources"].append(src)

    with open(REPORT, "w", encoding="utf-8") as f:
        json.dump(report, f, ensure_ascii=False, indent=2)
    print("WROTE " + REPORT, file=sys.stderr)


if __name__ == "__main__":
    main()
