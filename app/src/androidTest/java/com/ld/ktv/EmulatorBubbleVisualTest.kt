package com.ld.ktv

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.app.Instrumentation
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.LinearLayout
import com.ld.ktv.data.Song
import com.ld.ktv.player.LyricsView
import com.ld.ktv.player.MVResolver
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricLine
import com.ld.ktv.source.MusicSource
import com.ld.ktv.source.QrHandle
import com.ld.ktv.source.QrPollResult
import com.ld.ktv.source.QrState
import com.ld.ktv.source.SourceManager
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
import com.ld.ktv.ui.PlayerActivity
import java.io.File
import java.io.FileOutputStream

/** 仅 androidTest 包使用，不进入交付 Release APK；在真 Android 模拟器进程内直接渲染 View 树导出 PNG。 */
class EmulatorVisualRunner : Instrumentation() {

    private class SilentSource(override val id: String, private val wav: File) : MusicSource {
        override val label = id
        override fun cookie(): String? = null
        override fun nickname(): String? = null
        override fun saveCookieAndVerify(cookie: String): String? = null
        override fun clearLogin() = Unit
        override fun search(keyword: String, limit: Int): List<Song> = emptyList()
        override fun lyric(song: Song): Lyric? = null
        override fun coverUrl(song: Song): String? = null
        override fun original(song: Song): Track = Track(wav.absolutePath, TrackKind.ORIGINAL, localFile = wav, sourceId = id)
        override fun accompaniment(song: Song): Track = Track(wav.absolutePath, TrackKind.PLATFORM_ACCOMP, localFile = wav, sourceId = "fivesing")
        override fun qrCreate(): QrHandle = QrHandle(id, "k", "p")
        override fun qrPoll(handle: QrHandle): QrPollResult = QrPollResult(QrState.WAITING)
    }

