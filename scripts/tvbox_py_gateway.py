#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
红果 TV / TVBox 局域网 Python (.py) 爬虫转换网关（单文件、零 Web 框架依赖）

用途：
  部署在家里常开的软路由 / OpenWrt / 小主机 / NAS / 电脑上，
  自动把任意 TVBox Python (.py) 配置（如 ok.json）实时转成标准 MacCMS (type=1) 接口！
  海信老电视（Android 5/6）无需安装 50MB Python 插件、不改一行 TV 代码，
  直接在 TV 端「影视 -> 配源」填入 http://<路由器IP>:8978/tvbox.json 即可流畅看全部 .py 源！

启动示例：
  python3 tvbox_py_gateway.py --source https://testtv.126581.xyz/jku88/ok.json --port 8978
"""
import argparse
import hashlib
import importlib.util
import io
import json
import os
import re
import socket
import ssl
import sys
import threading
import time
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

socket.setdefaulttimeout(10)

try:
    import urllib3
    urllib3.disable_warnings()
except Exception:
    pass

try:
    import requests
    _orig_req = requests.Session.request

    def _bounded_req(self, method, url, *args, **kwargs):
        t = kwargs.get("timeout")
        if t is None:
            kwargs["timeout"] = 8
        elif isinstance(t, (int, float)) and t > 10:
            kwargs["timeout"] = 10
        kwargs.setdefault("verify", False)
        return _orig_req(self, method, url, *args, **kwargs)

    requests.Session.request = _bounded_req
except Exception:
    requests = None

CACHE_DIR = os.path.join(os.path.expanduser("~"), ".hongguo_py_gateway")
os.makedirs(CACHE_DIR, exist_ok=True)

# 注入与 FongMi / OK影视 兼容的 base.spider.Spider 基类
_BASE_DIR = os.path.join(CACHE_DIR, "base")
os.makedirs(_BASE_DIR, exist_ok=True)
open(os.path.join(_BASE_DIR, "__init__.py"), "w", encoding="utf-8").close()
with open(os.path.join(_BASE_DIR, "spider.py"), "w", encoding="utf-8") as _sf:
    _sf.write(
        """# -*- coding: utf-8 -*-
import re, json, ssl, urllib.request, urllib.parse
try:
    import requests as _rq
except Exception:
    _rq = None
try:
    from lxml import etree as _etree
except Exception:
    _etree = None

class _SimpleResp:
    def __init__(self, status, text, url, headers):
        self.status_code, self.text, self.url, self.headers = status, text, url, headers
        self.content = text.encode("utf-8", "ignore")
    def json(self):
        return json.loads(self.text)

class Spider:
    _cache = {}
    def __init__(self):
        self._sess = _rq.Session() if _rq else None
    def init(self, extend=""): pass
    def getName(self): return self.__class__.__name__
    def isVideoFormat(self, url):
        u = (url or "").lower().split("?")[0]
        return any(u.endswith(e) for e in (".m3u8", ".mp4", ".flv", ".mkv", ".ts", ".mpd"))
    def manualVideoCheck(self): return False
    def destroy(self): pass
    def homeContent(self, filter): return {}
    def homeVideoContent(self): return {}
    def categoryContent(self, tid, pg, filter, extend): return {}
    def detailContent(self, ids): return {}
    def searchContent(self, key, quick, pg="1"): return {}
    def playerContent(self, flag, id, vipFlags): return {}
    def localProxy(self, param): return None
    def fetch(self, url, params=None, headers=None, cookies=None, timeout=9, verify=False, allow_redirects=True, **kw):
        if self._sess is not None:
            return self._sess.get(url, params=params, headers=headers, cookies=cookies, timeout=timeout, verify=verify, allow_redirects=allow_redirects)
        if params:
            url += ("&" if "?" in url else "?") + urllib.parse.urlencode(params)
        req = urllib.request.Request(url, headers=headers or {"User-Agent": "Mozilla/5.0"})
        with urllib.request.urlopen(req, timeout=timeout, context=ssl._create_unverified_context()) as r:
            return _SimpleResp(r.status, r.read().decode("utf-8", "ignore"), r.geturl(), dict(r.headers))
    def post(self, url, data=None, json=None, headers=None, cookies=None, timeout=9, verify=False, **kw):
        if self._sess is not None:
            return self._sess.post(url, data=data, json=json, headers=headers, cookies=cookies, timeout=timeout, verify=verify)
        payload = urllib.parse.urlencode(data).encode() if isinstance(data, dict) else (data.encode() if isinstance(data, str) else data)
        req = urllib.request.Request(url, data=payload, headers=headers or {"User-Agent": "Mozilla/5.0"})
        with urllib.request.urlopen(req, timeout=timeout, context=ssl._create_unverified_context()) as r:
            return _SimpleResp(r.status, r.read().decode("utf-8", "ignore"), r.geturl(), dict(r.headers))
    def html(self, content): return _etree.HTML(content) if _etree is not None else content
    def regStr(self, reg, src, group=1):
        m = re.search(reg, src or "", re.M | re.S)
        return m.group(group) if m else ""
    def cleanText(self, src): return re.sub(r"\\s+", " ", re.sub(r"<[^>]+>", "", src or "")).strip()
    def getProxyUrl(self, local=True): return "http://127.0.0.1:9978/proxy"
    def setCache(self, k, v): self._cache[k] = v
    def getCache(self, k): return self._cache.get(k)
