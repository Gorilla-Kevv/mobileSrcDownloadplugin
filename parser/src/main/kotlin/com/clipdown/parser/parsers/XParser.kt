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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * X（Twitter）解析器。
 *
 * 主通道是 X 公开的 syndication 接口（无需登录）：
 * `https://cdn.syndication.twimg.com/tweet-result?id={id}&token={token}`
 * 其中 token 由推文 ID 推导：((id / 1e15) * π).toString(36) 去掉 '.' 与 '0'。
 *
 * 该接口返回标准的 `mediaDetails[].video_info.variants[]`（多清晰度 MP4）与 `photos[]`。
 */
class XParser : PlatformParser {

    override val platform: Platform = Platform.X
    override val id: String = "x-syndication-v1"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val idRegex = Regex("""/status(?:es)?/(\d{5,25})""")

    override fun canHandle(url: String): Boolean = idRegex.containsMatchIn(url)

    override fun parse(url: String, ctx: ParseContext): ParseResult {
        val tweetId = idRegex.find(url)?.groupValues?.getOrNull(1)
            ?: throw ParseException("无法从链接中提取推文 ID", platform, retryable = false)

        val media = mutableListOf<MediaItem>()
        val diagnostics = mutableListOf<String>()
        val primary = fetchSyndication(tweetId, ctx, diagnostics)
        if (primary != null) {
            media += primary.media
        }

        // 阶段 94：主接口超时/403 时继续降级，不再把异常直接抛给上层。
        // 主接口 200 但媒体缺失（敏感/旧推文/混合推文）也走同一套镜像补齐。
        val needsMirror = primary == null || primary.needsFallback
        var mirrorName: String? = null
        var mirrorMetadata: Metadata? = null
        var mirrorAdded = 0
        if (needsMirror) {
            fun applyMirror(mirror: MirrorResult?) {
                if (mirror == null) return
                val added = mergeMissingMedia(media, mirror.media)
                if (added > 0) {
                    mirrorName = if (mirrorName == null) mirror.name else "$mirrorName + ${mirror.name}"
                    mirrorMetadata = mirrorMetadata ?: mirror.metadata
                    mirrorAdded += added
                }
            }

            applyMirror(fetchFx(tweetId, ctx, diagnostics))
            if (mirrorStillNeeded(primary, media)) {
                applyMirror(fetchVx(tweetId, ctx, diagnostics))
            }
        }
        diagnostics.forEach { ctx.log(id, it) }

        if (media.isEmpty()) {
            val sensitive = primary?.sensitive == true
            val hasMediaEntity = primary?.hasMediaEntity == true
            throw ParseException(
                when {
                    sensitive -> "该推文带有敏感内容标记，所有公开镜像均暂时无法获取媒体，请稍后重试"
                    hasMediaEntity -> "推文媒体被公开接口隐藏，备用镜像暂时不可用，请稍后重试"
                    else -> "该推文没有可下载的媒体，或所有公开解析通道暂时不可用，请稍后重试"
                },
                platform
            )
        }

        val metadata = primary?.metadata ?: mirrorMetadata ?: Metadata()
        val warning = when {
            mirrorName != null && media.size == mirrorAdded ->
                "公开接口暂时不可用，已由备用镜像 $mirrorName 获取"
            mirrorName != null && mirrorAdded > 0 ->
                "公开接口只返回了部分媒体，已由备用镜像 $mirrorName 补齐 $mirrorAdded 项"
            else -> null
        }
        return ParserDsl.result(
            platform = platform,
            resolverId = id,
            sourceUrl = url,
            media = media,
            title = metadata.title?.take(60),
            author = metadata.author,
            cover = media.firstOrNull { it.kind == MediaKind.IMAGE }?.url,
            source = if (primary != null) ParseSource.OFFICIAL else ParseSource.LOCAL,
            warning = warning
        )
    }

    private data class Metadata(
        val title: String? = null,
        val author: String? = null
    )

