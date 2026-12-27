package com.clipdown.parser

import com.clipdown.parser.parsers.HtmlUtil
import com.clipdown.parser.parsers.IgRiskGuard
import com.clipdown.parser.parsers.InstagramParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class InstagramParserTest {

    private val parser = InstagramParser()

    @Before
    fun resetGuard() {
        IgRiskGuard.reset()
    }

    @Test
    fun `shortcodeToMediaId 算法换算正确`() {
        assertEquals("4003056927646516681", parser.shortcodeToMediaId("DeNtxEMCYXJ"))
        assertEquals("3977719445419992900", parser.shortcodeToMediaId("DczssLAbCdE"))
        assertEquals("17522103", parser.shortcodeToMediaId("ABC123"))
    }

    @Test
    fun `双重转义 URL 完整还原（修复 9 reels 403 根因）`() {
        // IG 页面 JSON-in-JS 双重转义：db 里曾存成 https:\\/\\/... 导致下载 403
        assertEquals(
            "https://scontent.cdninstagram.com/o1/v/t2/f2/m367/AQMN.mp4?oe=6AC018D6",
            HtmlUtil.unescapeJsonOf(
                "https:\\\\/\\\\/scontent.cdninstagram.com\\\\/o1\\\\/v\\\\/t2\\\\/f2\\\\/m367\\\\/AQMN.mp4?oe=6AC018D6"
            )
        )
        assertEquals("%", HtmlUtil.unescapeJsonOf("\\\\u0025"))
        // 单层形态回归（XHS 场景）
        assertEquals("/a/b", HtmlUtil.unescapeJsonOf("\\u002Fa\\/b"))
    }

    private val embedHtml = """
        <html><head>
        <meta property="og:title" content="Test Reel by NASA" />
        </head><body>
        <script type="text/javascript">window.__additionalDataLoaded('/p/ABC123/',{"username":"nasa","video_url":"https://example.com/video_720.mp4","display_url":"https://example.com/pic.jpg"});</script>
        <img class="EmbeddedMediaImage" src="https://example.com/embedded_img.jpg" />
        </body></html>
    """.trimIndent()

    @Test
    fun `canHandle 覆盖四种作品形态`() {
        assertTrue(parser.canHandle("https://www.instagram.com/p/ABC123/"))
        assertTrue(parser.canHandle("https://www.instagram.com/reel/DczssLAbCdE/"))
        assertTrue(parser.canHandle("https://www.instagram.com/reels/DczssLAbCdE/"))
        assertTrue(parser.canHandle("https://instagr.am/p/ABC123/"))
        assertTrue(!parser.canHandle("https://www.instagram.com/explore/"))
    }

    @Test
    fun `无 Cookie 走 embed 通道 提取视频与图片`() {
        val http = FakeHttp { url ->
            if (url.contains("/embed/captioned/")) ok(embedHtml) else notFound()
        }
        val result = parser.parse(
            "https://www.instagram.com/reel/DczssLAbCdE/",
            testContext(http, logs = mutableListOf())
        )

        assertTrue(result.resolverId.endsWith("-embed"))
        // embed 含视频时只保留视频（封面图是视频的帧，不应作为独立媒体——修复 10c）
        assertTrue(result.media.any { it.kind.name == "VIDEO" && it.url.contains("video_720.mp4") })
        assertTrue(
            "视频帖不应带封面图媒体: ${result.media.map { it.kind }}",
            result.media.none { it.kind.name == "IMAGE" }
        )
        assertEquals("Test Reel by NASA", result.title)
    }

    @Test
    fun `webFetcher 渲染页含视频时优先返回视频`() {
        val rendered = """
            <html><head>
            <meta property="og:title" content="My Reel Video" />
            <meta property="og:video" content="https://cdn.instagram.com/reel_video.mp4" />
            <meta property="og:image" content="https://cdn.instagram.com/reel_cover.jpg" />
            </head><body>
            <script type="text/javascript">window.__additionalDataLoaded('extra',{"username":"nasa"});</script>
            </body></html>
        """.trimIndent()
        val http = FakeHttp { url ->
            // embed 与 oEmbed 都不含视频，逼出 WebView 通道
            if (url.contains("/embed/captioned/")) ok("<html><body>no media</body></html>") else notFound()
        }
        val result = parser.parse(
            "https://www.instagram.com/reel/DReal111/",
            testContext(
                http,
                webFetcher = { url ->
                    if (url.contains("instagram.com/reel/DReal111")) rendered else null
                }
            )
        )
        val videos = result.media.filter { it.kind.name == "VIDEO" }
        assertTrue("应通过 WebView 渲染页拿到视频: ${result.media.map { it.kind }}", videos.isNotEmpty())
        assertEquals("https://cdn.instagram.com/reel_video.mp4", videos.first().url)
        assertEquals("ig-local-v1-page", result.resolverId)
        assertEquals("My Reel Video", result.title)
    }

    @Test
    fun `webFetcher 支持 DOM video 与 source 标签兜底提取`() {
        val rendered = """
            <html><head><title>DOM Video Post</title></head><body>
            <div class="video-container">
                <video src="https://cdn.example.com/dom_direct.mp4"></video>
            </div>
            </body></html>
        """.trimIndent()
        val http = FakeHttp { url ->
            if (url.contains("/embed/captioned/")) ok("<html><body>no media</body></html>") else notFound()
        }
        val result = parser.parse(
            "https://www.instagram.com/reel/DDom111/",
            testContext(
                http,
                webFetcher = { url -> if (url.contains("DDom111")) rendered else null }
            )
        )
        val videos = result.media.filter { it.kind.name == "VIDEO" }
        assertTrue("DOM 中的 video 标签应成功提取", videos.any { it.url.contains("dom_direct.mp4") })
    }

    @Test
    fun `带 Cookie 且全部失败时给出友好提示`() {
        val http = FakeHttp { notFound() }
        val err = runCatching {
            parser.parse(
                "https://www.instagram.com/p/ABC123/",
                testContext(http, cookies = mapOf(com.clipdown.parser.model.Platform.INSTAGRAM to "sessionid=x"))
            )
        }.exceptionOrNull()
        assertTrue(err!!.message!!.contains("解析失败"))
    }

    @Test
    fun `items0 内嵌推荐块时只提取正帖媒体（修复 10）`() {
        // 2026-09 结构：items[0] 对象内嵌含陌生 code 的数组块（video_versions=null 的空壳），
        // 正帖 code 与媒体数据在对象顶层——旧逻辑全段扫描会把陌生媒体/封面混进来
        val rendered = """
            <html><head><meta property="og:title" content="Polluted Page" /></head><body>
            <script type="text/javascript">window.__additionalDataLoaded('extra',{"xdt_api__v1__media__shortcode__web_info":{"items":[{
                "preview_comments":{"rows":[{"code":"StrangerA","video_versions":null,"media_type":1},
                {"code":"StrangerB","video_versions":null,"media_type":1}],
                "stranger_media":[{"code":"StrangerC","video_versions":[{"width":720,"height":1280,"url":"https:\\/\\/cdn.example.com\\/stranger_c.mp4"}],
                "image_versions2":{"candidates":[{"width":720,"height":1280,"url":"https:\\/\\/cdn.example.com\\/cover_c.jpg"}]}}]},
                "code":"DOwnPost99",
                "video_versions":[{"width":720,"height":1280,"url":"https:\\/\\/cdn.example.com\\/own_reel.mp4"}],
                "image_versions2":{"candidates":[{"width":720,"height":1280,"url":"https:\\/\\/cdn.example.com\\/own_cover.jpg"}]}}]}});</script>
            </body></html>
        """.trimIndent()
        val http = FakeHttp { url ->
            if (url.contains("/embed/captioned/")) ok("<html><body>no media</body></html>") else notFound()
        }
        val result = parser.parse(
            "https://www.instagram.com/reel/DOwnPost99/",
            testContext(
                http,
                webFetcher = { url -> if (url.contains("DOwnPost99")) rendered else null }
            )
        )
        assertTrue(
            "媒体不应包含推荐流内容: ${result.media.map { it.url }}",
            result.media.all { !it.url.contains("stranger") && !it.url.contains("cover_c") }
        )
        assertTrue("应保留正帖视频", result.media.any { it.url.contains("own_reel.mp4") })
        assertTrue("应保留正帖图片", result.media.any { it.url.contains("own_cover.jpg") })
    }

    private val lsdHtml = """<html><script>require("FDSwitcher","LSD",[],{"token":"LSDTOK123"});</script></html>"""

    private fun graphqlHttp(json: String) = FakeHttp { url ->
        when {
            url.contains("/api/v1/media/") -> notFound()
            url.contains("/api/graphql") -> ok(json)
            url.contains("/graphql/query") -> ok(json)
            url.contains("/p/") -> ok(lsdHtml)
            else -> notFound()
        }
    }

    private val igCookie = mapOf(com.clipdown.parser.model.Platform.INSTAGRAM to "sessionid=x; csrftoken=y")

    @Test
    fun `移动端 REST info 接口原生 items 优先提取`() {
        val restJson = """
            {"items": [{
                "video_versions": [{"width": 720, "height": 1280, "url": "https:\\/\\/cdn.example.com\\/v_rest.mp4"}],
                "caption": {"text": "Rest API Reel"},
                "user": {"username": "nasa"}
            }]}
        """.trimIndent()
        val http = FakeHttp { url ->
            if (url.contains("/api/v1/media/")) ok(restJson)
            else notFound()
        }
        val result = parser.parse(
            "https://www.instagram.com/reel/DczssLAbCdE/",
            testContext(http, cookies = igCookie, logs = mutableListOf())
        )
        assertEquals("ig-local-v1-v1-info", result.resolverId)
        val videos = result.media.filter { it.kind.name == "VIDEO" }
        assertEquals(1, videos.size)
        assertTrue(videos[0].url.contains("v_rest.mp4"))
        assertEquals("Rest API Reel", result.title)
        assertEquals("nasa", result.author)
    }

    @Test
    fun `GraphQL 2026 xig_polaris_media 结构提取`() {
        val polarisJson = """
            {"data":{"xig_polaris_media":{"if_not_gated_logged_out":{
                "code":"DeNtxEMCYXJ",
                "video_versions":[{"width":1080,"height":1920,"url":"https:\\/\\/cdn.example.com\\/polaris_reel.mp4"}],
                "caption":{"text":"Polaris video"},
                "owner":{"username":"nasa"}
            }}}}
        """.trimIndent()
        val result = parser.parse(
            "https://www.instagram.com/p/DeNtxEMCYXJ/",
            testContext(graphqlHttp(polarisJson), cookies = igCookie, logs = mutableListOf())
        )
        assertEquals("ig-local-v1-private", result.resolverId)
        val videos = result.media.filter { it.kind.name == "VIDEO" }
        assertEquals(1, videos.size)
        assertTrue(videos[0].url.contains("polaris_reel.mp4"))
        assertEquals("Polaris video", result.title)
    }

    @Test
    fun `GraphQL carousel_media 混合相册（图+视频）全部提取`() {
        // 2026 web_info 结构：图集子项在 carousel_media 数组；视频子项的封面不作为独立媒体
        val json = """
            {"data":{"xdt_shortcode_media":{"code":"DeNtxEMCYXJ",
             "carousel_media":[
                {"video_versions":null,"image_versions2":{"candidates":[{"width":1080,"height":1080,"url":"https:\\/\\/cdn.example.com\\/a1.jpg"}]}},
                {"video_versions":[{"width":640,"height":640,"url":"https:\\/\\/cdn.example.com\\/v1.mp4"}],
                 "image_versions2":{"candidates":[{"width":640,"height":640,"url":"https:\\/\\/cdn.example.com\\/vcover.jpg"}]}},
                {"video_versions":null,"image_versions2":{"candidates":[{"width":1080,"height":1350,"url":"https:\\/\\/cdn.example.com\\/a3.jpg"}]}}
             ],"caption":{"text":"mixed"}}}}
        """.trimIndent()
        val result = parser.parse(
            "https://www.instagram.com/p/DeNtxEMCYXJ/?img_index=4",
            testContext(graphqlHttp(json), cookies = igCookie, logs = mutableListOf())
        )
        assertEquals("ig-local-v1-private", result.resolverId)
        val videos = result.media.filter { it.kind.name == "VIDEO" }
        val images = result.media.filter { it.kind.name == "IMAGE" }
        assertTrue("混合相册应含 1 视频: ${result.media.map { it.url }}", videos.size == 1 && videos[0].url.contains("v1.mp4"))
        assertTrue("混合相册应含 2 图且不含视频封面: ${result.media.map { it.url }}",
            images.size == 2 && images.none { it.url.contains("vcover") })
    }

    @Test
    fun `GraphQL 未知嵌套结构时正帖节点内递归兜底`() {
        val json = """
            {"data":{"xdt_shortcode_media":{"code":"ABC123",
             "media":{"nodes":[
                {"video_versions":[{"width":720,"height":720,"url":"https:\\/\\/cdn.example.com\\/x1.mp4"}]},
                {"image_versions2":{"candidates":[{"width":1080,"height":1080,"url":"https:\\/\\/cdn.example.com\\/x2.jpg"}]}}
             ]}}}}
        """.trimIndent()
        val result = parser.parse(
            "https://www.instagram.com/p/ABC123/",
            testContext(graphqlHttp(json), cookies = igCookie, logs = mutableListOf())
        )
        assertEquals(2, result.media.size)
        assertTrue(result.media.any { it.url.contains("x1.mp4") })
        assertTrue(result.media.any { it.url.contains("x2.jpg") })
    }

    @Test
    fun `Reel 视频未提取到视频流时严禁降级为图片并给出明确提示`() {
        val http = FakeHttp { notFound() }
        val renderedOnlyThumbnail = """
            <html><head><title>Reel</title>
            <meta property="og:image" content="https://cdn.example.com/25k_thumb.jpg" />
            </head><body>
            <script type="text/javascript">window.__additionalDataLoaded('extra',{"xdt_api__v1__media__shortcode__web_info":{"items":[{
                "code":"DeeW_yhPcqD",
                "image_versions2":{"candidates":[{"width":720,"height":1280,"url":"https:\\/\\/cdn.example.com\\/25k_thumb.jpg"}]}}]}});</script>
            </body></html>
        """.trimIndent()
        val err = runCatching {
            parser.parse(
                "https://www.instagram.com/reel/DeeW_yhPcqD/",
                testContext(http, webFetcher = { renderedOnlyThumbnail })
            )
        }.exceptionOrNull()
        assertTrue("Reel 提取不到视频流时应抛出提示异常而非返回缩略图: ${err?.message}", err != null)
        assertTrue("提示应包含引导用户补充 Cookie 或使用远端解析", err!!.message!!.contains("未能提取到 Instagram Reel 视频直链"))
    }

    @Test
    fun `Reel 页面包含 browser_native_hd_url 正常解析为视频`() {
        val http = FakeHttp { notFound() }
        val rendered = """
            <html><head><title>Modern Reel</title></head><body>
            <script type="text/javascript">window.__additionalDataLoaded('extra',{"xdt_api__v1__media__shortcode__web_info":{"items":[{
                "code":"DeeW_yhPcqD",
                "browser_native_hd_url":"https:\\/\\/scontent.cdninstagram.com\\/v\\/hd_video.mp4?oe=123",
                "image_versions2":{"candidates":[{"width":720,"height":1280,"url":"https:\\/\\/cdn.example.com\\/thumb.jpg"}]}}]}});</script>
            </body></html>
        """.trimIndent()
        val result = parser.parse(
            "https://www.instagram.com/reel/DeeW_yhPcqD/",
            testContext(http, webFetcher = { rendered })
        )
        val videos = result.media.filter { it.kind.name == "VIDEO" }
        assertEquals(1, videos.size)
        assertTrue(videos[0].url.contains("hd_video.mp4"))
    }

    @Test
    fun `Reel 页面包含短语言代码时 ownCodeSegment 不会错误截断`() {
        val http = FakeHttp { notFound() }
        // 模拟页面 JSON 中 code 紧跟 "code":"en" 的情况（之前会把 JSON 切断导致丢失后面的 video_versions）
        val rendered = """
            <html><head><title>Lang Code Reel</title></head><body>
            <script type="text/javascript">window.__additionalDataLoaded('extra',{"xdt_api__v1__media__shortcode__web_info":{"items":[{
                "code":"DeeW_yhPcqD",
                "locale":{"code":"en","country":"US"},
                "video_versions":[{"width":1080,"height":1920,"url":"https:\\/\\/scontent.cdninstagram.com\\/v\\/full_reel.mp4"}],
                "image_versions2":{"candidates":[{"width":720,"height":1280,"url":"https:\\/\\/cdn.example.com\\/thumb.jpg"}]}}]}});</script>
            </body></html>
        """.trimIndent()
        val result = parser.parse(
            "https://www.instagram.com/reel/DeeW_yhPcqD/",
            testContext(http, webFetcher = { rendered })
        )
        val videos = result.media.filter { it.kind.name == "VIDEO" }
        assertEquals("语言代码不应截断正帖视频", 1, videos.size)
        assertTrue(videos[0].url.contains("full_reel.mp4"))
    }

    @Test
    fun `WebView 拦截网络请求 IG_PAGES 成功提取视频`() {
        val http = FakeHttp { notFound() }
        val igPagesJson = """[{"data":{"xdt_shortcode_media":{"code":"DeeW_yhPcqD","video_versions":[{"width":720,"height":1280,"url":"https:\/\/cdn.example.com\/hook_reel.mp4"}]}}}]"""
        val renderedWithPages = "<html><body>no video in dom</body></html><<<IG_PAGES>>>$igPagesJson"
        val result = parser.parse(
            "https://www.instagram.com/reel/DeeW_yhPcqD/",
            testContext(http, webFetcher = { renderedWithPages })
        )
        val videos = result.media.filter { it.kind.name == "VIDEO" }
        assertEquals(1, videos.size)
        assertTrue(videos[0].url.contains("hook_reel.mp4"))
    }

    @Test
    fun `无有效 sessionid 的假 Cookie 不计入风控连续失败且不触发冷却`() {
        val http = FakeHttp { notFound() }
        val guestCookie = "mid=Z7rX1wAE; csrftoken=abc123xyz"
        val ctx = testContext(http, cookies = mapOf(com.clipdown.parser.model.Platform.INSTAGRAM to guestCookie))

        // 连续 3 次解析失败（超过 THRESHOLD=2）
        repeat(3) {
            val err = runCatching {
                parser.parse("https://www.instagram.com/reel/Fail123/", ctx)
            }.exceptionOrNull()
            assertTrue(err != null)
        }

        // 验证 IgRiskGuard 未被触发，remainingMinutes 为 0
        assertEquals(0, IgRiskGuard.remainingMinutes)
    }

    @Test
    fun `持有有效 sessionid 时连续失败达到阈值触发 IgRiskGuard 冷却`() {
        val http = FakeHttp { notFound() }
        val validCookie = "mid=Z7rX1wAE; csrftoken=abc; sessionid=123456%3Aabcd"
        val ctx = testContext(http, cookies = mapOf(com.clipdown.parser.model.Platform.INSTAGRAM to validCookie))

        // 连续 2 次失败达到 THRESHOLD=2
        repeat(2) {
            runCatching {
                parser.parse("https://www.instagram.com/reel/Fail123/", ctx)
            }
        }

        // 验证 IgRiskGuard 触发冷却
        assertTrue(IgRiskGuard.remainingMinutes > 0)

        // 第 3 次应直接被 IgRiskGuard 拦截
        val err = runCatching {
            parser.parse("https://www.instagram.com/reel/Fail123/", ctx)
        }.exceptionOrNull()
        assertTrue(err?.message?.contains("冷却") == true)

        // reset 后应立即恢复
        IgRiskGuard.reset()
        assertEquals(0, IgRiskGuard.remainingMinutes)
    }

    @Test
    fun `免登录直连公开页 HTML data-sjs 直接提取 Reel 视频无需 Cookie 或 WebView`() {
        val publicHtml = """
            <html><head><title>Public Reel</title></head><body>
            <script type="application/json" data-sjs>{"xdt_api__v1__media__shortcode__web_info":{"items":[{
                "code":"PubReel1234",
                "video_versions":[{"width":1080,"height":1920,"url":"https:\/\/scontent.cdninstagram.com\/v\/public_reel.mp4"}]
            }]}}</script>
            </body></html>
        """.trimIndent()
        val http = FakeHttp { url ->
            if (url == "https://www.instagram.com/reel/PubReel1234/") ok(publicHtml) else notFound()
        }

        val result = parser.parse("https://www.instagram.com/reel/PubReel1234/", testContext(http))
        assertEquals("ig-local-v1-public-html", result.resolverId)
        val videos = result.media.filter { it.kind.name == "VIDEO" }
        assertEquals(1, videos.size)
        assertTrue(videos[0].url.contains("public_reel.mp4"))
    }

    @Test
    fun `免登录匿名 GraphQL 提取 LSD 并获取公开帖视频`() {
        val htmlWithLsd = """<html><head></head><body><script>["LSD",[],{"token":"GUEST_LSD_TOKEN"}]</script></body></html>"""
        val gqlJson = """{"data":{"xdt_shortcode_media":{"code":"PubGql1234","video_versions":[{"width":720,"height":1280,"url":"https:\/\/cdn.example.com\/anon_gql.mp4"}]}}}"""
        val http = object : com.clipdown.parser.http.HttpFacade {
            override fun get(url: String, headers: Map<String, String>, followRedirects: Boolean): com.clipdown.parser.http.HttpResponse =
                if (url.contains("/p/PubGql1234/")) ok(htmlWithLsd, okhttp3.Headers.headersOf("Set-Cookie", "csrftoken=guest_csrf; path=/")) else notFound()
            override fun post(url: String, jsonBody: String, headers: Map<String, String>) = notFound()
            override fun postForm(url: String, formBody: String, headers: Map<String, String>): com.clipdown.parser.http.HttpResponse {
                assertTrue("匿名 GraphQL 应携带 LSD", formBody.contains("GUEST_LSD_TOKEN"))
                return if (url.contains("/graphql/query")) ok(gqlJson) else notFound()
            }
            override fun head(url: String, headers: Map<String, String>) = notFound()
        }

        val result = parser.parse("https://www.instagram.com/p/PubGql1234/", testContext(http))
        assertEquals("ig-local-v1-public-gql", result.resolverId)
        assertTrue(result.media.any { it.url.contains("anon_gql.mp4") })
    }

    @Test
    fun `免登录 embed captioned 解析内嵌 gql_data 图集`() {
        val embedHtml = """
            <html><body><script>
            window.__additionalDataLoaded('extra', {"gql_data":{"shortcode_media":{
              "shortcode":"EmbCar1234",
              "owner":{"username":"carousel_author"},
              "edge_sidecar_to_children":{"edges":[
                {"node":{"display_url":"https:\/\/cdn.example.com\/slide1.jpg"}},
                {"node":{"is_video":true,"video_url":"https:\/\/cdn.example.com\/slide2.mp4"}}
              ]}
            }}});
            </script></body></html>
        """.trimIndent()
        val http = FakeHttp { url ->
            if (url == "https://www.instagram.com/p/EmbCar1234/embed/captioned/") ok(embedHtml) else notFound()
        }

        val result = parser.parse("https://www.instagram.com/p/EmbCar1234/", testContext(http))
        assertEquals("ig-local-v1-embed-gql", result.resolverId)
        assertEquals("carousel_author", result.author)
        assertTrue(result.media.any { it.url.contains("slide1.jpg") })
        assertTrue(result.media.any { it.url.contains("slide2.mp4") })
    }
}
