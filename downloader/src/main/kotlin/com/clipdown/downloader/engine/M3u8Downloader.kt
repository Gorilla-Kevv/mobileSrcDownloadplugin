package com.clipdown.downloader.engine

import com.clipdown.parser.stream.M3u8Parser
import com.clipdown.parser.stream.M3u8Segment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * HLS（m3u8）分片下载器。
 *
 * 流程：拉取主列表 → 选档 → 拉取媒体列表 → 并发下载分片 → AES-128 解密 → 顺序拼接 → 尽力封装为 MP4。
 *
 * 进度换算：分片总字节数在下载前不可知，这里用"已完成分片的平均大小 × 分片总数"做估算，
 * 保证进度条单调增长且不会超过 100%。
 */
class M3u8Downloader(
    private val client: OkHttpClient,
    private val segmentConcurrency: Int = 3
) {

    suspend fun download(
        playlistUrl: String,
        headers: Map<String, String>,
        workDir: File,
        output: File,
        state: HttpFileDownloader.State,
        variantIndex: Int = 0
    ): Boolean = withContext(Dispatchers.IO) {
        workDir.mkdirs()

        val masterText = fetchText(playlistUrl, headers) ?: return@withContext false
        var playlist = M3u8Parser.parse(masterText, playlistUrl)

        if (playlist.isMaster) {
            val variant = M3u8Parser.pickVariant(playlist, variantIndex) ?: return@withContext false
            val mediaText = fetchText(variant.url, headers) ?: return@withContext false
            playlist = M3u8Parser.parse(mediaText, variant.url)
        }
        if (playlist.segments.isEmpty()) return@withContext false

        val segments = playlist.segments
        val mediaSequence = playlist.mediaSequence
        val total = segments.size
        var completed = 0
        var bytesSum = 0L
        val keyCache = ConcurrentHashMap<String, ByteArray>()
        val semaphore = Semaphore(segmentConcurrency.coerceAtLeast(1))

        // fMP4 HLS 初始化分片（#EXT-X-MAP）必须先下载并置于最前
        val initFile = playlist.initSegmentUri?.let { initUri ->
            if (!isActive) throw DownloadCanceledException()
            val bytes = fetchBytesCancellable(initUri, headers)
                ?: throw DownloadHttpException(-1, "初始化分片（EXT-X-MAP）下载失败")
            File(workDir, "seg_init.mp4").apply { writeBytes(bytes) }
        }

        val files = coroutineScope {
            segments.mapIndexed { index, segment ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        if (!isActive) throw DownloadCanceledException()
                        val size = downloadSegment(
                            segment = segment,
                            headers = headers,
                            index = index,
                            mediaSeq = mediaSequence + index,
                            workDir = workDir,
                            keyCache = keyCache
                        )
                        synchronized(this@M3u8Downloader) {
                            completed++
                            bytesSum += size
                            val avg = if (completed == 0) 0L else bytesSum / completed
                            state.downloaded = bytesSum
                            state.total = (avg * total).coerceAtLeast(bytesSum)
                        }
                        File(workDir, String.format(Locale.US, "seg_%05d.ts", index))
                    }
                }
            }.awaitAll()
        }

        if (!isActive) throw DownloadCanceledException()
        if (files.size < total) return@withContext false

        val ordered = buildList {
            if (initFile != null) add(initFile)
            addAll(files.sortedBy { it.name })
        }

        val merged = File(workDir, "merged.ts")
        if (!MediaRemuxer.concatSegments(ordered, merged)) return@withContext false

        val remuxed = MediaRemuxer.remuxToMp4(merged, output)
        if (!remuxed) {
            merged.copyTo(output, overwrite = true)
        }
        merged.delete()

        state.downloaded = output.length()
        state.total = output.length()
        true
    }

    /** 下载单个分片：带 AES-128 解密与字节范围支持 */
    private suspend fun downloadSegment(
        segment: M3u8Segment,
        headers: Map<String, String>,
        index: Int,
        mediaSeq: Int,
        workDir: File,
        keyCache: ConcurrentHashMap<String, ByteArray>
    ): Long {
        if (!currentCoroutineContext().isActive) throw DownloadCanceledException()
        val req = Request.Builder().url(segment.uri).apply {
            headers.forEach { (k, v) -> header(k, v) }
            segment.byteRange?.let { (len, off) -> header("Range", "bytes=$off-${off + len - 1}") }
        }.get().build()

        val call = client.newCall(req)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw DownloadHttpException(resp.code, "分片下载失败：${resp.code}")
                val raw = resp.body?.bytes() ?: throw DownloadHttpException(-1, "分片内容为空")
                val data = decrypt(raw, segment, headers, mediaSeq, keyCache)
                File(workDir, String.format(Locale.US, "seg_%05d.ts", index)).writeBytes(data)
                return data.size.toLong()
            }
        } catch (e: CancellationException) {
            throw DownloadCanceledException()
        } catch (e: IOException) {
            if (!currentCoroutineContext().isActive || call.isCanceled()) throw DownloadCanceledException()
            throw e
        } finally {
            cancelHandle?.dispose()
        }
    }

    internal fun decrypt(
        raw: ByteArray,
        segment: M3u8Segment,
        headers: Map<String, String>,
        index: Int,
        keyCache: ConcurrentHashMap<String, ByteArray>? = null
    ): ByteArray {
        val key = segment.key
        if (key == null || !key.isAes128) return raw
        val keyUri = key.uri ?: throw DownloadHttpException(-1, "AES-128 分片缺少密钥 URI")
        val keyBytes = keyCache?.get(keyUri)
            ?: fetchBytes(keyUri, headers)?.also { keyCache?.put(keyUri, it) }
            ?: throw DownloadHttpException(-1, "AES-128 密钥下载失败：$keyUri")
        if (keyBytes.size != 16) {
            throw DownloadHttpException(-1, "AES-128 密钥长度异常：${keyBytes.size}")
        }
        // 未显式声明 IV 时，HLS 约定使用媒体分片序号（EXT-X-MEDIA-SEQUENCE + index）的 16 字节大端表示
        val iv = key.ivHex?.let { hexToBytes(it) } ?: sequenceIv(index)
        return try {
            val cipher = aesCipher()
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
            cipher.doFinal(raw)
        } catch (e: Exception) {
            throw DownloadHttpException(-1, "AES-128 分片解密失败：${e.message}")
        }
    }

    /**
     * HLS 规范里 AES-128 用 PKCS7 填充；部分 JCE 提供方（桌面 JVM 的 SunJCE）只注册了 PKCS5Padding，
     * 而两者对 16 字节块的 AES 完全等价。这里做降级，保证纯 JVM 单测与非 Android 运行时同样可解。
     */
    private fun aesCipher(): Cipher = runCatching { Cipher.getInstance("AES/CBC/PKCS7Padding") }
        .getOrElse { Cipher.getInstance("AES/CBC/PKCS5Padding") }

    internal fun sequenceIv(sequence: Int): ByteArray = ByteArray(16).apply {
        this[12] = (sequence ushr 24).toByte()
        this[13] = (sequence ushr 16).toByte()
        this[14] = (sequence ushr 8).toByte()
        this[15] = sequence.toByte()
    }

    internal fun hexToBytes(hex: String): ByteArray {
        val s = hex.removePrefix("0x").removePrefix("0X")
        return ByteArray(16) { i ->
            if (i * 2 + 1 < s.length) s.substring(i * 2, i * 2 + 2).toInt(16).toByte() else 0
        }
    }

    private fun fetchText(url: String, headers: Map<String, String>): String? {
        val req = Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.get().build()
        return client.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
    }

    private suspend fun fetchBytesCancellable(url: String, headers: Map<String, String>): ByteArray? {
        if (!currentCoroutineContext().isActive) throw DownloadCanceledException()
        val req = Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.get().build()
        val call = client.newCall(req)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        return try {
            call.execute().use { r -> if (r.isSuccessful) r.body?.bytes() else null }
        } catch (e: IOException) {
            if (!currentCoroutineContext().isActive || call.isCanceled()) throw DownloadCanceledException()
            null
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun fetchBytes(url: String, headers: Map<String, String>): ByteArray? {
        val req = Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.get().build()
        return client.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.bytes() else null }
    }
}
