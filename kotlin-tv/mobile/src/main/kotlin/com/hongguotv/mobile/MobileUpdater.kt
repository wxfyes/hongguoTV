// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

data class MobileReleaseInfo(
    val version: String,
    val tag: String,
    val apkName: String,
    val apkUrl: String,
    val sizeBytes: Long,
    val notes: String,
)

/**
 * 手机端独立更新检查与下载安装（仅追踪 mobile-v* Release，与 TV/桌面端完全隔离）：
 * - 检查更新优先经国内免外网镜像（gh-proxy.org）拉取固定渠道 mobile-latest/mobile-update.json，
 *   失败时自动回退 GitHub Releases API；
 * - 下载安装包优先走国内加速镜像直连满速下载，GitHub 原链做最终兜底。
 */
class MobileUpdater(http: OkHttpClient) {
    private val client =
        http.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()

    fun checkLatest(currentVersion: String = BuildConfig.VERSION_NAME): MobileReleaseInfo? {
        val repo = BuildConfig.REPOSITORY
        // 1. 优先走国内免外网镜像拉取轻量化 mobile-update.json（秒回，不依赖 api.github.com）
        val manifestOrigin = "https://github.com/$repo/releases/download/mobile-latest/mobile-update.json"
        for (url in acceleratedUrls(manifestOrigin)) {
            val info = runCatching { fetchManifest(url) }.getOrNull()
            if (info != null) {
                return if (compareVersions(info.version, currentVersion) > 0) info else null
            }
        }
        // 2. 兜底回退 GitHub Releases API
        return checkViaGithubApi(repo, currentVersion)
    }

    private fun fetchManifest(url: String): MobileReleaseInfo? {
        val req = Request.Builder().url(url).header("User-Agent", "HongguoMobile").build()
        val body = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            resp.body?.string().orEmpty()
        }
        return parseManifestJson(body)
    }

    private fun checkViaGithubApi(repo: String, currentVersion: String): MobileReleaseInfo? {
        val apiUrl = "https://api.github.com/repos/$repo/releases?per_page=25"
        val req =
            Request.Builder()
                .url(apiUrl)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "HongguoMobile/$currentVersion")
                .build()
        val body =
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("检查更新失败（HTTP ${resp.code}）")
                resp.body?.string().orEmpty()
            }
        val arr = JSONArray(body)
        val candidates = mutableListOf<MobileReleaseInfo>()
        for (i in 0 until arr.length()) {
            val rel = arr.optJSONObject(i) ?: continue
            if (rel.optBoolean("draft", false)) continue
            val tag = rel.optString("tag_name", "")
            if (!tag.startsWith("mobile-v")) continue
            val ver = tag.removePrefix("mobile-v")
            if (parseVersion(ver) == null) continue
            val asset = pickApkAsset(rel.optJSONArray("assets")) ?: continue
            candidates +=
                MobileReleaseInfo(
                    version = ver,
                    tag = tag,
                    apkName = asset.optString("name"),
                    apkUrl = asset.optString("browser_download_url"),
                    sizeBytes = asset.optLong("size", 0L),
                    notes = rel.optString("body", "").take(1000),
                )
        }
        val latest =
            candidates.maxWithOrNull { a, b -> compareVersions(a.version, b.version) }
                ?: return null
        return if (compareVersions(latest.version, currentVersion) > 0) latest else null
    }

    fun downloadApk(
        context: Context,
        info: MobileReleaseInfo,
        onProgress: (Int) -> Unit,
    ): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, info.apkName.ifBlank { "hongguo-mobile-update.apk" })
        val part = File(dir, target.name + ".part")
        // 国内镜像优先，免外网 0 等待满速下载，原链兜底
        val urls = acceleratedUrls(info.apkUrl)
        var lastError: IOException? = null
        for (url in urls) {
            try {
                val req = Request.Builder().url(url).header("User-Agent", "HongguoMobile").build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("下载失败（HTTP ${resp.code}）")
                    val body = resp.body ?: throw IOException("下载内容为空")
                    val total = body.contentLength().takeIf { it > 0 } ?: info.sizeBytes
                    part.outputStream().use { out ->
                        val buf = ByteArray(32 * 1024)
                        var copied = 0L
                        var lastPct = -1
                        val input = body.byteStream()
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            copied += n
                            if (total > 0) {
                                val pct = ((copied * 100) / total).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                    }
                }
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) throw IOException("无法保存安装包")
                return target
            } catch (e: IOException) {
                part.delete()
                lastError = e
            }
        }
        throw lastError ?: IOException("所有线路下载均失败")
    }

    fun launchInstaller(context: Context, apkFile: File) {
        val uri =
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
        val intent =
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        context.startActivity(intent)
    }

    private fun pickApkAsset(assets: JSONArray?): JSONObject? {
        if (assets == null) return null
        val list = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }
        return list.firstOrNull { it.optString("name").contains("universal") && it.optString("name").endsWith(".apk") }
            ?: list.firstOrNull { it.optString("name").endsWith(".apk") }
    }

    companion object {
        private val CHINA_MIRRORS = listOf(
            "https://gh-proxy.org/",
            "https://ghfast.top/",
        )

        internal fun acceleratedUrls(originUrl: String): List<String> {
            val clean = originUrl.trim()
            if (clean.isEmpty()) return emptyList()
            if (CHINA_MIRRORS.any { clean.startsWith(it, ignoreCase = true) }) return listOf(clean)
            return CHINA_MIRRORS.map { it + clean } + clean
        }

        internal fun parseManifestJson(raw: String): MobileReleaseInfo? {
            val o = runCatching { JSONObject(raw.trim()) }.getOrNull() ?: return null
            val version = o.optString("version").trim()
            val tag = o.optString("tag").trim()
            val apkName = o.optString("apkName").trim()
            val apkUrl = o.optString("apkUrl").trim()
            if (parseVersion(version) == null || tag.isEmpty() || apkUrl.isEmpty()) return null
            return MobileReleaseInfo(
                version = version,
                tag = tag,
                apkName = apkName.ifEmpty { "hongguo-mobile-$version-universal.apk" },
                apkUrl = apkUrl,
                sizeBytes = o.optLong("sizeBytes", 0L),
                notes = o.optString("notes", "").take(1000),
            )
        }

        internal fun parseVersion(v: String): List<Int>? {
            val clean = v.trim().substringBefore('-')
            val parts = clean.split(".")
            if (parts.isEmpty() || parts.size > 4) return null
            return parts.map { it.toIntOrNull() ?: return null }
        }

        internal fun compareVersions(a: String, b: String): Int {
            val pa = parseVersion(a) ?: return 0
            val pb = parseVersion(b) ?: return 0
            val len = maxOf(pa.size, pb.size)
            for (i in 0 until len) {
                val va = pa.getOrElse(i) { 0 }
                val vb = pb.getOrElse(i) { 0 }
                if (va != vb) return va.compareTo(vb)
            }
            return 0
        }
    }
}
