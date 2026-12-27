package com.clipdown.app.data

import com.clipdown.parser.model.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CookieStoreTest {

    @Test
    fun `Instagram Cookie 严格校验非空精确键名 sessionid`() {
        assertFalse(CookieStore.isValidSessionCookie(Platform.INSTAGRAM, "mid=Z7r; csrftoken=abc"))
        assertFalse(CookieStore.isValidSessionCookie(Platform.INSTAGRAM, ""))
        assertFalse(CookieStore.isValidSessionCookie(Platform.INSTAGRAM, "sessionid=; csrftoken=abc"))
        assertFalse(CookieStore.isValidSessionCookie(Platform.INSTAGRAM, "fake_sessionid=123456"))
        assertTrue(CookieStore.isValidSessionCookie(Platform.INSTAGRAM, "mid=Z7r; csrftoken=abc; sessionid=123%3Axyz"))
    }

    @Test
    fun `小红书 Cookie 严格校验 web_session 拒绝仅含 a1 游客串`() {
        assertFalse(CookieStore.isValidSessionCookie(Platform.XIAOHONGSHU, "guest=xyz"))
        assertFalse(CookieStore.isValidSessionCookie(Platform.XIAOHONGSHU, "a1=18a123; gid=456"))
        assertFalse(CookieStore.isValidSessionCookie(Platform.XIAOHONGSHU, "web_session="))
        assertTrue(CookieStore.isValidSessionCookie(Platform.XIAOHONGSHU, "a1=18a123; web_session=010203"))
    }

    @Test
    fun `Facebook Cookie 需同时包含非空 c_user 与 xs`() {
        assertFalse(CookieStore.isValidSessionCookie(Platform.FACEBOOK, "fr=abc123"))
        assertFalse(CookieStore.isValidSessionCookie(Platform.FACEBOOK, "c_user=10001"))
        assertFalse(CookieStore.isValidSessionCookie(Platform.FACEBOOK, "xs=abcd"))
        assertTrue(CookieStore.isValidSessionCookie(Platform.FACEBOOK, "c_user=10001; xs=abcd"))
    }

    @Test
    fun `YouTube 拒绝匿名 VISITOR_INFO1_LIVE 并校验登录令牌`() {
        assertFalse(CookieStore.isValidSessionCookie(Platform.YOUTUBE, "VISITOR_INFO1_LIVE=abc123; PREF=tz=Asia"))
        assertTrue(CookieStore.isValidSessionCookie(Platform.YOUTUBE, "SAPISID=xyz123; SID=abc"))
        assertTrue(CookieStore.isValidSessionCookie(Platform.YOUTUBE, "LOGIN_INFO=AFmmF2sw"))
    }

    @Test
    fun `X Cookie 严格校验 auth_token 且清理 CRLF 控制符`() {
        assertFalse(CookieStore.isValidSessionCookie(Platform.X, "ct0=abc123"))
        assertTrue(CookieStore.isValidSessionCookie(Platform.X, "auth_token=tok123; ct0=abc"))
        assertEquals("auth_token=tok123", CookieStore.sanitize("auth_token=tok123\r\n\u0000"))
    }
}
