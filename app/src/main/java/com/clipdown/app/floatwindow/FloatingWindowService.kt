package com.clipdown.app.floatwindow

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModelStoreOwner
import androidx.savedstate.SavedStateRegistryOwner
import com.clipdown.app.ClipDownApp
import com.clipdown.app.clip.ClipGateActivity
import com.clipdown.app.clip.ClipboardIntent
import com.clipdown.app.clip.DedupeWindows
import com.clipdown.app.clip.DetectedLink
import com.clipdown.app.clip.LinkCenter
import com.clipdown.app.clip.SeenLinkGuard
import com.clipdown.app.data.SettingsRepository
import com.clipdown.app.ui.theme.ClipDownTheme
import com.clipdown.app.ui.profile.ProfileCenter
import com.clipdown.downloader.DownloadController
import com.clipdown.downloader.DownloadService
import com.clipdown.downloader.model.DownloadStatus
import com.clipdown.parser.core.LinkKind
import com.clipdown.parser.core.ParserEngine
import com.clipdown.parser.model.MediaItem
import com.clipdown.parser.model.MediaKind
import com.clipdown.parser.model.ParseException
import com.clipdown.parser.model.ParseResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * 悬浮窗服务：应用的主交互形态。
 *
 * 组成：
 * - 悬浮球：常驻屏幕边缘，可拖动；单击 = 读取剪贴板并直接走自动流水线
 *   （解析→单资源自动下载，图集/失败弹卡），双击 = 跳主界面，
 *   **长按 = 呼出多功能面板**（多路并发下载进度 + 关闭气泡/清空已完成，阶段 46）；
 * - 毛玻璃弹窗：图集选择卡 / 失败原因卡，若干秒后自动收起。
 *
 * 视觉实现：Android 12+ 使用系统级 `FLAG_BLUR_BEHIND` + `setBackgroundBlurRadius` 得到真实背景模糊；
 * 低版本退化为半透明遮罩（见 [ClipPopupContent]）。
 */
