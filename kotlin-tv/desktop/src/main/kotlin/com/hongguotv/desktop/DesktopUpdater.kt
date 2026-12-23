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
) {
    /** 国内免外网高速加速下载链接（优先 gh-proxy.org）。 */
    val acceleratedAssetUrl: String?
        get() = assetUrl?.takeIf { it.isNotBlank() }?.let { DesktopUpdater.toChinaMirrorUrl(it) }
}

/**
 * 桌面端独立更新检查器（与 Android TV / 手机端完全物理隔离）：
 * - 检查更新优先经国内免外网镜像（gh-proxy.org）拉取 desktop-latest/desktop-update.json，
 *   失败时自动回退 GitHub Releases API；
 * - 提供国内高速下载直链（acceleratedAssetUrl）与 GitHub 原链（assetUrl）双通道。
 */
class DesktopUpdater(http: OkHttpClient) {
    private val client =
        http.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()

    fun checkLatest(currentVersion: String = DesktopBuildConfig.VERSION): DesktopReleaseInfo? {
        val repo = DesktopBuildConfig.REPOSITORY
        // 1. 优先走国内免外网镜像拉取 desktop-update.json（秒回，不依赖 api.github.com）
        val manifestOrigin = "https://github.com/$repo/releases/download/desktop-latest/desktop-update.json"
        for (url in acceleratedUrls(manifestOrigin)) {
            val info = runCatching { fetchManifest(url, repo) }.getOrNull()
            if (info != null) {
                return if (compareVersions(info.version, currentVersion) > 0) info else null
            }
        }
        // 2. 兜底回退 GitHub Releases API
        return checkViaGithubApi(repo, currentVersion)
    }

    private fun fetchManifest(url: String, repo: String): DesktopReleaseInfo? {
        val req = Request.Builder().url(url).header("User-Agent", "HongguoTV-Desktop").build()
        val body = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            resp.body?.string().orEmpty()
        }
        return parseManifestJson(body, repo)
    }

    private fun checkViaGithubApi(repo: String, currentVersion: String): DesktopReleaseInfo? {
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

    companion object {
        private const val PRIMARY_CHINA_MIRROR = "https://gh-proxy.org/"
        private val CHINA_MIRRORS = listOf(
            PRIMARY_CHINA_MIRROR,
            "https://ghfast.top/",
        )

        internal fun toChinaMirrorUrl(originUrl: String): String {
            val clean = originUrl.trim()
            if (clean.isEmpty() || CHINA_MIRRORS.any { clean.startsWith(it, ignoreCase = true) }) return clean
            return PRIMARY_CHINA_MIRROR + clean
        }

        internal fun acceleratedUrls(originUrl: String): List<String> {
            val clean = originUrl.trim()
            if (clean.isEmpty()) return emptyList()
            if (CHINA_MIRRORS.any { clean.startsWith(it, ignoreCase = true) }) return listOf(clean)
            return CHINA_MIRRORS.map { it + clean } + clean
        }

        internal fun parseManifestJson(
            raw: String,
            repo: String = DesktopBuildConfig.REPOSITORY,
            osName: String = System.getProperty("os.name").orEmpty(),
            osArch: String = System.getProperty("os.arch").orEmpty(),
        ): DesktopReleaseInfo? {
            val o = runCatching { JSONObject(raw.trim()) }.getOrNull() ?: return null
            val ver = o.optString("version").trim()
            val tag = o.optString("tag").trim().ifEmpty { "desktop-v$ver" }
            if (parseVersion(ver) == null) return null
            val (assetName, assetUrl) = pickAssetForOs(o.optJSONArray("assets"), osName, osArch)
            return DesktopReleaseInfo(
                version = ver,
                tag = tag,
                releaseUrl = o.optString("releaseUrl", "https://github.com/$repo/releases/tag/$tag"),
                assetUrl = assetUrl,
                assetName = assetName,
                notes = o.optString("notes", "").take(1200),
            )
        }

        private fun pickAssetForCurrentOs(assets: JSONArray?): Pair<String?, String?> =
            pickAssetForOs(assets, System.getProperty("os.name").orEmpty(), System.getProperty("os.arch").orEmpty())

        internal fun pickAssetForOs(assets: JSONArray?, osName: String, osArch: String): Pair<String?, String?> {
            if (assets == null) return null to null
            val os = osName.lowercase()
            val arch = osArch.lowercase()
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
                    val url = a.optString("url").ifBlank { a.optString("browser_download_url") }
                    a.optString("name") to url
                }
            for (marker in preferredExt) {
                parsed.firstOrNull { (name, url) -> name.lowercase().contains(marker) && url.isNotBlank() }?.let { return it }
            }
            return null to null
        }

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
