package com.ld.ktv

import com.ld.ktv.source.KugouSource
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])

class LyricRestore2215Test {
    private fun b64Krc(text: String): String {
        val key = byteArrayOf(64, 71, 97, 119, 94, 50, 116, 71, 81, 54, 49, 45, 206.toByte(), 210.toByte(), 110, 105)
        val bytes = text.toByteArray(Charsets.UTF_8)
        val bos = java.io.ByteArrayOutputStream()
        val def = java.util.zip.Deflater()
        def.setInput(bytes)
        def.finish()
        val buf = ByteArray(4096)
        while (!def.finished()) bos.write(buf, 0, def.deflate(buf))
        val compressed = bos.toByteArray()
        val raw = ByteArray(4 + compressed.size)
        System.arraycopy("krc1".toByteArray(Charsets.US_ASCII), 0, raw, 0, 4)
        for (i in compressed.indices) raw[4 + i] = (compressed[i].toInt() xor key[i % 16].toInt()).toByte()
        return android.util.Base64.encodeToString(raw, android.util.Base64.DEFAULT)
    }

    @Test
    fun lyricByHashExactModeSkipsFuzzyManYesWhenHashHasNoBoundLyric() {
        val requested = mutableListOf<String>()
        val krcB64 = b64Krc("[20000,4000]<0,500,0>第<500,500,0>一<1000,1000,0>句")
        val src = KugouSource { url, _ ->
            requested.add(url)
            when {
                url.contains("man=no") -> "{\"candidates\":[]}"
                url.contains("man=yes") -> "{\"candidates\":[{\"id\":\"99\",\"accesskey\":\"k\",\"singer\":\"孙燕姿\",\"duration\":263000,\"song\":\"我怀念的\"}]}"
                url.contains("/download") -> "{\"content\":\"$krcB64\"}"
                else -> "{\"candidates\":[]}"
            }
        }
        val fuzzyAllowed = src.lyricByHash("deadbeefhash", "孙燕姿", "我怀念的", 263_000L, 5_000L)
        assertNotNull("默认模式仍允许 man=yes 兜底（兼容原曲查询）", fuzzyAllowed)
        requested.clear()
        val exactOnly = src.lyricByHash("deadbeefhash", "孙燕姿", "我怀念的", 263_000L, 5_000L, false)
        assertNull("allowFuzzy=false 时 man=no 无绑定词必须返回 null，交给按时长匹配的 lyricFor", exactOnly)
        assertTrue("不应再发出 man=yes 模糊请求", requested.none { it.contains("man=yes") })
    }
}
