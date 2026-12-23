# -*- coding: utf-8 -*-
import importlib.util
import json
import socket
import traceback

socket.setdefaulttimeout(8)

try:
    import urllib3
    urllib3.disable_warnings()
except Exception:
    pass

try:
    import requests as _rq_patch
    _orig_session_request = _rq_patch.Session.request

    def _bounded_request(self, method, url, *args, **kwargs):
        t = kwargs.get("timeout")
        if t is None:
            kwargs["timeout"] = 8
        elif isinstance(t, (int, float)) and t > 9:
            kwargs["timeout"] = 9
        elif isinstance(t, tuple) and len(t) == 2:
            kwargs["timeout"] = (min(t[0] or 8, 8), min(t[1] or 9, 9))
        if "verify" not in kwargs:
            kwargs["verify"] = False
        return _orig_session_request(self, method, url, *args, **kwargs)

    _rq_patch.Session.request = _bounded_request
except Exception:
    pass

_SPIDERS = {}


def _load_spider(site_key, script_path, ext):
    cache_key = f"{site_key}::{script_path}"
    if cache_key in _SPIDERS:
        return _SPIDERS[cache_key]
    mod_name = "mobile_tvbox_py_" + str(abs(hash(cache_key)))
    spec = importlib.util.spec_from_file_location(mod_name, script_path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    cls = getattr(mod, "Spider", None)
    if cls is None:
        raise RuntimeError("Python 脚本未定义 Spider 类")
    inst = cls()
    try:
        inst.init(ext or "")
    except TypeError:
        try:
            inst.init()
        except Exception:
            pass
    _SPIDERS[cache_key] = inst
    return inst


def dispatch(action, site_key, script_path, ext, params_json):
    try:
        sp = _load_spider(site_key, script_path, ext)
        p = json.loads(params_json) if params_json else {}
        if action == "home":
            res = sp.homeContent(False) or {}
            if isinstance(res, str):
                res = json.loads(res)
            if not res.get("list"):
                try:
                    hv = sp.homeVideoContent() or {}
                    if isinstance(hv, str):
                        hv = json.loads(hv)
                    if hv.get("list"):
                        res["list"] = hv["list"]
                except Exception:
                    pass
            if not res.get("list") and res.get("class"):
                try:
                    first_tid = str(res["class"][0].get("type_id", ""))
                    if first_tid:
                        cv = sp.categoryContent(first_tid, "1", False, {}) or {}
                        if isinstance(cv, str):
                            cv = json.loads(cv)
                        if cv.get("list"):
                            res["list"] = cv["list"]
                except Exception:
                    pass
            data = res
        elif action == "category":
            data = sp.categoryContent(str(p.get("tid", "")), str(p.get("pg", "1")), False, {}) or {}
        elif action == "search":
            try:
                data = sp.searchContent(str(p.get("key", "")), False, str(p.get("pg", "1"))) or {}
            except TypeError:
                data = sp.searchContent(str(p.get("key", "")), False) or {}
        elif action == "detail":
            data = sp.detailContent([str(p.get("id", ""))]) or {}
        elif action == "play":
            data = sp.playerContent(str(p.get("flag", "")), str(p.get("id", "")), []) or {}
        else:
            raise RuntimeError(f"未知操作: {action}")
        return json.dumps({"ok": True, "data": data}, ensure_ascii=False)
    except Exception as exc:
        err = str(exc) or traceback.format_exc().splitlines()[-1]
        return json.dumps({"ok": False, "error": err}, ensure_ascii=False)
