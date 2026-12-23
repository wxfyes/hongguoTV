// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.tvbox

import android.app.Activity
import android.content.Context
import com.github.catvod.Runtime
import com.hongguotv.nativeapp.live.LiveEpgService
import com.hongguotv.nativeapp.live.LiveHealthCache
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

internal data class PrefetchedVodHome(
    val sourceUrl: String,
    val config: TvBoxConfig,
    val orderedSites: List<TvBoxSite>,
    val activeSite: TvBoxSite,
    val page: VodPage,
    val fetchedAt: Long,
)

/**
 * 进程级 TVBox 运行时总控：
 * - 支持应用启动空闲时后台静默预加载影视配置与首页站点，切到「影视」0 毫秒秒开；
 * - 内置磁盘/内存缓存限额自动清理与低内存守护，绝不撑爆老电视存储与内存。
 */
internal object TvBoxEngine {
    private const val PREFETCH_TTL_MS = 15 * 60 * 1000L
    private val lock = Any()
    @Volatile private var initialized = false
    @Volatile private var cachedConfig: TvBoxConfig? = null
    @Volatile private var prefetchedHome: PrefetchedVodHome? = null
    @Volatile private var prefetchFuture: Future<PrefetchedVodHome?>? = null

    private val prefetchWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hongguotv-vod-prefetch").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }
    }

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
            TvBoxTlsCompat.installHttpsUrlConnectionDefaults()
            http = TvBoxTlsCompat.applyTo(
                OkHttpClient.Builder()
                    .connectTimeout(12, TimeUnit.SECONDS)
                    .readTimeout(20, TimeUnit.SECONDS)
                    .writeTimeout(15, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true),
            ).build()
            store = VodStore(app)
            jarLoader = TvBoxJarLoader(app, http)
            siteClient = TvBoxSiteClient(http, jarLoader)
            localProxy = runCatching { TvBoxLocalProxy { params -> jarLoader.proxy(params) } }.getOrNull()
            // 启动初始化时顺手清理一次过期旧爬虫 JAR，防止长期使用堆积存储
            prefetchWorker.execute { runCatching { jarLoader.pruneDiskCache() } }
            initialized = true
        }
    }

    fun currentConfig(): TvBoxConfig? = cachedConfig

    fun loadConfig(forceReload: Boolean = false): TvBoxConfig {
        val url = store.tvBoxConfigUrl
        val existing = cachedConfig
        if (!forceReload && existing != null && existing.sourceUrl == url) return existing
        val loaded = TvBoxConfigLoader.fetch(http, url)
        if (forceReload) {
            jarLoader.clear()
            prefetchedHome = null
        }
        cachedConfig = loaded
        return loaded
    }

    fun updateConfigUrl(newUrl: String) {
        store.tvBoxConfigUrl = newUrl
        cachedConfig = null
        prefetchedHome = null
        jarLoader.clear()
    }

    /**
     * 后台静默预加载影视配置与默认首页站点（在短剧首屏就绪后的空闲窗口执行）：
     * 切进「影视」时直接命中预加载缓存，零等待秒开！
     */
    fun prefetchVodHomeAsync(context: Context, onCoversReady: (List<String>) -> Unit = {}) {
        ensureInit(context)
        val existing = getPrefetchedHome(null)
        if (existing != null) return
        synchronized(lock) {
            val running = prefetchFuture
            if (running != null && !running.isDone) return
            prefetchFuture = prefetchWorker.submit<PrefetchedVodHome?> {
                runCatching {
                    val cfg = loadConfig(forceReload = false)
                    val sites = orderedSites(cfg)
                    if (sites.isEmpty()) return@runCatching null
                    val chosen = resolveSite(cfg, null) ?: sites.first()
                    val candidates = listOf(chosen) + sites.filter { it.isDirectPriority && it.key != chosen.key }.take(2)
                    var loadedPage: VodPage? = null
                    var activeSite = chosen
                    for (site in candidates) {
                        val page = runCatching { siteClient.home(site, cfg.spider) }.getOrNull()
                        if (page != null && (page.items.isNotEmpty() || page.categories.isNotEmpty())) {
                            loadedPage = page
                            activeSite = site
                            break
                        }
                    }
                    val page = loadedPage ?: return@runCatching null
                    val snapshot = PrefetchedVodHome(
                        sourceUrl = cfg.sourceUrl,
                        config = cfg,
                        orderedSites = sites,
                        activeSite = activeSite,
                        page = page,
                        fetchedAt = System.currentTimeMillis(),
                    )
                    prefetchedHome = snapshot
                    val covers = page.items.mapNotNull { it.cover.takeIf { c -> c.startsWith("http") } }.take(8)
                    if (covers.isNotEmpty()) runCatching { onCoversReady(covers) }
                    snapshot
                }.getOrNull()
            }
        }
    }

    /** 获取当前有效（15 分钟内且源/站点匹配）的预加载影视首页数据。 */
    fun getPrefetchedHome(targetSiteKey: String?): PrefetchedVodHome? {
        if (!initialized) return null
        val snap = prefetchedHome ?: return null
        val now = System.currentTimeMillis()
        if (now - snap.fetchedAt > PREFETCH_TTL_MS || snap.sourceUrl != store.tvBoxConfigUrl) {
            prefetchedHome = null
            return null
        }
        val want = targetSiteKey?.takeIf { it.isNotBlank() } ?: store.selectedSiteKey
        if (want.isNotBlank() && snap.activeSite.key != want) return null
        return snap
    }

    /** 若预加载任务正在运行中，等待最多 4 秒直接复用结果，避免用户刚进影视重复发请求。 */
    fun awaitPrefetchedHome(targetSiteKey: String?): PrefetchedVodHome? {
        getPrefetchedHome(targetSiteKey)?.let { return it }
        val running = prefetchFuture ?: return null
        if (running.isDone) return getPrefetchedHome(targetSiteKey)
        val result = runCatching { running.get(4, TimeUnit.SECONDS) }.getOrNull() ?: return null
        val want = targetSiteKey?.takeIf { it.isNotBlank() } ?: store.selectedSiteKey
        if (result.sourceUrl != store.tvBoxConfigUrl) return null
        if (want.isNotBlank() && result.activeSite.key != want) return null
        return result
    }

    fun cacheVodHome(config: TvBoxConfig, sites: List<TvBoxSite>, activeSite: TvBoxSite, page: VodPage) {
        prefetchedHome = PrefetchedVodHome(
            sourceUrl = config.sourceUrl,
            config = config,
            orderedSites = sites,
            activeSite = activeSite,
            page = page,
            fetchedAt = System.currentTimeMillis(),
        )
    }

    /** 低内存自动清理：清理预加载缓存、过期直播测活记录、EPG 缓存及多余爬虫磁盘文件。 */
    fun trimMemory(aggressive: Boolean) {
        LiveHealthCache.trimExpired()
        if (aggressive) {
            prefetchedHome = null
            LiveEpgService.trimMemory()
        }
        if (initialized) {
            prefetchWorker.execute { runCatching { jarLoader.pruneDiskCache() } }
        }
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
