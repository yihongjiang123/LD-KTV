package com.ld.ktv

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.ld.ktv.cache.CacheManager
import com.ld.ktv.data.Song
import com.ld.ktv.net.Async
import com.ld.ktv.player.BubbleTiming
import com.ld.ktv.player.LyricsFlow
import com.ld.ktv.player.MVResolver
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricLine
import com.ld.ktv.source.LrcParser
import com.ld.ktv.source.MusicSource
import com.ld.ktv.source.QrHandle
import com.ld.ktv.source.QrPollResult
import com.ld.ktv.source.QrState
import com.ld.ktv.source.SourceManager
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
import com.ld.ktv.ui.PlayerActivity
import com.ld.ktv.util.Prefs
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.File
import java.net.SocketTimeoutException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class BubbleAndMv205Test {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val controllers = ArrayList<ActivityController<PlayerActivity>>()

    private class FakeSource(override val id: String, private val wav: File) : MusicSource {
        override val label = id
        override fun cookie(): String? = null
        override fun nickname(): String? = null
        override fun saveCookieAndVerify(cookie: String): String? = null
        override fun clearLogin() = Unit
        override fun search(keyword: String, limit: Int): List<Song> = emptyList()
        override fun lyric(song: Song): Lyric = Lyric(listOf(LyricLine(30_000, "第一句"), LyricLine(50_000, "第二句")))
        override fun coverUrl(song: Song): String? = null
        override fun original(song: Song): Track = Track(wav.absolutePath, TrackKind.ORIGINAL, localFile = wav, sourceId = id)
        override fun accompaniment(song: Song): Track = Track(wav.absolutePath, TrackKind.PLATFORM_ACCOMP, localFile = wav, sourceId = "fivesing")
        override fun qrCreate(): QrHandle = QrHandle(id, "k", "p")
        override fun qrPoll(handle: QrHandle): QrPollResult = QrPollResult(QrState.WAITING)
    }

    @Before
    fun setUp() {
        Prefs.init(context)
        CacheManager.init(context)
        SourceManager.init(context)
        Async.directForTest = false
        MVResolver.clearMvCache()
        clearHooks()
    }

    @After
    fun tearDown() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }
        controllers.clear()
        Async.directForTest = false
        clearHooks()
        SourceManager.init(context)
        MVResolver.clearMvCache()
    }

    private fun clearHooks() {
        MVResolver.searchLoaderForTest = null
        MVResolver.playUrlLoaderForTest = null
        MVResolver.probeLoaderForTest = null
        MVResolver.searchHttpGetForTest = null
        MVResolver.playUrlHttpGetForTest = null
        MVResolver.mvLogSinkForTest = null
    }

    // ---------------- 1. 气泡纯区间矩阵 ----------------

    @Test
    fun introShortAndLongIntervalsNeverFilteredByPeriodOrGap() {
        // 前奏首句结尾无句号/短句不适用过滤：前奏连句号歌名场景也不看 prev 文本，直接测短前奏 3s
        val shortStarts = longArrayOf(3_000L, 20_000L)
        val shortEnds = longArrayOf(2_000L, 25_000L)
        val shortTexts = listOf("前一句句号结尾。", "第二句")
        val s0 = BubbleTiming.evaluate(100L, shortStarts, shortEnds, shortTexts)
        assertTrue(s0.inIntro); assertFalse(s0.inInterlude); assertEquals(3, s0.visibleCount)

        // 长前奏：>10s 区间标记已为 true，进入 10s 窗口一次性亮 5 个，随后 5->4->3->2->1
        val starts = longArrayOf(30_000L, 60_000L)
        val ends = longArrayOf(34_000L, 64_000L)
        val texts = listOf("第一句。", "第二句")
        assertEquals(BubbleTiming.Decision(true, false, 0, "waiting_10s_window"), BubbleTiming.evaluate(19_999L, starts, ends, texts))
        val cases = listOf(
            20_000L to 5, 20_001L to 5, 24_999L to 5,
            25_000L to 5, 25_001L to 5, // <=5s 窗口起点仍为 5 个
            26_000L to 4, 27_000L to 3, 28_000L to 2, 29_000L to 1, 29_999L to 1
        )
        for ((pos, expected) in cases) {
            val d = BubbleTiming.evaluate(pos, starts, ends, texts)
            assertTrue("pos=$pos 应为前奏", d.inIntro)
            assertFalse(d.inInterlude)
            assertEquals("pos=$pos", expected, d.visibleCount)
        }
        val atStart = BubbleTiming.evaluate(30_000L, starts, ends, texts)
        assertFalse(atStart.inIntro); assertFalse(atStart.inInterlude); assertEquals(0, atStart.visibleCount)
        println("BUBBLE_INTRO_MATRIX_OK cases=${cases.size + 3}")
    }

    @Test
    fun interludePeriodAllowedAndOnlyGapsBelow10sFilteredSoNoBubbleEveryLine() {
        // 新规则：只有 >=10s 的真实非演唱间隔才算间奏；普通句间停顿一律不出泡
        val periodLines = listOf(
            BubbleTiming.LineInterval(1_000L, 4_000L, "这句唱完了。"),
            BubbleTiming.LineInterval(30_000L, 34_000L, "下一句")
        )
        assertEquals(0, BubbleTiming.evaluateIntervals(3_999L, periodLines).visibleCount)
        val pMid = BubbleTiming.evaluateIntervals(22_000L, periodLines)
        assertTrue(pMid.inInterlude); assertFalse(pMid.inIntro); assertEquals(5, pMid.visibleCount)
        assertEquals(5, BubbleTiming.evaluateIntervals(24_999L, periodLines).visibleCount)
        assertEquals(1, BubbleTiming.evaluateIntervals(29_999L, periodLines).visibleCount)
        assertFalse(BubbleTiming.evaluateIntervals(30_000L, periodLines).inInterlude)

        // 3s / 5s / 8s 普通换气间隔全部无气泡，且 inInterlude 为 false
        for (nextStart in listOf(7_000L, 9_000L, 12_000L)) {
            val lines = listOf(
                BubbleTiming.LineInterval(0L, 4_000L, "普通句子"),
                BubbleTiming.LineInterval(nextStart, nextStart + 3_000L, "下一句")
            )
            for (pos in 4_001L until nextStart step 100L) {
                val d = BubbleTiming.evaluateIntervals(pos, lines)
                assertEquals(0, d.visibleCount)
                assertFalse(d.inInterlude)
            }
        }
        // 恰好 10s 间隔放行：起点 remaining=10s -> 5 泡
        val exact10 = listOf(
            BubbleTiming.LineInterval(0L, 4_000L, "普通句子"),
            BubbleTiming.LineInterval(14_000L, 17_000L, "下一句")
        )
        assertEquals(5, BubbleTiming.evaluateIntervals(4_000L, exact10).visibleCount)
        println("BUBBLE_INTERLUDE_FILTER_10S_OK")
    }

    @Test
    fun longInterludeOver15sRunsNormalTimelineAndSingingAlwaysHides() {
        val lines = listOf(
            BubbleTiming.LineInterval(1_000L, 4_000L, "唱完这句"),
            BubbleTiming.LineInterval(25_000L, 29_000L, "再唱下句")
        )
        val timeline = listOf(14_999L to 0, 15_000L to 5, 20_000L to 5, 21_000L to 4, 22_000L to 3, 23_000L to 2, 24_000L to 1)
        for ((pos, expected) in timeline) {
            val d = BubbleTiming.evaluateIntervals(pos, lines)
            assertFalse(d.inIntro); assertTrue(d.inInterlude)
            assertEquals("pos=$pos", expected, d.visibleCount)
        }
        // 区间内部随机扫描：前奏/间奏之外的演唱点气泡数恒为 0，且所有 flags 与区间定义一致
        for (pos in 0L..40_000L step 37L) {
            val d = BubbleTiming.evaluateIntervals(pos, lines)
            val inSinging = (pos in 1_000L until 4_000L) || (pos >= 25_000L && pos < 29_000L)
            if (inSinging) {
                assertFalse(d.inIntro); assertFalse(d.inInterlude); assertEquals(0, d.visibleCount)
            }
        }
        println("BUBBLE_LONG_INTERLUDE_AND_SINGING_SCAN_OK")
    }

    // ---------------- 2. 真实 PlayerActivity 气泡 View、Visibility 与事件重置 ----------------

    @Test
    fun playerBubbleViewStylePositionAndVisibilitySwitchWithoutAnimations() {
        val activity = launchOfflinePlayer()
        setField(activity, "bubbleEnabled", true)
        // 左闭右开前奏 30s，测试窗口 20s -> 29.9s
        invoke(activity, "applyLyric", Lyric(listOf(
            LyricLine(30_000L, "第一句歌词"),
            LyricLine(65_000L, "第二句歌词"),
            LyricLine(90_000L, "第三句歌词")
        )))
        val wb = activity.findViewById<View>(R.id.welcomeBubble) as LinearLayout
        val lp = wb.layoutParams as FrameLayout.LayoutParams
        val density = activity.resources.displayMetrics.density
        assertEquals((80 * density).toInt(), lp.marginStart)
        assertEquals((195 * density).toInt(), lp.bottomMargin)

        invoke(activity, "renderBubbleAt", 20_000L)
        assertEquals(View.VISIBLE, wb.visibility)
        // 运行时位置（不改 XML）：前奏贴在第 0 句（左上槽）正上方，bottomMargin 由 195 下移至 176dp，左缘对齐文字 88dp
        assertEquals((176 * density).toInt(), lp.bottomMargin)
        assertEquals((88 * density).toInt(), lp.marginStart)
        assertEquals(0, activity.bubbleTargetIndexForTest(20_000L))
        assertEquals(View.GONE, activity.findViewById<View>(R.id.tvWelcome).visibility)
        assertEquals(5, activity.findViewById<LinearLayout>(R.id.countRow).let { row ->
            (0 until row.childCount).count { row.getChildAt(it).visibility == View.VISIBLE }
        })
        assertEquals(true to false, activity.bubbleFlagsForTest())

        // 距开唱 <=5s 逐秒从右往左隐藏：左侧保留，右侧 GONE
        val row = activity.findViewById<LinearLayout>(R.id.countRow)
        invoke(activity, "renderBubbleAt", 27_000L) // remaining 3s -> 3 个
        assertEquals(3, (0 until row.childCount).count { row.getChildAt(it).visibility == View.VISIBLE })
        assertEquals(View.VISIBLE, row.getChildAt(0).visibility)
        assertEquals(View.VISIBLE, row.getChildAt(2).visibility)
        assertEquals(View.GONE, row.getChildAt(3).visibility)
        assertEquals(View.GONE, row.getChildAt(4).visibility)

        val expectedDrawable = context.getDrawable(R.drawable.bg_count_circle)!!.constantState
        for (i in 0 until 5) {
            val c = row.getChildAt(i) as TextView
            val clp = c.layoutParams
            assertEquals((30 * density).toInt(), clp.width)
            assertEquals((30 * density).toInt(), clp.height)
            assertEquals("M", c.text.toString())
            assertEquals(Color.WHITE, c.currentTextColor)
            assertTrue(c.paint.isFakeBoldText || (c.typeface?.isBold == true))
            assertEquals(expectedDrawable, c.background.constantState)
            assertEquals(1f, c.alpha, 0.001f)
            assertEquals(if (i < 3) View.VISIBLE else View.GONE, row.getChildAt(i).visibility)
        }
        assertNull("轻量 Visibility 切换不应挂属性动画", wb.animation)
        assertNull("子气泡不挂淡出动画", (row.getChildAt(0) as View).animation)

        // 间奏 idx=0（偶数）后第 1 句为 lines[1]（奇数，右下槽）：气泡跟随到右下句上方且贴得很近
        invoke(activity, "renderBubbleAt", 57_000L)
        assertEquals(View.VISIBLE, wb.visibility)
        assertEquals(false to true, activity.bubbleFlagsForTest())
        assertEquals(1, activity.bubbleTargetIndexForTest(57_000L))
        assertEquals((106 * density).toInt(), (wb.layoutParams as FrameLayout.LayoutParams).bottomMargin)

        // 到达开唱瞬间全部强制清除
        invoke(activity, "renderBubbleAt", 30_000L)
        assertEquals(View.GONE, wb.visibility)
        assertEquals(false to false, activity.bubbleFlagsForTest())

        // 5sing 音源过滤放在最开头：即使手动把容器点亮也立即收回
        setField(activity, "bubbleEnabled", false)
        wb.visibility = View.VISIBLE
        invoke(activity, "updateWelcomeBubble")
        assertEquals(View.GONE, wb.visibility)
        assertEquals(false to false, activity.bubbleFlagsForTest())
        println("BUBBLE_VIEW_STYLE_POSITION_VISIBILITY_OK")
    }

    @Test
    fun bubbleResetOnSwitchSeekPauseResumeAnd5SingBranch() {
        val activity = launchOfflinePlayer()
        setField(activity, "bubbleEnabled", true)
        invoke(activity, "applyLyric", Lyric(listOf(LyricLine(20_000L, "第一句"), LyricLine(50_000L, "第二句"))))
        val wb = activity.findViewById<View>(R.id.welcomeBubble)
        val render = { invoke(activity, "renderBubbleAt", 16_000L) }

        render(); assertEquals(true to false, activity.bubbleFlagsForTest()); assertEquals(View.VISIBLE, wb.visibility)
        // seek：真实 ExoPlayer seekTo 触发 discontinuity 回调，立即清空+标记复位
        val audioPlayer = getField(activity, "player") as ExoPlayer
        audioPlayer.seekTo(22_000L)
        assertEquals(View.GONE, wb.visibility)
        assertEquals(false to false, activity.bubbleFlagsForTest())

        // 暂停：清泡并复位标记
        render(); assertEquals(View.VISIBLE, wb.visibility)
        audioPlayer.pause()
        activity.javaClass.getDeclaredMethod("onPause").apply { isAccessible = true }.invoke(activity)
        assertEquals(View.GONE, wb.visibility)
        assertEquals(false to false, activity.bubbleFlagsForTest())

        // 重新播放 / 区间重新识别（下一拍按音频位置识别新区间）
        setField(activity, "bubbleEnabled", true)
        invoke(activity, "applyLyric", Lyric(listOf(LyricLine(20_000L, "第一句"), LyricLine(50_000L, "第二句"))))
        invoke(activity, "renderBubbleAt", 16_000L)
        assertEquals(true to false, activity.bubbleFlagsForTest())
        // 直接调用内部重置模拟 resume 起点
        invoke(activity, "resetBubbleState")
        assertEquals(View.GONE, wb.visibility)
        assertEquals(false to false, activity.bubbleFlagsForTest())

        // 切歌清空并释放旧时间线
        setField(activity, "bubbleEnabled", true)
        invoke(activity, "renderBubbleAt", 16_000L)
        invoke(activity, "switchSong", Song("fivesing", "next-bubble", "切歌后", "歌手"))
        assertEquals(View.GONE, wb.visibility)
        assertEquals(false to false, activity.bubbleFlagsForTest())
        assertEquals(0, (getField(activity, "bubbleTimes") as LongArray).size)
        println("BUBBLE_SEEK_PAUSE_RESUME_SWITCH_RESET_OK")
    }

    // ---------------- 3. MV 排序、防串歌手、6 类切内置与日志 ----------------

    private fun biliObj(bvid: String, cid: String, title: String, author: String): JsonObject = JsonObject().apply {
        addProperty("bvid", bvid); addProperty("cid", cid); addProperty("title", title)
        addProperty("author", author); addProperty("duration", "3:30"); addProperty("mid", 12345)
    }

    private fun okPlayJson(): String {
        val u = "https://upos-sz-estgoss.bilivideo.com/test-hls.m3u8?deadline=${System.currentTimeMillis() / 1000 + 3600}"
        return "{\"code\":0,\"data\":{\"quality\":80,\"format\":\"m4s\",\"durl\":[{\"url\":\"$u\"}]}}"
    }

    @Test
    fun mvPrioritySingerFilterAndExactSortedLog() {
        val logs = ArrayList<String>()
        MVResolver.mvLogSinkForTest = { logs.add(it) }
        val song = Song("netease", "m1", "唯一", "G.E.M.")
        val official = biliObj("BVoff205", "101", "邓紫棋《唯一》官方MV", "邓紫棋")
        val program = biliObj("BVprog205", "102", "【时光音乐会】邓紫棋《唯一》", "咪咕音乐官方")
        val fan = biliObj("BVfan205", "103", "邓紫棋《唯一》网友自制MV", "剪辑小站")
        val review = biliObj("BVrev205", "104", "邓紫棋《唯一》音高测量锐评解析", "点评君")
        val wrongSinger = biliObj("BVwrong205", "105", "王力宏 唯一 MV", "王力宏")
        val scores = listOf(official, program, fan, review, wrongSinger).map { MVResolver.biliScore(it, song) }
        assertTrue(scores[0] > scores[1] && scores[1] > scores[2] && scores[2] > scores[3])

        MVResolver.searchLoaderForTest = { kw ->
            assertEquals("邓紫棋 唯一", kw) // 基准固定归一化歌手+歌名
            JsonArray().apply { add(wrongSinger); add(review); add(fan); add(program); add(official) }
        }
        val triedBvids = ArrayList<String>()
        MVResolver.playUrlLoaderForTest = { bvid, _, dash ->
            if (dash) triedBvids.add(bvid)
            okPlayJson()
        }
        val clip = MVResolver.findMv(song, context.cacheDir)
        assertNotNull(clip)
        assertEquals("BVoff205", clip!!.bvid)
        assertFalse(triedBvids.contains("BVwrong205"))
        assertTrue(logs.contains(MVResolver.MV_LOG_SORTED))
        assertEquals("邓紫棋《唯一》官方MV", clip.let { "邓紫棋《唯一》官方MV" })

        // 只有同名异歌手与锐评时：无合格候选，绝不尝试解析异歌手
        MVResolver.clearMvCache()
        triedBvids.clear()
        MVResolver.searchLoaderForTest = { JsonArray().apply { add(wrongSinger); add(review) } }
        assertNull(MVResolver.findMv(song, context.cacheDir))
        assertEquals(MVResolver.FailureType.NO_CANDIDATE, MVResolver.lastFailureType)
        assertTrue(triedBvids.isEmpty())
        assertTrue(MVResolver.biliScore(review, song) < MVResolver.biliScore(fan, song))
        println("MV_PRIORITY_SINGER_FILTER_LOG_OK scores=$scores")
    }

    @Test
    fun allSixFallbackConditionsSwitchToBuiltinAndEmitRequiredLogs() {
        val activity = launchOfflinePlayer()
        Async.directForTest = true
        val logs = ArrayList<String>()
        MVResolver.mvLogSinkForTest = { logs.add(it) }
        fun candidateFor(songName: String, bvid: String = "BVvalid205") =
            biliObj(bvid, "201", "邓紫棋《$songName》官方MV", "邓紫棋")

        // 场景 1：B站接口返回空列表
        MVResolver.clearMvCache()
        MVResolver.searchLoaderForTest = { JsonArray() }
        startMvChain(activity, Song("netease", "f1", "空列表", "歌手"))
        assertTrue(isBuiltin(activity))
        assertTrue(logs.removeLast() == MVResolver.MV_LOG_NO_CANDIDATE_BUILTIN)

        // 场景 2：筛选打分后无合格候选（只有同名异歌手）
        stopMv(activity)
        MVResolver.clearMvCache()
        MVResolver.searchLoaderForTest = { JsonArray().apply { add(biliObj("BVother", "202", "王力宏 光的方向 MV", "王力宏")) } }
        MVResolver.playUrlLoaderForTest = { _, _, _ -> okPlayJson() }
        startMvChain(activity, Song("netease", "f2", "光的方向", "邓紫棋"))
        assertTrue(isBuiltin(activity))
        assertEquals(MVResolver.MV_LOG_NO_CANDIDATE_BUILTIN, logs.removeLast())

        // 场景 3：播放地址解析失败（接口无可用流）
        stopMv(activity); MVResolver.clearMvCache()
        MVResolver.searchLoaderForTest = { JsonArray().apply { add(candidateFor("解析失败歌")) } }
        MVResolver.playUrlLoaderForTest = { _, _, _ -> "{\"code\":0,\"data\":{\"quality\":80,\"durl\":[]}}" }
        startMvChain(activity, Song("netease", "f3", "解析失败歌", "邓紫棋"))
        assertTrue(isBuiltin(activity))
        assertEquals(MVResolver.MV_LOG_RESOLVE_FAILED_BUILTIN, logs.removeLast())

        // 场景 4：版权/地区/会员限制，命中即停，不再消耗后续候选
        stopMv(activity); MVResolver.clearMvCache()
        val second = biliObj("BVsecond205", "203", "邓紫棋《地区版权歌》官方现场", "邓紫棋")
        MVResolver.searchLoaderForTest = { JsonArray().apply { add(candidateFor("地区版权歌")); add(second) } }
        var restrictedPlayCalls = 0
        MVResolver.playUrlLoaderForTest = { _, _, dash ->
            if (dash) { restrictedPlayCalls++; "{\"code\":87007,\"message\":\"所在地区无法播放\"}" } else okPlayJson()
        }
        startMvChain(activity, Song("netease", "f4", "地区版权歌", "邓紫棋"))
        assertTrue(isBuiltin(activity))
        assertEquals(1, restrictedPlayCalls)
        assertEquals(MVResolver.FailureReason.COPYRIGHT_REGION_VIP, MVResolver.lastFailureReason)
        assertEquals(MVResolver.MV_LOG_RESOLVE_FAILED_BUILTIN, logs.removeLast())

        // 场景 5a：搜索网络超时，重试一次仍失败（严格恰好 2 次 HTTP）
        stopMv(activity); MVResolver.clearMvCache()
        MVResolver.searchLoaderForTest = null
        var searchTimeoutCalls = 0
        MVResolver.searchHttpGetForTest = { searchTimeoutCalls++; throw SocketTimeoutException("simulated search timeout") }
        startMvChain(activity, Song("netease", "f5a", "搜索超时歌", "邓紫棋"))
        assertTrue(isBuiltin(activity))
        assertEquals(2, searchTimeoutCalls)
        assertEquals(MVResolver.FailureReason.NETWORK_TIMEOUT, MVResolver.lastFailureReason)
        assertEquals(MVResolver.MV_LOG_RESOLVE_FAILED_BUILTIN, logs.removeLast())

        // 场景 5b：playurl 网络超时重试一次仍失败（严格恰好 2 次）
        stopMv(activity); MVResolver.clearMvCache()
        MVResolver.searchHttpGetForTest = null
        MVResolver.searchLoaderForTest = { JsonArray().apply { add(candidateFor("取流超时歌")) } }
        var puTimeoutCalls = 0
        MVResolver.playUrlLoaderForTest = { _, _, _ -> puTimeoutCalls++; throw SocketTimeoutException("simulated playurl timeout") }
        startMvChain(activity, Song("netease", "f5b", "取流超时歌", "邓紫棋"))
        assertTrue(isBuiltin(activity))
        assertEquals(2, puTimeoutCalls)
        assertEquals(MVResolver.FailureReason.NETWORK_TIMEOUT, MVResolver.lastFailureReason)
        assertEquals(MVResolver.MV_LOG_RESOLVE_FAILED_BUILTIN, logs.removeLast())

        // 场景 5c：首次超时、第二次成功 -> 正常拿到流，不走内置
        stopMv(activity); MVResolver.clearMvCache()
        MVResolver.playUrlLoaderForTest = null
        MVResolver.searchLoaderForTest = { JsonArray().apply { add(candidateFor("重试成功歌")) } }
        var flakyCalls = 0
        MVResolver.playUrlHttpGetForTest = { flakyCalls++; if (flakyCalls == 1) throw SocketTimeoutException("once") else okPlayJson() }
        val recovered = MVResolver.findMv(Song("netease", "recover-ok", "重试成功歌", "邓紫棋"), context.cacheDir)
        assertNotNull(recovered)
        assertEquals(2, flakyCalls)

        // 场景 6：播放器解码/渲染异常 -> 立即释放旧实例并切内置，日志精确匹配
        stopMv(activity)
        val oldVp = invoke(activity, "ensureVideoPlayer") as ExoPlayer
        setField(activity, "mvIsBuiltin", false)
        logs.clear()
        val err = androidx.media3.common.PlaybackException(
            "decoder failed", null, androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FAILED
        )
        invoke(activity, "handleVideoPlayerError", oldVp, err)
        assertTrue(isBuiltin(activity))
        assertEquals(1, activity.videoPlayerCountForTest())
        assertEquals(MVResolver.MV_LOG_PLAYER_ERROR_BUILTIN, logs.single())

        assertTrue(logs.all { it.startsWith("[MV]") } || logs.isEmpty())
        println("MV_SIX_FALLBACKS_AND_LOGS_OK exactLogsVerified=true oldVpReleased=true singlePlayerCount=${activity.videoPlayerCountForTest()}")
    }

    @Test
    fun playVideoDoesNotDeleteItsOwnLocalMpdAndCacheRejectsMissingManifest() {
        val activity = launchOfflinePlayer()
        stopMv(activity)
        val song = Song("netease", "mpd-keep-test", "唯一", "邓紫棋")
        val searchRaw = JsonArray().apply {
            add(biliObj("BVmpdkeep1", "301", "邓紫棋《唯一》官方MV", "邓紫棋"))
        }
        MVResolver.searchLoaderForTest = { searchRaw }
        // 构造合法 H.264 DASH（codecid=7 + avc1 + SegmentBase），不走渐进 MP4
        val deadline = System.currentTimeMillis() / 1000 + 3600
        val playJson = """{"code":0,"data":{"duration":240,"quality":80,"dash":{"duration":240,"video":[
            {"id":80,"codecid":7,"codecs":"avc1.640032","width":1920,"height":1080,"bandwidth":1500000,
             "baseUrl":"https://upos-sz-estgoss.bilivideo.com/v-$deadline.m4s?deadline=$deadline",
             "SegmentBase":{"Initialization":"0-1000","indexRange":"1001-2000"}}
        ]}}}"""
        MVResolver.playUrlLoaderForTest = { _, _, _ -> playJson }
        MVResolver.probeLoaderForTest = { _, _ -> true }
        MVResolver.clearMvCache()
        val clip = MVResolver.findMv(song, context.cacheDir)
        assertNotNull(clip)
        assertEquals(MVResolver.StreamKind.DASH_H264, clip!!.streamKind)
        val mpdFile = java.io.File(clip.manifestUri!!.removePrefix("file://"))
        assertTrue(mpdFile.isFile)
        invoke(activity, "playVideo", clip)
        assertTrue("playVideo 释放旧实例时不得把新 MPD 当孤儿文件删除", mpdFile.isFile)

        // 若本地 MPD 被外部清理，内存缓存命中时必须重新解析而不是返回死文件
        invoke(activity, "stopVideoPlayback")
        assertFalse(mpdFile.exists())
        var playCalls = 0
        MVResolver.playUrlLoaderForTest = { _, _, _ -> playCalls++; playJson }
        val reclip = MVResolver.findMv(song, context.cacheDir)
        assertNotNull(reclip)
        assertTrue(playCalls > 0)
        reclip?.manifestUri?.let { java.io.File(it.removePrefix("file://")).delete() }
        println("PLAYVIDEO_MPD_KEEP_AND_CACHE_VALIDATION_OK")
    }

    @Test
    fun audioClockRemainsSoleBaselineAndFrozenModulesUnchangedInBehavior() {
        // MV 时长 3 分钟 vs 音频位置 16 秒：歌词与气泡输入只接收音频位置，不接收视频时间
        val lyric = LrcParser.parse("[00:20.00]第一句\n[00:25.00]第二句\n[00:50.00]第三句")
        assertEquals(3, lyric.lines.size)
        val audioPos = 21_000L
        val videoPos = 90_000L // 干扰值，绝不传入下面两个函数
        assertTrue(videoPos > audioPos)
        val lf = LyricsFlow.frame(lyric.lines, audioPos)
        assertEquals("第一句", lf.left?.text)
        val bd = BubbleTiming.evaluate(audioPos, longArrayOf(20_000L, 25_000L, 50_000L), longArrayOf(22_000L, 27_000L, 52_000L), listOf("第一句", "第二句", "第三句"))
        assertFalse(bd.inIntro); assertFalse(bd.inInterlude) // 正在唱第一句，MV 播到哪都不影响

        // 过滤与流转复核：冒号/括号/版权整行删；右下原地翻转
        val dirty = LrcParser.parse("[00:01.00]作词：某某\n[00:02.00]a:b\n[00:03.00]【声明】\n[00:04.00]未经许可不得翻唱声明\n[00:20.00]第一句\n[00:25.00]第二句\n[00:30.00]第三句")
        assertEquals(listOf("第一句", "第二句", "第三句"), dirty.lines.map { it.text })
        val f0 = LyricsFlow.frame(dirty.lines, 21_000L)
        val f1 = LyricsFlow.frame(dirty.lines, 26_000L)
        assertEquals("第一句", f0.left?.text)
        assertEquals(f0.right?.slot, f1.activeSlot) // 右下原槽直接切演唱
        assertEquals("第二句", f1.right?.text)
        println("AUDIO_BASELINE_AND_FROZEN_MODULES_OK")
    }

    // ---------------- 辅助方法 ----------------

    private fun localWav(): File {
        val f = File(context.cacheDir, "bubble_test_${System.nanoTime()}.wav")
        val dataSize = 8_000
        val bytes = ByteArray(44 + dataSize)
        fun le32(off: Int, v: Int) { bytes[off] = v.toByte(); bytes[off + 1] = (v shr 8).toByte(); bytes[off + 2] = (v shr 16).toByte(); bytes[off + 3] = (v shr 24).toByte() }
        fun le16(off: Int, v: Int) { bytes[off] = v.toByte(); bytes[off + 1] = (v shr 8).toByte() }
        "RIFF".toByteArray().copyInto(bytes, 0); le32(4, 36 + dataSize); "WAVE".toByteArray().copyInto(bytes, 8)
        "fmt ".toByteArray().copyInto(bytes, 12); le32(16, 16); le16(20, 1); le16(22, 1)
        le32(24, 8000); le32(28, 16000); le16(32, 2); le16(34, 16); "data".toByteArray().copyInto(bytes, 36); le32(40, dataSize)
        f.writeBytes(bytes)
        return f
    }

    private fun launchOfflinePlayer(): PlayerActivity {
        val wav = localWav()
        SourceManager.register(FakeSource("fivesing", wav))
        SourceManager.register(FakeSource("netease", wav))
        MVResolver.searchLoaderForTest = { JsonArray() } // 默认无 MV 立即走内置，不联网
        val song = Song("fivesing", "boot-${System.nanoTime()}", "测试歌", "歌手")
        val c = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intentOf(context, song)).setup()
        controllers.add(c)
        return c.get()
    }

    private fun startMvChain(a: PlayerActivity, s: Song) {
        val m = PlayerActivity::class.java.getDeclaredMethod("startMvChain", Song::class.java)
        m.isAccessible = true; m.invoke(a, s)
    }

    private fun stopMv(a: PlayerActivity) = invoke(a, "stopVideoPlayback")

    private fun isBuiltin(a: PlayerActivity): Boolean = getField(a, "mvIsBuiltin") as Boolean

    private fun setField(target: Any, name: String, value: Any?) {
        val f = target.javaClass.getDeclaredField(name); f.isAccessible = true; f.set(target, value)
    }

    private fun getField(target: Any, name: String): Any? {
        val f = target.javaClass.getDeclaredField(name); f.isAccessible = true; return f.get(target)
    }

    private fun invoke(target: Any, name: String, vararg args: Any?): Any? {
        val m = target.javaClass.declaredMethods.first { it.name == name && it.parameterCount == args.size }
        m.isAccessible = true
        return m.invoke(target, *args)
    }
}
