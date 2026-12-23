// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.tvbox

import android.annotation.SuppressLint
import android.content.Context
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.github.catvod.utils.Util
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 按需懒加载无头 WebView 嗅探器：
 * 平时不实例化（0 内存），仅当 Spider 返回 parse=1 的网页地址时临时挂载嗅探真实
 * .m3u8 / .mp4 媒体地址，命中或 10 秒超时后立即销毁 WebView，保护 Android 6.0 老电视内存。
 */
internal class WebSniffer(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var timeoutTask: Runnable? = null

    @SuppressLint("SetJavaScriptEnabled")
    fun sniff(
        pageUrl: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 10_000L,
        onResult: (VodPlayResult?) -> Unit,
    ) {
        main.post {
            cancel()
            val finished = AtomicBoolean(false)
            fun finish(result: VodPlayResult?) {
                if (!finished.compareAndSet(false, true)) return
                main.post {
                    cancel()
                    onResult(result)
                }
            }
            val wv = runCatching { WebView(context) }.getOrNull()
            if (wv == null) {
                finish(null)
                return@post
            }
            webView = wv
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                blockNetworkImage = true
                cacheMode = WebSettings.LOAD_NO_CACHE
                userAgentString = headers["User-Agent"] ?: headers["user-agent"] ?: Util.CHROME
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            }
            wv.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val u = request?.url?.toString().orEmpty()
                    if (u.startsWith("http") && Util.isVideoFormat(u)) {
                        val reqHeaders = LinkedHashMap<String, String>()
                        request?.requestHeaders?.forEach { (k, v) ->
                            if (k.equals("Referer", true) || k.equals("User-Agent", true) || k.equals("Origin", true) || k.equals("Cookie", true)) {
                                reqHeaders[k] = v
                            }
                        }
                        if (!reqHeaders.keys.any { it.equals("Referer", true) }) {
                            reqHeaders["Referer"] = pageUrl
                        }
                        finish(VodPlayResult(url = u, headers = reqHeaders, needsSniff = false))
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                @SuppressLint("WebViewClientOnReceivedSslError")
                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                    handler?.proceed()
                }
            }
            val task = Runnable { finish(null) }
            timeoutTask = task
            main.postDelayed(task, timeoutMs)
            wv.loadUrl(pageUrl, headers)
        }
    }

    fun cancel() {
        timeoutTask?.let { main.removeCallbacks(it) }
        timeoutTask = null
        val wv = webView ?: return
        webView = null
        runCatching {
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.clearHistory()
            wv.clearCache(true)
            wv.removeAllViews()
            wv.destroy()
        }
    }
}
