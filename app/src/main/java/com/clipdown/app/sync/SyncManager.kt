package com.clipdown.app.sync

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 跨端同步管理器单例。
 *
 * 负责本地 [SyncServer] 服务的启动/停止控制、局域网 IP 检测与网络变更自动刷新、
 * 加密级 6 位配对码（PIN）与一次性挑战码（Option B）管理、前台保活服务联动与连接状态监听。
 */
object SyncManager {

    private const val TAG = "SyncManager"
    private const val PREFS_NAME = "clipdown_sync_prefs"
    private const val KEY_PIN = "sync_pin"
    private const val KEY_PORT = "sync_port"
    private const val KEY_AUTO_START = "sync_auto_start"
    private const val KEY_SCAN_CONFIRMED = "sync_scan_confirmed"
    private const val CHALLENGE_TTL_MS = 5 * 60_000L

    const val DEFAULT_PORT = 8765

    private data class PendingChallenge(
        val token: String,
        val expiresAtMs: Long
    )

    private val secureRandom = SecureRandom()
    private val initLock = Any()
    private val serverLock = Any()
    private val challengeLock = Any()

    @Volatile
    private var initialized = false

    @Volatile
    private var server: SyncServer? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var networkCallbackRegistered = false

    private var pendingChallenge: PendingChallenge? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bindExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "clipdown-sync-io").apply { isDaemon = true }
    }

    private val _isServerRunning = MutableStateFlow(false)
    val isServerRunning: StateFlow<Boolean> = _isServerRunning.asStateFlow()

    private val _localIp = MutableStateFlow<String?>(null)
    val localIp: StateFlow<String?> = _localIp.asStateFlow()

    private val _port = MutableStateFlow(DEFAULT_PORT)
    val port: StateFlow<Int> = _port.asStateFlow()

    private val _pairingPin = MutableStateFlow("000000")
    val pairingPin: StateFlow<String> = _pairingPin.asStateFlow()

    private val _lastSyncTime = MutableStateFlow(0L)
    val lastSyncTime: StateFlow<Long> = _lastSyncTime.asStateFlow()

    private val _isScanConfirmed = MutableStateFlow(false)
    val isScanConfirmed: StateFlow<Boolean> = _isScanConfirmed.asStateFlow()

    private val _pairedComputer = MutableStateFlow<String?>(null)
    val pairedComputer: StateFlow<String?> = _pairedComputer.asStateFlow()

    fun init(context: Context) {
        val app = context.applicationContext
        val shouldAutoStart: Boolean
        synchronized(initLock) {
            appContext = app
            if (initialized) {
                refreshIpAsync()
                return
            }
            initialized = true
            val sp = getPrefs(app)
            var pin = sp.getString(KEY_PIN, null)
            if (pin.isNullOrBlank() || !pin.matches(Regex("\\d{6}"))) {
                pin = generatePin()
                sp.edit().putString(KEY_PIN, pin).apply()
            }
            _pairingPin.value = pin
            _isScanConfirmed.value = sp.getBoolean(KEY_SCAN_CONFIRMED, false)
            _port.value = sp.getInt(KEY_PORT, DEFAULT_PORT)
            shouldAutoStart = sp.getBoolean(KEY_AUTO_START, false)
        }

        registerNetworkCallback(app)
        refreshIpAsync()

        if (shouldAutoStart) {
            scope.launch { startServerInternal() }
        }
    }

    fun refreshIp() {
        if (isMainThread()) {
            refreshIpAsync()
        } else {
            _localIp.value = NetworkUtil.getLocalIpAddress(appContext)
        }
    }

    fun refreshIpAsync() {
        scope.launch {
            _localIp.value = NetworkUtil.getLocalIpAddress(appContext)
        }
    }

    suspend fun refreshIpSuspend(): String? = withContext(Dispatchers.IO) {
        NetworkUtil.getLocalIpAddress(appContext).also { _localIp.value = it }
    }

    fun startServer(): Boolean {
        if (appContext == null) return false
        return if (isMainThread()) {
            runCatching {
                CompletableFuture.supplyAsync({ startServerInternal() }, bindExecutor)
                    .get(3, TimeUnit.SECONDS)
            }.onFailure { err ->
                runCatching { Log.e(TAG, "Failed to start SyncServer off main thread", err) }
            }.getOrDefault(false)
        } else {
            startServerInternal()
        }
    }

    suspend fun startServerAsync(): Boolean = withContext(Dispatchers.IO) {
        startServerInternal()
    }

    private fun startServerInternal(): Boolean {
        val ctx = appContext ?: return false
        val ip = NetworkUtil.getLocalIpAddress(ctx)
        _localIp.value = ip

        val running = synchronized(serverLock) {
            val existing = server
            if (existing?.isRunning == true) {
                _isServerRunning.value = true
                return@synchronized true
            }

            val s = SyncServer(
                context = ctx,
                port = _port.value,
                pinProvider = { _pairingPin.value }
            )
            s.start()
            if (s.isRunning) {
                server = s
                _isServerRunning.value = true
                true
            } else {
                server = null
                _isServerRunning.value = false
                false
            }
        }

        if (running) {
            getPrefs(ctx).edit().putBoolean(KEY_AUTO_START, true).apply()
            SyncForegroundService.start(ctx)
        }
        runCatching {
            Log.i(TAG, "SyncServer start result=$running, IP=${_localIp.value}:${_port.value}")
        }
        return running
    }

    fun stopServer() {
        synchronized(serverLock) {
            server?.close()
            server = null
            _isServerRunning.value = false
        }
        _pairedComputer.value = null
        clearPendingChallenge()
        appContext?.let { ctx ->
            getPrefs(ctx).edit().putBoolean(KEY_AUTO_START, false).apply()
            SyncForegroundService.stop(ctx)
        }
        runCatching { Log.i(TAG, "SyncServer stopped") }
    }

    fun toggleServer(): Boolean {
        return if (_isServerRunning.value) {
            stopServer()
            false
        } else {
            startServer()
        }
    }

    fun regeneratePin(): String {
        val newPin = generatePin()
        _pairingPin.value = newPin
        clearPendingChallenge()
        appContext?.let {
            getPrefs(it).edit().putString(KEY_PIN, newPin).putBoolean(KEY_SCAN_CONFIRMED, false).apply()
        }
        _isScanConfirmed.value = false
        _pairedComputer.value = null
        return newPin
    }

    fun registerPairChallenge(token: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val clean = token.trim()
        if (!PairPayload.isValidChallenge(clean)) return false
        synchronized(challengeLock) {
            pendingChallenge = PendingChallenge(
                token = clean,
                expiresAtMs = nowMs + CHALLENGE_TTL_MS
            )
        }
        return true
    }

    fun consumePairChallenge(token: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val clean = token.trim()
        if (clean.isEmpty()) return false
        val matched = synchronized(challengeLock) {
            val current = pendingChallenge ?: return false
            if (nowMs > current.expiresAtMs) {
                pendingChallenge = null
                return false
            }
            val eq = MessageDigest.isEqual(
                current.token.toByteArray(Charsets.UTF_8),
                clean.toByteArray(Charsets.UTF_8)
            )
            if (eq) {
                pendingChallenge = null
            }
            eq
        }
        if (matched) {
            _isScanConfirmed.value = true
            appContext?.let {
                getPrefs(it).edit().putBoolean(KEY_SCAN_CONFIRMED, true).apply()
            }
        }
        return matched
    }

    fun clearPendingChallenge() {
        synchronized(challengeLock) {
            pendingChallenge = null
        }
    }

    fun confirmScannedComputer() {
        _isScanConfirmed.value = true
        appContext?.let { getPrefs(it).edit().putBoolean(KEY_SCAN_CONFIRMED, true).apply() }
    }

    fun markComputerConnected(address: String) {
        _pairedComputer.value = address.ifBlank { "已连接电脑" }
        _lastSyncTime.value = System.currentTimeMillis()
    }

    fun recordSyncActivity(address: String? = null) {
        _lastSyncTime.value = System.currentTimeMillis()
        if (!address.isNullOrBlank()) {
            _pairedComputer.value = address
        }
    }

    fun getConnectUrl(): String {
        val ip = _localIp.value ?: "127.0.0.1"
        return "http://$ip:${_port.value}"
    }

    private fun registerNetworkCallback(context: Context) {
        if (networkCallbackRegistered) return
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = refreshIpAsync()
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = refreshIpAsync()
                override fun onLost(network: Network) = refreshIpAsync()
            })
            networkCallbackRegistered = true
        }
    }

    private fun isMainThread(): Boolean =
        runCatching {
            val main = Looper.getMainLooper()
            main != null && Looper.myLooper() == main
        }.getOrDefault(false)

    private fun generatePin(): String {
        return String.format(Locale.US, "%06d", secureRandom.nextInt(1_000_000))
    }

    private fun getPrefs(context: Context): SharedPreferences {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}