class FloatingWindowService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var wm: WindowManager
    private var bubbleView: View? = null
    private var popupHost: View? = null

    /** 气泡顶部位置的屏幕绝对坐标；addBubble 时初始化，拖拽时更新 */
    private var bubblePos: Pair<Int, Int> = -1 to -1

    /** 气泡窗口参数（竖条开合/延伸方向切换时由 syncBubbleWindow 更新 gravity/y） */
    private var bubbleParams: WindowManager.LayoutParams? = null

    /** 竖条是否在气泡上方（气泡靠屏幕下缘时 true）；驱动触摸分区与布局排列 */
    private val barOnTop = mutableStateOf(false)

    private var bubbleLifecycle: OverlayLifecycleOwner? = null
    private var popupLifecycle: OverlayLifecycleOwner? = null

    private val uiState: MutableState<PopupUiState> = mutableStateOf(PopupUiState.Hidden)
    private val remainSeconds = mutableIntStateOf(0)
    private val bubblePhase = mutableStateOf<BubblePhase>(BubblePhase.Idle)

    /** 被下载中/抑制窗口搁置、尚未处理的链接数（气泡左上角绿徽标） */
    private val pendingCount = mutableIntStateOf(0)

    /** 并发解析中的链接数（气泡左下角黄徽标，阶段 16） */
    private val parsingCount = mutableIntStateOf(0)

    /** 下载进行中的任务数（气泡右下角蓝徽标，阶段 16） */
    private val downloadingCount = mutableIntStateOf(0)

    private var dismissJob: Job? = null
    private var parseJob: Job? = null
    private var downloadJob: Job? = null
    private var recognizeTimeoutJob: Job? = null

    /** 瞬态相位（闪现类）的自动回 Idle 调度 */
    private var phaseRevertJob: Job? = null

    /** 单击延迟执行（等双击窗口过期）；双击到来即取消 */
    private var singleTapJob: Job? = null
    private var lastTapAt = 0L

    /** 长按关闭气泡的定时器：拖拽或提前抬手都取消 */
    private var longPressJob: Job? = null

    /** 手动识别模式：迷你面板点"识别链接"后置位，下一个链接无条件弹窗 */
    @Volatile
    private var manualRecognize = false

    /** 自动下载流水线进行中的任务：taskId → 展示行（全部在主线程读写） */
    private val autoTasks = LinkedHashMap<String, DownloadRow>()

    /** 自动路径的后台解析 Job 集（互不取消，弹窗语义让位给手动流程） */
    private val autoParseJobs = mutableSetOf<Job>()

    /** 正在解析/下载流水线中的链接：防窗口扫描在 seen_links 异步落库前重复触发解析 */
    private val pipelineUrls = mutableSetOf<String>()

    /** 下载完成后按 URL 短时抑制自动重弹（地址栏停留页面会持续触发扫描） */
    private val suppressedUrls = HashMap<String, Long>()

    /** 重复下载提示的短时抑制（5s），避免剪贴板扫描循环内高频连弹 */
    private val promptSuppressedUrls = HashMap<String, Long>()

    /** 10秒内针对同一 URL/媒体的自动下载抑制，彻底杜绝短时间内重复下载2次同一个视频 */
    private val recentAutoDownloads = HashMap<String, Long>()

    /** 自动下载失败退避（IG 风控保险丝）：连续失败达阈值后暂停自动下载一段时间 */
    private var consecutiveFailures = 0
    private var autoDownloadSuspendedUntil = 0L

    private var autoPopupEnabled: Boolean = true
    private var autoDownloadEnabled: Boolean = true
    private var wifiOnlyEnabled: Boolean = false

    private val settings by lazy { SettingsRepository(this) }

    /** 服务启动时刻：LinkCenter 的 SharedFlow 带 replay=1，重启会重播上一条旧链接，据此过滤 */
    private val startedAtMs = System.currentTimeMillis()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        startForegroundCompat()
        addBubble()
        observeLinks()
        scope.launch {
            settings.autoPopup.collect { autoPopupEnabled = it }
        }
        scope.launch {
            settings.autoDownload.collect { autoDownloadEnabled = it }
        }
        scope.launch {
            settings.wifiOnly.collect { wifiOnlyEnabled = it }
        }
        // 恢复 DataStore 中持久化的悬浮球坐标（服务首次启动时内存 lastPosition 为 -1）
        scope.launch {
            if (lastPosition.first == -1 && lastPosition.second == -1) {
                val saved = runCatching { settings.bubblePosition() }.getOrDefault(-1 to -1)
                if (saved.first != -1 && saved.second != -1) {
                    val layout = BubbleLayout(resources)
                    val clampedX = layout.clampX(saved.first)
                    val clampedY = saved.second.coerceIn(0, (layout.screenHeightPx - layout.shellSizePx).coerceAtLeast(0))
                    lastPosition = clampedX to clampedY
                    bubblePos = lastPosition
                    bubbleParams?.x = clampedX
                    syncBubbleWindow(uiState.value)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HIDE_POPUP -> hidePopup()
            ACTION_SHOW_LAST -> LinkCenter.last.value?.let { showAndParse(it) }
            // 调试通道：adb 直接驱动气泡状态机（视觉验收用，不影响正常流程）
            ACTION_DEBUG_PHASE -> intent.getStringExtra(EXTRA_PHASE)?.let { name ->
                when (name) {
                    "parsing" -> setPhase(BubblePhase.Parsing)
                    "parse_ok" -> setPhase(BubblePhase.ParseOk, revertMs = 1_200)
                    "parse_fail" -> setPhase(BubblePhase.ParseFail, revertMs = 4_000)
                    "downloading" -> setPhase(
                        BubblePhase.Downloading(
                            if (intent.hasExtra(EXTRA_PERCENT)) intent.getIntExtra(EXTRA_PERCENT, 0) else null
                        )
                    )
                    "download_ok" -> setPhase(BubblePhase.DownloadOk, revertMs = 2_000)
                    "download_fail" -> setPhase(BubblePhase.DownloadFail, revertMs = 6_000)
                    "idle" -> setPhase(BubblePhase.Idle)
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        dismissJob?.cancel()
        parseJob?.cancel()
        downloadJob?.cancel()
        recognizeTimeoutJob?.cancel()
        phaseRevertJob?.cancel()
        singleTapJob?.cancel()
        longPressJob?.cancel()
        autoParseJobs.forEach { it.cancel() }
        autoParseJobs.clear()
        scope.cancel()
        removePopup()
        removeBubble()
        super.onDestroy()
    }

    // ---------- 悬浮球 ----------

    @SuppressLint("ClickableViewAccessibility")
    private fun addBubble() {
        val lifecycleOwner = OverlayLifecycleOwner()
        bubbleLifecycle = lifecycleOwner

        val composeView = ComposeView(this).apply {
            setContent {
                ClipDownTheme(darkTheme = true) {
                    BubbleWindowContent(
                        phase = bubblePhase.value,
                        pendingCount = pendingCount.intValue,
                        parsingCount = parsingCount.intValue,
                        barState = uiState.value.takeIf {
                            it is PopupUiState.Mini ||
                                (it is PopupUiState.Ready && it.multiSelect) ||
                                it is PopupUiState.Panel
                        },
                        barOnTop = barOnTop.value,
                        onRecognize = { startManualRecognize() },
                        onConfirmParse = { link ->
                            // 用户确认再次下载：隐藏弹层并强制启动下载流水线
                            markPromptSuppressed(link.url)
                            uiState.value = PopupUiState.Hidden
                            autoRecognize(link, force = true)
                        },
                        onCollapse = { hidePopup() },
                        onCloseBubble = { closeBubble() },
                        onClearFinished = { clearFinishedTasks() },
                        onOpenTask = { taskId -> openTaskFile(taskId) },
                        onSelect = { index ->
                            val s = uiState.value
                            if (s is PopupUiState.Ready) {
                                uiState.value = s.copy(
                                    selectedIndices = if (index in s.selectedIndices) {
                                        s.selectedIndices - index
                                    } else {
                                        s.selectedIndices + index
                                    }
                                )
                                startDismissTimer()
                            }
                        },
                        onDownload = { downloadCurrent() },
                        onToggle = { onBubbleClick() },
                        onBarStateChanged = { syncBubbleWindow(it ?: PopupUiState.Hidden) }
                    )
                }
            }
        }
        bindOwners(composeView, lifecycleOwner)
        lifecycleOwner.attach()

        val layout = BubbleLayout(resources)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val (x, y) = lastPosition
            this.x = if (x != -1) x else layout.defaultX
            this.y = if (y != -1) y else layout.screenHeightPx / 3
        }
        bubbleParams = params
        bubblePos = params.x to params.y

        var startX = 0
        var startTopY = 0
        var startTouchX = 0f
        var startTouchY = 0f
        var moved = false
        var gestureInBubble = false
        /** 长按已触发：本次手势只用于进入App，抬手/拖拽都不再走点击语义 */
        var longPressed = false
        val bubblePartH = layout.shellSizePx

        @Suppress("DEPRECATION")
        composeView.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                // 触摸分区：气泡圆区域（64dp）处理拖拽/点击；竖条延伸区透传给 Compose 控件
                gestureInBubble = if (barOnTop.value) event.y >= v.height - bubblePartH else event.y <= bubblePartH
                if (!gestureInBubble) return@setOnTouchListener false
                startX = params.x
                startTopY = bubblePos.second
                startTouchX = event.rawX
                startTouchY = event.rawY
                moved = false
                longPressed = false
                // 阶段 79 交互改进：长按进入 app
                longPressJob?.cancel()
                longPressJob = scope.launch {
                    delay(LONG_PRESS_MS)
                    if (moved) return@launch
                    longPressed = true
                    runCatching {
                        startActivity(
                            Intent(this@FloatingWindowService, com.clipdown.app.ui.MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        )
                    }
                }
                return@setOnTouchListener true
            }
            if (!gestureInBubble) return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - startTouchX).toInt()
                    val dy = (event.rawY - startTouchY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) {
                        if (!moved) longPressJob?.cancel()
                        moved = true
                    }
                    bubblePos = startX + dx to startTopY + dy
                    params.x = bubblePos.first
                    syncBubbleWindow(uiState.value)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    longPressJob?.cancel()
                    if (longPressed) {
                        // 已由长按消费：不再触发单击/双击
                        longPressed = false
                        lastTapAt = 0L
                        singleTapJob?.cancel()
                        return@setOnTouchListener true
                    }
                    if (moved) {
                        val finalX = layout.snapX(bubblePos.first)
                        bubblePos = finalX to bubblePos.second
                        params.x = finalX
                        runCatching { wm.updateViewLayout(composeView, params) }
                        scope.launch { settings.saveBubblePosition(bubblePos.first, bubblePos.second) }
                        lastPosition = bubblePos
                        return@setOnTouchListener true
                    }
                    // 单击/双击区分：单击延迟到双击窗口过期后执行，双击到来即取消。
                    // 手势必须在 View 监听器里做——Compose 内容一旦加 pointerInput 就会
                    // 认领事件，View 级拖拽监听器收不到 DOWN，拖拽直接失效
                    val now = System.currentTimeMillis()
                    if (now - lastTapAt <= DOUBLE_TAP_MS) {
                        lastTapAt = 0L
                        singleTapJob?.cancel()
                        onBubbleDoubleClick()
                    } else {
                        lastTapAt = now
                        singleTapJob?.cancel()
                        singleTapJob = scope.launch {
                            delay(DOUBLE_TAP_MS)
                            onBubbleClick()
                        }
                    }
                }
            }
            true
        }

        val added = runCatching { wm.addView(composeView, params) }.isSuccess
        if (added) {
            bubbleView = composeView
        } else {
            lifecycleOwner.detach()
            bubbleLifecycle = null
            bubbleParams = null
        }
    }

    /**
     * 修复 12：竖条与气泡同窗口一体化，这里只负责窗口锚点与延伸方向：
     * 气泡靠上边缘 → 竖条向下延伸（TOP 锚，向下生长）；靠下边缘 → 竖条向上延伸
     * （BOTTOM 锚，向上生长）；收起态恢复 TOP 锚原位。拖拽时实时重算（可跨中线翻转）。
     * 阶段 48：胶囊与气泡重叠 32dp（无 gap），窗口总高 = 气泡 + 竖条 - 重叠。
     */
    private fun syncBubbleWindow(state: PopupUiState) {
        val view = bubbleView ?: return
        val params = bubbleParams ?: return
        val dm = resources.displayMetrics
        val layout = BubbleLayout(resources)
        val bubbleH = layout.shellSizePx
        val overlap = (BAR_OVERLAP_DP * dm.density).toInt()
        val barFull = (400 * dm.density).toInt()
        val barW = layout.shellSizePx
        params.x = layout.clampX(bubblePos.first)
        val barOpen = state is PopupUiState.Mini ||
            (state is PopupUiState.Ready && state.multiSelect) ||
            state is PopupUiState.Panel
        if (!barOpen) {
            // 收起中：保持当前延伸方向（退出动画还在播，立即翻转会让收缩中的竖条跳到气泡另一侧）
            if (barOnTop.value) {
                params.gravity = Gravity.BOTTOM or Gravity.START
                params.y = dm.heightPixels - (bubblePos.second + bubbleH)
            } else {
                params.gravity = Gravity.TOP or Gravity.START
                params.y = bubblePos.second
            }
            runCatching { wm.updateViewLayout(view, params) }
            return
        }
        val belowSpace = dm.heightPixels - bubblePos.second
        barOnTop.value = belowSpace < bubbleH + barFull - overlap
        if (barOnTop.value) {
            params.gravity = Gravity.BOTTOM or Gravity.START
            params.y = dm.heightPixels - (bubblePos.second + bubbleH)
        } else {
            params.gravity = Gravity.TOP or Gravity.START
            params.y = bubblePos.second
        }
        runCatching { wm.updateViewLayout(view, params) }
    }

    private fun onBubbleClick() {
        // toggle 语义：已有弹层（竖条/面板/失败卡）时点气泡=收回
        if (uiState.value !is PopupUiState.Hidden) {
            hidePopup()
            return
        }
        // 单击 = 识别剪贴板：借道读取后直接走自动流水线，反馈全在气泡相位
        // （查看多路下载进度已改由长按呼出的多功能面板承载，阶段 46）
        startManualRecognize()
    }

    /**
     * 长按气泡 = 呼出多功能面板（阶段 46）：多路并发下载进度 + 关闭气泡/清空已完成。
     * 面板不自动超时收起；点气泡收起（toggle 语义不变），全部下载完成后短暂延迟自动收起。
     */
    private fun openBubblePanel() {
        android.util.Log.d("FloatingWindowService", "长按气泡：呼出多功能面板 tasks=${autoTasks.size}")
        uiState.value = PopupUiState.Panel(autoTasks.values.toList(), aggregatePercent())
        dismissJob?.cancel()
        remainSeconds.value = 0
    }

    /** 清空已完成/失败/取消的任务行 */
    private fun clearFinishedTasks() {
        autoTasks.entries.removeAll { it.value.status.isTerminal }
        refreshPanel()
    }

    /** 点已完成行：查任务库拿可授权 Uri，打开文件（服务上下文必须带 FLAG_ACTIVITY_NEW_TASK） */
    private fun openTaskFile(taskId: String) {
        scope.launch {
            val task = withContext(Dispatchers.IO) {
                runCatching { DownloadController.repository().get(taskId) }.getOrNull()
            } ?: return@launch
            val contentUri = task.localUri
                ?.takeIf { it.isNotBlank() }
                ?.let { android.net.Uri.parse(it) }
                ?.takeIf { it.scheme == "content" }
                ?: task.localPath?.let { path ->
                    val f = java.io.File(path)
                    if (f.exists()) {
                        runCatching {
                            FileProvider.getUriForFile(this@FloatingWindowService, "${packageName}.fileprovider", f)
                        }.getOrNull()
                    } else null
                } ?: return@launch
            runCatching {
                startActivity(
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(contentUri, task.mimeType)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            }
        }
    }

    /**
     * 关闭气泡（多功能面板内的显式按钮，阶段 46 起不再由长按直接触发）：
     * 在应用级作用域持久化 floatEnabled=false（避免 onDestroy 取消服务 scope 中断写盘），
     * 随后收起弹层并停掉前台服务。
     */
    private fun closeBubble() {
        android.util.Log.d("FloatingWindowService", "关闭悬浮窗")
        hidePopup()
        runCatching {
            ClipDownApp.get().appScope.launch {
                runCatching { settings.setFloatEnabled(false) }
            }
        }
        android.widget.Toast.makeText(this, "已关闭悬浮气泡，可在应用内重新开启", android.widget.Toast.LENGTH_SHORT).show()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
        }
        runCatching { stopSelf() }
    }

    /** 阶段 79 交互改版：双击展开详情面板（若已展开则收起） */
    private fun onBubbleDoubleClick() {
        if (uiState.value is PopupUiState.Panel) {
            hidePopup()
        } else {
            openBubblePanel()
        }
    }

    /** 切换气泡相位；瞬态相位（revertMs 非空）到点自动回退：并发解析→Parsing、仍有下载→聚合进度环、否则 Idle */
    private fun setPhase(phase: BubblePhase, revertMs: Long? = null) {
        phaseRevertJob?.cancel()
        bubblePhase.value = phase
        if (revertMs != null) {
            phaseRevertJob = scope.launch {
                delay(revertMs)
                bubblePhase.value = when {
                    parsingCount.intValue > 0 -> BubblePhase.Parsing
                    autoTasks.values.any { it.status.isActive } -> BubblePhase.Downloading(aggregatePercent())
                    else -> BubblePhase.Idle
                }
            }
        }
    }

    /**
     * 点气泡识别：借道前台读剪贴板并直接走自动流水线（force：绕过识别记忆与抑制窗口）。
     * 识别期间不开弹窗——反馈全在气泡相位（黄圈解析→进度环/红闪）；
     * 剪贴板无链接或 gate 未能读取时弹迷你面板做文字提示。
     */
    private fun startManualRecognize() {
        manualRecognize = true
        ClipGateActivity.onResult = { found ->
            if (!found) {
                manualRecognize = false
                uiState.value = PopupUiState.Mini(hint = "未识别到链接")
            }
            // found 时由 LinkCenter.detected 接管，进入自动流水线
        }
        val started = runCatching {
            startActivity(Intent(this, ClipGateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
        if (!started) {
            manualRecognize = false
            ClipGateActivity.onResult = null
            uiState.value = PopupUiState.Mini(hint = "未能读取剪贴板")
            return
        }
        // 兜底：gate 未能获取焦点等异常场景下给出提示
        recognizeTimeoutJob?.cancel()
        recognizeTimeoutJob = scope.launch {
            delay(4_000)
            if (manualRecognize && uiState.value is PopupUiState.Hidden) {
                manualRecognize = false
                uiState.value = PopupUiState.Mini(hint = "未能读取剪贴板")
            }
        }
    }

    private fun removeBubble() {
        bubbleView?.let { runCatching { wm.removeView(it) } }
        bubbleLifecycle?.detach()
        bubbleView = null
    }

    // ---------- 弹窗 ----------

    private fun observeLinks() {
        LinkCenter.detected
            .onEach { link ->
                if (link.detectedAtMillis < startedAtMs) return@onEach
                handleIncomingLink(link)
            }
            .launchIn(scope)
    }

    private fun handlePcSync(link: DetectedLink) {
        scope.launch {
            handleIncomingLink(link)
        }
    }

    private suspend fun handleIncomingLink(link: DetectedLink) {
        // 前台 App 内的粘贴/读取由首页自行解析，不能在这里抢先自动下载并写入查重记录
        if (!ClipboardIntent.shouldAutoSubmit(link.source)) return

        val wasManual = manualRecognize
        manualRecognize = false
        recognizeTimeoutJob?.cancel()

        // 识别记忆与已下载历史查重：三源判定统一走 SeenLinkGuard（阶段 82）
        val isSeen = withContext(Dispatchers.IO) {
            SeenLinkGuard.isSeen(link.url, settings.seenLinks.first())
        }

        if (isSeen) {
            if (wasManual || (autoPopupEnabled && popupFreeForAuto() && !isPromptSuppressed(link.url))) {
                markPromptSuppressed(link.url)
                uiState.value = PopupUiState.Mini(
                    hint = "已识别过该链接，是否再次下载？",
                    confirmLink = link
                )
                startDismissTimer()
            }
            return
        }

        // 不再在解析前写入 seen_links，避免网络抖动或风控失败后永久误报"已识别过"
        if (wasManual) {
            autoRecognize(link, force = true)
            return
        }
        if (autoPopupEnabled) autoRecognize(link) else pendingCount.intValue++
    }

    // ---------- 自动流水线（阶段 15）：解析 → 自动下载，无 UI 确认 ----------

    /**
     * 自动路径：后台解析（气泡黄圈）→ 单资源/视频变体组直接 enqueue（绿闪→进度环→紫闪），
     * 图集/多资源/自动下载不可用（关闭/熔断/仅WiFi）时回退到现有 Ready 选择卡，失败弹原因卡。
     * 弹窗被用户占用（Loading/Ready/Failed）时不抢，只更新气泡相位。
     */
    private fun autoRecognize(link: com.clipdown.app.clip.DetectedLink, force: Boolean = false) {
        if (link.url in pipelineUrls) return
        // force（点气泡识别）：绕过抑制窗口；pipelineUrls 保留——同链接正在跑时忽略重复点击
        if (!force && isSuppressed(link.url)) return
        pipelineUrls.add(link.url)
        parsingCount.intValue++
        pendingCount.intValue = 0
        setPhase(BubblePhase.Parsing)
        val job = scope.launch {
            // 博主主页：不做自动下载（集合形态没有"单个资源"可下），只提示打开主页
            if (tryProfilePath(link, force = false)) {
                autoParseJobs.remove(currentCoroutineContext()[Job])
                pipelineUrls.remove(link.url)
                parsingCount.intValue--
                return@launch
            }
            val result = withContext(Dispatchers.IO) { ParserEngine.parseSafe(link.url) }
            autoParseJobs.remove(currentCoroutineContext()[Job])
            pipelineUrls.remove(link.url)
            parsingCount.intValue--

            if (result.isSuccess) {
                val parsed = result.getOrThrow()
                LinkCenter.publishResult(parsed)
                withContext(Dispatchers.IO) {
                    // 解析成功：补记规范链接（sourceUrl），提升下次同帖不同入口的命中率
                    SeenLinkGuard.markSeen(
                        link.url,
                        parsed.sourceUrl,
                        SeenLinkGuard.SettingsWriter { settings.markLinkSeen(it) }
                    )
                }
                // 污染取证：识别到"别的视频"时，从这里核对解析产物的每条媒体来源 URL
                android.util.Log.d(
                    "FloatingWindowService",
                    "解析成功 ${parsed.resolverId} media=${parsed.media.size} " +
                        parsed.media.joinToString("|") { "${it.kind.name[0]}:${it.url.take(70)}" }
                )
                val candidate = autoDownloadCandidate(parsed)
                if (candidate != null && canAutoDownload()) {
                    startAutoDownload(link, parsed, candidate)
                } else {
                    setPhase(BubblePhase.ParseOk, revertMs = 1_200)
                    if (popupFreeForAuto() && !parsed.isEmpty) {
                        uiState.value = PopupUiState.Ready(
                            link, parsed,
                            selectedIndices = defaultSelection(parsed),
                            multiSelect = parsed.isAlbumMultiSelect
                        )
                        // 非图集 Ready 由全屏悬浮弹窗承载（BubbleBar 只渲染 multiSelect 图集），
                        // 必须挂载 popupHost，否则关闭自动下载或仅 Wi-Fi 挂起时不会弹出卡片
                        if (!parsed.isAlbumMultiSelect) {
                            ensurePopupHost()
                        }
                        startDismissTimer()
                    } else if (uiState.value is PopupUiState.Panel && !parsed.isEmpty) {
                        // 面板占用时新解析结果不抢面板（阶段 46）：图集挑选延后，计数进搁置徽标
                        pendingCount.intValue++
                    }
                }
            } else {
                val e = result.exceptionOrNull()
                setPhase(BubblePhase.ParseFail, revertMs = 4_000)
                if (popupFreeForAuto()) {
                    val msg = (e as? ParseException)?.message ?: e?.message ?: "解析失败"
                    uiState.value = PopupUiState.Failed(
                        link, msg,
                        retryable = (e as? ParseException)?.retryable ?: true
                    )
                    ensurePopupHost()
                    startDismissTimer()
                }
            }
        }
        autoParseJobs.add(job)
    }

    /** 默认选中：图集/多资源=全选（用户取消全选才展开挑图）；单资源=首位 */
    private fun defaultSelection(result: ParseResult): Set<Int> =
        if (result.isAlbumMultiSelect) result.media.indices.toSet() else setOf(0)

    /**
     * 自动下载候选：单资源直取；多条但全为视频（同源清晰度变体，如 reel 原画质+备选、
     * X 多码率）取推荐首位（与选择卡默认选中一致）；图集/多图/混合形态返回 null。
     */
    private fun autoDownloadCandidate(result: ParseResult): MediaItem? =
        if (result.isAlbumMultiSelect) null else result.media.firstOrNull()

    /** 自动下载前置检查：开关、失败退避熔断、仅 WiFi 保险丝 */
    private fun canAutoDownload(): Boolean {
        if (!autoDownloadEnabled) return false
        if (System.currentTimeMillis() < autoDownloadSuspendedUntil) return false
        if (wifiOnlyEnabled && !isOnUnmetered()) return false
        return true
    }

    private fun isOnUnmetered(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val nw = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(nw) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun startAutoDownload(link: com.clipdown.app.clip.DetectedLink, parsed: ParseResult, item: MediaItem) {
        val now = System.currentTimeMillis()
        recentAutoDownloads.entries.removeAll { now - it.value > DedupeWindows.AUTO_DOWNLOAD_MS }
        val lastDown = recentAutoDownloads[link.url] ?: recentAutoDownloads[item.url] ?: 0L
        if (now - lastDown < DedupeWindows.AUTO_DOWNLOAD_MS) {
            android.util.Log.d("FloatingWindowService", "短时间内抑制同一媒体/链接重复自动下载: ${item.url}")
            return
        }
        recentAutoDownloads[link.url] = now
        recentAutoDownloads[item.url] = now
        scope.launch {
            runCatching {
                val taskId = withContext(Dispatchers.IO) {
                    DownloadController.enqueue(item, parsed.platform, parsed.title, parsed.sourceUrl, parsed.coverUrl)
                }
                autoTasks[taskId] = DownloadRow(
                    taskId = taskId,
                    title = parsed.title ?: "未命名作品",
                    platformName = parsed.platform.displayName,
                    platformId = parsed.platform.id,
                    kindLabel = kindLabel(item.kind),
                    percent = 0,
                    status = DownloadStatus.DOWNLOADING
                )
                downloadingCount.intValue++
                ContextCompat.startForegroundService(
                    this@FloatingWindowService,
                    DownloadService.intent(this@FloatingWindowService, DownloadService.ACTION_RESUME)
                )
                // 绿圈短闪后转入下载进度环（进度事件先到则由 watchAutoTask 直接切相位）
                setPhase(BubblePhase.ParseOk)
                scope.launch {
                    delay(600)
                    if (bubblePhase.value == BubblePhase.ParseOk) setPhase(BubblePhase.Downloading(0))
                }
                watchAutoTask(taskId, link.url)
            }.onFailure {
                setPhase(BubblePhase.ParseFail, revertMs = 4_000)
            }
        }
    }

    /** 订阅自动任务进度：按 taskId 更新面板行 + 气泡聚合进度环；终态回写抑制表与退避计数 */
    private fun watchAutoTask(taskId: String, url: String) {
        scope.launch(Dispatchers.Main.immediate) {
            DownloadController.engine().progress.collect { e ->
                if (e.taskId != taskId) return@collect
                val row = autoTasks[taskId] ?: return@collect
                when (e.status) {
                    DownloadStatus.COMPLETED,
                    DownloadStatus.FAILED,
                    DownloadStatus.CANCELED -> {
                        // 行保留在面板里（完成/失败状态可见），直到用户「清空已完成」或服务重启
                        autoTasks[taskId] = row.copy(
                            status = e.status,
                            percent = if (e.status == DownloadStatus.COMPLETED) 100 else row.percent,
                            downloadedBytes = if (e.status == DownloadStatus.COMPLETED)
                                maxOf(row.downloadedBytes, row.totalBytes) else row.downloadedBytes
                        )
                        downloadingCount.intValue--
                        when (e.status) {
                            DownloadStatus.COMPLETED -> {
                                consecutiveFailures = 0
                                autoDownloadSuspendedUntil = 0L
                                markSuppressed(url)
                            }
                            DownloadStatus.FAILED -> {
                                consecutiveFailures++
                                if (consecutiveFailures >= AUTO_BACKOFF_THRESHOLD) {
                                    autoDownloadSuspendedUntil =
                                        System.currentTimeMillis() + AUTO_BACKOFF_MS
                                    consecutiveFailures = 0
                                }
                                fetchFailedReason(taskId)
                            }
                            else -> Unit
                        }
                        if (autoTasks.values.any { it.status.isActive }) {
                            // 多路并发：仍有在跑的路，气泡保持聚合进度环
                            setPhase(BubblePhase.Downloading(aggregatePercent()))
                        } else {
                            when (e.status) {
                                DownloadStatus.COMPLETED -> setPhase(BubblePhase.DownloadOk, revertMs = 2_000)
                                DownloadStatus.FAILED -> setPhase(BubblePhase.DownloadFail, revertMs = 6_000)
                                else -> setPhase(BubblePhase.Idle)
                            }
                            schedulePanelAutoCollapse()
                        }
                        refreshPanel()
                        currentCoroutineContext()[Job]?.cancel()
                    }
                    DownloadStatus.MERGING -> {
                        autoTasks[taskId] = row.copy(
                            status = DownloadStatus.MERGING,
                            percent = 99,
                            downloadedBytes = maxOf(row.downloadedBytes, row.totalBytes)
                        )
                        setPhase(BubblePhase.Downloading(aggregatePercent()))
                        refreshPanel()
                    }
                    else -> {
                        if (e.totalBytes > 0) {
                            val pct = ((e.downloadedBytes * 100) / e.totalBytes).toInt()
                            autoTasks[taskId] = row.copy(
                                status = e.status,
                                percent = pct,
                                downloadedBytes = e.downloadedBytes,
                                totalBytes = e.totalBytes,
                                sizeText = "${MediaItem.formatSize(e.downloadedBytes)} / ${MediaItem.formatSize(e.totalBytes)}"
                            )
                            setPhase(BubblePhase.Downloading(aggregatePercent()))
                            refreshPanel()
                        }
                    }
                }
            }
        }
    }

    /** 面板开着时随进度事件刷新行与聚合条 */
    private fun refreshPanel() {
        if (uiState.value is PopupUiState.Panel) {
            uiState.value = PopupUiState.Panel(autoTasks.values.toList(), aggregatePercent())
        }
    }

    /** 聚合进度 = Σ已下载 / Σ总（完成/合并中的行按满额计）；总字节未知时 null（不确定弧） */
    private fun aggregatePercent(): Int? {
        var downloaded = 0L
        var total = 0L
        autoTasks.values.forEach { row ->
            if (row.status == DownloadStatus.CANCELED) return@forEach
            total += row.totalBytes
            downloaded += if (row.status == DownloadStatus.COMPLETED || row.status == DownloadStatus.MERGING) {
                maxOf(row.downloadedBytes, row.totalBytes)
            } else {
                row.downloadedBytes.coerceAtMost(row.totalBytes)
            }
        }
        if (total <= 0L) return null
        return ((downloaded * 100) / total).toInt().coerceIn(0, 100)
    }

    /** 全部下载到达终态后，面板延迟收起（行保留，可再次长按呼出查看），气泡回 Idle */
    private fun schedulePanelAutoCollapse() {
        scope.launch {
            delay(3_000)
            if (uiState.value is PopupUiState.Panel &&
                autoTasks.values.none { it.status.isActive }
            ) {
                hidePopup()
            }
        }
    }

    /** 失败原因取自任务库 errorMessage（IO 线程查库，回主线程更新行） */
    private fun fetchFailedReason(taskId: String) {
        scope.launch {
            val msg = withContext(Dispatchers.IO) {
                runCatching { DownloadController.repository().get(taskId)?.errorMessage }.getOrNull()
            }
            val row = autoTasks[taskId] ?: return@launch
            if (!msg.isNullOrBlank() && row.status == DownloadStatus.FAILED) {
                autoTasks[taskId] = row.copy(error = msg.take(40))
                refreshPanel()
            }
        }
    }

    private fun kindLabel(kind: MediaKind): String = when (kind) {
        MediaKind.VIDEO -> "视频"
        MediaKind.IMAGE -> "图片"
        MediaKind.AUDIO -> "音频"
        MediaKind.GALLERY -> "图集"
        MediaKind.UNKNOWN -> "资源"
    }

    private fun markSuppressed(url: String) {
        suppressedUrls[url] = System.currentTimeMillis()
    }

    private fun isSuppressed(url: String): Boolean {
        val now = System.currentTimeMillis()
        suppressedUrls.entries.removeAll { now - it.value > SUPPRESS_MS }
        return url in suppressedUrls
    }

    private fun markPromptSuppressed(url: String) {
        promptSuppressedUrls[url] = System.currentTimeMillis()
    }

    private fun isPromptSuppressed(url: String): Boolean {
        val now = System.currentTimeMillis()
        promptSuppressedUrls.entries.removeAll { now - it.value > PROMPT_SUPPRESS_MS }
        return url in promptSuppressedUrls
    }

    /** 自动路径只在弹窗空闲（隐藏/迷你面板）时占用弹窗；用户正在看的弹窗不抢 */
    private fun popupFreeForAuto(): Boolean = when (uiState.value) {
        is PopupUiState.Hidden, is PopupUiState.Mini -> true
        else -> false
    }

    /**
     * 博主主页专用分支：识别 → 解析 → 进入"确认 + 打开主页"状态。
     *
     * 主页是"1 作者 + N 笔记"的集合形态，气泡里无法逐篇挑选，
     * 所以这里只负责把结果准备好（存进 [ProfileCenter]）并提示用户进页面。
     *
     * @param force true=手动路径（用户点了气泡，弹窗状态一定由我们接管）；
     *              false=自动路径（只在弹窗空闲时占用，避免抢用户正在看的弹窗）
     * @return 是否命中主页链路（false 表示这是普通作品链接，调用方继续走原逻辑）
     */
    private suspend fun tryProfilePath(
        link: com.clipdown.app.clip.DetectedLink,
        force: Boolean
    ): Boolean {
        val kind = withContext(Dispatchers.IO) {
            runCatching { ParserEngine.linkKind(link.url) }.getOrDefault(LinkKind.UNKNOWN)
        }
        if (kind != LinkKind.PROFILE) return false

        val r = withContext(Dispatchers.IO) { runCatching { ParserEngine.parseProfile(link.url) } }
        val profile = r.getOrNull()
        val e = r.exceptionOrNull()
        android.util.Log.d(
            "FloatingWindowService",
            "主页链路：url=${link.url.take(80)} ok=${profile != null} posts=${profile?.posts?.size} err=${e?.message}"
        )

        if (profile != null) {
            ProfileCenter.adopt(link.url, profile)
            setPhase(BubblePhase.ParseOk, revertMs = 1_200)
            if (force || popupFreeForAuto()) {
                uiState.value = PopupUiState.ProfileReady(
                    link = link,
                    nickname = profile.displayName,
                    postCount = profile.posts.size,
                    platformName = profile.platform.displayName,
                    warning = profile.warning
                )
                ensurePopupHost()
                startDismissTimer()
            }
        } else {
            setPhase(BubblePhase.ParseFail, revertMs = 4_000)
            if (force || popupFreeForAuto()) {
                val msg = (e as? ParseException)?.message ?: e?.message ?: "主页解析失败"
                uiState.value = PopupUiState.Failed(
                    link, msg,
                    retryable = (e as? ParseException)?.retryable ?: true
                )
                ensurePopupHost()
                startDismissTimer()
            }
        }
        return true
    }

    /** 手动路径（迷你面板识别/重试/SHOW_LAST）：保留完整弹窗交互 */
    private fun showAndParse(link: com.clipdown.app.clip.DetectedLink) {
        pendingCount.intValue = 0
        setPhase(BubblePhase.Parsing)
        uiState.value = PopupUiState.Loading(link)
        ensurePopupHost()
        startDismissTimer()

        parseJob?.cancel()
        parseJob = scope.launch {
            // 博主主页：集合形态，不走单篇解析链路，只做"确认 + 打开主页"
            if (tryProfilePath(link, force = true)) return@launch

            val result = withContext(Dispatchers.IO) { ParserEngine.parseSafe(link.url) }
            val current = uiState.value
            if (current !is PopupUiState.Loading) {
                // 弹窗已被超时/新流程接管：Parsing 无自动回退，需在此收口
                if (bubblePhase.value == BubblePhase.Parsing) setPhase(BubblePhase.Idle)
                return@launch
            }

            if (result.isSuccess) {
                val parsed = result.getOrThrow()
                LinkCenter.publishResult(parsed)
                withContext(Dispatchers.IO) {
                    SeenLinkGuard.markSeen(
                        link.url,
                        parsed.sourceUrl,
                        SeenLinkGuard.SettingsWriter { settings.markLinkSeen(it) }
                    )
                }
                setPhase(BubblePhase.ParseOk, revertMs = 1_200)
                uiState.value = PopupUiState.Ready(
                    link, parsed,
                    selectedIndices = defaultSelection(parsed),
                    multiSelect = parsed.isAlbumMultiSelect
                )
                if (parsed.isAlbumMultiSelect) {
                    removePopup()
                }
            } else {
                val e = result.exceptionOrNull()
                val msg = (e as? ParseException)?.message ?: e?.message ?: "解析失败"
                setPhase(BubblePhase.ParseFail, revertMs = 4_000)
                uiState.value = PopupUiState.Failed(link, msg, retryable = (e as? ParseException)?.retryable ?: true)
            }
            startDismissTimer()
        }
    }

    /** 打开博主主页页：解析结果已在 [ProfileCenter] 里，页面直接展示，不再重复请求 */
    private fun openProfilePage() {
        runCatching {
            startActivity(
                com.clipdown.app.ui.MainActivity
                    .intent(this, openProfile = true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        hidePopup()
    }

    private fun ensurePopupHost() {
        if (popupHost != null) return
        val lifecycleOwner = OverlayLifecycleOwner()
        popupLifecycle = lifecycleOwner

        val view = ComposeView(this).apply {
            setContent {
                ClipDownTheme(darkTheme = true) {
                    ClipPopupContent(
                        state = uiState.value,
                        remainSeconds = remainSeconds.value,
                        onRecognize = { startManualRecognize() },
                        onSelect = { index ->
                            val s = uiState.value
                            if (s is PopupUiState.Ready) {
                                uiState.value = s.copy(
                                    selectedIndices = if (s.multiSelect) {
                                        if (index in s.selectedIndices) s.selectedIndices - index
                                        else s.selectedIndices + index
                                    } else {
                                        setOf(index)
                                    }
                                )
                                startDismissTimer()
                            }
                        },
                        onDownload = { downloadCurrent() },
                        onRetry = {
                            val target = (uiState.value as? PopupUiState.Failed)?.link ?: LinkCenter.last.value
                            target?.let { showAndParse(it) }
                        },
                        onOpenApp = { openApp() },
                        onOpenProfile = { openProfilePage() },
                        onDismiss = { hidePopup() }
                    )
                }
            }
        }
        bindOwners(view, lifecycleOwner)
        lifecycleOwner.attach()

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setFitInsetsTypes(0)
            }
        }

        val added = runCatching { wm.addView(view, params) }.isSuccess
        if (added) {
            popupHost = view
        } else {
            lifecycleOwner.detach()
            popupLifecycle = null
        }
    }

    private fun removePopup() {
        popupHost?.let { runCatching { wm.removeView(it) } }
        popupLifecycle?.detach()
        popupHost = null
    }

    private fun hidePopup() {
        uiState.value = PopupUiState.Hidden
        // 弹窗超时收起时解析仍在后台跑的话，Parsing 无自动回退，在这里收口；
        // Downloading 相位不动（下载在后台继续，气泡进度环要保留）
        if (bubblePhase.value == BubblePhase.Parsing) setPhase(BubblePhase.Idle)
        dismissJob?.cancel()
        removePopup()
    }

    private fun startDismissTimer() {
        dismissJob?.cancel()
        dismissJob = scope.launch {
            val totalMs = settings.popupDismissMs()
            if (totalMs <= 0) return@launch
            val totalSec = (totalMs / 1000).toInt()
            for (s in totalSec downTo 0) {
                remainSeconds.value = s
                delay(1_000)
                if (uiState.value is PopupUiState.Hidden) break
            }
            if (uiState.value !is PopupUiState.Hidden) hidePopup()
        }
    }

    private fun downloadCurrent() {
        val state = uiState.value
        if (state !is PopupUiState.Ready) return
        val items = state.selectedIndices.mapNotNull { state.result.media.getOrNull(it) }
        if (items.isEmpty()) return

        // 图集多选：批量入队后收起弹窗，进度由气泡徽标与下载详情卡承接
        if (state.multiSelect) {
            scope.launch {
                runCatching {
                    val taskIds = withContext(Dispatchers.IO) {
                        DownloadController.enqueueAll(items, state.result.platform, state.result.title, state.result.sourceUrl, state.result.coverUrl)
                    }
                    taskIds.forEachIndexed { idx, taskId ->
                        val item = items.getOrNull(idx)
                        autoTasks[taskId] = DownloadRow(
                            taskId = taskId,
                            title = state.result.title ?: "未命名作品",
                            platformName = state.result.platform.displayName,
                            platformId = state.result.platform.id,
                            kindLabel = kindLabel(item?.kind ?: MediaKind.IMAGE),
                            percent = 0,
                            status = DownloadStatus.DOWNLOADING
                        )
                        downloadingCount.intValue++
                        watchAutoTask(taskId, state.link.url)
                    }
                    markSuppressed(state.link.url)
                    ContextCompat.startForegroundService(
                        this@FloatingWindowService,
                        DownloadService.intent(this@FloatingWindowService, DownloadService.ACTION_RESUME)
                    )
                }
                hidePopup()
            }
            return
        }

        val item = items.first()
        // 下载中不自动收起弹窗：全部流程在弹窗内闭环；用户也可点空白收起，后台继续
        dismissJob?.cancel()
        remainSeconds.value = 0
        setPhase(BubblePhase.Downloading(0))
        uiState.value = state.copy(downloading = true, downloadPercent = 0)

        downloadJob?.cancel()
        downloadJob = scope.launch(Dispatchers.Main.immediate) {
            val taskId = withContext(Dispatchers.IO) {
                DownloadController.enqueue(item, state.result.platform, state.result.title, state.result.sourceUrl, state.result.coverUrl)
            }
            downloadingCount.intValue++
            ContextCompat.startForegroundService(
                this@FloatingWindowService,
                DownloadService.intent(this@FloatingWindowService, DownloadService.ACTION_RESUME)
            )

            // 订阅进度：下载/合并/完成/失败全部在弹窗内呈现
            DownloadController.engine().progress.collect { e ->
                if (e.taskId != taskId) return@collect
                when (e.status) {
                    DownloadStatus.COMPLETED,
                    DownloadStatus.FAILED,
                    DownloadStatus.CANCELED -> {
                        // 终态簿记与弹窗可见性无关：弹窗已收起时下载也在后台完成
                        when (e.status) {
                            DownloadStatus.COMPLETED -> {
                                markSuppressed(state.link.url)
                                setPhase(BubblePhase.DownloadOk, revertMs = 2_000)
                            }
                            DownloadStatus.FAILED ->
                                setPhase(BubblePhase.DownloadFail, revertMs = 6_000)
                            else -> setPhase(BubblePhase.Idle)
                        }
                        val cur = uiState.value
                        if (cur is PopupUiState.Ready && cur.link == state.link) {
                            when (e.status) {
                                com.clipdown.downloader.model.DownloadStatus.COMPLETED -> {
                                    uiState.value = cur.copy(downloadPercent = 100, downloadDone = true)
                                    scope.launch {
                                        delay(2500)
                                        hidePopup()
                                    }
                                }
                                com.clipdown.downloader.model.DownloadStatus.FAILED ->
                                    uiState.value = cur.copy(downloadError = "下载失败，可在应用内重试")
                                else -> Unit
                            }
                        }
                        pendingCount.intValue = 0
                        downloadingCount.intValue--
                        currentCoroutineContext()[Job]?.cancel()
                    }
                    com.clipdown.downloader.model.DownloadStatus.MERGING -> {
                        setPhase(BubblePhase.Downloading(null))
                        val cur = uiState.value
                        if (cur is PopupUiState.Ready && cur.link == state.link) {
                            uiState.value = cur.copy(downloadPercent = 99)
                        }
                    }
                    else -> {
                        val pct = if (e.totalBytes > 0) ((e.downloadedBytes * 100) / e.totalBytes).toInt() else null
                        val cur = uiState.value
                        if (cur is PopupUiState.Ready && cur.link == state.link && pct != null) {
                            uiState.value = cur.copy(downloadPercent = pct)
                            setPhase(BubblePhase.Downloading(pct))
                        }
                    }
                }
            }
        }
    }

    private fun openApp() {
        runCatching {
            startActivity(
                Intent(this, com.clipdown.app.ui.MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }
        hidePopup()
    }

    // ---------- 基础设施 ----------

    private fun bindOwners(view: View, owner: OverlayLifecycleOwner) {
        runCatching {
            val c = Class.forName("androidx.lifecycle.ViewTreeLifecycleOwner")
            c.getMethod("set", View::class.java, LifecycleOwner::class.java).invoke(null, view, owner)
        }
        runCatching {
            val c = Class.forName("androidx.savedstate.ViewTreeSavedStateRegistryOwner")
            c.getMethod("set", View::class.java, SavedStateRegistryOwner::class.java).invoke(null, view, owner)
        }
        runCatching {
            val c = Class.forName("androidx.lifecycle.ViewTreeViewModelStoreOwner")
            c.getMethod("set", View::class.java, ViewModelStoreOwner::class.java).invoke(null, view, owner)
        }
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun startForegroundCompat() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_MONITOR, "剪贴板守护", NotificationManager.IMPORTANCE_LOW).apply {
                    setSound(null, null)
                }
            )
        }
        val n = NotificationCompat.Builder(this, CHANNEL_MONITOR)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("剪存悬浮窗已开启")
            .setContentText("检测到支持的链接时将提示下载")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID, n,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    companion object {
        @Volatile
        private var activeInstance: FloatingWindowService? = null

        /** 若悬浮窗服务正在运行，直接将 PC_SYNC 链接转交给气泡处理；未运行时返回 false */
        fun dispatchPcSync(link: DetectedLink): Boolean {
            val svc = activeInstance ?: return false
            svc.handlePcSync(link)
            return true
        }
        private const val CHANNEL_MONITOR = "clipdown_monitor"
        private const val NOTIFICATION_ID = 9002
        private const val SUPPRESS_MS = DedupeWindows.AUTO_RESCAN_SUPPRESS_MS
        private const val PROMPT_SUPPRESS_MS = DedupeWindows.PROMPT_SUPPRESS_MS

        /** 双击判定窗口（ms）；单击行为延迟到窗口过期后执行 */
        private const val DOUBLE_TAP_MS = 250L

        /** 长按判定窗口（ms）：按住不动到时即关闭气泡 */
        private const val LONG_PRESS_MS = 700L
        private const val EXTRA_PHASE = "phase"
        private const val EXTRA_PERCENT = "percent"

        /** 自动下载失败退避（IG 风控保险丝）：连续失败 N 次暂停一段时间 */
        private const val AUTO_BACKOFF_THRESHOLD = 3
        private const val AUTO_BACKOFF_MS = 10 * 60_000L

        const val ACTION_HIDE_POPUP = "com.clipdown.app.action.HIDE_POPUP"
        const val ACTION_SHOW_LAST = "com.clipdown.app.action.SHOW_LAST"
        const val ACTION_DEBUG_PHASE = "com.clipdown.app.action.DEBUG_PHASE"

        private var lastPosition: Pair<Int, Int> = -1 to -1

        fun hasPermission(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

        /** 已授权则直接启动悬浮窗服务 */
        fun tryStart(context: Context) {
            if (!hasPermission(context)) return
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(Intent(context, FloatingWindowService::class.java))
                } else {
                    context.startService(Intent(context, FloatingWindowService::class.java))
                }
            }
        }

        /** 仅在用户开启过悬浮窗开关时启动：用于开机恢复 */
        fun tryStartIfEnabled(context: Context) {
            if (!hasPermission(context)) return
            val enabled: Boolean = try {
                kotlinx.coroutines.runBlocking { SettingsRepository(context).floatEnabled.first() }
            } catch (e: Throwable) {
                true
            }
            if (enabled) tryStart(context)
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, FloatingWindowService::class.java)) }
        }
    }
}

