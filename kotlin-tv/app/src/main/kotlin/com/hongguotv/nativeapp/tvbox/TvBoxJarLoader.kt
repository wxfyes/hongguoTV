// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.tvbox

import android.content.Context
import android.util.Log
import com.github.catvod.crawler.Spider
import com.github.catvod.utils.Crypto
import com.github.catvod.utils.Path
import com.github.catvod.utils.Util
import dalvik.system.DexClassLoader
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * TVBox spider.jar 动态加载器：
 * - 支持 url;md5;xxxx 缓存校验与图片前导壳剥离（定位 PK\x03\x04）
 * - 自动调用 com.github.catvod.spider.Init.init(Context) 与注册 Proxy.proxy(Map)
 * - 按 site.key 缓存已初始化的 Spider 实例，失败不污染其他站点
 */
internal class TvBoxJarLoader(
    private val context: Context,
    private val http: OkHttpClient,
) {
    private val loaders = ConcurrentHashMap<String, DexClassLoader>()
    private val proxyMethods = ConcurrentHashMap<String, Method>()
    private val spiders = ConcurrentHashMap<String, Spider>()
    private val locks = ConcurrentHashMap<String, Any>()
    @Volatile private var recentJarKey: String? = null

    fun clear() {
        spiders.values.forEach { runCatching { it.close() } }
        spiders.clear()
        loaders.clear()
        proxyMethods.clear()
        recentJarKey = null
    }

    /**
     * 自动清理过期的 spider.jar 与 dex 优化缓存（保留最近 maxJars 个且总容量不超过 maxBytes），
     * 避免老电视反复切换影视源后堆积垃圾撑爆存储空间。
     */
    fun pruneDiskCache(
        keepJarKeys: Set<String> = loaders.keys,
        maxJars: Int = 3,
        maxBytes: Long = 24L * 1024 * 1024,
    ) {
        runCatching {
            val jarDir = Path.jar()
            val files = jarDir.listFiles().orEmpty()
            val jars = files.filter { it.isFile && it.name.endsWith(".jar") }
                .sortedByDescending { it.lastModified() }
            val keepNames = HashSet<String>()
            keepJarKeys.forEach { keepNames += "$it.jar" }

            var usedBytes = 0L
            var keptCount = 0
            for (jar in jars) {
                val protected = jar.name in keepNames
                val jarKey = jar.name.removeSuffix(".jar")
                val optDir = File(jarDir, "opt_$jarKey")
                val entrySize = jar.length() + dirSize(optDir)
                if (protected || (keptCount < maxJars && usedBytes + entrySize <= maxBytes)) {
                    keepNames += jar.name
                    keptCount++
                    usedBytes += entrySize
                } else {
                    jar.setWritable(true)
                    jar.delete()
                    deleteRecursively(optDir)
                }
            }
            // 清理孤立的 opt_* 目录
            files.filter { it.isDirectory && it.name.startsWith("opt_") }.forEach { dir ->
                val jarName = dir.name.removePrefix("opt_") + ".jar"
                if (jarName !in keepNames) deleteRecursively(dir)
            }
        }
    }

    private fun dirSize(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        return file.listFiles().orEmpty().sumOf { dirSize(it) }
    }

    private fun deleteRecursively(file: File) {
        if (!file.exists()) return
        if (file.isDirectory) {
            file.listFiles().orEmpty().forEach { deleteRecursively(it) }
        }
        file.setWritable(true)
        file.delete()
    }

    fun getSpider(site: TvBoxSite, defaultJar: String): Spider {
        val jarSpec = site.jar.ifBlank { defaultJar }
        if (jarSpec.isBlank()) throw IOException("当前站点缺少 spider.jar 地址")
        val cacheKey = "${Util.md5(jarSpec)}_${site.key}"
        spiders[cacheKey]?.let { return it }
        val lock = lockFor(cacheKey)
        synchronized(lock) {
            spiders[cacheKey]?.let { return it }
            val jarKey = Util.md5(jarSpec)
            val loader = ensureLoader(jarKey, jarSpec)
            recentJarKey = jarKey
            val className = resolveClassName(site.api)
            val instance = instantiateSpider(loader, className, site.key)
            try {
                if (site.ext.isNotBlank()) {
                    instance.init(context.applicationContext, site.ext)
                } else {
                    instance.init(context.applicationContext)
                }
            } catch (t: Throwable) {
                throw IOException("初始化站点「${site.name}」失败：${rootCause(t)}", t)
            }
            spiders[cacheKey] = instance
            return instance
        }
    }

    fun proxy(params: Map<String, String>): Array<Any>? {
        val siteKey = params["siteKey"].orEmpty()
        if (siteKey.isNotBlank()) {
            val match = spiders.entries.firstOrNull { it.key.endsWith("_$siteKey") }?.value
            if (match != null) {
                runCatching {
                    val res = match.proxy(params)
                    if (res != null && res.size >= 3 && (res[0] as? Int) != 404) return res
                }
            }
        }
        val primary = recentJarKey?.let { proxyMethods[it] }
        if (primary != null) {
            invokeStaticProxy(primary, params)?.let { return it }
        }
        for ((key, method) in proxyMethods) {
            if (key == recentJarKey) continue
            invokeStaticProxy(method, params)?.let { return it }
        }
        return null
    }

    private fun invokeStaticProxy(method: Method, params: Map<String, String>): Array<Any>? =
        runCatching {
            @Suppress("UNCHECKED_CAST")
            method.invoke(null, params) as? Array<Any>
        }.getOrNull()

    private fun ensureLoader(jarKey: String, jarSpec: String): DexClassLoader {
        loaders[jarKey]?.let { return it }
        val lock = lockFor("jar_$jarKey")
        synchronized(lock) {
            loaders[jarKey]?.let { return it }
            val parts = jarSpec.split(";md5;", limit = 2)
            val url = TvBoxConfigLoader.toAsciiUrl(parts[0].trim())
            var expectedMd5 = parts.getOrNull(1)?.trim().orEmpty()
            if (expectedMd5.startsWith("http")) {
                expectedMd5 = runCatching { downloadText(expectedMd5).trim() }.getOrDefault("")
            }
            val jarDir = Path.jar()
            val target = File(jarDir, "$jarKey.jar")
            val needDownload = !target.exists() || target.length() == 0L ||
                (expectedMd5.isNotEmpty() && !Crypto.equals(target, expectedMd5))
            if (needDownload) {
                val raw = downloadJarBytes(url)
                val cleanBytes = stripLeadingShellIfNeeded(raw)
                // Android 14+ 要求 DexClassLoader 目标文件不可写；覆写前先删除旧文件。
                if (target.exists()) target.delete()
                Util.writeFile(target, cleanBytes)
            }
            target.setReadOnly()
            runCatching { pruneDiskCache(keepJarKeys = loaders.keys + jarKey) }
            val optDir = File(jarDir, "opt_$jarKey").apply { mkdirs() }
            val loader = DexClassLoader(
                target.absolutePath,
                optDir.absolutePath,
                optDir.absolutePath,
                Spider::class.java.classLoader,
            )
            initDex(loader)
            registerStaticProxy(jarKey, loader)
            loaders[jarKey] = loader
            return loader
        }
    }

    private fun initDex(loader: DexClassLoader) {
        try {
            val initClass = loader.loadClass("com.github.catvod.spider.Init")
            initClass.getMethod("init", Context::class.java).invoke(null, context.applicationContext)
        } catch (_: ClassNotFoundException) {
            // 部分精简 spider.jar 不含全局 Init 类，跳过即可。
        } catch (e: InvocationTargetException) {
            val cause = e.cause ?: e
            Log.e("TvBoxJar", "Init.init failed", cause)
            throw IOException("加载爬虫运行时失败：${rootCause(cause)}", cause)
        } catch (t: Throwable) {
            Log.e("TvBoxJar", "Init.init error", t)
            throw IOException("加载爬虫运行时失败：${rootCause(t)}", t)
        }
    }

    private fun registerStaticProxy(jarKey: String, loader: DexClassLoader) {
        runCatching {
            val proxyClass = loader.loadClass("com.github.catvod.spider.Proxy")
            val activePort = com.github.catvod.Proxy.getPort()
            if (activePort > 0) {
                runCatching {
                    val field = proxyClass.getDeclaredField("port")
                    field.isAccessible = true
                    field.setInt(null, activePort)
                }
            }
            runCatching { proxyClass.getMethod("init").invoke(null) }
            runCatching { proxyClass.getMethod("adjustPort").invoke(null) }
            val method = proxyClass.getMethod("proxy", Map::class.java)
            proxyMethods[jarKey] = method
        }
    }

    private fun instantiateSpider(loader: DexClassLoader, className: String, siteKey: String): Spider {
        try {
            val clazz = loader.loadClass(className)
            val spider = clazz.getDeclaredConstructor().newInstance() as Spider
            spider.siteKey = siteKey
            return spider
        } catch (e: InvocationTargetException) {
            val cause = e.cause ?: e
            throw IOException("无法创建爬虫 $className：${rootCause(cause)}", cause)
        } catch (t: Throwable) {
            throw IOException("无法加载爬虫 $className：${rootCause(t)}", t)
        }
    }

    private fun resolveClassName(api: String): String {
        val clean = api.trim()
        return when {
            clean.startsWith("csp_") -> "com.github.catvod.spider.${clean.substring(4)}"
            clean.contains('.') -> clean
            else -> "com.github.catvod.spider.$clean"
        }
    }

    private fun stripLeadingShellIfNeeded(raw: ByteArray): ByteArray {
        if (raw.size >= 4 && raw[0] == 0x50.toByte() && raw[1] == 0x4B.toByte() && raw[2] == 0x03.toByte() && raw[3] == 0x04.toByte()) {
            return raw
        }
        // 部分接口把 JAR 拼在图片（JPG/PNG）尾部，定位 PK\x03\x04 剥离前导字节。
        for (i in 0..(raw.size - 4)) {
            if (raw[i] == 0x50.toByte() && raw[i + 1] == 0x4B.toByte() && raw[i + 2] == 0x03.toByte() && raw[i + 3] == 0x04.toByte()) {
                return raw.copyOfRange(i, raw.size)
            }
        }
        return raw
    }

    private fun downloadJarBytes(url: String): ByteArray {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", TvBoxConfigLoader.TVBOX_UA)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("下载 spider.jar 失败（HTTP ${resp.code}）")
            val bytes = resp.body?.bytes() ?: throw IOException("spider.jar 为空")
            if (bytes.size < 1024) throw IOException("spider.jar 体积异常（${bytes.size}B）")
            return bytes
        }
    }

    private fun downloadText(url: String): String {
        val req = Request.Builder().url(url).header("User-Agent", TvBoxConfigLoader.TVBOX_UA).get().build()
        http.newCall(req).execute().use { resp ->
            return if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
        }
    }

    private fun lockFor(key: String): Any {
        locks[key]?.let { return it }
        val fresh = Any()
        return locks.putIfAbsent(key, fresh) ?: fresh
    }

    private fun rootCause(t: Throwable): String {
        var cur: Throwable = t
        while (cur.cause != null && cur.cause !== cur) cur = cur.cause!!
        return "${cur.javaClass.simpleName}: ${cur.message ?: "未知错误"}"
    }
}
