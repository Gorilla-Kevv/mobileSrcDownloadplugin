package com.clipdown.app.sync

import android.Manifest
import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.launch

/**
 * 手机扫电脑：通过 WebViewAssetLoader 提供安全上下文（HTTPS），调用摄像头与离线 jsQR 扫描二维码。
 * 支持 Option B 挑战码配对（优先）与旧版 url+pin 配对确认。
 */
class PairScanActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private var handled = false
    private var launchedFromIntent = false

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            openScanner()
        } else {
            Toast.makeText(this, "需要相机权限才能扫描电脑二维码", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SyncManager.init(this)
        val incoming = intent?.getStringExtra(EXTRA_PAYLOAD) ?: intent?.dataString
        if (incoming != null) {
            launchedFromIntent = true
            handlePayload(incoming)
            return
        }
        permission.launch(Manifest.permission.CAMERA)
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface", "AddJavascriptInterface")
    private fun openScanner() {
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView = WebView(this)
        setContentView(webView)
        webView.settings.apply {
            javaScriptEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
        }
        webView.addJavascriptInterface(object {
            @JavascriptInterface
            fun onResult(text: String) {
                runOnUiThread { handlePayload(text) }
            }

            @JavascriptInterface
            fun onError(message: String) {
                runOnUiThread {
                    Toast.makeText(this@PairScanActivity, message, Toast.LENGTH_LONG).show()
                }
            }
        }, "ClipDownScanner")
        webView.addJavascriptInterface(object {
            @JavascriptInterface
            fun close() {
                runOnUiThread { finish() }
            }
        }, "AndroidClose")

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val hostMatches = request.origin?.host == ASSET_HOST
                    if (hostMatches && request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) {
                        request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                    } else {
                        request.deny()
                    }
                }
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)
        }
        onBackPressedDispatcher.addCallback(this) {
            stopWebViewScanner()
            finish()
        }
        webView.loadUrl("https://$ASSET_HOST/assets/qr-scanner.html")
    }

    private fun handlePayload(text: String) {
        if (handled) return
        val payload = PairPayload.parse(text)
        if (payload == null) {
            Toast.makeText(this, "这不是有效的 ClipDown 配对二维码", Toast.LENGTH_LONG).show()
            resumeOrFinishOnInvalid()
            return
        }

        // Option B（推荐）：电脑生成挑战码二维码，手机扫码注册后由电脑自动认领完成配对
        if (payload.isChallengePair) {
            handled = true
            lifecycleScope.launch {
                val started = SyncManager.startServerAsync()
                if (started && SyncManager.registerPairChallenge(payload.challenge)) {
                    Toast.makeText(
                        this@PairScanActivity,
                        "已扫码授权，电脑正在自动连接...",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(
                        this@PairScanActivity,
                        "局域网服务启动失败，请检查 Wi-Fi 后重试",
                        Toast.LENGTH_LONG
                    ).show()
                }
                finish()
            }
            return
        }

        // 兼容旧版：url + pin 核验
        handled = true
        lifecycleScope.launch {
            val ip = SyncManager.refreshIpSuspend()
            if (ip == null) {
                handled = false
                Toast.makeText(this@PairScanActivity, "未获取到手机地址，请连接 Wi-Fi 后重试", Toast.LENGTH_LONG).show()
                resumeOrFinishOnInvalid()
                return@launch
            }
            val actualUrl = "http://$ip:${SyncManager.port.value}"
            val mismatch = payload.mismatchReason(actualUrl, SyncManager.pairingPin.value)
            if (mismatch != null) {
                Toast.makeText(this@PairScanActivity, mismatch, Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }
            if (SyncManager.startServerAsync()) {
                SyncManager.confirmScannedComputer()
                Toast.makeText(this@PairScanActivity, "扫码确认成功，电脑正在连接本机", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this@PairScanActivity, "局域网服务启动失败", Toast.LENGTH_LONG).show()
            }
            finish()
        }
    }

    private fun resumeOrFinishOnInvalid() {
        if (launchedFromIntent || !::webView.isInitialized) {
            finish()
        } else {
            webView.evaluateJavascript("window.resumeClipDownScan && window.resumeClipDownScan()", null)
        }
    }

    private fun stopWebViewScanner() {
        if (::webView.isInitialized) {
            webView.evaluateJavascript("window.stopClipDownScan && window.stopClipDownScan()", null)
        }
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            stopWebViewScanner()
            webView.destroy()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PAYLOAD = "extra_pair_payload"
        private const val ASSET_HOST = "appassets.androidplatform.net"
    }
}
