package com.clipdown.downloader.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.clipdown.downloader.TaskRepository
import com.clipdown.downloader.db.TaskDatabase
import com.clipdown.downloader.model.DownloadConfig
import com.clipdown.downloader.model.DownloadStatus
import com.clipdown.downloader.model.ProgressEvent
import com.clipdown.downloader.model.TaskEntity
import com.clipdown.downloader.model.TaskKind
import com.clipdown.downloader.notify.DownloadNotifier
import com.clipdown.downloader.storage.MediaStoreWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 下载引擎（自研）。
 *
 * 结构：一个无界 Channel 作为任务队列，N 个 worker 协程消费，
 * 并发度由 [DownloadConfig.maxConcurrent] 决定；每个任务一个 Job，可随时取消。
 *
 * 三类任务：
 * - SINGLE：直连单文件，支持 Range 断点续传；
 * - HLS：m3u8 分片并发下载 + AES-128 解密 + 拼接；
 * - DASH：视频轨与音频轨分别下载后合并为 MP4。
 *
 * 失败策略：可重试异常按指数退避重试 [DownloadConfig.maxRetry] 次，
 * 取消与手动暂停不触发重试。落库前进行文件物理完整性强校验（杜绝截断黑图）。
 */
class DownloadEngine(
    private val context: Context,
    private val db: TaskDatabase,
    private val repository: TaskRepository,
    private val scope: CoroutineScope,
    config: DownloadConfig
) {

    private val notifier = DownloadNotifier(context)

    private val client = OkHttpClient.Builder()
        .connectTimeout(config.connectTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(config.readTimeoutMs, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val httpFile = HttpFileDownloader(client, config.connectTimeoutMs, config.readTimeoutMs)
    private val m3u8 = M3u8Downloader(client, config.segmentConcurrency)

    private data class TaskExecution(val execJob: Job, val reportJob: Job)

    private val queue = Channel<String>(Channel.UNLIMITED)
    private val jobs = ConcurrentHashMap<String, TaskExecution>()
    private val inFlightIds = ConcurrentHashMap.newKeySet<String>()
    private val enqueueLock = Any()
    private val speedTrackers = ConcurrentHashMap<String, SpeedTracker>()

    private val sessionCompleted = AtomicInteger(0)
    private val sessionFailed = AtomicInteger(0)

    private val _progress = MutableSharedFlow<ProgressEvent>(extraBufferCapacity = 64)
    val progress: SharedFlow<ProgressEvent> = _progress.asSharedFlow()

    @Volatile
    var config: DownloadConfig = config
        private set

    @Volatile
    var listener: EngineListener? = null

    interface EngineListener {
        fun onTaskUpdated(task: TaskEntity)
        fun onForegroundStateChanged(activeCount: Int)
    }

    private val workDir: File
        get() = File(context.filesDir, "downloads").apply { mkdirs() }

    fun start() {
        repeat(config.maxConcurrent.coerceAtLeast(1)) {
            scope.launch {
                for (taskId in queue) {
                    if (!isActive) break
                    runTask(taskId)
                }
            }
        }
    }

    fun updateConfig(newConfig: DownloadConfig) {
        config = newConfig
    }

    /**
     * 清理「历史遗留双份」（阶段 84，一次性）。
     *
     * 升级前每个下载都会同时留下相册副本与私有副本，占双份空间。
     * 只有在**确认相册那份确实可读**时才删私有副本并把 `local_path` 置空；
     * 相册那份已丢失的条目一律不动——否则会把用户唯一能找回的位置也抹掉。
     *
     * @return 实际释放的字节数
     */
    fun cleanupLegacyDualCopies(): Long {
        var freed = 0L
        runCatching {
            db.listLegacyDualCopies().forEach { (id, path) ->
                val task = db.get(id) ?: return@forEach
                val albumReadable = task.localUri?.let { uriStr ->
                    val parsed = runCatching { android.net.Uri.parse(uriStr) }.getOrNull()
                    when {
                        parsed != null && parsed.scheme == "content" -> runCatching {
                            context.contentResolver.openAssetFileDescriptor(parsed, "r")?.use { it.length }
                        }.getOrNull() != null
                        parsed != null && parsed.scheme == "file" -> parsed.path?.let { p ->
                            val lf = File(p)
                            lf.exists() && lf.length() > 0
                        } ?: false
                        uriStr.startsWith("/") -> {
                            val lf = File(uriStr)
                            lf.exists() && lf.length() > 0
                        }
                        else -> false
                    }
                } ?: false
                if (!albumReadable) return@forEach

                val f = File(path)
                val size = if (f.exists()) f.length() else 0L
                if (f.exists() && f.delete()) {
                    freed += size
                    db.clearLocalPath(id)
                }
            }
            if (freed > 0) repository.refresh()
        }.onFailure {
            android.util.Log.w("DownloadEngine", "清理历史双份文件失败", it)
        }
        return freed
    }

    fun activeCount(): Int {
        val dbCount = runCatching { db.activeCount() }.getOrDefault(0)
        return maxOf(inFlightIds.size, dbCount)
    }

    fun foregroundNotification() = notifier.foregroundNotification(
        activeCount = activeCount(),
        completedCount = sessionCompleted.get(),
        failedCount = sessionFailed.get()
    )

    fun refreshForegroundNotification() {
        val active = activeCount()
        val completed = sessionCompleted.get()
        val failed = sessionFailed.get()
        notifier.updateForeground(active, completed, failed)
        listener?.onForegroundStateChanged(active)
    }

    fun enqueue(task: TaskEntity) {
        synchronized(enqueueLock) {
            if (activeCount() == 0) {
                sessionCompleted.set(0)
                sessionFailed.set(0)
            }
            inFlightIds.add(task.id)
            db.insert(task)
        }
        repository.refresh()
        refreshForegroundNotification()
        queue.trySend(task.id)
    }

    fun pause(taskId: String) {
        inFlightIds.remove(taskId)
        jobs.remove(taskId)?.let {
            it.execJob.cancel()
            it.reportJob.cancel()
        }
        db.updateStatus(taskId, DownloadStatus.PAUSED)
        notifier.cancel(taskId)
        repository.refresh()
        refreshForegroundNotification()
    }

    fun resume(taskId: String) {
        synchronized(enqueueLock) {
            val t = db.get(taskId) ?: return
            if (t.status.isActive || inFlightIds.contains(taskId)) return
            if (activeCount() == 0) {
                sessionCompleted.set(0)
                sessionFailed.set(0)
            }
            inFlightIds.add(taskId)
            db.updateStatus(taskId, DownloadStatus.PENDING)
        }
        repository.refresh()
        refreshForegroundNotification()
        queue.trySend(taskId)
    }

    fun retry(taskId: String) = resume(taskId)

    fun cancel(taskId: String) {
        inFlightIds.remove(taskId)
        jobs.remove(taskId)?.let {
            it.execJob.cancel()
            it.reportJob.cancel()
        }
        db.updateStatus(taskId, DownloadStatus.CANCELED)
        notifier.cancel(taskId)
        repository.refresh()
        refreshForegroundNotification()
    }

    fun cancelAll() {
        (jobs.keys.toSet() + inFlightIds.toSet()).forEach { cancel(it) }
        refreshForegroundNotification()
    }

    private fun isUnmeteredNetwork(): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }.getOrDefault(true)

    private suspend fun runTask(taskId: String) {
        try {
            var attempt = 0
            while (attempt <= config.maxRetry) {
                val task = db.get(taskId) ?: return
                if (task.status == DownloadStatus.CANCELED ||
                    task.status == DownloadStatus.PAUSED ||
                    task.status == DownloadStatus.COMPLETED
                ) return

                if (config.wifiOnly && !isUnmeteredNetwork()) {
                    db.updateStatus(taskId, DownloadStatus.PAUSED, "当前仅允许在 Wi-Fi 网络下下载")
                    repository.refresh()
                    refreshForegroundNotification()
                    return
                }

                db.updateStatus(taskId, DownloadStatus.DOWNLOADING)
                repository.refresh()
                refreshForegroundNotification()

                // 关键：任务启动进入 DOWNLOADING 瞬间，立即发出初始进度通知（0%），消除 500ms 盲区
                notifier.notifyProgress(
                    task,
                    ProgressEvent(taskId, task.downloadedBytes, task.totalBytes, 0, DownloadStatus.DOWNLOADING)
                )

                val state = HttpFileDownloader.State(
                    downloaded = task.downloadedBytes,
                    total = task.totalBytes
                )
                val reportJob = scope.launch { reportLoop(taskId, state) }
                val execDeferred = scope.async(Dispatchers.IO) { execute(task, state) }
                jobs[taskId] = TaskExecution(execJob = execDeferred, reportJob = reportJob)

                val result = runCatching { execDeferred.await() }

                reportJob.cancelAndJoin()
                jobs.remove(taskId)
                speedTrackers.remove(taskId)

                val failure = result.exceptionOrNull()
                if (failure is CancellationException && !currentCoroutineContext().isActive) {
                    throw failure
                }

                when {
                    result.isSuccess -> {
                        inFlightIds.remove(taskId)
                        sessionCompleted.incrementAndGet()
                        db.get(taskId)?.let { notifier.notifyFinished(it) }
                        repository.refresh()
                        refreshForegroundNotification()
                        listener?.onTaskUpdated(db.get(taskId) ?: return)
                        return
                    }
                    failure is DownloadCanceledException || failure is CancellationException -> {
                        inFlightIds.remove(taskId)
                        val current = db.get(taskId)
                        if (current?.status != DownloadStatus.PAUSED && current?.status != DownloadStatus.CANCELED) {
                            db.updateStatus(taskId, DownloadStatus.PAUSED)
                        }
                        repository.refresh()
                        refreshForegroundNotification()
                        return
                    }
                    else -> {
                        attempt++
                        db.incrementRetry(taskId)
                        val targetFile = File(workDir, task.fileName)
                        val httpFailure = failure as? DownloadHttpException
                        val isCorruptOr416 = httpFailure?.code == 416 ||
                            failure?.message?.let { msg ->
                                msg.contains("文件头") || msg.contains("截断") || msg.contains("损坏") || msg.contains("为空")
                            } == true
                        // 完整性校验失败 / 416 / 多次续传仍不通过时，立即删掉可能损坏的残留文件从 0 字节重拉
                        if ((isCorruptOr416 || attempt >= 3) && targetFile.exists()) {
                            targetFile.delete()
                        }
                        if (attempt > config.maxRetry) {
                            inFlightIds.remove(taskId)
                            // 诊断日志：终态失败此前完全静默（阶段 17 排查 403 时 logcat 无任何线索）
                            android.util.Log.w(
                                "DownloadEngine",
                                "终态失败 ${task.fileName}: ${failure?.message} | ${task.url}"
                            )
                            db.updateStatus(taskId, DownloadStatus.FAILED, failure?.message ?: "下载失败")
                            _progress.tryEmit(
                                ProgressEvent(taskId, task.downloadedBytes, task.totalBytes, 0, DownloadStatus.FAILED)
                            )
                            sessionFailed.incrementAndGet()
                            db.get(taskId)?.let { notifier.notifyFinished(it) }
                            repository.refresh()
                            refreshForegroundNotification()
                            return
                        }
                        delay(config.retryBackoffMs * attempt)
                    }
                }
            }
        } finally {
            inFlightIds.remove(taskId)
            jobs.remove(taskId)
            speedTrackers.remove(taskId)
        }
    }

    private suspend fun execute(task: TaskEntity, state: HttpFileDownloader.State) {
        val tmpDir = File(workDir, task.id).apply { mkdirs() }
        val target = File(workDir, task.fileName)

        when (task.kind) {
            TaskKind.SINGLE -> {
                httpFile.download(task.url, target, task.headers, state)
                MediaIntegrityValidator.validate(target, state.total, task.mimeType)
            }

            TaskKind.HLS -> {
                val ok = m3u8.download(task.url, task.headers, tmpDir, target, state)
                if (!ok) throw DownloadHttpException(-1, "分片下载未完成")
                MediaIntegrityValidator.validate(target, state.total, task.mimeType)
            }

            TaskKind.DASH -> {
                val videoFile = File(tmpDir, "video.m4s")
                val audioFile = File(tmpDir, "audio.m4s")
                httpFile.download(task.url, videoFile, task.headers, state)
                if (task.audioUrl.isNullOrBlank()) {
                    videoFile.copyTo(target, overwrite = true)
                } else {
                    val audioState = HttpFileDownloader.State()
                    httpFile.download(task.audioUrl, audioFile, task.audioHeaders, audioState)
                    val merged = MediaRemuxer.mergeTracks(videoFile, audioFile, target)
                    if (!merged) {
                        throw DownloadHttpException(-1, "音视频轨道合并失败（DASH 封装不兼容）")
                    }
                }
                state.downloaded = target.length()
                state.total = target.length()
                MediaIntegrityValidator.validate(target, state.total, task.mimeType)
            }
        }

        // 在落盘相册前再次确认任务未被用户暂停或取消
        if (!currentCoroutineContext().isActive) throw DownloadCanceledException()
        val preMergeStatus = db.getById(task.id)?.status
        if (preMergeStatus == DownloadStatus.PAUSED || preMergeStatus == DownloadStatus.CANCELED) {
            throw DownloadCanceledException()
        }

        db.updateStatus(task.id, DownloadStatus.MERGING)
        _progress.tryEmit(
            ProgressEvent(task.id, state.downloaded, state.total, 0, DownloadStatus.MERGING)
        )
        db.get(task.id)?.let { notifier.notifyMerging(it) }

        // 阶段 84：相册是唯一实体，私有目录只做中转。
        val finalBytes = target.length()
        val uri = if (config.saveToAlbum) {
            MediaStoreWriter.save(
                context,
                target,
                task.fileName,
                task.mimeType,
                subDir = config.normalizedSubDir(MediaStoreWriter.DEFAULT_APP_DIR)
            )
        } else null

        // 再次核验取消状态，避免已取消任务被 markCompleted 覆写回 COMPLETED
        val postSaveStatus = db.getById(task.id)?.status
        if (!currentCoroutineContext().isActive ||
            postSaveStatus == DownloadStatus.PAUSED ||
            postSaveStatus == DownloadStatus.CANCELED
        ) {
            if (uri != null) MediaStoreWriter.delete(context, uri.toString())
            throw DownloadCanceledException()
        }

        // 只有「相册写入成功」才允许删除私有副本；
        // 相册关闭或写入失败时必须保留，否则用户会一份都拿不到。
        val albumSaved = uri != null
        val privateKept = !(albumSaved && config.deletePrivateCopyAfterSave)
        if (albumSaved && config.deletePrivateCopyAfterSave) {
            MediaStoreWriter.deletePrivateCopy(target)
        }

        db.markCompleted(
            id = task.id,
            // localPath 只在「私有副本仍存在」时记录，否则它会指向一个已被删除的文件，
            // 让 UI 误判"文件还在私有目录"（阶段 84 的可用性判定依赖这个语义）
            localPath = if (privateKept) target.absolutePath else null,
            localUri = uri?.toString(),
            mimeType = task.mimeType,
            totalBytes = finalBytes
        )
        // 终态事件：悬浮窗等订阅方依赖它把 UI 切到"下载完成"
        _progress.tryEmit(
            ProgressEvent(task.id, finalBytes, finalBytes, 0, DownloadStatus.COMPLETED)
        )
        tmpDir.deleteRecursively()
    }

    /** 采样：更新数据库、进度流与通知 */
    private suspend fun reportLoop(taskId: String, state: HttpFileDownloader.State) {
        var lastBytes = 0L
        var lastTime = System.currentTimeMillis()
        while (currentCoroutineContext().isActive) {
            val task = db.get(taskId) ?: break
            // 严格守卫：若任务已非活动或已进入合并处理阶段，立即退出循环，绝不覆写状态
            if (!task.status.isActive || task.status == DownloadStatus.MERGING) break

            val now = System.currentTimeMillis()
            val downloaded = state.downloaded
            val dt = (now - lastTime).coerceAtLeast(1)
            val speed = ((downloaded - lastBytes) * 1000 / dt).coerceAtLeast(0)
            lastBytes = downloaded
            lastTime = now

            if (!currentCoroutineContext().isActive) break

            db.updateProgress(taskId, downloaded, state.total, DownloadStatus.DOWNLOADING)
            val event = ProgressEvent(taskId, downloaded, state.total, speed, DownloadStatus.DOWNLOADING)
            _progress.tryEmit(event)
            notifier.notifyProgress(task, event)

            delay(500)
        }
    }

    private class SpeedTracker(var lastBytes: Long, var lastTime: Long)

    companion object {
        fun tempFileFor(context: Context, taskId: String): File =
            File(File(context.filesDir, "downloads"), taskId)
    }
}