// ---------- 气泡视觉（神秘紫夜与隐秘光环） ----------

private val HaloPurple = Color(0xFFA855F7)
private val HaloLightPurple = Color(0xFFC084FC)

// 气泡头像直径常量见 BubbleLayout.kt 的 BUBBLE_LOGO_SIZE_DP（同包内联可见）

/** 相位强调色：描边与光环共用，0.3s 过渡 */
private fun BubblePhase.accent(): Color = when (this) {
    BubblePhase.Idle -> Color(0xFFA855F7).copy(alpha = 0.45f)
    BubblePhase.Parsing -> Color(0xFFFFC53D)
    BubblePhase.ParseOk -> Color(0xFF2EB872)
    BubblePhase.ParseFail -> Color(0xFFE5484D)
    is BubblePhase.Downloading -> HaloPurple
    BubblePhase.DownloadOk -> HaloLightPurple
    BubblePhase.DownloadFail -> Color(0xFFE5484D)
}

/**
 * 气泡窗口整体（阶段 48 参考图形态）：胶囊竖条垫底、气泡圆压在其上沿——
 * 气泡圆心正好落在胶囊平边上（重叠 32dp），胶囊被圆盖住顶端，视觉上"挂"在圆下；
 * 靠气泡一端为直角边（藏在圆下），另一端半圆收口。barOnTop=true 时整体上下镜像。
 * 触摸分区在 addBubble 的 View 监听器：气泡圆 64dp 区=拖拽/toggle，其余=Compose 控件；
 * 胶囊内容用 40dp 内边距避开气泡触摸区。
 */
