package com.clipdown.app.sync

import android.Manifest
import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/** 手机扫电脑：真实摄像头 + 复用离线 jsQR，结果只用于确认当前手机地址与 PIN。 */
class PairScanActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private var handled = false

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) openScanner() else {
            Toast.makeText(this, "需要相机权限才能扫描电脑二维码", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SyncManager.init(this)
        val incoming = intent?.getStringExtra(EXTRA_PAYLOAD) ?: intent?.dataString
        if (incoming != null) {
            handlePayload(incoming)
            return
        }
        permission.launch(Manifest.permission.CAMERA)
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface", "AddJavascriptInterface")
    private fun openScanner() {
        webView = WebView(this)
        setContentView(webView)
        webView.settings.apply {
            javaScriptEnabled = true
            mediaPlaybackRequiresUserGesture = false
        }
        webView.addJavascriptInterface(object {
            @JavascriptInterface
            fun onResult(text: String) = handlePayload(text)

            @JavascriptInterface
            fun onError(message: String) {
                runOnUiThread { Toast.makeText(this@PairScanActivity, message, Toast.LENGTH_LONG).show() }
            }
        }, "ClipDownScanner")
        webView.addJavascriptInterface(object {
            @JavascriptInterface
            fun close() = runOnUiThread { finish() }
        }, "AndroidClose")
        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                if (request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                } else request.deny()
            }
        }
        webView.webViewClient = WebViewClient()
        onBackPressedDispatcher.addCallback(this) { webView.evaluateJavascript("window.stopClipDownScan&&window.stopClipDownScan()") {}; finish() }
        webView.loadUrl("file:///android_asset/qr-scanner.html")
    }

    private fun handlePayload(text: String) {
        if (handled) return
        val payload = PairPayload.parse(text)
        if (payload == null) {
            Toast.makeText(this, "这不是有效的 ClipDown 配对二维码", Toast.LENGTH_LONG).show()
            return
        }
        SyncManager.refreshIp()
        val ip = SyncManager.localIp.value
        if (ip == null) {
            Toast.makeText(this, "未获取到手机地址，请连接 Wi-Fi 后重试", Toast.LENGTH_LONG).show()
            return
        }
        val actualUrl = "http://$ip:${SyncManager.port.value}"
        val mismatch = payload.mismatchReason(actualUrl, SyncManager.pairingPin.value)
        if (mismatch != null) {
            Toast.makeText(this, mismatch, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        handled = true
        lifecycleScope.launch {
            if (SyncManager.startServer()) {
                SyncManager.confirmScannedComputer()
                Toast.makeText(this@PairScanActivity, "扫码确认成功，电脑正在连接本机", Toast.LENGTH_LONG).show()
            } else Toast.makeText(this@PairScanActivity, "局域网服务启动失败", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.evaluateJavascript("window.stopClipDownScan&&window.stopClipDownScan()") {}
            webView.destroy()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PAYLOAD = "extra_pair_payload"
    }
}

