package com.ld.ktv

import com.google.gson.JsonObject
import com.ld.ktv.data.Song
import com.ld.ktv.source.LrclibSource
import com.ld.ktv.source.LyricFallback
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricFallbackTest {

    private fun song(name: String, singer: String) =
        Song("netease", "1", name, singer, durationMs = 254_000L)

    @Test
    fun neteaseFallbackMatchesSameSongAndArtist() {
        val target = song("唯一", "邓紫棋")
        assertTrue(LyricFallback.matches(Song("netease", "2", "唯一", "邓紫棋"), target))
        // 同名他人版本不匹配
        assertFalse(LyricFallback.matches(Song("netease", "3", "唯一", "王力宏"), target))
        // 别的歌不匹配
        assertFalse(LyricFallback.matches(Song("netease", "4", "存在", "邓紫棋"), target))
    }

    @Test
    fun neteaseFallbackDuetEitherMember() {
        val target = song("红颜知己", "王峰/安静")
        assertTrue(LyricFallback.matches(Song("netease", "5", "红颜知己", "安静"), target))
        assertTrue(LyricFallback.matches(Song("netease", "6", "红颜知己", "王峰"), target))
        assertFalse(LyricFallback.matches(Song("netease", "7", "红颜知己", "王少杰"), target))
    }

    @Test
    fun lrclibGateMatchesSameVersion() {
        val target = song("唯一", "邓紫棋")
        assertTrue(LrclibSource.matches(candidate("唯一", "邓紫棋"), target))
        assertFalse(LrclibSource.matches(candidate("唯一", "王力宏"), target))
        assertFalse(LrclibSource.matches(candidate("存在", "邓紫棋"), target))
    }

    @Test
    fun lrclibGateDuetEitherMember() {
        val target = song("红颜知己", "王峰/安静")
        assertTrue(LrclibSource.matches(candidate("红颜知己", "安静"), target))
        assertTrue(LrclibSource.matches(candidate("红颜知己", "王峰"), target))
        assertFalse(LrclibSource.matches(candidate("红颜知己", "王少杰"), target))
    }

    private fun candidate(name: String, artist: String): JsonObject = JsonObject().apply {
        addProperty("trackName", name)
        addProperty("artistName", artist)
        addProperty("duration", 254f)
        addProperty("syncedLyrics", "[00:15.12] 你真的懂唯一的定義")
    }
}
