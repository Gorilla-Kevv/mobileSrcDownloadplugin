package com.clipdown.app.sync

import com.clipdown.downloader.model.TaskEntity
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 真实回环 Socket 集成测试：验证字节级 UTF-8 解析、畸形请求防崩溃、2MB 上限防 OOM、
 * PNA + 严格扩展 Origin CORS、PIN 防暴破 429 锁定、Option B /api/pair/claim 及 422 语义。
 */
class SyncServerIntegrationTest {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    private val testPin = "654321"
    private val fakeClock = AtomicLong(10_000_000L)
    private val submittedLinks = mutableListOf<String>()
    private val mergedTasks = mutableListOf<TaskEntity>()
    private val cookieSaveCalls = AtomicInteger(0)
    private var acceptNextLink = true
    private var acceptNextCookie = true
    private var activeChallenge: String? = null
    private lateinit var server: SyncServer

    private data class RawHttpResponse(
        val statusCode: Int,
        val headers: Map<String, String>,
        val body: String
    )

    @Before
    fun setUp() {
        submittedLinks.clear()
        mergedTasks.clear()
        cookieSaveCalls.set(0)
        acceptNextLink = true
        acceptNextCookie = true
        activeChallenge = null
        fakeClock.set(10_000_000L)

        server = SyncServer(
            context = null,
            port = 0,
            pinProvider = { testPin },
            deviceNameProvider = { "Pixel 9" },
            appVersionProvider = { "1.1.40" },
            challengeConsumer = { token ->
                if (activeChallenge != null && activeChallenge == token) {
                    activeChallenge = null
                    true
                } else {
                    false
                }
            },
            onComputerConnected = {},
            onSyncActivity = {},
            cookieSaver = { _, cookie ->
                cookieSaveCalls.incrementAndGet()
                acceptNextCookie && cookie.contains("sessionid=valid")
            },
            cookiePresenceProvider = { mapOf("instagram" to true, "x" to false) },
            tasksGetter = { mergedTasks.toList() },
            tasksMerger = { records ->
                mergedTasks.addAll(records)
                records.size
            },
            linkSubmitter = { url ->
                if (acceptNextLink) {
                    submittedLinks.add(url)
                    "小红书"
                } else {
                    null
                }
            },
            clock = { fakeClock.get() },
            logger = { _, _ -> }
        )
        server.start()
        assertTrue("SyncServer failed to start", server.isRunning)
        assertTrue(server.boundPort > 0)
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun sendRaw(rawRequest: ByteArray): RawHttpResponse {
        Socket("127.0.0.1", server.boundPort).use { socket ->
            socket.soTimeout = 3_000
            val out = socket.getOutputStream()
            out.write(rawRequest)
            out.flush()

            val baos = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            val input = socket.getInputStream()
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                baos.write(buf, 0, read)
            }
            val raw = baos.toString(Charsets.UTF_8.name())
            val splitIdx = raw.indexOf("\r\n\r\n")
            assertTrue("Malformed HTTP response: $raw", splitIdx >= 0)
            val head = raw.substring(0, splitIdx)
            val body = raw.substring(splitIdx + 4)
            val lines = head.split("\r\n")
            val statusCode = lines[0].split(" ")[1].toInt()
            val headers = lines.drop(1).mapNotNull { line ->
                val colon = line.indexOf(':')
                if (colon <= 0) null else line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
            }.toMap()
            return RawHttpResponse(statusCode, headers, body)
        }
    }

    private fun request(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null
    ): RawHttpResponse {
        val bodyBytes = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val headerBuilder = StringBuilder()
        headerBuilder.append("$method $path HTTP/1.1\r\n")
        headerBuilder.append("Host: 127.0.0.1:${server.boundPort}\r\n")
        if (body != null) {
            headerBuilder.append("Content-Type: application/json; charset=utf-8\r\n")
            headerBuilder.append("Content-Length: ${bodyBytes.size}\r\n")
        }
        headers.forEach { (k, v) -> headerBuilder.append("$k: $v\r\n") }
        headerBuilder.append("\r\n")
        val baos = ByteArrayOutputStream()
        baos.write(headerBuilder.toString().toByteArray(Charsets.US_ASCII))
        baos.write(bodyBytes)
        return sendRaw(baos.toByteArray())
    }

