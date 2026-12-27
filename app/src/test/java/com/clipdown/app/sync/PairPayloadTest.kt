package com.clipdown.app.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 锁定配对载荷契约：支持 Option B（电脑生成挑战码二维码，手机扫码授权）并兼容旧版 url+pin。
 */
class PairPayloadTest {

    @Test
    fun `解析 Option B 挑战码配对载荷`() {
        val p = PairPayload.parse("clipdown://pair?challenge=a1b2c3d4e5f67890&v=2")
        assertTrue(p != null && p.isChallengePair)
        assertEquals("a1b2c3d4e5f67890", p?.challenge)
        assertNull(p?.mismatchReason("http://192.168.1.8:8765", "123456"))
    }

    @Test
    fun `生成并解析 Option B 挑战码载荷`() {
        val text = PairPayload.buildChallenge("deadbeef01234567")
        assertEquals("clipdown://pair?challenge=deadbeef01234567&v=2", text)
        val p = PairPayload.parse(text)
        assertTrue(p != null && p.isChallengePair)
        assertEquals("deadbeef01234567", p?.challenge)
    }

    @Test
    fun `拒绝非法挑战码`() {
        assertNull(PairPayload.buildChallenge("short"))
        assertNull(PairPayload.buildChallenge("invalid spaces!"))
        assertNull(PairPayload.parse("clipdown://pair?challenge=123&v=2"))
        assertNull(PairPayload.parse("clipdown://pair?challenge=bad%20token&v=2"))
    }

    @Test
    fun `解析标准配对载荷`() {
        val p = PairPayload.parse("clipdown://pair?url=http%3A%2F%2F192.168.1.108%3A8765&pin=839201&token=ab12cd34")
        assertEquals("http://192.168.1.108:8765", p?.phoneUrl)
        assertEquals("839201", p?.pin)
        assertEquals("ab12cd34", p?.token)
        assertFalse(p?.isChallengePair == true)
    }

    @Test
    fun `电脑生成的配对码可被手机解析`() {
        val text = PairPayload.build("http://192.168.31.8:8765", "012345")
        val p = PairPayload.parse(text)
        assertEquals("http://192.168.31.8:8765", p?.phoneUrl)
        assertEquals("012345", p?.pin)
    }

    @Test
    fun `生成连接码拒绝无效地址或不完整PIN`() {
        assertNull(PairPayload.build("", "123456"))
        assertNull(PairPayload.build("ftp://192.168.1.8:8765", "123456"))
        assertNull(PairPayload.build("http://192.168.1.8:8765", "12345"))
    }

    @Test
    fun `未编码的地址也能解析`() {
        val p = PairPayload.parse("clipdown://pair?url=http://192.168.1.5:8765&pin=123456")
        assertEquals("http://192.168.1.5:8765", p?.phoneUrl)
        assertEquals("123456", p?.pin)
    }

    /** 旧字段名 pc 也要兼容，避免旧二维码直接失效 */
    @Test
    fun `兼容旧 pc 字段`() {
        val p = PairPayload.parse("clipdown://pair?pc=http://10.0.0.7:8765&token=x")
        assertEquals("http://10.0.0.7:8765", p?.phoneUrl)
        assertEquals("", p?.pin)
    }

    @Test
    fun `末尾斜杠被去掉`() {
        assertEquals("http://192.168.1.9:8765", PairPayload.parse("clipdown://pair?url=http://192.168.1.9:8765/")?.phoneUrl)
    }

    @Test
    fun `非 clipdown 协议一律拒绝`() {
        assertNull(PairPayload.parse("https://example.com/pair?url=http://1.2.3.4:8765"))
        assertNull(PairPayload.parse("http://1.2.3.4:8765"))
        assertNull(PairPayload.parse(""))
        assertNull(PairPayload.parse(null))
    }

    @Test
    fun `缺少 url 和 challenge 拒绝`() {
        assertNull(PairPayload.parse("clipdown://pair?pin=123456"))
    }

    @Test
    fun `非法地址拒绝`() {
        assertNull(PairPayload.parse("clipdown://pair?url=ftp://1.2.3.4:8765&pin=123456"))
        assertNull(PairPayload.parse("clipdown://pair?url=not-a-url&pin=123456"))
    }

    @Test
    fun `PIN 只保留数字且截断六位`() {
        assertEquals("123456", PairPayload.parse("clipdown://pair?url=http://a.io:8765&pin=12-34-56-78")?.pin)
    }

    @Test
    fun `地址形态校验`() {
        assertTrue(PairPayload.isValidHttpUrl("http://192.168.1.1:8765"))
        assertTrue(PairPayload.isValidHttpUrl("https://a.example.com"))
        assertFalse(PairPayload.isValidHttpUrl("192.168.1.1:8765"))
        assertFalse(PairPayload.isValidHttpUrl("ftp://192.168.1.1"))
    }
}
