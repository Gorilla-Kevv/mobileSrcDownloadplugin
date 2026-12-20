package com.clipdown.parser

import com.clipdown.parser.parsers.XParser
import okhttp3.Headers.Companion.headersOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class XParserTest {

    private val parser = XParser()

    @Test
    fun `canHandle 匹配 status 链接`() {
        assertTrue(parser.canHandle("https://x.com/astro_anil/status/2094077925989515691"))
        assertTrue(parser.canHandle("https://twitter.com/a/statuses/123456"))
        assertTrue(!parser.canHandle("https://x.com/home"))
    }

    /**
     * guest token 已知答案：该 token 在 2026-09-27 经真实 syndication 接口验证可用
     * （返回 200 且携带完整 mediaDetails）。
     */
    @Test
    fun `guestToken 已知答案`() {
        assertEquals("52qqmtfi7esad5b", parser.guestToken("2094077925989515691"))
    }

    @Test
    fun `guestToken 无点无零且可复现`() {
        val t1 = parser.guestToken("2103834028164239865")
        val t2 = parser.guestToken("2103834028164239865")
        assertEquals(t1, t2)
        assertTrue(!t1.contains("."))
        assertTrue(!t1.contains("0"))
    }

    @Test
    fun `解析真实 syndication 响应 提取视频变体`() {
        val fixture = fixture("syndication_video_tweet.json")
        val http = FakeHttp { if (it.contains("cdn.syndication.twimg.com")) ok(fixture) else notFound() }
        val result = parser.parse(
            "https://x.com/astro_anil/status/2094077925989515691",
            testContext(http)
        )

        val videos = result.media.filter { it.kind.name == "VIDEO" }
        assertTrue("应有视频变体: ${result.media.map { it.kind }}", videos.isNotEmpty())
        assertEquals("Anil Menon", result.author)
        assertTrue(result.title!!.contains("Chez ISS"))
        assertEquals("x-syndication-v1", result.resolverId)
        // 变体按码率降序
        assertTrue(videos.first().rank >= videos.last().rank)
    }

    @Test
    fun `无媒体推文抛业务异常`() {
        val noMedia = """{"text":"纯文本推文","user":{"name":"a","screen_name":"a"}}"""
        val http = FakeHttp { if (it.contains("syndication")) ok(noMedia) else notFound() }
        val err = runCatching {
            parser.parse("https://x.com/a/status/2094077925989515691", testContext(http))
        }.exceptionOrNull()
        assertTrue(err!!.message!!.contains("没有可下载的媒体"))
    }

    @Test
    fun `敏感内容推文给出明确文案`() {
        // 敏感内容推文：公开接口 200 返回但不下发媒体（2026-10 实测），entities.media 只剩 t.co
        val body = """{"text":"x","possibly_sensitive":true,"entities":{"media":[{"url":"https://t.co/xyz"}]},"user":{"name":"a"}}"""
        val http = FakeHttp { if (it.contains("syndication")) ok(body) else notFound() }
        val err = runCatching {
            parser.parse("https://x.com/a/status/2094077925989515691", testContext(http))
        }.exceptionOrNull()
        assertTrue("应提示敏感内容: ${err?.message}", err!!.message!!.contains("敏感内容"))
    }

    @Test
    fun `敏感内容推文 走 fxTwitter 镜像兜底拿到原图`() {
        // syndication 对敏感内容推文 200 但不给媒体 → 兜底镜像返回 pbs 直链
        val tweetResult = """{"text":"x","possibly_sensitive":true,"entities":{"media":[{"url":"https://t.co/xyz"}]},"user":{"name":"a"}}"""
        val fx = """
            {"code":200,"message":"OK","tweet":{"id":"2094077925989515691","author":{"screen_name":"a"},
             "media":{"all":[{"type":"photo","url":"https://pbs.twimg.com/media/HUHaKxjW4AAKpQt.jpg?name=orig"}]}}}
        """.trimIndent()
        val http = FakeHttp(route = { req ->
            when {
                req.contains("syndication") -> ok(tweetResult)
                req.contains("fxtwitter") -> ok(fx)
                else -> notFound()
            }
        })
        val r = parser.parse("https://x.com/a/status/2094077925989515691", testContext(http))
        val img = r.media.single()
        assertEquals("IMAGE", img.kind.name)
        assertTrue("应拿镜像直链: ${img.url}", img.url.startsWith("https://pbs.twimg.com/media/"))
        assertTrue("应带兜底说明: ${r.warning}", r.warning?.contains("fxTwitter") == true)
    }

    @Test
    fun `解析真实 syndication 图片推文 提取原图`() {
        // photos[].url → pbs.twimg.com 直链（photo_info 已被上游移除）
        val body = """
            {"text":"photo tweet","user":{"name":"NASA"},
             "photos":[{"url":"https://pbs.twimg.com/media/HUHaKxjW4AAKpQt.jpg","width":3072,"height":4096}]}
        """.trimIndent()
        val http = FakeHttp { if (it.contains("syndication")) ok(body) else notFound() }
        val r = parser.parse("https://x.com/a/status/2094077925989515691", testContext(http))
        val img = r.media.single()
        assertEquals("IMAGE", img.kind.name)
        assertTrue("应拼接 orig 原图参数: ${img.url}", img.url.endsWith("?format=jpg&name=orig"))
    }

    // ── 阶段 85：混合推文（图+视频）必须两类都拿到 ─────────────────────────────

    /**
     * 用户反馈的核心场景：推文同时有视频和图片，但 syndication 只下发 photos[]，
     * 不下发 video_info.variants。旧实现因为 `media.isEmpty()` 为 false 而跳过兜底，
     * 导致视频永远丢失。现在必须走 fxTwitter 把视频补回来。
     */
    @Test
    fun `混合推文 syndication 只给图片时 由镜像补齐视频`() {
        val syndication = """
            {"text":"mixed tweet","user":{"name":"Mixed"},
             "entities":{"media":[{"url":"https://t.co/abc"}]},
             "photos":[{"url":"https://pbs.twimg.com/media/AAA.jpg"}]}
        """.trimIndent()
        val fx = """
            {"code":200,"tweet":{"id":"2094077925989515691",
             "media":{"all":[
               {"type":"photo","url":"https://pbs.twimg.com/media/AAA.jpg?name=orig"},
               {"type":"video","variants":[
                 {"url":"https://video.twimg.com/ext_tw_video/1/pu/vid/720x1280/high.mp4","bitrate":2176000},
                 {"url":"https://video.twimg.com/ext_tw_video/1/pu/vid/480x854/low.mp4","bitrate":632000}
               ]}
             ]}}}
        """.trimIndent()
        val http = FakeHttp(route = { req ->
            when {
                req.contains("syndication") -> ok(syndication)
                req.contains("fxtwitter") -> ok(fx)
                else -> notFound()
            }
        })
        val r = parser.parse("https://x.com/a/status/2094077925989515691", testContext(http))

        val videos = r.media.filter { it.kind.name == "VIDEO" }
        val images = r.media.filter { it.kind.name == "IMAGE" }
        assertTrue("混合推文必须解析出视频: ${r.media.map { it.kind }}", videos.isNotEmpty())
        assertTrue("混合推文必须保留图片", images.isNotEmpty())
        assertEquals("视频应有两个清晰度变体", 2, videos.size)
        assertTrue("应说明由镜像补齐: ${r.warning}", r.warning?.contains("补齐") == true)
    }

    /** 反向场景：syndication 只给视频、缺图片，也要由镜像补图 */
    @Test
    fun `混合推文 syndication 只给视频时 由镜像补齐图片`() {
        val syndication = """
            {"text":"mixed","user":{"name":"M"},
             "entities":{"media":[{"url":"https://t.co/abc"}]},
             "mediaDetails":[{"video_info":{"variants":[
               {"url":"https://video.twimg.com/a/high.mp4","content_type":"video/mp4","bitrate":2000000}
             ]}}]}
        """.trimIndent()
        val fx = """
            {"code":200,"tweet":{"media":{"all":[
               {"type":"video","variants":[{"url":"https://video.twimg.com/a/high.mp4","bitrate":2000000}]},
               {"type":"photo","url":"https://pbs.twimg.com/media/BBB.jpg"}
            ]}}}
        """.trimIndent()
        val http = FakeHttp(route = { req ->
            when {
                req.contains("syndication") -> ok(syndication)
                req.contains("fxtwitter") -> ok(fx)
                else -> notFound()
            }
        })
        val r = parser.parse("https://x.com/a/status/2094077925989515691", testContext(http))
        assertTrue(r.media.any { it.kind.name == "VIDEO" })
        assertTrue("缺图片时应由镜像补图", r.media.any { it.kind.name == "IMAGE" })
    }

    /** 镜像把同一张图再给一遍时不能产生重复条目 */
    @Test
    fun `镜像补齐时按 URL 去重 不产生重复图片`() {
        val syndication = """
            {"text":"m","user":{"name":"M"},
             "entities":{"media":[{"url":"https://t.co/x"}]},
             "photos":[{"url":"https://pbs.twimg.com/media/SAME.jpg"}]}
        """.trimIndent()
        val fx = """
            {"code":200,"tweet":{"media":{"all":[
               {"type":"photo","url":"https://pbs.twimg.com/media/SAME.jpg?name=orig"},
               {"type":"photo","url":"https://pbs.twimg.com/media/SAME.jpg"},
               {"type":"video","variants":[{"url":"https://video.twimg.com/v.mp4","bitrate":1000000}]}
            ]}}}
        """.trimIndent()
        val http = FakeHttp { req ->
            when {
                req.contains("syndication") -> ok(syndication)
                req.contains("fxtwitter") -> ok(fx)
                else -> notFound()
            }
        }
        val r = parser.parse("https://x.com/a/status/2094077925989515691", testContext(http))
        val images = r.media.filter { it.kind.name == "IMAGE" }
        assertEquals("同一张图只能出现一次", 1, images.size)
        assertEquals("视频应被补进来", 1, r.media.count { it.kind.name == "VIDEO" })
    }

    /** 两类都齐全时不应再请求镜像（避免多余网络开销） */
    @Test
    fun `两类媒体齐全时不再请求镜像`() {
        val syndication = """
            {"text":"full","user":{"name":"F"},
             "entities":{"media":[{"url":"https://t.co/x"}]},
             "mediaDetails":[{"video_info":{"variants":[
               {"url":"https://video.twimg.com/a.mp4","content_type":"video/mp4","bitrate":1000000}
             ]}}],
             "photos":[{"url":"https://pbs.twimg.com/media/C.jpg"}]}
        """.trimIndent()
        var fxCalled = false
        val http = FakeHttp { req ->
            when {
                req.contains("syndication") -> ok(syndication)
                req.contains("fxtwitter") -> { fxCalled = true; notFound() }
                else -> notFound()
            }
        }
        val r = parser.parse("https://x.com/a/status/2094077925989515691", testContext(http))
        assertTrue(r.media.any { it.kind.name == "VIDEO" })
        assertTrue(r.media.any { it.kind.name == "IMAGE" })
        assertTrue("齐全时不应再打镜像", !fxCalled)
    }

    // ── 阶段 86：GIF 必须能下载 ────────────────────────────────────────────────

    /**
     * 用户反馈「gif 不会下载」。
     *
     * X 的 GIF 有两种下发形态：
     * 1. `variants` 里同时给 `.mp4`（转码后）与 `.gif`（原始动图）；
     * 2. 只给 `.gif`。
     *
     * 旧实现用 `filter { url.contains(".mp4") }` 硬过滤，只给 `.gif` 时
     * 变体列表被清空 → 该 GIF 整条丢失，表现为「gif 下载不了」。
     */
    @Test
    fun `GIF 只有 gif 原文件时也要解析出来`() {
        val fx = """
            {"code":200,"tweet":{"media":{"all":[
               {"type":"gif","url":"https://pbs.twimg.com/tweet_video/ABC.gif",
                "variants":[{"url":"https://video.twimg.com/tweet_video/ABC.gif","bitrate":0}]}
            ]}}}
        """.trimIndent()
        val http = FakeHttp { req ->
            when {
                req.contains("syndication") -> ok("""{"text":"gif","user":{"name":"G"}}""")
                req.contains("fxtwitter") -> ok(fx)
                else -> notFound()
            }
        }
        val r = parser.parse("https://x.com/a/status/2094077925989515691", testContext(http))
        assertTrue("GIF 必须被解析出来: ${r.media.map { it.url }}", r.media.isNotEmpty())
        val gif = r.media.first()
        assertTrue("应保留 .gif 直链: ${gif.url}", gif.url.contains(".gif"))
        assertEquals("gif", gif.container)
    }

    /** GIF 同时给 mp4 与 gif 时，优先 mp4（体积更小、相册可直接播），但 gif 作为备选保留 */
    @Test
    fun `GIF 同时有 mp4 与 gif 时两者都保留且 mp4 优先`() {
        val fx = """
            {"code":200,"tweet":{"media":{"all":[
               {"type":"gif","variants":[
                 {"url":"https://video.twimg.com/tweet_video/ABC.mp4","bitrate":0},
                 {"url":"https://video.twimg.com/tweet_video/ABC.gif","bitrate":0}
               ]}
            ]}}}
        """.trimIndent()
        val http = FakeHttp { req ->
            when {
                req.contains("syndication") -> ok("""{"text":"gif","user":{"name":"G"}}""")
                req.contains("fxtwitter") -> ok(fx)
                else -> notFound()
            }
        }
        val r = parser.parse("https://x.com/a/status/2094077925989515691", testContext(http))
        assertEquals("两种形态都要保留", 2, r.media.size)
        assertTrue("mp4 应排名更高（优先）", r.media.first().url.contains(".mp4"))
        assertTrue("gif 作为备选保留", r.media.any { it.url.contains(".gif") })
    }

    /** GIF 的 MIME 必须标成 image/gif（否则会被当成视频写入 Movies/ 且播放器打不开） */
    @Test
    fun `GIF 的 mimeType 是 image gif 而不是 video mp4`() {
        val fx = """
            {"code":200,"tweet":{"media":{"all":[
               {"type":"gif","variants":[{"url":"https://video.twimg.com/tweet_video/ABC.gif","bitrate":0}]}
            ]}}}
        """.trimIndent()
        val http = FakeHttp { req ->
            when {
                req.contains("syndication") -> ok("""{"text":"gif","user":{"name":"G"}}""")
                req.contains("fxtwitter") -> ok(fx)
                else -> notFound()
            }
        }
        val r = parser.parse("https://x.com/a/status/2094077925989515691", testContext(http))
        val gif = r.media.first { it.url.contains(".gif") }
        assertEquals("image/gif", gif.mimeType)
    }

    /** 主通道 syndication 的 content_type 可能是 image/gif，同样不能被过滤 */
    @Test
    fun `主通道 content_type 为 image gif 时也能解析出 GIF`() {
        val syndication = """
            {"text":"gif","user":{"name":"G"},
             "mediaDetails":[{"video_info":{"variants":[
               {"url":"https://video.twimg.com/tweet_video/XYZ.gif","content_type":"image/gif","bitrate":0}
             ]}}]}
        """.trimIndent()
        val http = FakeHttp { req ->
            when {
                req.contains("syndication") -> ok(syndication)
                else -> notFound()
            }
        }
        val r = parser.parse("https://x.com/a/status/2094077925989515691", testContext(http))
        val gif = r.media.single()
        assertEquals("image/gif", gif.mimeType)
        assertEquals("gif", gif.container)
    }

    // ── 阶段 94：主接口超时/403 时仍须走多镜像链路 ────────────────────────────

    @Test
    fun `主接口网络异常时继续降级到 fxTwitter`() {
        val fx = """
            {"code":200,"tweet":{"text":"fallback tweet","author":{"name":"Fallback"},
             "media":{"all":[{"type":"video","url":"https://video.twimg.com/fallback.mp4"}]}}}
        """.trimIndent()
        val logs = mutableListOf<String>()
        val http = FakeHttp(route = { req ->
            when {
                req.contains("syndication") -> throw IOException("upstream timeout")
                req.contains("fxtwitter") -> ok(fx)
                else -> notFound()
            }
        })
        val result = parser.parse(
            "https://x.com/a/status/2094077925989515691",
            testContext(http, logs = logs)
        )

        assertEquals("https://video.twimg.com/fallback.mp4", result.media.single().url)
        assertEquals("Fallback", result.author)
        assertTrue("日志应记录主接口异常: $logs", logs.any { it.contains("syndication") && it.contains("timeout") })
    }

    @Test
    fun `主接口和 fxTwitter 均403时降级到 vxTwitter`() {
        val cloudflare = "<html><title>Just a moment...</title>cloudflare challenge</html>"
        val vx = """
            {"tweetID":"2094077925989515691","text":"vx fallback",
             "user_name":"VX Author","user_screen_name":"vx_author",
             "media_extended":[{"type":"video","url":"https://video.twimg.com/vx.mp4",
             "thumbnail_url":"https://pbs.twimg.com/vx.jpg","duration_millis":12345}]}
        """.trimIndent()
        val html403 = ok(cloudflare, headersOf("Content-Type", "text/html"), code = 403)
        val http = FakeHttp(route = { req ->
            when {
                req.contains("syndication") -> html403
                req.contains("fxtwitter") -> html403
                req.contains("vxtwitter") -> ok(vx, headersOf("Content-Type", "application/json"))
                else -> notFound()
            }
        })
        val logs = mutableListOf<String>()
        val result = parser.parse(
            "https://x.com/a/status/2094077925989515691",
            testContext(http, logs = logs)
        )

        assertEquals("https://video.twimg.com/vx.mp4", result.media.single().url)
        assertEquals("VX Author", result.author)
        assertTrue("日志应记录 fxTwitter 403: $logs", logs.any { it.contains("fxTwitter") && it.contains("403") })
        assertTrue("日志应识别 Cloudflare HTML: $logs", logs.any { it.contains("Cloudflare", ignoreCase = true) })
    }

    @Test
    fun `vxTwitter 请求使用普通客户端 UA 而不是浏览器 UA`() {
        val vx = """
            {"tweetID":"2094077925989515691","text":"ua check","user_name":"A",
             "media_extended":[{"type":"video","url":"https://video.twimg.com/ua.mp4"}]}
        """.trimIndent()
        var vxUa = ""
        val http = FakeHttp(
            route = { req ->
                when {
                    req.contains("syndication") -> ok("""{"text":"no media","user":{"name":"A"}}""")
                    req.contains("fxtwitter") -> notFound()
                    req.contains("vxtwitter") -> ok(vx, headersOf("Content-Type", "application/json"))
                    else -> notFound()
                }
            },
            inspect = { url, headers ->
                if (url.contains("vxtwitter")) vxUa = headers["User-Agent"].orEmpty()
            }
        )
        parser.parse("https://x.com/a/status/2094077925989515691", testContext(http))

        assertTrue("应使用普通客户端 UA: $vxUa", vxUa.startsWith("okhttp/"))
        assertFalse("不能伪装 Android WebView: $vxUa", vxUa.contains("Mozilla/"))
    }

    @Test
    fun `主接口只给图片且 fxTwitter 403时由 vxTwitter 补齐视频`() {
        val syndication = """
            {"text":"mixed","user":{"name":"M"},
             "entities":{"media":[{"type":"photo"},{"type":"video"}]},
             "photos":[{"url":"https://pbs.twimg.com/media/MIXED.jpg"}]}
        """.trimIndent()
        val vx = """
            {"tweetID":"2094077925989515691","text":"mixed","user_name":"M",
             "media_extended":[
               {"type":"image","url":"https://pbs.twimg.com/media/MIXED.jpg"},
               {"type":"video","url":"https://video.twimg.com/mixed.mp4"}
             ]}
        """.trimIndent()
        val http = FakeHttp(route = { req ->
            when {
                req.contains("syndication") -> ok(syndication)
                req.contains("fxtwitter") -> ok("blocked", code = 403)
                req.contains("vxtwitter") -> ok(vx, headersOf("Content-Type", "application/json"))
                else -> notFound()
            }
        })
        val result = parser.parse("https://x.com/a/status/2094077925989515691", testContext(http))

        assertEquals(1, result.media.count { it.kind.name == "IMAGE" })
        assertEquals(1, result.media.count { it.kind.name == "VIDEO" })
        assertTrue("警告应说明补齐: ${result.warning}", result.warning?.contains("补齐") == true)
    }

    @Test
    fun `主接口与 fxTwitter 都只给图片时继续用 vxTwitter 补齐视频`() {
        val syndication = """
            {"text":"mixed","user":{"name":"M"},
             "entities":{"media":[{"type":"photo"},{"type":"video"}]},
             "photos":[{"url":"https://pbs.twimg.com/media/SAME.jpg"}]}
        """.trimIndent()
        val fx = """
            {"code":200,"tweet":{"text":"mixed","media":{"all":[
              {"type":"photo","url":"https://pbs.twimg.com/media/SAME.jpg"}
            ]}}}
        """.trimIndent()
        val vx = """
            {"tweetID":"2094077925989515691","text":"mixed","user_name":"M",
             "media_extended":[
               {"type":"image","url":"https://pbs.twimg.com/media/SAME.jpg"},
               {"type":"video","url":"https://video.twimg.com/only-vx.mp4"}
             ]}
        """.trimIndent()
        val http = FakeHttp(route = { req ->
            when {
                req.contains("syndication") -> ok(syndication)
                req.contains("fxtwitter") -> ok(fx)
                req.contains("vxtwitter") -> ok(vx, headersOf("Content-Type", "application/json"))
                else -> notFound()
            }
        })
        val result = parser.parse("https://x.com/a/status/2094077925989515691", testContext(http))

        assertEquals(1, result.media.count { it.kind.name == "IMAGE" })
        assertEquals(1, result.media.count { it.kind.name == "VIDEO" })
        assertTrue(result.warning?.contains("vxTwitter") == true)
    }

    @Test
    fun `fxTwitter 无 variants 但有顶层 url 时仍能解析视频`() {
        val fx = """
            {"code":200,"tweet":{"text":"direct","author":{"name":"Direct"},
             "media":{"all":[{"type":"video","url":"https://video.twimg.com/direct.mp4"}]}}}
        """.trimIndent()
        val http = FakeHttp(route = { req ->
            when {
                req.contains("syndication") -> ok("""{"text":"no media"}""")
                req.contains("fxtwitter") -> ok(fx)
                else -> notFound()
            }
        })
        val result = parser.parse("https://x.com/a/status/2094077925989515691", testContext(http))

        assertEquals("https://video.twimg.com/direct.mp4", result.media.single().url)
        assertEquals("VIDEO", result.media.single().kind.name)
    }

    @Test
    fun `vxTwitter 只有 mediaURLs 时也能兜底`() {
        val vx = """
            {"tweetID":"2094077925989515691","text":"urls","user_name":"Urls",
             "mediaURLs":["https://pbs.twimg.com/media/ONLY.jpg"]}
        """.trimIndent()
        val http = FakeHttp(route = { req ->
            when {
                req.contains("syndication") -> ok("""{"text":"no media"}""")
                req.contains("fxtwitter") -> notFound()
                req.contains("vxtwitter") -> ok(vx, headersOf("Content-Type", "application/json"))
                else -> notFound()
            }
        })
        val result = parser.parse("https://x.com/a/status/2094077925989515691", testContext(http))

        assertEquals("https://pbs.twimg.com/media/ONLY.jpg?name=orig", result.media.single().url)
    }

    @Test
    fun `vxTwitter 媒体对象缺少 url 时跳过而不崩溃`() {
        val vx = """
            {"tweetID":"2094077925989515691","text":"partial","user_name":"Partial",
             "media_extended":[
               {"type":"video","thumbnail_url":"https://pbs.twimg.com/thumb.jpg"},
               {"type":"video","url":"https://video.twimg.com/valid.mp4"}
             ]}
        """.trimIndent()
        val http = FakeHttp(route = { req ->
            when {
                req.contains("syndication") -> notFound()
                req.contains("fxtwitter") -> notFound()
                req.contains("vxtwitter") -> ok(vx, headersOf("Content-Type", "application/json"))
                else -> notFound()
            }
        })
        val result = parser.parse("https://x.com/a/status/2094077925989515691", testContext(http))

        assertEquals("https://video.twimg.com/valid.mp4", result.media.single().url)
    }

    @Test
    fun `所有通道失败时给出可操作文案且不把原始403直接抛给用户`() {
        val html403 = ok("<html>Just a moment...</html>", headersOf("Content-Type", "text/html"), code = 403)
        val logs = mutableListOf<String>()
        val http = FakeHttp(route = { req ->
            when {
                req.contains("syndication") -> html403
                req.contains("fxtwitter") -> html403
                req.contains("vxtwitter") -> html403
                else -> notFound()
            }
        })
        val err = runCatching {
            parser.parse("https://x.com/a/status/2094077925989515691", testContext(http, logs = logs))
        }.exceptionOrNull()
        val message = err?.message.orEmpty()

        assertTrue("应给出可操作文案: $message", message.contains("暂时不可用") && message.contains("重试"))
        assertFalse("不能把原始 HTTP 403 直接展示给用户: $message", message.contains("403"))
        assertTrue("日志必须保留真实状态供排查: $logs", logs.any { it.contains("403") })
    }
}
