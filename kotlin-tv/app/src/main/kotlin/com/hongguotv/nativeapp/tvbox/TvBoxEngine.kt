// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.tvbox

import android.app.Activity
import android.content.Context
import com.github.catvod.Runtime
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/**
 * 进程级 TVBox 运行时总控：懒加载初始化，用户未进入「影视/直播」前几乎零资源占用。
 */
internal object TvBoxEngine {
    private val lock = Any()
    @Volatile private var initialized = false
    @Volatile private var cachedConfig: TvBoxConfig? = null

    lateinit var http: OkHttpClient
        private set
    lateinit var store: VodStore
        private set
    lateinit var jarLoader: TvBoxJarLoader
        private set
    lateinit var siteClient: TvBoxSiteClient
        private set
    private var localProxy: TvBoxLocalProxy? = null

    fun ensureInit(context: Context, activity: Activity? = null) {
        Runtime.init(context.applicationContext)
        if (activity != null) Runtime.setActivity(activity)
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            val app = context.applicationContext
            http = OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
            store = VodStore(app)
            jarLoader = TvBoxJarLoader(app, http)
            siteClient = TvBoxSiteClient(http, jarLoader)
            localProxy = runCatching { TvBoxLocalProxy { params -> jarLoader.proxy(params) } }.getOrNull()
            initialized = true
        }
    }

    fun currentConfig(): TvBoxConfig? = cachedConfig

    fun loadConfig(forceReload: Boolean = false): TvBoxConfig {
        val url = store.tvBoxConfigUrl
        val existing = cachedConfig
        if (!forceReload && existing != null && existing.sourceUrl == url) return existing
        val loaded = TvBoxConfigLoader.fetch(http, url)
        if (forceReload) jarLoader.clear()
        cachedConfig = loaded
        return loaded
    }

    fun updateConfigUrl(newUrl: String) {
        store.tvBoxConfigUrl = newUrl
        cachedConfig = null
        jarLoader.clear()
    }

    fun orderedSites(config: TvBoxConfig): List<TvBoxSite> {
        val (direct, others) = config.sites.partition { it.isDirectPriority }
        return direct + others
    }

    fun resolveSite(config: TvBoxConfig, key: String? = null): TvBoxSite? {
        val list = orderedSites(config)
        val want = key?.takeIf { it.isNotBlank() } ?: store.selectedSiteKey
        return list.firstOrNull { it.key == want } ?: list.firstOrNull()
    }

    fun findSite(siteKey: String): TvBoxSite? =
        cachedConfig?.sites?.firstOrNull { it.key == siteKey }
}