    private data class PrimaryResult(
        val media: List<MediaItem>,
        val metadata: Metadata,
        val sensitive: Boolean,
        val hasMediaEntity: Boolean,
        val needsFallback: Boolean,
        val expectedPhoto: Boolean,
        val expectedMotion: Boolean
    )

    private data class MirrorResult(
        val name: String,
        val media: List<MediaItem>,
        val metadata: Metadata
    )

    private fun fetchSyndication(
        tweetId: String,
        ctx: ParseContext,
        diagnostics: MutableList<String>
    ): PrimaryResult? {
        val token = guestToken(tweetId)
        val api = "https://cdn.syndication.twimg.com/tweet-result?id=$tweetId&lang=zh-cn&token=$token"
        val headers = ctx.headersFor(platform) + mapOf(
            "Referer" to "https://platform.twitter.com/",
            "Origin" to "https://platform.twitter.com",
            "Accept" to "application/json"
        )

        val resp = runCatching { ctx.http.getWithTimeout(api, headers, PRIMARY_TIMEOUT_MS) }.getOrElse {
            diagnostics += "syndication 请求异常: ${it.message ?: it.javaClass.simpleName}"
            return null
        }
        val body = resp.body
        if (resp.code >= 400) {
            diagnostics += "syndication HTTP ${resp.code}${cloudflareNote(resp)}"
            return null
        }
        if (body.isNullOrBlank()) {
            diagnostics += "syndication 返回空响应"
            return null
        }

        val root = runCatching { json.parseToJsonElement(body).jsonObject }
            .getOrElse {
                diagnostics += "syndication 返回非 JSON 内容${if (looksLikeHtml(body)) "（疑似 Cloudflare 挑战页）" else ""}"
                return null
            }

        val media = mutableListOf<MediaItem>()
        val xHeaders = mapOf("Referer" to "https://x.com/")

        root["mediaDetails"]?.jsonArray?.forEachIndexed { mi, el ->
            val o = el.jsonObject
            // 阶段 86：GIF 的 content_type 可能是 image/gif，也可能是 video/mp4 的转码；
            // 旧实现要求 content_type 含 mp4，会把只给 image/gif 的动图整条丢掉。
            val variants = o["video_info"]?.jsonObject?.get("variants")?.jsonArray
            variants?.mapNotNull { v ->
                val vo = v.jsonObject
                val u = vo.str("url") ?: return@mapNotNull null
                val ct = (vo.str("content_type") ?: "").lowercase()
                val base = u.substringBefore('?').lowercase()
                val isMp4 = ct.contains("mp4") || base.endsWith(".mp4")
                val isGif = ct.contains("gif") || base.endsWith(".gif")
                if (!isMp4 && !isGif) return@mapNotNull null
                Triple(u, vo.int("bitrate") ?: 0, isGif && !isMp4)
            }
                // mp4 优先（相册可直接播），gif 作为备选保留
                ?.sortedWith(
                    compareByDescending<Triple<String, Int, Boolean>> { !it.third }
                        .thenByDescending { it.second }
                )
                ?.forEachIndexed { i, (u, bitrate, isGifOnly) ->
                    media += MediaItem(
                        id = "x-v-$mi-$i",
                        url = u,
                        // GIF 归 IMAGE：写 Pictures/ 相册可播动图；标 VIDEO 会被塞进 Movies/ 打不开
                        kind = if (isGifOnly) MediaKind.IMAGE else MediaKind.VIDEO,
                        quality = if (isGifOnly) "GIF 原图" else bitrateLabel(bitrate, i),
                        // 多个视频时按「第几个视频」分段，避免不同视频的变体 rank 撞车
                        rank = 100 - mi * 10 - i,
                        container = if (isGifOnly) "gif" else "mp4",
                        mimeType = if (isGifOnly) "image/gif" else "video/mp4",
                        headers = xHeaders
                    )
                }
            // 注：mediaDetails[].photo_info 已被上游移除（2026-10 实测为 undefined），
            // 图片统一走下方 photos[] 通道
        }

        root["photos"]?.jsonArray?.forEachIndexed { i, el ->
            val u = el.jsonObject.str("url") ?: el.jsonObject.str("expanded_url") ?: return@forEachIndexed
            val base = u.substringBefore('?')
            media += MediaItem(
                id = "x-ph-$i",
                url = "$base?format=jpg&name=orig",
                kind = MediaKind.IMAGE,
                quality = "原图 ${i + 1}",
                rank = 90 - i,
                container = "jpg",
                headers = xHeaders
            )
        }

        // syndication 拿不到媒体时的兜底：第三方公开镜像 fxTwitter（2026-10 实测可用，
        // 它给的是 pbs.twimg.com 直链）。敏感内容标记 / 较老推文 / 已下线媒体都能覆盖
        //
        // 阶段 85 修正：**混合推文（图+视频）里 syndication 常常只下发 photos[]，
        // 不下发 video_info.variants**。旧条件是 `media.isEmpty()`，于是图片一有值
        // 就跳过兜底，视频永远丢失。现在改为「缺哪一类就补哪一类」，并按 URL 去重合并。
        val hasImage = media.any { it.kind == MediaKind.IMAGE }
        // 推文声明了媒体实体，但某一类没拿到 → 值得再问一次镜像
        val entityMedia = root["entities"]?.jsonObject?.get("media")?.jsonArray
        val declaredCount = entityMedia?.size ?: 0
        val photoList = root["photos"]?.jsonArray
        val mediaDetails = root["mediaDetails"]?.jsonArray
        val entityTypes = entityMedia?.mapNotNull { el ->
            runCatching { el.jsonObject.str("type")?.lowercase() }.getOrNull()
        }.orEmpty().toSet()
        val expectedPhoto = !photoList.isNullOrEmpty() ||
            entityTypes.contains("photo") ||
            (declaredCount > 0 && entityTypes.isEmpty())
        val expectedMotion = !mediaDetails.isNullOrEmpty() ||
            entityTypes.any { it == "video" || it == "gif" || it == "animated_gif" } ||
            (declaredCount > 0 && entityTypes.isEmpty())
        val hasMotion = media.any { it.kind == MediaKind.VIDEO || it.container == "gif" }
        val needsFallback = media.isEmpty() ||
            (expectedPhoto && !hasImage) ||
            (expectedMotion && !hasMotion)

        val user = root["user"]?.jsonObject
        return PrimaryResult(
            media = media,
            metadata = Metadata(
                title = root.str("text"),
                author = user?.str("name") ?: user?.str("screen_name")
            ),
            sensitive = root["possibly_sensitive"]?.jsonPrimitive?.contentOrNull == "true",
            hasMediaEntity = root["entities"]?.jsonObject?.containsKey("media") == true,
            needsFallback = needsFallback,
            expectedPhoto = expectedPhoto,
            expectedMotion = expectedMotion
        )
    }

