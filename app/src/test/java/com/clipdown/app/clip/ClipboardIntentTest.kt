package com.clipdown.app.clip

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardIntentTest {

    @Test
    fun `应用内主动读取不提交到自动识别通道`() {
        assertFalse(ClipboardIntent.shouldAutoSubmit(LinkSource.FOREGROUND_CLIP))
        assertFalse(ClipboardIntent.shouldAutoSubmit(LinkSource.MANUAL))
    }

    @Test
    fun `分享由首页接管 后台自动识别仅保留外部来源`() {
        assertFalse(ClipboardIntent.shouldAutoSubmit(LinkSource.SHARE))
        assertTrue(ClipboardIntent.shouldAutoSubmit(LinkSource.PC_SYNC))
        assertTrue(ClipboardIntent.shouldAutoSubmit(LinkSource.ACCESSIBILITY))
        assertTrue(ClipboardIntent.shouldAutoSubmit(LinkSource.GATE_CLIP))
    }
}
