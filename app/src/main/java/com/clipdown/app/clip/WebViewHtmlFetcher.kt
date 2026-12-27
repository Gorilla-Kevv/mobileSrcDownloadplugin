package com.clipdown.app.clip

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.clipdown.app.BuildConfig
import com.clipdown.app.data.CookieStore
import com.clipdown.parser.model.Platform
import org.json.JSONTokener
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * WebView 渲染抓取：真浏览器栈执行页面（过阿里云 WAF 指纹挑战 / Instagram JS 壳渲染），
 * 页面加载完成后回传 document.outerHTML。阻塞调用，必须在子线程使用。
 *
 * Cookie 注入：严格校验 HTTPS 与精确域名/子域名后，才将 CookieStore 写入 WebView。
 */
object WebViewHtmlFetcher {

    private const val TAG = "WebViewFetch"
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 6) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/113.0.0.0 Mobile Safari/537.36"

    /** 按站点选择 UA：小红书与 Instagram 走移动端，其余保持桌面端 */
    private fun uaFor(url: String): String =
        if (isHost(url, "xiaohongshu.com") || isHost(url, "xhslink.com") || isHost(url, "instagram.com")) {
            MOBILE_UA
        } else {
            DESKTOP_UA
        }

    /** 平台 → Cookie 作用域名 */
    private val cookieDomains = mapOf(
        "instagram.com" to Platform.INSTAGRAM,
        "xiaohongshu.com" to Platform.XIAOHONGSHU
    )

    private fun isHost(url: String, domain: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull() ?: return false
        return host == domain || host.endsWith(".$domain")
    }

    internal fun isHttpsHost(url: String, domain: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase() ?: return false
        return host == domain || host.endsWith(".$domain")
    }

    /**
     * @param scrollTimes 页面渲染稳定后再滚到底部的次数（>0 时用于触发"无限滚动"加载更多）
     * @param desktop 强制桌面 UA：小红书**主页**的 SSR/无限滚动 DOM 只在桌面端下发
     */
    fun fetch(
        context: Context,
        url: String,
        timeoutMs: Long = 40_000L,
        scrollTimes: Int = 0,
        desktop: Boolean = false
    ): String? {
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        android.util.Log.d(TAG, "fetch 开始：$url scrollTimes=$scrollTimes desktop=$desktop")
        val budget = timeoutMs + if (scrollTimes > 0) scrollTimes * 8_000L + 20_000L else 0L
        val latch = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val mainHandler = Handler(Looper.getMainLooper())
        val htmlRef = AtomicReference<String?>(null)
        var polled = false
        var finalUrl: String? = null
        val appContext = context.applicationContext
        var wv: WebView? = null
        var cookieHeader: String? = null

        mainHandler.post {
            if (cancelled.get()) return@post
            try {
                cookieHeader = injectCookies(appContext, url)
                @SuppressLint("SetJavaScriptEnabled")
                val view = WebView(appContext)
                wv = view
                val dm = appContext.resources.displayMetrics
                view.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(dm.widthPixels, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(dm.heightPixels, android.view.View.MeasureSpec.EXACTLY)
                )
                view.layout(0, 0, dm.widthPixels, dm.heightPixels)
                android.util.Log.d(TAG, "视口注入：${dm.widthPixels}x${dm.heightPixels} measured=${view.measuredWidth}x${view.measuredHeight}")
                view.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    blockNetworkImage = true
                    userAgentString = if (desktop) DESKTOP_UA else uaFor(url)
                }
                if (isHttpsHost(url, "instagram.com") && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    runCatching {
                        WebViewCompat.addDocumentStartJavaScript(
                            view,
                            igDocumentStartHook,
                            setOf("https://*.instagram.com", "https://instagram.com")
                        )
                    }.onFailure {
                        android.util.Log.w(TAG, "addDocumentStartJavaScript 失败：${it.message}")
                    }
                }
                view.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(v: WebView, u: String, favicon: android.graphics.Bitmap?) {
                        if (cancelled.get()) return
                        if (isHost(u, "xiaohongshu.com")) installPageHook(v)
                        if (isHost(u, "instagram.com")) installIgHook(v)
                    }

                    override fun onPageFinished(v: WebView, u: String) {
                        if (cancelled.get() || polled) return
                        android.util.Log.d(TAG, "onPageFinished：$u")
                        startPolling(v, mainHandler, cancelled) { page ->
                            if (cancelled.get() || polled) return@startPolling
                            polled = true
                            htmlRef.set(page)
                            finalUrl = v.url
                            if (scrollTimes > 0) {
                                scrollToLoadMore(v, scrollTimes, mainHandler, cancelled) { more ->
                                    if (!cancelled.get()) {
                                        htmlRef.set(more)
                                        latch.countDown()
                                    }
                                }
                            } else {
                                latch.countDown()
                            }
                        }
                    }

                    override fun onReceivedError(
                        v: WebView,
                        req: android.webkit.WebResourceRequest,
                        err: android.webkit.WebResourceError
                    ) {
                        android.util.Log.d(TAG, "onReceivedError：${req.url} ${err.description}")
                    }
                }
                val extra = buildMap {
                    if (!cookieHeader.isNullOrBlank()) put("Cookie", cookieHeader!!)
                    put("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                    if (isHttpsHost(url, "xiaohongshu.com")) put("Referer", "https://www.xiaohongshu.com/")
                    if (isHttpsHost(url, "instagram.com")) put("Referer", "https://www.instagram.com/")
                }
                view.loadUrl(url, extra)
                mainHandler.postDelayed({
                    if (!cancelled.get() && latch.count != 0L) {
                        android.util.Log.d(TAG, "fetch 超时")
                        latch.countDown()
                    }
                }, budget)
            } catch (t: Throwable) {
                android.util.Log.d(TAG, "fetch 主线程异常：${t.message}")
                latch.countDown()
            }
        }
        latch.await(budget + 3000, TimeUnit.MILLISECONDS)
        cancelled.set(true)
        mainHandler.post {
            mainHandler.removeCallbacksAndMessages(null)
            wv?.let { v ->
                runCatching {
                    v.stopLoading()
                    v.destroy()
                }
            }
            wv = null
        }
        val html = htmlRef.get()
        android.util.Log.d(TAG, "fetch 结束：html=${html?.length ?: "null"} finalUrl=$finalUrl")
        if (BuildConfig.DEBUG) {
            html?.let { page ->
                runCatching {
                    val dir = appContext.getExternalFilesDir(null) ?: return@let
                    java.io.File(dir, "debug_last_page.html").writeText(page)
                }
            }
        }
        return html
    }

    private fun startPolling(
        v: WebView,
        h: Handler,
        cancelled: AtomicBoolean,
        onResult: (String) -> Unit
    ) {
        val task = object : Runnable {
            var attempt = 0
            var lastLen = -1
            var stable = 0
            override fun run() {
                if (cancelled.get()) return
                attempt++
                val curUrl = v.url ?: ""
                val isIg = isHost(curUrl, "instagram.com")
                val isXhs = isHost(curUrl, "xiaohongshu.com")
                if (isIg) installIgHook(v)
                val isReel = curUrl.contains("/reel/", ignoreCase = true) || curUrl.contains("/reels/", ignoreCase = true)
                val js = if (isIg) {
                    "document.documentElement.outerHTML + '<<<IG_PAGES>>>' + JSON.stringify(window.__ig_pages || [])"
                } else {
                    "document.documentElement.outerHTML"
                }
                v.evaluateJavascript(js) { raw ->
                    if (cancelled.get()) return@evaluateJavascript
                    val page = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
                    if (page != null) {
                        val hasMedia = when {
                            isXhs -> page.contains("\"imageList\"") || page.contains("noteDetailMap")
                            isReel -> page.contains("video_versions") || page.contains("video_url") ||
                                page.contains("playable_url") || page.contains("browser_native") ||
                                page.contains("og:video") || page.contains("<video") ||
                                (page.contains("<<<IG_PAGES>>>") && !page.endsWith("<<<IG_PAGES>>>[]"))
                            else -> page.contains("video_versions") || page.contains("video_url") ||
                                page.contains("image_versions2") || page.contains("xig_polaris_media") ||
                                page.contains("playable_url") || page.contains("og:video") || page.contains("<video")
                        }
                        val title = Regex("""<title[^>]*>([^<]{0,80})""").find(page)?.groupValues?.getOrNull(1)
                        stable = if (page.length == lastLen) stable + 1 else 0
                        lastLen = page.length
                        android.util.Log.d(
                            TAG,
                            "轮询 $attempt：len=${page.length} media=$hasMedia stable=$stable title=$title"
                        )
                        when {
                            hasMedia -> {
                                onResult(page)
                                return@evaluateJavascript
                            }
                            stable >= 2 && attempt >= 3 -> {
                                android.util.Log.d(TAG, "页面已稳定，提前返回渲染结果")
                                onResult(page)
                                return@evaluateJavascript
                            }
                        }
                    }
                    if (!cancelled.get()) {
                        if (attempt <= 14) h.postDelayed(this, 2500)
                        else page?.let { onResult(it) }
                    }
                }
            }
        }
        h.postDelayed(task, 2000)
    }

    /** 注入 Instagram 网络请求钩子：把 GraphQL 与 API 响应暂存到 `window.__ig_pages`（幂等） */
    private const val igDocumentStartHook = """
(function(){
if(window.__ig_pages)return;
window.__ig_pages=[];
var push=function(url,text){
try{
if(!text||typeof text!=='string'||text.length<30)return;
var u=String(url||'');
if(u.indexOf('graphql')>-1||u.indexOf('/api/v1/')>-1||u.indexOf('/media/')>-1||text.indexOf('video_versions')>-1||text.indexOf('image_versions2')>-1||text.indexOf('browser_native')>-1)window.__ig_pages.push(text);
}catch(e){}
};
var open=XMLHttpRequest.prototype.open;
XMLHttpRequest.prototype.open=function(method,url){
var xhr=this;
xhr.addEventListener('load',function(){try{if(xhr.status===200&&xhr.responseType!=='blob'&&xhr.responseType!=='arraybuffer')push(url,xhr.responseText);}catch(e){}});
return open.apply(this,arguments);
};
if(window.fetch){var original=window.fetch;window.fetch=function(){var args=arguments;var request=args[0];var url=typeof request==='string'?request:(request&&request.url?request.url:'');return original.apply(this,args).then(function(response){try{if(response.ok)response.clone().text().then(function(text){push(url,text);}).catch(function(){});}catch(e){}return response;});};}
})();
"""

    private fun installIgHook(v: WebView) {
        v.evaluateJavascript(
            "(function(){" +
                "if(window.__ig_pages){return;}" +
                "window.__ig_pages=[];" +
                "var checkAndPush=function(url,text){" +
                "try{" +
                "if(!text||typeof text!=='string'||text.length<30)return;" +
                "var u=String(url);" +
                "if(u.indexOf('graphql')>-1||u.indexOf('/api/v1/')>-1||u.indexOf('/media/')>-1||text.indexOf('video_versions')>-1||text.indexOf('browser_native')>-1||text.indexOf('.mp4')>-1){" +
                "window.__ig_pages.push(text);" +
                "}" +
                "}catch(e){}" +
                "};" +
                "var origOpen=XMLHttpRequest.prototype.open;" +
                "XMLHttpRequest.prototype.open=function(method,url){" +
                "try{" +
                "var xhr=this;" +
                "xhr.addEventListener('load',function(){" +
                "try{" +
                "if(xhr.status===200){" +
                "checkAndPush(url,xhr.responseText);" +
                "}" +
                "}catch(e){}" +
                "});" +
                "}catch(err){}" +
                "return origOpen.apply(this,arguments);" +
                "};" +
                "if(window.fetch){" +
                "var origFetch=window.fetch;" +
                "window.fetch=function(){" +
                "var args=arguments;" +
                "var fetchUrl=(args[0]&&typeof args[0]==='string')?args[0]:(args[0]&&args[0].url?args[0].url:'');" +
                "return origFetch.apply(this,args).then(function(res){" +
                "try{" +
                "var clone=res.clone();" +
                "clone.text().then(function(t){" +
                "checkAndPush(fetchUrl,t);" +
                "}).catch(function(){});" +
                "}catch(e){}" +
                "return res;" +
                "});" +
                "};" +
                "}" +
                "})()"
        ) {}
    }

    /** 注入 XHR 钩子：把 `user_posted` 分页响应原文暂存到 `window.__pages`（幂等） */
    private fun installPageHook(v: WebView) {
        // 注意：这段 JS 每行拼接必须保持括号自平衡，改完请跑 `node scripts/check-inject-js.js` 校验语法
        v.evaluateJavascript(
            "(function(){" +
                "if(window.__pages){return;}" +
                "window.__pages=[];" +
                "var origOpen=XMLHttpRequest.prototype.open;" +
                "XMLHttpRequest.prototype.open=function(method,url){" +
                "try{" +
                "if(String(url).indexOf('user_posted')>-1){" +
                "var xhr=this;" +
                "xhr.addEventListener('load',function(){" +
                "if(xhr.status===200 && String(xhr.responseText).length>40){" +
                "window.__pages.push(xhr.responseText);" +
                "}" +
                "});" +
                "}" +
                "}catch(err){}" +
                "return origOpen.apply(this,arguments);" +
                "};" +
                "})()"
        ) {}
    }

    private fun scrollToLoadMore(
        v: WebView,
        times: Int,
        h: Handler,
        cancelled: AtomicBoolean,
        onDone: (String) -> Unit
    ) {
        var i = 0
        val SEP = "<<<XHS_PAGES>>>"

        fun eval(js: String, cb: (String?) -> Unit) {
            if (cancelled.get()) return
            v.evaluateJavascript(js) { raw ->
                if (cancelled.get()) return@evaluateJavascript
                cb(runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull())
            }
        }

        fun grab() {
            eval(
                "document.documentElement.outerHTML + '$SEP' + JSON.stringify(JSON.stringify(window.__pages||[]))"
            ) { page ->
                android.util.Log.d(TAG, "滚动加载完成：len=${page?.length}")
                onDone(page ?: "")
            }
        }

        fun scrollRound(done: () -> Unit) {
            if (cancelled.get()) return
            installPageHook(v)

            fun rung(frac: String, label: String, next: () -> Unit) {
                if (cancelled.get()) return
                eval(
                    "(function(){try{" +
                        "var de=document.documentElement;" +
                        "var y=Math.round(de.scrollHeight*($frac));" +
                        "window.scrollTo(0,y);de.scrollTop=y;" +
                        "return '$label y='+Math.round(window.scrollY)+' docH='+de.scrollHeight+" +
                        "' items='+document.querySelectorAll('.note-item').length+" +
                        "' pages='+(window.__pages||[]).length+' ih='+window.innerHeight;" +
                        "}catch(e){return 'ERR:'+e.message;}})()"
                ) { info ->
                    android.util.Log.d(TAG, "滚动 $i/$times [$info]")
                    if (!cancelled.get()) h.postDelayed(next, 1200)
                }
            }
            rung("0", "顶") {
                rung("0.34", "1/3") {
                    rung("0.67", "2/3") {
                        rung("1", "底") { done() }
                    }
                }
            }
        }

        fun step() {
            if (cancelled.get()) return
            if (i++ >= times) {
                var attempt = 0
                var lastPages = -1
                var stable = 0
                val poll = object : Runnable {
                    override fun run() {
                        if (cancelled.get()) return
                        attempt++
                        eval("String((window.__pages||[]).length)") { n ->
                            val pages = n?.toIntOrNull() ?: 0
                            stable = if (pages == lastPages) stable + 1 else 0
                            lastPages = pages
                            android.util.Log.d(TAG, "滚动后轮询 $attempt：pages=$pages stable=$stable")
                            if ((stable >= 2 && attempt >= 4) || attempt >= 14) grab()
                            else if (!cancelled.get()) h.postDelayed(this, 2500)
                        }
                    }
                }
                h.postDelayed(poll, 2500)
                return
            }
            scrollRound { if (!cancelled.get()) h.postDelayed({ step() }, 2500) }
        }
        step()
    }

    /** 仅在严格匹配 HTTPS 目标主机或其子域名时才注入 Cookie，杜绝子串伪造域名泄漏登录态 */
    private fun injectCookies(context: Context, url: String): String? {
        val cm = CookieManager.getInstance()
        var header: String? = null
        cookieDomains.forEach { (domain, platform) ->
            if (!isHttpsHost(url, domain)) return@forEach
            val cookie = CookieStore.get(context, platform) ?: return@forEach
            header = cookie
            cookie.split(';').map { it.trim() }.filter { it.contains('=') }.forEach { pair ->
                cm.setCookie("https://$domain/", "$pair; Path=/; Domain=$domain; Secure")
            }
        }
        cm.flush()
        android.util.Log.d(TAG, "Cookie 注入：${header?.length ?: 0} 字符")
        return header
    }
}
