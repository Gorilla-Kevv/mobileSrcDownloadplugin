package com.clipdown.parser.core

import com.clipdown.parser.model.Platform
import java.net.IDN
import java.net.URI
import java.net.URLDecoder

/**
 * URL 提取与归一化工具。
 *
 * 剪贴板里的文本形态非常多样（中文文案 + 短链 + emoji + 无协议头），
 * 因此这里不追求"标准 URL 解析"，而是先做宽松召回，再做归一化收敛。
 */
object UrlUtil {

    /**
     * 带协议头的链接，含无协议的 www 形式。
     * 尾部刻意排除中文标点与常见收尾符号，避免把文案一起吃进来。
     */
    private val URL_PATTERN =
        Regex("""(?:https?://|www\.)[A-Za-z0-9\-._~%]+(?::\d+)?(?:/[^\s"'<>“”‘’，。；;！？\]】]*)?""", RegexOption.IGNORE_CASE)

    /** 无协议头的裸域名，如 xhslink.com/a/xxx、v.douyin.com/xxx */
    private val BARE_HOST_PATTERN =
        Regex("""(?<![A-Za-z0-9.\-/:])((?:[a-z0-9](?:[a-z0-9\-]*[a-z0-9])?\.)+(?:com|cn|net|org|io|tv|co|me|link|watch|be|app)(?:/[^\s"'<>“”‘’，。；;！？\]】]*)?)""", RegexOption.IGNORE_CASE)

    private val TRACKING_PARAMS = setOf(
        "igshid", "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content",
        "ref", "ref_src", "ref_url", "s", "t", "si", "feature", "src", "share_id",
        "share_from", "share_medium", "share_plat", "share_source", "share_tag", "share_times",
        "spm_id_from", "from_spmid", "vd_source", "unique_k", "_r", "chksm", "scene",
        "entry", "source", "apptime", "gid", "tt_from", "iid", "region", "mid", "ug",
        "xsec_source", "share_token", "b_id", "from_source", "share_type"
    )

    /**
     * 「会轮换」的鉴权/签名参数：**解析链路必须保留**（没有 xsec_token 小红书直接拒绝），
     * 但**去重链路必须忽略**——同一条笔记被不同人分享、或隔几天再复制一次，
     * 这些值都会变，带着它们比对会让「已解析过」的提醒永远匹配不上。
     */
    private val VOLATILE_PARAMS = setOf(
        "xsec_token", "xsec_source", "share_token", "sign", "sig", "signature",
        "expires", "expire", "ts", "timestamp", "auth_key", "token", "nonce"
    )

    /** 小红书笔记 ID 提取：/explore/<id>、/discovery/item/<id>、/notes/<id> */
    private val XHS_NOTE_ID = Regex(
        """/(?:explore|discovery/item|notes)/([0-9a-fA-F]{16,32})"""
    )

    /** 从任意文本中召回第一个候选链接 */
    fun extractFirst(text: String?): String? = extractAll(text).firstOrNull()

    /** 从任意文本中召回所有候选链接（保持出现顺序，去重） */
    fun extractAll(text: String?): List<String> {
        if (text.isNullOrBlank()) return emptyList()
        val raw = preprocess(text)
        val found = linkedSetOf<String>()
        val coveredRanges = mutableListOf<IntRange>()
        URL_PATTERN.findAll(raw).forEach { m ->
            coveredRanges += m.range
            found.add(trimTrailingPunctuation(m.value))
        }
        BARE_HOST_PATTERN.findAll(raw).forEach { m ->
            val insideExisting = coveredRanges.any { m.range.first >= it.first && m.range.last <= it.last }
            if (!insideExisting) {
                found.add("https://${trimTrailingPunctuation(m.value)}")
            }
        }
        return found.filter { it.length > 12 }
    }

    private fun trimTrailingPunctuation(raw: String): String {
        var s = raw.trimEnd('.', ',', ';', '!', ')')
        // 保留成对括号的 URL（如维基百科），只剥掉尾部多出的未闭合 ')'
        val openParens = raw.count { it == '(' }
        val closeParens = s.count { it == ')' }
        if (openParens > closeParens && raw.endsWith(')')) {
            s = raw.trimEnd('.', ',', ';', '!')
        }
        return s
    }

    /**
     * 文本预处理：还原被转义的字符、剥离 emoji 与零宽字符。
     * 小红书/抖音的分享文案常把链接包裹在表情之间，直接跑正则容易截断。
     */
    private fun preprocess(text: String): String = text
        .replace(' ', ' ')
        .replace('​', ' ')
        .replace('﻿', ' ')
        .replace("\\/", "/")
        .replace("&amp;", "&")
        .replace("\n", " ")
        .replace("\r", " ")

    /** 归一化：补协议头、Punycode、剔除跟踪参数、统一末尾斜杠（严格保留原始百分号编码） */
    fun normalize(raw: String): String {
        var s = raw.trim().trimEnd('/')
        if (s.startsWith("//")) s = "https:$s"
        if (!s.contains("://")) s = "https://$s"
        val uri = runCatching { URI(s) }.getOrNull() ?: return s
        val host = runCatching { IDN.toASCII(uri.host ?: return s) }.getOrNull() ?: uri.host ?: return s
        // X 的 /mediaViewer 是同一推文的媒体查看视图：剥掉后与作品页共用识别记忆，
        // 避免"播放视频→地址栏变体→绕过去重反复弹窗"
        val path = (uri.rawPath ?: "").replace(Regex("/mediaViewer/?$", RegexOption.IGNORE_CASE), "")
        val kept = (uri.rawQuery ?: "").split('&').filter { q ->
            val name = q.substringBefore('=')
            name.isNotEmpty() && name !in TRACKING_PARAMS
        }
        val query = if (kept.isEmpty()) "" else kept.joinToString("&").let { "?$it" }
        return "${uri.scheme}://$host${if (uri.port != -1) ":${uri.port}" else ""}${path.trimEnd('/')}$query"
    }

