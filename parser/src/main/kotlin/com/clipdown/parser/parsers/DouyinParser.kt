package com.clipdown.parser.parsers

import com.clipdown.parser.core.UrlUtil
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * 抖音解析器。
 *
 * 多通道免登录策略：
 * 1. 移动端分享 SSR 页 `https://www.iesdouyin.com/share/{video|note}/{id}/`（iPhone Safari UA，无 Cookie），
 *    动态遍历 `window._ROUTER_DATA.loaderData` 找 `videoInfoRes.item_list[0]`，
 *    视频优先 `video.bit_rate[]` 最高码率并把 `playwm` 替换为 `play`（无水印原画）；
 *    图文/实况支持 `images[].url_list` 与 `images[].video.play_addr`；
 * 2. 旧版分享接口 `https://www.iesdouyin.com/web/api/v2/aweme/iteminfo/?item_ids={id}`；
 * 3. 原始详情页内联 `window._ROUTER_DATA` / `RENDER_DATA` 兜底。
 */
class DouyinParser : PlatformParser {

    override val platform: Platform = Platform.DOUYIN
    override val id: String = "douyin-local-v1"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val idRegex = Regex("""/(?:video|note|slides)/(\d{6,25})""")
    private val modalIdRegex = Regex("""[?&]modal_id=(\d{6,25})""")

    companion object {
        const val MOBILE_SAFARI_UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1"
    }

    override fun canHandle(url: String): Boolean = true

