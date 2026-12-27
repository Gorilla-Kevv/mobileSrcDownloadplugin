package com.clipdown.app.sync

import org.junit.Assert.assertEquals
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

    @Test
    fun `Option B 挑战码单次消费且超时失效`() {
        SyncManager.clearPendingChallenge()
        val t0 = 1_000_000L
        assertTrue(SyncManager.registerPairChallenge("abcdef0123456789", nowMs = t0))
        assertFalse(SyncManager.consumePairChallenge("wrongtoken123456", nowMs = t0 + 1_000L))
        assertTrue(SyncManager.consumePairChallenge("abcdef0123456789", nowMs = t0 + 2_000L))
        // 单次使用：重放必须失败
        assertFalse(SyncManager.consumePairChallenge("abcdef0123456789", nowMs = t0 + 3_000L))

        // 超过 5 分钟自动过期
        assertTrue(SyncManager.registerPairChallenge("fedcba9876543210", nowMs = t0))
        assertFalse(SyncManager.consumePairChallenge("fedcba9876543210", nowMs = t0 + 5 * 60_000L + 1L))
    }

    @Test
    fun `手动配对未扫码也可正确记录已连接电脑状态`() {
        SyncManager.regeneratePin()
        assertFalse(SyncManager.isScanConfirmed.value)
        SyncManager.markComputerConnected("192.168.1.42")
        assertEquals("192.168.1.42", SyncManager.pairedComputer.value)
        assertTrue(SyncManager.lastSyncTime.value > 0L)
    }

    @Test
    fun `NetworkUtil 显式排除 VPN、蜂窝与 Wi-Fi Direct 接口`() {
        assertTrue(NetworkUtil.isExcludedInterface("tap0"))
        assertTrue(NetworkUtil.isExcludedInterface("tun0"))
        assertTrue(NetworkUtil.isExcludedInterface("wg0"))
        assertTrue(NetworkUtil.isExcludedInterface("ppp0"))
        assertTrue(NetworkUtil.isExcludedInterface("rmnet_data0"))
        assertTrue(NetworkUtil.isExcludedInterface("ccmni0"))
        assertTrue(NetworkUtil.isExcludedInterface("p2p-wlan0-0"))
        assertTrue(NetworkUtil.isExcludedInterface("dummy0"))

        assertFalse(NetworkUtil.isPreferredLanInterface("tap0"))
        assertFalse(NetworkUtil.isPreferredLanInterface("p2p-wlan0-0"))
        assertTrue(NetworkUtil.isPreferredLanInterface("wlan0"))
        assertTrue(NetworkUtil.isPreferredLanInterface("swlan0"))
        assertTrue(NetworkUtil.isPreferredLanInterface("ap0"))
        assertTrue(NetworkUtil.isPreferredLanInterface("eth0"))
    }
}
