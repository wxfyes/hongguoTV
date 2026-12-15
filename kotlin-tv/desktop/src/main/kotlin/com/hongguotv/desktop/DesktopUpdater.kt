// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

data class DesktopReleaseInfo(
    val version: String,
    val tag: String,
    val releaseUrl: String,
    val assetUrl: String?,
    val assetName: String?,
    val notes: String,
)

/**
 * 桌面端独立更新检查器：仅查询 GitHub Releases 中以 `desktop-v` 开头的发布，
 * 与 Android TV 端的 `latest` Release（kotlin-v*）完全物理隔离，互不干扰。
 */
class DesktopUpdater(http: OkHttpClient) {
    private val client =
        http.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()

    fun checkLatest(currentVersion: String = DesktopBuildConfig.VERSION): DesktopReleaseInfo? {
        val repo = DesktopBuildConfig.REPOSITORY
        val apiUrl = "https://api.github.com/repos/$repo/releases?per_page=20"
        val req =
            Request.Builder()
                .url(apiUrl)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "HongguoTV-Desktop/$currentVersion")
                .build()
        val body =
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("检查更新失败（HTTP ${resp.code}）")
                resp.body?.string().orEmpty()
            }
        val list = JSONArray(body)
        val candidates = mutableListOf<DesktopReleaseInfo>()
        for (i in 0 until list.length()) {
            val rel = list.optJSONObject(i) ?: continue
            if (rel.optBoolean("draft", false)) continue
            val tag = rel.optString("tag_name", "")
            if (!tag.startsWith("desktop-v")) continue
            val ver = tag.removePrefix("desktop-v")
            if (parseVersion(ver) == null) continue
            val (assetName, assetUrl) = pickAssetForCurrentOs(rel.optJSONArray("assets"))
            candidates +=
                DesktopReleaseInfo(
                    version = ver,
                    tag = tag,
                    releaseUrl = rel.optString("html_url", "https://github.com/$repo/releases/tag/$tag"),
                    assetUrl = assetUrl,
                    assetName = assetName,
                    notes = rel.optString("body", "").take(1200),
                )
        }
        val latest =
            candidates.maxWithOrNull { a, b -> compareVersions(a.version, b.version) }
                ?: return null
        return if (compareVersions(latest.version, currentVersion) > 0) latest else null
    }

    private fun pickAssetForCurrentOs(assets: JSONArray?): Pair<String?, String?> {
        if (assets == null) return null to null
        val os = System.getProperty("os.name").orEmpty().lowercase()
        val arch = System.getProperty("os.arch").orEmpty().lowercase()
        val preferredExt =
            when {
                os.contains("win") -> listOf(".msi", ".exe", "windows")
                os.contains("mac") ->
                    if (arch.contains("aarch64") || arch.contains("arm"))
                        listOf("arm64.dmg", ".dmg")
                    else listOf("x64.dmg", ".dmg")
                else -> listOf(".deb", ".appimage", "linux")
            }
        val parsed =
            (0 until assets.length()).mapNotNull { idx ->
                val a: JSONObject = assets.optJSONObject(idx) ?: return@mapNotNull null
                a.optString("name") to a.optString("browser_download_url")
            }
        for (marker in preferredExt) {
            parsed.firstOrNull { (name, _) -> name.lowercase().contains(marker) }?.let { return it }
        }
        return null to null
    }

    companion object {
        internal fun parseVersion(v: String): List<Int>? {
            val parts = v.trim().split(".")
            if (parts.isEmpty() || parts.size > 4) return null
            val nums = parts.map { it.toIntOrNull() ?: return null }
            return nums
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
