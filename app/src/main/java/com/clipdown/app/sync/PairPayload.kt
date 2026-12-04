package com.clipdown.app.sync

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * 电脑扩展展示二维码，手机 App 用摄像头扫描后确认本机连接信息。
 * MV3 扩展不能监听端口，因此实际数据连接始终是电脑主动访问手机的 SyncServer。
 *
 * 载荷格式（兼容两种键名）：
 * - `clipdown://pair?url=http://IP:PORT&pin=123456&token=...`（新，推荐）
 * - `clipdown://pair?pc=http://IP:PORT&token=...`（旧，仅含地址时按地址解析）
 */
data class PairPayloadData(
    /** 手机（本机）的局域网服务地址 */
    val phoneUrl: String,
    /** 6 位配对 PIN，可能为空（旧载荷） */
    val pin: String,
    /** 一次性配对令牌，仅用于展示与防误扫 */
    val token: String
) {
    fun mismatchReason(actualUrl: String, actualPin: String): String? = when {
        !pin.matches(Regex("\\d{6}")) -> "二维码缺少完整的 6 位 PIN"
        phoneUrl.trimEnd('/') != actualUrl.trimEnd('/') -> "电脑记录的手机地址已变化，请点「刷新二维码」后重新扫描"
        pin != actualPin -> "二维码中的 PIN 已过期，请在电脑刷新二维码后重新扫描"
        else -> null
    }
}

object PairPayload {

    fun build(phoneUrl: String, pin: String): String? {
        val url = phoneUrl.trim().trimEnd('/')
        val normalizedPin = pin.trim()
        if (!isValidHttpUrl(url) || !normalizedPin.matches(Regex("\\d{6}"))) return null
        val encodedUrl = URLEncoder.encode(url, "UTF-8")
        return "clipdown://pair?url=$encodedUrl&pin=$normalizedPin"
    }

    /**
     * 解析扫码文本。只接受 `clipdown://pair`，其余形态返回 null，
     * 避免把旧版「手机→电脑」口令误当成本方向。
     */
    fun parse(text: String?): PairPayloadData? {
        val raw = text?.trim() ?: return null
        if (!raw.startsWith("clipdown://pair", ignoreCase = true)) return null
        val query = raw.substringAfter('?', "")
        if (query.isBlank()) return null

        val params = query.split('&').mapNotNull { pair ->
            val i = pair.indexOf('=')
            if (i <= 0) null else decode(pair.substring(0, i)) to decode(pair.substring(i + 1))
        }.toMap()

        val url = params["url"] ?: params["pc"] ?: return null
        if (!isValidHttpUrl(url)) return null
        return PairPayloadData(
            phoneUrl = url.trimEnd('/'),
            pin = params["pin"].orEmpty().filter { it.isDigit() }.take(6),
            token = params["token"].orEmpty()
        )
    }

    /** 地址形态校验：http(s) + 合法 host（端口可缺省） */
    fun isValidHttpUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host ?: return false
        if (host.isBlank()) return false
        return uri.port == -1 || uri.port in 1..65535
    }

    private fun decode(s: String): String =
        runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
}