    /**
     * 把镜像结果里**主通道缺失的媒体**合并进来，按规范化 URL 去重。
     *
     * 为什么不能直接 `media += fallback`：
     * 混合推文里主通道已经拿到了图片，镜像会把同一批图片再给一遍，
     * 直接追加会产生重复条目（用户看到两张一样的图）。
     *
     * 去重键用「去掉 query 的路径」：同一张图在两个通道里可能带不同的
     * `?name=orig` / `?format=jpg` 参数，但路径相同即同一资源。
     *
     * @return 实际新增的条目数
     */
    private fun mergeMissingMedia(target: MutableList<MediaItem>, extra: List<MediaItem>): Int {
        val seen = target.mapTo(mutableSetOf()) { mediaKey(it.url) }
        var added = 0
        extra.forEach { item ->
            val key = mediaKey(item.url)
            if (seen.add(key)) {
                target += item
                added++
            }
        }
        return added
    }

    /** 媒体去重键：剥掉 query 与 fragment，只保留主机+路径 */
    private fun mediaKey(url: String): String =
        url.substringBefore('?').substringBefore('#').trimEnd('/').lowercase()

    private fun mirrorStillNeeded(primary: PrimaryResult?, media: List<MediaItem>): Boolean {
        if (media.isEmpty()) return true
        if (primary == null) return false
        val hasImage = media.any { it.kind == MediaKind.IMAGE }
        val hasMotion = media.any { it.kind == MediaKind.VIDEO || it.container == "gif" }
        return (primary.expectedPhoto && !hasImage) ||
            (primary.expectedMotion && !hasMotion)
    }

