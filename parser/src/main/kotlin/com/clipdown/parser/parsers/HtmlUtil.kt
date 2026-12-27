package com.clipdown.parser.parsers

/**
 * 网页解析通用工具。
 *
 * 各平台的 SSR 数据结构变动频繁，这里统一用"宽松正则 + JSON 导航"的组合策略，
 * 而不是严格依赖某一套 DOM 结构，以提高对页面改版的容错性。
 */
object HtmlUtil {

    /**
     * 提取 meta 内容。同时兼容 `content` 在 `property` 之前或之后的两种写法。
     */
    fun meta(html: String, property: String): String? {
        val p = property.replace(Regex("""[.*+?^${'$'}{}()|\[\]\\]""")) { "\\${it.value}" }
        val tag = Regex(
            """<meta[^>]*?(?:property|name|itemprop)\s*=\s*["']${p}["'][^>]*>""",
            RegexOption.IGNORE_CASE
        ).find(html)?.value
            ?: Regex(
                """<meta[^>]*?content\s*=\s*["']([^"']*)["'][^>]*?(?:property|name|itemprop)\s*=\s*["']${p}["'][^>]*>""",
                RegexOption.IGNORE_CASE
            ).find(html)?.value
            ?: return null
        return Regex("""content\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)
            .find(tag)?.groupValues?.getOrNull(1)?.unescapeHtml()
    }

    fun title(html: String): String? =
        Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1)?.unescapeHtml()?.trim()?.takeIf { it.isNotBlank() }
            ?: meta(html, "og:title")

    /** 抓取页面上所有 mp4/m3u8 直链（video 标签、source 标签、JSON 字段兜底） */
    fun findVideoSources(html: String): List<String> {
        val out = linkedSetOf<String>()
        Regex("""<video[^>]+src\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { out.add(it.groupValues[1].unescapeHtml()) }
        Regex("""<source[^>]+src\s*=\s*["']([^"']+\.(?:mp4|m3u8|webm|mov)[^"']*)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { out.add(it.groupValues[1].unescapeHtml()) }
        Regex("""["'](https?:[^"']+?\.(?:mp4|m3u8)(?:\?[^"']*)?)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { out.add(it.groupValues[1].unescapeHtml()) }
        return out.filter { it.startsWith("http") }
    }

