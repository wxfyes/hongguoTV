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

/** 手机端独立更新检查与下载安装（仅追踪 mobile-v* Release，含国内镜像兜底，与 TV/桌面端隔离）。 */
class MobileUpdater(http: OkHttpClient) {
    private val client =
        http.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

    fun checkLatest(currentVersion: String = BuildConfig.VERSION_NAME): MobileReleaseInfo? {
        val repo = BuildConfig.REPOSITORY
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
        val urls =
            listOf(
                info.apkUrl,
                "https://ghfast.top/${info.apkUrl}",
                "https://gh-proxy.org/${info.apkUrl}",
            )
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