    private fun fetchFx(
        tweetId: String,
        ctx: ParseContext,
        diagnostics: MutableList<String>
    ): MirrorResult? {
        val api = "https://api.fxtwitter.com/i/status/$tweetId"
        val headers = mapOf(
            "Accept" to "application/json",
            "User-Agent" to ctx.ua(desktop = false)
        )
        val resp = runCatching { ctx.http.getWithTimeout(api, headers, MIRROR_TIMEOUT_MS) }.getOrElse {
            diagnostics += "fxTwitter 请求异常: ${it.message ?: it.javaClass.simpleName}"
            return null
        }
        if (resp.code >= 400) {
            diagnostics += "fxTwitter HTTP ${resp.code}${cloudflareNote(resp)}"
            return null
        }
        val body = resp.body
        if (body.isNullOrBlank()) {
            diagnostics += "fxTwitter 返回空响应"
            return null
        }
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrElse {
            diagnostics += "fxTwitter 返回非 JSON 内容${if (looksLikeHtml(body)) "（疑似 Cloudflare 挑战页）" else ""}"
            return null
        }
        val tweet = root["tweet"]?.jsonObject ?: run {
            diagnostics += "fxTwitter 响应缺少 tweet"
            return null
        }
        val mediaObj = tweet["media"]?.jsonObject
        val all = (mediaObj?.get("all")?.jsonArray?.takeIf { it.isNotEmpty() }
            ?: run {
                val vids = mediaObj?.get("videos")?.jsonArray.orEmpty()
                val phs = mediaObj?.get("photos")?.jsonArray.orEmpty()
                JsonArray(vids + phs)
            })
            .takeIf { it.isNotEmpty() }
            ?: run {
                diagnostics += "fxTwitter 返回成功但未包含媒体"
                return null
            }
        val xHeaders = mapOf("Referer" to "https://x.com/")

        val out = mutableListOf<MediaItem>()
        all.forEachIndexed { i, el ->
            val o = el.jsonObject
            val type = o.str("type") ?: ""
            when {
                type == "photo" -> {
                    val u = o.str("url") ?: return@forEachIndexed
                    out += MediaItem(
                        id = "x-fx-p-$i",
                        url = originalImageUrl(u),
                        kind = MediaKind.IMAGE,
                        quality = "原图 ${out.size + 1}",
                        rank = 80 - out.size,
                        container = "jpg",
                        headers = xHeaders
                    )
                }
                type == "video" || type == "gif" || type == "animated_gif" ||
                    (type.isEmpty() && o["variants"] != null) -> {
                    val isGifLike = type != "video"
                    // 阶段 86：GIF 不能只留 mp4。
                    // X 的动图有两种下发形态：① variants 同时给 .mp4（转码）与 .gif（原始）；
                    // ② 只给 .gif。旧实现硬过滤 contains(".mp4")，形态② 时变体列表被清空，
                    // 整条 GIF 直接消失（用户反馈「gif 不会下载」）。
                    val candidates = o["variants"]?.jsonArray
                        ?.mapNotNull { v ->
                            v.jsonObject.str("url")?.let { u -> u to (v.jsonObject.int("bitrate") ?: 0) }
                        }
                        // 只接受视频/动图容器；webm 与 m3u8 在这里没有意义
                        ?.filter { (u, _) ->
                            val base = u.substringBefore('?').lowercase()
                            base.endsWith(".mp4") || base.endsWith(".gif") || base.endsWith(".webm")
                        }
                        // mp4 优先（相册可直接播、体积通常更小），gif 作为备选保留
                        ?.sortedWith(
                            compareByDescending<Pair<String, Int>> {
                                it.first.substringBefore('?').lowercase().endsWith(".mp4")
                            }.thenByDescending { it.second }
                        )
                        ?.takeIf { it.isNotEmpty() }
                        ?: o.str("url")?.let { direct -> listOf(direct to (o.int("bitrate") ?: 0)) }.orEmpty()

                    candidates.forEachIndexed { vi, (u, bitrate) ->
                        val isGifFile = u.substringBefore('?').lowercase().endsWith(".gif")
                        out += MediaItem(
                            id = "x-fx-v-$i-$vi",
                            url = u,
                            // GIF 归为 IMAGE：下载侧据此写入 Pictures（相册可播动图），
                            // 若标成 VIDEO 会被塞进 Movies/，系统图库反而打不开。
                            kind = if (isGifFile) MediaKind.IMAGE else MediaKind.VIDEO,
                            quality = when {
                                isGifFile -> if (isGifLike) "GIF 原图" else "GIF 备选"
                                bitrate > 0 -> bitrateLabel(bitrate, vi)
                                isGifLike -> "动图 MP4"
                                else -> bitrateLabel(bitrate, vi)
                            },
                            // 同一媒体内 mp4 排在 gif 前；跨媒体按 i 分段避免撞车
                            rank = 100 - i * 10 - vi,
                            // 关键：gif 必须标 image/gif，否则会被写进 Movies/ 且播放器打不开
                            container = if (isGifFile) "gif" else "mp4",
                            mimeType = if (isGifFile) "image/gif" else "video/mp4",
                            headers = xHeaders
                        )
                    }
                }
            }
        }
        if (out.isEmpty()) {
            diagnostics += "fxTwitter 返回了媒体列表但无法识别下载地址"
            return null
        }
        val author = tweet["author"]?.jsonObject
        return MirrorResult(
            name = "fxTwitter",
            media = out,
            metadata = Metadata(
                title = tweet.str("text"),
                author = author?.str("name") ?: author?.str("screen_name")
            )
        )
    }

