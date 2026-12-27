package com.clipdown.parser

import com.clipdown.parser.model.MediaKind
import com.clipdown.parser.parsers.DouyinParser
import okhttp3.Headers.Companion.headersOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DouyinParserTest {

    private val parser = DouyinParser()

    @Test
    fun `免登录 iesdouyin share video _ROUTER_DATA 动态键名提取最高码率无水印视频`() {
        val routerHtml = """
            <html><body><script>
            window._ROUTER_DATA = {
              "loaderData": {
                "obfuscated_route_xyz/page": {
                  "videoInfoRes": {
                    "item_list": [{
                      "desc": "测试抖音免登录视频",
                      "author": {"nickname": "测试作者"},
                      "video": {
                        "height": 1080,
                        "cover": {"url_list": ["https://p3.douyinpic.com/cover.jpg"]},
                        "bit_rate": [
                          {"bit_rate": 800000, "play_addr": {"url_list": ["https://aweme.snssdk.com/aweme/v1/playwm/?video_id=low"]}},
                          {"bit_rate": 2400000, "play_addr": {"url_list": ["https://aweme.snssdk.com/aweme/v1/playwm/?video_id=hd"]}}
                        ],
                        "play_addr": {"url_list": ["https://aweme.snssdk.com/aweme/v1/playwm/?video_id=default"]}
                      }
                    }]
                  }
                }
              }
            };
            </script></body></html>
        """.trimIndent()

        val requested = mutableListOf<Pair<String, Map<String, String>>>()
        val http = FakeHttp(inspect = { u, h -> requested.add(u to h) }) { url ->
            when {
                url == "https://www.iesdouyin.com/share/video/7400123456789012345/" -> ok(routerHtml)
                url.contains("iteminfo") -> ok("", code = 403)
                else -> notFound()
            }
        }

        val result = parser.parse(
            "https://www.douyin.com/video/7400123456789012345",
            testContext(http)
        )

        assertEquals("测试抖音免登录视频", result.title)
        assertEquals("测试作者", result.author)
        assertEquals("douyin-local-v1-share-router", result.resolverId)
        val firstReq = requested.first()
        assertEquals("https://www.iesdouyin.com/share/video/7400123456789012345/", firstReq.first)
        assertTrue("应使用 iPhone Mobile UA", firstReq.second["User-Agent"]?.contains("iPhone") == true)
        assertFalse("免登录通道不应带 Cookie", firstReq.second.containsKey("Cookie"))

        val videos = result.media.filter { it.kind == MediaKind.VIDEO }
        assertTrue(videos.isNotEmpty())
        assertTrue("应优选最高码率 hd 且去水印: ${videos[0].url}", videos[0].url.contains("video_id=hd") && videos[0].url.contains("/play/"))
        assertFalse("不应保留 playwm 水印参数", videos[0].url.contains("playwm"))
    }

    @Test
    fun `免登录 share note 提取图文与实况动图`() {
        val noteHtml = """
            <html><body><script>
            window._ROUTER_DATA = {
              "loaderData": {
                "note_(id)/page": {
                  "videoInfoRes": {
                    "item_list": [{
                      "desc": "抖音图文测试",
                      "author": {"nickname": "图文博主"},
                      "images": [
                        {"url_list": ["https://p3.douyinpic.com/img1.webp"]},
                        {
                          "url_list": ["https://p3.douyinpic.com/img2.jpeg"],
                          "video": {"play_addr": {"url_list": ["https://aweme.snssdk.com/aweme/v1/playwm/?video_id=live2"]}}
                        }
                      ]
                    }]
                  }
                }
              }
            };
            </script></body></html>
        """.trimIndent()

        val http = FakeHttp { url ->
            if (url == "https://www.iesdouyin.com/share/note/7411223344556677889/") ok(noteHtml) else notFound()
        }

        val result = parser.parse(
            "https://www.douyin.com/note/7411223344556677889",
            testContext(http)
        )
        assertEquals("抖音图文测试", result.title)
        assertEquals(2, result.media.count { it.kind == MediaKind.IMAGE })
        val live = result.media.filter { it.kind == MediaKind.VIDEO }
        assertEquals(1, live.size)
        assertTrue(live[0].url.contains("/play/"))
    }

    @Test
    fun `支持从 modal_id 查询参数提取作品 ID`() {
        assertEquals(
            "7400999888777666555",
            parser.extractAwemeId("https://www.douyin.com/discover?modal_id=7400999888777666555&type=1")
        )
    }

    @Test
    fun `share 通道失效时回退 iteminfo 接口`() {
        val itemInfo = """
            {"item_list":[{"desc":"回退视频","author":{"nickname":"作者"},"video":{"play_addr":{"url_list":["https://aweme.snssdk.com/aweme/v1/playwm/?video_id=fb"]}}}]}
        """.trimIndent()
        val http = FakeHttp { url ->
            when {
                url.contains("/share/") -> notFound()
                url.contains("iesdouyin.com/web/api/v2/aweme/iteminfo/") -> ok(itemInfo, headersOf())
                else -> notFound()
            }
        }
        val result = parser.parse("https://www.douyin.com/video/7400123456789012345", testContext(http))
        assertEquals("回退视频", result.title)
        assertTrue(result.media.first().url.contains("/play/"))
    }
}
