package com.clipdown.app

import android.app.Application
import android.util.Log
import androidx.core.content.ContextCompat
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.clipdown.app.clip.ClipboardMonitor
import com.clipdown.app.clip.DetectedLink
import com.clipdown.app.clip.LinkCenter
import com.clipdown.app.clip.SeenLinkGuard
import com.clipdown.app.clip.WebViewHtmlFetcher
import com.clipdown.app.data.CookieStore
import com.clipdown.app.data.SettingsRepository
import com.clipdown.app.floatwindow.FloatingWindowService
import com.clipdown.app.update.UpdateCenter
import com.clipdown.downloader.DownloadController
import com.clipdown.downloader.DownloadService
import com.clipdown.downloader.model.DownloadConfig
import com.clipdown.parser.config.ParserConfig
import com.clipdown.parser.core.ParserEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

class ClipDownApp : Application(), ImageLoaderFactory {

    /** 应用级协程作用域：与进程同生命周期，承载解析与守护任务 */
    val appScope = MainScope()

    lateinit var settings: SettingsRepository
        private set

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .components {
                add(VideoFrameDecoder.Factory())
            }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.25)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(100L * 1024 * 1024)
                    .build()
            }
            .crossfade(true)
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        settings = SettingsRepository(this)

        // 单次快照同时供给解析内核与下载引擎，避免启动阶段十余次串行 DataStore 阻塞
        val snapshot = runBlocking { settings.snapshot() }
        val initialParserConfig = ParserConfig(
            remoteEndpoint = snapshot.remoteEndpoint,
            remoteEnabled = snapshot.remoteEnabled,
            remoteToken = snapshot.remoteToken,
            enabledPlatforms = snapshot.enabledPlatforms
        )

        // 解析内核：登录态由 CookieStore 提供，内核本身不持有 Android 依赖
        ParserEngine.bootstrap(
            androidContext = this,
            config = initialParserConfig,
            cookieProvider = { platform -> CookieStore.get(this, platform) },
            logger = { tag, msg -> Log.d(tag, msg) },
            webFetcher = { url -> WebViewHtmlFetcher.fetch(this, url) },
            // 主页"加载更多"：平台分页接口需要签名，改为让页面自己的 JS 在 WebView 里滚动加载
            webFetcherScroll = { url, times, desktop ->
                WebViewHtmlFetcher.fetch(this, url, timeoutMs = 90_000L, scrollTimes = times, desktop = desktop)
            }
        )

        // 下载引擎：并发度与网络策略在设置变更后通过 updateConfig 热更新
        DownloadController.install(
            context = this,
            config = DownloadConfig(
                maxConcurrent = snapshot.maxConcurrent,
                wifiOnly = snapshot.wifiOnly,
                saveToAlbum = snapshot.saveToAlbum,
                saveSubDir = snapshot.saveSubDir
            )
        )

        ClipboardMonitor.install(this)

        // 应用内更新：安装到公开分发仓库（GitHub Release 固定链接，见 gradle.properties）
        UpdateCenter.install(this)

        // 主页标签：异步恢复上次打开的博主主页，不阻塞主线程冷启动
        com.clipdown.app.ui.profile.ProfileCenter.install(this)

        // 跨端同步：局域网配对与多端数据中枢初始化
        com.clipdown.app.sync.SyncManager.init(this)

        // 设置热更新：任一存储相关项变化都重建配置，避免"改了设置不生效"。
        appScope.launch {
            combine(
                settings.maxConcurrent,
                settings.wifiOnly,
                settings.saveToAlbum,
                settings.saveSubDir
            ) { max, wifi, album, subDir ->
                DownloadConfig(
                    maxConcurrent = max,
                    wifiOnly = wifi,
                    saveToAlbum = album,
                    saveSubDir = subDir
                )
            }.distinctUntilChanged().collect { cfg ->
                DownloadController.updateConfig(cfg)
            }
        }

        // 解析内核配置热更新：完整覆盖远端开关/地址/令牌与启用平台列表
        appScope.launch {
            settings.parserConfigFlow
                .distinctUntilChanged()
                .collect { cfg -> ParserEngine.updateConfig(cfg) }
        }

        // 消费 PC_SYNC 无界队列：批量推送 >9 条绝不溢出丢弃；悬浮窗开启时转交气泡展示，
        // 悬浮窗关闭时直接解析并入队下载，确保 PC 推送链路全天候可靠。
        appScope.launch {
            for (link in LinkCenter.pcSyncQueue) {
                if (!FloatingWindowService.dispatchPcSync(link)) {
                    handlePcSyncInBackground(link)
                }
            }
        }

        // 一次性清理升级前遗留的「相册 + 私有目录」双份文件，回收空间。
        appScope.launch(Dispatchers.IO) {
            val freed = runCatching { DownloadController.engine().cleanupLegacyDualCopies() }
                .getOrDefault(0L)
            if (freed > 0) {
                Log.i("ClipDownApp", "已回收历史双份文件 ${freed / 1024 / 1024} MB")
            }
        }
    }

    private suspend fun handlePcSyncInBackground(link: DetectedLink) {
        withContext(Dispatchers.IO) {
            runCatching {
                val parsed = ParserEngine.parseSafe(link.url).getOrNull() ?: return@runCatching
                if (parsed.isEmpty) return@runCatching
                LinkCenter.publishResult(parsed)
                SeenLinkGuard.markSeen(
                    link.url,
                    parsed.sourceUrl,
                    SeenLinkGuard.SettingsWriter { settings.markLinkSeen(it) }
                )
                val items = if (parsed.isAlbumMultiSelect) {
                    parsed.media
                } else {
                    listOfNotNull(parsed.media.firstOrNull())
                }
                if (items.isEmpty()) return@runCatching
                DownloadController.enqueueAll(
                    items,
                    parsed.platform,
                    parsed.title,
                    parsed.sourceUrl,
                    parsed.coverUrl
                )
                withContext(Dispatchers.Main.immediate) {
                    runCatching {
                        ContextCompat.startForegroundService(
                            this@ClipDownApp,
                            DownloadService.intent(this@ClipDownApp, DownloadService.ACTION_RESUME)
                        )
                    }
                }
            }.onFailure {
                Log.w("ClipDownApp", "PC_SYNC 后台处理失败: ${link.url}", it)
            }
        }
    }

    companion object {
        @Volatile
        private var instance: ClipDownApp? = null

        fun get(): ClipDownApp = instance ?: error("ClipDownApp 尚未初始化")
    }
}
