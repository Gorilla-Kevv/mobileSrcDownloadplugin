package com.clipdown.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.clipdown.app.clip.ClipboardMonitor
import com.clipdown.app.data.CookieStore
import com.clipdown.app.data.SettingsRepository
import com.clipdown.app.floatwindow.FloatingWindowService
import com.clipdown.app.ui.nav.AppNav
import com.clipdown.app.ui.theme.ClipDownTheme
import com.clipdown.app.update.UpdateCenter
import com.clipdown.app.update.UpdateLaunchDialog
import com.clipdown.parser.model.Platform
import com.clipdown.parser.parsers.IgRiskGuard
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val requestNotification = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* 结果不影响主流程，下载时再提示即可 */ }

    /** singleTop 模式下 onNewIntent 也能驱动 Compose 切页/自动解析 */
    private var openParseNonce by mutableIntStateOf(0)
    private var openProfileNonce by mutableIntStateOf(0)

    /** 外部 DeepLink 回传的待确认 Cookie（必须经用户显式确认才覆盖写入，防会话固定攻击） */
    private var pendingCookieImport by mutableStateOf<Pair<Platform, String>?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ClipboardMonitor.onForeground()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestNotification.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        applyNavigationExtras(intent)
        handleDeepLink(intent)

        setContent {
            ClipDownTheme {
                LaunchedEffect(Unit) { ClipboardMonitor.readAndSubmit(com.clipdown.app.clip.LinkSource.FOREGROUND_CLIP) }
                // 启动静默检查更新：有新版时弹一次提示框（用户点"稍后"本次启动不再打扰）
                LaunchedEffect(Unit) { runCatching { UpdateCenter.check() } }
                UpdateLaunchDialog()
                // 悬浮球权限失效智能引导弹窗（清理缓存/数据后自动引导授权）
                FloatPermissionGuidanceDialog()

                pendingCookieImport?.let { (platform, cookie) ->
                    AlertDialog(
                        onDismissRequest = { pendingCookieImport = null },
                        title = { Text("确认导入登录态", style = MaterialTheme.typography.titleMedium) },
                        text = {
                            Text(
                                "外部链接请求将 ${platform.displayName} 的 Cookie 写入本地登录态（将覆盖原有凭据）。\n\n仅在你刚刚主动运行浏览器书签脚本时点「确认导入」。",
                                style = MaterialTheme.typography.bodyMedium
                            )
                        },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    CookieStore.put(this@MainActivity, platform, cookie)
                                    IgRiskGuard.reset()
                                    pendingCookieImport = null
                                    Toast.makeText(
                                        this@MainActivity,
                                        "✓ 已成功导入 ${platform.displayName} 登录态！",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            ) {
                                Text("确认导入", color = MaterialTheme.colorScheme.primary)
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { pendingCookieImport = null }) {
                                Text("取消")
                            }
                        }
                    )
                }

                AppNav(
                    openParseNonce = openParseNonce,
                    openProfileNonce = openProfileNonce
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ClipboardMonitor.onForeground()
        ClipboardMonitor.readAndSubmit(com.clipdown.app.clip.LinkSource.FOREGROUND_CLIP)

        // 核心自愈逻辑：清理缓存/数据或杀进程后重新打开应用时，若已开启悬浮球开关且已授权，自动拉起悬浮球服务
        lifecycleScope.launch {
            runCatching {
                val enabled = SettingsRepository(this@MainActivity).floatEnabled.first()
                if (enabled && FloatingWindowService.hasPermission(this@MainActivity)) {
                    FloatingWindowService.tryStart(this@MainActivity)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyNavigationExtras(intent)
        handleDeepLink(intent)
    }

    override fun onPause() {
        ClipboardMonitor.onBackground()
        super.onPause()
    }

    private fun applyNavigationExtras(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(EXTRA_OPEN_PARSE, false)) {
            openParseNonce++
        }
        val openProfile = intent.getBooleanExtra(EXTRA_OPEN_PROFILE, false)
        val demoProfile = intent.getBooleanExtra(EXTRA_DEMO_PROFILE, false)
        if (demoProfile) {
            com.clipdown.app.ui.profile.ProfileCenter.injectDemo()
        }
        if (openProfile || demoProfile) {
            openProfileNonce++
        }
    }

    /**
     * 处理来自外部浏览器书签脚本 (Bookmarklet) 的 DeepLink Cookie 回传。
     * 协议格式：clipdown://cookie?platform=instagram&data=<cookie>
     *
     * 注意：Uri.getQueryParameter 已完成一次 URL 解码，绝不能再调用 URLDecoder.decode，
     * 否则 sessionid 中的 `%3A` 与 `+` 会被二次破坏。
     */
    private fun handleDeepLink(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme?.lowercase() != "clipdown") return
        val host = uri.host?.lowercase() ?: return

        if (host == "pair") {
            startActivity(Intent(this, com.clipdown.app.sync.PairScanActivity::class.java).apply {
                putExtra(com.clipdown.app.sync.PairScanActivity.EXTRA_PAYLOAD, uri.toString())
            })
            return
        }

        if (host != "cookie" && host != "import-cookie") return

        val platformStr = uri.getQueryParameter("platform") ?: "instagram"
        val rawCookie = uri.getQueryParameter("data")
            ?: uri.getQueryParameter("cookie")
            ?: return

        val targetPlatform = Platform.entries.firstOrNull {
            it.id.equals(platformStr, ignoreCase = true) || it.displayName.equals(platformStr, ignoreCase = true)
        } ?: Platform.INSTAGRAM

        val cleanCookie = CookieStore.sanitize(rawCookie)

        if (CookieStore.isValidSessionCookie(targetPlatform, cleanCookie)) {
            pendingCookieImport = targetPlatform to cleanCookie
        } else {
            val tokenName = when (targetPlatform) {
                Platform.INSTAGRAM -> "sessionid"
                Platform.XIAOHONGSHU -> "web_session"
                Platform.X -> "auth_token"
                Platform.YOUTUBE -> "SAPISID / LOGIN_INFO"
                Platform.FACEBOOK -> "c_user 与 xs"
                else -> "核心鉴权令牌"
            }
            Toast.makeText(
                this,
                "导入失败：未能检测到有效登录态（缺少 $tokenName）。\n请确认已在手机浏览器中登录账号，再运行书签脚本！",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    companion object {
        const val EXTRA_OPEN_PARSE = "extra_open_parse"

        /** 直接进入博主主页页（气泡「打开主页」与演示入口共用） */
        const val EXTRA_OPEN_PROFILE = "extra_open_profile"

        /** 演示用：注入主页演示数据并直接进入主页页（版式走查） */
        const val EXTRA_DEMO_PROFILE = "demo_profile"

        fun intent(
            context: Context,
            openParse: Boolean = false,
            openProfile: Boolean = false
        ): Intent =
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_OPEN_PARSE, openParse)
                .putExtra(EXTRA_OPEN_PROFILE, openProfile)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}

/**
 * 悬浮球权限智能引导弹窗：
 * 当用户清理缓存/数据后导致权限失效或服务终止时，启动时温和弹窗指引开启，点击直接跳系统设置，返回后自动启动悬浮球。
 */
@Composable
private fun FloatPermissionGuidanceDialog() {
    val context = LocalContext.current
    val settings = remember { SettingsRepository(context) }
    val floatEnabled by settings.floatEnabled.collectAsStateWithLifecycle(initialValue = true)
    var dismissed by rememberSaveable { mutableStateOf(false) }
    var hasPermission by remember { mutableStateOf(FloatingWindowService.hasPermission(context)) }

    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasPermission = FloatingWindowService.hasPermission(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (floatEnabled && !hasPermission && !dismissed) {
        AlertDialog(
            shape = RectangleShape,
            onDismissRequest = { dismissed = true },
            title = {
                Text("恢复屏幕悬浮球", style = MaterialTheme.typography.titleMedium)
            },
            text = {
                Text(
                    "检测到「悬浮窗权限」尚未开启（清理应用缓存/数据或系统重置后可能需要重新授权）。\n\n开启权限后悬浮球将自动恢复常驻桌面，复制链接即可在任意应用上一键识别下载。",
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                TextButton(
                    shape = RectangleShape,
                    onClick = {
                        dismissed = true
                        context.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                android.net.Uri.parse("package:${context.packageName}")
                            )
                        )
                    }
                ) {
                    Text("前往开启权限", color = MaterialTheme.colorScheme.primary)
                }
            },
            dismissButton = {
                TextButton(
                    shape = RectangleShape,
                    onClick = { dismissed = true }
                ) {
                    Text("暂不需要")
                }
            }
        )
    }
}
