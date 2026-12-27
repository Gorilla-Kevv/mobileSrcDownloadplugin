package com.clipdown.app.clip

import android.app.Activity
import android.os.Build
import android.os.Bundle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 借道前台 Activity。
 *
 * Android 10+ 后台读不到剪贴板，因此这里用一个**完全透明、无动画、不进最近任务**的
 * Activity 把进程临时拉到前台，在窗口获焦后读一次剪贴板，随后立即 finish。
 *
 * 含 2 秒看门狗超时与 onDestroy 清理，防止被锁屏/系统弹窗拦截时透明窗滞留或泄漏回调。
 */
class ClipGateActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var handled = false
    private var resultDelivered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 看门狗：若系统/锁屏阻止窗口获焦，2 秒后强制收口退出，避免透明窗口滞留阻挡触摸
        scope.launch {
            delay(GATE_TIMEOUT_MS)
            if (!handled) {
                handled = true
                deliverResult(false)
                finishAndRemoveTaskCompat()
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        scope.launch {
            var text: String? = null
            repeat(3) {
                text = ClipboardMonitor.readFromGate()
                if (!text.isNullOrBlank()) return@repeat
                delay(200)
            }
            val hit = if (!text.isNullOrBlank()) {
                LinkCenter.submit(text, LinkSource.GATE_CLIP, force = true)
            } else null
            deliverResult(hit != null)
            delay(120)
            finishAndRemoveTaskCompat()
        }
    }

    override fun onPause() {
        super.onPause()
        disableTransitionCompat()
    }

    override fun onDestroy() {
        deliverResult(false)
        scope.cancel()
        super.onDestroy()
    }

    private fun deliverResult(found: Boolean) {
        if (resultDelivered) return
        resultDelivered = true
        val cb = onResult
        onResult = null
        cb?.invoke(found)
    }

    private fun finishAndRemoveTaskCompat() {
        if (!isFinishing) {
            finishAndRemoveTask()
        }
        disableTransitionCompat()
    }

    private fun disableTransitionCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        private const val GATE_TIMEOUT_MS = 2_000L

        /** 识别结果回调（悬浮窗迷你面板使用）：参数 = 剪贴板里是否命中受支持链接 */
        @Volatile
        var onResult: ((Boolean) -> Unit)? = null
    }
}