    /** 抓取页面上所有图片直链（用于图集兜底） */
    fun findImages(html: String, limit: Int = 20): List<String> {
        val out = linkedSetOf<String>()
        Regex("""["'](https?:[^"']+?\.(?:jpg|jpeg|png|webp)(?:\?[^"']*)?)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { out.add(it.groupValues[1].unescapeHtml()) }
        return out.filter { it.startsWith("http") }.take(limit)
    }

    /**
     * 抽取页面内嵌 JSON 变量。
     * 支持 `window.__INITIAL_STATE__ = {...}`、`var $render_data = [...]` 等常见写法，
     * 通过括号配对来截取完整的 JSON 片段，避免简单正则截断。
     */
    fun inlineJson(html: String, varName: String): String? {
        val escaped = Regex.escape(varName)
        val start = Regex("""${escaped}\s*=\s*""").find(html) ?: return null
        var i = start.range.last + 1
        while (i < html.length && html[i].isWhitespace()) i++
        if (i >= html.length) return null
        val open = html[i]
        val close = when (open) {
            '{' -> '}'
            '[' -> ']'
            else -> return null
        }
        var depth = 0
        var quote: Char? = null
        var escapedChar = false
        val end = i
        for (p in i until html.length) {
            val c = html[p]
            when {
                escapedChar -> escapedChar = false
                c == '\\' && quote != null -> escapedChar = true
                quote != null -> if (c == quote) quote = null
                c == '"' || c == '\'' -> quote = c
                c == open -> depth++
                c == close -> {
                    depth--
                    if (depth == 0) return html.substring(end, p + 1)
                }
            }
        }
        return null
    }

    /**
     * 抓取形如 "key":"value" 的 JSON 字段（含转义写法 \"key\":\"value\"，值中允许 \uXXXX 与 \/ 等转义序列）。
     *
     * 分两段匹配，**先带引号、再无引号**：
     * 1. 带引号的值：惰性 `[^"\\]|\\.` + 要求值后紧跟分隔符（`,`/`}`/`]` 或文本结尾）。
     *    `"`/`\` 被排除在字符类外，`\"` 这类转义引号由 `\\.` 吃掉，不会被误判为值结尾；
     *    后瞻分隔符保证不会提前收尾——曾因"结尾引号可选 + 惰性"把含引号的标题截断成前半段。
     * 2. 无引号的值（数字/布尔/null，如 SSR 的 `"posted":4127`）：**必须单独一段**。
     *    否则第 1 段的可选结尾引号会吃掉下一个键的开引号，后瞻随即失败，整条匹配作废——
     *    实测 `"posted":4127,"liked":...` 取不到值。
     */
    fun jsonField(text: String, key: String): List<String> {
        val escaped = Regex.escape(key)
        val quoted = Regex("""\\?"${escaped}\\?"\s*:\s*\\?"((?:[^"\\]|\\.)*?)\\?"\s*(?=[,}\]]|$)""")
        val hits = quoted.findAll(text).map { it.groupValues[1] }.toList()
        if (hits.isNotEmpty()) return hits.map { it.unescapeJson() }

        val bare = Regex("""\\?"${escaped}\\?"\s*:\s*([^,}\]\s"]+)\s*(?=[,}\]]|$)""")
        return bare.findAll(text).map { it.groupValues[1] }.toList()
    }

    /** 普通函数形态的 HTML 反转义，便于跨类调用（避免成员扩展函数的调用歧义） */
    fun unescapeHtmlOf(s: String): String = s.unescapeHtml()

    fun unescapeJsonOf(s: String): String = s.unescapeJson()

    fun String.unescapeHtml(): String = this
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&#x27;", "'")
        .replace("\\/", "/")

    /**
     * 单遍逐字符 JSON 字符串反转义。
     *
     * 同时兼容标准单层转义（`\/`、`\n`、`\"`、`\uXXXX`）以及 IG 页面常见的 JSON-in-JS 双重编码
     * （`\\/`、`\\u0025`、`\\n`、`\\"`），同时避免多遍 replace 把字面 `\\\\n` 错改成换行。
     */
    fun String.unescapeJson(): String {
        val sb = StringBuilder(length)
        var i = 0
        while (i < length) {
            val c = this[i]
            if (c == '\\' && i + 1 < length) {
                val n = this[i + 1]
                if (n == '\\') {
                    // 双反斜杠：若紧接 JSON-in-JS 二重转义序列（如 \\/、\\uXXXX、\\n、\\"），一步还原
                    val n2 = if (i + 2 < length) this[i + 2] else null
                    when (n2) {
                        'u' -> {
                            if (i + 6 < length) {
                                val cp = substring(i + 3, i + 7).toIntOrNull(16)
                                if (cp != null) {
                                    sb.append(cp.toChar())
                                    i += 7
                                    continue
                                }
                            }
                            sb.append('\\')
                            i += 2
                        }
                        '/' -> { sb.append('/'); i += 3 }
                        'n' -> { sb.append('\n'); i += 3 }
                        'r' -> { sb.append('\r'); i += 3 }
                        't' -> { sb.append('\t'); i += 3 }
                        'b' -> { sb.append('\b'); i += 3 }
                        'f' -> { sb.append('\u000C'); i += 3 }
                        '"' -> { sb.append('"'); i += 3 }
                        else -> { sb.append('\\'); i += 2 }
                    }
                } else {
                    when (n) {
                        'u' -> {
                            if (i + 5 < length) {
                                val cp = substring(i + 2, i + 6).toIntOrNull(16)
                                if (cp != null) {
                                    sb.append(cp.toChar())
                                    i += 6
                                    continue
                                }
                            }
                            sb.append(c)
                            i++
                        }
                        '/' -> { sb.append('/'); i += 2 }
                        'n' -> { sb.append('\n'); i += 2 }
                        'r' -> { sb.append('\r'); i += 2 }
                        't' -> { sb.append('\t'); i += 2 }
                        'b' -> { sb.append('\b'); i += 2 }
                        'f' -> { sb.append('\u000C'); i += 2 }
                        '"' -> { sb.append('"'); i += 2 }
                        else -> { sb.append(c); i++ }
                    }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString().replace("&amp;", "&")
    }
}
