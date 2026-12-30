package com.ld.ktv

import com.ld.ktv.data.Song
import com.ld.ktv.play.PlaybackHub
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 播放中枢：网页端与播放页共用的状态机 + 待唱队列。
 * 这些用例保证「网页点歌 / 加队列 / 控音量 / 切伴奏」改的状态都能被播放页读到。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackHubTest {

    private class FakeHost : PlaybackHub.Host {
        var played: Song? = null
        var paused = false
        var resumed = false
        var accompaniment: Boolean? = null
        var volume: Int? = null
        var key: Int? = null
        var retried = false
        var exited = false

        override fun hostPlay(song: Song, accompaniment: Boolean) {
            played = song
        }

        override fun hostPause() {
            paused = true
        }

        override fun hostResume() {
            resumed = true
        }

        override fun hostAccompaniment(enabled: Boolean) {
            accompaniment = enabled
        }

        override fun hostVolume(value: Int) {
            volume = value
        }

        override fun hostKey(value: Int) {
            key = value
        }

        var restarted = false

        override fun hostRestart() {
            restarted = true
        }

        override fun hostRetry() {
            retried = true
        }

        override fun hostExit() {
            exited = true
        }
    }

    private fun song(id: String) = Song("fivesing", id, "歌$id", "歌手")

    @Before
    fun setUp() = PlaybackHub.reset()

    @After
    fun tearDown() = PlaybackHub.reset()

    @Test
    fun queueRejectsDuplicatesAndSupportsTopAndRemove() {
        assertTrue(PlaybackHub.enqueue(song("1")))
        assertTrue(PlaybackHub.enqueue(song("2")))
        assertFalse("同一首歌不应重复入队", PlaybackHub.enqueue(song("1")))
        assertEquals(2, PlaybackHub.queueSize())

        assertTrue(PlaybackHub.moveTop(1))
        assertEquals("2", PlaybackHub.queueSnapshot().first().id)
        assertFalse("已在队首时置顶应返回 false", PlaybackHub.moveTop(0))

        assertTrue(PlaybackHub.removeAt(0))
        assertEquals(1, PlaybackHub.queueSize())
        assertFalse("越界删除应返回 false", PlaybackHub.removeAt(5))
    }

    @Test
    fun takeNextConsumesQueueInOrder() {
        PlaybackHub.enqueue(song("a"))
        PlaybackHub.enqueue(song("b"))
        assertEquals("a", PlaybackHub.takeNext()?.id)
        assertEquals("b", PlaybackHub.takeNext()?.id)
        assertEquals(null, PlaybackHub.takeNext())
    }

    @Test
    fun skipToNextPlaysHeadOrReportsEmpty() {
        val host = FakeHost()
        PlaybackHub.host = host
        assertFalse("队列为空时不能切歌", PlaybackHub.skipToNext())

        PlaybackHub.enqueue(song("x"))
        assertTrue(PlaybackHub.skipToNext())
        assertEquals("x", host.played?.id)
        assertEquals(0, PlaybackHub.queueSize())
    }

    @Test
    fun controlClampsAndForwardsToHost() {
        val host = FakeHost()
        PlaybackHub.host = host

        PlaybackHub.setVolume(160)
        assertEquals(100, PlaybackHub.state.volume)
        assertEquals(100, host.volume)

        PlaybackHub.setVolume(-5)
        assertEquals(0, PlaybackHub.state.volume)

        PlaybackHub.setKey(-30)
        assertEquals(-12, PlaybackHub.state.key)
        PlaybackHub.setKey(30)
        assertEquals(12, PlaybackHub.state.key)
        assertEquals(12, host.key)

        PlaybackHub.setAccompaniment(false)
        assertFalse(PlaybackHub.state.accompaniment)
        assertEquals(false, host.accompaniment)

        PlaybackHub.togglePlayPause()
        assertTrue("默认未播放，切换应走 resume", host.resumed)
        PlaybackHub.setPlaying(true)
        PlaybackHub.togglePlayPause()
        assertTrue(host.paused)

        PlaybackHub.retry()
        assertTrue(host.retried)
        PlaybackHub.exitPlayback()
        assertTrue(host.exited)
    }

    @Test
    fun stateJsonCarriesEverythingTheWebPageNeeds() {
        // 其它测试类的播放页可能仍在后台跑，先清干净再看序列化结果
        PlaybackHub.reset()
        PlaybackHub.enqueue(song("q1"))
        PlaybackHub.enqueue(song("q2"))
        PlaybackHub.report(
            song = song("now"),
            phase = PlaybackHub.Phase.READY,
            playing = true,
            accompaniment = false,
            note = "平台伴奏",
            error = null
        )

        val json = PlaybackHub.stateJson()
        assertEquals("READY", json.getString("phase"))
        assertTrue(json.getBoolean("playing"))
        assertFalse(json.getBoolean("accompaniment"))
        assertEquals("now", json.getJSONObject("song").getString("id"))
        assertEquals(2, json.getJSONArray("queue").length())
        assertEquals("平台伴奏", json.getString("note"))
        assertNotNull(json.getString("sourceId"))
    }

    @Test
    fun playNowUsesHostWhenPlayerIsOpen() {
        val host = FakeHost()
        PlaybackHub.host = host
        PlaybackHub.playNow(song("p"))
        assertEquals("p", host.played?.id)
    }

    @Test
    fun resetClearsQueueAndState() {
        PlaybackHub.enqueue(song("r"))
        PlaybackHub.report(phase = PlaybackHub.Phase.ERROR)
        PlaybackHub.reset()
        assertEquals(0, PlaybackHub.queueSize())
        assertEquals(PlaybackHub.Phase.IDLE, PlaybackHub.state.phase)
        assertEquals(null, PlaybackHub.host)
    }
}
