package com.realcheck.wechat

import com.realcheck.wechat.checker.CheckerConfig
import com.realcheck.wechat.update.AppUpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BaselineRegressionTest {

    @Test
    fun `semver comparison handles standard and prefixed versions`() {
        assertTrue(AppUpdateChecker.compareSemver("1.3.0", "1.2.3") > 0)
        assertTrue(AppUpdateChecker.compareSemver("2.0.0", "1.9.9") > 0)
        assertEquals(0, AppUpdateChecker.compareSemver("1.2.3", "1.2.3"))
        assertTrue(AppUpdateChecker.compareSemver("1.2.2", "1.2.3") < 0)
        assertTrue(AppUpdateChecker.compareSemver("1.2.3.1", "1.2.3") > 0)
    }

    @Test
    fun `validateAmount accepts valid values and rejects invalid values`() {
        assertEquals("0.01", CheckerConfig(transferAmount = " 0.01 ").validateAmount())
        assertEquals("1", CheckerConfig(transferAmount = "1").validateAmount())
        assertEquals("12.34", CheckerConfig(transferAmount = "12.34").validateAmount())

        val invalid = listOf("0", "0.00", "-0.01", "0.001", "abc", "", "1.2.3")
        for (bad in invalid) {
            var threw = false
            try {
                CheckerConfig(transferAmount = bad).validateAmount()
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected IllegalArgumentException for '$bad'", threw)
        }
    }

    @Test
    fun `demonstrates legacy chunked UTF-8 decode bug when 3-byte char splits across reads`() {
        // Reproduces the exact bug in legacy LocalAdbClient.runInPersistentShell:
        // Decoding each read() chunk independently into UTF-8 String corrupts multi-byte Chinese characters.
        val payload = "__WFC_S_abc__\n微信好友：张三\n__WFC_E_abc__\n".toByteArray(Charsets.UTF_8)
        val splitIndex = payload.indexOf('微'.toString().toByteArray(Charsets.UTF_8)[0]) + 1
        val legacyDecoded = String(payload, 0, splitIndex, Charsets.UTF_8) +
            String(payload, splitIndex, payload.size - splitIndex, Charsets.UTF_8)
        assertTrue("Legacy chunked decoding corrupts split UTF-8 into U+FFFD", legacyDecoded.contains('\uFFFD'))
    }
}
