package com.realcheck.wechat.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.SecureRandom

class AdbCoreTest {

    @Test
    fun `SelfSignedX509Generator produces valid verifiable X509v3 certificate without BouncyCastle`() {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val kp = kpg.generateKeyPair()

        val cert = SelfSignedX509Generator.generate(kp)
        assertEquals(3, cert.version)
        assertTrue(cert.subjectX500Principal.name.contains("CN=RealFriendChecker"))
        cert.verify(kp.public)
        cert.checkValidity()
    }

    @Test
    fun `ShellOutputFramer handles multi-byte UTF-8 split at every byte boundary without corruption`() {
        val nonce = "abc1234567"
        val expectedBody = "微信好友：佩佩\n微信号：wxid_测试_🚀\n完成"
        val fullWire = "echo_noise\r\n__WFC_S_${nonce}__\r\n$expectedBody\r\n__WFC_E_${nonce}__\r\n"
            .toByteArray(Charsets.UTF_8)

        // Split at every single possible 1-byte, 2-byte, and arbitrary chunk boundary
        for (chunkSize in listOf(1, 2, 3, 5, 7, 13, 64)) {
            val framer = ShellOutputFramer(nonce)
            var extracted: String? = null
            var offset = 0
            while (offset < fullWire.size && extracted == null) {
                val len = minOf(chunkSize, fullWire.size - offset)
                val slice = fullWire.copyOfRange(offset, offset + len)
                extracted = framer.appendAndTryExtract(slice, len)
                offset += len
            }
            assertNotNull("Failed to extract for chunkSize=$chunkSize", extracted)
            assertFalse("Must not contain U+FFFD for chunkSize=$chunkSize", extracted!!.contains('\uFFFD'))
            assertEquals("Mismatch for chunkSize=$chunkSize", expectedBody, extracted)
        }
    }

    @Test
    fun `ShellOutputFramer enforces max buffer limit`() {
        val framer = ShellOutputFramer("n1", maxBufferBytes = 64)
        var threw = false
        try {
            framer.appendAndTryExtract(ByteArray(100) { 'A'.code.toByte() }, 100)
        } catch (_: IOException) {
            threw = true
        }
        assertTrue("Expected IOException when exceeding maxBufferBytes", threw)
    }

    @Test
    fun `parseWindowStateOutput detects focus, shade, and FLAG_SECURE in single pass`() {
        val normalOut = """
            F:  mCurrentFocus=Window{a06969c u0 com.tencent.mm/com.tencent.mm.ui.LauncherUI}
            S:  WindowStateAnimator{123 NotificationShade}:
            S:    isOnScreen=false isVisible=false
        """.trimIndent()
        val snap1 = LocalAdbClient.parseWindowStateOutput(normalOut, 1000L)
        assertTrue(snap1.currentFocus.contains("LauncherUI"))
        assertFalse(snap1.shadeExpanded)
        assertFalse(snap1.hasSecureFlag)

        val shadeOut = """
            F:  mCurrentFocus=Window{123 u0 com.android.systemui/NotificationShade}
            S:    isOnScreen=true
        """.trimIndent()
        val snap2 = LocalAdbClient.parseWindowStateOutput(shadeOut, 2000L)
        assertTrue(snap2.shadeExpanded)

        val secureOut = """
            F:  mCurrentFocus=Window{3bd6e96 u0 com.tencent.mm/com.tencent.mm.framework.app.UIPageFragmentActivity}
            SEC:  mAttrs={(0,0)(fillxfill) fl=FLAG_SECURE}
        """.trimIndent()
        val snap3 = LocalAdbClient.parseWindowStateOutput(secureOut, 3000L)
        assertTrue(snap3.hasSecureFlag)
        assertTrue(snap3.currentFocus.contains("UIPageFragmentActivity"))

        val empty = LocalAdbClient.parseWindowStateOutput("", 3000L)
        assertEquals("", empty.currentFocus)
        assertNull(ShellOutputFramer("x").appendAndTryExtract(ByteArray(0), 0))
    }
}
