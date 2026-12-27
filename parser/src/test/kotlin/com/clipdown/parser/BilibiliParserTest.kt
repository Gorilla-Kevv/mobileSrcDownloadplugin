package com.clipdown.parser

import com.clipdown.parser.parsers.BilibiliParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BilibiliParserTest {

    private val parser = BilibiliParser()

    @Test
    fun `mixinKey 对 64 字节 imgKey+subKey 不越界且按官方置换表产出 32 位密钥`() {
        val imgKey = "7cd084941338484aae1ad9425b84077c"
        val subKey = "4932caff0ff746eab6f01bf08b70ac45"
        assertEquals(64, (imgKey + subKey).length)

        val key = parser.mixinKey(imgKey + subKey)
        assertEquals(32, key.length)
        // 官方 Bilibili WBI 文档标准测试向量：
        // img_key=7cd084941338484aae1ad9425b84077c, sub_key=4932caff0ff746eab6f01bf08b70ac45
        // -> mixin_key=ea1db124af3c7062474693fa704f4ff8
        assertEquals("ea1db124af3c7062474693fa704f4ff8", key)
    }

    @Test
    fun `signWbiQuery 将 wts 纳入排序并生成 32 位 hex w_rid`() {
        val mixin = "ea1db124af3c7062474693fa704f4ff8"
        val signed = parser.signWbiQuery(
            params = linkedMapOf("z_param" to "1", "bvid" to "BV1GJ411x7h7", "cid" to "12345"),
            mixinKey = mixin,
            wtsSec = 1700000000L
        )
        assertTrue("wts 应在 z_param 之前按字典序排列: $signed", signed.indexOf("wts=") < signed.indexOf("z_param="))
        val wRid = Regex("w_rid=([0-9a-f]{32})$").find(signed)?.groupValues?.getOrNull(1)
        assertTrue("应生成合法 32 位 MD5 w_rid: $signed", wRid != null)
    }

    @Test
    fun `完整解析链路携带 WBI 签名并识别 mp4 durl 容器`() {
        var playUrlRequested = ""
        val http = FakeHttp(
            route = { req ->
                when {
                    req.contains("/x/web-interface/nav") -> ok(
                        """{"code":0,"data":{"wbi_img":{
                            "img_url":"https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png",
                            "sub_url":"https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"
                        }}}"""
                    )
                    req.contains("/x/web-interface/view") -> ok(
                        """{"code":0,"data":{"cid":123456,"title":"测试视频","owner":{"name":"UP主"},"pic":"https://i0.hdslb.com/cover.jpg","desc":"简介"}}"""
                    )
                    req.contains("/x/web-interface/playurl") -> ok(
                        """{"code":0,"data":{"quality":80,"format":"mp4720","durl":[{"url":"https://upos.bilivideo.com/demo.mp4?e=1","size":102400}]}}"""
                    )
                    else -> ok("<html>page</html>")
                }
            },
            inspect = { url, _ ->
                if (url.contains("/playurl")) playUrlRequested = url
            }
        )

        val result = parser.parse("https://www.bilibili.com/video/BV1GJ411x7h7", testContext(http))
        assertTrue("playurl 必须携带 w_rid 签名: $playUrlRequested", playUrlRequested.contains("w_rid="))
        assertTrue("playurl 必须携带 wts: $playUrlRequested", playUrlRequested.contains("wts="))
        assertEquals("mp4", result.media.single().container)
        assertEquals("video/mp4", result.media.single().mimeType)
        assertEquals("测试视频", result.title)
        assertEquals("UP主", result.author)
    }
}