@Composable
private fun BubbleWindowContent(
    phase: BubblePhase,
    pendingCount: Int,
    parsingCount: Int,
    barState: PopupUiState?,
    barOnTop: Boolean,
    onToggle: () -> Unit,
    onRecognize: () -> Unit,
    onConfirmParse: (com.clipdown.app.clip.DetectedLink) -> Unit,
    onCollapse: () -> Unit,
    onCloseBubble: () -> Unit,
    onClearFinished: () -> Unit,
    onOpenTask: (String) -> Unit,
    onSelect: (Int) -> Unit,
    onDownload: () -> Unit,
    onBarStateChanged: (PopupUiState?) -> Unit
) {
    // 竖条开合/内容变化 → 同步窗口锚点与延伸方向（Compose 状态驱动，替代 Flow）
    LaunchedEffect(barState) { onBarStateChanged(barState) }
    val barOffset = (64 - BAR_OVERLAP_DP).dp
    // 收起动画期间 barState 已为 null，用最后一份非空状态继续渲染内容（否则退出动画整帧空白）
    var lastBarState by remember { mutableStateOf<PopupUiState?>(null) }
    // 阶段 50：开合改**渲染层裁剪揭示**——expandVertically 是布局动画，WRAP_CONTENT 悬浮窗
    // 每帧都要重新测量+resize 窗口（LazyColumn 还要逐帧重测），真机明显掉帧。
    // 这里内容一次性按最终尺寸布局，逐帧只改 graphicsLayer.clipPath（纯 GPU，不触发布局），
    // 窗口仅在"开始展开"与"收完消失"各 resize 一次。
    val reveal = remember { Animatable(0f) }
    LaunchedEffect(barState) { if (barState != null) lastBarState = barState }
    LaunchedEffect(barState != null) {
        if (barState != null) {
            reveal.animateTo(1f, tween(260, easing = FastOutSlowInEasing))
        } else {
            reveal.animateTo(0f, tween(220, easing = LinearOutSlowInEasing))
            lastBarState = null
        }
    }
    Box(contentAlignment = if (barOnTop) Alignment.BottomCenter else Alignment.TopCenter) {
        if (lastBarState != null) {
            // 逐帧揭示：动画值驱动裁剪矩形（仅改 clip 的绘制节点，不触发布局/窗口 resize）
            val t = reveal.value
            val outlineBuilder: (Path, Size, LayoutDirection) -> Unit = { path, size, _ ->
                val h = size.height
                path.addRect(
                    Rect(
                        0f,
                        if (barOnTop) h * (1f - t) else 0f,
                        size.width,
                        if (barOnTop) h else h * t
                    )
                )
            }
            val revealShape = remember(barOnTop, t) {
                androidx.compose.foundation.shape.GenericShape(outlineBuilder)
            }
            Box(
                modifier = Modifier
                    // 胶囊向气泡方向偏移 32dp 形成嵌合
                    .padding(top = if (barOnTop) 0.dp else barOffset, bottom = if (barOnTop) barOffset else 0.dp)
                    .clip(revealShape)
                    .graphicsLayer { alpha = 0.55f + 0.45f * reveal.value }
            ) {
                BarBody(
                    state = lastBarState!!,
                    barOnTop = barOnTop,
                    onRecognize = onRecognize,
                    onConfirmParse = onConfirmParse, onCollapse = onCollapse,
                    onCloseBubble = onCloseBubble, onClearFinished = onClearFinished,
                    onOpenTask = onOpenTask,
                    onSelect = onSelect, onDownload = onDownload
                )
            }
        }
        // 后画气泡（压顶）：圆盖住胶囊平边一端
        BubbleCircle(phase, pendingCount, parsingCount)
    }
}