    @Test
    fun `多字节中文 UTF-8 POST 请求按字节读取不卡死且内容无损`() {
        val payload = json.encodeToString(
            SyncBatchEnqueueRequest(
                items = listOf(
                    SyncBatchEnqueueItem(
                        url = "https://www.xiaohongshu.com/explore/abc123",
                        title = "小红书超清无水印图集测试_日本語_🎬"
                    )
                )
            )
        )
        val resp = request(
            method = "POST",
            path = "/api/enqueue_batch",
            headers = mapOf("X-ClipDown-Pin" to testPin),
            body = payload
        )
        assertEquals(200, resp.statusCode)
        val apiResp = json.decodeFromString<SyncApiResponse>(resp.body)
        assertTrue(apiResp.success)
        assertEquals(listOf("https://www.xiaohongshu.com/explore/abc123"), submittedLinks)

        val tasksPayload = json.encodeToString(
            SyncTasksBatchRequest(
                tasks = listOf(
                    SyncTaskItem(
                        id = "pc-1",
                        title = "电脑端中文视频标题：测试多字节编码",
                        url = "https://example.com/v.mp4",
                        fileName = "中文文件名.mp4",
                        platformId = "xiaohongshu"
                    )
                )
            )
        )
        val taskResp = request(
            method = "POST",
            path = "/api/tasks",
            headers = mapOf("X-ClipDown-Pin" to testPin),
            body = tasksPayload
        )
        assertEquals(200, taskResp.statusCode)
        assertEquals(1, mergedTasks.size)
        assertEquals("电脑端中文视频标题：测试多字节编码", mergedTasks[0].title)
    }

    @Test
    fun `畸形查询编码返回 400 且服务保持存活`() {
        val bad = request("GET", "/api/status?broken=%ZZ")
        assertEquals(400, bad.statusCode)

        val alive = request("GET", "/api/status")
        assertEquals(200, alive.statusCode)
        assertTrue(server.isRunning)
    }

    @Test
    fun `超大 Content-Length 在分配前直接返回 413 且服务保持存活`() {
        val hugeHeader = "POST /api/enqueue HTTP/1.1\r\n" +
            "Host: 127.0.0.1:${server.boundPort}\r\n" +
            "Content-Length: 1000000000\r\n" +
            "\r\n"
        val resp = sendRaw(hugeHeader.toByteArray(Charsets.US_ASCII))
        assertEquals(413, resp.statusCode)

        val alive = request("GET", "/api/status")
        assertEquals(200, alive.statusCode)
    }

    @Test
    fun `PNA 预检与扩展 Origin 白名单校验，拒绝恶意网站 Origin`() {
        val extOrigin = "chrome-extension://abcdefghijklmnopabcdefghijklmnop"
        val preflight = request(
            method = "OPTIONS",
            path = "/api/cookies",
            headers = mapOf(
                "Origin" to extOrigin,
                "Access-Control-Request-Method" to "POST",
                "Access-Control-Request-Private-Network" to "true"
            )
        )
        assertEquals(204, preflight.statusCode)
        assertEquals(extOrigin, preflight.headers["access-control-allow-origin"])
        assertEquals("Origin", preflight.headers["vary"])
        assertEquals("true", preflight.headers["access-control-allow-private-network"])
        val allowHeaders = preflight.headers["access-control-allow-headers"].orEmpty()
        assertTrue(allowHeaders.contains("X-ClipDown-Pin"))
        assertFalse(allowHeaders.contains("Authorization"))

        val evilOptions = request(
            method = "OPTIONS",
            path = "/api/status",
            headers = mapOf("Origin" to "https://evil.com")
        )
        assertEquals(403, evilOptions.statusCode)
        assertNull(evilOptions.headers["access-control-allow-origin"])

        val evilGet = request(
            method = "GET",
            path = "/api/status",
            headers = mapOf("Origin" to "https://evil.com")
        )
        assertEquals(403, evilGet.statusCode)
    }

