package com.clipdown.app.sync

import android.content.Context
import android.os.Build
import android.util.Log
import com.clipdown.app.BuildConfig
import com.clipdown.app.clip.LinkCenter
import com.clipdown.app.clip.LinkSource
import com.clipdown.app.data.CookieStore
import com.clipdown.downloader.DownloadController
import com.clipdown.downloader.model.DownloadStatus
import com.clipdown.downloader.model.TaskEntity
import com.clipdown.downloader.model.TaskKind
import com.clipdown.parser.model.Platform
import com.clipdown.parser.parsers.IgRiskGuard
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * 轻量级嵌入式局域网同步服务器。
 *
 * 基于标准 Java ServerSocket + Kotlin 协程实现，零外部重型依赖：
 * 1. 字节精确的 HTTP/1.1 解析（先按字节读请求头与 Content-Length，避免 UTF-8 多字节卡死）；
 * 2. 限流、防暴力破解、严格 Origin 校验与 Chrome/Edge Private Network Access (PNA) 支持；
 * 3. 支持 Option B 一次性挑战码配对 (`POST /api/pair/claim`)、Cookie 共享、记录合并同步与推送下载。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncServer(
    private val context: Context?,
    val port: Int = 8765,
    private val pinProvider: () -> String,
    private val deviceNameProvider: () -> String = {
        "${Build.BRAND.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
    },
    private val appVersionProvider: () -> String = { BuildConfig.VERSION_NAME },
    private val challengeConsumer: (String) -> Boolean = { SyncManager.consumePairChallenge(it) },
    private val onComputerConnected: (String) -> Unit = { SyncManager.markComputerConnected(it) },
    private val onSyncActivity: (String) -> Unit = { SyncManager.recordSyncActivity(it) },
    private val cookieSaver: (String, String) -> Boolean = { platId, cookie ->
        defaultSaveCookie(context, platId, cookie)
    },
    private val cookiePresenceProvider: () -> Map<String, Boolean> = {
        defaultCookiePresence(context)
    },
    private val tasksGetter: () -> List<TaskEntity> = {
        runCatching { DownloadController.repository().tasks.value }.getOrDefault(emptyList())
    },
    private val tasksMerger: (List<TaskEntity>) -> Int = { records ->
        DownloadController.repository().mergeSyncedRecords(records)
    },
    private val linkSubmitter: (String) -> String? = { url ->
        LinkCenter.submit(url, LinkSource.PC_SYNC, force = true)?.platform?.displayName
    },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val logger: (String, Throwable?) -> Unit = { msg, err ->
        runCatching {
            if (err != null) Log.w("SyncServer", msg, err) else Log.i("SyncServer", msg)
        }
    }
) {

    private class HttpParseException(
        val statusCode: Int,
        val statusText: String,
        override val message: String
    ) : RuntimeException(message)

    private class PinRateState {
        var failures: Int = 0
        var lockedUntilMs: Long = 0L
    }

    private data class CorsContext(
        val allowedOrigin: String?,
        val allowPrivateNetwork: Boolean
    )

    private val lifecycleLock = Any()
    private var serverSocket: ServerSocket? = null
    private val clientDispatcher = Dispatchers.IO.limitedParallelism(MAX_CONCURRENT_CLIENTS)
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        logger("Uncaught SyncServer coroutine error: ${throwable.message}", throwable)
    }
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private var acceptJob: Job? = null

    private val pinRateByIp = ConcurrentHashMap<String, PinRateState>()
    private val claimRateByIp = ConcurrentHashMap<String, ArrayDeque<Long>>()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    val boundPort: Int
        get() = serverSocket?.localPort ?: port

    fun start() {
        synchronized(lifecycleLock) {
            if (serverSocket != null) return
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress("0.0.0.0", port))
                }
                serverSocket = ss
                logger("ClipDown LAN SyncServer started on port ${ss.localPort}", null)
                acceptJob = serverScope.launch {
                    while (isActive) {
                        val socket = try {
                            serverSocket?.accept() ?: break
                        } catch (e: Exception) {
                            if (!isActive) break
                            logger("Accept failed: ${e.message}", null)
                            continue
                        }
                        // 直接在 SupervisorJob 作用域下以受限并发派发，单个客户端异常绝不取消 acceptJob
                        serverScope.launch(clientDispatcher) {
                            handleClientSafe(socket)
                        }
                    }
                }
            } catch (e: Exception) {
                logger("Failed to start SyncServer on port $port: ${e.message}", e)
                close()
            }
        }
    }

    fun close() {
        synchronized(lifecycleLock) {
            acceptJob?.cancel()
            acceptJob = null
            runCatching { serverSocket?.close() }
            serverSocket = null
        }
        serverScope.cancel()
        logger("SyncServer stopped", null)
    }

    val isRunning: Boolean
        get() = serverSocket != null && serverSocket?.isClosed == false

    private fun handleClientSafe(socket: Socket) {
        try {
            handleClient(socket)
        } catch (e: HttpParseException) {
            runCatching {
                sendJson(
                    socket.getOutputStream(),
                    e.statusCode,
                    e.statusText,
                    json.encodeToString(SyncApiResponse(success = false, message = e.message)),
                    CorsContext(allowedOrigin = null, allowPrivateNetwork = false)
                )
            }
        } catch (t: Throwable) {
            logger("Client connection error: ${t.message}", null)
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.soTimeout = SOCKET_TIMEOUT_MS
        val input = BufferedInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        val remoteIp = socket.inetAddress?.hostAddress.orEmpty().ifBlank { "unknown" }

        val headerBytesCounter = IntArray(1)
        val requestLine = readHeaderLine(input, headerBytesCounter) ?: return
        val parts = requestLine.trim().split(Regex("\\s+"))
        if (parts.size < 2) {
            throw HttpParseException(400, "Bad Request", "请求行格式无效")
        }
        val method = parts[0].uppercase()
        val rawPath = parts[1]

        // 按字节解析请求头（限制头数量与总字节数，防 OOM）
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readHeaderLine(input, headerBytesCounter) ?: break
            if (line.isEmpty()) break
            if (headers.size >= MAX_HEADER_COUNT) {
                throw HttpParseException(431, "Request Header Fields Too Large", "请求头数量超过限制")
            }
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                headers[key] = value
            }
        }

        // 严格校验 Origin：仅允许浏览器扩展来源（chrome-extension:// / edge-extension://）或无 Origin 直连
        val rawOrigin = headers["origin"]?.trim()
        val allowedOrigin = when {
            rawOrigin.isNullOrEmpty() -> null
            isAllowedExtensionOrigin(rawOrigin) -> rawOrigin
            else -> {
                sendJson(
                    output,
                    403,
                    "Forbidden",
                    json.encodeToString(SyncApiResponse(success = false, message = "拒绝来自未授权来源的访问")),
                    CorsContext(allowedOrigin = null, allowPrivateNetwork = false)
                )
                return
            }
        }
        val requestPna = headers["access-control-request-private-network"].equals("true", ignoreCase = true)
        val cors = CorsContext(
            allowedOrigin = allowedOrigin,
            allowPrivateNetwork = requestPna || allowedOrigin != null
        )

        // 处理 CORS / PNA 预检请求
        if (method == "OPTIONS") {
            sendOptions(output, cors)
            return
        }

        // 解析 Path 与 Query（对非法 % 编码返回 HTTP 400 而非崩服）
        val pathParts = rawPath.split("?", limit = 2)
        val path = pathParts[0]
        if (pathParts.size > 1 && pathParts[1].isNotEmpty()) {
            val queryOk = runCatching {
                pathParts[1].split("&").forEach { pair ->
                    val kv = pair.split("=", limit = 2)
                    URLDecoder.decode(kv[0], "UTF-8")
                    if (kv.size > 1) URLDecoder.decode(kv[1], "UTF-8")
                }
            }.isSuccess
            if (!queryOk) {
                sendJson(
                    output,
                    400,
                    "Bad Request",
                    json.encodeToString(SyncApiResponse(success = false, message = "URL 查询参数编码非法")),
                    cors
                )
                return
            }
        }

        // 在分配任何 Body 缓冲区前先校验 Content-Length 上下界
        val isChunked = headers["transfer-encoding"]?.lowercase()?.contains("chunked") == true
        val contentLength = if (!isChunked && headers.containsKey("content-length")) {
            val parsed = headers["content-length"]?.trim()?.toLongOrNull()
            if (parsed == null || parsed < 0L) {
                sendJson(
                    output,
                    400,
                    "Bad Request",
                    json.encodeToString(SyncApiResponse(success = false, message = "无效的 Content-Length")),
                    cors
                )
                return
            }
            if (parsed > MAX_BODY_BYTES) {
                sendJson(
                    output,
                    413,
                    "Payload Too Large",
                    json.encodeToString(SyncApiResponse(success = false, message = "请求体超过 2MB 限制")),
                    cors
                )
                return
            }
            parsed.toInt()
        } else {
            0
        }

        // 路由 1：探活与状态检测（无 PIN 时脱敏，带 PIN 时校验且计入防暴破限流）
        if (path == "/api/status" && method == "GET") {
            val clientPin = headers["x-clipdown-pin"]?.trim().orEmpty()
            if (clientPin.isEmpty()) {
                handleStatus(output, paired = false, cors = cors)
                return
            }
            if (isPinLocked(remoteIp)) {
                sendJson(
                    output,
                    429,
                    "Too Many Requests",
                    json.encodeToString(SyncApiResponse(success = false, message = "PIN 尝试次数过多，请 60 秒后重试")),
                    cors
                )
                return
            }
            val expectedPin = pinProvider()
            if (expectedPin.isNotBlank() && constantTimeEquals(clientPin, expectedPin)) {
                clearPinFailures(remoteIp)
                onComputerConnected(remoteIp)
                handleStatus(output, paired = true, cors = cors)
            } else {
                val lockedNow = recordPinFailure(remoteIp)
                if (lockedNow) {
                    sendJson(
                        output,
                        429,
                        "Too Many Requests",
                        json.encodeToString(SyncApiResponse(success = false, message = "PIN 尝试次数过多，请 60 秒后重试")),
                        cors
                    )
                } else {
                    handleStatus(output, paired = false, cors = cors)
                }
            }
            return
        }

        // 路由 2：Option B 一次性挑战码认领（免 PIN，但按 IP 严格限流 60次/分钟）
        if (path == "/api/pair/claim" && method == "POST") {
            if (!allowClaimRequest(remoteIp)) {
                sendJson(
                    output,
                    429,
                    "Too Many Requests",
                    json.encodeToString(
                        SyncPairClaimResponse(
                            success = false,
                            pending = false,
                            message = "配对轮询过于频繁，请稍后重试"
                        )
                    ),
                    cors
                )
                return
            }
            val body = readBodyUtf8(input, isChunked, contentLength)
            handlePairClaim(output, body, remoteIp, cors)
            return
        }

        // 其余全部受保护接口：先校验 X-ClipDown-Pin（不接受 ?pin= 查询参数）再读取 Body
        if (isPinLocked(remoteIp)) {
            sendJson(
                output,
                429,
                "Too Many Requests",
                json.encodeToString(SyncApiResponse(success = false, message = "PIN 尝试次数过多，请 60 秒后重试")),
                cors
            )
            return
        }
        val clientPin = headers["x-clipdown-pin"]?.trim().orEmpty()
        val expectedPin = pinProvider()
        val pinValid = clientPin.isNotEmpty() && expectedPin.isNotBlank() && constantTimeEquals(clientPin, expectedPin)
        if (!pinValid) {
            val lockedNow = recordPinFailure(remoteIp)
            if (lockedNow) {
                sendJson(
                    output,
                    429,
                    "Too Many Requests",
                    json.encodeToString(SyncApiResponse(success = false, message = "PIN 尝试次数过多，请 60 秒后重试")),
                    cors
                )
            } else {
                sendJson(
                    output,
                    401,
                    "Unauthorized",
                    json.encodeToString(SyncApiResponse(success = false, message = "配对 PIN 码错误或未提供")),
                    cors
                )
            }
            return
        }

        clearPinFailures(remoteIp)
        onSyncActivity(remoteIp)

        val body = if (method == "POST") readBodyUtf8(input, isChunked, contentLength) else ""

        when {
            path == "/api/cookies" && method == "GET" -> handleGetCookies(output, cors)
            path == "/api/cookies" && method == "POST" -> handlePostCookies(output, body, cors)
            path == "/api/tasks" && method == "GET" -> handleGetTasks(output, cors)
            path == "/api/tasks" && method == "POST" -> handlePostTasks(output, body, cors)
            path == "/api/enqueue" && method == "POST" -> handleEnqueue(output, body, cors)
            path == "/api/enqueue_batch" && method == "POST" -> handleEnqueueBatch(output, body, cors)
            else -> sendJson(
                output,
                404,
                "Not Found",
                json.encodeToString(SyncApiResponse(success = false, message = "未找到接口: $path")),
                cors
            )
        }
    }

    private fun readHeaderLine(input: BufferedInputStream, totalBytesCounter: IntArray): String? {
        val baos = ByteArrayOutputStream(64)
        var readAny = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (readAny) baos.toString(Charsets.ISO_8859_1.name()) else null
            }
            readAny = true
            totalBytesCounter[0]++
            if (totalBytesCounter[0] > MAX_HEADER_BYTES) {
                throw HttpParseException(431, "Request Header Fields Too Large", "请求头超过 16KB 限制")
            }
            if (b == '\n'.code) {
                break
            }
            if (b != '\r'.code) {
                baos.write(b)
            }
        }
        return baos.toString(Charsets.ISO_8859_1.name())
    }

    private fun readBodyUtf8(input: BufferedInputStream, isChunked: Boolean, contentLength: Int): String {
        val bytes = if (isChunked) {
            readChunkedBody(input)
        } else if (contentLength > 0) {
            readExactBytes(input, contentLength)
        } else {
            return ""
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun readExactBytes(input: InputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buf, offset, length - offset)
            if (read == -1) break
            offset += read
        }
        return if (offset == length) buf else buf.copyOf(offset)
    }

    private fun readChunkedBody(input: BufferedInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val lineCounter = IntArray(1)
        while (true) {
            lineCounter[0] = 0
            val sizeLine = readHeaderLine(input, lineCounter)?.substringBefore(';')?.trim()
                ?: throw HttpParseException(400, "Bad Request", "分块编码不完整")
            val chunkSize = sizeLine.toIntOrNull(16)
                ?: throw HttpParseException(400, "Bad Request", "无效的分块大小")
            if (chunkSize < 0) {
                throw HttpParseException(400, "Bad Request", "无效的分块大小")
            }
            if (chunkSize == 0) {
                // 消耗尾部 CRLF
                readHeaderLine(input, IntArray(1))
                break
            }
            if (out.size() + chunkSize > MAX_BODY_BYTES) {
                throw HttpParseException(413, "Payload Too Large", "请求体超过 2MB 限制")
            }
            val chunk = readExactBytes(input, chunkSize)
            if (chunk.size != chunkSize) {
                throw HttpParseException(400, "Bad Request", "分块数据截断")
            }
            out.write(chunk)
            // 消耗块尾 CRLF
            readHeaderLine(input, IntArray(1))
        }
        return out.toByteArray()
    }

    private fun handleStatus(output: OutputStream, paired: Boolean, cors: CorsContext) {
        val resp = if (paired) {
            val platformsWithCookies = cookiePresenceProvider()
                .filterValues { it }
                .keys
                .toList()
            val taskCount = runCatching { tasksGetter().size }.getOrDefault(0)
            SyncStatusResponse(
                deviceName = deviceNameProvider(),
                appVersion = appVersionProvider(),
                port = boundPort,
                paired = true,
                taskCount = taskCount,
                loggedInPlatforms = platformsWithCookies
            )
        } else {
            SyncStatusResponse(
                deviceName = "ClipDown",
                appVersion = appVersionProvider(),
                port = boundPort,
                paired = false,
                taskCount = 0,
                loggedInPlatforms = emptyList()
            )
        }
        sendJson(output, 200, "OK", json.encodeToString(resp), cors)
    }

    private fun handlePairClaim(output: OutputStream, body: String, remoteIp: String, cors: CorsContext) {
        if (body.isBlank()) {
            sendJson(
                output,
                400,
                "Bad Request",
                json.encodeToString(
                    SyncPairClaimResponse(success = false, pending = false, message = "请求体为空")
                ),
                cors
            )
            return
        }

        val req = runCatching { json.decodeFromString<SyncPairClaimRequest>(body) }.getOrNull()
        val challenge = req?.challenge?.trim().orEmpty()
        if (!PairPayload.isValidChallenge(challenge)) {
            sendJson(
                output,
                400,
                "Bad Request",
                json.encodeToString(
                    SyncPairClaimResponse(success = false, pending = false, message = "无效的配对挑战码")
                ),
                cors
            )
            return
        }

        if (challengeConsumer(challenge)) {
            onComputerConnected(remoteIp)
            sendJson(
                output,
                200,
                "OK",
                json.encodeToString(
                    SyncPairClaimResponse(
                        success = true,
                        pending = false,
                        message = "配对成功",
                        pin = pinProvider(),
                        deviceName = deviceNameProvider(),
                        appVersion = appVersionProvider(),
                        port = boundPort
                    )
                ),
                cors
            )
        } else {
            sendJson(
                output,
                202,
                "Accepted",
                json.encodeToString(
                    SyncPairClaimResponse(
                        success = false,
                        pending = true,
                        message = "等待手机扫码确认"
                    )
                ),
                cors
            )
        }
    }

    private fun handleGetCookies(output: OutputStream, cors: CorsContext) {
        sendJson(output, 200, "OK", json.encodeToString(cookiePresenceProvider()), cors)
    }

    private fun handlePostCookies(output: OutputStream, body: String, cors: CorsContext) {
        if (body.isBlank()) {
            sendJson(
                output,
                400,
                "Bad Request",
                json.encodeToString(SyncApiResponse(success = false, message = "请求体为空")),
                cors
            )
            return
        }

        var savedCount = 0
        val savedPlatforms = mutableListOf<String>()

        try {
            val rootObj = json.decodeFromString<JsonObject>(body)
            if (rootObj.containsKey("cookies")) {
                val cookiesObj = rootObj["cookies"] as? JsonObject
                cookiesObj?.forEach { (platId, cookieElem) ->
                    val cookieStr = cookieElem.jsonPrimitive.content
                    if (!containsForbiddenControlChars(cookieStr) && cookieSaver(platId, cookieStr)) {
                        savedCount++
                        savedPlatforms.add(platId)
                    }
                }
            } else if (rootObj.containsKey("platform") && rootObj.containsKey("cookie")) {
                val platId = rootObj["platform"]?.jsonPrimitive?.content ?: ""
                val cookieStr = rootObj["cookie"]?.jsonPrimitive?.content ?: ""
                if (!containsForbiddenControlChars(cookieStr) && cookieSaver(platId, cookieStr)) {
                    savedCount++
                    savedPlatforms.add(platId)
                }
            }
        } catch (e: Exception) {
            logger("Parse cookie request failed: ${e.message}", null)
            sendJson(
                output,
                400,
                "Bad Request",
                json.encodeToString(SyncApiResponse(success = false, message = "解析 Cookie 数据失败: ${e.message}")),
                cors
            )
            return
        }

        if (savedCount > 0) {
            sendJson(
                output,
                200,
                "OK",
                json.encodeToString(
                    SyncApiResponse(
                        success = true,
                        message = "成功同步 $savedCount 个平台的登录态",
                        data = savedPlatforms.joinToString(",")
                    )
                ),
                cors
            )
        } else {
            sendJson(
                output,
                422,
                "Unprocessable Entity",
                json.encodeToString(
                    SyncApiResponse(
                        success = false,
                        message = "未能识别有效登录态 Cookie（缺少有效会话令牌或包含非法控制字符）"
                    )
                ),
                cors
            )
        }
    }

    private fun handleGetTasks(output: OutputStream, cors: CorsContext) {
        val tasks = runCatching { tasksGetter() }.getOrDefault(emptyList())
        val items = tasks.map { t ->
            SyncTaskItem(
                id = t.id,
                title = t.title,
                url = t.url,
                fileName = t.fileName,
                mimeType = t.mimeType,
                container = t.container,
                kind = t.kind.name,
                platformId = t.platformId,
                coverUrl = t.coverUrl,
                sourceUrl = t.sourceUrl,
                totalBytes = t.totalBytes,
                downloadedBytes = t.downloadedBytes,
                status = t.status.name,
                createdAt = t.createdAt,
                updatedAt = t.updatedAt
            )
        }
        val resp = SyncTasksResponse(total = items.size, tasks = items)
        sendJson(output, 200, "OK", json.encodeToString(resp), cors)
    }

    private fun handlePostTasks(output: OutputStream, body: String, cors: CorsContext) {
        if (body.isBlank()) {
            sendJson(
                output,
                400,
                "Bad Request",
                json.encodeToString(SyncApiResponse(success = false, message = "请求体为空")),
                cors
            )
            return
        }

        try {
            val req = json.decodeFromString<SyncTasksBatchRequest>(body)
            val now = clock()
            val converted = req.tasks.map { item ->
                TaskEntity(
                    id = item.id,
                    title = item.title,
                    url = item.url,
                    fileName = item.fileName,
                    mimeType = item.mimeType,
                    container = item.container,
                    kind = runCatching { TaskKind.valueOf(item.kind) }.getOrDefault(TaskKind.SINGLE),
                    platformId = item.platformId,
                    coverUrl = item.coverUrl,
                    sourceUrl = item.sourceUrl,
                    totalBytes = item.totalBytes,
                    downloadedBytes = item.downloadedBytes,
                    status = runCatching { DownloadStatus.valueOf(item.status) }.getOrDefault(DownloadStatus.COMPLETED),
                    createdAt = if (item.createdAt > 0) item.createdAt else now,
                    updatedAt = if (item.updatedAt > 0) item.updatedAt else now
                )
            }
            val merged = tasksMerger(converted)
            sendJson(
                output,
                200,
                "OK",
                json.encodeToString(
                    SyncApiResponse(success = true, message = "成功从电脑端同步导入 $merged 条下载记录")
                ),
                cors
            )
        } catch (e: Exception) {
            logger("Failed to import tasks: ${e.message}", e)
            sendJson(
                output,
                400,
                "Bad Request",
                json.encodeToString(SyncApiResponse(success = false, message = "导入任务记录失败: ${e.message}")),
                cors
            )
        }
    }

    private fun handleEnqueue(output: OutputStream, body: String, cors: CorsContext) {
        if (body.isBlank()) {
            sendJson(
                output,
                400,
                "Bad Request",
                json.encodeToString(SyncApiResponse(success = false, message = "请求体为空")),
                cors
            )
            return
        }

        try {
            val req = json.decodeFromString<SyncEnqueueRequest>(body)
            val url = req.url.trim()
            if (url.isBlank()) {
                sendJson(
                    output,
                    400,
                    "Bad Request",
                    json.encodeToString(SyncApiResponse(success = false, message = "下载 URL 为空")),
                    cors
                )
                return
            }
            val platformName = linkSubmitter(url)
            if (platformName != null) {
                sendJson(
                    output,
                    200,
                    "OK",
                    json.encodeToString(
                        SyncApiResponse(success = true, message = "已将链接推送到手机下载识别中枢: $platformName")
                    ),
                    cors
                )
            } else {
                sendJson(
                    output,
                    422,
                    "Unprocessable Entity",
                    json.encodeToString(
                        SyncApiResponse(success = false, message = "手机未能识别该链接或短时间内重复提交")
                    ),
                    cors
                )
            }
        } catch (e: Exception) {
            sendJson(
                output,
                400,
                "Bad Request",
                json.encodeToString(SyncApiResponse(success = false, message = "处理推送下载失败: ${e.message}")),
                cors
            )
        }
    }

    private fun handleEnqueueBatch(output: OutputStream, body: String, cors: CorsContext) {
        if (body.isBlank()) {
            sendJson(
                output,
                400,
                "Bad Request",
                json.encodeToString(SyncApiResponse(success = false, message = "请求体为空")),
                cors
            )
            return
        }

        try {
            val req = json.decodeFromString<SyncBatchEnqueueRequest>(body)
            val targets = mutableListOf<String>()
            targets.addAll(req.urls.map { it.trim() }.filter { it.isNotBlank() })
            targets.addAll(req.items.map { it.url.trim() }.filter { it.isNotBlank() })
            val distinctUrls = targets.distinct()

            if (distinctUrls.isEmpty()) {
                sendJson(
                    output,
                    400,
                    "Bad Request",
                    json.encodeToString(SyncApiResponse(success = false, message = "待下载链接列表为空")),
                    cors
                )
                return
            }

            var enqueued = 0
            distinctUrls.forEach { url ->
                if (linkSubmitter(url) != null) enqueued++
            }

            if (enqueued > 0) {
                sendJson(
                    output,
                    200,
                    "OK",
                    json.encodeToString(
                        SyncApiResponse(
                            success = true,
                            message = "成功接收并已将 $enqueued/${distinctUrls.size} 篇全页面作品加入手机下载队列"
                        )
                    ),
                    cors
                )
            } else {
                sendJson(
                    output,
                    422,
                    "Unprocessable Entity",
                    json.encodeToString(
                        SyncApiResponse(
                            success = false,
                            message = "未能将任何链接加入手机下载队列（链接不受支持或重复拦截）"
                        )
                    ),
                    cors
                )
            }
        } catch (e: Exception) {
            sendJson(
                output,
                400,
                "Bad Request",
                json.encodeToString(SyncApiResponse(success = false, message = "批量推送处理失败: ${e.message}")),
                cors
            )
        }
    }

    private fun isPinLocked(ip: String): Boolean {
        val state = pinRateByIp[ip] ?: return false
        val now = clock()
        synchronized(state) {
            if (state.lockedUntilMs > now) return true
            if (state.lockedUntilMs > 0L) {
                state.lockedUntilMs = 0L
                state.failures = 0
            }
            return false
        }
    }

    private fun recordPinFailure(ip: String): Boolean {
        if (pinRateByIp.size > MAX_TRACKED_IPS) {
            val now = clock()
            pinRateByIp.entries.removeIf { entry ->
                synchronized(entry.value) { entry.value.lockedUntilMs <= now && entry.value.failures == 0 }
            }
        }
        val state = pinRateByIp.computeIfAbsent(ip) { PinRateState() }
        val now = clock()
        synchronized(state) {
            if (state.lockedUntilMs > now) return true
            if (state.lockedUntilMs > 0L) {
                state.lockedUntilMs = 0L
                state.failures = 0
            }
            state.failures++
            if (state.failures >= PIN_MAX_FAILURES) {
                state.lockedUntilMs = now + PIN_LOCKOUT_MS
                state.failures = 0
                return true
            }
            return false
        }
    }

    private fun clearPinFailures(ip: String) {
        pinRateByIp.remove(ip)
    }

    private fun allowClaimRequest(ip: String): Boolean {
        val deque = claimRateByIp.computeIfAbsent(ip) { ArrayDeque() }
        val now = clock()
        val cutoff = now - CLAIM_WINDOW_MS
        synchronized(deque) {
            while (deque.isNotEmpty() && deque.peekFirst() < cutoff) {
                deque.removeFirst()
            }
            if (deque.size >= CLAIM_MAX_PER_MIN) return false
            deque.addLast(now)
            return true
        }
    }

    private fun isAllowedExtensionOrigin(origin: String): Boolean {
        if (origin.contains('\r') || origin.contains('\n') || origin.contains('\u0000')) return false
        return origin.startsWith("chrome-extension://", ignoreCase = true) ||
            origin.startsWith("edge-extension://", ignoreCase = true)
    }

    private fun containsForbiddenControlChars(value: String): Boolean {
        return value.any { it == '\r' || it == '\n' || it == '\u0000' }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )
    }

    private fun sendJson(
        out: OutputStream,
        statusCode: Int,
        statusText: String,
        bodyJson: String,
        cors: CorsContext
    ) {
        val bytes = bodyJson.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $statusCode $statusText\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            appendCorsHeaders(cors)
            append("Connection: close\r\n")
            append("\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun sendOptions(out: OutputStream, cors: CorsContext) {
        val header = buildString {
            append("HTTP/1.1 204 No Content\r\n")
            appendCorsHeaders(cors)
            append("Access-Control-Max-Age: 86400\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    private fun StringBuilder.appendCorsHeaders(cors: CorsContext) {
        if (cors.allowedOrigin != null) {
            append("Access-Control-Allow-Origin: ${cors.allowedOrigin}\r\n")
            append("Vary: Origin\r\n")
        }
        append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
        append("Access-Control-Allow-Headers: Content-Type, X-ClipDown-Pin\r\n")
        if (cors.allowPrivateNetwork) {
            append("Access-Control-Allow-Private-Network: true\r\n")
        }
    }

    companion object {
        const val MAX_HEADER_COUNT = 64
        const val MAX_HEADER_BYTES = 16 * 1024
        const val MAX_BODY_BYTES = 2 * 1024 * 1024
        const val PIN_MAX_FAILURES = 5
        const val PIN_LOCKOUT_MS = 60_000L
        const val CLAIM_MAX_PER_MIN = 60
        const val CLAIM_WINDOW_MS = 60_000L
        private const val MAX_CONCURRENT_CLIENTS = 8
        private const val MAX_TRACKED_IPS = 512
        private const val SOCKET_TIMEOUT_MS = 15_000

        private fun defaultCookiePresence(context: Context?): Map<String, Boolean> {
            val ctx = context ?: return emptyMap()
            return Platform.entries.filter { it != Platform.GENERIC }.associate { p ->
                p.id to CookieStore.has(ctx, p)
            }
        }

        private fun defaultSaveCookie(context: Context?, platId: String, cookie: String): Boolean {
            val ctx = context ?: return false
            if (cookie.isBlank() || cookie.any { it == '\r' || it == '\n' || it == '\u0000' }) return false
            val platform = Platform.entries.find { it.id.equals(platId, ignoreCase = true) }
                ?: Platform.entries.find { it.name.equals(platId, ignoreCase = true) }
                ?: return false
            if (!CookieStore.isValidSessionCookie(platform, cookie)) {
                return false
            }
            CookieStore.put(ctx, platform, cookie)
            if (platform == Platform.INSTAGRAM) {
                IgRiskGuard.reset()
            }
            return true
        }
    }
}
