# -*- coding: utf-8 -*-
import re
import json
import ssl
import urllib.parse
import urllib.request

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
        self.status_code = status
        self.text = text
        self.content = text.encode("utf-8", "ignore")
        self.url = url
        self.headers = headers

    def json(self):
        return json.loads(self.text)


class Spider:
    _cache = {}

    def __init__(self):
        self._sess = _rq.Session() if _rq else None

    def init(self, extend=""):
        pass

    def getName(self):
        return self.__class__.__name__

    def isVideoFormat(self, url):
        u = (url or "").lower().split("?")[0]
        return any(u.endswith(ext) for ext in (".m3u8", ".mp4", ".flv", ".mkv", ".ts", ".mpd"))

    def manualVideoCheck(self):
        return False

    def destroy(self):
        pass

    def homeContent(self, filter):
        return {}

    def homeVideoContent(self):
        return {}

    def categoryContent(self, tid, pg, filter, extend):
        return {}

    def detailContent(self, ids):
        return {}

    def searchContent(self, key, quick, pg="1"):
        return {}

    def playerContent(self, flag, id, vipFlags):
        return {}

    def localProxy(self, param):
        return None

    def fetch(self, url, params=None, headers=None, cookies=None, timeout=9, verify=False, allow_redirects=True, **kw):
        if self._sess is not None:
            return self._sess.get(
                url,
                params=params,
                headers=headers,
                cookies=cookies,
                timeout=timeout,
                verify=verify,
                allow_redirects=allow_redirects,
            )
        if params:
            sep = "&" if "?" in url else "?"
            url = url + sep + urllib.parse.urlencode(params)
        req = urllib.request.Request(url, headers=headers or {"User-Agent": "Mozilla/5.0"})
        ctx = ssl._create_unverified_context()
        with urllib.request.urlopen(req, timeout=timeout, context=ctx) as r:
            txt = r.read().decode("utf-8", "ignore")
            return _SimpleResp(r.status, txt, r.geturl(), dict(r.headers))

    def post(self, url, data=None, json=None, headers=None, cookies=None, timeout=9, verify=False, **kw):
        if self._sess is not None:
            return self._sess.post(
                url,
                data=data,
                json=json,
                headers=headers,
                cookies=cookies,
                timeout=timeout,
                verify=verify,
            )
        payload = (
            urllib.parse.urlencode(data).encode()
            if isinstance(data, dict)
            else (data.encode() if isinstance(data, str) else data)
        )
        req = urllib.request.Request(url, data=payload, headers=headers or {"User-Agent": "Mozilla/5.0"})
        ctx = ssl._create_unverified_context()
        with urllib.request.urlopen(req, timeout=timeout, context=ctx) as r:
            txt = r.read().decode("utf-8", "ignore")
            return _SimpleResp(r.status, txt, r.geturl(), dict(r.headers))

    def html(self, content):
        return _etree.HTML(content) if _etree is not None else content

    def regStr(self, reg, src, group=1):
        m = re.search(reg, src or "", re.M | re.S)
        return m.group(group) if m else ""

    def cleanText(self, src):
        return re.sub(r"\s+", " ", re.sub(r"<[^>]+>", "", src or "")).strip()

    def getProxyUrl(self, local=True):
        return "http://127.0.0.1:9978/proxy"

    def setCache(self, key, value):
        self._cache[key] = value

    def getCache(self, key):
        return self._cache.get(key)