    @Test
    fun `无 PIN 状态脱敏、拒绝查询参数传 PIN、连续 5 次错误触发 429 锁定`() {
        val unauthStatus = request("GET", "/api/status")
        assertEquals(200, unauthStatus.statusCode)
        val redacted = json.decodeFromString<SyncStatusResponse>(unauthStatus.body)
        assertEquals("ClipDown", redacted.deviceName)
        assertFalse(redacted.paired)
        assertEquals(0, redacted.taskCount)
        assertTrue(redacted.loggedInPlatforms.isEmpty())

        // 查询参数 ?pin= 不再被接受，必须使用 X-ClipDown-Pin 请求头
        val queryPinResp = request("GET", "/api/tasks?pin=$testPin")
        assertEquals(401, queryPinResp.statusCode)

        // 再失败 3 次（累计 4 次）仍返回 401，第 5 次触发 429 锁定
        repeat(3) {
            val r = request("GET", "/api/tasks", headers = mapOf("X-ClipDown-Pin" to "000000"))
            assertEquals(401, r.statusCode)
        }
        val fifth = request("GET", "/api/tasks", headers = mapOf("X-ClipDown-Pin" to "000000"))
        assertEquals(429, fifth.statusCode)

        // 锁定期间即使提供正确 PIN 也被拒
        val duringLock = request("GET", "/api/status", headers = mapOf("X-ClipDown-Pin" to testPin))
        assertEquals(429, duringLock.statusCode)

        // 超过 60 秒后解锁并正常返回完整状态
        fakeClock.addAndGet(61_000L)
        val unlocked = request("GET", "/api/status", headers = mapOf("X-ClipDown-Pin" to testPin))
        assertEquals(200, unlocked.statusCode)
        val fullStatus = json.decodeFromString<SyncStatusResponse>(unlocked.body)
        assertTrue(fullStatus.paired)
        assertEquals("Pixel 9", fullStatus.deviceName)
        assertEquals(listOf("instagram"), fullStatus.loggedInPlatforms)
    }

    @Test
    fun `Option B pair claim 202 待确认到 200 成功再到重放回退 202`() {
        val challenge = "a1b2c3d4e5f67890"
        val claimBody = json.encodeToString(SyncPairClaimRequest(challenge))

        val beforeScan = request("POST", "/api/pair/claim", body = claimBody)
        assertEquals(202, beforeScan.statusCode)
        val pending = json.decodeFromString<SyncPairClaimResponse>(beforeScan.body)
        assertFalse(pending.success)
        assertTrue(pending.pending)
        assertNull(pending.pin)

        activeChallenge = challenge
        val afterScan = request("POST", "/api/pair/claim", body = claimBody)
        assertEquals(200, afterScan.statusCode)
        val claimed = json.decodeFromString<SyncPairClaimResponse>(afterScan.body)
        assertTrue(claimed.success)
        assertFalse(claimed.pending)
        assertEquals(testPin, claimed.pin)
        assertEquals("Pixel 9", claimed.deviceName)
        assertEquals(server.boundPort, claimed.port)

        // 单次消费后重放必须返回 202
        val replay = request("POST", "/api/pair/claim", body = claimBody)
        assertEquals(202, replay.statusCode)
        val replayed = json.decodeFromString<SyncPairClaimResponse>(replay.body)
        assertFalse(replayed.success)
        assertTrue(replayed.pending)
        assertNull(replayed.pin)
    }

    @Test
    fun `Cookie 校验失败或含 CRLF 返回 422，Enqueue 被拒返回 422`() {
        val invalidCookieResp = request(
            method = "POST",
            path = "/api/cookies",
            headers = mapOf("X-ClipDown-Pin" to testPin),
            body = json.encodeToString(SyncCookieRequest("instagram", "csrftoken=only_anon"))
        )
        assertEquals(422, invalidCookieResp.statusCode)
        assertFalse(json.decodeFromString<SyncApiResponse>(invalidCookieResp.body).success)

        val beforeCrlfCalls = cookieSaveCalls.get()
        val crlfCookieResp = request(
            method = "POST",
            path = "/api/cookies",
            headers = mapOf("X-ClipDown-Pin" to testPin),
            body = json.encodeToString(SyncCookieRequest("instagram", "sessionid=valid\r\nX-Injected: 1"))
        )
        assertEquals(422, crlfCookieResp.statusCode)
        assertEquals(beforeCrlfCalls, cookieSaveCalls.get())

        acceptNextLink = false
        val rejectedEnqueue = request(
            method = "POST",
            path = "/api/enqueue",
            headers = mapOf("X-ClipDown-Pin" to testPin),
            body = json.encodeToString(SyncEnqueueRequest("https://unsupported.example/post"))
        )
        assertEquals(422, rejectedEnqueue.statusCode)
        assertFalse(json.decodeFromString<SyncApiResponse>(rejectedEnqueue.body).success)
    }
}