    override fun parse(url: String, ctx: ParseContext): ParseResult {
        val awemeId = extractAwemeId(url)
        val preferNote = url.contains("/note/", ignoreCase = true) || url.contains("/slides/", ignoreCase = true)
        val mobileHeaders = mapOf(
            "User-Agent" to MOBILE_SAFARI_UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "zh-CN,zh;q=0.9",
            "Referer" to "https://www.iesdouyin.com/"
        )

        // 通道 1（主免登录通道）：移动端分享 SSR 页 iesdouyin.com/share/{video|note}/{id}/ → _ROUTER_DATA
        if (awemeId != null) {
            val routerResult = fetchShareRouterData(awemeId, preferNote, url, mobileHeaders, ctx)
            if (routerResult != null && !routerResult.isEmpty) return routerResult
        }

        val headers = ctx.headersFor(platform, desktop = false) + mapOf(
            "Referer" to "https://www.douyin.com/",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        )

        // 通道 2：旧版分享接口
        if (awemeId != null) {
            val api = "https://www.iesdouyin.com/web/api/v2/aweme/iteminfo/?item_ids=$awemeId"
            val body = runCatching { ctx.http.get(api, headers).body }.getOrNull()
            if (!body.isNullOrBlank() && body.contains("item_list")) {
                val parsed = fromItemInfo(body, url)
                if (!parsed.isEmpty) return parsed
            }
        }

        // 通道 3：详情页内联数据（RENDER_DATA 常为 URL 编码，需先解码）
        val html = runCatching { ctx.http.get(url, headers).body }.getOrNull()
            ?: throw ParseException("无法获取页面内容（抖音可能要求验证）", platform)
        val renderScript = Regex("""<script[^>]+id=["']RENDER_DATA["'][^>]*>([\s\S]*?)</script>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1)?.trim()?.let { UrlUtil.decode(it) }
        val routerJson = HtmlUtil.inlineJson(html, "_ROUTER_DATA")
        if (!routerJson.isNullOrBlank()) {
            val parsed = parseRouterDataJson(routerJson, url, mobileHeaders, "$id-page-router")
            if (parsed != null && !parsed.isEmpty) return parsed
        }
        val blob = routerJson
            ?: renderScript
            ?: HtmlUtil.inlineJson(html, "RENDER_DATA")?.let { UrlUtil.decode(it) }
            ?: html

        val videos = collectVideos(blob, html)
        val images = collectImages(blob, html)
        val title = HtmlUtil.jsonField(blob, "desc").firstOrNull()
            ?: HtmlUtil.meta(html, "og:title")?.substringBefore(" - 抖音")
        val author = HtmlUtil.jsonField(blob, "nickname").firstOrNull()
        val cover = HtmlUtil.meta(html, "og:image") ?: HtmlUtil.jsonField(blob, "cover").firstOrNull()

        val media = buildList {
            videos.forEachIndexed { i, v ->
                add(
                    MediaItem(
                        id = "dy-v-$i",
                        url = v,
                        kind = MediaKind.VIDEO,
                        quality = if (i == 0) "无水印" else "备选 ${i + 1}",
                        rank = 100 - i,
                        container = "mp4",
                        mimeType = "video/mp4",
                        headers = mapOf("Referer" to "https://www.douyin.com/", "User-Agent" to MOBILE_SAFARI_UA),
                        fileNameHint = title
                    )
                )
            }
            images.forEachIndexed { i, u ->
                add(
                    MediaItem(
                        id = "dy-i-$i",
                        url = u,
                        kind = MediaKind.IMAGE,
                        quality = "原图 ${i + 1}",
                        rank = 80 - i,
                        container = "jpeg",
                        headers = mapOf("Referer" to "https://www.douyin.com/", "User-Agent" to MOBILE_SAFARI_UA)
                    )
                )
            }
        }

        if (media.isEmpty()) throw ParseException("未能解析出媒体资源（可能需要登录态或页面结构已更新）", platform)

        return ParserDsl.result(
            platform = platform,
            resolverId = id,
            sourceUrl = url,
            media = media,
            title = title,
            author = author,
            cover = cover,
            source = ParseSource.LOCAL
        )
    }

    internal fun extractAwemeId(url: String): String? =
        idRegex.find(url)?.groupValues?.getOrNull(1)
            ?: modalIdRegex.find(url)?.groupValues?.getOrNull(1)

    private fun fetchShareRouterData(
        awemeId: String,
        preferNote: Boolean,
        sourceUrl: String,
        mobileHeaders: Map<String, String>,
        ctx: ParseContext
    ): ParseResult? {
        val routes = if (preferNote) listOf("note", "video") else listOf("video", "note")
        for (route in routes) {
            val shareUrl = "https://www.iesdouyin.com/share/$route/$awemeId/"
            val resp = runCatching { ctx.http.get(shareUrl, mobileHeaders) }.getOrNull() ?: continue
            val html = resp.body
            if (!resp.isSuccessful || html.isNullOrBlank()) {
                ctx.log(id, "iesdouyin $route 失败: code=${resp.code}")
                continue
            }
            val routerJson = HtmlUtil.inlineJson(html, "_ROUTER_DATA") ?: continue
            val parsed = parseRouterDataJson(routerJson, sourceUrl, mobileHeaders, "$id-share-router")
            if (parsed != null && !parsed.isEmpty) {
                ctx.log(id, "iesdouyin $route _ROUTER_DATA 成功: media=${parsed.media.size}")
                return parsed
            }
        }
        return null
    }

    private fun parseRouterDataJson(
        routerJson: String,
        sourceUrl: String,
        mobileHeaders: Map<String, String>,
        resolverId: String
    ): ParseResult? {
        val root = runCatching { json.parseToJsonElement(routerJson) }.getOrNull() ?: return null
        val item = findAwemeItem(root) ?: return null

        val title = item["desc"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val author = item["author"]?.jsonObject?.get("nickname")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val cover = (item["video"]?.jsonObject?.get("cover")?.jsonObject?.get("url_list") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.firstOrNull { it.startsWith("http") }

        val mediaHeaders = mapOf(
            "User-Agent" to (mobileHeaders["User-Agent"] ?: MOBILE_SAFARI_UA),
            "Referer" to "https://www.iesdouyin.com/"
        )

        val videos = linkedSetOf<String>()
        val bitRateVideos = mutableListOf<Pair<Long, String>>()
        val videoObj = item["video"]?.jsonObject

        // 优先从 bit_rate[] 选择最高码率无水印流
        (videoObj?.get("bit_rate") as? JsonArray)?.forEach { brEl ->
            val brObj = brEl as? JsonObject ?: return@forEach
            val rate = brObj["bit_rate"]?.jsonPrimitive?.longOrNull ?: 0L
            val urls = (brObj["play_addr"]?.jsonObject?.get("url_list") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.map(::toNoWatermarkUrl)
                ?.filter { it.startsWith("http") }
                .orEmpty()
            urls.firstOrNull()?.let { bitRateVideos.add(rate to it) }
        }
        bitRateVideos.sortedByDescending { it.first }.forEach { videos.add(it.second) }

        // 回退 video.play_addr.url_list
        (videoObj?.get("play_addr")?.jsonObject?.get("url_list") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.map(::toNoWatermarkUrl)
            ?.filter { it.startsWith("http") }
            ?.forEach { videos.add(it) }

        val images = linkedSetOf<String>()
        val liveVideos = linkedSetOf<String>()
        (item["images"] as? JsonArray)?.forEach { imgEl ->
            val imgObj = imgEl as? JsonObject ?: return@forEach
            val imgUrl = (imgObj["url_list"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.firstOrNull { it.startsWith("http") }
            if (imgUrl != null) images.add(imgUrl)
            val liveUrl = (imgObj["video"]?.jsonObject?.get("play_addr")?.jsonObject?.get("url_list") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.map(::toNoWatermarkUrl)
                ?.firstOrNull { it.startsWith("http") }
            if (liveUrl != null) liveVideos.add(liveUrl)
        }

        val media = buildList {
            if (images.isEmpty()) {
                videos.forEachIndexed { i, v ->
                    val label = if (i == 0 && bitRateVideos.isNotEmpty()) {
                        val height = (videoObj?.get("height") as? JsonPrimitive)?.intOrNull
                        if (height != null && height > 0) "无水印 ${height}p" else "无水印原画"
                    } else if (i == 0) "无水印" else "备选 ${i + 1}"
                    add(
                        MediaItem(
                            id = "dy-r-v-$i",
                            url = v,
                            kind = MediaKind.VIDEO,
                            quality = label,
                            rank = 100 - i,
                            container = "mp4",
                            mimeType = "video/mp4",
                            headers = mediaHeaders,
                            fileNameHint = title
                        )
                    )
                }
            }
            images.forEachIndexed { i, u ->
                add(
                    MediaItem(
                        id = "dy-r-i-$i",
                        url = u,
                        kind = MediaKind.IMAGE,
                        quality = if (images.size == 1) "原图" else "原图 ${i + 1}",
                        rank = 90 - i,
                        container = guessImageExt(u),
                        headers = mediaHeaders,
                        fileNameHint = if (images.size == 1) title else title?.let { "${it}_${i + 1}" }
                    )
                )
            }
            liveVideos.forEachIndexed { i, v ->
                add(
                    MediaItem(
                        id = "dy-r-lv-$i",
                        url = v,
                        kind = MediaKind.VIDEO,
                        quality = if (liveVideos.size == 1) "实况动图" else "实况动图 ${i + 1}",
                        rank = 80 - i,
                        container = "mp4",
                        mimeType = "video/mp4",
                        headers = mediaHeaders,
                        fileNameHint = title?.let { "${it}_live_${i + 1}" }
                    )
                )
            }
        }

        if (media.isEmpty()) return null
        return ParserDsl.result(
            platform = platform,
            resolverId = resolverId,
            sourceUrl = sourceUrl,
            media = media,
            title = title,
            author = author,
            cover = cover ?: images.firstOrNull(),
            source = ParseSource.LOCAL
        )
    }

    /** 动态递归遍历 loaderData，定位包含 videoInfoRes.item_list 或 item_list 的首个作品节点 */
    private fun findAwemeItem(el: JsonElement): JsonObject? {
        if (el is JsonObject) {
            val videoInfoRes = el["videoInfoRes"] as? JsonObject
            val infoItem = (videoInfoRes?.get("item_list") as? JsonArray)?.firstOrNull() as? JsonObject
            if (infoItem != null) return infoItem

            val directItem = (el["item_list"] as? JsonArray)?.firstOrNull() as? JsonObject
            if (directItem != null && (directItem.containsKey("video") || directItem.containsKey("images"))) {
                return directItem
            }

            // 优先遍历 loaderData 提高命中效率
            (el["loaderData"] as? JsonElement)?.let { findAwemeItem(it) }?.let { return it }
            for ((k, v) in el) {
                if (k == "loaderData") continue
                findAwemeItem(v)?.let { return it }
            }
        } else if (el is JsonArray) {
            for (child in el) {
                findAwemeItem(child)?.let { return it }
            }
        }
        return null
    }

    private fun toNoWatermarkUrl(raw: String): String =
        raw.replace("/playwm/", "/play/").replace("playwm", "play")

    private fun guessImageExt(url: String): String {
        val ext = url.substringBefore('?').substringAfterLast('.', "").lowercase()
        return if (ext in setOf("jpg", "jpeg", "png", "webp", "heic")) ext else "jpeg"
    }

    private fun fromItemInfo(body: String, url: String): ParseResult {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
        val item = root?.get("item_list")?.jsonArray?.firstOrNull()?.jsonObject

        val videos = linkedSetOf<String>()
        val images = linkedSetOf<String>()

        if (item != null) {
            (item["video"]?.jsonObject?.get("play_addr")?.jsonObject?.get("url_list") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.map { it.replace("playwm", "play") }
                ?.filter { it.startsWith("http") }
                ?.forEach { videos.add(it) }

            (item["images"] as? JsonArray)?.forEach { el ->
                val u = (el.jsonObject["url_list"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    ?.firstOrNull { it.startsWith("http") }
                if (u != null) images.add(u)
            }
        } else {
            extractUrlLists(body).forEach { u ->
                if (u.contains("douyinpic")) images.add(u)
                else videos.add(u.replace("playwm", "play"))
            }
        }

        val title = item?.get("desc")?.jsonPrimitive?.contentOrNull
            ?: HtmlUtil.jsonField(body, "desc").firstOrNull()
        val author = item?.get("author")?.jsonObject?.get("nickname")?.jsonPrimitive?.contentOrNull
            ?: HtmlUtil.jsonField(body, "nickname").firstOrNull()
        val cover = (item?.get("video")?.jsonObject?.get("cover")?.jsonObject?.get("url_list") as? JsonArray)
            ?.firstOrNull()?.jsonPrimitive?.contentOrNull
            ?: images.firstOrNull()

        val media = buildList {
            videos.forEachIndexed { i, v ->
                add(
                    MediaItem(
                        id = "dy-api-v-$i",
                        url = v,
                        kind = MediaKind.VIDEO,
                        quality = if (i == 0) "无水印" else "备用源",
                        rank = 100 - i,
                        container = "mp4",
                        mimeType = "video/mp4",
                        headers = mapOf("Referer" to "https://www.douyin.com/")
                    )
                )
            }
            images.forEachIndexed { i, u ->
                add(
                    MediaItem(
                        id = "dy-api-i-$i",
                        url = u,
                        kind = MediaKind.IMAGE,
                        quality = "原图 ${i + 1}",
                        rank = 70 - i,
                        container = "jpeg"
                    )
                )
            }
        }

        return ParserDsl.result(
            platform = platform,
            resolverId = "$id-api",
            sourceUrl = url,
            media = media,
            title = title,
            author = author,
            cover = cover,
            source = ParseSource.OFFICIAL
        )
    }

    private fun extractUrlLists(text: String): List<String> {
        val out = linkedSetOf<String>()
        Regex(""""url_list"\s*:\s*\[(.*?)\]""").findAll(text).forEach { m ->
            Regex(""""((?:[^"\\]|\\.)*)"""").findAll(m.groupValues[1]).forEach { u ->
                val decoded = HtmlUtil.unescapeJsonOf(u.groupValues[1])
                if (decoded.startsWith("http")) out.add(decoded)
            }
        }
        return out.toList()
    }

    private fun collectVideos(blob: String, html: String): List<String> {
        val out = linkedSetOf<String>()
        Regex(""""play_addr"\s*:\s*\{[\s\S]{0,1200}?"url_list"\s*:\s*\[(.*?)\]""").findAll(blob).forEach { m ->
            Regex(""""((?:[^"\\]|\\.)*)"""").findAll(m.groupValues[1]).forEach { u ->
                val decoded = HtmlUtil.unescapeJsonOf(u.groupValues[1]).replace("playwm", "play")
                if (decoded.startsWith("http") && !decoded.contains("douyinpic")) out.add(decoded)
            }
        }
        Regex("""(https?:[^"'\s\\]*douyinvod\.com[^"'\s\\]*)""")
            .findAll(blob).forEach { out.add(HtmlUtil.unescapeJsonOf(it.groupValues[1])) }
        HtmlUtil.findVideoSources(html).forEach { out.add(it) }
        return out.filter { it.startsWith("http") }.distinct()
    }

    private fun collectImages(blob: String, html: String): List<String> {
        val out = linkedSetOf<String>()
        extractUrlLists(blob).filter { it.contains("douyinpic") }.forEach { out.add(it) }
        Regex("""(https://p\d?[a-z0-9.\-]*douyinpic\.com/[^"'\s\\]+?)(\?[^"'\s\\]*)?""")
            .findAll(blob).forEach { out.add(HtmlUtil.unescapeJsonOf(it.groupValues[1])) }
        Regex("""(https://[a-z0-9.\-]*douyinpic\.com/[^"'\s\\]+?)(\?[^"'\s\\]*)?""")
            .findAll(html).forEach { out.add(HtmlUtil.unescapeJsonOf(it.groupValues[1])) }
        return out.distinct().take(20)
    }
}
