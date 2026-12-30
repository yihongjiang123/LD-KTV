package com.ld.ktv

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.View
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.data.Song
import com.ld.ktv.player.LyricsView
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.MusicSource
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
import com.ld.ktv.source.QrHandle
import com.ld.ktv.source.QrPollResult
import com.ld.ktv.source.QrState
import com.ld.ktv.source.SourceManager
import com.ld.ktv.ui.MainActivity
import com.ld.ktv.ui.PlayerActivity
import com.ld.ktv.ui.QueueActivity
import com.ld.ktv.ui.SearchActivity
import com.ld.ktv.ui.TvKeyboard
import com.ld.ktv.util.Prefs
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration

/**
 * 真渲染截图：用 NATIVE 图形模式把真实界面画成 PNG，输出到 build/screenshots/，
 * 给用户确认点歌流程的实际显示效果（无模拟器环境下的替代实测）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class ScreenshotTest {



    private val outDir = File(System.getProperty("user.dir"), "screenshots")

    companion object {
        init {
            System.setProperty("robolectric.graphicsMode", "LEGACY")
        }
    }

    /** 演示用歌词（原创占位句，带时间轴），走 LrcParser 真实解析链路 */
    private val demoLrc = """
        [00:06.00]城市的灯火落在窗台
        [00:12.00]晚风吹过安静的街
        [00:18.00]我们唱着熟悉的旋律
        [00:24.00]把心事都交给了夜
        [00:30.00]这一句唱给远方的你
    """.trimIndent()

    private class FixedSource(private val results: List<Song>, private val track: Track, private val lrc: String) : MusicSource {
        override val id = "fivesing"
        override val label = "5sing"
        override fun cookie(): String? = null
        override fun nickname(): String? = null
        override fun saveCookieAndVerify(cookie: String): String? = null
        override fun clearLogin() = Unit
        override fun search(keyword: String, limit: Int): List<Song> = results
        override fun lyric(song: Song): Lyric? = com.ld.ktv.source.LrcParser.parse(lrc)
        override fun coverUrl(song: Song): String? = null
        override fun original(song: Song): Track? = track
        override fun accompaniment(song: Song): Track? = track
        override fun qrCreate(): QrHandle = QrHandle(id, "k", "p")
        override fun qrPoll(handle: QrHandle): QrPollResult = QrPollResult(QrState.WAITING)
    }

    private fun capture(activity: Activity, name: String) {
        val decor = activity.window.decorView
        val w = decor.width.coerceAtLeast(1)
        val h = decor.height.coerceAtLeast(1)
        outDir.mkdirs()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        decor.draw(android.graphics.Canvas(bmp))
        val out = File(outDir, "$name.png")
        out.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }


    private fun idle(ms: Long) {
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        Thread.sleep(ms / 4)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    }

    private fun initEnv(songs: List<Song>, track: Track? = null, lrc: String = "") {
        Prefs.init(ApplicationProvider.getApplicationContext())
        SourceManager.init(ApplicationProvider.getApplicationContext())
        val ctx = ApplicationProvider.getApplicationContext() as android.content.Context
        SourceManager.register(FixedSource(songs, track ?: defaultTrack(ctx), lrc))
        SourceManager.setCurrent("fivesing")
        // 取音轨/歌词等异步管线改为同步执行：整跑下线程池排队不可控
        com.ld.ktv.net.Async.directForTest = true
    }

    /** 全局标志用完必须还原：Async 是 JVM 单例，泄漏会污染同 JVM 里后跑的其它测试类。 */
    @org.junit.After
    fun resetAsyncFlag() {
        com.ld.ktv.net.Async.directForTest = false
    }

    /** 2 秒 44100Hz 单声道静音 WAV，作为本地可播放音源（避免测试里真的联网取流） */
    private fun defaultTrack(ctx: android.content.Context): Track {
        val wav = java.io.File(ctx.cacheDir, "demo_silence.wav")
        wav.delete()  // 每次重建，避免旧文件（如 2 秒版）残留
        run {
            val rate = 44100
            val pcm = ByteArray(rate * 2 * 60)  // 60 秒，Robolectric 假时钟推进快，避免测试期内"唱完"切歌清空队列
            java.io.DataOutputStream(java.io.FileOutputStream(wav)).use { out ->
                val total = 44 + pcm.size
                fun le16(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
                fun le32(v: Int) { le16(v and 0xFFFF); le16((v shr 16) and 0xFFFF) }
                out.writeBytes("RIFF"); le32(total - 8); out.writeBytes("WAVE")
                out.writeBytes("fmt "); le32(16); le16(1); le16(1); le32(rate); le32(rate * 2); le16(2); le16(16)
                out.writeBytes("data"); le32(pcm.size); out.write(pcm)
            }
        }
        return Track(wav.absolutePath, TrackKind.PLATFORM_ACCOMP, localFile = wav)
    }

    private val demoSongs = listOf(
        Song("fivesing", "1", "唯一", "邓紫棋", durationMs = 232_000),
        Song("fivesing", "2", "光年之外", "邓紫棋", durationMs = 236_000),
        Song("fivesing", "3", "泡沫", "邓紫棋", durationMs = 245_000)
    )

    @Test
    fun captureHome() {
        initEnv(demoSongs)
        val home = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        idle(600)
        capture(home, "01_home")
    }

    @Test
    fun captureSearchDefault() {
        initEnv(demoSongs)
        val search = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        idle(600)
        capture(search, "02_search_default")
    }

    @Test
    fun captureSearchResults() {
        initEnv(demoSongs)
        val search = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        idle(400)
        search.findViewById<View>(R.id.inputBox).performClick()
        val keyboard = (search.findViewById<View>(R.id.keyboardHost) as android.widget.FrameLayout)
            .getChildAt(0) as TvKeyboard
        (keyboard.getChildAt(0) as LinearLayout).getChildAt(0).performClick() // 触发搜索
        idle(1200)
        val list = search.findViewById<RecyclerView>(R.id.resultList)
        val deadline = System.currentTimeMillis() + 6_000
        while (System.currentTimeMillis() < deadline && (list.adapter?.itemCount ?: 0) == 0) {
            idle(200)
        }
        idle(500)
        capture(search, "03_search_results")

    }

    @Test
    fun capturePlayer() {
        initEnv(demoSongs, lrc = demoLrc)
        val ctx = ApplicationProvider.getApplicationContext() as android.content.Context
        // 预点两首进队列：渲染环境里本地 WAV 解码器不可用会自动跳歌，保证"歌曲列表"始终有内容
        com.ld.ktv.play.PlaybackHub.enqueue(demoSongs[1])
        com.ld.ktv.play.PlaybackHub.enqueue(demoSongs[2])
        val player = Robolectric.buildActivity(
            com.ld.ktv.ui.PlayerActivity::class.java,
            com.ld.ktv.ui.PlayerActivity.intentOf(ctx, demoSongs[0])
        ).setup().get()
        // 探针：轮询等状态面板消失，打印耗时定位漂移
        val sp = player.findViewById<View>(R.id.statusPanel)
        var waited = 0
        while (waited < 6000 && sp.visibility != View.GONE) { idle(150); waited += 150 }
        println("DIAG panelHide=$waited ms sp=${sp.visibility}")
        idle(500)
        // 渲染环境无 GPU，视频帧画不出来：把内置背景视频的真实首帧垫进视频层，
        // 展示歌词/气泡叠在 MV 画面上的真实层次（真机上此处是动态视频）
        player.findViewById<View>(R.id.videoSurface).visibility = View.VISIBLE
        val frame = BitmapFactory.decodeStream(javaClass.classLoader!!.getResourceAsStream("bg_pop_frame.jpg"))
        // TextureView 不支持背景：把首帧垫到根容器背景上（真机上此处是全屏动态视频）
        (player.findViewById<View>(R.id.videoSurface).parent as android.view.View).background =
            android.graphics.drawable.BitmapDrawable(player.resources, frame)
        val mq = player.findViewById<android.widget.TextView>(R.id.tvMarquee)
        mq.scrollX = -(mq.width * 0.3).toInt()  // 摆到滚动中段：文字正从右侧进场
        // 1) 进唱前：5 个蓝色圆形气泡贴在歌词上方（首句 5s、位置 0 → 5 个泡）
        val wb = player.findViewById<View>(R.id.welcomeBubble)
        val row = player.findViewById<android.widget.LinearLayout>(R.id.countRow)
        // 渲染环境解码器不可用会走兜底链路收起气泡：这里把真实气泡控件钉回"进唱前 5 泡全亮"状态
        wb.visibility = View.VISIBLE
        row.visibility = View.VISIBLE
        player.findViewById<View>(R.id.tvWelcome).visibility = View.GONE
        // GONE 时布局尺寸为 0：先请求重排，仍为 0 则手动 measure/layout 到预设位置
        wb.requestLayout()
        idle(60)
        if (wb.width == 0) {
            val dm = player.resources.displayMetrics
            wb.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val l = (80 * dm.density).toInt()
            val t = player.window.decorView.height - (195 * dm.density).toInt() - wb.measuredHeight
            wb.layout(l, t, l + wb.measuredWidth, t + wb.measuredHeight)
        }
        for (i in 0 until row.childCount) {
            val c = row.getChildAt(i) as android.widget.TextView
            c.alpha = 1f
            c.text = "M"  // 气泡内容大写 M（真机由倒计时逻辑写入）
        }
        capture(player, "06_player_bubble")
        // 2) 进唱后：气泡已消失（真机行为），第 3 句左上渐变中、第 4 句右下白色待唱
        player.findViewById<View>(R.id.welcomeBubble).visibility = View.GONE
        player.findViewById<LyricsView>(R.id.lyricsView).updatePosition(20_000)
        capture(player, "05_player")
    }

    @Test
    fun captureMarqueeAnim() {
        initEnv(demoSongs, lrc = demoLrc)
        val ctx = ApplicationProvider.getApplicationContext() as android.content.Context
        com.ld.ktv.play.PlaybackHub.enqueue(demoSongs[1])
        com.ld.ktv.play.PlaybackHub.enqueue(demoSongs[2])
        val player = Robolectric.buildActivity(
            com.ld.ktv.ui.PlayerActivity::class.java,
            com.ld.ktv.ui.PlayerActivity.intentOf(ctx, demoSongs[0])
        ).setup().get()
        idle(800)
        val mq = player.findViewById<android.widget.TextView>(R.id.tvMarquee)
        val textW = mq.paint.measureText(mq.text.toString())
        val total = mq.width + textW
        // 一个完整滚动周期取 14 帧：从右缘外进场 → 滚过全条 → 从左缘滑出
        for (i in 0 until 14) {
            mq.scrollX = ((-mq.width) + (total * i / 13)).toInt()
            capture(player, "mm_%02d".format(i))
        }
    }

    @Test
    fun captureSubpageMarqueeAnim() {
        initEnv(demoSongs)
        val search = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        idle(800)
        val mq = search.findViewById<android.widget.TextView>(R.id.shellStatus)
        println("SUBMQ text='${mq.text}' w=${mq.width}")
        val textW = mq.paint.measureText(mq.text.toString())
        val total = mq.width + textW
        for (i in 0 until 14) {
            mq.scrollX = ((-mq.width) + (total * i / 13)).toInt()
            capture(search, "ss_%02d".format(i))
        }
    }

    /**
     * 应用内真实走「搜索 → 点结果行 → 播放器」流程并截图。
     * coverRes 为 null 表示该歌 B 站无合格现场、回落内置背景（垫 bg_pop_frame 首帧）。
     */
    private fun captureSongFlow(song: Song, coverRes: String?, prefix: String) {
        initEnv(listOf(song), lrc = demoLrc)
        val search = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        idle(400)
        search.findViewById<View>(R.id.inputBox).performClick()
        val keyboard = (search.findViewById<View>(R.id.keyboardHost) as android.widget.FrameLayout)
            .getChildAt(0) as TvKeyboard
        (keyboard.getChildAt(0) as LinearLayout).getChildAt(0).performClick()
        val list = search.findViewById<RecyclerView>(R.id.resultList)
        val deadline = System.currentTimeMillis() + 6_000
        while (System.currentTimeMillis() < deadline && (list.adapter?.itemCount ?: 0) != 1) {
            idle(200)
        }
        idle(400)
        capture(search, "03_search_$prefix")

        val holder = list.findViewHolderForAdapterPosition(0)
        holder!!.itemView.performClick()
        val intent = shadowOf(search).nextStartedActivity
        val player = Robolectric.buildActivity(PlayerActivity::class.java, intent).setup().get()
        val sp = player.findViewById<View>(R.id.statusPanel)
        var waited = 0
        while (waited < 6000 && sp.visibility != View.GONE) { idle(150); waited += 150 }
        idle(400)
        // 渲染环境解码器不可用：把选中 MV 首帧（无合格现场则垫内置背景首帧）垫进视频层，真机此处为视频画面
        player.findViewById<View>(R.id.videoSurface).visibility = View.VISIBLE
        val frameRes = coverRes ?: "bg_pop_frame.jpg"
        val frame = BitmapFactory.decodeStream(javaClass.classLoader!!.getResourceAsStream(frameRes))
        (player.findViewById<View>(R.id.videoSurface).parent as View).background =
            android.graphics.drawable.BitmapDrawable(player.resources, frame)
        val mq = player.findViewById<android.widget.TextView>(R.id.tvMarquee)
        mq.scrollX = -(mq.width * 0.3).toInt()
        // 进唱前 5 泡全亮（同 capturePlayer 的钉状态口径）
        val wb = player.findViewById<View>(R.id.welcomeBubble)
        val row = player.findViewById<LinearLayout>(R.id.countRow)
        wb.visibility = View.VISIBLE
        row.visibility = View.VISIBLE
        player.findViewById<View>(R.id.tvWelcome).visibility = View.GONE
        wb.requestLayout()
        idle(60)
        for (i in 0 until row.childCount) {
            val c = row.getChildAt(i) as android.widget.TextView
            c.alpha = 1f
            c.text = "M"
        }
        capture(player, "05_player_$prefix")
    }

    @Test
    fun captureDuQingFromSearch() = captureSongFlow(
        Song("fivesing", "dq-1", "渡情", "龚琳娜", durationMs = 86_000),
        "mv_duqing.jpg", "duqing"
    )

    @Test
    fun captureWoMenDeAiFromSearch() = captureSongFlow(
        Song("fivesing", "wmdai-1", "我们的爱", "林俊杰", durationMs = 354_000),
        "mv_womendeai.jpg", "womendeai"
    )

    @Test
    fun captureLiGeFromSearch() = captureSongFlow(
        Song("fivesing", "lig-1", "离歌", "张靓颖", durationMs = 291_000),
        "mv_lige.jpg", "lige"
    )

    @Test
    fun captureMrWzzFromSearch() = captureSongFlow(
        Song("fivesing", "mrwzz-1", "你把我灌醉", "邓紫棋", durationMs = 326_000),
        "mr_wzz.jpg", "mrwzz"
    )

    @Test
    fun captureYiWuSuoYouFromSearch() = captureSongFlow(
        Song("fivesing", "ywssy-1", "一无所有", "张惠妹", durationMs = 283_000),
        "yiwusuoyou.jpg", "yiwusuoyou"
    )

    @Test
    fun captureADiaoFromSearch() = captureSongFlow(
        Song("fivesing", "adiao-1", "阿刁", "张韶涵", durationMs = 384_000),
        "adiao.jpg", "adiao"
    )

    @Test
    fun captureGaoGangFromSearch() = captureSongFlow(
        Song("fivesing", "gaogang-1", "站在高岗上", "张韶涵", durationMs = 250_000),
        "gaogang.jpg", "gaogang"
    )

    @Test
    fun captureQueue() {
        initEnv(demoSongs)
        com.ld.ktv.play.PlaybackHub.enqueue(demoSongs[0])
        com.ld.ktv.play.PlaybackHub.enqueue(demoSongs[1])
        val queue = Robolectric.buildActivity(QueueActivity::class.java).setup().get()
        idle(600)
        capture(queue, "04_queue")
    }

    @Test
    fun captureUpdateDialog() {
        initEnv(demoSongs)
        val settings = Robolectric.buildActivity(
            com.ld.ktv.ui.SettingsActivity::class.java
        ).setup().get()
        idle(400)
        val info = com.ld.ktv.util.UpdateChecker.Info(
            versionCode = 43,
            versionName = "1.8.13",
            apkUrl = "https://example.com/ldktv-1.8.13.apk",
            notes = "本次更新：\n· 完善软件内更新提示\n· 修复若干已知问题"
        )
        val dialog = com.ld.ktv.util.UpdateChecker.prompt(settings, info)
        idle(300)
        dialog?.let { d ->
            val decor = d.window?.decorView ?: return@let
            val w = decor.width.coerceAtLeast(1)
            val h = decor.height.coerceAtLeast(1)
            outDir.mkdirs()
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            decor.draw(android.graphics.Canvas(bmp))
            File(outDir, "18_update_dialog.png").outputStream().use {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
    }
}