    private fun fetchVx(
        tweetId: String,
        ctx: ParseContext,
        diagnostics: MutableList<String>
    ): MirrorResult? {
        val api = "https://api.vxtwitter.com/i/status/$tweetId"
        val headers = mapOf(
            "Accept" to "application/json",
            // vxTwitter 对 Android WebView UA 会返回 Cloudflare 403；普通客户端 UA 才是公开 API 的目标客户端
            "User-Agent" to "okhttp/4.12.0"
        )
        val resp = runCatching { ctx.http.getWithTimeout(api, headers, MIRROR_TIMEOUT_MS) }.getOrElse {
            diagnostics += "vxTwitter 请求异常: ${it.message ?: it.javaClass.simpleName}"
            return null
        }
        if (resp.code >= 400) {
            diagnostics += "vxTwitter HTTP ${resp.code}${cloudflareNote(resp)}"
            return null
        }
        val body = resp.body
        if (body.isNullOrBlank()) {
            diagnostics += "vxTwitter 返回空响应"
            return null
        }
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrElse {
            diagnostics += "vxTwitter 返回非 JSON 内容${if (looksLikeHtml(body)) "（疑似 Cloudflare 挑战页）" else ""}"
            return null
        }
        val extended = root["media_extended"]?.jsonArray?.takeIf { it.isNotEmpty() }
        val media = extended ?: run {
            val urls = root["mediaURLs"]?.jsonArray
            if (urls == null || urls.isEmpty()) {
                diagnostics += "vxTwitter 返回成功但未包含媒体"
                return null
            }
            urls.map { url ->
                JsonObject(mapOf("url" to url, "type" to JsonPrimitive("image")))
            }
        }
        val xHeaders = mapOf("Referer" to "https://x.com/")
        val out = mutableListOf<MediaItem>()
        media.forEachIndexed { i, el ->
            val o = runCatching { el.jsonObject }.getOrNull()
            val u = o?.str("url") ?: runCatching { el.jsonPrimitive.contentOrNull }.getOrNull()
                ?: return@forEachIndexed
            val type = (o?.str("type") ?: "").lowercase()
            val base = u.substringBefore('?').lowercase()
            val isGif = base.endsWith(".gif") || type == "gif"
            val isVideo = type == "video" || base.endsWith(".mp4") || base.endsWith(".webm") || base.endsWith(".m3u8")
            if (!isGif && !isVideo) {
                out += MediaItem(
                    id = "x-vx-p-$i",
                    url = originalImageUrl(u),
                    kind = MediaKind.IMAGE,
                    quality = "原图 ${out.size + 1}",
                    rank = 90 - i,
                    container = "jpg",
                    headers = xHeaders
                )
            } else {
                val isGifFile = isGif
                val isM3u8 = !isGifFile && base.endsWith(".m3u8")
                out += MediaItem(
                    id = "x-vx-v-$i",
                    url = u,
                    kind = if (isGifFile) MediaKind.IMAGE else MediaKind.VIDEO,
                    quality = if (isGifFile) "GIF 原图" else "视频 ${out.size + 1}",
                    rank = 100 - i,
                    container = when {
                        isGifFile -> "gif"
                        isM3u8 -> "m3u8"
                        base.endsWith(".webm") -> "webm"
                        else -> "mp4"
                    },
                    mimeType = when {
                        isGifFile -> "image/gif"
                        isM3u8 -> "application/x-mpegurl"
                        base.endsWith(".webm") -> "video/webm"
                        else -> "video/mp4"
                    },
                    isPlaylist = isM3u8,
                    headers = xHeaders
                )
            }
        }
        if (out.isEmpty()) {
            diagnostics += "vxTwitter 返回了媒体列表但无法识别下载地址"
            return null
        }
        return MirrorResult(
            name = "vxTwitter",
            media = out,
            metadata = Metadata(
                title = root.str("text"),
                author = root.str("user_name") ?: root.str("user_screen_name")
            )
        )
    }