    /**
     * 去重键（dedup key）：用于「已解析过该链接」的长期比对判定。
     */
    fun dedupKey(raw: String): String {
        val base = stripVolatile(normalize(raw))
        val noteId = XHS_NOTE_ID.find(pathOf(base))?.groupValues?.getOrNull(1)
        return if (noteId != null) "xhs:note:${noteId.lowercase()}" else base
    }

    /** 剥掉 query 中所有会轮换的鉴权/签名参数（保留其余业务参数并稳定排序，保持原始编码） */
    private fun stripVolatile(normalized: String): String {
        val uri = runCatching { URI(normalized) }.getOrNull() ?: return normalized
        val kept = (uri.rawQuery ?: "").split('&')
            .filter { q ->
                val name = q.substringBefore('=')
                name.isNotEmpty() && name !in VOLATILE_PARAMS && name !in TRACKING_PARAMS
            }
            .sorted()
        val query = if (kept.isEmpty()) "" else kept.joinToString("&").let { "?$it" }
        val host = uri.host ?: return normalized
        return "${uri.scheme}://$host${if (uri.port != -1) ":${uri.port}" else ""}${(uri.rawPath ?: "").trimEnd('/')}$query"
    }

    fun hostOf(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return ""
        val withScheme = when {
            trimmed.startsWith("//") -> "https:$trimmed"
            !trimmed.contains("://") && !trimmed.startsWith("/") -> "https://$trimmed"
            else -> trimmed
        }
        return runCatching { URI(withScheme).host?.lowercase().orEmpty() }.getOrDefault("")
    }

    fun pathOf(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return ""
        val withScheme = when {
            trimmed.startsWith("//") -> "https:$trimmed"
            !trimmed.contains("://") && !trimmed.startsWith("/") -> "https://$trimmed"
            else -> trimmed
        }
        return runCatching { URI(withScheme).path.orEmpty() }.getOrDefault("")
    }

    /**
     * 匹配平台：严格仅按 host 精确/后缀匹配。
     * 不再对未知域名做 pathHints 猜平台——否则任意第三方域名只要带 `/explore/`、`/video/`、`/watch`
     * 就会被路由到对应平台解析器，导致用户 Cookie 泄露到第三方站点。
     */
    fun detectPlatform(url: String): Platform? {
        val host = hostOf(url)
        return Platform.matchHost(host)
    }

    fun isShortLink(url: String): Boolean {
        val p = detectPlatform(url) ?: return false
        val host = hostOf(url)
        if (p.shortHosts.any { host == it || host.endsWith(".$it") }) return true
        if (p == Platform.FACEBOOK && pathOf(url).startsWith("/share/", ignoreCase = true)) return true
        return false
    }

    /**
     * SSRF 与协议安全校验：仅放行 http/https，并拒绝本机回环、私网、链路本地地址与内部域名。
     */
    fun isSafeExternalUrl(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val rawHost = uri.host?.lowercase()?.trim('[', ']')?.trimEnd('.') ?: return false
        if (rawHost.isBlank()) return false
        if (rawHost == "localhost" || rawHost.endsWith(".localhost") ||
            rawHost.endsWith(".local") || rawHost.endsWith(".internal")
        ) return false
        if (isPrivateOrLoopbackIp(rawHost)) return false
        return true
    }

    private fun isPrivateOrLoopbackIp(host: String): Boolean {
        // IPv4 字面量
        val ipv4 = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""").matchEntire(host)
        if (ipv4 != null) {
            val a = ipv4.groupValues[1].toIntOrNull() ?: return true
            val b = ipv4.groupValues[2].toIntOrNull() ?: return true
            val c = ipv4.groupValues[3].toIntOrNull() ?: return true
            val d = ipv4.groupValues[4].toIntOrNull() ?: return true
            if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return true
            return a == 0 ||
                a == 10 ||
                a == 127 ||
                (a == 100 && b in 64..127) ||
                (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                a >= 224
        }
        // IPv6 字面量（含映射 IPv4）
        if (host.contains(':')) {
            if (host == "::" || host == "::1") return true
            if (host.startsWith("fe80:") || host.startsWith("fc") || host.startsWith("fd") || host.startsWith("ff")) {
                return true
            }
            if (host.startsWith("::ffff:")) {
                val mapped = host.removePrefix("::ffff:")
                if (isPrivateOrLoopbackIp(mapped)) return true
            }
        }
        return false
    }

    /** 百分号解码（用于从重定向 URL 中还原真实链接） */
    fun decode(s: String): String = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    /** 生成文件名友好的标题 */
    fun sanitizeFileName(name: String, fallback: String = "clipdown"): String {
        val cleaned = name.replace(Regex("""[\\/:*?"<>|\n\r\t]"""), "_")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trimEnd('.')
        return if (cleaned.length <= 1) fallback else cleaned.take(60)
    }
}
