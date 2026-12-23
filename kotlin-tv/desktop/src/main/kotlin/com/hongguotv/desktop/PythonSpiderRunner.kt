// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import com.hongguotv.core.vod.MacCmsSite
import com.hongguotv.core.vod.VodCategory
import com.hongguotv.core.vod.VodDetail
import com.hongguotv.core.vod.VodItem
import com.hongguotv.core.vod.VodPage
import com.hongguotv.core.vod.VodPlayResult
import com.hongguotv.core.vod.VodUrlUtils
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * 桌面端轻量级 TVBox Python (.py) 爬虫桥接执行器：
 * - 自动探测系统 Python 3，拉起单个常驻守护子进程通过 stdin/stdout JSON Lines 通信；
 * - 内置兼容 FongMi / OK影视 的 base/spider.py 基类，按站点缓存 Spider 实例（保留会话与 PoW Cookie）；
 * - 完整支持 home / category / search / detail / play 协议。
 */
class PythonSpiderRunner(
    baseHttp: OkHttpClient,
    private val cacheDir: File = File(System.getProperty("user.home"), ".hongguotv-desktop/py_spiders"),
) : Closeable {
    private val http: OkHttpClient = baseHttp.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val slotsLock = Any()
    private val runtimeReadyLock = Any()
    @Volatile private var runtimePrepared = false
    private val ioExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "hongguo-py-bridge-io").apply { isDaemon = true }
    }
    @Volatile private var pythonCmd: List<String>? = null
    @Volatile private var closed = false

    private class SiteSlot {
        val lock = Any()
        var process: Process? = null
        var writer: BufferedWriter? = null
        var reader: BufferedReader? = null

        fun resetLocked() {
            runCatching { writer?.close() }
            runCatching { reader?.close() }
            runCatching { process?.destroyForcibly() }
            writer = null
            reader = null
            process = null
        }

        fun close() {
            synchronized(lock) { resetLocked() }
        }
    }

    // 按站点隔离独立 Python 子进程（LRU 保留最近 5 个站），彻底避免一个慢站/死站阻塞其他站点切换！
    private val siteSlots: MutableMap<String, SiteSlot> =
        Collections.synchronizedMap(
            object : LinkedHashMap<String, SiteSlot>(8, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SiteSlot>?): Boolean {
                    if (size > 5) {
                        val old = eldest?.value
                        if (old != null) ioExecutor.execute { old.close() }
                        return true
                    }
                    return false
                }
            },
        )

    fun fetchHome(site: MacCmsSite): VodPage {
        val scriptPath = ensureScriptDownloaded(site)
        val root = callBridge("home", site, scriptPath)
        val categories = parseCategories(root.optJSONArray("class"))
        val items = parseItems(root.optJSONArray("list"), site)
        val pageCount = root.optInt("pagecount", if (items.isNotEmpty()) 2 else 1)
        return VodPage(categories, items, page = 1, pageCount = maxOf(pageCount, 1))
    }

    fun fetchCategory(site: MacCmsSite, tid: String, page: Int): VodPage {
        val scriptPath = ensureScriptDownloaded(site)
        val root = callBridge(
            "category",
            site,
            scriptPath,
            JSONObject().put("tid", tid).put("pg", page.toString()),
        )
        val items = parseItems(root.optJSONArray("list"), site)
        val pageCount = root.optInt("pagecount", if (items.isNotEmpty()) page + 1 else page)
        return VodPage(emptyList(), items, page, maxOf(pageCount, page))
    }

    fun searchSite(site: MacCmsSite, keyword: String, page: Int = 1): List<VodItem> {
        val scriptPath = ensureScriptDownloaded(site)
        val root = callBridge(
            "search",
            site,
            scriptPath,
            JSONObject().put("key", keyword).put("pg", page.toString()),
        )
        return parseItems(root.optJSONArray("list"), site)
    }

    fun fetchDetail(site: MacCmsSite, vodId: String): VodDetail {
        val scriptPath = ensureScriptDownloaded(site)
        val root = callBridge(
            "detail",
            site,
            scriptPath,
            JSONObject().put("id", vodId),
        )
        val obj = root.optJSONArray("list")?.optJSONObject(0)
            ?: root.takeIf { it.has("vod_play_url") || it.has("vod_name") }
            ?: throw IOException("Python 爬虫未返回影片详情")
        return VodDetail(
            id = obj.optString("vod_id").trim().ifEmpty { vodId },
            title = obj.optString("vod_name").trim(),
            cover = obj.optString("vod_pic").trim(),
            remarks = obj.optString("vod_remarks").trim(),
            year = obj.optString("vod_year").trim(),
            area = obj.optString("vod_area").trim(),
            typeName = obj.optString("type_name").trim(),
            actor = obj.optString("vod_actor").trim(),
            director = obj.optString("vod_director").trim(),
            content = obj.optString("vod_content").replace(Regex("<[^>]+>"), "").trim(),
            routes = VodUrlUtils.parseRoutes(
                obj.optString("vod_play_from").trim(),
                obj.optString("vod_play_url").trim(),
                preferM3u8 = true,
            ),
        )
    }

    fun resolvePlay(site: MacCmsSite, flag: String, episodeUrl: String): VodPlayResult {
        val scriptPath = ensureScriptDownloaded(site)
        val root = callBridge(
            "play",
            site,
            scriptPath,
            JSONObject().put("flag", flag).put("id", episodeUrl),
        )
        var rawUrl = extractPlayUrl(root.opt("url"))
        if (rawUrl.isEmpty() && (episodeUrl.startsWith("http://", true) || episodeUrl.startsWith("https://", true))) {
            rawUrl = episodeUrl.trim()
        }
        if (rawUrl.isEmpty()) throw IOException("该线路暂未解析到可播地址，请换其他线路")

        val mergedHeaders = LinkedHashMap<String, String>()
        mergedHeaders.putAll(parseHeaders(root.opt("header")))
        val (cleanUrl, pipeHeaders) = VodUrlUtils.splitPipeHeaders(rawUrl)
        mergedHeaders.putAll(pipeHeaders)
        val needsSniff = root.optInt("parse", 0) == 1 && !VodUrlUtils.isDirectMediaUrl(cleanUrl)
        return VodPlayResult(
            url = cleanUrl,
            headers = VodUrlUtils.sanitizeHttpHeaders(mergedHeaders),
            needsSniff = needsSniff,
        )
    }

    private fun ensureScriptDownloaded(site: MacCmsSite): String {
        cacheDir.mkdirs()
        val hash = md5Hex(site.api)
        val target = File(cacheDir, "$hash.py")
        // 缓存 24 小时，避免反代节点偶发抖动导致每次打开重新下脚本卡顿
        if (target.isFile && target.length() > 64L && System.currentTimeMillis() - target.lastModified() < 24 * 3600_000L) {
            return target.absolutePath
        }
        val req = Request.Builder()
            .url(VodUrlUtils.toAsciiUrl(site.api))
            .header("User-Agent", VodUrlUtils.TVBOX_UA)
            .get()
            .build()
        val downloaded = runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("下载 Python 爬虫脚本失败（HTTP ${resp.code}）")
                resp.body?.string().orEmpty()
            }
        }
        val code = downloaded.getOrElse { err ->
            if (target.isFile && target.length() > 64L) return target.absolutePath
            throw err
        }
        if (code.length < 32) {
            if (target.isFile && target.length() > 64L) return target.absolutePath
            throw IOException("Python 爬虫脚本内容为空")
        }
        target.writeText(code, Charsets.UTF_8)
        return target.absolutePath
    }

    private fun slotFor(siteKey: String): SiteSlot = synchronized(slotsLock) {
        siteSlots.getOrPut(siteKey) { SiteSlot() }
    }

    private fun callBridge(
        action: String,
        site: MacCmsSite,
        scriptPath: String,
        params: JSONObject = JSONObject(),
    ): JSONObject {
        if (closed) throw IOException("Python 爬虫引擎已关闭")
        val slot = slotFor(site.key)
        return synchronized(slot.lock) {
            if (closed) throw IOException("Python 爬虫引擎已关闭")
            ensureSlotProcessLocked(slot)
            val req = JSONObject()
                .put("action", action)
                .put("siteKey", site.key)
                .put("scriptPath", scriptPath)
                .put("ext", site.ext)
                .put("params", params)
            val w = slot.writer ?: throw IOException("Python 桥接进程未就绪")
            val r = slot.reader ?: throw IOException("Python 桥接进程未就绪")
            try {
                w.write(req.toString())
                w.newLine()
                w.flush()
                val future = ioExecutor.submit(Callable { r.readLine() })
                val respLine = try {
                    future.get(10, TimeUnit.SECONDS)
                } catch (_: TimeoutException) {
                    future.cancel(true)
                    slot.resetLocked()
                    throw IOException("站点「${site.name}」响应超时（10秒），该源可能需关闭代理或上游已失效，可换其他站点")
                } catch (e: Exception) {
                    slot.resetLocked()
                    throw IOException("读取 Python 爬虫返回失败：${e.cause?.message ?: e.message}")
                } ?: run {
                    slot.resetLocked()
                    throw IOException("站点「${site.name}」爬虫进程异常退出，请重试或换站")
                }
                val respObj = JSONObject(respLine)
                if (!respObj.optBoolean("ok", false)) {
                    throw IOException(respObj.optString("error").ifBlank { "Python 爬虫执行失败" })
                }
                val data = respObj.opt("data")
                when (data) {
                    is JSONObject -> data
                    is String -> runCatching { JSONObject(data) }.getOrDefault(JSONObject())
                    else -> JSONObject()
                }
            } catch (e: IOException) {
                if (slot.process?.isAlive != true) slot.resetLocked()
                throw e
            }
        }
    }

    private fun ensureRuntimeFiles() {
        if (runtimePrepared) return
        synchronized(runtimeReadyLock) {
            if (runtimePrepared) return
            cacheDir.mkdirs()
            val baseDir = File(cacheDir, "runtime/base").apply { mkdirs() }
            File(baseDir, "__init__.py").writeText("", Charsets.UTF_8)
            File(baseDir, "spider.py").writeText(BASE_SPIDER_PY, Charsets.UTF_8)
            File(cacheDir, "runtime/bridge.py").writeText(BRIDGE_PY, Charsets.UTF_8)
            runtimePrepared = true
        }
    }

    private fun ensureSlotProcessLocked(slot: SiteSlot) {
        if (slot.process?.isAlive == true && slot.writer != null && slot.reader != null) return
        slot.resetLocked()
        val cmd = detectPythonCommand()
            ?: throw IOException("未检测到本机 Python 3，请先安装 Python 3 并加入系统 PATH 后即可运行 .py 影视源")
        ensureRuntimeFiles()
        val bridgeFile = File(cacheDir, "runtime/bridge.py")

        val pb = ProcessBuilder(cmd + listOf("-u", bridgeFile.absolutePath))
        pb.directory(File(cacheDir, "runtime"))
        pb.environment()["PYTHONIOENCODING"] = "utf-8"
        pb.environment()["PYTHONUTF8"] = "1"
        pb.redirectError(ProcessBuilder.Redirect.DISCARD)
        val p = pb.start()
        slot.process = p
        slot.writer = BufferedWriter(OutputStreamWriter(p.outputStream, Charsets.UTF_8))
        slot.reader = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8))
    }

    private fun detectPythonCommand(): List<String>? {
        pythonCmd?.let { return it }
        val isWin = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val candidates = if (isWin) {
            listOf(listOf("python"), listOf("py", "-3"), listOf("python3"))
        } else {
            listOf(listOf("python3"), listOf("python"))
        }
        for (c in candidates) {
            val ok = runCatching {
                val p = ProcessBuilder(c + "--version").redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText()
                p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0 && out.contains("Python 3", ignoreCase = true)
            }.getOrDefault(false)
            if (ok) {
                pythonCmd = c
                return c
            }
        }
        return null
    }

    override fun close() {
        closed = true
        val snapshot = synchronized(slotsLock) {
            val copy = siteSlots.values.toList()
            siteSlots.clear()
            copy
        }
        snapshot.forEach { it.close() }
        ioExecutor.shutdownNow()
    }

    private fun parseCategories(arr: JSONArray?): List<VodCategory> {
        if (arr == null) return emptyList()
        val out = mutableListOf<VodCategory>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("type_id").trim()
            val name = o.optString("type_name").trim()
            if (id.isNotEmpty() && name.isNotEmpty()) out += VodCategory(id, name)
        }
        return out
    }

    private fun parseItems(arr: JSONArray?, site: MacCmsSite): List<VodItem> {
        if (arr == null) return emptyList()
        val out = mutableListOf<VodItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("vod_id").trim()
            val title = o.optString("vod_name").trim()
            if (id.isEmpty() || title.isEmpty()) continue
            out += VodItem(
                id = id,
                title = title,
                cover = o.optString("vod_pic").trim(),
                remarks = o.optString("vod_remarks").trim(),
                siteKey = site.key,
                siteName = site.name,
            )
        }
        return out
    }

    private fun extractPlayUrl(rawValue: Any?): String {
        if (rawValue == null || rawValue === JSONObject.NULL) return ""
        if (rawValue is JSONArray) {
            for (i in 0 until rawValue.length()) {
                val u = stripLabelPrefix(rawValue.optString(i))
                if (u.startsWith("http://", true) || u.startsWith("https://", true)) return u
            }
            return ""
        }
        val text = rawValue.toString().trim()
        if (text.isEmpty() || text.equals("null", true)) return ""
        // 兼容形如 "正片$https://..." 或多条 "标清$https://...#超清$https://..."
        for (part in text.split('#')) {
            val cleaned = stripLabelPrefix(part)
            if (cleaned.startsWith("http://", true) || cleaned.startsWith("https://", true)) return cleaned
        }
        return stripLabelPrefix(text)
    }

    private fun stripLabelPrefix(raw: String): String {
        val t = raw.trim()
        val dollar = t.indexOf('$')
        return if (dollar >= 0 && dollar + 1 < t.length) t.substring(dollar + 1).trim() else t
    }

    private fun parseHeaders(raw: Any?): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val obj = when (raw) {
            is JSONObject -> raw
            is String -> if (raw.trim().startsWith("{")) runCatching { JSONObject(raw) }.getOrNull() else null
            else -> null
        } ?: return out
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k).trim()
            if (k.isNotBlank() && v.isNotBlank()) out[k] = v
        }
        return out
    }

    private fun md5Hex(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    companion object {
        private val BASE_SPIDER_PY = """
            # -*- coding: utf-8 -*-
            import re, json, urllib.request, urllib.parse, ssl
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
                    self.content = text.encode('utf-8', 'ignore')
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
                def fetch(self, url, params=None, headers=None, cookies=None, timeout=12, verify=False, allow_redirects=True, **kw):
                    if self._sess is not None:
                        return self._sess.get(url, params=params, headers=headers, cookies=cookies, timeout=timeout, verify=verify, allow_redirects=allow_redirects)
                    if params:
                        sep = "&" if "?" in url else "?"
                        url = url + sep + urllib.parse.urlencode(params)
                    req = urllib.request.Request(url, headers=headers or {"User-Agent": "Mozilla/5.0"})
                    ctx = ssl._create_unverified_context()
                    with urllib.request.urlopen(req, timeout=timeout, context=ctx) as r:
                        txt = r.read().decode("utf-8", "ignore")
                        return _SimpleResp(r.status, txt, r.geturl(), dict(r.headers))
                def post(self, url, data=None, json=None, headers=None, cookies=None, timeout=12, verify=False, **kw):
                    if self._sess is not None:
                        return self._sess.post(url, data=data, json=json, headers=headers, cookies=cookies, timeout=timeout, verify=verify)
                    payload = urllib.parse.urlencode(data).encode() if isinstance(data, dict) else (data.encode() if isinstance(data, str) else data)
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
        """.trimIndent() + "\n"

        private val BRIDGE_PY = """
            # -*- coding: utf-8 -*-
            import sys, os, json, socket, importlib.util, traceback, io
            sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
            socket.setdefaulttimeout(8)
            try:
                import urllib3
                urllib3.disable_warnings()
            except Exception:
                pass
            # 强制为所有爬虫的 requests 请求加上 5 秒超时上限与禁用无效证书报错，彻底防止坏站挂死整个桥接进程
            socket.setdefaulttimeout(5)
            try:
                import requests as _rq_patch
                _orig_session_request = _rq_patch.Session.request
                def _bounded_request(self, *args, **kwargs):
                    t = kwargs.get("timeout")
                    if t is None:
                        kwargs["timeout"] = (4, 6)
                    elif isinstance(t, (int, float)) and t > 6:
                        kwargs["timeout"] = (4, 6)
                    elif isinstance(t, tuple) and len(t) == 2:
                        kwargs["timeout"] = (min(t[0] or 4, 4), min(t[1] or 6, 6))
                    if "verify" not in kwargs:
                        kwargs["verify"] = False
                    return _orig_session_request(self, *args, **kwargs)
                _rq_patch.Session.request = _bounded_request
            except Exception:
                pass

            SPIDERS = {}

            def load_spider(site_key, script_path, ext):
                cache_key = f"{site_key}::{script_path}"
                if cache_key in SPIDERS:
                    return SPIDERS[cache_key]
                mod_name = "tvbox_py_" + str(abs(hash(cache_key)))
                spec = importlib.util.spec_from_file_location(mod_name, script_path)
                mod = importlib.util.module_from_spec(spec)
                spec.loader.exec_module(mod)
                cls = getattr(mod, "Spider", None)
                if cls is None:
                    raise RuntimeError("脚本未定义 Spider 类")
                inst = cls()
                try:
                    inst.init(ext or "")
                except TypeError:
                    try:
                        inst.init()
                    except Exception:
                        pass
                SPIDERS[cache_key] = inst
                return inst

            def handle(req):
                action = req.get("action", "")
                sp = load_spider(req.get("siteKey", ""), req.get("scriptPath", ""), req.get("ext", ""))
                p = req.get("params") or {}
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
                    return res
                if action == "category":
                    return sp.categoryContent(str(p.get("tid", "")), str(p.get("pg", "1")), False, {}) or {}
                if action == "search":
                    try:
                        return sp.searchContent(str(p.get("key", "")), False, str(p.get("pg", "1"))) or {}
                    except TypeError:
                        return sp.searchContent(str(p.get("key", "")), False) or {}
                if action == "detail":
                    return sp.detailContent([str(p.get("id", ""))]) or {}
                if action == "play":
                    return sp.playerContent(str(p.get("flag", "")), str(p.get("id", "")), []) or {}
                raise RuntimeError(f"未知操作: {action}")

            real_stdout = sys.stdout
            for raw_line in sys.stdin:
                line = raw_line.strip()
                if not line:
                    continue
                # 屏蔽爬虫内部 print() 防止污染 JSON Lines 协议通道
                sys.stdout = io.StringIO()
                try:
                    req = json.loads(line)
                    data = handle(req)
                    out = {"ok": True, "data": data}
                except Exception as exc:
                    out = {"ok": False, "error": str(exc) or traceback.format_exc().splitlines()[-1]}
                finally:
                    sys.stdout = real_stdout
                real_stdout.write(json.dumps(out, ensure_ascii=False) + "\n")
                real_stdout.flush()
        """.trimIndent() + "\n"
    }
}
