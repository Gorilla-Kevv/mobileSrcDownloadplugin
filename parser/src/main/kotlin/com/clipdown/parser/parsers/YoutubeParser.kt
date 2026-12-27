package com.clipdown.parser.parsers

import com.clipdown.parser.model.MediaItem
import com.clipdown.parser.model.MediaKind
import com.clipdown.parser.model.ParseException
import com.clipdown.parser.model.ParseResult
import com.clipdown.parser.model.ParseSource
import com.clipdown.parser.model.Platform
import com.clipdown.parser.spi.ParseContext
import com.clipdown.parser.spi.PlatformParser
import com.clipdown.parser.spi.ParserDsl
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * YouTube 解析器。
 *
 * YouTube 的地址签名（nsig / sig 参数）更新极其频繁，不适合在客户端硬编码实现，
 * 因此本解析器走"公开中继实例"路线：依次尝试一组 Piped / Invidious 实例，
 * 取第一个可用实例的 streams / adaptiveFormats。
 *
 * 若用户已在设置里配置远端解析服务（cobalt 自建），解析内核会优先走那条链路。
 */
class YoutubeParser : PlatformParser {

    override val platform: Platform = Platform.YOUTUBE
    override val id: String = "youtube-relay-v1"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val idRegex = Regex("""(?:v=|/shorts/|/live/|youtu\.be/|/embed/)([A-Za-z0-9_-]{6,15})""")

    private val pipedInstances = listOf(
        "https://pipedapi.kavin.rocks",
        "https://pipedapi.adminforge.de",
        "https://api.piped.private.coffee",
        "https://pipedapi.reallyaweso.me"
    )

    override fun canHandle(url: String): Boolean = idRegex.containsMatchIn(url)

    override fun parse(url: String, ctx: ParseContext): ParseResult {
        val videoId = idRegex.find(url)?.groupValues?.getOrNull(1)
            ?: throw ParseException("无法从链接中提取视频 ID", platform, retryable = false)

        for (base in pipedInstances) {
            val r = runCatching { tryPiped(base, videoId, url, ctx) }.getOrNull()
            if (r != null && !r.isEmpty) return r
        }
        throw ParseException(
            "YouTube 需要借助远端解析服务，请在设置中开启并配置自建服务（cobalt / yt-dlp 服务端）",
            platform
        )
    }

    private fun tryPiped(base: String, videoId: String, url: String, ctx: ParseContext): ParseResult? {
        val headers = mapOf("User-Agent" to ctx.config.userAgents.desktop, "Accept" to "application/json")
        val resp = ctx.http.getWithTimeout("$base/streams/$videoId", headers, PIPED_TIMEOUT_MS)
        if (!resp.isSuccessful) return null
        val body = resp.body ?: return null
        val root = json.parseToJsonElement(body).jsonObject

        val title = root["title"]?.jsonPrimitive?.contentOrNull
        val author = root["uploader"]?.jsonPrimitive?.contentOrNull
        val cover = root["thumbnailUrl"]?.jsonPrimitive?.contentOrNull

        val media = mutableListOf<MediaItem>()

        // 先找最佳音频流，供 videoOnly 自适应高清视频轨合并使用（避免下出无声视频）
        val bestAudioUrl = root["audioStreams"]?.jsonArray
            ?.mapNotNull { el ->
                val o = el.jsonObject
                val u = o["url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val mime = o["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                val br = o["bitrate"]?.jsonPrimitive?.intOrNull ?: 0
                Triple(u, mime.contains("mp4") || mime.contains("m4a"), br)
            }
            ?.sortedWith(compareByDescending<Triple<String, Boolean, Int>> { it.second }.thenByDescending { it.third })
            ?.firstOrNull()?.first

        // 合并流 / 自适应视频流 / HLS 流
        root["videoStreams"]?.jsonArray?.forEachIndexed { i, el ->
            val o = el.jsonObject
            val u = o["url"]?.jsonPrimitive?.contentOrNull ?: return@forEachIndexed
            val format = o["format"]?.jsonPrimitive?.contentOrNull ?: ""
            val mime = o["mimeType"]?.jsonPrimitive?.contentOrNull ?: ""
            val bitrateKbps = o["bitrate"]?.jsonPrimitive?.intOrNull?.let { if (it >= 1000) it / 1000 else it }
            val isHls = format == "HLS" || format == "MIME_TYPE_VIDEO_HLS" ||
                mime.contains("mpegurl", ignoreCase = true) || u.substringBefore('?').endsWith(".m3u8")
            if (isHls) {
                media += MediaItem(
                    id = "yt-hls-$i",
                    url = u,
                    kind = MediaKind.VIDEO,
                    quality = o["quality"]?.jsonPrimitive?.contentOrNull ?: "HLS",
                    rank = 90 - i,
                    bitrateKbps = bitrateKbps,
                    container = "m3u8",
                    mimeType = "application/x-mpegurl",
                    isPlaylist = true,
                    fileNameHint = title
                )
                return@forEachIndexed
            }
            val videoOnly = o["videoOnly"]?.jsonPrimitive?.contentOrNull.equals("true", ignoreCase = true)
            val attachAudio = if (videoOnly) bestAudioUrl else null
            media += MediaItem(
                id = "yt-v-$i",
                url = u,
                kind = MediaKind.VIDEO,
                quality = o["quality"]?.jsonPrimitive?.contentOrNull ?: "默认",
                rank = 100 - i,
                bitrateKbps = bitrateKbps,
                container = "mp4",
                mimeType = "video/mp4",
                audioUrl = attachAudio,
                needsRemux = attachAudio != null,
                fileNameHint = title
            )
        }

        // 自适应流（audioStreams）：单独下载音频
        root["audioStreams"]?.jsonArray?.take(2)?.forEachIndexed { i, el ->
            val o = el.jsonObject
            val u = o["url"]?.jsonPrimitive?.contentOrNull ?: return@forEachIndexed
            val bitrateKbps = o["bitrate"]?.jsonPrimitive?.intOrNull?.let { if (it >= 1000) it / 1000 else it }
            media += MediaItem(
                id = "yt-a-$i",
                url = u,
                kind = MediaKind.AUDIO,
                quality = "音频 ${o["quality"]?.jsonPrimitive?.contentOrNull ?: ""}".trim(),
                rank = 50 - i,
                bitrateKbps = bitrateKbps,
                container = "m4a",
                mimeType = "audio/mp4"
            )
        }

        if (media.isEmpty()) return null
        return ParserDsl.result(
            platform = platform,
            resolverId = "$id-piped",
            sourceUrl = url,
            media = media,
            title = title,
            author = author,
            cover = cover,
            source = ParseSource.REMOTE,
            warning = "通过公开中继实例解析，稳定性取决于实例可用性"
        )
    }

    private companion object {
        const val PIPED_TIMEOUT_MS = 5_000L
    }
}