/**
 * 圆形气泡：头像 logo + 相位光环（Canvas 绘制，不重布局）+ 计数徽标。
 * 左上绿 = 搁置待处理；左下黄 = 解析中 N（右下角下载计数已按用户反馈取消）。
 *
 * 注意：这里刻意不放任何 pointerInput——Compose 内容一旦认领触摸事件，
 * 服务层 View 级拖拽/单击监听器就收不到事件（见 addBubble）。
 */
@Composable
private fun BubbleCircle(
    phase: BubblePhase,
    pendingCount: Int,
    parsingCount: Int
) {
    val infinite = rememberInfiniteTransition(label = "bubbleHalo")
    val breathe by infinite.animateFloat(
        initialValue = 0.3f,
        targetValue = 0.9f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "breathe"
    )
    val spin by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(700, easing = LinearEasing)),
        label = "spin"
    )
    val accent by animateColorAsState(phase.accent(), tween(300), label = "accent")

    Box(
        modifier = Modifier.size(64.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(64.dp)) {
            val stroke = 2.5.dp.toPx()
            // 光环与头像圆完全融合：半径再向内叠 1dp（环内缘压进头像边缘 1dp），
            // 任何相位/任何颜色都不会出现目视间隙（用户两轮反馈）
            val radius = BUBBLE_LOGO_SIZE_DP.dp.toPx() / 2f + stroke / 2f - 1.dp.toPx()
            // 弧线必须显式指定外接矩形：drawArc 的 size 默认是整个画布（64dp），
            // 不传就会按 32dp 半径画弧，比头像圆大一圈 —— 这正是"黄色解析环/蓝色进度环
            // 有间隙、而空闲蓝环没有"的根因（只有 drawCircle 类的分支才走 radius）
            val arcTopLeft = Offset(center.x - radius, center.y - radius)
            val arcSize = Size(radius * 2f, radius * 2f)
            when (phase) {
                // 空闲：神秘紫夜呼吸光圈（alpha 呼吸只触发 draw 重绘，无重组/布局开销）
                BubblePhase.Idle -> drawCircle(
                    HaloPurple.copy(alpha = breathe),
                    radius = radius,
                    style = Stroke(stroke)
                )
                // 解析中：黄色旋转光弧
                BubblePhase.Parsing -> rotate(spin) {
                    drawArc(
                        color = accent,
                        startAngle = 0f,
                        sweepAngle = 110f,
                        useCenter = false,
                        topLeft = arcTopLeft,
                        size = arcSize,
                        style = Stroke(stroke, cap = StrokeCap.Round)
                    )
                }
                // 下载中：进度环（percent=null 时为不确定旋转弧，即合并阶段）
                is BubblePhase.Downloading -> {
                    val pct = phase.percent
                    if (pct == null) {
                        rotate(spin) {
                            drawArc(
                                color = accent,
                                startAngle = 0f,
                                sweepAngle = 120f,
                                useCenter = false,
                                topLeft = arcTopLeft,
                                size = arcSize,
                                style = Stroke(stroke, cap = StrokeCap.Round)
                            )
                        }
                    } else {
                        drawCircle(accent.copy(alpha = 0.18f), radius = radius, style = Stroke(stroke))
                        drawArc(
                            color = accent,
                            startAngle = -90f,
                            sweepAngle = 360f * pct / 100f,
                            useCenter = false,
                            topLeft = arcTopLeft,
                            size = arcSize,
                            style = Stroke(stroke, cap = StrokeCap.Round)
                        )
                    }
                }
                // 闪现类相位：静态光环，颜色即信号（描边同步变色，到点自动回 Idle）
                BubblePhase.ParseOk,
                BubblePhase.DownloadOk,
                BubblePhase.ParseFail,
                BubblePhase.DownloadFail -> drawCircle(accent, radius = radius, style = Stroke(stroke))
            }
        }
        // 头像 logo：描边颜色随相位 0.3s 过渡（尺寸与光环半径共用常量）
        Box(
            modifier = Modifier
                .size(BUBBLE_LOGO_SIZE_DP.dp)
                .clip(CircleShape)
                .background(Color(0xFF141824))
                .border(1.5.dp, accent, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Image(
                painter = painterResource(com.clipdown.app.R.drawable.bubble_logo),
                contentDescription = "剪存",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }
        // 徽标：左上绿=搁置待处理，左下黄=解析中（>0 才显示，9+ 封顶）；
        // 右下角下载计数徽标已按用户反馈取消
        if (pendingCount > 0) CountBadge(pendingCount, Color(0xFF2EB872), Modifier.align(Alignment.TopStart))
        if (parsingCount > 0) CountBadge(parsingCount, Color(0xFFFFC53D), Modifier.align(Alignment.BottomStart))
    }
}

/** 计数徽标：数字圆点，深色描边与 logo 融合（调用方处于 BoxScope，传入对齐修饰符） */
@Composable
private fun CountBadge(count: Int, color: Color, align: Modifier) {
    Box(
        modifier = align
            .size(16.dp)
            .background(color, CircleShape)
            .border(1.5.dp, Color(0xFF141824), CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Text(
            if (count > 9) "9+" else count.toString(),
            color = Color.White,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold
        )
    }
}
