#!/usr/bin/env python3
"""插件 own: 分支真机链路验证。

用从小米电视插件进程导出的真实夸克凭证（.quark），复刻 QuarkClient 的
searchOwn / inspectOwn / playOwn 所依赖的 HTTP 链路：
  file/sort 列目录 → 定位「来自星星的你」→ 列 Season 1 → file/v2/play 取直链。

这不是插件代码在真机进程里执行，而是用真机凭证对 own 分支依赖的 API 做端到端验证。
Cookie 从 /tmp/quark-cookie.txt 读取，不打印完整值。

用法：/usr/bin/python3 own_branch_check.py
"""
import json
import ssl
import sys
import time
import urllib.parse
import urllib.request
import uuid

BASE = "https://drive-pc.quark.cn/1/clouddrive"
UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
CTX = ssl.create_default_context()
CTX.check_hostname = False
CTX.verify_mode = ssl.CERT_NONE

COOKIE = open("/tmp/quark-cookie.txt").read().strip()
if not COOKIE:
    sys.exit("no cookie")


def with_dt(url):
    sep = "&" if "?" in url else "?"
    return "%s%spr=ucpro&fr=pc&__dt=%s&__t=%d" % (url, sep, uuid.uuid4().hex[:3], int(time.time() * 1000))


def get_json(url):
    req = urllib.request.Request(with_dt(url), headers={
        "User-Agent": UA, "Cookie": COOKIE, "Referer": "https://pan.quark.cn/"})
    with urllib.request.urlopen(req, timeout=20, context=CTX) as r:
        return json.loads(r.read().decode("utf-8", "ignore"))


def post_json(url, body):
    data = json.dumps(body).encode("utf-8")
    req = urllib.request.Request(with_dt(url), data=data, headers={
        "User-Agent": UA, "Cookie": COOKIE, "Referer": "https://pan.quark.cn/",
        "Origin": "https://pan.quark.cn", "Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=20, context=CTX) as r:
        raw = r.read().decode("utf-8", "ignore")
        return json.loads(raw), r.headers.get_all("Set-Cookie") or []


def list_dir(pdir_fid):
    q = urllib.parse.urlencode({"pdir_fid": pdir_fid, "_page": 1, "_size": 200,
                                "_fetch_total": 1, "_sort": "file_type:asc,updated_at:desc"})
    root = get_json(BASE + "/file/sort?" + q)
    if root.get("status") != 200:
        return []
    out = []
    for f in (root.get("data") or {}).get("list") or []:
        fid = str(f.get("fid", "")).strip()
        name = str(f.get("file_name", "")).strip()
        if fid and name:
            out.append({"fid": fid, "name": name, "dir": bool(f.get("dir")),
                        "category": f.get("category", 0)})
    return out


def resolve_stream(fid):
    root, set_cookies = post_json(BASE + "/file/v2/play", {
        "fid": fid,
        "resolutions": "normal,low,high,super,2k,4k",
        "supports": "fmp4,m3u8"})
    if root.get("status") != 200:
        return None, root.get("message", "")
    picks = []
    for v in (root.get("data") or {}).get("video_list") or []:
        vi = v.get("video_info") or {}
        url = vi.get("url") or v.get("url") or ""
        if not url:
            continue
        picks.append((v.get("resolution", ""), vi.get("format") or v.get("file_format", ""), url))
    return picks, ""


def main():
    print("=== own: 分支真机链路验证（真实夸克凭证 ctoken） ===")
    # 1) searchOwn: 根目录列目录，按名模糊匹配
    root = list_dir("0")
    print("根目录条目: %d" % len(root))
    hits = [f for f in root if "来自星星的你" in f["name"].replace(" ", "")]
    for f in hits:
        print("  命中: %s (fid=%s dir=%s)" % (f["name"], f["fid"][:8] + "...", f["dir"]))
    if not hits:
        print("!! 根目录未命中《来自星星的你》")
        return
    folder = hits[0]
    if not folder["dir"]:
        print("!! 命中项不是目录，跳过剧集聚合")
        return

    # 2) inspectOwn: 递归下钻（最多 3 层，与 collectOwnVideos 一致）聚合视频
    def is_video(f):
        return (not f["dir"]) and (f["category"] == 1 or f["name"].lower().endswith((".mkv", ".mp4", ".ts", ".avi", ".rmvb")))

    videos = []
    visited = set()
    def walk(fid, depth, path):
        if depth > 3 or fid in visited:
            return
        visited.add(fid)
        for c in list_dir(fid):
            if c["dir"]:
                print("   [目录] %s%s" % (path, c["name"][:50]))
                walk(c["fid"], depth + 1, path + c["name"] + "/")
            elif is_video(c):
                videos.append(c)
    print("《来自星星的你》目录树:")
    walk(folder["fid"], 0, "")
    if not videos:
        print("!! 未找到可播放视频")
        return
    print("可播放视频数: %d" % len(videos))
    for v in videos[:5]:
        print("   -", v["name"][:60])

    # 3) playOwn: 取首个视频直链
    first = videos[0]
    print("\n取直链: %s" % first["name"][:60])
    picks, err = resolve_stream(first["fid"])
    if err:
        print("!! file/v2/play 失败:", err)
        return
    if not picks:
        print("!! 无可用清晰度")
        return
    for res, fmt, url in picks:
        print("  ✅ %s / %s  url=%s..." % (res, fmt, url[:70]))
    print("\n=== own: 分支链路验证完成（searchOwn→inspectOwn→playOwn 均返回有效数据） ===")


if __name__ == "__main__":
    main()
