package com.clipdown.downloader.engine

import android.content.Context
import android.content.ContextWrapper
import com.clipdown.downloader.TaskRepository
import com.clipdown.downloader.TestHttpServer
import com.clipdown.downloader.TestResponse
import com.clipdown.downloader.db.TaskDatabase
import com.clipdown.downloader.model.DownloadConfig
import com.clipdown.downloader.model.DownloadStatus
import com.clipdown.downloader.model.TaskEntity
import com.clipdown.downloader.model.TaskKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class DownloadEngineTest {

    private lateinit var tempDir: File
    private lateinit var fakeContext: Context
    private lateinit var fakeDb: InMemoryTaskDatabase
    private lateinit var repo: TaskRepository
    private lateinit var scope: CoroutineScope

    private class InMemoryTaskDatabase(ctx: Context) : TaskDatabase(ctx) {
        val store = ConcurrentHashMap<String, TaskEntity>()
        val resetOrphansCount = AtomicInteger(0)

        override fun insert(task: TaskEntity) {
            store[task.id] = task
        }

        override fun updateProgress(id: String, downloaded: Long, total: Long, status: DownloadStatus) {
            store.computeIfPresent(id) { _, t ->
                if (t.status == DownloadStatus.PENDING || t.status == DownloadStatus.DOWNLOADING) {
                    t.copy(
                        downloadedBytes = downloaded,
                        totalBytes = if (total > 0) total else t.totalBytes,
                        status = status,
                        updatedAt = System.currentTimeMillis()
                    )
                } else t
            }
        }

        override fun updateStatus(id: String, status: DownloadStatus, error: String?) {
            store.computeIfPresent(id) { _, t ->
                t.copy(
                    status = status,
                    errorMessage = when {
                        error != null -> error
                        status == DownloadStatus.PENDING || status == DownloadStatus.DOWNLOADING || status == DownloadStatus.COMPLETED -> null
                        else -> t.errorMessage
                    },
                    updatedAt = System.currentTimeMillis()
                )
            }
        }

        override fun markCompleted(id: String, localPath: String?, localUri: String?, mimeType: String, totalBytes: Long) {
            store.computeIfPresent(id) { _, t ->
                t.copy(
                    status = DownloadStatus.COMPLETED,
                    localPath = localPath,
                    localUri = localUri,
                    mimeType = mimeType,
                    totalBytes = totalBytes,
                    downloadedBytes = totalBytes,
                    errorMessage = null,
                    updatedAt = System.currentTimeMillis()
                )
            }
        }

        override fun incrementRetry(id: String) {
            store.computeIfPresent(id) { _, t -> t.copy(retryCount = t.retryCount + 1) }
        }

        override fun get(id: String): TaskEntity? = store[id]
        override fun getById(id: String): TaskEntity? = store[id]
        override fun all(): List<TaskEntity> = store.values.sortedByDescending { it.createdAt }
        override fun activeCount(): Int = store.values.count { it.status.isActive }
        override fun resetOrphans() {
            resetOrphansCount.incrementAndGet()
            store.replaceAll { _, t ->
                if (t.status.isActive) t.copy(status = DownloadStatus.FAILED, errorMessage = "进程重启，任务已中断") else t
            }
        }
        override fun delete(id: String) {
            store.remove(id)
        }
    }

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("cd-engine-test").toFile()
        fakeContext = object : ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getApplicationContext(): Context = this
        }
        fakeDb = InMemoryTaskDatabase(fakeContext)
        repo = TaskRepository(fakeDb)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
        tempDir.deleteRecursively()
    }

    private fun newTask(id: String, url: String, fileName: String = "$id.mp4") = TaskEntity(
        id = id,
        title = "Task $id",
        url = url,
        fileName = fileName,
        mimeType = "video/mp4",
        container = "mp4",
        kind = TaskKind.SINGLE,
        status = DownloadStatus.PENDING
    )

    @Test
    fun activeCount_neverCallsResetOrphansOnPendingEnqueuedTask() {
        val engine = DownloadEngine(
            fakeContext, fakeDb, repo, scope,
            DownloadConfig(saveToAlbum = false, maxRetry = 0)
        )
        // 不调用 engine.start()，模拟任务刚入队处于 PENDING 尚未被 worker 消费
        val task = newTask("t-pending", "http://127.0.0.1:1/file.mp4")
        engine.enqueue(task)

        assertEquals(1, engine.activeCount())
        assertEquals("activeCount() 严禁触发 resetOrphans()", 0, fakeDb.resetOrphansCount.get())
        assertEquals(DownloadStatus.PENDING, fakeDb.get(task.id)?.status)
    }

    @Test
    fun pause_actuallyCancelsInFlightDownloadAndNeverMarksCompleted() = runBlocking {
        val data = Random(7).nextBytes(ByteArray(512 * 1024))
        TestHttpServer {
            TestResponse(body = data, contentType = "video/mp4", chunkSize = 16 * 1024, chunkDelayMs = 60L)
        }.use { server ->
            val engine = DownloadEngine(
                fakeContext, fakeDb, repo, scope,
                DownloadConfig(saveToAlbum = false, maxRetry = 0, maxConcurrent = 1)
            )
            engine.start()

            val task = newTask("t-pause", server.url("/slow.mp4"), "slow_pause.mp4")
            engine.enqueue(task)

            // 等待任务进入 DOWNLOADING
            repeat(40) {
                if (fakeDb.get(task.id)?.status == DownloadStatus.DOWNLOADING) return@repeat
                delay(25)
            }
            assertEquals(DownloadStatus.DOWNLOADING, fakeDb.get(task.id)?.status)

            delay(100)
            engine.pause(task.id)
            delay(350)

            assertEquals("暂停后必须保持 PAUSED，绝不能被后台任务覆写为 COMPLETED", DownloadStatus.PAUSED, fakeDb.get(task.id)?.status)
            assertEquals(0, engine.activeCount())
            val outFile = File(File(tempDir, "downloads"), task.fileName)
            assertTrue("暂停后下载应立即中断，不应写满整个文件: ${outFile.length()}", outFile.length() < data.size)
        }
    }

    @Test
    fun cancel_actuallyCancelsInFlightDownloadAndStaysCanceled() = runBlocking {
        val data = Random(9).nextBytes(ByteArray(512 * 1024))
        TestHttpServer {
            TestResponse(body = data, contentType = "video/mp4", chunkSize = 16 * 1024, chunkDelayMs = 60L)
        }.use { server ->
            val engine = DownloadEngine(
                fakeContext, fakeDb, repo, scope,
                DownloadConfig(saveToAlbum = false, maxRetry = 0, maxConcurrent = 1)
            )
            engine.start()

            val task = newTask("t-cancel", server.url("/slow.mp4"), "slow_cancel.mp4")
            engine.enqueue(task)

            repeat(40) {
                if (fakeDb.get(task.id)?.status == DownloadStatus.DOWNLOADING) return@repeat
                delay(25)
            }
            delay(100)
            engine.cancel(task.id)
            delay(350)

            assertEquals(DownloadStatus.CANCELED, fakeDb.get(task.id)?.status)
            assertEquals(0, engine.activeCount())
        }
    }
}
