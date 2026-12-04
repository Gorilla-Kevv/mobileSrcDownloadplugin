package com.clipdown.app.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairConfirmationTest {

    @Test
    fun `扫描本机地址与正确PIN后才确认配对`() {
        val payload = PairPayloadData("http://192.168.1.8:8765", "012345", "token")
        assertNull(payload.mismatchReason("http://192.168.1.8:8765", "012345"))
        assertNull(payload.mismatchReason("http://192.168.1.8:8765/", "012345"))
    }

    @Test
    fun `电脑缓存的旧手机地址或PIN不得被误报成功`() {
        val payload = PairPayloadData("http://192.168.1.9:8765", "012345", "token")
        val addressError = payload.mismatchReason("http://192.168.1.8:8765", "012345")
        val pinError = PairPayloadData("http://192.168.1.8:8765", "999999", "token")
            .mismatchReason("http://192.168.1.8:8765", "012345")
        assertTrue(addressError != null && addressError.contains("地址"))
        assertTrue(pinError != null && pinError.contains("PIN"))
    }

    @Test
    fun `不完整PIN必须拒绝确认`() {
        val payload = PairPayloadData("http://192.168.1.8:8765", "12345", "token")
        assertFalse(payload.mismatchReason("http://192.168.1.8:8765", "123456") == null)
    }
}