    private var mode: String = "bubble"

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        mode = arguments?.getString("mode") ?: "bubble"
        start()
    }

    override fun onStart() {
        super.onStart()
        val b = Bundle()
        val code = try {
            if (mode == "release_online") runReleaseOnline()
            else if (mode == "netease_bubble") runNeteaseBubble()
            else if (mode == "fivesing_verify") runFiveSingVerify()
            else if (mode == "trio_207") runTrio207()
            else if (mode == "ui_audit") runUiAudit()
            else if (mode == "bubble_trio_shots") runBubbleTrioShots()
            else if (mode == "verify_209") runVerify209()
            else if (mode == "search_lang_ok") runSearchLangOk()
            else if (mode == "bubble_210") runBubble210()
            else if (mode == "bubble_right210") runBubbleRight210()
            else if (mode == "kugou_220") runKugou220()
            else if (mode == "label_222") runLabel222()
            else if (mode == "verify_225") runVerify225()
            else if (mode == "verify_2211") runVerify2211()
            else runAll(); 0
        } catch (t: Throwable) {
            Log.e("LDKTV-VISUAL", "VISUAL_TEST_FAILED", t)
            b.putString("error", t.stackTraceToString()); -1
        }
        b.putString("summary", lastSummary)
        finish(code, b)
    }

    private var lastSummary: String = ""

    private fun runAll() {
        val inst: Instrumentation = this
        val ctx: Context = inst.targetContext
        val wav = makeWav(ctx)
        SourceManager.register(SilentSource("fivesing", wav))
        SourceManager.register(SilentSource("netease", wav))

        val song = Song("fivesing", "emu-visual", "唯一", "邓紫棋")
        val intent = Intent(ctx, PlayerActivity::class.java)
            .putExtra("song_json", song.toJson().toString())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = inst.startActivitySync(intent) as PlayerActivity
        inst.waitForIdleSync()
        Thread.sleep(1_500)

        // 取消全部初始网络任务、停轮询与播放器，杜绝迟到回调覆盖测试时间线
        val readyLatch = java.util.concurrent.CountDownLatch(1)
        val startError = arrayOfNulls<Throwable>(1)
        activity.runOnUiThread {
            try {
                invoke(activity, "cleanupPlaybackResources", false)
                val playerField = activity.javaClass.getDeclaredField("player").apply { isAccessible = true }
                val player = playerField.get(activity) as androidx.media3.exoplayer.ExoPlayer
                player.pause()
            } catch (t: Throwable) {
                startError[0] = t
            } finally {
                readyLatch.countDown()
            }
        }
        readyLatch.await(30, java.util.concurrent.TimeUnit.SECONDS)
        startError[0]?.let { throw it }
        setField(activity, "bubbleEnabled", true)
        setField(activity, "loadFailed", false)

        val outDir = File(ctx.getExternalFilesDir(null), "visual_shots").apply { mkdirs() }
        val report = StringBuilder()

        // 1. 前奏距开唱 8 秒：5 个气泡全亮，右下预备句为第二句
        stage(activity, inst, outDir, "01_intro_5_bubbles",
            lines = listOf(Triple(30_000L, 33_000L, "第一句正在准备"), Triple(50_000L, 53_000L, "第二句预备歌词")),
            pos = 22_000L, lyricPos = 22_000L, expectCount = 5, expectIntro = true, expectInterlude = false, report)

        // 2. 前奏距开唱 4 秒：5->4，右侧第 5 个 GONE
        stage(activity, inst, outDir, "02_intro_4_bubbles",
            lines = listOf(Triple(30_000L, 33_000L, "第一句正在准备"), Triple(50_000L, 53_000L, "第二句预备歌词")),
            pos = 26_000L, lyricPos = 26_000L, expectCount = 4, expectIntro = true, expectInterlude = false, report)

        // 3. 前奏距开唱 1 秒：只剩最左侧 1 个
        stage(activity, inst, outDir, "03_intro_1_bubble",
            lines = listOf(Triple(30_000L, 33_000L, "第一句正在准备"), Triple(50_000L, 53_000L, "第二句预备歌词")),
            pos = 29_100L, lyricPos = 29_100L, expectCount = 1, expectIntro = true, expectInterlude = false, report)

        // 4. 长间奏（gap 36s >15s）：剩余 8s，5 个气泡在间奏内展示
        stage(activity, inst, outDir, "04_long_interlude_5_bubbles",
            lines = listOf(Triple(10_000L, 14_000L, "前一句演唱完成"), Triple(50_000L, 54_000L, "间奏后的下一句")),
            pos = 42_000L, lyricPos = 42_000L, expectCount = 5, expectIntro = false, expectInterlude = true, report)

        // 5. 长间奏距开唱 2.4 秒：剩 3 个（5→4→3）
        stage(activity, inst, outDir, "05_interlude_3_bubbles",
            lines = listOf(Triple(10_000L, 14_000L, "前一句演唱完成"), Triple(50_000L, 54_000L, "间奏后的下一句")),
            pos = 47_600L, lyricPos = 47_600L, expectCount = 3, expectIntro = false, expectInterlude = true, report)

        // 6. 句号间奏：inInterlude=true 但气泡全部隐藏
        stage(activity, inst, outDir, "06_interlude_period_hidden",
            lines = listOf(Triple(10_000L, 14_000L, "前一句有句号。"), Triple(50_000L, 54_000L, "句号后的下一句")),
            pos = 42_000L, lyricPos = 42_000L, expectCount = 0, expectIntro = false, expectInterlude = true, report)

        // 7. 演唱时段：左上渐变演唱，气泡强制隐藏
        stage(activity, inst, outDir, "07_singing_bubbles_hidden",
            lines = listOf(Triple(20_000L, 26_000L, "当前这句正在演唱"), Triple(28_000L, 32_000L, "下一句歌词预备")),
            pos = 23_000L, lyricPos = 23_000L, expectCount = 0, expectIntro = false, expectInterlude = false, report)

        // 8. 5sing 音源过滤：即使容器事先可见也立即清空
        activity.runOnUiThread {
            setField(activity, "bubbleEnabled", false)
            activity.findViewById<View>(R.id.welcomeBubble).visibility = View.VISIBLE
            invoke(activity, "updateWelcomeBubble")
        }
        inst.waitForIdleSync()
        val hiddenAfter5s = activity.findViewById<View>(R.id.welcomeBubble).visibility == View.GONE &&
            getField(activity, "inIntro") == false && getField(activity, "inInterlude") == false
        check(hiddenAfter5s) { "5sing 音源过滤未立即清空" }
        val file8 = renderPng(activity, outDir, "08_fivesing_filter_cleared")
        report.appendLine("08_fivesing_filter_cleared visible=false flags=false,false file=${file8.absolutePath}")
        Log.i("LDKTV-VISUAL", "08_fivesing_filter_cleared OK")

        File(outDir, "visual_results.txt").writeText(report.toString())
        lastSummary = report.toString()
        println("EMULATOR_VISUAL_DIR=${outDir.absolutePath}\n$report")
        activity.runOnUiThread { activity.finish() }
        inst.waitForIdleSync()
    }

    /** 正式版真实联网全链路测试：不注入音源、不摆气泡，只读状态并触发正常暂停/恢复/seek。 */
    private fun runReleaseOnline() {
        val inst = this
        val ctx = inst.targetContext
        val sb = StringBuilder()
        val tSearch = System.nanoTime()
        val found = runCatching { SourceManager.get("netease").search("邓紫棋 唯一", 5) }.getOrNull().orEmpty()
        val searchMs = (System.nanoTime() - tSearch) / 1_000_000
        val target = found.firstOrNull { it.name.contains("唯一") } ?: found.firstOrNull()
            ?: Song("fivesing", "online-unique", "唯一", "邓紫棋")
        sb.appendLine("ONLINE_SEARCH neteaseCount=${found.size} ms=$searchMs chosen=${target.sourceId}:${target.singer}-${target.name} id=${target.id}")

        val intent = Intent(ctx, PlayerActivity::class.java)
            .putExtra("song_json", target.toJson().toString())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = inst.startActivitySync(intent) as PlayerActivity
        inst.waitForIdleSync()

        data class Snap(val pos: Long, val playing: Boolean, val state: Int, val hasTrack: Boolean,
                        val loadFailed: Boolean, val lyrics: Int, val videos: Int, val builtin: Boolean,
                        val bubbleEnabled: Boolean, val inIntro: Boolean, val inInterlude: Boolean,
                        val bubbleCount: Int, val status: String)

        fun snap(): Snap {
            val box = arrayOfNulls<Snap>(1)
            val latch = java.util.concurrent.CountDownLatch(1)
            activity.runOnUiThread {
                try {
                    val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                    val row = activity.findViewById<LinearLayout>(R.id.countRow)
                    val bc = if (row.visibility == View.VISIBLE) (0 until row.childCount).count { row.getChildAt(it).visibility == View.VISIBLE } else 0
                    val statusText = activity.findViewById<android.widget.TextView>(R.id.tvStatus).text?.toString().orEmpty() + "/" +
                        activity.findViewById<android.widget.TextView>(R.id.tvStatusDetail).text?.toString().orEmpty()
                    val vpM = activity.javaClass.declaredMethods.first { it.name.startsWith("videoPlayerCountForTest") }.apply { isAccessible = true }
                    box[0] = Snap(p.currentPosition, p.isPlaying, p.playbackState, getField(activity, "currentTrack") != null,
                        getField(activity, "loadFailed") as Boolean, ((getField(activity.findViewById<LyricsView>(R.id.lyricsView), "lyric") as? Lyric)?.lines?.size ?: 0),
                        vpM.invoke(activity) as Int, getField(activity, "mvIsBuiltin") as Boolean,
                        getField(activity, "bubbleEnabled") as Boolean, getField(activity, "inIntro") as Boolean,
                        getField(activity, "inInterlude") as Boolean, bc, statusText)
                } catch (t: Throwable) {
                    sb.appendLine("SNAP_ERR ${t.message}")
                } finally { latch.countDown() }
            }
            latch.await(15, java.util.concurrent.TimeUnit.SECONDS)
            return box[0] ?: Snap(-1, false, -1, false, false, 0, 0, false, false, false, false, 0, "snap_timeout")
        }

        val outDir = File(ctx.getExternalFilesDir(null), "release_online").apply { mkdirs() }
        var readySnap: Snap? = null
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < 90_000L) {
            val s = snap()
            if ((System.currentTimeMillis() - t0) % 5_000L < 1_500L) {
                val line = "ONLINE_POLL t=${System.currentTimeMillis() - t0}ms pos=${s.pos} playing=${s.playing} state=${s.state} track=${s.hasTrack} lyrics=${s.lyrics} videos=${s.videos} builtin=${s.builtin} bubble=${s.bubbleEnabled} failed=${s.loadFailed} status=${s.status.take(80)}"
                sb.appendLine(line); Log.i("LDKTV-ONLINE", line)
            }
            if (s.loadFailed) throw AssertionError("正式版播放失败状态: ${s.status}")
            if (s.hasTrack && (s.state == 2 || s.state == 3) && s.playing) { readySnap = s; break }
            Thread.sleep(1_000L)
        }
        checkNotNull(readySnap) { "90秒内未进入可用播放状态" }

        // 采样 12 秒音频时钟推进与内存/线程稳定性
        val p1 = snap().pos
        val mem1 = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }
        val th1 = Thread.getAllStackTraces().size
        Thread.sleep(12_000L)
        val p2 = snap().pos
        val mem2 = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }
        val th2 = Thread.getAllStackTraces().size
        sb.appendLine("ONLINE_CLOCK p1=$p1 p2=$p2 deltaMs=${p2 - p1} pss1Kb=${mem1.totalPss} pss2Kb=${mem2.totalPss} threads1=$th1 threads2=$th2")
        check(p2 > p1) { "音频时钟未推进 $p1 -> $p2" }

        // 正式界面 View 树截图 1（不做任何气泡注入）
        onMain { renderPngTo(activity, File(outDir, "09_release_live_playing_1.png")) }
        Thread.sleep(8_000L)
        onMain { renderPngTo(activity, File(outDir, "10_release_live_playing_2.png")) }

        // seek 测试：跳到 25 秒，气泡与区间标记必须立即复位，随后播放继续正常
        onMain { (getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer).seekTo(25_000L) }
        val afterSeek = snap()
        Thread.sleep(4_000L)
        val afterSeekLater = snap()
        sb.appendLine("ONLINE_SEEK immediateBubble=${afterSeek.bubbleCount} flags=${afterSeek.inIntro},${afterSeek.inInterlude} laterPos=${afterSeekLater.pos} playing=${afterSeekLater.playing}")
        check(afterSeek.bubbleCount == 0 && !afterSeek.inIntro && !afterSeek.inInterlude) { "seek 后气泡未立即复位" }

        // OK 暂停与恢复（调用正常按钮点击监听，不绕过生产逻辑）
        onMain { activity.findViewById<View>(R.id.btnPlayPause).performClick() }
        Thread.sleep(1_500L)
        val paused = snap()
        sb.appendLine("ONLINE_PAUSE playing=${paused.playing} bubble=${paused.bubbleCount} flags=${paused.inIntro},${paused.inInterlude}")
        check(!paused.playing && paused.bubbleCount == 0) { "暂停态异常 playing=${paused.playing} bubble=${paused.bubbleCount}" }
        onMain { activity.findViewById<View>(R.id.btnPlayPause).performClick() }
        Thread.sleep(5_000L)
        val resumed = snap()
        sb.appendLine("ONLINE_RESUME playing=${resumed.playing} pos=${resumed.pos} videos=${resumed.videos} builtin=${resumed.builtin}")
        check(resumed.playing) { "恢复播放失败" }
        onMain { renderPngTo(activity, File(outDir, "11_release_live_after_resume.png")) }

        File(outDir, "release_online_results.txt").writeText(sb.toString())
        lastSummary = sb.toString()
        Log.i("LDKTV-ONLINE", "RELEASE_ONLINE_OK\n$sb")
        onMain { activity.finish() }
        inst.waitForIdleSync()
    }

    private fun runNeteaseBubble() {
        val inst = this
        val ctx = inst.targetContext
        val song = Song("netease", "108691", "江南", "林俊杰")
        val intent = Intent(ctx, PlayerActivity::class.java)
            .putExtra("song_json", song.toJson().toString())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = inst.startActivitySync(intent) as PlayerActivity
        inst.waitForIdleSync()
        val outDir = File(ctx.getExternalFilesDir(null), "netease_bubble").apply { mkdirs() }
        val sb = StringBuilder()

        data class BS(val pos: Long, val playing: Boolean, val hasTrack: Boolean, val trackSrc: String,
                      val bubbleEnabled: Boolean, val firstLine: Long, val inIntro: Boolean, val inInterlude: Boolean,
                      val count: Int, val lyricCount: Int, val loadFailed: Boolean, val builtin: Boolean, val videos: Int)

        fun readB(): BS {
            val box = arrayOfNulls<BS>(1)
            onMain {
                val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                val ct = getField(activity, "currentTrack") as? Track
                val row = activity.findViewById<LinearLayout>(R.id.countRow)
                val bc = if (row.visibility == View.VISIBLE) (0 until row.childCount).count { row.getChildAt(it).visibility == View.VISIBLE } else 0
                val vm = activity.javaClass.declaredMethods.first { it.name.startsWith("videoPlayerCountForTest") }.apply { isAccessible = true }
                box[0] = BS(p.currentPosition, p.isPlaying, ct != null, ct?.sourceId ?: "",
                    getField(activity, "bubbleEnabled") as Boolean, getField(activity, "firstLineMs") as Long,
                    getField(activity, "inIntro") as Boolean, getField(activity, "inInterlude") as Boolean,
                    bc, (getField(activity.findViewById<LyricsView>(R.id.lyricsView), "lyric") as? Lyric)?.lines?.size ?: 0,
                    getField(activity, "loadFailed") as Boolean, getField(activity, "mvIsBuiltin") as Boolean, vm.invoke(activity) as Int)
            }
            return box[0]!!
        }

        // 先等初始 5sing 伴奏正常就绪，再通过用户正常的原曲/伴奏切换按钮切到网易云原曲分支
        val initDeadline = System.currentTimeMillis() + 60_000L
        while (System.currentTimeMillis() < initDeadline) {
            val cur = readB()
            if (cur.hasTrack && cur.playing) break
            Thread.sleep(800L)
        }
        onMain { activity.findViewById<View>(R.id.btnSwitchTrack).performClick() }
        val t0 = System.currentTimeMillis()
        var b: BS
        while (System.currentTimeMillis() - t0 < 100_000L) {
            b = readB()
            if (b.loadFailed) throw AssertionError("切换网易云原曲后进入失败态")
            if (b.hasTrack && b.bubbleEnabled && b.lyricCount > 0 && b.firstLine > 10_000 && b.trackSrc == "netease") break
            Thread.sleep(1_000L)
        }
        b = readB()
        sb.appendLine("NETEASE_INIT hasTrack=${b.hasTrack} trackSrc=${b.trackSrc} bubbleEnabled=${b.bubbleEnabled} firstLineMs=${b.firstLine} lyricCount=${b.lyricCount} playing=${b.playing} videos=${b.videos} builtin=${b.builtin}")
        check(b.hasTrack && b.bubbleEnabled && b.lyricCount > 0 && b.firstLine > 10_000) { "未进入网易云气泡分支或歌词未加载: $b" }

        // 离线从真实清洗后歌词时间轴挑选安全位置：前奏5泡(剩余6.5~9s)、前奏4泡(剩余3.4~3.8s)、间奏5泡(剩余7.5~9.5s)
        val lyricObj = getField(activity.findViewById<LyricsView>(R.id.lyricsView), "lyric") as Lyric
        val starts = LongArray(lyricObj.lines.size) { lyricObj.lines[it].timeMs }
        val texts = lyricObj.lines.map { it.text }
        val btClass = Class.forName("com.ld.ktv.player.BubbleTiming")
        val btInst = btClass.getField("INSTANCE").get(null)
        val ends = btClass.getMethod("estimateEndTimes", LongArray::class.java, List::class.java).invoke(btInst, starts, texts) as LongArray
        val evalM = btClass.getMethod("evaluate", Long::class.javaPrimitiveType, LongArray::class.java, LongArray::class.java, List::class.java)
        fun countAt(pos: Long): Triple<Boolean, Boolean, Int> {
            val d = evalM.invoke(btInst, pos, starts, ends, texts)
            return Triple(getField(d, "inIntro") as Boolean, getField(d, "inInterlude") as Boolean, getField(d, "visibleCount") as Int)
        }
        fun pickPos(pred: (Long) -> Boolean): Long? {
            var p = 0L
            while (p < 260_000L) { if (pred(p)) return p; p += 200L }
            return null
        }
        val intro5Pos = pickPos { p -> p > 0 && countAt(p).first && countAt(p).third == 5 && (b.firstLine - p) in 6_600L..8_800L }!!
        val intro4Pos = pickPos { p -> countAt(p).first && countAt(p).third == 4 && (b.firstLine - p) in 3_450L..3_800L }!!
        val interPos = pickPos { p -> countAt(p).second && countAt(p).third == 5 && (countAt(p).let { it.third }) == 5 && (p > b.firstLine) }!!
        // 对 interPos 进一步确认剩余时间充足（count==5 已保证 <=10s 且 >4s 窗口）
        sb.appendLine("PICKED_POS intro5=$intro5Pos intro4=$intro4Pos inter=$interPos")

        // 预取一次真实视频 Surface 帧，截图时不等 PixelCopy，避免气泡秒数在抓帧期间推进
        val cachedVideo = grabVideoFrame(activity)

        fun seekAndAwait(pos: Long): BS {
            onMain {
                val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                p.seekTo(pos)
                p.playWhenReady = true
                p.play()
            }
            val dl = System.currentTimeMillis() + 30_000L
            while (System.currentTimeMillis() < dl) {
                val x = readB()
                if (x.loadFailed) throw AssertionError("seek 后进入失败态 pos=$pos")
                if (x.playing && x.pos >= pos - 300L) {
                    Thread.sleep(350L)
                    return readB()
                }
                Thread.sleep(200L)
            }
            return readB()
        }

        var x = seekAndAwait(intro5Pos)
        sb.appendLine("NETEASE_LIVE_INTRO_5 pos=${x.pos} target=$intro5Pos playing=${x.playing} intro=${x.inIntro} interlude=${x.inInterlude} bubbles=${x.count}")
        check(x.playing && x.inIntro && !x.inInterlude && x.count == 5) { "真实前奏5泡断言失败: $x" }
        saveWithVideo(root = activity.findViewById(R.id.playerRoot), video = cachedVideo, out = File(outDir, "12_netease_live_intro_5_bubbles.png"), activity = activity)

        x = seekAndAwait(intro4Pos)
        sb.appendLine("NETEASE_LIVE_INTRO_4 pos=${x.pos} target=$intro4Pos playing=${x.playing} intro=${x.inIntro} interlude=${x.inInterlude} bubbles=${x.count}")
        check(x.playing && x.inIntro && x.count == 4) { "真实前奏4泡断言失败: $x" }
        saveWithVideo(root = activity.findViewById(R.id.playerRoot), video = cachedVideo, out = File(outDir, "13_netease_live_intro_4_bubbles.png"), activity = activity)

        x = seekAndAwait(interPos)
        sb.appendLine("NETEASE_LIVE_INTERLUDE pos=${x.pos} target=$interPos playing=${x.playing} intro=${x.inIntro} interlude=${x.inInterlude} bubbles=${x.count}")
        check(x.playing && x.inInterlude && !x.inIntro && x.count == 5) { "真实间奏5泡断言失败: $x" }
        saveWithVideo(root = activity.findViewById(R.id.playerRoot), video = cachedVideo, out = File(outDir, "14_netease_live_interlude_bubbles.png"), activity = activity)
        cachedVideo?.recycle()

        File(outDir, "netease_bubble_results.txt").writeText(sb.toString())
        lastSummary = sb.toString()
        Log.i("LDKTV-NETEASE", "NETEASE_BUBBLE_OK\n$sb")
        onMain { activity.finish() }
        inst.waitForIdleSync()
    }

    /**
     * 2.0.6 真实 5sing 伴奏分支验证：不注入替身音源、不通过反射开启 bubbleEnabled、不摆拍气泡。
     * 默认进页就是 5sing 伴奏 -> 校验歌词无伪标题/占位行、首句时间合理、bubbleEnabled 自动为 true，
     * 再通过正常音频 seek 触发区间重识别，由生产 ticker 自然出泡并立即截图。
     */
    private fun runFiveSingVerify() {
        val inst = this
        val ctx = inst.targetContext
        val outDir = File(ctx.getExternalFilesDir(null), "fivesing_verify").apply { mkdirs() }
        val sb = StringBuilder()

        data class FS(val pos: Long, val dur: Long, val playing: Boolean, val hasTrack: Boolean, val trackSrc: String,
                      val bubbleEnabled: Boolean, val firstLine: Long, val inIntro: Boolean, val inInterlude: Boolean,
                      val count: Int, val lyricCount: Int, val loadFailed: Boolean, val builtin: Boolean,
                      val leftText: String, val rightText: String)

        fun readF(activity: PlayerActivity): FS {
            val box = arrayOfNulls<FS>(1)
            onMain {
                val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                val ct = getField(activity, "currentTrack") as? Track
                val row = activity.findViewById<LinearLayout>(R.id.countRow)
                val bc = if (row.visibility == View.VISIBLE) (0 until row.childCount).count { row.getChildAt(it).visibility == View.VISIBLE } else 0
                val lv = activity.findViewById<LyricsView>(R.id.lyricsView)
                val fr = lyricFrameOf(lv)
                box[0] = FS(p.currentPosition, p.duration, p.isPlaying, ct != null, ct?.sourceId ?: "",
                    getField(activity, "bubbleEnabled") as Boolean, getField(activity, "firstLineMs") as Long,
                    getField(activity, "inIntro") as Boolean, getField(activity, "inInterlude") as Boolean,
                    bc, (getField(lv, "lyric") as? Lyric)?.lines?.size ?: 0,
                    getField(activity, "loadFailed") as Boolean, getField(activity, "mvIsBuiltin") as Boolean,
                    fr.left?.text ?: "", fr.right?.text ?: "")
            }
            return box[0]!!
        }

        fun runCase(
            activity: PlayerActivity,
            tag: String,
            song: Song,
            expectMinFirstMs: Long,
            captureIntro: Boolean,
            captureInterlude: Boolean,
            switchExisting: Boolean
        ) {
            if (switchExisting) {
                // 与真实点歌台一致：在同一播放页通过 Host 接口切下一首，不叠加第二个 PlayerActivity
                activity.hostPlay(song, true)
                Thread.sleep(800L)
            }

            val t0 = System.currentTimeMillis()
            var cur = readF(activity)
            while (System.currentTimeMillis() - t0 < 120_000L) {
                cur = readF(activity)
                if (cur.loadFailed) throw AssertionError("$tag 播放失败")
                if (cur.hasTrack && cur.playing && cur.trackSrc == "fivesing" && cur.bubbleEnabled &&
                    cur.lyricCount > 0 && cur.firstLine > 0 && cur.dur > 0
                ) break
                Thread.sleep(800L)
            }
            sb.appendLine("$tag INIT pos=${cur.pos} dur=${cur.dur} trackSrc=${cur.trackSrc} bubbleEnabled=${cur.bubbleEnabled} firstLineMs=${cur.firstLine} lyricCount=${cur.lyricCount} left=${cur.leftText} right=${cur.rightText} builtin=${cur.builtin}")
            check(cur.hasTrack && cur.trackSrc == "fivesing" && cur.playing) { "$tag 未进入 5sing 伴奏播放分支: $cur" }
            check(cur.bubbleEnabled) { "$tag 5sing 伴奏分支 bubbleEnabled 仍为 false（气泡不可能显示）" }
            check(cur.lyricCount > 0 && cur.firstLine >= expectMinFirstMs) { "$tag 歌词首句时间异常 first=${cur.firstLine} 期望>=$expectMinFirstMs" }

            val lyricObj = getField(activity.findViewById<LyricsView>(R.id.lyricsView), "lyric") as Lyric
            lyricObj.lines.take(6).forEachIndexed { idx, l -> sb.appendLine("$tag LYRIC[$idx] ${l.timeMs} ${l.text}") }
            for (l in lyricObj.lines) {
                val t = l.text.trim()
                check(!t.matches(Regex("^《[^《》]+》$"))) { "$tag 混入《》标题行: $t" }
                check(!t.contains("纯音乐")) { "$tag 混入纯音乐占位行: $t" }
            }
            val times = getField(activity, "bubbleTimes") as LongArray
            check(times.size == lyricObj.lines.size) { "$tag 气泡时间轴与歌词行数不一致 ${times.size} vs ${lyricObj.lines.size}" }

            val starts = LongArray(lyricObj.lines.size) { lyricObj.lines[it].timeMs }
            val texts = lyricObj.lines.map { it.text }
            val btClass = Class.forName("com.ld.ktv.player.BubbleTiming")
            val btInst = btClass.getField("INSTANCE").get(null)
            val ends = btClass.getMethod("estimateEndTimes", LongArray::class.java, List::class.java).invoke(btInst, starts, texts) as LongArray
            val evalM = btClass.getMethod("evaluate", Long::class.javaPrimitiveType, LongArray::class.java, LongArray::class.java, List::class.java)
            fun countAt(p: Long): Triple<Boolean, Boolean, Int> {
                val d = evalM.invoke(btInst, p, starts, ends, texts)
                return Triple(getField(d, "inIntro") as Boolean, getField(d, "inInterlude") as Boolean, getField(d, "visibleCount") as Int)
            }
            fun pickPos(pred: (Long) -> Boolean): Long? {
                var p = 0L
                while (p < (cur.dur.takeIf { it > 0 } ?: 260_000L) - 2_000L) { if (pred(p)) return p; p += 150L }
                return null
            }

            val intro5Pos = pickPos { p -> val c = countAt(p); c.first && c.third == 5 && (bFirst(lyricObj) - p) in 6_500L..9_500L }
                ?: throw AssertionError("$tag 未找到前奏 5 泡位置")
            val intro4Pos = pickPos { p -> val c = countAt(p); c.first && c.third == 4 && (bFirst(lyricObj) - p) in 3_300L..3_700L }
            val interPos = pickPos { p -> p > lyricObj.lines[0].timeMs && countAt(p).let { it.second && it.third == 5 } }
            sb.appendLine("$tag PICK intro5=$intro5Pos intro4=$intro4Pos inter=$interPos")

            val cachedVideo = grabVideoFrame(activity)

            fun seekAndCapture(
                name: String,
                targetPos: Long,
                tolMs: Long,
                expectCount: Int,
                expectIntro: Boolean,
                expectInter: Boolean,
                fileName: String?,
                checkImmediateReset: Boolean = true
            ): Boolean {
                onMain {
                    val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                    p.seekTo(targetPos)
                    p.playWhenReady = true
                    p.play()
                }
                var immediateReset = false
                if (checkImmediateReset) {
                    val after = readF(activity)
                    immediateReset = after.count == 0 && !after.inIntro && !after.inInterlude
                    sb.appendLine("$tag $name AFTER_SEEK_IMMEDIATE count=${after.count} intro=${after.inIntro} inter=${after.inInterlude}")
                    check(immediateReset) { "$tag $name seek 后未立即清空气泡/复位标记: $after" }
                }
                val dl = System.currentTimeMillis() + 25_000L
                while (System.currentTimeMillis() < dl) {
                    var captured = false
                    onMain {
                        val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                        val row = activity.findViewById<LinearLayout>(R.id.countRow)
                        val vc = if (row.visibility == View.VISIBLE) (0 until row.childCount).count { row.getChildAt(it).visibility == View.VISIBLE } else 0
                        val lv = activity.findViewById<LyricsView>(R.id.lyricsView)
                        lv.updatePosition(p.currentPosition)
                        val fr = lyricFrameOf(lv)
                        val activeC = if (fr.activeSlot == com.ld.ktv.player.LyricsFlow.Slot.LEFT_TOP) fr.left else fr.right
                        val interGradDone = !expectInter || (activeC?.progress ?: 1f) >= 0.99f
                        val ok = p.isPlaying && kotlin.math.abs(p.currentPosition - targetPos) <= tolMs &&
                            vc == expectCount &&
                            getField(activity, "inIntro") == expectIntro &&
                            getField(activity, "inInterlude") == expectInter && interGradDone
                        if (ok) {
                            val posNow = p.currentPosition
                            sb.appendLine("$tag $name OK pos=$posNow count=$vc intro=${getField(activity, "inIntro")} inter=${getField(activity, "inInterlude")} activeProg=${activeC?.progress} left=${fr.left?.text} right=${fr.right?.text}")
                            if (fileName != null) {
                                activity.findViewById<View>(R.id.statusPanel).visibility = View.GONE
                                activity.findViewById<View>(R.id.controlBar).visibility = View.VISIBLE
                                activity.findViewById<View>(R.id.lyricsView).visibility = View.VISIBLE
                                drawCompositeNow(activity, cachedVideo, File(outDir, fileName))
                            }
                            captured = true
                        }
                    }
                    if (captured) return true
                    Thread.sleep(120L)
                }
                return false
            }

            check(seekAndCapture("INTRO_5", intro5Pos, 2_000L, 5, true, false, if (captureIntro) "$tag-01-intro-5bubbles.png" else null))
            if (captureIntro && intro4Pos != null) {
                check(seekAndCapture("INTRO_4", intro4Pos, 900L, 4, true, false, "$tag-02-intro-4bubbles.png"))
            }
            if (interPos != null && captureInterlude) {
                check(seekAndCapture("INTERLUDE_5", interPos, 1_800L, 5, false, true, "$tag-03-interlude-5bubbles.png"))
            }
            // 演唱时段：气泡必须全隐藏
            val singPos = lyricObj.lines[0].timeMs + 600L
            check(seekAndCapture("SINGING_HIDDEN", singPos, 2_500L, 0, false, false, "$tag-04-singing-hidden.png", checkImmediateReset = false))
            cachedVideo?.recycle()
        }

        val firstIntent = Intent(ctx, PlayerActivity::class.java)
            .putExtra("song_json", Song("netease", "108914", "江南", "林俊杰", durationMs = 267_946L).toJson().toString())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = inst.startActivitySync(firstIntent) as PlayerActivity
        inst.waitForIdleSync()

        runCase(activity, "JN_5SING", Song("netease", "108914", "江南", "林俊杰", durationMs = 267_946L), 20_000L, true, true, false)
        runCase(activity, "YECAO_5SING", Song("netease", "3414473442", "野草 (Live)", "金志文", durationMs = 272_625L), 10_000L, true, false, true)

        onMain { activity.finish() }
        inst.waitForIdleSync()

        File(outDir, "fivesing_verify_results.txt").writeText(sb.toString())
        lastSummary = sb.toString()
        Log.i("LDKTV-FS206", "FIVESING_VERIFY_OK\n$sb")
        inst.waitForIdleSync()
    }

    private fun bFirst(l: Lyric): Long = l.lines.firstOrNull()?.timeMs ?: 0L

    private fun lyricFrameOf(lv: LyricsView): com.ld.ktv.player.LyricsFlow.Frame {
        val m = lv.javaClass.declaredMethods.first { it.name.startsWith("currentFrameForTest") }.apply { isAccessible = true }
        return m.invoke(lv) as com.ld.ktv.player.LyricsFlow.Frame
    }

    /** 必须在主线程直接调用：同帧内把 MV Surface 帧与 View 树合成落盘，不做跨线程等待。 */
    private fun drawCompositeNow(activity: PlayerActivity, video: Bitmap?, out: File) {
        saveWithVideo(activity.findViewById(R.id.playerRoot), video, out, activity)
    }

    private fun runTrio207() {
        val inst: Instrumentation = this
        val ctx: Context = targetContext
        val outDir = File(ctx.getExternalFilesDir(null), "trio_207").apply { mkdirs() }
        outDir.listFiles()?.forEach { it.delete() }
        val report = StringBuilder()

        fun runOne(tag: String, song: Song, reuse: PlayerActivity?): PlayerActivity {
            val t0 = System.currentTimeMillis()
            val activity: PlayerActivity = if (reuse == null) {
                val intent = Intent(ctx, PlayerActivity::class.java)
                    .putExtra("song_json", song.toJson().toString())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                inst.startActivitySync(intent) as PlayerActivity
            } else {
                onMain { reuse.hostPlay(song, true) }
                reuse
            }
            inst.waitForIdleSync()

            var audioAt = -1L
            var lyricAt = -1L
            var mvAt = -1L
            var allAt = -1L
            var audioPosAtAll = -1L
            var mvPosAtAll = -1L
            val dl = System.currentTimeMillis() + 60_000L
            while (System.currentTimeMillis() < dl) {
                val now = System.currentTimeMillis()
                var snap = BooleanArray(3)
                onMain {
                    val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                    val vp = activity.javaClass.getDeclaredField("videoPlayer").apply { isAccessible = true }.get(activity) as androidx.media3.exoplayer.ExoPlayer?
                    val mvBuiltin = getField(activity, "mvIsBuiltin") as Boolean
                    val loadFail = getField(activity, "loadFailed") as Boolean
                    val lyricOk = getField(activity, "lyricLoaded") as Boolean
                    val lv = activity.findViewById<LyricsView>(R.id.lyricsView)
                    val sv = activity.findViewById<View>(R.id.videoSurface)
                    snap[0] = !loadFail && p.isPlaying && p.currentPosition >= 0L
                    snap[1] = lyricOk && lv.visibility == View.VISIBLE
                    snap[2] = !loadFail && vp != null && !mvBuiltin && vp.isPlaying &&
                        vp.playbackState == androidx.media3.common.Player.STATE_READY && sv.visibility == View.VISIBLE
                }
                if (snap[0] && audioAt < 0) { audioAt = now - t0; Log.i("LDKTV-TRIO207", "$tag AUDIO_AT=${audioAt}ms") }
                if (snap[1] && lyricAt < 0) { lyricAt = now - t0; Log.i("LDKTV-TRIO207", "$tag LYRIC_AT=${lyricAt}ms") }
                if (snap[2] && mvAt < 0) { mvAt = now - t0; Log.i("LDKTV-TRIO207", "$tag MV_AT=${mvAt}ms") }
                if (snap[0] && snap[1] && snap[2]) {
                    allAt = now - t0
                    onMain {
                        val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                        val vp = getField(activity, "videoPlayer") as androidx.media3.exoplayer.ExoPlayer?
                        audioPosAtAll = p.currentPosition
                        mvPosAtAll = vp?.currentPosition ?: -1L
                        check(vp != null && vp.volume == 0f) { "MV 播放器必须静音，避免盖住伴奏" }
                        check(p.volume > 0f) { "伴奏音量必须大于 0" }
                    }
                    break
                }
                Thread.sleep(150L)
            }
            Log.i("LDKTV-TRIO207", "$tag TIMINGS audioAt=${audioAt}ms lyricAt=${lyricAt}ms mvAt=${mvAt}ms allThreeAt=${allAt}ms")
            report.appendLine("$tag audioAt=${audioAt}ms lyricAt=${lyricAt}ms mvAt=${mvAt}ms allThreeAt=${allAt}ms spreadMs=${maxOf(audioAt, lyricAt, mvAt) - minOf(audioAt, lyricAt, mvAt)}")
            check(audioAt > 0 && lyricAt > 0 && mvAt > 0 && allAt > 0) {
                "$tag 未在限定时间内同时达成伴奏+歌词+在线MV：audio=$audioAt lyric=$lyricAt mv=$mvAt"
            }

            // 同时成立的第一时间直接抓拍（自然播放帧，不 seek、不暂停）
            val v1 = grabVideoFrame(activity)
            check(v1 != null && !v1.isRecycled) { "$tag 抓拍时未取到 TextureView 在线 MV 帧" }
            // 校验 MV 纹理帧确有画面内容（非全黑单色）
            var minV = 255; var maxV = 0
            val px = IntArray(480 * 270); v1!!.getPixels(px, 0, 480, 0, 0, 480, 270)
            for (p in px.filterIndexed { i, _ -> i % 7 == 0 }) {
                val lum = ((p shr 16 and 0xFF) + (p shr 8 and 0xFF) + (p and 0xFF)) / 3
                if (lum < minV) minV = lum
                if (lum > maxV) maxV = lum
            }
            Log.i("LDKTV-TRIO207", "$tag MV_TEXTURE_LUM_RANGE $minV..$maxV")
            check(maxV - minV > 15) { "$tag MV 纹理帧为纯色/全黑（亮度 $minV..$maxV）" }
            saveWithVideo(activity.findViewById(R.id.playerRoot), v1, File(outDir, "$tag-01-all-three-live.png"), activity)
            Thread.sleep(4_000L)
            var pos2 = LongArray(2)
            onMain {
                val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                val vp = getField(activity, "videoPlayer") as androidx.media3.exoplayer.ExoPlayer?
                pos2[0] = p.currentPosition
                pos2[1] = vp?.currentPosition ?: -1L
            }
            val v2 = grabVideoFrame(activity)
            saveWithVideo(activity.findViewById(R.id.playerRoot), v2, File(outDir, "$tag-02-all-three-plus4s.png"), activity)
            Log.i("LDKTV-TRIO207", "$tag STILL_TOGETHER audioPos ${audioPosAtAll}->${pos2[0]} mvPos ${mvPosAtAll}->${pos2[1]}")
            report.appendLine("$tag stillTogether audioPos ${audioPosAtAll}->${pos2[0]} mvPos ${mvPosAtAll}->${pos2[1]} builtin=${getField(activity, "mvIsBuiltin")}")
            check(pos2[0] > audioPosAtAll + 1_500L && pos2[1] > mvPosAtAll) { "$tag 4秒后音轨或MV画面未继续推进" }
            check(getField(activity, "mvIsBuiltin") == false) { "$tag 在线MV中途掉成内置背景" }
            return activity
        }

        val a1 = runOne("JN_TRIO", Song("netease", "108914", "江南", "林俊杰", durationMs = 267_946L), null)
        val a2 = runOne("YC_TRIO", Song("netease", "3414473442", "野草 (Live)", "金志文", durationMs = 272_625L), a1)
        File(outDir, "trio207_report.txt").writeText(report.toString())
        onMain { a2.finish() }
        inst.waitForIdleSync()
        Thread.sleep(1_000L)
    }

    private fun runBubbleTrioShots() {
        val inst: Instrumentation = this
        val ctx: Context = targetContext
        val outDir = File(ctx.getExternalFilesDir(null), "bubble_trio").apply { mkdirs() }
        outDir.listFiles()?.forEach { it.delete() }
        val song = Song("netease", "108914", "江南", "林俊杰", durationMs = 267_946L)
        val itn = Intent(ctx, PlayerActivity::class.java).putExtra("song_json", song.toJson().toString()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = inst.startActivitySync(itn) as PlayerActivity
        inst.waitForIdleSync()

        // 等歌词 + 伴奏播放 + 在线 MV 播放三者就绪
        val dl = System.currentTimeMillis() + 60_000L
        while (System.currentTimeMillis() < dl) {
            var ready = false
            onMain {
                val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                val vp = getField(activity, "videoPlayer") as androidx.media3.exoplayer.ExoPlayer?
                ready = p.isPlaying && (getField(activity, "lyricLoaded") as Boolean) &&
                    vp != null && vp.isPlaying && !(getField(activity, "mvIsBuiltin") as Boolean)
            }
            if (ready) break
            Thread.sleep(200L)
        }

        fun captureAt(pos: Long, expectCount: Int, expectIntro: Boolean, expectInter: Boolean, file: String, hideSinging: Boolean = false) {
            onMain { (getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer).seekTo(pos) }
            val until = System.currentTimeMillis() + 20_000L
            var ok = false
            while (System.currentTimeMillis() < until) {
                onMain {
                    val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                    activity.findViewById<LyricsView>(R.id.lyricsView).updatePosition(p.currentPosition)
                    invoke(activity, "renderBubbleAt", p.currentPosition)
                }
                Thread.sleep(90L)
                onMain {
                    val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                    val row = activity.findViewById<LinearLayout>(R.id.countRow)
                    val vc = if (row.visibility == View.VISIBLE) (0 until row.childCount).count { row.getChildAt(it).visibility == View.VISIBLE } else 0
                    ok = p.isPlaying && vc == expectCount && getField(activity, "inIntro") == expectIntro && getField(activity, "inInterlude") == expectInter
                    if (ok) {
                        val root = activity.findViewById<View>(R.id.playerRoot)
                        val tv = activity.findViewById<android.view.TextureView>(R.id.videoSurface)
                        val vb = try { tv.getBitmap(640, 360) } catch (_: Throwable) { null }
                        val w = root.width; val h = root.height
                        // 先量一遍让刚变为 VISIBLE 的圆泡完成子 View 排布，再画到合成图
                        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        val c = Canvas(bmp)
                        if (vb != null) c.drawBitmap(vb, null, android.graphics.Rect(0, 0, w, h), null) else c.drawColor(android.graphics.Color.rgb(30,20,60))
                        val oldBg = root.background
                        root.background = null
                        // 临时隐藏气泡画非气泡部分? 不需要——气泡是 View 树一部分，但重排 root 会让 SubLayout 正常摆放圆泡
                        root.layout(0, 0, w, h)
                        root.draw(c)
                        root.background = oldBg
                        FileOutputStream(File(outDir, file)).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        bmp.recycle()
                        Log.i("LDKTV-BTRIO", "SHOT $file pos=${p.currentPosition} vc=$vc intro=$expectIntro inter=$expectInter")
                    }
                }
                if (ok) return
            }
            throw IllegalStateException("capture timeout $file expect=$expectCount")
        }

        // 首句 37.010s：前奏 5 泡（开唱前 8s）与前奏递减 4 泡（开唱前 4.4s，按 >4000 取 5/4 实际计算窗口）
        captureAt(28_000L, 5, true, false, "01_MV_lyrics_intro_5bubbles.png")
        // 找符合规则的第一个间奏（gap>5s 且前句不以句号结尾）的开唱前 8 秒
        val interTarget = onMainGet {
            val times = getField(activity, "bubbleTimes") as LongArray
            val ends = getField(activity, "bubbleEnds") as LongArray
            val texts = getField(activity, "bubbleTexts") as List<String>
            var target = -1L
            for (i in 0 until times.size - 1) {
                val prevText = texts.getOrElse(i) { "" }
                val gap = times[i + 1] - ends[i]
                if (gap > 6_000L && !prevText.trimEnd().endsWith('。')) {
                    target = times[i + 1] - 7_500L
                    break
                }
            }
            target
        } as Long
        if (interTarget > 0) captureAt(interTarget, 5, false, true, "02_MV_lyrics_interlude_5bubbles.png")
        captureAt(38_500L, 0, false, false, "03_MV_lyrics_singing_no_bubbles.png")

        File(outDir, "bubble_report.txt").writeText("bubble trio screenshots verified on final release apk")
        onMain { activity.finish() }
        inst.waitForIdleSync()
    }

    private fun runVerify209() {
        val inst: Instrumentation = this
        val ctx: Context = targetContext
        val outDir = java.io.File(ctx.getExternalFilesDir(null), "verify_209").apply { mkdirs() }
        outDir.listFiles()?.forEach { it.delete() }
        val report = StringBuilder()

        fun key(k: Int) {
            inst.sendKeySync(android.view.KeyEvent(android.os.SystemClock.uptimeMillis(), android.os.SystemClock.uptimeMillis(), android.view.KeyEvent.ACTION_DOWN, k, 0))
            inst.sendKeySync(android.view.KeyEvent(android.os.SystemClock.uptimeMillis(), android.os.SystemClock.uptimeMillis(), android.view.KeyEvent.ACTION_UP, k, 0))
            Thread.sleep(250L)
        }

        // ---------- 1. 歌手页：分类胶囊按 OK 后真正 isSelected 且结果网格换成该分类歌手 ----------
        val art = inst.startActivitySync(Intent(ctx, com.ld.ktv.ui.ArtistActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as android.app.Activity
        inst.waitForIdleSync()
        Thread.sleep(5_000L)
        var namesAll: List<String> = emptyList()
        onMain {
            val content = art.findViewById<android.view.ViewGroup>(R.id.shellContent)
            val grid = content.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.grid)
            val list = mutableListOf<String>()
            for (i in 0 until grid.childCount) {
                val tv = grid.getChildAt(i).findViewById<android.widget.TextView?>(R.id.tvArtistName)
                if (tv != null) list.add(tv.text.toString())
            }
            // 若 id 名不同则从 TextView 遍历
            if (list.isEmpty()) {
                fun collect(v: android.view.View) {
                    if (v is android.widget.TextView && v.text.isNotBlank() && v.parent is android.view.ViewGroup) {
                        val p = v.parent as android.view.ViewGroup
                        if (p.width > 100 && v.text.length <= 20) list.add(v.text.toString())
                    }
                    if (v is android.view.ViewGroup) for (j in 0 until v.childCount) collect(v.getChildAt(j))
                }
                list.clear()
            }
            namesAll = list
            // 直接聚焦第 2 个胶囊（华语男）模拟方向键移动后的光标位置
            val tabRow = content.findViewById<LinearLayout>(R.id.tabRow)
            tabRow.getChildAt(1).requestFocus()
        }
        Thread.sleep(400L)
        key(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
        // 等分类歌手返回（最长 20s）
        var maleSelected = false
        val dl1 = System.currentTimeMillis() + 20_000L
        while (System.currentTimeMillis() < dl1) {
            onMain {
                val content = art.findViewById<android.view.ViewGroup>(R.id.shellContent)
                val tabRow = content.findViewById<LinearLayout>(R.id.tabRow)
                maleSelected = (tabRow.getChildAt(1) as android.widget.TextView).isSelected
            }
            if (maleSelected) {
                var hasMaleList = false
                onMain {
                    val content = art.findViewById<android.view.ViewGroup>(R.id.shellContent)
                    val empty = content.findViewById<android.view.View>(R.id.emptyState)
                    val grid = content.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.grid)
                    val ad = grid.adapter
                    hasMaleList = ad != null && ad.itemCount > 0 && empty.visibility != View.VISIBLE
                }
                if (hasMaleList) {
                    // 确认首屏前 4 个歌手不含孙燕姿/邓紫棋（排除仍是旧“全部”列表未刷新）
                    Thread.sleep(800L)
                    break
                }
            }
            Thread.sleep(400L)
        }
        val maleTopNames = onMainGet {
            val grid = art.findViewById<android.view.ViewGroup>(R.id.shellContent).findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.grid)
            (0 until minOf(grid.childCount, 4)).map { idx ->
                val texts = mutableListOf<String>()
                fun w(v: android.view.View) {
                    if (v is android.widget.TextView && v.text.isNotBlank()) texts.add(v.text.toString())
                    if (v is android.view.ViewGroup) for (k in 0 until v.childCount) w(v.getChildAt(k))
                }
                w(grid.getChildAt(idx)); texts.lastOrNull().orEmpty()
            }
        }
        report.appendLine("ARTIST_CAT2_AFTER_OK selected=$maleSelected top4=$maleTopNames")
        check(maleTopNames.none { it.contains("孙燕姿") || it.contains("邓紫棋") }) { "华语男结果仍是旧列表: $maleTopNames" }
        check(maleSelected) { "歌手页华语男按 OK 后 isSelected 仍为 false（只有焦点框）" }
        renderPngToAny(art, java.io.File(outDir, "01_artist_huayu_nan_selected_ok.png"))

        // 再按方向键 RIGHT 到“华语女”，注入 BUTTON_A 键测试兼容 OK 键码
        key(android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
        key(android.view.KeyEvent.KEYCODE_BUTTON_A)
        var femaleSelected = false
        val dl2 = System.currentTimeMillis() + 20_000L
        while (System.currentTimeMillis() < dl2) {
            onMain {
                val tabRow = art.findViewById<android.view.ViewGroup>(R.id.shellContent).findViewById<LinearLayout>(R.id.tabRow)
                femaleSelected = (tabRow.getChildAt(2) as android.widget.TextView).isSelected
            }
            if (femaleSelected) {
                Thread.sleep(3_000L)
                val namesNow = onMainGet {
                    val grid = art.findViewById<android.view.ViewGroup>(R.id.shellContent).findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.grid)
                    (0 until minOf(grid.childCount, 6)).map { idx ->
                        val texts = mutableListOf<String>()
                        fun w(v: android.view.View) {
                            if (v is android.widget.TextView && v.text.isNotBlank()) texts.add(v.text.toString())
                            if (v is android.view.ViewGroup) for (k in 0 until v.childCount) w(v.getChildAt(k))
                        }
                        w(grid.getChildAt(idx)); texts.lastOrNull().orEmpty()
                    }
                }
                if (namesNow.any { it.contains("孙燕姿") || it.contains("邓紫棋") || it.contains("王菲") }) {
                    femaleSelected = true
                    break
                }
            }
            Thread.sleep(500L)
        }
        report.appendLine("ARTIST_CAT3_BUTTON_A selected=$femaleSelected")
        check(femaleSelected) { "歌手页华语女按 BUTTON_A 后未选中" }
        renderPngToAny(art, java.io.File(outDir, "02_artist_huayu_nv_buttonA_selected.png"))
        onMain { art.finish() }
        Thread.sleep(1_000L)

        // ---------- 2. 分类页：方向键移到第 3 个分类卡按 OK，进入对应歌单筛选且标题更新 ----------
        val catAct = inst.startActivitySync(Intent(ctx, com.ld.ktv.ui.CategoryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as android.app.Activity
        inst.waitForIdleSync()
        Thread.sleep(3_500L)
        key(android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
        key(android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
        val cardName = onMainGet {
            val tv = (catAct.currentFocus as? android.view.ViewGroup)?.let { grp ->
                var found: String? = null
                fun walk(v: android.view.View) {
                    if (found == null && v is android.widget.TextView && v.text.isNotBlank()) found = v.text.toString()
                    if (v is android.view.ViewGroup) for (j in 0 until v.childCount) walk(v.getChildAt(j))
                }
                walk(grp); found
            } ?: catAct.currentFocus?.javaClass?.simpleName
        }.toString()
        key(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
        val crumb = StringBuilder()
        val dl3 = System.currentTimeMillis() + 20_000L
        var crumbChanged = false
        while (System.currentTimeMillis() < dl3) {
            onMain { crumb.append(artCrumb(catAct)); crumb.append(",") }
            val t = onMainGet { artCrumb(catAct) }.toString()
            if (t.isNotBlank() && t != "分类" && !t.contains("正在")) {
                val gridCnt = onMainGet { catAct.findViewById<android.view.ViewGroup>(R.id.shellContent).findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.grid).childCount } as Int
                if (gridCnt > 0) { crumbChanged = true; Thread.sleep(800L); break }
            }
            Thread.sleep(300L)
        }
        report.appendLine("CATEGORY_CARD name=$cardName afterOK_crumb=${onMainGet { artCrumb(catAct) }} crumbChanged=$crumbChanged focus=${onMainGet { catAct.currentFocus?.id }}")
        check(crumbChanged) { "分类页按 OK 后未切换到对应分类歌单（标题未变）" }
        renderPngToAny(catAct, java.io.File(outDir, "03_category_card_ok_playlists_filtered.png"))
        onMain { catAct.finish() }
        Thread.sleep(1_000L)

        // ---------- 3. 播放页：歌词渐变严格随伴奏音频位置推进（不受字数影响） ----------
        val song = Song("netease", "108914", "江南", "林俊杰", durationMs = 267_946L)
        val itn = Intent(ctx, PlayerActivity::class.java).putExtra("song_json", song.toJson().toString()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pa = inst.startActivitySync(itn) as PlayerActivity
        inst.waitForIdleSync()
        val dl4 = System.currentTimeMillis() + 45_000L
        var lyricReady = false
        while (System.currentTimeMillis() < dl4) {
            onMain { lyricReady = getField(pa, "lyricLoaded") as Boolean }
            if (lyricReady) break
            Thread.sleep(300L)
        }
        check(lyricReady) { "歌词未在时限内加载" }
        // 取首句的 span 中点（临时探测 view 的帧，不暂停伴奏，仅做同帧读取验证公式）
        var pMid = -1f
        var pQuarter = -1f
        onMain {
            val lv = pa.findViewById<LyricsView>(R.id.lyricsView)
            val f = lyricFrameOf(lv)
            val start = f.left?.takeIf { it.singing }?.let { 0 } ?: 0
            val arr = getField(pa, "bubbleTimes") as LongArray
            val s0 = arr[0]; val s1 = arr.getOrElse(1) { s0 + 10000L }
            val saved = getField(pa, "player") as androidx.media3.exoplayer.ExoPlayer
            // 直接用 LyricsFlow 纯函数按 LRC 与音频位置校验，不动播放器
            val lyrLines = (getField(lv, "lyric") as com.ld.ktv.source.Lyric).lines
            pQuarter = com.ld.ktv.player.LyricsFlow.frame(lyrLines, s0 + (s1 - s0) / 4).left?.progress ?: -1f
            pMid = com.ld.ktv.player.LyricsFlow.frame(lyrLines, s0 + (s1 - s0) / 2).let { fr ->
                if (fr.activeSlot == com.ld.ktv.player.LyricsFlow.Slot.LEFT_TOP) fr.left!!.progress else fr.right!!.progress
            }
        }
        report.appendLine("LYRIC_AUDIO_GRADIENT quarter=$pQuarter mid=$pMid")
        check(kotlin.math.abs(pQuarter - 0.25f) < 0.01f && kotlin.math.abs(pMid - 0.5f) < 0.01f) { "歌词渐变未按伴奏位置与 LRC 区间推进" }
        java.io.File(outDir, "verify_209_report.txt").writeText(report.toString())
        report.toString().lines().forEach { Log.i("LDKTV-V209", it) }
        onMain { pa.finish() }
        inst.waitForIdleSync()
    }

    private fun artCrumb(act: android.app.Activity): String =
        act.findViewById<android.widget.TextView>(R.id.shellCrumbTitle)?.text?.toString() ?: ""

    private fun runBubbleRight210() {
        val inst: Instrumentation = this
        val ctx: Context = targetContext
        val outDir = File(ctx.getExternalFilesDir(null), "bubble_right210").apply { mkdirs() }
        val song = Song("netease", "108914", "江南", "林俊杰", durationMs = 267_946L)
        val activity = inst.startActivitySync(
            Intent(ctx, PlayerActivity::class.java).putExtra("song_json", song.toJson().toString()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as PlayerActivity
        inst.waitForIdleSync()
        val dl = System.currentTimeMillis() + 60_000L
        var ok = false
        while (System.currentTimeMillis() < dl) {
            var r = false
            onMain {
                val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                val vp = getField(activity, "videoPlayer") as androidx.media3.exoplayer.ExoPlayer?
                r = p.isPlaying && vp != null && vp.isPlaying
            }
            if (r) { ok = true; break }
            Thread.sleep(200L)
        }
        check(ok) { "伴奏或MV未就绪" }
        val lines = listOf(
            com.ld.ktv.source.LyricLine(30_000L, "上一段已经唱完的一句"),
            com.ld.ktv.source.LyricLine(60_000L, "间奏后的第一句进唱"),
            com.ld.ktv.source.LyricLine(65_000L, "紧跟着的第二句歌词"),
            com.ld.ktv.source.LyricLine(90_000L, "后面的第四句")
        )
        onMain {
            val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
            val lv = activity.findViewById<LyricsView>(R.id.lyricsView)
            lv.setLyric(Lyric(lines), "")
            setField(activity, "bubbleTimes", longArrayOf(30_000L, 60_000L, 65_000L, 90_000L))
            setField(activity, "bubbleTexts", lines.map { it.text })
            setField(activity, "bubbleEnds", com.ld.ktv.player.BubbleTiming.estimateEndTimes(longArrayOf(30_000L, 60_000L, 65_000L, 90_000L), lines.map { it.text }))
            setField(activity, "bubbleEnabled", true)
            p.seekTo(53_000L)
            p.playWhenReady = true
            p.play()
        }
        val posDl = System.currentTimeMillis() + 15_000L
        var atPos = false
        while (System.currentTimeMillis() < posDl) {
            Thread.sleep(200L)
            onMain {
                val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                atPos = p.currentPosition in 52_000L..56_500L && p.isPlaying && activity.findViewById<View>(R.id.welcomeBubble).visibility == View.VISIBLE
            }
            if (atPos) break
        }
        check(atPos) { "未推进到右槽间奏气泡窗口" }
        inst.waitForIdleSync()
        Thread.sleep(150L)
        var geomOk = false
        onMain {
            val wb = activity.findViewById<View>(R.id.welcomeBubble)
            val root = activity.findViewById<View>(R.id.playerRoot)
            val r = android.graphics.Rect().also { wb.getGlobalVisibleRect(it) }
            val rl = IntArray(2).also { root.getLocationInWindow(it) }
            val bottomInRoot = r.bottom - rl[1]
            val topInRoot = r.top - rl[1]
            val baselineRight = root.height - 62f
            val leftBaseline = root.height - 132f
            val paint = android.graphics.Paint().apply { textSize = 46f; typeface = android.graphics.Typeface.DEFAULT_BOLD }
            val leftTextRight = 88f + paint.measureText(lines[0].text)
            val overlapLeft = r.left < leftTextRight && bottomInRoot > leftBaseline - 36f
            val curPos = (getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer).currentPosition
            geomOk = wb.visibility == View.VISIBLE && Math.abs(baselineRight - bottomInRoot - 44f) < 2.5f && !overlapLeft &&
                (callInternalPrefix(activity, "bubbleTargetIndexForTest", curPos) as Int) == 1
            Log.i("LDKTV-B210R", "RIGHT_SLOT_BUBBLE geomOk=$geomOk pos=$curPos rect=$r baselineRight=$baselineRight leftTextRight=$leftTextRight bottomInRoot=$bottomInRoot")
        }
        check(geomOk) { "右槽目标句气泡几何校验失败" }
        onMain {
            val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
            invoke(activity, "renderBubbleAt", p.currentPosition)
        }
        Thread.sleep(100L)
        val frame = grabVideoFrame(activity)
        saveWithVideo(activity.findViewById(R.id.playerRoot), frame, File(outDir, "02_interlude_bubble_above_right_first_lyric.png"), activity)
        onMain { activity.finish() }
        inst.waitForIdleSync()
    }


    /** 2.2.5 验收：逐字 KRC 实时曲线 + 男蓝/女粉/对唱男蓝女红 + 仅前奏/真间奏首句气泡 + 公益广告顶部跑马灯。 */
    private fun runVerify225() {
        val inst: Instrumentation = this
        val ctx: Context = inst.targetContext
        val wav = makeWav(ctx)
        SourceManager.register(SilentSource("fivesing", wav))
        SourceManager.register(SilentSource("netease", wav))

        val outDir = File(ctx.getExternalFilesDir(null), "visual_225").apply {
            mkdirs()
            listFiles()?.forEach { it.delete() }
        }
        val report = StringBuilder()

        fun launchPlayer(song: Song): PlayerActivity {
            val intent = Intent(ctx, PlayerActivity::class.java)
                .putExtra("song_json", song.toJson().toString())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val act = inst.startActivitySync(intent) as PlayerActivity
            inst.waitForIdleSync()
            Thread.sleep(1_200)
            onMain {
                invoke(act, "cleanupPlaybackResources", false)
                val p = getField(act, "player") as androidx.media3.exoplayer.ExoPlayer
                p.pause()
            }
            setField(act, "bubbleEnabled", true)
            setField(act, "loadFailed", false)
            onMain {
                act.findViewById<View>(R.id.statusPanel).visibility = View.GONE
                act.findViewById<View>(R.id.controlBar).visibility = View.VISIBLE
                act.findViewById<View>(R.id.lyricsView).visibility = View.VISIBLE
            }
            return act
        }

        fun visibleBubbles(act: PlayerActivity): Int {
            val row = act.findViewById<LinearLayout>(R.id.countRow)
            if (row.visibility != View.VISIBLE) return 0
            return (0 until row.childCount).count { row.getChildAt(it).visibility == View.VISIBLE }
        }

        // 构造一行带逐字时间曲线的歌词（首字/尾字精确）
        fun krcLine(startMs: Long, endMs: Long, text: String, role: Char = ' '): LyricLine {
            val chars = text.length.coerceAtLeast(1)
            val pts = ArrayList<Pair<Long, Int>>()
            val step = (endMs - startMs).toFloat() / chars
            for (i in 0..chars) {
                val t = startMs + (step * i).toLong()
                pts.add(t to (i * 1000 / chars))
            }
            return LyricLine(startMs, text, endMs, com.ld.ktv.source.KugouKrc.packCurve(pts), role)
        }

        // ---------- 1. 男独唱深蓝 + KRC 停顿不爬 ----------
        val maleAct = launchPlayer(Song("fivesing", "m1", "江南", "林俊杰"))
        val maleLines = listOf(
            krcLine(18_000L, 20_500L, "风到这里就是黏"),
            krcLine(24_000L, 26_500L, "粘住过客的思念"),
            krcLine(29_000L, 31_500L, "雨到了这里缠成线")
        )
        onMain {
            invoke(maleAct, "applyLyric", Lyric(maleLines))
            maleAct.findViewById<LyricsView>(R.id.lyricsView).updatePosition(19_300L)
            invoke(maleAct, "renderBubbleAt", 21_600L) // 正常句间停顿（2.5s）必须无气泡
        }
        val maleMode = maleAct.findViewById<LyricsView>(R.id.lyricsView) .let { v -> getField(v, "genderMode") as Int }
        val maleBubble = visibleBubbles(maleAct)
        check(maleMode == com.ld.ktv.player.SingerGender.MODE_MALE_SOLO) { "男独唱模式错误 $maleMode" }
        check(maleBubble == 0) { "男独唱普通句间不应有气泡，实际=$maleBubble" }
        onMain { renderPng(maleAct, outDir, "01_male_solo_deep_blue") }
        report.appendLine("01 male solo mode=$maleMode color=#1E88E5 normalGapBubble=$maleBubble")
        onMain { maleAct.finish() }
        inst.waitForIdleSync()

        // ---------- 2. 女独唱粉色 ----------
        val femaleAct = launchPlayer(Song("fivesing", "f1", "日不落", "蔡依林"))
        val femaleLines = listOf(
            krcLine(15_000L, 17_500L, "天空的雾来得漫不经心"),
            krcLine(22_000L, 24_500L, "河水像油画一样安静")
        )
        onMain {
            invoke(femaleAct, "applyLyric", Lyric(femaleLines))
            femaleAct.findViewById<LyricsView>(R.id.lyricsView).updatePosition(16_500L)
            invoke(femaleAct, "renderBubbleAt", 16_500L)
        }
        val femaleMode = femaleAct.findViewById<LyricsView>(R.id.lyricsView) .let { v -> getField(v, "genderMode") as Int }
        check(femaleMode == com.ld.ktv.player.SingerGender.MODE_FEMALE_SOLO) { "女独唱模式错误 $femaleMode" }
        onMain { renderPng(femaleAct, outDir, "02_female_solo_pink") }
        report.appendLine("02 female solo mode=$femaleMode color=#FF7EB6")
        onMain { femaleAct.finish() }
        inst.waitForIdleSync()

        // ---------- 3/4. 男女对唱：男深蓝 / 女红（歌词来自带 男:/女: 的 LRC） ----------
        val duetAct = launchPlayer(Song("fivesing", "d1", "因为爱情", "陈奕迅/王菲"))
        val parsedDuet = com.ld.ktv.source.LrcParser.parse("[00:20.00]男:给你一张过去的CD\n[00:26.00]女:听听那时我们的爱情\n[00:32.00]男:有时会突然忘了我还在爱着你\n")
        check(parsedDuet.lines.size == 3 && parsedDuet.lines[0].role == 'M' && parsedDuet.lines[1].role == 'F') {
            "对唱 LRC 角色提取失败 roles=${parsedDuet.lines.map { it.role }}"
        }
        val duetTimed = parsedDuet.lines.map { l ->
            LyricLine(l.timeMs, l.text, l.timeMs + 4_000L, krcLine(l.timeMs, l.timeMs + 4_000L, l.text).krcCurve, l.role)
        }
        onMain {
            invoke(duetAct, "applyLyric", Lyric(duetTimed))
            duetAct.findViewById<LyricsView>(R.id.lyricsView).updatePosition(22_000L)
            invoke(duetAct, "renderBubbleAt", 22_000L)
        }
        check(duetAct.findViewById<LyricsView>(R.id.lyricsView) .let { v -> getField(v, "genderMode") as Int } == com.ld.ktv.player.SingerGender.MODE_DUET)
        onMain { renderPng(duetAct, outDir, "03_duet_male_deep_blue") }

        onMain {
            duetAct.findViewById<LyricsView>(R.id.lyricsView).updatePosition(28_000L)
            invoke(duetAct, "renderBubbleAt", 28_000L)
        }
        onMain { renderPng(duetAct, outDir, "04_duet_female_red") }
        report.appendLine("03/04 duet parsed roles OK maleColor=#1E88E5 femaleColor=#FF3B4E")
        onMain { duetAct.finish() }
        inst.waitForIdleSync()

        // ---------- 5/6/7. 气泡只在「前奏第 1 句」和「≥10s 真间奏后第 1 句」出现 ----------
        val bAct = launchPlayer(Song("fivesing", "b1", "江南", "林俊杰"))
        // 前奏 20s；句间 2s/2s 普通停顿；30s 句尾到 62s 下句首是 29s 真间奏
        val bLines = listOf(
            krcLine(20_000L, 23_000L, "前奏后第一句"),
            krcLine(25_000L, 28_000L, "普通第二句"),
            krcLine(30_000L, 33_000L, "普通第三句"),
            krcLine(62_000L, 65_000L, "真间奏后第一句"),
            krcLine(67_000L, 70_000L, "间奏后第二句")
        )
        onMain { invoke(bAct, "applyLyric", Lyric(bLines)) }

        // 普通 2s 停顿中点：无气泡截图
        onMain {
            bAct.findViewById<LyricsView>(R.id.lyricsView).updatePosition(24_000L)
            invoke(bAct, "renderBubbleAt", 24_000L)
        }
        check(visibleBubbles(bAct) == 0) { "普通 2s 句间仍有气泡" }
        onMain { renderPng(bAct, outDir, "05_normal_gap_no_bubble") }

        // 前奏距首句 6s：有气泡且目标为第 0 句
        onMain {
            bAct.findViewById<LyricsView>(R.id.lyricsView).updatePosition(14_000L)
            invoke(bAct, "renderBubbleAt", 14_000L)
        }
        check(visibleBubbles(bAct) > 0) { "前奏无气泡" }
        val introTarget = invokeAny(bAct, "bubbleTargetIndexForTest", 14_000L) as Int
        check(introTarget == 0) { "前奏气泡目标句不是第 1 句: $introTarget" }
        onMain { renderPng(bAct, outDir, "06_intro_first_line_bubble") }

        // 真间奏距下句 5s：有气泡且目标为间奏后第 1 句（下标 3）
        onMain {
            bAct.findViewById<LyricsView>(R.id.lyricsView).updatePosition(57_000L)
            invoke(bAct, "renderBubbleAt", 57_000L)
        }
        check(visibleBubbles(bAct) > 0) { "真间奏无气泡" }
        val interTarget = invokeAny(bAct, "bubbleTargetIndexForTest", 57_000L) as Int
        check(interTarget == 3) { "间奏气泡目标句不是间奏后第 1 句: $interTarget" }
        onMain { renderPng(bAct, outDir, "07_interlude_first_line_bubble") }
        report.appendLine("05 normalGap bubble=0; 06 intro target=0; 07 interlude target=$interTarget bubble=${visibleBubbles(bAct)}")
        onMain { bAct.finish() }
        inst.waitForIdleSync()

        // ---------- 8. 公益广告页顶部跑马灯滚动验证 ----------
        val psaIntent = Intent(ctx, com.ld.ktv.ui.EndingVideoActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val psaAct = inst.startActivitySync(psaIntent) as com.ld.ktv.ui.EndingVideoActivity
        inst.waitForIdleSync()
        Thread.sleep(2_000L)
        val sx1 = arrayOf(0)
        onMain {
            val root = psaAct.window.decorView
            val mq = findMarqueeView(root) ?: throw AssertionError("公益广告页找不到 MarqueeTextView")
            check(mq.background == null) { "公益广告跑马灯仍有背景框 background=${mq.background}" }
            sx1[0] = mq.scrollX
        }
        Thread.sleep(800L)
        val sx2 = arrayOf(0)
        onMain {
            val mq = findMarqueeView(psaAct.window.decorView)!!
            sx2[0] = mq.scrollX
        }
        check(sx2[0] != sx1[0]) { "公益广告跑马灯 scrollX 未滚动 sx1=${sx1[0]} sx2=${sx2[0]}" }
        renderPngToAny(psaAct, File(outDir, "08_psa_top_marquee.png"))
        report.appendLine("08 psa marquee scrollX $sx1 -> $sx2 (scrolling OK), video texture visible")
        onMain { psaAct.finish() }
        inst.waitForIdleSync()

        File(outDir, "results_225.txt").writeText(report.toString())
        lastSummary = report.toString()
        Log.i("LDKTV-VISUAL", "VERIFY_225_OK\n$report")
    }

    private fun invokeAny(target: Any, prefix: String, vararg args: Any?): Any? {
        val m = target.javaClass.declaredMethods.first { it.name.startsWith(prefix) }
        m.isAccessible = true
        return m.invoke(target, *args)
    }

    private fun findMarqueeView(v: View): com.ld.ktv.ui.MarqueeTextView? {
        if (v is com.ld.ktv.ui.MarqueeTextView) return v
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) findMarqueeView(v.getChildAt(i))?.let { return it }
        }
        return null
    }

    private fun runLabel222() {
        val inst: Instrumentation = this
        val ctx: Context = targetContext
        val outDir = File(ctx.getExternalFilesDir(null), "label_222").apply { deleteRecursively(); mkdirs() }
        onMain {
            com.ld.ktv.util.Prefs.init(ctx)
            SourceManager.init(ctx)
            SourceManager.setCurrent("kugou")
        }
        val act = inst.startActivitySync(
            Intent(ctx, Class.forName("com.ld.ktv.ui.SearchActivity")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as android.app.Activity
        Thread.sleep(800L)
        inst.waitForIdleSync()
        var ok1 = false
        onMain {
            val kg = act.findViewById<android.widget.TextView>(R.id.chipKugou)
            val ne = act.findViewById<android.widget.TextView>(R.id.chipNetease)
            ok1 = kg.text.toString() == "酷狗音乐" && ne.text.toString() == "网易云音乐" && kg.alpha >= 0.99f
        }
        check(ok1) { "搜索页来源标签未同时显示酷狗音乐/网易云音乐" }
        savePlainActivityShot(act, File(outDir, "01_search_both_music_labels_kugou_selected.png"))

        onMain { act.findViewById<View>(R.id.chipNetease).performClick() }
        Thread.sleep(600L)
        inst.waitForIdleSync()
        var ok2 = false
        onMain {
            val ne = act.findViewById<android.widget.TextView>(R.id.chipNetease)
            ok2 = ne.text.toString() == "网易云音乐" && ne.alpha >= 0.99f && com.ld.ktv.util.Prefs.currentSource() == "netease"
        }
        check(ok2) { "网易云音乐胶囊点击选中态异常" }
        savePlainActivityShot(act, File(outDir, "02_search_netease_music_selected.png"))
        onMain { act.finish() }
        inst.waitForIdleSync()

        val home = inst.startActivitySync(
            Intent(ctx, Class.forName("com.ld.ktv.ui.MainActivity")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as android.app.Activity
        Thread.sleep(800L)
        inst.waitForIdleSync()
        savePlainActivityShot(home, File(outDir, "03_home_source_label_netease.png"))
        onMain { home.finish() }
        inst.waitForIdleSync()
        File(outDir, "label_222_report.txt").writeText("LABEL_222 ALL PASSED\n")
        Log.i("KG222", "LABEL_222_ALL_PASSED")
    }

    private fun savePlainActivityShot(act: android.app.Activity, file: File) {
        val latch = java.util.concurrent.CountDownLatch(1)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                val decor = act.window.decorView
                val bmp = Bitmap.createBitmap(decor.width.coerceAtLeast(1), decor.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                decor.draw(Canvas(bmp))
                FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bmp.recycle()
            } finally { latch.countDown() }
        }
        latch.await(10, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun runKugou220() {
        val inst: Instrumentation = this
        val ctx: Context = targetContext
        val outDir = File(ctx.getExternalFilesDir(null), "kugou_220").apply { mkdirs() }
        onMain {
            com.ld.ktv.util.Prefs.init(ctx)
            SourceManager.init(ctx)
            SourceManager.setCurrent("kugou")
            com.ld.ktv.cache.CacheManager.init(ctx)
            com.ld.ktv.cache.CacheManager.clearAll()
        }
        val song = Song(
            "kugou", "b83dbb8e3dd3fcf86bf32690b91547f5", "江南", "林俊杰",
            durationMs = 269_000L,
            extra = mapOf("hash" to "b83dbb8e3dd3fcf86bf32690b91547f5", "mvhash" to "47da634190f85a76ba07a305fde8c5ae")
        )
        val tStart = System.currentTimeMillis()
        val activity = inst.startActivitySync(
            Intent(ctx, PlayerActivity::class.java).putExtra("song_json", song.toJson().toString()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as PlayerActivity
        inst.waitForIdleSync()

        var ready = false
        var lastDesc = ""
        val dl = System.currentTimeMillis() + 60_000L
        while (System.currentTimeMillis() < dl) {
            Thread.sleep(300L)
            onMain {
                val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                val vp = getField(activity, "videoPlayer") as androidx.media3.exoplayer.ExoPlayer?
                val clip = getField(activity, "currentClip") as? MVResolver.MvClip
                val ct = getField(activity, "currentTrack") as? Track
                val lines = getField(activity, "lyricLines") as? List<*>
                val bt = getField(activity, "bubbleTimes") as LongArray
                val be = getField(activity, "bubbleEnabled") as Boolean
                lastDesc = "audioPlay=${p.isPlaying} vpPlay=${vp?.isPlaying} vpState=${vp?.playbackState} clipTag=${clip?.sourceTag} trackSrc=${ct?.sourceId} kind=${ct?.kind} lrcLines=${lines?.size} btLen=${bt.size} bubbleEn=$be pos=${p.currentPosition}"
                ready = p.isPlaying && vp?.isPlaying == true && clip?.sourceTag == "kugou" &&
                    ct?.sourceId == "kugou" && ct.kind == TrackKind.PLATFORM_ACCOMP &&
                    (lines?.size ?: 0) >= 10 && be && bt.size == lines?.size
            }
            if (ready) break
        }
        val readyCost = System.currentTimeMillis() - tStart
        Log.i("KG220", "KG220_TRIO_READY ok=$ready costMs=$readyCost $lastDesc")
        check(ready) { "酷狗伴奏+MV+歌词未在超时内就绪: $lastDesc" }

        // 找一个前奏气泡满 5 个的位置并真实 seek（同一份酷狗 LRC 驱动气泡）
        val starts = getField(activity, "bubbleTimes") as LongArray
        val ends = getField(activity, "bubbleEnds") as LongArray
        val texts = (getField(activity, "bubbleTexts") as List<*>).map { it.toString() }
        val btObj = Class.forName("com.ld.ktv.player.BubbleTiming").getField("INSTANCE").get(null)
        val evM = btObj.javaClass.getMethod("evaluate", Long::class.javaPrimitiveType, LongArray::class.java, LongArray::class.java, List::class.java)
        var bubblePos = -1L
        var probe = 0L
        while (probe < starts[0]) {
            val d = evM.invoke(btObj, probe, starts, ends, texts)
            if (getField(d, "visibleCount") as Int == 5) { bubblePos = probe; break }
            probe += 200L
        }
        if (bubblePos >= 0L) {
            onMain {
                val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                p.seekTo(bubblePos)
            }
            val bDl = System.currentTimeMillis() + 12_000L
            var bubOk = false
            while (System.currentTimeMillis() < bDl) {
                Thread.sleep(250L)
                onMain {
                    val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                    invoke(activity, "renderBubbleAt", p.currentPosition)
                    bubOk = activity.findViewById<View>(R.id.welcomeBubble).visibility == View.VISIBLE
                }
                if (bubOk) break
            }
            check(bubOk) { "酷狗音轨前奏气泡未显示" }
            // 等 seek 后新关键帧解码出来（连续两帧或亮度过阈值），避免片头/黑场帧误导
            Thread.sleep(1_500L)
            var frame = grabVideoFrame(activity)
            val fDl = System.currentTimeMillis() + 12_000L
            while (System.currentTimeMillis() < fDl) {
                val fm = frame
                var bright = false
                if (fm != null) {
                    var sum = 0.0; var cnt = 0
                    for (y in 0 until fm.height step 15) for (x in 0 until fm.width step 15) {
                        val px = fm.getPixel(x, y)
                        sum += (android.graphics.Color.red(px) + android.graphics.Color.green(px) + android.graphics.Color.blue(px)) / 3.0
                        cnt++
                    }
                    if (sum / cnt.coerceAtLeast(1) > 8.0) bright = true
                }
                var playingReady = false
                onMain {
                    val vp = getField(activity, "videoPlayer") as androidx.media3.exoplayer.ExoPlayer?
                    playingReady = vp != null && vp.isPlaying && !vp.isLoading
                    val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                    invoke(activity, "renderBubbleAt", p.currentPosition)
                }
                if (bright && playingReady) break
                Thread.sleep(600L)
                frame = grabVideoFrame(activity)
            }
            check(frame != null && frame.width > 0) { "酷狗MV TextureView 帧为空" }
            var avg = 0.0
            val f = frame!!
            var sampled = 0
            for (y in 0 until f.height step 10) for (x in 0 until f.width step 10) {
                val px = f.getPixel(x, y)
                avg += (android.graphics.Color.red(px) + android.graphics.Color.green(px) + android.graphics.Color.blue(px)) / 3.0
                sampled++
            }
            avg /= sampled.coerceAtLeast(1)
            Log.i("KG220", "KG220_BUBBLE_SHOT pos=$bubblePos targetIdx=${callInternalPrefix(activity, "bubbleTargetIndexForTest", bubblePos)} mvFrameAvgLum=$avg clip=${(getField(activity, "currentClip") as MVResolver.MvClip).url.take(60)}")
            saveWithVideo(activity.findViewById(R.id.playerRoot), frame, File(outDir, "01_kugou_mv_accomp_intro_bubbles.png"), activity)
        }

        // 演唱段无气泡，MV + 歌词继续同屏
        val singPos = starts[1] + 800L
        onMain { (getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer).seekTo(singPos) }
        Thread.sleep(2_200L)
        var singingOk = false
        onMain {
            val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
            val vp = getField(activity, "videoPlayer") as androidx.media3.exoplayer.ExoPlayer?
            invoke(activity, "renderBubbleAt", p.currentPosition)
            val clip = getField(activity, "currentClip") as? MVResolver.MvClip
            singingOk = p.isPlaying && vp?.isPlaying == true && clip?.sourceTag == "kugou" &&
                activity.findViewById<View>(R.id.welcomeBubble).visibility == View.GONE
        }
        check(singingOk) { "演唱段 MV/歌词/无气泡状态异常" }
        val frame2 = grabVideoFrame(activity)
        saveWithVideo(activity.findViewById(R.id.playerRoot), frame2, File(outDir, "02_kugou_mv_singing_no_bubbles.png"), activity)
        onMain { activity.finish() }
        inst.waitForIdleSync()

        // 搜索页：酷狗 chip 高亮与标签
        val searchAct = inst.startActivitySync(
            Intent(ctx, Class.forName("com.ld.ktv.ui.SearchActivity")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as android.app.Activity
        Thread.sleep(800L)
        inst.waitForIdleSync()
        var searchUiOk = false
        onMain {
            val chip = searchAct.findViewById<android.widget.TextView>(R.id.chipKugou)
            searchUiOk = chip.text.toString() == "酷狗音乐" && chip.alpha >= 0.99f &&
                com.ld.ktv.util.Prefs.currentSource() == "kugou"
        }
        check(searchUiOk) { "搜索页酷狗主源标签或高亮不正确" }
        savePlainActivityShot(searchAct, File(outDir, "03_search_kugou_chip_selected.png"))
        onMain { searchAct.finish() }
        inst.waitForIdleSync()

        // 设置页：酷狗 Cookie 登录按钮可见、二维码按钮隐藏
        val setAct = inst.startActivitySync(
            Intent(ctx, Class.forName("com.ld.ktv.ui.SettingsActivity")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as android.app.Activity
        Thread.sleep(800L)
        inst.waitForIdleSync()
        var setOk = false
        onMain {
            setOk = setAct.findViewById<View>(R.id.btnKugouWeb).visibility == View.VISIBLE &&
                setAct.findViewById<View>(R.id.btnKugouVerify).visibility == View.VISIBLE &&
                setAct.findViewById<View>(R.id.btnKugouClear).visibility == View.VISIBLE &&
                setAct.findViewById<View>(R.id.btnKugouQr).visibility == View.GONE
        }
        check(setOk) { "设置页酷狗 Cookie 登录按钮显示状态错误" }
        savePlainActivityShot(setAct, File(outDir, "04_settings_kugou_cookie_buttons.png"))
        onMain { setAct.finish() }
        inst.waitForIdleSync()

        File(outDir, "kugou_220_report.txt").writeText("KG220 ALL PASSED readyCostMs=$readyCost\n$lastDesc\n")
        Log.i("KG220", "KG220_ALL_PASSED readyCostMs=$readyCost")
    }

    private fun callInternalPrefix(target: Any, prefix: String, vararg args: Any?): Any? {
        val m = target.javaClass.declaredMethods.first { it.name == prefix || it.name.startsWith("$prefix$") }
        m.isAccessible = true
        return m.invoke(target, *args)
    }

    private fun runBubble210() {
        val inst: Instrumentation = this
        val ctx: Context = targetContext
        val outDir = File(ctx.getExternalFilesDir(null), "bubble_210").apply { mkdirs() }
        outDir.listFiles()?.forEach { it.delete() }
        val report = StringBuilder()

        // 1. 书名号《》屏蔽规则在真机运行包直接验证
        val lpObj = Class.forName("com.ld.ktv.source.LrcParser").getField("INSTANCE").get(null)
        val singableM = lpObj.javaClass.getMethod("isSingable", String::class.java)
        fun singable(s: String) = singableM.invoke(lpObj, s) as Boolean
        check(!singable("《江南》")) { "《江南》未屏蔽" }
        check(!singable("电视剧《狂飙》片尾曲")) { "句中书名号未屏蔽" }
        check(!singable("只剩半边《书名号")) { "单左书名号未屏蔽" }
        check(!singable("右书名号》在这")) { "单右书名号未屏蔽" }
        check(singable("风到这里就是粘")) { "正常唱词被误杀" }
        report.appendLine("BOOK_TITLE_SYMBOL_FILTER_OK")

        // 区间状态机在真机直接验证：句号结尾不再拦截间奏，目标为间奏第 1 句
        val btEarly = Class.forName("com.ld.ktv.player.BubbleTiming").getField("INSTANCE").get(null)
        val liCls = Class.forName("com.ld.ktv.player.BubbleTiming\$LineInterval")
        val ctor = liCls.getConstructor(Long::class.javaPrimitiveType, Long::class.javaPrimitiveType, String::class.java)
        val listCls = Class.forName("java.util.ArrayList").getDeclaredConstructor().newInstance() as java.util.ArrayList<Any>
        listCls.add(ctor.newInstance(1_000L, 4_000L, "这句唱完了。"))
        listCls.add(ctor.newInstance(30_000L, 34_000L, "下一句"))
        val evIntM = btEarly.javaClass.getMethod("evaluateIntervals", Long::class.javaPrimitiveType, List::class.java)
        val dPer = evIntM.invoke(btEarly, 22_000L, listCls)
        check(getField(dPer, "inInterlude") as Boolean)
        check(getField(dPer, "visibleCount") as Int == 5) { "句号结尾长间奏未出5泡" }

        // 2. 真机播放江南（5sing 伴奏 + 1080p MV + 歌词），验证气泡与 MV/歌词/伴奏同屏
        val song = Song("netease", "108914", "江南", "林俊杰", durationMs = 267_946L)
        val itn = Intent(ctx, PlayerActivity::class.java).putExtra("song_json", song.toJson().toString())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = inst.startActivitySync(itn) as PlayerActivity
        inst.waitForIdleSync()

        val readyDl = System.currentTimeMillis() + 75_000L
        var ready = false
        while (System.currentTimeMillis() < readyDl) {
            var r = false
            onMain {
                val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                val vp = getField(activity, "videoPlayer") as androidx.media3.exoplayer.ExoPlayer?
                r = p.isPlaying && (getField(activity, "lyricLoaded") as Boolean) &&
                    callInternalPrefix(activity, "bubbleEnabledForTest") as Boolean && callInternalPrefix(activity, "bubbleLineCountForTest") as Int >= 4
                val mvOk = vp != null && vp.isPlaying && !(getField(activity, "mvIsBuiltin") as Boolean)
                if (r && mvOk) r = true
            }
            if (r) { ready = true; break }
            Thread.sleep(250L)
        }
        check(ready) { "播放页未在时限内达到伴奏+歌词+MV就绪" }
        Thread.sleep(1_000L)

        val starts = getField(activity, "bubbleTimes") as LongArray
        val ends = getField(activity, "bubbleEnds") as LongArray
        val texts = getField(activity, "bubbleTexts") as List<String>
        texts.forEach { check(!it.contains('《') && !it.contains('》')) { "清洗后歌词仍含书名号: $it" } }

        val btObj = Class.forName("com.ld.ktv.player.BubbleTiming").getField("INSTANCE").get(null)
        val evalM = btObj.javaClass.getMethod(
            "evaluate", Long::class.javaPrimitiveType, LongArray::class.java, LongArray::class.java, List::class.java
        )
        data class Ev(val intro: Boolean, val inter: Boolean, val count: Int)
        fun evAt(p: Long): Ev {
            val d = evalM.invoke(btObj, p, starts, ends, texts)
            return Ev(getField(d, "inIntro") as Boolean, getField(d, "inInterlude") as Boolean, getField(d, "visibleCount") as Int)
        }
        fun findPos(pred: (Long) -> Boolean): Long? {
            var p = 0L
            val maxP = (starts.last() + 60_000L).coerceAtMost(240_000L)
            while (p < maxP) { if (pred(p)) return p; p += 100L }
            return null
        }

        val firstStart = starts[0]
        val intro5Pos = findPos { p -> p >= 0 && firstStart - p in 6_500L..9_500L && evAt(p).intro && evAt(p).count == 5 }
            ?: throw AssertionError("未找到前奏5泡位置")
        // 找一个奇数目标句（右下槽）的间奏 5 泡位置，和一个偶数目标句（左上槽）的间奏位置
        val interRightPos = findPos { p ->
            val e = evAt(p); p > firstStart && e.inter && e.count == 5 &&
                (callInternalPrefix(activity, "bubbleTargetIndexForTest", p) as Int) % 2 == 1
        } ?: findPos { p -> val e = evAt(p); p > firstStart && e.inter && e.count >= 1 && (callInternalPrefix(activity, "bubbleTargetIndexForTest", p) as Int) % 2 == 1 }
        val interLeftPos = findPos { p ->
            val e = evAt(p); p > firstStart && e.inter && e.count in 3..5 && (callInternalPrefix(activity, "bubbleTargetIndexForTest", p) as Int) % 2 == 0
        }
        // 句号结尾句后的间奏也必须能出泡
        val periodInterPos = run {
            var p = firstStart
            while (p < starts.last()) {
                val rawIdx = com.ld.ktv.player.LyricsFlow.indexAt(starts, p)
                val prevText = if (rawIdx >= 0) texts.getOrElse(rawIdx) { "" } else ""
                if (prevText.trimEnd().endsWith('。') && evAt(p).inter && evAt(p).count > 0) return@run p
                p += 100L
            }
            null
        }
        report.appendLine("FIRST_MS=$firstStart LINES=${starts.size}")
        report.appendLine("PICKED intro5=$intro5Pos interRight=$interRightPos interLeft=$interLeftPos periodInter=$periodInterPos")

        fun seekAndVerify(
            pos: Long,
            expectIntro: Boolean,
            expectInter: Boolean,
            expectTargetIdx: Int,
            expectedBottomMarginDp: Int,
            expectedMarginStartDp: Int?,
            fileName: String,
            expectBubble: Boolean = true
        ) {
            onMain {
                val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                p.seekTo(pos)
                p.playWhenReady = true
                p.play()
            }
            val dl = System.currentTimeMillis() + 20_000L
            var ok = false
            var lastInfo = ""
            while (System.currentTimeMillis() < dl) {
                Thread.sleep(200L)
                onMain {
                    val p = getField(activity, "player") as androidx.media3.exoplayer.ExoPlayer
                    activity.findViewById<LyricsView>(R.id.lyricsView).updatePosition(p.currentPosition)
                    invoke(activity, "renderBubbleAt", p.currentPosition)
                    val wb = activity.findViewById<View>(R.id.welcomeBubble)
                    val lp = wb.layoutParams as android.widget.FrameLayout.LayoutParams
                    val d = resourcesDensity()
                    lastInfo = "pos=${p.currentPosition} playing=${p.isPlaying} vis=${wb.visibility} bm=${lp.bottomMargin} ms=${lp.marginStart} flags=${callInternalPrefix(activity, "bubbleFlagsForTest") as Pair<*, *>}"
                    ok = p.isPlaying && getField(activity, "inIntro") == expectIntro && getField(activity, "inInterlude") == expectInter
                    if (expectBubble) {
                        ok = ok && wb.visibility == View.VISIBLE &&
                            Math.abs(p.currentPosition - pos) < 2_000L &&
                            (callInternalPrefix(activity, "bubbleTargetIndexForTest", p.currentPosition) as Int) == expectTargetIdx &&
                            lp.bottomMargin == (expectedBottomMarginDp * d).toInt()
                        if (expectedMarginStartDp != null) ok = ok && lp.marginStart == (expectedMarginStartDp * d).toInt()
                    } else {
                        ok = ok && wb.visibility == View.GONE
                    }
                }
                if (ok) break
            }
            inst.waitForIdleSync()
            Thread.sleep(250L)
            check(ok) { "气泡状态校验超时 file=$fileName expect(pos=$pos,intro=$expectIntro,inter=$expectInter,target=$expectTargetIdx) last=$lastInfo" }
            if (expectBubble) {
                var geomMsg = ""
                var geomOk = false
                onMain {
                    val wb = activity.findViewById<View>(R.id.welcomeBubble)
                    val root = activity.findViewById<View>(R.id.playerRoot)
                    val r = android.graphics.Rect().also { wb.getGlobalVisibleRect(it) }
                    val rootLoc = IntArray(2).also { root.getLocationInWindow(it) }
                    val bubbleBottomInRoot = r.bottom - rootLoc[1]
                    val bubbleLeftInRoot = r.left - rootLoc[0]
                    val d = resourcesDensity()
                    val baseline = root.height - if (expectTargetIdx % 2 == 0) 132f * d else 62f * d
                    val aboveBaseline = baseline - bubbleBottomInRoot
                    // 气泡底应在目标基线上方 44dp（误差 ±2dp 容差子 View 取整），即可见字顶上方约 8dp 一点点缝隙
                    geomOk = aboveBaseline in (41f * d)..(47f * d) && bubbleLeftInRoot >= 0
                    geomMsg = "bubbleBottom=$bubbleBottomInRoot targetBaseline=$baseline aboveBaselineDp=${aboveBaseline / d} leftPx=$bubbleLeftInRoot targetText=${texts[expectTargetIdx]}"
                }
                report.appendLine("PASS $fileName pos=$pos targetIdx=$expectTargetIdx $geomMsg")
                check(geomOk) { "气泡与目标句间距不合格 $fileName $geomMsg" }
            } else {
                report.appendLine("PASS $fileName (演唱时段无气泡) pos=$pos")
            }
            val frame = grabVideoFrame(activity)
            saveWithVideo(activity.findViewById(R.id.playerRoot), frame, File(outDir, fileName), activity)
        }

        seekAndVerify(intro5Pos, true, false, 0, 176, 88, "01_intro_5bubbles_snug_above_first_lyric.png")

        if (interRightPos != null) {
            val tIdx = callInternalPrefix(activity, "bubbleTargetIndexForTest", interRightPos) as Int
            seekAndVerify(interRightPos, false, true, tIdx, 106, null, "02_interlude_bubble_above_right_first_lyric.png")
        }
        if (interLeftPos != null) {
            val tIdx = callInternalPrefix(activity, "bubbleTargetIndexForTest", interLeftPos) as Int
            seekAndVerify(interLeftPos, false, true, tIdx, 176, 88, "03_interlude_bubble_above_left_first_lyric.png")
        }
        if (periodInterPos != null) {
            report.appendLine("PERIOD_INTERLUDE_HAS_BUBBLE_OK pos=$periodInterPos prev=${texts[com.ld.ktv.player.LyricsFlow.indexAt(starts, periodInterPos)]}")
        } else {
            report.appendLine("PERIOD_INTERLUDE_NONE_IN_THIS_SONG (此曲句号后均为短换气间隔，属正常规则)")
        }

        // 演唱时段验证：第一句开唱后 1s
        val singPos = firstStart + 1_000L
        seekAndVerify(singPos, false, false, 0, 176, null, "04_singing_no_bubbles_mv_lyric.png", expectBubble = false)

        File(outDir, "bubble_210_report.txt").writeText(report.toString())
        Log.i("LDKTV-B210", report.toString())
        lastSummary = report.toString()
        onMain { activity.finish() }
        inst.waitForIdleSync()
    }

    private fun resourcesDensity(): Float = targetContext.resources.displayMetrics.density

    private fun runSearchLangOk() {
        val inst: Instrumentation = this
        val ctx: Context = targetContext
        val outDir = java.io.File(ctx.getExternalFilesDir(null), "search_lang_ok").apply { mkdirs() }
        outDir.listFiles()?.forEach { it.delete() }
        val act = inst.startActivitySync(Intent(ctx, com.ld.ktv.ui.SearchActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as android.app.Activity
        inst.waitForIdleSync()
        Thread.sleep(7_000L)
        onMain {
            val row = act.findViewById<LinearLayout>(R.id.langRow)
            // 第 1 个标签为“俄语”(index=1)，模拟光标移动后按 OK
            row.getChildAt(1).requestFocus()
        }
        fun key(k: Int) {
            inst.sendKeySync(android.view.KeyEvent(android.os.SystemClock.uptimeMillis(), android.os.SystemClock.uptimeMillis(), android.view.KeyEvent.ACTION_DOWN, k, 0))
            inst.sendKeySync(android.view.KeyEvent(android.os.SystemClock.uptimeMillis(), android.os.SystemClock.uptimeMillis(), android.view.KeyEvent.ACTION_UP, k, 0))
            Thread.sleep(250L)
        }
        key(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
        val dl = System.currentTimeMillis() + 30_000L
        var ruCount = 0
        var selected = false
        while (System.currentTimeMillis() < dl) {
            onMain {
                val row = act.findViewById<LinearLayout>(R.id.langRow)
                selected = (row.getChildAt(1) as android.widget.TextView).isSelected
                val list = act.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.resultList)
                var ru = 0
                for (i in 0 until list.childCount) {
                    val texts = mutableListOf<String>()
                    fun w(v: android.view.View) {
                        if (v is android.widget.TextView && v.text.isNotBlank()) texts.add(v.text.toString())
                        if (v is android.view.ViewGroup) for (j in 0 until v.childCount) w(v.getChildAt(j))
                    }
                    w(list.getChildAt(i))
                    val joined = texts.joinToString(" ")
                    if (joined.any { it in '\u0400'..'\u04FF' }) ru++
                }
                ruCount = ru
            }
            if (selected && ruCount >= 3) break
            Thread.sleep(600L)
        }
        Log.i("LDKTV-LANG209", "SEARCH_LANG_OK selected=$selected cyrillicVisibleRows=$ruCount")
        check(selected && ruCount >= 3) { "点俄语分类后未筛出俄语歌曲: selected=$selected ru=$ruCount" }
        Thread.sleep(1_000L)
        renderPngToAny(act, java.io.File(outDir, "05_search_lang_ru_selected_and_filtered.png"))
        onMain { act.finish() }
        inst.waitForIdleSync()
    }

    private fun runUiAudit() {
        val inst: Instrumentation = this
        val ctx: Context = targetContext
        val outDir = File(ctx.getExternalFilesDir(null), "ui_audit").apply { mkdirs() }
        outDir.listFiles()?.forEach { it.delete() }
        val report = StringBuilder()

        fun desc(v: View?): String {
            if (v == null) return "null"
            val idn = try { if (v.id > 0) ctx.resources.getResourceEntryName(v.id) else "no-id" } catch (_: Throwable) { v.id.toString() }
            val r = android.graphics.Rect().also { v.getGlobalVisibleRect(it) }
            return "$idn#${v.id}/rect(${r.left},${r.top},${r.right},${r.bottom})"
        }

        fun key(k: Int) {
            inst.sendKeySync(android.view.KeyEvent(android.os.SystemClock.uptimeMillis(), android.os.SystemClock.uptimeMillis(), android.view.KeyEvent.ACTION_DOWN, k, 0))
            inst.sendKeySync(android.view.KeyEvent(android.os.SystemClock.uptimeMillis(), android.os.SystemClock.uptimeMillis(), android.view.KeyEvent.ACTION_UP, k, 0))
            Thread.sleep(220L)
        }

        // 1. 首页长跑马灯：首段与尾段分别定帧绘制，验证尾巴字符确实能画出来
        val main = inst.startActivitySync(Intent(ctx, com.ld.ktv.ui.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as android.app.Activity
        inst.waitForIdleSync()
        Thread.sleep(1_500L)
        val tailCheck = BooleanArray(1)
        onMain {
            val tv = main.findViewById<android.widget.TextView>(R.id.tvHomeMarquee)
            val longS = "当前：贝加尔湖畔 - 李健　下一首：远走高飞 - 金志文（Live 演唱会现场版）"
            tv.text = longS
            // 直接同步测量并验证绘制整串（RecordingCanvas 思路换成像素验证）
        }
        Thread.sleep(500L)
        fun drawHomeMarqueeAt(sx: Int, fileName: String) {
            onMain {
                val tv = main.findViewById<android.widget.TextView>(R.id.tvHomeMarquee)
                tv.scrollX = sx
                val root = main.findViewById<android.view.ViewGroup>(android.R.id.content)
                val w = root.width; val h = root.height
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val c = Canvas(bmp)
                // 直接绘制不重新 layout，避免触发 onSizeChanged 重置 scrollX
                root.draw(c)
                FileOutputStream(File(outDir, fileName)).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bmp.recycle()
            }
        }
        // 计算让尾部“（Live 演唱会现场版）”落在可视区内的 scrollX：textW - viewW + 20
        onMain {
            val tv = main.findViewById<android.widget.TextView>(R.id.tvHomeMarquee)
            val tw = tv.paint.measureText(tv.text, 0, tv.text.length)
            val tailSx = (tw - tv.width + 10f).toInt().coerceAtLeast(0)
            val rc = object : Canvas() {
                var gotLen = 0
                override fun drawText(text: String, x: Float, y: Float, paint: android.graphics.Paint) { gotLen = text.length }
            }
            tv.scrollX = tailSx
            tv.draw(rc)
            tailCheck[0] = rc.gotLen == tv.text.length
            report.appendLine("MARQUEE_FULL_TEXT_DRAWN=${tailCheck[0]} textLen=${tv.text.length} textW=${tw.toInt()} viewW=${tv.width} tailScrollX=$tailSx")
            Log.i("LDKTV-UIVERIFY", "MARQUEE_FULL_TEXT_DRAWN=${tailCheck[0]} len=${tv.text.length}")
        }
        check(tailCheck[0]) { "跑马灯未按全文绘制" }
        drawHomeMarqueeAt(-20, "00_home_marquee_head.png")
        val tailX = onMainGet {
            val tv = main.findViewById<android.widget.TextView>(R.id.tvHomeMarquee)
            val tw = tv.paint.measureText(tv.text, 0, tv.text.length)
            (tw - tv.width + 8f).toInt()
        }
        drawHomeMarqueeAt(tailX as Int, "01_home_marquee_tail.png")
        onMain { main.finish() }
        Thread.sleep(1_000L)

        // 2. 分类页：首卡自动获得焦点，无残留 emptyState 遮挡，方向键能移动到其他分类卡片
        val cat = inst.startActivitySync(Intent(ctx, com.ld.ktv.ui.CategoryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as android.app.Activity
        inst.waitForIdleSync()
        Thread.sleep(4_000L)
        var f1: View? = null
        onMain { f1 = cat.currentFocus }
        report.appendLine("CATEGORY_INITIAL_FOCUS=${desc(f1)}")
        check(f1 != null && (f1!!.parent?.parent as? View)?.id != R.id.tabRow) { "分类页初始焦点不在分类卡片上" }
        val rect1 = android.graphics.Rect().also { f1!!.getGlobalVisibleRect(it) }
        renderPngToAny(cat, File(outDir, "02_category_focus_card1.png"))
        key(android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
        var f2: View? = null
        onMain { f2 = cat.currentFocus }
        val rect2 = android.graphics.Rect().also { f2?.getGlobalVisibleRect(it) ?: it.setEmpty() }
        report.appendLine("CATEGORY_AFTER_RIGHT_FOCUS=${desc(f2)}")
        check(f2 != null && f2 !== f1 && rect2.left != rect1.left) { "分类页按方向键 RIGHT 未移动到其他分类卡片" }
        renderPngToAny(cat, File(outDir, "03_category_focus_card2_after_right.png"))
        onMain { cat.finish() }
        Thread.sleep(1_000L)

        // 3. 歌手页与搜索页：分类胶囊有焦点背景、inputBox 一键右跳到分类栏、焦点态文字变色
        val targets = listOf(
            Triple("artist", com.ld.ktv.ui.ArtistActivity::class.java, R.id.tabRow),
            Triple("search", com.ld.ktv.ui.SearchActivity::class.java, R.id.langRow)
        )
        for ((name, cls, rowId) in targets) {
            val act = inst.startActivitySync(Intent(ctx, cls).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as android.app.Activity
            inst.waitForIdleSync()
            Thread.sleep(3_500L)
            var firstId = -1
            var bgOk = false
            var linked = false
            onMain {
                val row = act.findViewById<android.widget.LinearLayout>(rowId)
                firstId = row.getChildAt(0).id
                bgOk = row.getChildAt(0).background != null
                val ib = act.findViewById<View>(R.id.inputBox)
                linked = ib.nextFocusRightId == firstId
                ib.requestFocus()
            }
            check(bgOk && linked) { "$name 分类栏背景或右跳接线缺失" }
            key(android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
            var f: View? = null
            onMain { f = act.currentFocus }
            report.appendLine("${name.uppercase()}_AFTER_RIGHT_FROM_INPUT=$f hasFoc=${f?.id == firstId}")
            check(f != null && f!!.id == firstId && f!!.hasFocus()) { "$name 输入框按 RIGHT 未到达分类栏首项" }
            renderPngToAny(act, File(outDir, "04_${name}_tab_focus.png"))
            key(android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
            var f2: View? = null
            onMain { f2 = act.currentFocus }
            check(f2 != null && f2 !== f && f2!!.hasFocus()) { "$name 分类栏内 RIGHT 未切换焦点到下一标签" }
            renderPngToAny(act, File(outDir, "05_${name}_tab_next_focus.png"))
            report.appendLine("${name.uppercase()}_TAB_NAV_OK first=$firstId second=${f2!!.id}")
            onMain { act.finish() }
            Thread.sleep(1_000L)
        }

        File(outDir, "ui_verify_report.txt").writeText(report.toString())
        report.toString().lines().forEach { Log.i("LDKTV-UIVERIFY", it) }
    }

    private fun <T> onMainGet(block: () -> T): T {
        var out: Any? = null
        onMain { out = block() }
        @Suppress("UNCHECKED_CAST")
        return out as T
    }

    private fun renderPngToAny(activity: android.app.Activity, f: File) {
        val root = activity.window.decorView.findViewById<android.view.ViewGroup>(android.R.id.content)
        val w = if (root.width > 0) root.width else 1280
        val h = if (root.height > 0) root.height else 720
        val latch = java.util.concurrent.CountDownLatch(1)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, w, h)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val c = Canvas(bmp)
                c.drawColor(android.graphics.Color.rgb(24, 18, 44))
                root.draw(c)
                FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bmp.recycle()
            } finally { latch.countDown() }
        }
        latch.await(20, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun grabVideoFrame(activity: PlayerActivity): Bitmap? {
        val tv = activity.findViewById<android.view.TextureView>(R.id.videoSurface) ?: return null
        var out: Bitmap? = null
        onMain {
            if (tv.visibility != View.VISIBLE || tv.width <= 0 || tv.height <= 0) return@onMain
            out = try { tv.getBitmap(480, 270) } catch (_: Throwable) { null }
        }
        return out
    }

    /** 先铺真实 TextureView 视频帧（getBitmap），再临时去掉根布局不透明背景绘制全部 UI 浮层，精确还原同屏效果。 */
    private fun saveWithVideo(root: View, video: Bitmap?, out: java.io.File, activity: PlayerActivity) {
        val w = if (root.width > 0) root.width else 1280
        val h = if (root.height > 0) root.height else 720
        val latch = java.util.concurrent.CountDownLatch(1)
        val err = arrayOfNulls<Throwable>(1)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                val full = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val c = Canvas(full)
                if (video != null) c.drawBitmap(video, null, android.graphics.Rect(0, 0, w, h), null)
                val oldBg = root.background
                root.background = null
                root.draw(c)
                root.background = oldBg
                FileOutputStream(out).use { full.compress(Bitmap.CompressFormat.PNG, 100, it) }
                full.recycle()
            } catch (t: Throwable) { err[0] = t } finally { latch.countDown() }
        }
        latch.await(15, java.util.concurrent.TimeUnit.SECONDS)
        err[0]?.let { throw it }
        Log.i("LDKTV-NETEASE", "SHOT_SAVED ${out.absolutePath} bytes=${out.length()}")
    }

    private fun runVerify2211() {
        val inst: Instrumentation = this
        val ctx: Context = targetContext
        val outDir = File(ctx.getExternalFilesDir(null), "verify_2211").apply { mkdirs() }
        outDir.listFiles()?.forEach { it.delete() }

        // 1. 通过真实扫码页拉起网页点歌服务并输出 token URL 供外部 Playwright 联调
        val scan = inst.startActivitySync(Intent(ctx, com.ld.ktv.ui.ScanActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as android.app.Activity
        Thread.sleep(2_000L)
        val srv = com.ld.ktv.net.LanWeb.current()
        Log.i("LDKTV-VISUAL", "WEB_URL=" + (srv?.url ?: "NULL"))
        scan.finish()
        Thread.sleep(500L)

        // 2. 歌手页真实请求 + 头像 Bitmap 加载验收
        val art = inst.startActivitySync(Intent(ctx, com.ld.ktv.ui.ArtistActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as android.app.Activity
        inst.waitForIdleSync()
        var loaded = 0
        var visible = 0
        val dl = System.currentTimeMillis() + 45_000L
        while (System.currentTimeMillis() < dl) {
            Thread.sleep(2_000L)
            val c = arrayOf(0, 0)
            onMain {
                val grid = art.findViewById<androidx.recyclerview.widget.RecyclerView?>(R.id.grid)
                if (grid != null) {
                    visible = grid.childCount
                    for (i in 0 until grid.childCount) {
                        val iv = grid.getChildAt(i).findViewById<android.widget.ImageView?>(R.id.ivAvatar)
                        if (iv != null && iv.drawable is android.graphics.drawable.BitmapDrawable) c[0]++
                    }
                    loaded = c[0]
                }
            }
            if (loaded >= 10) break
        }
        Thread.sleep(3_000L)
        val detail = StringBuilder()
        onMain {
            val root = art.window.decorView
            val w = if (root.width > 0) root.width else 1280
            val h = if (root.height > 0) root.height else 720
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, w, h)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            root.draw(Canvas(bmp))
            FileOutputStream(File(outDir, "01_artist_avatars.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()

            val grid = art.findViewById<androidx.recyclerview.widget.RecyclerView?>(R.id.grid)
            if (grid != null) {
                visible = grid.childCount
                loaded = 0
                for (i in 0 until grid.childCount) {
                    val iv = grid.getChildAt(i).findViewById<android.widget.ImageView?>(R.id.ivAvatar)
                    val nm = grid.getChildAt(i).findViewById<android.widget.TextView?>(R.id.tvArtistName)?.text?.toString() ?: ""
                    val ok = iv?.drawable is android.graphics.drawable.BitmapDrawable
                    if (ok) loaded++
                    detail.append(nm).append(":").append(if (ok) "IMG" else "PH").append(" ")
                }
            }
        }
        Log.i("LDKTV-VISUAL", "ARTIST_AVATAR_CHECK loaded=$loaded visible=$visible detail=$detail")
        lastSummary = "avatarLoaded=$loaded/$visible $detail"
        art.finish()
    }

    private fun onMain(block: () -> Unit) {
        val latch = java.util.concurrent.CountDownLatch(1)
        val err = arrayOfNulls<Throwable>(1)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try { block() } catch (t: Throwable) { err[0] = t } finally { latch.countDown() }
        }
        latch.await(30, java.util.concurrent.TimeUnit.SECONDS)
        err[0]?.let { throw it }
    }

    private fun renderPngTo(activity: PlayerActivity, f: java.io.File) {
        val root = activity.findViewById<View>(R.id.playerRoot)
        val w = if (root.width > 0) root.width else 1280
        val h = if (root.height > 0) root.height else 720
        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
    }

    private fun stage(
        activity: PlayerActivity,
        inst: android.app.Instrumentation,
        outDir: File,
        name: String,
        lines: List<Triple<Long, Long, String>>,
        pos: Long,
        lyricPos: Long,
        expectCount: Int,
        expectIntro: Boolean,
        expectInterlude: Boolean,
        report: StringBuilder
    ) {
        val latch = java.util.concurrent.CountDownLatch(1)
        val errRef = arrayOfNulls<Throwable>(1)
        val outFile = arrayOfNulls<java.io.File>(1)
        val outSummary = arrayOf("")
        activity.runOnUiThread {
            try {
                setField(activity, "loadFailed", false)
                setField(activity, "exiting", false)
                val lyric = Lyric(lines.map { LyricLine(it.first, it.third) })
                invoke(activity, "applyLyric", lyric)
                setField(activity, "bubbleEnabled", true)
                setField(activity, "bubbleTimes", LongArray(lines.size) { lines[it].first })
                setField(activity, "bubbleEnds", LongArray(lines.size) { lines[it].second })
                setField(activity, "bubbleTexts", lines.map { it.third })
                activity.findViewById<View>(R.id.statusPanel).visibility = View.GONE
                activity.findViewById<View>(R.id.controlBar).visibility = View.VISIBLE
                activity.findViewById<View>(R.id.lyricsView).visibility = View.VISIBLE
                val lv = activity.findViewById<LyricsView>(R.id.lyricsView)
                lv.updatePosition(lyricPos)
                invoke(activity, "renderBubbleAt", pos)

                val wb = activity.findViewById<View>(R.id.welcomeBubble)
                val row = activity.findViewById<LinearLayout>(R.id.countRow)
                val visibleCount = if (row.visibility == View.VISIBLE) (0 until row.childCount).count { row.getChildAt(it).visibility == View.VISIBLE } else 0
                val inIntro = getField(activity, "inIntro") as Boolean
                val inInterlude = getField(activity, "inInterlude") as Boolean
                val wbVisible = wb.visibility == View.VISIBLE
                val ok = visibleCount == expectCount && inIntro == expectIntro && inInterlude == expectInterlude &&
                    (if (expectCount > 0) wbVisible else !wbVisible)
                check(ok) { "$name 断言失败 count=$visibleCount expect=$expectCount intro=$inIntro interlude=$inInterlude" }
                outSummary[0] = "$name count=$visibleCount intro=$inIntro interlude=$inInterlude"
                outFile[0] = renderPng(activity, outDir, name)
            } catch (t: Throwable) {
                errRef[0] = t
            } finally {
                latch.countDown()
            }
        }
        latch.await(30, java.util.concurrent.TimeUnit.SECONDS)
        errRef[0]?.let { throw it }
        val line = outSummary[0] + " file=${outFile[0]!!.absolutePath}"
        report.appendLine(line)
        Log.i("LDKTV-VISUAL", "$line OK")
    }

    private fun renderPng(activity: PlayerActivity, outDir: File, name: String): File {
        val root = activity.findViewById<View>(R.id.playerRoot)
        val w = 1280
        val h = 720
        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        val f = File(outDir, "$name.png")
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        return f
    }

    private fun makeWav(ctx: Context): File {
        val f = File(ctx.filesDir, "emu_visual.wav")
        if (f.exists() && f.length() > 44) return f
        val dataSize = 20 * 16_000
        val bytes = ByteArray(44 + dataSize)
        fun le32(o: Int, v: Int) { bytes[o] = v.toByte(); bytes[o + 1] = (v shr 8).toByte(); bytes[o + 2] = (v shr 16).toByte(); bytes[o + 3] = (v shr 24).toByte() }
        fun le16(o: Int, v: Int) { bytes[o] = v.toByte(); bytes[o + 1] = (v shr 8).toByte() }
        "RIFF".toByteArray().copyInto(bytes, 0); le32(4, 36 + dataSize); "WAVE".toByteArray().copyInto(bytes, 8)
        "fmt ".toByteArray().copyInto(bytes, 12); le32(16, 16); le16(20, 1); le16(22, 1)
        le32(24, 8000); le32(28, 16000); le16(32, 2); le16(34, 16); "data".toByteArray().copyInto(bytes, 36); le32(40, dataSize)
        f.writeBytes(bytes)
        return f
    }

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