"""
    )
if CACHE_DIR not in sys.path:
    sys.path.insert(0, CACHE_DIR)


def _http_get_text(url):
    if requests is not None:
        r = requests.get(url, headers={"User-Agent": "okhttp/3.15"}, timeout=10, verify=False)
        r.raise_for_status()
        r.encoding = r.encoding or "utf-8"
        return r.text
    req = urllib.request.Request(url, headers={"User-Agent": "okhttp/3.15"})
    with urllib.request.urlopen(req, timeout=10, context=ssl._create_unverified_context()) as r:
        return r.read().decode("utf-8", "ignore")


class PyGatewayState:
    def __init__(self, source_url):
        self.source_url = source_url
        self.sites = {}
        self.site_order = []
        self.spiders = {}
        self.locks = {}
        self.meta_lock = threading.Lock()
        self.last_refresh = 0

    def ensure_sites(self, force=False):
        with self.meta_lock:
            if not force and self.sites and time.time() - self.last_refresh < 1800:
                return
            raw = _http_get_text(self.source_url)
            clean = re.sub(r"(?m)^\s*//.*$", "", raw)
            clean = re.sub(r",\s*([}\]])", r"\1", clean)
            cfg = json.loads(clean[clean.find("{"):clean.rfind("}") + 1])
            new_sites = {}
            order = []
            for idx, s in enumerate(cfg.get("sites") or []):
                api = str(s.get("api") or "").strip()
                if not api.split("?")[0].lower().endswith(".py"):
                    continue
                if not api.startswith("http"):
                    api = urllib.parse.urljoin(self.source_url, api)
                sid = f"py_{idx}_{hashlib.md5(api.encode()).hexdigest()[:8]}"
                ext = s.get("ext", "")
                if not isinstance(ext, str):
                    ext = json.dumps(ext, ensure_ascii=False)
                new_sites[sid] = {"id": sid, "name": str(s.get("name") or sid), "api": api, "ext": ext}
                order.append(sid)
            # 正常追剧站优先排在前面，18+/吃瓜排在后面
            order.sort(key=lambda k: 2 if any(w in new_sites[k]["name"] for w in ("🔞", "成人", "吃瓜")) else 0)
            self.sites = new_sites
            self.site_order = order
            self.last_refresh = time.time()
            print(f"[Gateway] 已同步 {len(order)} 个 Python (.py) 站点", flush=True)

    def get_spider(self, sid):
        self.ensure_sites()
        info = self.sites.get(sid)
        if not info:
            raise KeyError(f"未找到站点 {sid}")
        with self.meta_lock:
            lk = self.locks.setdefault(sid, threading.Lock())
        with lk:
            if sid in self.spiders:
                return self.spiders[sid]
            script_file = os.path.join(CACHE_DIR, f"{sid}.py")
            if not os.path.isfile(script_file) or time.time() - os.path.getmtime(script_file) > 3600:
                code = _http_get_text(info["api"])
                with open(script_file, "w", encoding="utf-8") as f:
                    f.write(code)
            spec = importlib.util.spec_from_file_location(f"gw_{sid}", script_file)
            mod = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(mod)
            inst = mod.Spider()
            try:
                inst.init(info["ext"])
            except TypeError:
                try:
                    inst.init()
                except Exception:
                    pass
            self.spiders[sid] = inst
            return inst


def _strip_label_url(raw):
    if isinstance(raw, list):
        for x in raw:
            u = _strip_label_url(x)
            if u.startswith("http"):
                return u
        return ""
    s = str(raw or "").strip()
    for part in s.split("#"):
        p = part.strip()
        if "$" in p:
            p = p.split("$", 1)[1].strip()
        if p.startswith("http"):
            return p
    return s.split("$", 1)[1].strip() if "$" in s else s


def make_handler(state: PyGatewayState):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, fmt, *args):
            pass

        def _send_json(self, obj, code=200):
            body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            parsed = urllib.parse.urlparse(self.path)
            qs = urllib.parse.parse_qs(parsed.query)
            host = self.headers.get("Host") or f"127.0.0.1:{self.server.server_port}"
            origin = f"http://{host}"

            try:
                if parsed.path in ("/", "/tvbox.json", "/ok.json"):
                    state.ensure_sites(force=("refresh" in qs))
                    sites = [
                        {
                            "key": sid,
                            "name": state.sites[sid]["name"],
                            "type": 1,
                            "api": f"{origin}/api/{sid}",
                            "searchable": 1,
                            "quickSearch": 1,
                            "filterable": 1,
                        }
                        for sid in state.site_order
                    ]
                    return self._send_json({"sites": sites, "lives": [], "parses": []})

                if parsed.path.startswith("/api/"):
                    sid = parsed.path[len("/api/"):].strip("/")
                    sp = state.get_spider(sid)
                    ac = (qs.get("ac") or ["list"])[0]
                    pg = (qs.get("pg") or ["1"])[0]
                    tid = (qs.get("t") or [""])[0]
                    wd = (qs.get("wd") or [""])[0]
                    ids = (qs.get("ids") or [""])[0]

                    if ids:
                        res = sp.detailContent([ids]) or {}
                        # 将每集 id 包装为网关 /play 代理地址，TV 端直接当标准直链播放
                        for item in res.get("list") or []:
                            pf = str(item.get("vod_play_from") or "默认线").split("$$$")
                            pu = str(item.get("vod_play_url") or "").split("$$$")
                            rebuilt_groups = []
                            for gi, grp in enumerate(pu):
                                flag = pf[gi] if gi < len(pf) else f"线路{gi+1}"
                                eps = []
                                for seg in grp.split("#"):
                                    seg = seg.strip()
                                    if not seg:
                                        continue
                                    name, ep_id = seg.split("$", 1) if "$" in seg else ("正片", seg)
                                    play_url = f"{origin}/play/{sid}?flag={urllib.parse.quote(flag)}&id={urllib.parse.quote(ep_id)}"
                                    eps.append(f"{name}${play_url}")
                                rebuilt_groups.append("#".join(eps))
                            item["vod_play_url"] = "$$$".join(rebuilt_groups)
                        return self._send_json(res)
                    if wd:
                        try:
                            res = sp.searchContent(wd, False, pg) or {}
                        except TypeError:
                            res = sp.searchContent(wd, False) or {}
                        return self._send_json(res)
                    if tid:
                        return self._send_json(sp.categoryContent(tid, pg, False, {}) or {})
                    if ac == "list":
                        return self._send_json(sp.homeContent(False) or {})
                    res = sp.homeContent(False) or {}
                    if not res.get("list"):
                        hv = sp.homeVideoContent() or {}
                        if hv.get("list"):
                            res["list"] = hv["list"]
                        elif res.get("class"):
                            first_t = str(res["class"][0].get("type_id", ""))
                            if first_t:
                                res["list"] = (sp.categoryContent(first_t, pg, False, {}) or {}).get("list") or []
                    return self._send_json(res)

                if parsed.path.startswith("/play/"):
                    sid = parsed.path[len("/play/"):].strip("/")
                    flag = (qs.get("flag") or [""])[0]
                    ep_id = (qs.get("id") or [""])[0]
                    sp = state.get_spider(sid)
                    pr = sp.playerContent(flag, ep_id, []) or {}
                    real_url = _strip_label_url(pr.get("url"))
                    headers = pr.get("header") if isinstance(pr.get("header"), dict) else {}
                    if not real_url.startswith("http"):
                        self.send_error(404, "No playable url")
                        return
                    if real_url.split("?")[0].lower().endswith(".m3u8") and requests is not None:
                        r = requests.get(real_url, headers=headers, timeout=10, verify=False)
                        base = r.url
                        lines = []
                        for ln in r.text.splitlines():
                            t = ln.strip()
                            if t and not t.startswith("#"):
                                lines.append(urllib.parse.urljoin(base, t))
                            else:
                                lines.append(ln)
                        body = ("\n".join(lines) + "\n").encode("utf-8")
                        self.send_response(200)
                        self.send_header("Content-Type", "application/vnd.apple.mpegurl; charset=utf-8")
                        self.send_header("Content-Length", str(len(body)))
                        self.end_headers()
                        self.wfile.write(body)
                        return
                    self.send_response(302)
                    self.send_header("Location", real_url)
                    self.end_headers()
                    return

                self.send_error(404, "Not Found")
            except Exception as exc:
                self._send_json({"error": str(exc), "list": []}, code=500)

    return Handler


def main():
    parser = argparse.ArgumentParser(description="红果 TV 局域网 Python (.py) 爬虫转换网关")
    parser.add_argument("--source", required=True, help="TVBox Python 配置 JSON 链接（如 https://testtv.126581.xyz/jku88/ok.json）")
    parser.add_argument("--host", default="0.0.0.0", help="监听地址，默认 0.0.0.0")
    parser.add_argument("--port", type=int, default=8978, help="监听端口，默认 8978")
    args = parser.parse_args()

    state = PyGatewayState(args.source)
    state.ensure_sites(force=True)
    srv = ThreadingHTTPServer((args.host, args.port), make_handler(state))
    print(f"[Gateway] 已启动：http://<本机局域网IP>:{args.port}/tvbox.json", flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
