package com.ld.ktv

import com.ld.ktv.util.CookieNormalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cookie 规整器：覆盖请求头整串、Cookie: 前缀、Application 表格复制、
 * 多行 k=v 等粘贴姿势，并校验键名识别（大小写不敏感）。
 */
class CookieNormalizerTest {

    @Test
    fun parsesRequestHeaderStringWithTokenAndUserid() {
        val raw = "Cookie: userid=123456; token=abcDEF789; kg_mid=xyz098"
        val cleaned = CookieNormalizer.normalize(raw)
        assertTrue(CookieNormalizer.hasAny(cleaned, "userid", "token"))
        assertTrue(CookieNormalizer.keys(cleaned).contains("kg_mid"))
    }

    @Test
    fun recognizesTokenOnlyAsCredential() {
        // 网页版可能只带 token，不带 userid
        val cleaned = CookieNormalizer.normalize("token=abcDEF789; kg_mid=xyz098")
        assertTrue(CookieNormalizer.hasAny(cleaned, "token"))
        assertFalse(CookieNormalizer.hasAny(cleaned, "userid"))
    }

    @Test
    fun parsesApplicationTableTabCopy() {
        val raw = "userid\t123456"
        val cleaned = CookieNormalizer.normalize(raw)
        assertTrue(CookieNormalizer.hasAny(cleaned, "userid"))
        assertEquals("123456", CookieNormalizer.valueOf(cleaned, "userid"))
    }

    @Test
    fun parsesMultilineKv() {
        val raw = "userid=123456\ntoken=abcDEF789"
        val cleaned = CookieNormalizer.normalize(raw)
        assertTrue(CookieNormalizer.hasAny(cleaned, "userid"))
        assertTrue(CookieNormalizer.hasAny(cleaned, "token"))
    }

    @Test
    fun keysAreLowercasedAndDeduplicated() {
        val cleaned = CookieNormalizer.normalize("UserID=1; TOKEN=a; userid=2")
        assertEquals(listOf("userid", "token"), CookieNormalizer.keys(cleaned))
    }

    @Test
    fun blankInputIsBlank() {
        assertTrue(CookieNormalizer.normalize("   ").isBlank())
    }
}
