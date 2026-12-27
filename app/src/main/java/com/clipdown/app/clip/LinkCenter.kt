package com.clipdown.app.clip

import com.clipdown.parser.core.ParserEngine
import com.clipdown.parser.model.ParseResult
import com.clipdown.parser.model.Platform
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** 链接来源通道，影响 UI 上的来源标注与统计 */
enum class LinkSource(val label: String) {
    FOREGROUND_CLIP("前台剪贴板"),
    GATE_CLIP("借道读取"),
    ACCESSIBILITY("无障碍监听"),
    SHARE("系统分享"),
    MANUAL("手动粘贴"),
    PC_SYNC("PC插件同步")
}

/**
 * 链接来源的消费策略。
 *
 * 应用前台内的读取/粘贴由首页自己解析，绝不能再广播给后台悬浮窗，
 * 否则同一链接会被解析两次、提前自动下载，并在首页显示「已解析过」。
 */
object ClipboardIntent {
    fun shouldAutoSubmit(source: LinkSource): Boolean = when (source) {
        // FOREGROUND_CLIP / MANUAL 由当前页面直接解析；SHARE 会打开首页并自动聚焦解析，
        // 同样不能交给后台悬浮窗，否则同一条链接会被抢先自动下载一次。
        LinkSource.FOREGROUND_CLIP, LinkSource.MANUAL, LinkSource.SHARE -> false
        LinkSource.GATE_CLIP, LinkSource.ACCESSIBILITY,
        LinkSource.PC_SYNC -> true
    }
}

/** 一条被识别出的候选链接 */
data class DetectedLink(
    val url: String,
    val platform: Platform,
    val source: LinkSource,
    val rawText: String = "",
    val detectedAtMillis: Long = System.currentTimeMillis()
)

/**
 * 链接中枢：所有通道（剪贴板 / 无障碍 / 分享 / 手动 / PC 同步）统一汇聚到这里，
 * 再由悬浮窗、主页与 ClipDownApp 消费。
 *
 * - 线程安全：`submitUrl` 加锁防止无障碍后台线程与借道主线程并发穿透去重窗口；
 * - PC_SYNC 无界队列：批量推送 >9 条绝不溢出丢弃，即使悬浮窗未开启也能可靠消费。
 */
object LinkCenter {

    private val _detected = MutableSharedFlow<DetectedLink>(replay = 1, extraBufferCapacity = 8)
    val detected: SharedFlow<DetectedLink> = _detected.asSharedFlow()

    /** PC 跨端推送专用无界通道：由 ClipDownApp.appScope 持续消费，永不丢包 */
    private val _pcSyncQueue = Channel<DetectedLink>(Channel.UNLIMITED)
    val pcSyncQueue: ReceiveChannel<DetectedLink> get() = _pcSyncQueue

    private val _last = MutableStateFlow<DetectedLink?>(null)
    val last: StateFlow<DetectedLink?> = _last.asStateFlow()

    /** 最近一次解析结果，悬浮窗与主页共用，避免重复解析 */
    private val _lastResult = MutableStateFlow<ParseResult?>(null)
    val lastResult: StateFlow<ParseResult?> = _lastResult.asStateFlow()

    /**
     * 提交一段文本。
     *
     * @return 命中的候选链接；文本中没有受支持链接时返回 null
     */
    fun submit(text: String?, source: LinkSource, force: Boolean = false): DetectedLink? {
        val pair = ParserEngine.quickDetect(text) ?: return null
        return submitUrl(pair.first, pair.second, source, text ?: "", force)
    }

    fun submitUrl(
        url: String,
        platform: Platform,
        source: LinkSource,
        rawText: String = "",
        force: Boolean = false
    ): DetectedLink? = synchronized(this) {
        val previous = _last.value
        val now = System.currentTimeMillis()
        if (previous != null && previous.url == url) {
            val elapsed = now - previous.detectedAtMillis
            if (!force && elapsed < DedupeWindows.LINK_REEMIT_MS) return@synchronized null
            // 即使 force=true（例如无障碍与借道 Activity 瞬间并发），也硬拦 1s 硬窗口，杜绝双触发
            if (force && elapsed < DedupeWindows.LINK_FORCE_REEMIT_MS) return@synchronized null
        }
        val link = DetectedLink(url, platform, source, rawText, detectedAtMillis = now)
        _last.value = link
        if (source == LinkSource.PC_SYNC) {
            _pcSyncQueue.trySend(link)
        } else {
            _detected.tryEmit(link)
        }
        link
    }

    /** 解析结果回填 */
    fun publishResult(result: ParseResult) {
        _lastResult.value = result
    }

    fun clear() {
        synchronized(this) {
            _last.value = null
            _lastResult.value = null
        }
    }
}