    private fun looksLikeHtml(body: String): Boolean {
        val head = body.take(300).trimStart().lowercase()
        return head.startsWith("<!doctype html") || head.startsWith("<html") || head.startsWith("<?xml")
    }

    private fun originalImageUrl(url: String): String {
        if (url.contains("?name=")) return url
        return url + if (url.contains("?")) "&name=orig" else "?name=orig"
    }

    private fun cloudflareNote(resp: com.clipdown.parser.http.HttpResponse): String {
        val contentType = resp.header("Content-Type").orEmpty().lowercase()
        val body = resp.body.orEmpty().take(500).lowercase()
        return if (contentType.contains("text/html") || body.contains("cloudflare") || body.contains("just a moment")) {
            "（Cloudflare/HTML 挑战页）"
        } else ""
    }

    /**
     * syndication 接口的 guest token 推导：((id / 1e15) * π) 转 36 进制后去掉 '.' 与 '0'。
     * JVM 没有 Double.toString(radix)，这里自行实现整数 + 小数部分的进制转换。
     */
    fun guestToken(tweetId: String): String {
        val id = tweetId.toDoubleOrNull() ?: return ""
        val v = (id / 1e15) * Math.PI
        return toBase36(v).replace(Regex("""0+|\."""), "")
    }

    private fun toBase36(value: Double, fracDigits: Int = 12): String {
        val intPart = value.toLong()
        var frac = value - intPart
        val sb = StringBuilder(intPart.toString(36))
        if (frac > 0.0) {
            sb.append('.')
            repeat(fracDigits) {
                frac *= 36.0
                val d = frac.toLong()
                sb.append(d.toString(36))
                frac -= d.toDouble()
                if (frac <= 0.0) return@repeat
            }
        }
        return sb.toString()
    }

    private fun bitrateLabel(bitrate: Int, index: Int): String = when {
        bitrate > 5_000_000 -> "高码率"
        bitrate > 2_000_000 -> "中码率"
        bitrate > 0 -> "低码率"
        else -> "备选 ${index + 1}"
    }

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.int(key: String): Int? = this[key]?.jsonPrimitive?.contentOrNull?.toIntOrNull()

    private companion object {
        const val PRIMARY_TIMEOUT_MS = 3_500L
        const val MIRROR_TIMEOUT_MS = 6_000L
    }
}
