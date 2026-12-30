package com.ld.ktv.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import com.ld.ktv.R
import com.ld.ktv.cache.CacheManager
import com.ld.ktv.data.Song
import com.ld.ktv.data.SongStore
import com.ld.ktv.player.ColdSongRematchGate
import com.ld.ktv.player.KugouMv
import com.ld.ktv.player.MVResolver
import com.ld.ktv.net.Async
import com.ld.ktv.net.Http
import com.ld.ktv.net.LanWeb
import com.ld.ktv.player.LyricsView
import com.ld.ktv.player.TrackResolver
import com.ld.ktv.player.LyricsFlow
import com.ld.ktv.player.BubbleTiming
import com.ld.ktv.player.BubblePlacement
import com.ld.ktv.source.SongMatch
import com.ld.ktv.util.DiagLog
import com.ld.ktv.util.ImageLoader
import com.ld.ktv.util.MemoryMonitor
import com.ld.ktv.play.PlaybackError
import com.ld.ktv.play.PlaybackErrors
import com.ld.ktv.play.PlaybackHub
import com.ld.ktv.source.LrcParser
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.SourceManager
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
import com.ld.ktv.util.Qr
import com.ld.ktv.util.Snack
import com.ld.ktv.util.Transitions
import kotlin.math.pow

/**
 * K 歌播放页。四条状态互斥：
 *  - LOADING：只显示"正在准备伴奏/原曲"，歌词区不可见；
 *  - READY：顶部欢迎跑马灯 + 歌词（两句左上右下）+ 底部控制条；
 *  - ERROR：只显示失败标题/原因/操作按钮；
 *  - 无歌词：READY 内部的一种，仅在歌词区左下角显示一行浅灰提示。
 * 另有：右上角扫码点歌二维码（常驻）、开场气泡（即将唱第一句时出现，开唱消失）、
 * 左侧待唱队列浮层（快唱完时出现，10 秒自动消失）。
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PlayerActivity : BaseActivity(), PlaybackHub.Host {

    companion object {
        private const val EXTRA_SONG = "song_json"
        private const val EXTRA_START_POS_MS = "start_pos_ms"
        private const val EXTRA_ACCOMP = "start_accompaniment"
        private const val QUEUE_SHOW_BEFORE_END_MS = 60_000L
        private const val QUEUE_AUTO_HIDE_MS = 10_000L

        /** MV 单档独立预算执行池：不占 Async 主池 3~4 个业务线程，超时即 cancel 对应 OkHttp Call。 */
        private val mvStagePool: java.util.concurrent.ExecutorService by lazy {
            java.util.concurrent.Executors.newCachedThreadPool { r ->
                Thread(r, "mv-stage-${System.nanoTime() % 100000}").apply { isDaemon = true }
            }
        }

        fun intentOf(context: Context, song: Song): Intent =
            intentOf(context, song, -1L, true)

        fun intentOf(context: Context, song: Song, startPosMs: Long, accompaniment: Boolean): Intent =
            Intent(context, PlayerActivity::class.java)
                .putExtra(EXTRA_SONG, song.toJson().toString())
                .putExtra(EXTRA_START_POS_MS, startPosMs)
                .putExtra(EXTRA_ACCOMP, accompaniment)
    }

    private lateinit var song: Song
    private lateinit var player: ExoPlayer
    private lateinit var lyricsView: LyricsView
    private lateinit var controlBar: View
    private lateinit var statusPanel: View
    private lateinit var statusView: TextView
    private lateinit var statusDetail: TextView
    private lateinit var statusActions: View
    private lateinit var btnLogin: TextView
    private lateinit var volumeBar: SeekBar
    private lateinit var tvKey: TextView
    private lateinit var btnSwitchTrack: TextView
    private lateinit var btnPlayPause: TextView
    private lateinit var tvMarquee: TextView
    private lateinit var ivPlayerQr: android.widget.ImageView
    private lateinit var queuePanel: View
    private lateinit var queueRows: android.widget.LinearLayout
    private lateinit var tvQueueTip: TextView
    private lateinit var welcomeBubble: View
    private lateinit var tvWelcome: TextView
    private lateinit var countRow: android.widget.LinearLayout
    private var shownCountDigit = -1
    private lateinit var videoSurface: View
    private lateinit var videoTextureView: android.view.TextureView
    private var videoPlayer: ExoPlayer? = null
    private var videoChainToken = 0
    private var builtinTried = false
    @Volatile private var linkRetryDone = false
    @Volatile private var progressiveTried = false
    private var currentClip: MVResolver.MvClip? = null
    private var kugouClips: List<MVResolver.MvClip> = emptyList()
    private var kugouClipIndex = 0
    private var mvKeyForRequest: String? = null
    private var videoAlignedOnce = false
    private var mvIsBuiltin = false
    private var bubbleEnabled = false
    private var bubbleTimes: LongArray = LongArray(0)
    private var bubbleEnds: LongArray = LongArray(0)
    private var bubbleTexts: List<String> = emptyList()
    private var lastBubbleAudioPos = Long.MIN_VALUE
    private var lastBubbleSig: String = ""
    internal var inIntro = false
        private set
    internal var inInterlude = false
        private set
    private var lastMvSeekWallMs = 0L
    @Volatile private var trackToken = 0
    private var trackTask: Async.TaskHandle? = null
    private var lyricTask: Async.TaskHandle? = null
    private var lyricAlignTask: Async.TaskHandle? = null
    private val sessionRejectedAccKeys = java.util.LinkedHashSet<String>()
    @Volatile private var alignedLyricTrackToken: Int = -1
    private var mvTask: Async.TaskHandle? = null
    private var playerReleased = false

    private val handler = Handler(Looper.getMainLooper())
    private var keyOffset = 0
    private var accompanimentMode = true
    private var lastRequestedAccompaniment = true
    private var endingStarted = false
    private var handingOffToMini = false
    private var coldRematchAttemptedUrl: String? = null
    private var loadFailed = false
    private var exiting = false
    private var ticking = false
    private var syncing = false
    private var lyricLoaded = false
    @Volatile private var lastLyricRefDurMs = 0L
    // 歌词/MV/伴奏三路同启：歌词任务先行提交，后台短暂交接精确音轨参数，避免音轨解析完才起找词造成串行排队
    private var trackReadyLatch = java.util.concurrent.CountDownLatch(0)
    @Volatile private var resolvedTrackForLyric: Track? = null
    @Volatile private var resolvedAudioDurMs: Long = 0L
    private var pendingLyricForTrackToken: Int = -1
    private var currentTrack: Track? = null
    private var fellBackToOriginal = false
    private var cacheRetryDone = false
    private var onlineAudioRetried = false
    private var trackWatchdog: Runnable? = null
    private var audioBufferWatchdog: Runnable? = null
    private var trackSlowFallbackTried = false
    private var audioStallRecoverCount = 0
    private var mgtvLinkRetried = false
    private var mvFallbackDepth = 0
    @Volatile private var mvFirstFrameRendered = false
    private var mvStallWatchdog: Runnable? = null
    private var mvBuiltinRetryRunnable: Runnable? = null
    private var mvBuiltinRetryDone = false
    private var endGuardRunnable: Runnable? = null
    private var endGuardBufStartMs = 0L

    private fun cancelTrackResolveWatchdog() {
        trackWatchdog?.let { handler.removeCallbacks(it) }
        trackWatchdog = null
    }

    private fun cancelAudioBufferWatchdog() {
        audioBufferWatchdog?.let { handler.removeCallbacks(it) }
        audioBufferWatchdog = null
    }

    private fun cancelMvStallWatchdog() {
        mvStallWatchdog?.let { handler.removeCallbacks(it) }
        mvStallWatchdog = null
    }

    private fun cancelMvBuiltinRetry() {
        mvBuiltinRetryRunnable?.let { handler.removeCallbacks(it) }
        mvBuiltinRetryRunnable = null
    }

    private fun cancelEndGuard() {
        endGuardRunnable?.let { handler.removeCallbacks(it) }
        endGuardRunnable = null
        endGuardBufStartMs = 0L
    }

    /**
     * 片尾/长缓冲守护：仅在 STATE_ENDED 触发接歌或公益广告不可靠——当 CDN 拖尾不断流或片尾卡缓冲时，
     * ExoPlayer 可能长期停在 STATE_BUFFERING 永远不到 STATE_ENDED。这里每秒巡检一次：
     * 距片尾 12s 内持续缓冲超 7s 直接按播完处理；中后段持续缓冲超 14s 先自动重取音轨恢复（最多 2 次）。
     */
    private fun startEndGuard() {
        cancelEndGuard()
        val r = object : Runnable {
            override fun run() {
                endGuardRunnable = null
                if (isFinishing || exiting || endingStarted || loadFailed || !::player.isInitialized) return
                if (player.playbackState == Player.STATE_ENDED) {
                    onSongEnded()
                    return
                }
                val now = android.os.SystemClock.elapsedRealtime()
                if (player.playbackState == Player.STATE_BUFFERING && player.playWhenReady) {
                    if (endGuardBufStartMs == 0L) endGuardBufStartMs = now
                    val d = player.duration
                    val pos = player.currentPosition.coerceAtLeast(0L)
                    val nearEnd = d > 0L && d != Long.MIN_VALUE && d - pos <= 12_000L
                    if (nearEnd && now - endGuardBufStartMs >= 7_000L) {
                        DiagLog.w("END_GUARD_ENDED", "片尾缓冲超7s未出STATE_ENDED，按正常播完处理 pos=$pos dur=$d")
                        onSongEnded()
                        return
                    }
                    if (now - endGuardBufStartMs >= 14_000L) {
                        endGuardBufStartMs = now
                        if (audioStallRecoverCount < 2) {
                            audioStallRecoverCount++
                            DiagLog.w("END_GUARD_MID_STALL", "播放中持续缓冲14s，自动重取音轨恢复 pos=$pos count=$audioStallRecoverCount")
                            loadTrack(accompaniment = lastRequestedAccompaniment, seekTo = pos, fromAudioRetry = true)
                            return
                        } else if (nearEnd) {
                            onSongEnded()
                            return
                        }
                    }
                } else {
                    endGuardBufStartMs = 0L
                }
                if (!isFinishing && !exiting && !endingStarted) handler.postDelayed(this, 1_000L)
            }
        }
        endGuardRunnable = r
        handler.postDelayed(r, 1_000L)
    }

    // 开场气泡状态
    private var bubbleShown = false
    private var bubbleShownAtPos = -1L
    private var firstLineMs = -1L
    private var lyricLines: List<com.ld.ktv.source.LyricLine> = emptyList()

    // 待唱队列浮层状态：每首歌只弹一次
    private var queueShownForSong: String? = null
    private var queueHideRunnable: Runnable? = null

    private val hubListener: () -> Unit = { syncFromHub() }

    private var lastPlayTickLogMs = 0L
    private var lastSwitchUptimeMs = 0L
    @Volatile private var lyricBoundTrackKey: String? = null
    private var switchingInProgress = false

    // ---------- 2.2.23 原唱基准校准（开一下原唱再关掉 = 以原唱时间轴校准伴奏与歌词） ----------
    private var tempoCatchUpSpeed = 1f
    @Volatile private var activeVocalCal: VocalCalSession? = null
    private var vocalCalSeq = 0
    private var vocalCalMapTask: Async.TaskHandle? = null
    private var vocalCalOwnerTrackToken: Int = -1
    private var catchUpRunnable: Runnable? = null
    private var catchUpTracker: com.ld.ktv.player.VocalReferenceCalibrator.CatchUpTracker? = null
    private var origPosSamplerRunnable: Runnable? = null

    private class VocalCalSession(
        val id: Int,
        val songIdentity: String,
        val accTrack: Track,
        val accPosAtSwitchMs: Long,
        val origStartPosMs: Long,
        @Volatile var initialMap: com.ld.ktv.player.VocalReferenceCalibrator.TimeMap?,
        @Volatile var map: com.ld.ktv.player.VocalReferenceCalibrator.TimeMap?,
        @Volatile var mapIsMeasured: Boolean = false,
        @Volatile var mapMeasureStarted: Boolean = false,
        @Volatile var refLyric: Lyric? = null,
        @Volatile var refLyricTag: String = "",
        @Volatile var lastOrigPosMs: Long = 0L,
        @Volatile var lastOrigSampleWallMs: Long = 0L,
        @Volatile var origTrackUrl: String? = null,
        @Volatile var closedBackToAccomp: Boolean = false,
        @Volatile var closeOrigPosMs: Long = 0L,
        @Volatile var targetAccPosAtCloseMs: Long = 0L,
        @Volatile var provisionalOffsetAtCloseMs: Long = 0L,
        @Volatile var cancelled: Boolean = false,
        @Volatile var lastPair: Pair<Lyric, String>? = null,
        @Volatile var calibratedAppliedOnce: Boolean = false
    )
    private val lyricAlignExecutor: java.util.concurrent.ExecutorService by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "ldktv-lyric-align").apply { isDaemon = true }
        }
    }
    private var slowResolveRetryCount = 0
    private var resolvedTrackForLyricToken = -1
    private val ticker = object : Runnable {
        override fun run() {
            if (!ticking || exiting || isFinishing || loadFailed || !::player.isInitialized) {
                ticking = false
                return
            }
            val pos = player.currentPosition
            lyricsView.updatePosition(pos)
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (nowMs - lastPlayTickLogMs >= 4_000L) {
                lastPlayTickLogMs = nowMs
                val curL = lyricLines.lastOrNull { it.timeMs <= pos + lyricsView.globalOffsetMs }
                val nextL = lyricLines.firstOrNull { it.timeMs > pos + lyricsView.globalOffsetMs }
                DiagLog.i("PLAY_TICK", "pos=${pos}ms dur=${player.duration}ms playing=${player.isPlaying} kind=${currentTrack?.kind} off=${lyricsView.globalOffsetMs} curIdx=${if (curL != null) lyricLines.indexOf(curL) else -1} curT=${curL?.timeMs} cur=${curL?.text?.take(16).orEmpty()} nextT=${nextL?.timeMs} note=${PlaybackHub.state.note}")
            }
            updateWelcomeBubble()
            maybeShowQueuePanel()
            syncMvToAudio()
            if (ticking && player.isPlaying && !exiting && !isFinishing) {
                handler.postDelayed(this, 66L)
            } else {
                ticking = false
            }
        }
    }

    private fun startTicker() {
        if (ticking || exiting || loadFailed) return
        handler.removeCallbacks(ticker)
        ticking = true
        handler.post(ticker)
    }

    private fun stopTicker() {
        ticking = false
        handler.removeCallbacks(ticker)
    }

    private fun trackSourceIdOf(t: Track?): String =
        t?.sourceId?.takeIf { it.isNotBlank() } ?: t?.lyricHint?.sourceId ?: song.sourceId

    /** MV 画面低频纠偏：最大 20 秒才拉一次，避免反复 seek 造成卡顿；循环背景不纠偏。 */
    private fun syncMvToAudio() {
        if (mvIsBuiltin) return
        val vp = videoPlayer ?: return
        if (!player.isPlaying || !vp.isPlaying || vp.playbackState != Player.STATE_READY || vp.isLoading) return
        val now = System.currentTimeMillis()
        if (now - lastMvSeekWallMs < 20_000L) return
        val audioPos = player.currentPosition
        val dur = vp.duration
        val expected = if (dur > 0L) audioPos % dur else audioPos
        val diff = kotlin.math.abs(vp.currentPosition - expected)
        if (diff in 3_500L..25_000L) {
            lastMvSeekWallMs = now
            runCatching { vp.seekTo(expected) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 完整播放页接管前，先停掉后台小播放引擎，防止双声叠音
        com.ld.ktv.play.MiniPlayerEngine.stopForFullPlayer()
        setContentView(R.layout.activity_player)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        song = Song.fromJson(org.json.JSONObject(intent.getStringExtra(EXTRA_SONG) ?: "{}"))

        lyricsView = findViewById(R.id.lyricsView)
        controlBar = findViewById(R.id.controlBar)
        statusPanel = findViewById(R.id.statusPanel)
        statusView = findViewById(R.id.tvStatus)
        statusDetail = findViewById(R.id.tvStatusDetail)
        statusActions = findViewById(R.id.statusActions)
        btnLogin = findViewById(R.id.btnLogin)
        volumeBar = findViewById(R.id.volumeBar)
        tvKey = findViewById(R.id.tvKey)
        btnSwitchTrack = findViewById(R.id.btnSwitchTrack)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        tvMarquee = findViewById(R.id.tvMarquee)
        ivPlayerQr = findViewById(R.id.ivPlayerQr)
        queuePanel = findViewById(R.id.queuePanel)
        queueRows = findViewById(R.id.queueRows)
        tvQueueTip = findViewById(R.id.tvQueueTip)
        welcomeBubble = findViewById(R.id.welcomeBubble)
        tvWelcome = findViewById(R.id.tvWelcome)
        countRow = findViewById(R.id.countRow)

        SongStore.addRecent(song)

        refreshMarquee()
        setupPlayerQr()

        keyOffset = PlaybackHub.state.key
        accompanimentMode = PlaybackHub.state.accompaniment
        syncing = true
        volumeBar.progress = PlaybackHub.state.volume
        syncing = false

        val audioLoadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(4_000, 20_000, 1_000, 2_000)
            .setTargetBufferBytes(2 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .setBackBuffer(0, false)
            .build()
        player = ExoPlayer.Builder(this)
            .setLoadControl(audioLoadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(audioDataSourceFactory(emptyMap())))
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_READY -> if (!loadFailed) {
                        cancelAudioBufferWatchdog()
                        audioStallRecoverCount = 0
                        showReady()
                        applyKey()
                        val dNow = player.duration
                        if (dNow > 0L && dNow != Long.MIN_VALUE) resolvedAudioDurMs = dNow
                        // 并行歌词任务若仍在跑则不打断；仅在其已结束且尚无词时补一次精确时长重取
                        if (!lyricLoaded && pendingLyricForTrackToken != trackToken && currentTrack != null &&
                            (lastLyricRefDurMs <= 0L || resolvedTrackForLyric == null)
                        ) loadLyric()
                    }
                    Player.STATE_ENDED -> if (!exiting) onSongEnded()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (loadFailed || exiting) return
                btnPlayPause.text = if (isPlaying) "暂停" else "播放"
                videoPlayer?.playWhenReady = isPlaying
                if (PlaybackHub.host === this@PlayerActivity) PlaybackHub.setPlaying(isPlaying)
                // 暂停、重新播放都立即清空气泡并重置区间标记，恢复后由下一拍音频时钟重新识别
                resetBubbleState()
                if (isPlaying) startTicker() else stopTicker()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                // seek 拖动/跳进度/重播统一清泡并复位 inIntro、inInterlude，下一拍重新识别
                if (oldPosition.positionMs != newPosition.positionMs || reason == Player.DISCONTINUITY_REASON_SEEK) {
                    resetBubbleState()
                    // seek 后歌词位置同帧对齐音频，不等下一拍 ticker（弱电视掉帧时也能立即到位）
                    if (::lyricsView.isInitialized) lyricsView.updatePosition(player.currentPosition)
                    // MV 画面层同步跳到伴奏进度（同步主时钟仍是伴奏音频）
                    if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                        videoPlayer?.let { vp ->
                            runCatching {
                                val pos = player.currentPosition.coerceAtLeast(0L)
                                val d = vp.duration
                                vp.seekTo(if (d > 0) pos.coerceAtMost((d - 50L).coerceAtLeast(0L)) else pos)
                            }
                        }
                    }
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                // 本地消人声伴奏播不出来时，自动回落一次原曲，不直接报错
                if (currentTrack?.kind == TrackKind.LOCAL_REMOVED && !fellBackToOriginal) {
                    fellBackToOriginal = true
                    Snack.show(this@PlayerActivity, "伴奏不可用，已切回原曲")
                    fallbackToOriginal()
                    return
                }
                // 本地缓存文件损坏/是错误页时：清掉坏缓存，按在线地址重新取一次，不直接报错
                val cached = currentTrack?.localFile
                if (cached != null && currentTrack?.kind != TrackKind.LOCAL_REMOVED && !cacheRetryDone) {
                    cacheRetryDone = true
                    runCatching { cached.delete() }
                    Snack.show(this@PlayerActivity, "本地缓存损坏，正在重新获取音源")
                    loadTrack(accompaniment = accompanimentMode, seekTo = 0)
                    return
                }
                // 在线 5sing 音频偶发 CDN 慢响应/断连：自动重取一次新地址并回到原位置，仍失败才报错
                if (currentTrack != null && currentTrack?.localFile == null && !onlineAudioRetried) {
                    onlineAudioRetried = true
                    val pos = if (::player.isInitialized) player.currentPosition else 0L
                    DiagLog.w("AUDIO_ONLINE_RETRY", "code=${error.errorCodeName} pos=$pos 自动重取音频地址一次")
                    loadTrack(accompaniment = lastRequestedAccompaniment, seekTo = pos, fromAudioRetry = true)
                    return
                }
                fail(PlaybackErrors.classify(this@PlayerActivity, song.sourceId, error), error)
            }
        })

        // 低配电视同屏方案：在代码层用 TextureView 替换垫底 SurfaceView（activity_player.xml 不动），
        // MV 与歌词/气泡/控制条在同一窗口图层合成，避免部分杂牌电视 ROM 独立 Surface 图层盖住 UI 或丢窗口帧；
        // 全程最多一个视频播放器实例，未拿到流前不占解码器。
        val placeholderSv = findViewById<View>(R.id.videoSurface)
        val rootGroup = findViewById<android.view.ViewGroup>(R.id.playerRoot)
        val idx = rootGroup.indexOfChild(placeholderSv).let { if (it >= 0) it else 0 }
        val lp = placeholderSv.layoutParams
        val ttv = android.view.TextureView(this).apply {
            id = R.id.videoSurface
            layoutParams = lp
            isOpaque = false
        }
        rootGroup.removeView(placeholderSv)
        rootGroup.addView(ttv, idx)
        videoSurface = ttv
        videoTextureView = ttv
        videoSurface.visibility = View.GONE

        volumeBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (syncing) return
                if (::player.isInitialized) player.volume = progress / 100f
                if (PlaybackHub.host === this@PlayerActivity) PlaybackHub.setVolume(progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        findViewById<View>(R.id.btnKeyDown).setOnClickListener { changeKey(-1) }
        findViewById<View>(R.id.btnKeyUp).setOnClickListener { changeKey(1) }
        findViewById<View>(R.id.btnSkipNext).setOnClickListener {
            if (PlaybackHub.skipToNext()) Snack.show(this, "已切到下一首")
            else Snack.show(this, "待唱队列是空的，先点一首吧")
        }
        btnSwitchTrack.setOnClickListener { toggleTrack() }
        btnPlayPause.setOnClickListener { togglePlayPause() }
        findViewById<View>(R.id.btnRetry).setOnClickListener { retry() }
        findViewById<View>(R.id.btnChangeSong).setOnClickListener { finish() }
        findViewById<View>(R.id.btnLeave).setOnClickListener { leave() }
        btnLogin.setOnClickListener { openLogin() }

        refreshSwitchButton()
        applyKey()

        PlaybackHub.host = this
        PlaybackHub.addListener(hubListener)
        val startAccomp = intent.getBooleanExtra(EXTRA_ACCOMP, true)
        val startPosMs = intent.getLongExtra(EXTRA_START_POS_MS, -1L)
        accompanimentMode = startAccomp
        lastRequestedAccompaniment = startAccomp
        refreshSwitchButton()
        hubReport(
            song = song,
            phase = PlaybackHub.Phase.LOADING,
            playing = false,
            accompaniment = startAccomp,
            note = "",
            error = null
        )

        loadTrack(accompaniment = startAccomp, seekTo = if (startPosMs >= 0L) startPosMs else null)

        findViewById<View>(R.id.playerRoot).requestFocus()
    }

    /**
     * 只有「当前活跃的播放页」才有资格改中枢状态。
     * 页面销毁或另一台播放页接管后，残留的异步回调不能再把状态写脏。
     */
    private fun hubReport(
        song: Song? = PlaybackHub.state.song,
        phase: PlaybackHub.Phase = PlaybackHub.state.phase,
        playing: Boolean = PlaybackHub.state.playing,
        accompaniment: Boolean = PlaybackHub.state.accompaniment,
        note: String = PlaybackHub.state.note,
        error: PlaybackError? = PlaybackHub.state.error
    ) {
        if (PlaybackHub.host !== this) return
        PlaybackHub.report(song, phase, playing, accompaniment, note, error)
    }

    // ---------- 四态切换 ----------

    private fun showLoading(text: String) {
        loadFailed = false
        statusPanel.visibility = View.VISIBLE
        statusView.text = text
        statusDetail.visibility = View.GONE
        statusActions.visibility = View.GONE
        // 歌词层在加载态也保持可见：有缓存词直接展示，无缓存词显示轻量提示，不再与 MV/伴奏割裂
        lyricsView.visibility = View.VISIBLE
        controlBar.visibility = View.GONE
        // 加载/过渡状态下顶部跑马灯与二维码仍置顶可见，不被面板盖住
        tvMarquee.bringToFront()
        ivPlayerQr.bringToFront()
        hideWelcomeBubbleNow()
        hideQueuePanelNow()
    }

    private fun showReady() {
        loadFailed = false
        statusPanel.visibility = View.GONE
        lyricsView.visibility = View.VISIBLE
        controlBar.visibility = View.VISIBLE
        if (PlaybackHub.state.phase != PlaybackHub.Phase.READY) {
            hubReport(
                phase = PlaybackHub.Phase.READY,
                playing = player.isPlaying,
                accompaniment = accompanimentMode,
                error = null
            )
        }
    }

    // ---------- 顶部跑马灯 / 扫码二维码 ----------

    /** 顶部欢迎跑马灯：欢迎语 + 正在播放 + 下一首，从右往左滚动，不含歌手。 */
    private fun refreshMarquee() {
        val next = PlaybackHub.queueSnapshot().firstOrNull()?.name ?: "暂无"
        val value = "欢迎来到 LD KTV！正在播放：${song.name}　下一首：$next"
        if (tvMarquee.text?.toString() != value) tvMarquee.text = value
    }

    /** 右上角常驻二维码：手机扫码进入点歌页。 */
    private fun setupPlayerQr() {
        Async.run({
            val server = LanWeb.current() ?: LanWeb.start()
            server?.url
        }) { result ->
            val url = result.getOrNull()
            if (isFinishing || exiting || url == null) return@run
            runCatching {
                ivPlayerQr.setImageBitmap(Qr.bitmap(url, 320))
            }
        }
    }

    // ---------- 开场气泡 ----------

    private fun updateWelcomeBubble() {
        // 1. 可选音源过滤永远放在最开头（默认策略：5sing 伴奏与网易云原曲都开启气泡）
        if (!bubbleEnabled || !::player.isInitialized || loadFailed || exiting) {
            resetBubbleState()
            return
        }
        // 暂停态不显示任何气泡
        if (!player.isPlaying) {
            resetBubbleState()
            return
        }
        val pos = player.currentPosition
        // 保险兜底：若外部 seek 未触发 discontinuity，位置突跳也立即清泡重识别
        if (lastBubbleAudioPos != Long.MIN_VALUE && (pos < lastBubbleAudioPos - 1_000L || pos - lastBubbleAudioPos > 3_000L)) {
            resetBubbleState()
        }
        lastBubbleAudioPos = pos
        renderBubbleAt(pos)
    }

    /** 只依据伴奏音频位置 pos 渲染气泡；MV 时间从不参与歌词或气泡计算。 */
    private fun renderBubbleAt(pos: Long) {
        val d = BubbleTiming.evaluate(pos, bubbleTimes, bubbleEnds, bubbleTexts)
        inIntro = d.inIntro
        inInterlude = d.inInterlude
        applyBubbleVisibleCount(d.visibleCount)
        if (d.visibleCount > 0) positionBubbleAboveUpcomingLine(pos)
        val sig = "${d.reason}:${d.visibleCount}:${d.inIntro}:${d.inInterlude}"
        if (sig != lastBubbleSig) {
            lastBubbleSig = sig
            DiagLog.i(
                "BUBBLE_ZONE",
                "pos=$pos firstMs=${bubbleTimes.firstOrNull() ?: -1L} lines=${bubbleTimes.size} " +
                    "intro=${d.inIntro} interlude=${d.inInterlude} count=${d.visibleCount} why=${d.reason}"
            )
        }
    }

    private val bubbleMeasurePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
    }

    /**
     * 让气泡只贴在「前奏第 1 句 / 间奏后第 1 句」歌词正上方，且与歌词只留一点点上下间距。
     * 不修改 activity_player.xml，运行时按目标句实际槽位（左槽偶数下标 / 右槽奇数下标）设置 Margin。
     */
    private fun positionBubbleAboveUpcomingLine(pos: Long) {
        if (bubbleTimes.isEmpty()) return
        val parentView = welcomeBubble.parent as? View
        val containerW = ((parentView?.width ?: 0).takeIf { it > 0 }
            ?: (lyricsView.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels)).toFloat()
        val density = resources.displayMetrics.density
        val targetIdx = BubblePlacement.targetIndexAt(bubbleTimes, pos)
        val upcomingText = bubbleTexts.getOrElse(targetIdx) { "" }
        val upcomingW = BubblePlacement.fittedTextWidth(upcomingText, containerW, density) { s, size ->
            bubbleMeasurePaint.textSize = size
            bubbleMeasurePaint.measureText(s)
        }
        // 若目标句在右槽，左槽当前显示的是 idx（偶数）；用于避免气泡与左句尾部重叠
        val leftText = if (targetIdx % 2 == 1) {
            val prevIdx = (targetIdx - 1).coerceIn(0, bubbleTimes.lastIndex)
            bubbleTexts.getOrElse(prevIdx) { "" }
        } else upcomingText
        val leftW = BubblePlacement.fittedTextWidth(leftText, containerW, density) { s, size ->
            bubbleMeasurePaint.textSize = size
            bubbleMeasurePaint.measureText(s)
        }
        val p = BubblePlacement.compute(targetIdx, containerW, density, upcomingW, leftW)
        val lp = welcomeBubble.layoutParams as FrameLayout.LayoutParams
        val ms = p.marginStartPx.toInt()
        val bm = p.bottomMarginPx.toInt()
        if (lp.marginStart != ms || lp.bottomMargin != bm) {
            lp.marginStart = ms
            lp.bottomMargin = bm
            welcomeBubble.layoutParams = lp
            if (welcomeBubble.visibility == View.VISIBLE) welcomeBubble.requestLayout()
        }
    }

    internal fun bubbleTargetIndexForTest(pos: Long): Int = BubblePlacement.targetIndexAt(bubbleTimes, pos)

    private fun applyBubbleVisibleCount(count: Int) {
        if (count <= 0) {
            if (welcomeBubble.visibility != View.GONE || shownCountDigit != -1) hideWelcomeBubbleNow()
            return
        }
        welcomeBubble.animate().cancel()
        welcomeBubble.alpha = 1f
        if (tvWelcome.visibility != View.GONE) tvWelcome.visibility = View.GONE
        if (countRow.visibility != View.VISIBLE) countRow.visibility = View.VISIBLE
        if (welcomeBubble.visibility != View.VISIBLE) {
            welcomeBubble.visibility = View.VISIBLE
            welcomeBubble.bringToFront()
        }
        // 纯 Visibility 切换，不跑逐个淡出动画：左侧保留 count 个，右侧 5->4->3->2->1 依次隐藏
        val changed = shownCountDigit != count
        for (i in 0 until minOf(5, countRow.childCount)) {
            val c = countRow.getChildAt(i) as TextView
            val expected = if (i < count) View.VISIBLE else View.GONE
            if (c.visibility != expected || (changed && c.visibility != View.VISIBLE)) {
                c.animate().cancel()
                c.visibility = expected
            }
            if (c.text.toString() != "M") c.text = "M"
            if (c.alpha != 1f) c.alpha = 1f
        }
        shownCountDigit = count
        bubbleShown = true
    }

    /** 切歌、seek、暂停、恢复、重播统一入口：立即清泡并复位两个区间标记。 */
    private fun resetBubbleState() {
        inIntro = false
        inInterlude = false
        lastBubbleAudioPos = Long.MIN_VALUE
        lastBubbleSig = ""
        hideWelcomeBubbleNow()
    }

    private fun hideWelcomeBubbleNow() {
        welcomeBubble.animate().cancel()
        welcomeBubble.visibility = View.GONE
        welcomeBubble.alpha = 1f
        if (::tvWelcome.isInitialized) tvWelcome.visibility = View.GONE
        countRow.visibility = View.GONE
        for (i in 0 until minOf(5, countRow.childCount)) {
            val c = countRow.getChildAt(i)
            c.animate().cancel()
            c.alpha = 1f
        }
        shownCountDigit = -1
        bubbleShown = false
        bubbleShownAtPos = -1L
    }

    // ---------- 待唱队列浮层 ----------

    /** 原唱-歌名：5sing 用原唱字段，不显示上传者。 */
    private fun originOf(s: Song): String =
        s.extra["origin"]?.takeIf { it.isNotBlank() } ?: s.singer

    /** 快唱完（剩 60 秒内）时左侧弹出队列，10 秒自动消失，每首歌只弹一次。 */
    private fun maybeShowQueuePanel() {
        if (loadFailed || exiting || !::player.isInitialized) return
        if (queueShownForSong == song.id) return
        val duration = player.duration
        if (duration <= 0) return
        val remaining = duration - player.currentPosition
        if (remaining in 0..QUEUE_SHOW_BEFORE_END_MS) showQueuePanel()
    }

    private fun showQueuePanel() {
        queueShownForSong = song.id
        val queue = PlaybackHub.queueSnapshot()
        queueRows.removeAllViews()
        queue.take(5).forEach { s ->
            val row = TextView(this).apply {
                text = "${originOf(s)}-${s.name}"
                setTextColor(Color.WHITE)
                textSize = 15f
            }
            queueRows.addView(row)
        }
        if (queue.size < 3) {
            tvQueueTip.text = "歌曲快唱完了，请继续点歌！"
            tvQueueTip.visibility = View.VISIBLE
        } else {
            tvQueueTip.visibility = View.GONE
        }
        queuePanel.alpha = 1f
        queuePanel.visibility = View.VISIBLE
        queueHideRunnable?.let { handler.removeCallbacks(it) }
        queueHideRunnable = Runnable { hideQueuePanel() }
        handler.postDelayed(queueHideRunnable!!, QUEUE_AUTO_HIDE_MS)
    }

    private fun hideQueuePanel() {
        if (queuePanel.visibility != View.VISIBLE) return
        queuePanel.animate().alpha(0f).setDuration(400).withEndAction {
            queuePanel.visibility = View.GONE
            queuePanel.alpha = 1f
        }
    }

    private fun hideQueuePanelNow() {
        queueHideRunnable?.let { handler.removeCallbacks(it) }
        queuePanel.animate().cancel()
        queuePanel.visibility = View.GONE
        queuePanel.alpha = 1f
    }

    // ---------- MV / 内置动态背景画面 ----------

    /**
     * 三级兜底：B 站固定 720P mp4（不主动降分辨率，用户定稿）→ B 站 DASH 多档（720P 取链失败应急）→
     * 内置 AI 动态背景。MV 只当画面（静音），声音仍走音源链路；切歌用 token 让旧链路结果作废，
     * 同一首歌的 MV 结果在 MVResolver 内缓存，切伴奏/原曲不重复搜索。
     */
    private fun releaseVideoInstanceOnly(keepManifest: java.io.File? = null) {
        val oldClip = currentClip
        currentClip = null
        val vp = videoPlayer
        videoPlayer = null
        if (vp != null) {
            runCatching { vp.stop() }
            runCatching { vp.clearMediaItems() }
            runCatching {
                if (::videoTextureView.isInitialized) vp.clearVideoTextureView(videoTextureView)
                else vp.clearVideoSurface()
            }
            runCatching { vp.release() }
        }
        videoSurface.visibility = View.GONE
        oldClip?.manifestUri?.takeIf { it.startsWith("file://") }?.let { uri ->
            val oldFile = java.io.File(uri.removePrefix("file://"))
            if (keepManifest == null || oldFile.absolutePath != keepManifest.absolutePath) {
                runCatching { oldFile.delete() }
            }
        }
        // 保留即将播放的新 MPD，严禁把刚生成的本地清单当孤儿分片索引删掉
        MVResolver.cleanupOrphanManifests(cacheDir, keepManifest)
    }

    /** 切歌/结束/失败统一释放：停请求、停解码器、断 Surface、删临时分片索引、清引用。 */
    private fun stopVideoPlayback() {
        videoChainToken++
        cancelMvStallWatchdog()
        cancelMvBuiltinRetry()
        mvTask?.cancel()
        mvTask = null
        Async.cancelGroup("mv")
        releaseVideoInstanceOnly()
        kugouClips = emptyList()
        kugouClipIndex = 0
        mvIsBuiltin = false
        mvKeyForRequest = null
        linkRetryDone = false
        mgtvLinkRetried = false
        progressiveTried = false
        videoAlignedOnce = false
    }

    private fun ensureVideoPlayer(): ExoPlayer {
        videoPlayer?.let { return it }
        videoSurface.visibility = View.VISIBLE
        val mvLoadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(2_500, 12_000, 1_000, 1_500)
            .setTargetBufferBytes(3 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .setBackBuffer(0, false)
            .build()
        val mvRenderers = DefaultRenderersFactory(this).setEnableDecoderFallback(false)
        val created = ExoPlayer.Builder(this)
            .setRenderersFactory(mvRenderers)
            .setLoadControl(mvLoadControl)
            .build()
        created.setVideoTextureView(videoTextureView)
        created.volume = 0f
        created.trackSelectionParameters = created.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        created.repeatMode = Player.REPEAT_MODE_ONE
        created.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (videoPlayer !== created) return
                if (state == Player.STATE_READY && (mvIsBuiltin || mvFirstFrameRendered)) cancelMvStallWatchdog()
                if (state != Player.STATE_READY) return
                videoSurface.visibility = View.VISIBLE
                tvMarquee.bringToFront()
                ivPlayerQr.bringToFront()
                if (!mvIsBuiltin && !videoAlignedOnce && ::player.isInitialized) {
                    videoAlignedOnce = true
                    val targetPos = player.currentPosition.let { pos ->
                        val d = created.duration
                        if (d > 0) pos.coerceAtMost(d - 50L) else pos
                    }
                    if (targetPos > 0L) runCatching { created.seekTo(targetPos) }
                }
                created.playWhenReady = ::player.isInitialized && player.isPlaying
            }

            override fun onRenderedFirstFrame() {
                mvFirstFrameRendered = true
                if (videoPlayer === created) cancelMvStallWatchdog()
                videoSurface.visibility = View.VISIBLE
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                handleVideoPlayerError(created, error)
            }
        })
        videoPlayer = created
        return created
    }

    private fun handleVideoPlayerError(sourcePlayer: ExoPlayer, error: androidx.media3.common.PlaybackException?) {
        if (videoPlayer !== sourcePlayer || exiting || isFinishing) return
        cancelMvStallWatchdog()
        DiagLog.e(
            MVResolver.MV_FAULT_RENDER_OR_OOM,
            "code=${error?.errorCodeName ?: "STALL_OR_NO_FRAME"} msg=${error?.message} clip=${currentClip?.streamKind} " +
                MemoryMonitor.snapshot(applicationContext).toString(),
            error
        )
        mvFallbackDepth++
        if (mvFallbackDepth > 8) {
            switchToBuiltinMv(song, MVResolver.MV_LOG_PLAYER_ERROR_BUILTIN)
            return
        }
        val wasBuiltin = mvIsBuiltin
        val failedTag = currentClip?.sourceTag.orEmpty()
        val failedClipBefore = currentClip
        releaseVideoInstanceOnly()
        if (wasBuiltin) {
            builtinTried = true
            videoSurface.visibility = View.GONE
            return
        }
        // 同一来源内多清晰度顺延（酷狗 hd→sd、芒果 720P→576P/480P）
        val nextPrimary = kugouClips.getOrNull(kugouClipIndex + 1)
        if (nextPrimary != null && nextPrimary.sourceTag == failedTag) {
            kugouClipIndex++
            DiagLog.i("PRIMARY_MV_RETRY", "当前清晰度播放失败/超时，顺延下一清晰度 ${nextPrimary.width}x${nextPrimary.height} tag=${nextPrimary.sourceTag}")
            playVideo(nextPrimary)
            return
        }
        // B 站直链过期/403 或卡顿无首帧：1) 原地重取签名流或备选 BV；2) 单文件 MP4 应急；3) 往网易云/芒果顺延
        if (failedTag == "bilibili" && failedClipBefore != null && !linkRetryDone) {
            linkRetryDone = true
            val token = videoChainToken
            val targetSong = song
            val failedBvid = failedClipBefore.bvid
            mvTask = Async.runInGroup("mv", {
                runCatching { MVResolver.refreshClip(failedClipBefore, cacheDir) }.getOrNull()
                    ?: runCatching { MVResolver.nextBiliCandidateClip(targetSong, failedBvid, cacheDir, 4_000L) }.getOrNull()
            }) { result ->
                mvTask = null
                if (isFinishing || exiting || token != videoChainToken) return@runInGroup
                val clip = result.getOrNull()
                if (clip != null) playVideo(clip) else tryBiliProgressiveOrNext(targetSong, failedStage = 1, oldClip = failedClipBefore)
            }
            return
        }
        if (failedTag == "bilibili" && failedClipBefore != null && !progressiveTried) {
            tryBiliProgressiveOrNext(song, failedStage = stageRank(failedTag), oldClip = failedClipBefore)
            return
        }
        // 芒果 HLS 签名过期/断流：先按 vid 原地重取一次流地址（独立标志，不与 B 站共用重试额度）
        if (failedTag == "mgtv" && !mgtvLinkRetried && failedClipBefore != null) {
            mgtvLinkRetried = true
            val token = videoChainToken
            val targetSong = song
            mvTask = Async.runInGroup("mv", { runCatching { com.ld.ktv.player.MangoTvMv.refreshStream(failedClipBefore) }.getOrNull() }) { result ->
                mvTask = null
                if (isFinishing || exiting || token != videoChainToken) return@runInGroup
                val clip = result.getOrNull()
                if (clip != null) playVideo(clip) else startNextPriorityMv(targetSong, stageRank("mgtv") + 1)
            }
            return
        }
        val failedStage = stageRank(failedTag)
        if (failedStage in 0..3) {
            DiagLog.w("PRIMARY_MV_MISS_FALLBACK", "当前 MV 播放失败，按优先级顺延 tag=$failedTag stage=$failedStage")
            startNextPriorityMv(song, failedStage + 1)
            return
        }
        switchToBuiltinMv(song, MVResolver.MV_LOG_PLAYER_ERROR_BUILTIN)
    }

    private fun tryBiliProgressiveOrNext(targetSong: Song, failedStage: Int, oldClip: MVResolver.MvClip?) {
        if (oldClip == null || progressiveTried) {
            startNextPriorityMv(targetSong, failedStage + 1)
            return
        }
        progressiveTried = true
        val token = videoChainToken
        mvTask = Async.runInGroup("mv", {
            runCatching { MVResolver.progressiveFallback(oldClip, cacheDir) }.getOrNull()
        }) { result ->
            mvTask = null
            if (isFinishing || exiting || token != videoChainToken) return@runInGroup
            val clip = result.getOrNull()
            if (clip != null) playVideo(clip) else startNextPriorityMv(targetSong, failedStage + 1)
        }
    }

    /** MV 优先级档位：0=酷狗，1=哔哩哔哩，2=网易云音乐，3=芒果官方纯享额外兜底（只在前三者都没有时启用），4=内置背景。 */
    private fun stageRank(sourceTag: String): Int = when (sourceTag) {
        "kugou" -> 0
        "bilibili" -> 1
        "netease" -> 2
        "mgtv" -> 3
        else -> 4
    }

    private data class MvChainPlan(
        val clips: List<MVResolver.MvClip>,
        val stage: Int
    )

    private fun resolveMvStageClips(target: Song, stage: Int, budgetMs: Long): List<MVResolver.MvClip> = when (stage) {
        0 -> if (KugouMv.shouldLoadFromKugou()) {
            runCatching { KugouMv.findClips(target) }.getOrDefault(emptyList())
        } else emptyList()
        1 -> runCatching { MVResolver.findMv(target, cacheDir, budgetMs.coerceIn(2_500L, 8_000L)) }.getOrNull()?.let { listOf(it) } ?: emptyList()
        2 -> if (MVResolver.shouldLoadFromNetease()) {
            runCatching { MVResolver.findNeteaseClips(target, budgetMs.coerceIn(1_500L, 4_500L)) }.getOrDefault(emptyList())
        } else emptyList()
        3 -> if (com.ld.ktv.player.MangoTvMv.shouldLoadFromMango()) {
            runCatching { com.ld.ktv.player.MangoTvMv.findClips(target) }.getOrDefault(emptyList())
        } else emptyList()
        else -> emptyList()
    }

    /** 单档独立线程 + 硬预算：超预算主动 cancel 内部 OkHttp Call，避免某一档取链卡死拖垮整条 MV 链。 */
    private fun callStageWithBudget(stageBudgetMs: Long, block: () -> List<MVResolver.MvClip>): List<MVResolver.MvClip> {
        if (stageBudgetMs < 400L || Thread.currentThread().isInterrupted) return emptyList()
        val calls = ArrayList<okhttp3.Call>(8)
        val f: java.util.concurrent.Future<List<MVResolver.MvClip>> =
            mvStagePool.submit(java.util.concurrent.Callable<List<MVResolver.MvClip>> {
                Http.setCurrentCallList(calls)
                try {
                    if (Thread.currentThread().isInterrupted) emptyList() else block()
                } finally {
                    Http.setCurrentCallList(null)
                }
            })
        return try {
            f.get(stageBudgetMs, java.util.concurrent.TimeUnit.MILLISECONDS) ?: emptyList()
        } catch (te: java.util.concurrent.TimeoutException) {
            f.cancel(true)
            synchronized(calls) { calls.toList() }.forEach { runCatching { it.cancel() } }
            DiagLog.w("MV_STAGE_TIMEOUT", "MV 单档解析超预算 ${stageBudgetMs}ms，立即跳下一档")
            emptyList()
        } catch (_: Throwable) {
            f.cancel(true)
            synchronized(calls) { calls.toList() }.forEach { runCatching { it.cancel() } }
            emptyList()
        }
    }

    private fun resolveMvPlanFrom(target: Song, fromStage: Int): MvChainPlan =
        resolveMvPlanFrom(target, fromStage, 12_000L)

    private fun resolveMvPlanFrom(target: Song, fromStage: Int, overallBudgetMs: Long): MvChainPlan {
        val deadline = System.currentTimeMillis() + overallBudgetMs
        val stageCaps = longArrayOf(3_800L, 6_500L, 4_200L, 3_800L)
        for (s in fromStage until 4) {
            if (Thread.currentThread().isInterrupted) return MvChainPlan(emptyList(), 4)
            val remain = deadline - System.currentTimeMillis()
            if (remain < 350L) break
            val cap = minOf(stageCaps.getOrElse(s) { 3_500L }, remain - 120L)
            val clips = runCatching { callStageWithBudget(cap) { resolveMvStageClips(target, s, cap) } }.getOrDefault(emptyList())
            if (clips.isNotEmpty()) {
                DiagLog.i("MV_CHAIN_STAGE_HIT", "stage=$s tag=${clips.first().sourceTag} clips=${clips.size}")
                return MvChainPlan(clips, s)
            }
        }
        return MvChainPlan(emptyList(), 4)
    }

    private fun resolveMvPlan(target: Song): MvChainPlan = resolveMvPlanFrom(target, 0, 12_500L)

    /** 酷狗 MV 已正常起播后，等伴奏与 LRC 首波请求结束再空闲预热 B 站兜底 MV，供播放中途异常秒切。 */
    private fun scheduleBiliPrewarmAfterKugouStable(target: Song, token: Int) {
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (isFinishing || exiting || token != videoChainToken) return@postDelayed
            if (currentClip?.sourceTag != "kugou") return@postDelayed
            Thread {
                runCatching { MVResolver.findMv(target, cacheDir) }
            }.apply { name = "bili-mv-late-warm"; isDaemon = true; start() }
        }, 4_000L)
    }

    private fun startMvChain(target: Song) {
        val identity = SongMatch.cacheIdentity(target) + "|" + com.ld.ktv.source.VersionMatch.versionCacheKey(target)
        if (mvKeyForRequest == identity && (mvTask != null || currentClip != null || videoPlayer != null)) return
        stopVideoPlayback()
        mvKeyForRequest = identity
        builtinTried = false
        linkRetryDone = false
        mgtvLinkRetried = false
        progressiveTried = false
        videoAlignedOnce = false
        mvBuiltinRetryDone = false
        mvFallbackDepth = 0
        val token = videoChainToken
        DiagLog.i("MV_CHAIN_START", "identity=$identity token=$token priority=kugou>bilibili>netease")
        mvTask = Async.runInGroup("mv", { resolveMvPlan(target) }) { result ->
            mvTask = null
            if (isFinishing || exiting || token != videoChainToken) return@runInGroup
            val plan = result.getOrNull()
            if (plan != null && plan.clips.isNotEmpty()) {
                kugouClips = plan.clips
                kugouClipIndex = 0
                linkRetryDone = false
                val tag = plan.clips.first().sourceTag
                if (tag == "kugou") DiagLog.i("KUGOU_MV_PLAY_FIRST", "酷狗MV起播 clips=${plan.clips.size}")
                DiagLog.i("MV_CHAIN_PLAY", "起播 MV 来源 tag=$tag stage=${plan.stage}")
                playVideo(plan.clips.first())
                scheduleBiliPrewarmAfterKugouStable(target, token)
                return@runInGroup
            }
            val logLine = if (MVResolver.lastFailureType == MVResolver.FailureType.NO_CANDIDATE) {
                MVResolver.MV_LOG_NO_CANDIDATE_BUILTIN
            } else {
                MVResolver.MV_LOG_RESOLVE_FAILED_BUILTIN
            }
            switchToBuiltinMv(target, logLine)
        }
    }

    /** 按优先级顺序拉取 fromStage 及之后的可用 MV，找到即播，全部没有才进内置背景。 */
    private fun startNextPriorityMv(target: Song, fromStage: Int) {
        if (fromStage >= 4) {
            switchToBuiltinMv(target, MVResolver.MV_LOG_PLAYER_ERROR_BUILTIN)
            return
        }
        cancelMvBuiltinRetry()
        val token = videoChainToken
        mvTask = Async.runInGroup("mv", { runCatching { resolveMvPlanFrom(target, fromStage, 9_000L) }.getOrNull() }) { result ->
            mvTask = null
            if (isFinishing || exiting || token != videoChainToken) return@runInGroup
            val plan = result.getOrNull()
            if (plan != null && plan.clips.isNotEmpty()) {
                kugouClips = plan.clips
                kugouClipIndex = 0
                linkRetryDone = false
                playVideo(plan.clips.first())
            } else {
                switchToBuiltinMv(target, MVResolver.MV_LOG_PLAYER_ERROR_BUILTIN)
            }
        }
    }

    private fun switchToBuiltinMv(target: Song, logMessage: String) {
        if (mvIsBuiltin && videoPlayer != null) return
        MVResolver.emitMvLog(logMessage, "identity=${SongMatch.cacheIdentity(target)} reason=${MVResolver.lastFailureReason}", warn = true)
        playBuiltinBackground(target)
        // 若内置背景是因网络超时/临时取流失败才启用的，20s 后网络宽松再自动补试一次真实 MV，不整首放弃画面
        if (!mvBuiltinRetryDone && MVResolver.lastFailureType != MVResolver.FailureType.NO_CANDIDATE) {
            mvBuiltinRetryDone = true
            val token = videoChainToken
            val r = Runnable {
                mvBuiltinRetryRunnable = null
                if (isFinishing || exiting || loadFailed || token != videoChainToken || !mvIsBuiltin) return@Runnable
                DiagLog.i("MV_BUILTIN_RETRY", "内置背景期间补试真实 MV")
                startNextPriorityMv(target, 0)
            }
            mvBuiltinRetryRunnable = r
            handler.postDelayed(r, 20_000L)
        }
    }

    private fun playVideo(clip: MVResolver.MvClip) {
        if (exiting || isFinishing) return
        cancelMvStallWatchdog()
        mvFirstFrameRendered = false
        val vp: ExoPlayer = try {
            val keepMpd = clip.manifestUri?.takeIf { it.startsWith("file://") }
                ?.let { java.io.File(it.removePrefix("file://")) }
            releaseVideoInstanceOnly(keepMpd)
            currentClip = clip
            mvIsBuiltin = false
            videoAlignedOnce = false
            val player = ensureVideoPlayer()
            val ua = clip.headers["User-Agent"] ?: MVResolver.BILI_MEDIA_UA
            val reqProps = clip.headers.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
            val httpDs = DefaultHttpDataSource.Factory()
                .setUserAgent(ua)
                .setConnectTimeoutMs(4_000)
                .setReadTimeoutMs(6_000)
                .setAllowCrossProtocolRedirects(true)
                .setDefaultRequestProperties(reqProps)
            // DefaultDataSource 同时支持本地 file:// MPD 清单与 https:// CDN 分片
            val localAndHttpDs = DefaultDataSource.Factory(this, httpDs)
            val uri = clip.manifestUri ?: clip.url
            val mediaSource = when (clip.streamKind) {
                MVResolver.StreamKind.HLS -> HlsMediaSource.Factory(localAndHttpDs).createMediaSource(
                    MediaItem.Builder().setUri(uri).setMimeType(MimeTypes.APPLICATION_M3U8).build()
                )
                MVResolver.StreamKind.DASH_H264 -> androidx.media3.exoplayer.dash.DashMediaSource.Factory(localAndHttpDs)
                    .createMediaSource(MediaItem.Builder().setUri(uri).build())
                MVResolver.StreamKind.PROGRESSIVE_H264 -> ProgressiveMediaSource.Factory(httpDs)
                    .createMediaSource(MediaItem.fromUri(uri))
            }
            DiagLog.i("MV_PLAY", "kind=${clip.streamKind} ${clip.width}x${clip.height} url=${clip.url.take(90)}")
            player.setMediaSource(mediaSource)
            player.volume = 0f
            player.prepare()
            player.playWhenReady = ::player.isInitialized && player.isPlaying
            player
        } catch (t: Throwable) {
            DiagLog.w("MV_PLAY_SETUP_EX", "setMediaSource 异常 ${t.javaClass.simpleName}:${t.message}，顺延下一 MV")
            releaseVideoInstanceOnly()
            startNextPriorityMv(song, stageRank(clip.sourceTag) + 1)
            return
        }
        // 起播看门狗：9.5s 内未出首帧或未 READY（缓冲死链/解码无画面），自动顺延同档下一清晰度或下一优先级来源
        val stall = object : Runnable {
            var pausedWaits = 0
            override fun run() {
                mvStallWatchdog = null
                if (isFinishing || exiting || loadFailed || mvIsBuiltin || videoPlayer !== vp) return
                if (mvFirstFrameRendered && vp.playbackState == Player.STATE_READY) return
                if (!::player.isInitialized || !player.isPlaying) {
                    if (pausedWaits++ < 2) {
                        mvStallWatchdog = this
                        handler.postDelayed(this, 4_000L)
                    }
                    return
                }
                DiagLog.w("MV_STALL_TIMEOUT", "MV 9.5s 未出首帧/未 READY state=${vp.playbackState} tag=${clip.sourceTag}，自动顺延")
                handleVideoPlayerError(vp, null)
            }
        }
        mvStallWatchdog = stall
        handler.postDelayed(stall, 9_500L)
    }

    private fun playBuiltinBackground(target: Song) {
        if (exiting || isFinishing) return
        if (mvIsBuiltin && videoPlayer != null && builtinTried) return
        cancelMvStallWatchdog()
        builtinTried = true
        releaseVideoInstanceOnly()
        mvIsBuiltin = true
        val vp = ensureVideoPlayer()
        val resId = resources.getIdentifier(MVResolver.builtinStyleOf(target), "raw", packageName)
        if (resId == 0) {
            releaseVideoInstanceOnly()
            return
        }
        vp.setMediaItem(MediaItem.fromUri(android.net.Uri.parse("android.resource://$packageName/$resId")))
        vp.volume = 0f
        vp.prepare()
        vp.playWhenReady = ::player.isInitialized && player.isPlaying
    }

    private fun fail(error: PlaybackError, cause: Throwable? = null) {
        loadFailed = true
        stopTicker()
        stopVideoPlayback()
        runCatching { if (::player.isInitialized) { player.stop(); player.clearMediaItems() } }
        bubbleEnabled = false
        hideWelcomeBubbleNow()
        statusPanel.visibility = View.VISIBLE
        statusView.text = error.title
        var detail = error.detail
        if (error == PlaybackError.PARSE_FAILED) {
            val ex = cause as? androidx.media3.common.PlaybackException
            val codeName = ex?.errorCodeName?.takeIf { it.isNotBlank() }
            val msg = cause?.message ?: cause?.javaClass?.simpleName
            val parts = listOfNotNull(codeName, msg)
            if (parts.isNotEmpty()) detail = "$detail（${parts.joinToString(" · ")}）"
        }
        statusDetail.text = detail
        DiagLog.w("AUDIO_FAIL", "error=${error.title} detail=$detail cause=${cause?.message}")
        statusDetail.visibility = View.VISIBLE
        statusActions.visibility = View.VISIBLE
        btnLogin.visibility = if (error.needLogin) View.VISIBLE else View.GONE
        lyricsView.visibility = View.INVISIBLE
        controlBar.visibility = View.GONE
        tvMarquee.bringToFront()
        ivPlayerQr.bringToFront()
        hideWelcomeBubbleNow()
        hideQueuePanelNow()
        hubReport(phase = PlaybackHub.Phase.ERROR, playing = false, error = error, note = "")
        runCatching { findViewById<View>(R.id.btnRetry).requestFocus() }
    }

    // ---------- 音轨 ----------

    private fun loadTrack(
        accompaniment: Boolean,
        seekTo: Long?,
        fromAudioRetry: Boolean = false,
        skipBlockedAccomp: Boolean = false,
        extraExcludeAccKeys: Set<String> = emptySet(),
        userToggle: Boolean = false
    ) {
        val playerPosNow = if (::player.isInitialized) player.currentPosition.coerceAtLeast(0L) else 0L
        val effectiveSeekTo = if (userToggle) {
            handleVocalCalibrationUserToggle(accompaniment, seekTo ?: playerPosNow)
        } else seekTo
        val previousTrackUrl = if (fromAudioRetry || skipBlockedAccomp) currentTrack?.url else null
        lastRequestedAccompaniment = accompaniment
        if (!fromAudioRetry) onlineAudioRetried = false
        if (!skipBlockedAccomp && !fromAudioRetry) sessionRejectedAccKeys.clear()
        trackToken++
        val myTrackToken = trackToken
        vocalCalOwnerTrackToken = if (userToggle && accompaniment && activeVocalCal?.closedBackToAccomp == true) {
            myTrackToken
        } else {
            -1
        }
        cancelTrackResolveWatchdog()
        cancelAudioBufferWatchdog()
        startEndGuard()
        if (!fromAudioRetry) {
            trackSlowFallbackTried = false
            slowResolveRetryCount = 0
            audioStallRecoverCount = 0
        }
        trackTask?.cancel()
        trackTask = null
        Async.cancelGroup("track")
        stopTicker()
        runCatching { if (::player.isInitialized) { player.stop(); player.clearMediaItems() } }
        bubbleEnabled = false
        bubbleTimes = LongArray(0)
        bubbleEnds = LongArray(0)
        bubbleTexts = emptyList()
        resetBubbleState()
        fellBackToOriginal = false
        cacheRetryDone = false
        bubbleShown = false
        showLoading(if (accompaniment) "正在准备伴奏…" else "正在获取原曲…")
        hubReport(
            song = song,
            phase = PlaybackHub.Phase.LOADING,
            playing = false,
            accompaniment = accompaniment,
            note = "",
            error = null
        )
        val target = song
        val appCtx = applicationContext
        // MV 预加载立即启动；歌词等真实音轨解析完成后在 applyTrack 里按该音轨精确加载一次，
        // 避免旧 currentTrack 的 hint 抢跑拉来上一首/错误伴奏版本的歌词。
        currentTrack = null
        lastLyricRefDurMs = 0L
        resolvedTrackForLyric = null
        resolvedAudioDurMs = 0L
        trackReadyLatch = java.util.concurrent.CountDownLatch(1)
        pendingLyricForTrackToken = -1
        resolvedTrackForLyricToken = -1
        lyricBoundTrackKey = null
        resetLyricStateForLoad()
        applyCachedLyricIfPresent()
        if (vocalCalOwnerTrackToken == myTrackToken) {
            activeVocalCal?.let { applyVocalCalibratedLyricNow(it, null, null, myTrackToken, saveCacheNow = false, toast = false) }
        }
        startMvChain(target)
        trackTask = Async.runInGroup("track", {
            TrackResolver.resolveExcluding(
                appCtx, target, accompaniment,
                avoidUrl = previousTrackUrl,
                extraExcludeKeys = sessionRejectedAccKeys.toSet() + extraExcludeAccKeys,
                skipCachedAccomp = skipBlockedAccomp
            )
        }) { result ->
            if (myTrackToken == trackToken) cancelTrackResolveWatchdog()
            trackTask = null
            if (isFinishing || exiting || myTrackToken != trackToken ||
                SongMatch.cacheIdentity(target) != SongMatch.cacheIdentity(song)
            ) {
                if (myTrackToken == trackToken) trackReadyLatch.countDown()
                return@runInGroup
            }
            val outcome = result.getOrNull()
            if (outcome == null) {
                trackReadyLatch.countDown()
                fail(PlaybackErrors.classify(this, target.sourceId, result.exceptionOrNull()), result.exceptionOrNull())
                return@runInGroup
            }
            accompanimentMode = accompaniment && outcome.accompaniment
            if (skipBlockedAccomp) {
                Snack.show(this, if (outcome.accompaniment) "已换一条伴奏" else "暂无其它伴奏，已切原曲")
            }
            applyTrack(outcome.track, outcome.note, effectiveSeekTo)
        }
        // 歌词与 MV、伴奏同一时刻并发启动（三路各占一个后台线程），歌词内部通过交接闩锁取精确音轨参数
        loadLyric()
        // 解析看门狗：伴奏解析正常最坏约 8 秒；超过 11 秒仍未回调（异常线程卡死/许可挤占）立即自动转原曲救场，绝不无限显示加载中
        val wd = Runnable {
            if (isFinishing || exiting || loadFailed || myTrackToken != trackToken || trackTask == null) return@Runnable
            DiagLog.w("TRACK_RESOLVE_STALL", "音轨解析超预算未返回 accomp=$accompaniment，执行自动救场")
            trackTask?.cancel()
            trackTask = null
            Async.cancelGroup("track")
            trackWatchdog = null
            if (accompaniment && slowResolveRetryCount < 2) {
                slowResolveRetryCount++
                loadTrack(accompaniment = true, seekTo = null, fromAudioRetry = true, skipBlockedAccomp = true)
            } else if (accompaniment && !trackSlowFallbackTried) {
                trackSlowFallbackTried = true
                loadTrack(accompaniment = false, seekTo = null, fromAudioRetry = true)
            } else {
                fail(PlaybackError.NO_TRACK, java.net.SocketTimeoutException("track resolve timeout"))
            }
        }
        trackWatchdog = wd
        handler.postDelayed(wd, if (accompaniment) 17_500L else 8_500L)
    }

    /** 同时支持本地 file:// 缓存与联网 http/https 的音频数据源工厂。 */
    private fun audioDataSourceFactory(headers: Map<String, String>): DefaultDataSource.Factory {
        // 必须透传音源自己的 User-Agent/Referer（酷狗 fsandroid CDN 对浏览器 UA 会严重限速甚至挂起拉流）
        val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value ?: Http.UA
        val props = headers.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(ua)
            .setConnectTimeoutMs(8_000)
            .setReadTimeoutMs(20_000)
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(props)
        return DefaultDataSource.Factory(this, http)
    }

    private fun applyTrack(track: Track, note: String, seekTo: Long?) {
        cancelTrackResolveWatchdog()
        startMvChain(song)
        currentTrack = track
        resolvedTrackForLyric = track
        resolvedTrackForLyricToken = trackToken
        if (track.kind == TrackKind.ORIGINAL) {
            activeVocalCal?.let { s ->
                if (!s.cancelled && !s.closedBackToAccomp && s.songIdentity == SongMatch.cacheIdentity(song)) {
                    s.origTrackUrl = track.url
                    startOrigPosSampler(s)
                    startVocalCalMapMeasure(s, track)
                }
            }
        }
        val dInit = if (::player.isInitialized) player.duration else 0L
        resolvedAudioDurMs = if (dInit > 0L && dInit != Long.MIN_VALUE) dInit else targetDurationOrZero(track)
        // 唤醒并行等待的歌词任务，让歌词按真实音轨参数立刻开跑
        trackReadyLatch.countDown()
        bubbleEnabled = LyricsFlow.bubbleBranchEnabled(trackSourceIdOf(track), song.sourceId)
        if (!bubbleEnabled) hideWelcomeBubbleNow()
        // 并行歌词任务若仍未绑定到真实音轨（或闩锁超时后错配成原曲参数），立即按真实音轨重启歌词任务
        if (pendingLyricForTrackToken != trackToken || lyricBoundTrackKey != lyricTrackKeyOf(track)) {
            loadLyric()
        }
        val uri = track.localFile?.let { android.net.Uri.fromFile(it) } ?: android.net.Uri.parse(track.url)
        val mediaItem = MediaItem.fromUri(uri)
        val mediaSource = DefaultMediaSourceFactory(audioDataSourceFactory(track.headers)).createMediaSource(mediaItem)
        player.stop()
        player.clearMediaItems()
        player.setMediaSource(mediaSource)
        player.prepare()
        if (seekTo != null && seekTo > 0) player.seekTo(seekTo)
        syncing = true
        volumeBar.progress = PlaybackHub.state.volume
        syncing = false
        player.volume = PlaybackHub.state.volume / 100f
        applyKey()
        player.playWhenReady = true
        refreshMarquee()
        refreshSwitchButton()
        showReady()
        resetBubbleState()
        hubReport(
            phase = PlaybackHub.Phase.READY,
            playing = true,
            accompaniment = accompanimentMode,
            note = note,
            error = null
        )
        startTicker()
        if (track.kind == TrackKind.PLATFORM_ACCOMP && vocalCalOwnerTrackToken == trackToken) {
            activeVocalCal?.takeIf { it.closedBackToAccomp && !it.cancelled }?.let { s ->
                applyVocalCalibratedLyricNow(s, s.lastPair, track, trackToken, saveCacheNow = true, toast = false)
                val map = s.map ?: com.ld.ktv.player.VocalReferenceCalibrator.TimeMap.constant(s.provisionalOffsetAtCloseMs)
                startAccompCatchUpLoop(s, trackToken, map.origToAcc(s.closeOrigPosMs))
            }
        }
        DiagLog.i("AUDIO_PLAY", "trackSource=${trackSourceIdOf(track)} kind=${track.kind} bubble=$bubbleEnabled pos=${seekTo ?: 0}")
        // 在线音频流缓冲看门狗：applyTrack 会预显 READY，但若 CDN 死链/极慢导致 ExoPlayer 一直 STATE_BUFFERING 不出声，
        // 8.5 秒后自动切原曲或换一条线路重试（最多两次连续未起播救场），杜绝“假 READY 不出声/一直缓冲”。
        if (track.localFile == null) {
            val bufToken = trackToken
            val bw = Runnable {
                if (isFinishing || exiting || loadFailed || bufToken != trackToken || !::player.isInitialized) return@Runnable
                if (player.playbackState != Player.STATE_BUFFERING || !player.playWhenReady) return@Runnable
                DiagLog.w("AUDIO_BUFFER_STALL", "在线音频缓冲超时未起播 state=${player.playbackState} accomp=$lastRequestedAccompaniment count=${audioStallRecoverCount + 1}")
                cancelAudioBufferWatchdog()
                audioStallRecoverCount++
                val pos = player.currentPosition.coerceAtLeast(0L)
                when {
                    lastRequestedAccompaniment && audioStallRecoverCount == 1 && currentTrack != null -> {
                        // 首次伴奏缓冲超时：优先原线路重试（保留酷狗 hash 与同 hash 精确 KRC，避免误换到需要重对齐的 B站线路）
                        Snack.show(this, "伴奏缓冲较慢，正在重新连接…")
                        val cur = currentTrack!!
                        applyTrack(cur, if (cur.sourceId == "kugou") "酷狗伴奏" else "平台伴奏", if (pos > 0L) pos else null)
                    }
                    lastRequestedAccompaniment && audioStallRecoverCount <= 2 -> {
                        // 用户要的是伴奏：缓冲慢优先换另一条伴奏线路（avoid 当前慢 URL），不轻易抛弃伴奏切 VIP 原曲
                        Snack.show(this, "伴奏缓冲较慢，正在换一条伴奏线路…")
                        loadTrack(
                            accompaniment = true, seekTo = pos,
                            fromAudioRetry = true, skipBlockedAccomp = true,
                            extraExcludeAccKeys = currentTrack?.url?.let { setOf(it) } ?: emptySet()
                        )
                    }
                    !onlineAudioRetried && audioStallRecoverCount <= 2 -> {
                        onlineAudioRetried = true
                        loadTrack(accompaniment = lastRequestedAccompaniment, seekTo = pos, fromAudioRetry = true)
                    }
                    lastRequestedAccompaniment && audioStallRecoverCount <= 4 -> {
                        Snack.show(this, "多条伴奏线路均较慢，临时切换原曲播放")
                        loadTrack(accompaniment = false, seekTo = pos, fromAudioRetry = true)
                    }
                    else -> fail(PlaybackError.NO_TRACK, null)
                }
            }
            audioBufferWatchdog = bw
            handler.postDelayed(bw, if (track.kind == TrackKind.PLATFORM_ACCOMP) 22_000L else 12_000L)
        }
    }

    /** 本地消人声伴奏播不出来时：不报错，直接用原曲重试一次。 */
    private fun fallbackToOriginal() {
        val ft = ++trackToken
        Async.cancelGroup("track")
        val target = song
        Async.runInGroup("track", { TrackResolver.resolve(applicationContext, target, false) }) { result ->
            if (isFinishing || exiting || ft != trackToken) return@runInGroup
            val outcome = result.getOrNull()
            if (outcome != null) {
                val pos = if (::player.isInitialized) player.currentPosition else 0L
                accompanimentMode = false
                applyTrack(outcome.track, "原曲（伴奏不可用）", pos)
            } else {
                fail(PlaybackErrors.classify(this@PlayerActivity, song.sourceId, result.exceptionOrNull()), result.exceptionOrNull())
            }
        }
    }

    private fun retry() {
        loadTrack(accompaniment = PlaybackHub.state.accompaniment, seekTo = null)
    }

    private fun toggleTrack() {
        if (loadFailed) {
            Snack.show(this, "音源还没加载成功，先重试一次")
            return
        }
        val position = if (::player.isInitialized) player.currentPosition else 0L
        loadTrack(accompaniment = !accompanimentMode, seekTo = position, userToggle = true)
    }

    private fun refreshSwitchButton() {
        btnSwitchTrack.text = if (accompanimentMode) "伴奏" else "原曲"
    }

    private fun togglePlayPause() {
        if (!::player.isInitialized || loadFailed) return
        resetBubbleState()
        if (player.isPlaying) player.pause() else player.play()
    }

    private fun changeKey(delta: Int) {
        val next = (keyOffset + delta).coerceIn(-12, 12)
        if (next == keyOffset) {
            Snack.show(this, if (delta > 0) "已到最高 +12" else "已到最低 -12")
            return
        }
        keyOffset = next
        applyKey()
        if (PlaybackHub.host === this@PlayerActivity) PlaybackHub.setKey(keyOffset)
        Snack.show(this, if (next > 0) "已升到 +$next" else if (next == 0) "已回到原调" else "已降到 $next")
    }

    private fun applyKey() {
        tvKey.text = if (keyOffset == 0) "0" else (if (keyOffset > 0) "+$keyOffset" else "$keyOffset")
        if (!::player.isInitialized) return
        val pitch = 2.0.pow(keyOffset / 12.0).toFloat()
        player.playbackParameters = PlaybackParameters(tempoCatchUpSpeed, pitch)
    }

    // ---------- 歌词 ----------

    /** 歌词请求代币：每次 loadLyric 递增，旧请求回调一律丢弃——防止慢链路歌词覆盖伴奏自带 LRC。 */
    @Volatile private var lyricToken = 0

    private fun targetDurationOrZero(track: Track): Long =
        track.lyricHint?.durationMs?.takeIf { it > 0L } ?: song.durationMs

    private fun resetLyricStateForLoad() {
        lyricLoaded = false
        firstLineMs = -1L
        lyricLines = emptyList()
        bubbleTimes = LongArray(0)
        bubbleEnds = LongArray(0)
        bubbleTexts = emptyList()
        // 保留已上屏的缓存词，不 clearLyric 闪空；无词时 setStatusHint 自动展示“正在加载歌词…”
        lyricsView.setStatusHint("正在加载歌词…")
        resetBubbleState()
    }

    private fun lyricScopeFor(target: Song, track: Track?, trackIdTag: String, audioDur: Long): String {
        val hint = track?.lyricHint
        val ctx = com.ld.ktv.source.LyricFallback.buildContext(target, hint, trackIdTag, audioDur)
        val verKey = com.ld.ktv.source.VersionMatch.versionCacheKey(target)
        return if (track?.kind == TrackKind.ORIGINAL && trackIdTag == "netease") {
            "ne_exact_v2219_${target.id}_$verKey"
        } else {
            val audioTag = hint?.id?.takeIf { it.isNotBlank() }
                ?: track?.localFile?.name
                ?: track?.url?.hashCode()?.toString()
                ?: target.id
            // v2219：作废旧版未精校/粗分段歌词缓存，精确作用域缓存也只作首屏占位，不再绕过后台声学逐字校准
            "v2230_ac_${audioTag}_live${if (ctx.wantLive) 1 else 0}_${ctx.baseTitle}_${ctx.singer}_$verKey"
        }
    }

    /** 只读缓存用于临时上屏（不触发网络）：优先精确作用域，兼容老版默认缓存立即可见，但调用方不得据此跳过联网校准。 */
    private fun applyCachedLyricIfPresent(preferredScope: String? = null): Boolean {
        val target = song
        val trackSnapshot = currentTrack
        val trackIdTag = trackSourceIdOf(trackSnapshot)
        val audioDur = if (::player.isInitialized) {
            val d = player.duration
            if (d > 0L) d else target.durationMs
        } else target.durationMs
        val scope = preferredScope ?: lyricScopeFor(target, trackSnapshot, trackIdTag, audioDur)
        val cached = runCatching {
            CacheManager.readLyric(target, scope) ?: CacheManager.readLyric(target)
        }.getOrNull() ?: return false
        val cl = LrcParser.cleanForSong(com.ld.ktv.source.LyricCacheCodec.parseOrLrc(cached).lines, target.name, target.singer)
        if (cl.isEmpty()) return false
        DiagLog.i("LYRIC_OK", "src=cache lines=${cl.size} firstMs=${cl.first().timeMs} scope=$scope")
        applyLyric(Lyric(cl))
        return true
    }

    private fun lyricTrackKeyOf(t: Track?): String? =
        t?.let { "${it.kind}|${it.lyricHint?.id.orEmpty()}|${it.url.takeLast(32)}" }

    private fun loadLyric() {
        lyricToken++
        val token = lyricToken
        lyricTask?.cancel()
        lyricTask = null
        Async.cancelGroup("lyric")
        lyricAlignTask?.cancel()
        lyricAlignTask = null
        Async.cancelGroup("lyricAlign")
        com.ld.ktv.player.AccompanimentAudioAligner.cancelActiveDownload()
        resetLyricStateForLoad()

        val target = song
        val identity = SongMatch.cacheIdentity(target)
        val trackSnapshot = currentTrack
        lyricBoundTrackKey = lyricTrackKeyOf(trackSnapshot)
        val myTrackToken = trackToken
        val latchSnapshot = trackReadyLatch
        val trackIdTag = trackSourceIdOf(trackSnapshot)
        val audioDur = if (::player.isInitialized) {
            val d = player.duration
            if (d > 0L && d != Long.MIN_VALUE) d else target.durationMs
        } else target.durationMs
        if (trackSnapshot != null) lastLyricRefDurMs = audioDur
        val earlyScope = lyricScopeFor(target, trackSnapshot, trackIdTag, audioDur)
        val canCache = runCatching { CacheManager.cacheAllowed(applicationContext) }.getOrDefault(false)
        val source = SourceManager.get(target.sourceId)
        val neSource = SourceManager.get("netease")
        val tryLrclib = neSource is com.ld.ktv.source.NeteaseSource

        // 1. 缓存快路径：缓存只用于临时上屏占位，绝不在精确作用域命中后直接 return 跳过声学校准（2.2.18 因此把未校准缓存永久留屏）
        // 原唱校准会话接管本音轨时，已按映射上屏的原唱轴歌词不被未校准缓存覆盖
        if (vocalCalOwnerTrackToken != myTrackToken) applyCachedLyricIfPresent(earlyScope)
        // 2.2.23 原唱基准校准缓存优先级最高：命中即已是「原唱官方 KRC → 该伴奏轴」映射结果，不再走首声猜测
        if (trackSnapshot != null && trackSnapshot.kind == TrackKind.PLATFORM_ACCOMP && currentTrack != null &&
            vocalCalOwnerTrackToken != myTrackToken
        ) {
            val vcCached = runCatching {
                CacheManager.readLyric(target, com.ld.ktv.player.VocalReferenceCalibrator.vocalCalCacheScope(trackSnapshot))
                    ?.let { com.ld.ktv.source.LyricCacheCodec.parse(it) }
                    ?.let { LrcParser.cleanForSong(it.lines, target.name, target.singer) }
            }.getOrNull()
            if (vcCached != null && LrcParser.isCompleteForAudio(vcCached, audioDur)) {
                alignedLyricTrackToken = myTrackToken
                pendingLyricForTrackToken = -1
                applyLyric(Lyric(vcCached), precise = true)
                return
            }
        }
        // 2.2.19 稠密逐字声学校准后的无损歌词缓存：按具体伴奏隔离，命中后立即可用（仅该 v2219_aligned_ 作用域免重算）
        if (trackSnapshot != null && trackSnapshot.kind == TrackKind.PLATFORM_ACCOMP && currentTrack != null &&
            vocalCalOwnerTrackToken != myTrackToken
        ) {
            val alignedCached = runCatching {
                CacheManager.readLyric(target, com.ld.ktv.player.AccompanimentAudioAligner.alignedCacheScope(trackSnapshot))
                    ?.let { com.ld.ktv.source.LyricCacheCodec.parse(it) }
                    ?.let { LrcParser.cleanForSong(it.lines, target.name, target.singer) }
            }.getOrNull()
            if (alignedCached != null && LrcParser.isCompleteForAudio(alignedCached, audioDur)) {
                alignedLyricTrackToken = myTrackToken
                pendingLyricForTrackToken = -1
                applyLyric(Lyric(alignedCached), precise = true)
                return
            }
        }

        pendingLyricForTrackToken = myTrackToken
        lyricTask = Async.runInGroup("lyric", {
            // 0. 音轨尚未返回时，先用“歌手+基础歌名”并行预取网易云候选池（与 5sing 搜索同时跑，不串 Live/录音棚判断，筛版在交接后做）
            val preSearched: List<Song>? = if (trackSnapshot == null && myTrackToken == trackToken) {
                val q = com.ld.ktv.source.LyricFallback.presearchQuery(target, null, trackSourceIdOf(null))
                if (q.isNotBlank()) runCatching { neSource.search(q, 20) }.getOrNull() else null
            } else null

            // 1a. 若与伴奏解析并行启动、此刻音轨尚未返回：后台短暂交接等待（最长 6s，切歌/取消立即退出），不空跑错参数请求
            if (trackSnapshot == null && latchSnapshot.count > 0L) {
                val dl = System.currentTimeMillis() + 15_000L
                while (latchSnapshot.count > 0L && System.currentTimeMillis() < dl) {
                    if (Thread.currentThread().isInterrupted || myTrackToken != trackToken) {
                        throw java.util.concurrent.CancellationException("track token stale")
                    }
                    try {
                        latchSnapshot.await(100L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        throw java.util.concurrent.CancellationException("lyric wait interrupted")
                    }
                }
            }
            if (token != lyricToken || myTrackToken != trackToken || Thread.currentThread().isInterrupted) {
                throw java.util.concurrent.CancellationException("stale lyric task after latch")
            }
            val effTrack = (if (resolvedTrackForLyricToken == myTrackToken) resolvedTrackForLyric else null)
                ?: (if (trackSnapshot != null) trackSnapshot else (if (currentTrack != null && myTrackToken == trackToken) currentTrack else null))
            lyricBoundTrackKey = lyricTrackKeyOf(effTrack)
            // 点歌条目无参考时长时，最多再等播放器 2s 给出真实音频时长，提升同版匹配准确度
            if (target.durationMs <= 0L && resolvedAudioDurMs <= 0L) {
                val durDl = System.currentTimeMillis() + 2_000L
                while (resolvedAudioDurMs <= 0L && System.currentTimeMillis() < durDl) {
                    if (Thread.currentThread().isInterrupted || myTrackToken != trackToken) {
                        throw java.util.concurrent.CancellationException("dur wait stale")
                    }
                    try { Thread.sleep(100L) } catch (_: InterruptedException) {
                        throw java.util.concurrent.CancellationException("dur wait interrupted")
                    }
                }
            }
            val effTrackIdTag = trackSourceIdOf(effTrack)
            val effAudioDur = resolvedAudioDurMs.takeIf { it > 0L } ?: audioDur
            lastLyricRefDurMs = effAudioDur
            val effScope = lyricScopeFor(target, effTrack, effTrackIdTag, effAudioDur)
            val isOriginalNeTrack = effTrack != null && effTrack.kind == TrackKind.ORIGINAL &&
                effTrackIdTag == "netease" && target.sourceId == "netease"

            fun cleanNonEmpty(raw: Lyric?): Lyric? {
                if (raw == null || raw.isEmpty) return null
                val cl = LrcParser.cleanForSong(raw.lines, target.name, target.singer)
                return if (cl.isEmpty()) null else Lyric(cl)
            }
            fun saveCache(ly: Lyric) {
                if (token != lyricToken || myTrackToken != trackToken || Thread.currentThread().isInterrupted) return
                if (canCache && LrcParser.isCompleteForAudio(ly.lines, effAudioDur)) {
                    runCatching { CacheManager.writeLyric(target, com.ld.ktv.source.LyricCacheCodec.serialize(ly), effScope) }
                }
            }

            // 完整性门槛：宁可多试两个来源，也不把 10 行/13 秒片段词或残词直接贴上屏并写进缓存
            val bestPartials = ArrayList<Pair<Lyric, String>>(6)
            fun isCompleteLyric(ly: Lyric): Boolean = LrcParser.isCompleteForAudio(ly.lines, effAudioDur)
            fun considerCandidate(ly: Lyric?, tag: String): Pair<Lyric, String>? {
                if (ly == null || ly.isEmpty || ly.lines.isEmpty()) return null
                if (isCompleteLyric(ly)) return Pair(ly, tag)
                bestPartials.add(Pair(ly, tag))
                return null
            }

            val foundLyric: Pair<Lyric, String>? = run lyricFind@{
                if (effTrack != null && effTrack.kind == TrackKind.PLATFORM_ACCOMP) {
                    val vc = runCatching {
                        CacheManager.readLyric(target, com.ld.ktv.player.VocalReferenceCalibrator.vocalCalCacheScope(effTrack))
                            ?.let { com.ld.ktv.source.LyricCacheCodec.parse(it) }
                            ?.let { LrcParser.cleanForSong(it.lines, target.name, target.singer) }
                    }.getOrNull()
                    if (vc != null && isCompleteLyric(Lyric(vc))) return@lyricFind Pair(Lyric(vc), "vocal_cal_cache")
                    val ac = runCatching {
                        CacheManager.readLyric(target, com.ld.ktv.player.AccompanimentAudioAligner.alignedCacheScope(effTrack))
                            ?.let { com.ld.ktv.source.LyricCacheCodec.parse(it) }
                            ?.let { LrcParser.cleanForSong(it.lines, target.name, target.singer) }
                    }.getOrNull()
                    if (ac != null && isCompleteLyric(Lyric(ac))) return@lyricFind Pair(Lyric(ac), "cache_aligned")
                }
                // 1b. 交接后拿到精确作用域再查一次该音轨专属缓存（不读默认旧作用域覆盖网络结果）
                val scopedCached = runCatching { CacheManager.readLyric(target, effScope) }.getOrNull()
                if (scopedCached != null) {
                    val lc = cleanNonEmpty(com.ld.ktv.source.LyricCacheCodec.parseOrLrc(scopedCached))
                    if (lc != null && isCompleteLyric(lc)) return@lyricFind Pair(lc, "cache_exact")
                }

                val versionCtx = "${target.name} ${target.album}"
                val targetSinger = com.ld.ktv.source.SongMatch.resolveEffectiveSinger(
                    originOf(target).ifBlank { target.singer }, versionCtx
                )

                val accQuery = effTrack?.let { tr ->
                    if (tr.kind == TrackKind.PLATFORM_ACCOMP && tr.lyricHint != null) {
                        com.ld.ktv.source.LyricFallback.accompanimentQueryText(target, tr.lyricHint)
                    } else null
                }
                val queryTitle = accQuery?.first ?: target.name
                val queryAlbum = accQuery?.second ?: "${target.album} ${effTrack?.lyricHint?.album.orEmpty()}"
                // 2a. 酷狗逐字 KRC 优先：同音频 hash 直取 + 多关键词合并版本匹配
                val kgSource = runCatching { SourceManager.get("kugou") }.getOrNull()
                    ?.takeIf { it.id == "kugou" } as? com.ld.ktv.source.KugouSource
                if (kgSource != null) {
                    val kgHint = effTrack?.lyricHint?.takeIf { it.sourceId == "kugou" }
                    val kgAudioHash = kgHint?.extra?.get("hash")?.takeIf { it.isNotBlank() } ?: kgHint?.id.orEmpty()
                    var hashBoundComplete: Pair<Lyric, String>? = null
                    var hashLastStartMs = 0L
                    if (kgAudioHash.isNotBlank()) {
                        // 只认 man=no 精确绑定到该伴奏音频 hash 的 KRC；没有绑定词时不拿 man=yes 模糊猜词（防随机错版）
                        val lh = cleanNonEmpty(runCatching {
                            kgSource.lyricByHash(kgAudioHash, targetSinger, versionCtx, effAudioDur, budgetMs = 4_500L, allowFuzzy = false)
                        }.getOrNull())
                        hashLastStartMs = lh?.lines?.lastOrNull()?.timeMs ?: 0L
                        hashBoundComplete = considerCandidate(lh, "kugou_hash_lrc:${kgAudioHash.take(8)}")
                        // 2.2.11 原行为直通：绑定词完整且尾部覆盖足够（末句起点 >=75% 音频参考时长）时，保持与 2.2.11 完全一致
                        val tailOk = effAudioDur <= 0L || hashLastStartMs >= (effAudioDur * 0.75).toLong()
                        if (hashBoundComplete != null && tailOk) return@lyricFind hashBoundComplete
                    }
                    // 伴奏官方 KRC 基准必须按「软件显示的歌名/专辑版本 + 歌手」筛版，不混入 B站/5sing 视频标题里的和声/剪辑字样
                    val krcQTitle = if (effTrack?.kind == TrackKind.PLATFORM_ACCOMP) target.name else queryTitle
                    val krcQAlbum = if (effTrack?.kind == TrackKind.PLATFORM_ACCOMP) target.album else queryAlbum
                    val l = cleanNonEmpty(runCatching {
                        kgSource.lyricFor(krcQTitle, targetSinger, effAudioDur, albumHint = krcQAlbum)
                    }.getOrNull())
                    val lPair = considerCandidate(l, "kugou_lrc")
                    if (lPair != null) {
                        if (hashBoundComplete != null) {
                            val lLast = lPair.first.lines.lastOrNull()?.timeMs ?: 0L
                            if (lLast > hashLastStartMs) return@lyricFind lPair
                            return@lyricFind hashBoundComplete
                        }
                        return@lyricFind lPair
                    }
                    // lyricFor 未找到完整词时，若绑定词本身完整（仅尾句占比略短）仍回退绑定词，绝不比 2.2.11 更差
                    if (hashBoundComplete != null) return@lyricFind hashBoundComplete
                }

                // 2. 网易云原曲分支：直接按该版本精确 id 拉取（不跨 Live/录音棚版本）
                if (isOriginalNeTrack) {
                    val l = cleanNonEmpty(runCatching { source.lyric(target) }.getOrNull())
                    considerCandidate(l, "ne_exact:${target.id}")?.let { return@lyricFind it }
                }

                // 2b. 网易云伴奏条目自带完整 LRC 时与伴奏同轴，但同样必须过完整性门槛
                val hint0 = effTrack?.lyricHint
                if (effTrack != null && effTrack.kind == TrackKind.PLATFORM_ACCOMP &&
                    hint0 != null && hint0.sourceId == "netease"
                ) {
                    val l = cleanNonEmpty(runCatching { neSource.lyric(hint0) }.getOrNull())
                    considerCandidate(l, "ne_accomp_lrc:${hint0.id}")?.let { return@lyricFind it }
                }

                // 3. 非 bz 的 5sing 原唱条目（yc/fc）自带 LRC
                val hint = effTrack?.lyricHint
                val hintType = hint?.extra?.get("type").orEmpty()
                if (hint != null && hintType in setOf("yc", "fc") && effTrack?.kind != TrackKind.PLATFORM_ACCOMP) {
                    val l = cleanNonEmpty(runCatching { SourceManager.get(hint.sourceId).lyric(hint) }.getOrNull())
                    considerCandidate(l, "hint_lrc:${hint.id}")?.let { return@lyricFind it }
                }

                // 4. 网易云/LRCLIB 同版歌词匹配
                val matched = runCatching {
                    com.ld.ktv.source.LyricFallback.lyricForTrack(
                        target.copy(name = queryTitle, album = queryAlbum), hint, effTrackIdTag, effAudioDur, neSource, tryLrclib, preSearched
                    )
                }.getOrNull()
                if (matched != null) {
                    val l = cleanNonEmpty(matched.lyric)
                    considerCandidate(l, "matched:${matched.candidateId}")?.let { return@lyricFind it }
                }

                // 5. 目标条目自身来源歌词
                if (!(target.sourceId == "fivesing" && effTrack?.kind == TrackKind.PLATFORM_ACCOMP)) {
                    val l = cleanNonEmpty(runCatching { source.lyric(target) }.getOrNull())
                    considerCandidate(l, "target_src:${target.id}")?.let { return@lyricFind it }
                }

                // 6. 所有来源均未找到“完整词”时，从非空候选里挑最优（逐字 KRC 数优先 > 行数最多 > 尾句最接近音频尾部），绝不拿第一条碎片敷衍
                val best = bestPartials.maxWithOrNull(
                    compareBy<Pair<Lyric, String>> { it.first.lines.count { ln -> ln.krcCurve != null } }
                        .thenBy { it.first.lines.size }
                        .thenBy {
                            val last = it.first.lines.lastOrNull()?.timeMs ?: 0L
                            if (effAudioDur > 0L) -kotlin.math.abs(last - effAudioDur) else last
                        }
                )
                best?.also { saveCache(it.first) }
            }
            if (foundLyric != null && foundLyric.second != "cache_exact") {
                saveCache(foundLyric.first)
            }
            foundLyric
            Pair(foundLyric, effScope)
        }) { result ->
            if (token == lyricToken) pendingLyricForTrackToken = -1
            if (isFinishing || exiting || token != lyricToken || myTrackToken != trackToken ||
                identity != SongMatch.cacheIdentity(song)
            ) return@runInGroup
            val wrapped = result.getOrNull()
            val pair = wrapped?.first
            val scope = wrapped?.second.orEmpty()
            if (pair != null && !pair.first.isEmpty) {
                DiagLog.i(
                    "LYRIC_OK",
                    "src=${pair.second} lines=${pair.first.lines.size} firstMs=${pair.first.lines.first().timeMs} scope=$scope"
                )
                val curTr = resolvedTrackForLyric ?: currentTrack
                val isAccompTrack = curTr?.kind == TrackKind.PLATFORM_ACCOMP
                val vcSession = activeVocalCal
                if (vocalCalOwnerTrackToken == myTrackToken && vcSession != null &&
                    vcSession.closedBackToAccomp && !vcSession.cancelled && isAccompTrack
                ) {
                    vcSession.lastPair = pair
                    applyVocalCalibratedLyricNow(vcSession, pair, curTr, myTrackToken, saveCacheNow = true, toast = true)
                } else if (isAccompTrack || pair.second == "cache_aligned") {
                    applyLyric(pair.first, precise = true)
                    val boundToAccAudio = com.ld.ktv.player.VocalReferenceCalibrator.isBoundToAccompAxis(pair.second)
                    DiagLog.i("LYRIC_OFFICIAL_BASELINE", "伴奏歌词采用官方KRC基准轴 tag=${pair.second} firstMs=${pair.first.lines.first().timeMs} bound=$boundToAccAudio")
                    if (!boundToAccAudio) {
                        maybeRematchColdSongOrProbeFirstSound(pair.first, pair.second, target, curTr!!, token, myTrackToken, identity)
                    }
                } else {
                    applyLyric(pair.first, precise = false)
                    activeVocalCal?.let { s ->
                        if (!s.closedBackToAccomp && !s.cancelled && myTrackToken == trackToken && !s.refLyricTag.startsWith("kugou_hash_lrc:")) {
                            s.refLyric = pair.first
                            s.refLyricTag = pair.second
                        }
                    }
                }
            } else if (!lyricLoaded) {
                DiagLog.w("LYRIC_MISS", "无可用歌词 scope=$scope")
                lyricsView.setLyric(Lyric.EMPTY, "暂无歌词")
            }
        }
    }

    // ---------- 2.2.23 原唱基准校准实现 ----------

    private fun handleVocalCalibrationUserToggle(targetAccomp: Boolean, posNow: Long): Long {
        val s = activeVocalCal
        if (targetAccomp) {
            if (s != null && !s.cancelled && !s.closedBackToAccomp &&
                s.songIdentity == SongMatch.cacheIdentity(song)
            ) {
                val origNow = resolveOrigPositionNow(s, posNow)
                val provisional = s.map ?: s.initialMap
                    ?: com.ld.ktv.player.VocalReferenceCalibrator.TimeMap.constant(s.accPosAtSwitchMs - s.origStartPosMs)
                val targetAcc = provisional.origToAcc(origNow).coerceAtLeast(0L)
                s.closedBackToAccomp = true
                s.closeOrigPosMs = origNow
                s.targetAccPosAtCloseMs = targetAcc
                s.provisionalOffsetAtCloseMs = provisional.offsetAtOrig(origNow)
                if (s.map == null) s.map = provisional
                tempoCatchUpSpeed = 1f
                stopOrigPosSampler()
                DiagLog.i(
                    "VOCAL_CAL_CLOSE",
                    "关原唱作为一次校准 origPos=${origNow}ms 伴奏落点=${targetAcc}ms " +
                        "b=${provisional.interceptMs.toInt()}ms measured=${s.mapIsMeasured}"
                )
                return targetAcc
            }
            if (s == null || s.closedBackToAccomp || s.songIdentity != SongMatch.cacheIdentity(song)) {
                stopAccompCatchUpLoop(restoreSpeed = true)
            }
            return posNow
        }

        // 开原唱
        stopAccompCatchUpLoop(restoreSpeed = true)
        if (s != null && !s.cancelled && !s.closedBackToAccomp &&
            s.songIdentity == SongMatch.cacheIdentity(song)
        ) return posNow

        val cur = currentTrack
        if (cur != null && cur.kind == TrackKind.PLATFORM_ACCOMP) {
            s?.cancelled = true
            vocalCalMapTask?.cancel()
            Async.cancelGroup("vocalCal")
            val cachedMap = runCatching { com.ld.ktv.player.VocalReferenceAligner.readCachedMap(applicationContext, cur) }.getOrNull()
            val origSeek = (cachedMap?.accToOrig(posNow) ?: posNow).coerceAtLeast(0L)
            val fresh = VocalCalSession(
                id = ++vocalCalSeq,
                songIdentity = SongMatch.cacheIdentity(song),
                accTrack = cur,
                accPosAtSwitchMs = posNow,
                origStartPosMs = origSeek,
                initialMap = cachedMap,
                map = cachedMap
            )
            activeVocalCal = fresh
            vocalCalOwnerTrackToken = -1
            startOrigPosSampler(fresh)
            DiagLog.i("VOCAL_CAL_OPEN", "开原唱开启校准会话 accPos=${posNow}ms origSeek=${origSeek}ms 有缓存映射=${cachedMap != null}")
            return origSeek
        }
        return posNow
    }

    private fun resolveOrigPositionNow(s: VocalCalSession, posNow: Long): Long {
        val now = android.os.SystemClock.elapsedRealtime()
        if (posNow > 0L) return posNow
        if (s.lastOrigPosMs > 0L && now - s.lastOrigSampleWallMs in 0L..5_000L) {
            return (s.lastOrigPosMs + (now - s.lastOrigSampleWallMs)).coerceAtLeast(0L)
        }
        return maxOf(posNow, s.origStartPosMs).coerceAtLeast(0L)
    }

    private fun startOrigPosSampler(s: VocalCalSession) {
        stopOrigPosSampler()
        val r = object : Runnable {
            override fun run() {
                if (activeVocalCal !== s || s.cancelled || s.closedBackToAccomp || exiting || isFinishing) {
                    if (origPosSamplerRunnable === this) origPosSamplerRunnable = null
                    return
                }
                if (::player.isInitialized && player.currentPosition > 0L) {
                    s.lastOrigPosMs = player.currentPosition
                    s.lastOrigSampleWallMs = android.os.SystemClock.elapsedRealtime()
                }
                handler.postDelayed(this, 300L)
            }
        }
        origPosSamplerRunnable = r
        handler.postDelayed(r, 300L)
    }

    private fun stopOrigPosSampler() {
        origPosSamplerRunnable?.let { handler.removeCallbacks(it) }
        origPosSamplerRunnable = null
    }

    private fun startVocalCalMapMeasure(s: VocalCalSession, origTrack: Track) {
        if (s.mapMeasureStarted || s.cancelled || s.closedBackToAccomp) return
        s.mapMeasureStarted = true
        vocalCalMapTask?.cancel()
        Async.cancelGroup("vocalCal")
        val appCtx = applicationContext
        val stopFlag = { s.cancelled || Thread.currentThread().isInterrupted }
        val task = Async.runInGroup("vocalCal", {
            com.ld.ktv.player.VocalReferenceAligner.measureTimeMap(appCtx, s.accTrack, origTrack, stopFlag)
        }) { result ->
            onVocalCalMapMeasured(s, result.getOrNull())
        }
        vocalCalMapTask = task
    }

    private fun onVocalCalMapMeasured(s: VocalCalSession, measured: com.ld.ktv.player.VocalReferenceCalibrator.TimeMap?) {
        if (measured == null) {
            DiagLog.i("VOCAL_CAL_MAP_MISS", "实测映射未出可用结果，保持本次连续/缓存映射继续播放")
            return
        }
        runCatching { com.ld.ktv.player.VocalReferenceAligner.writeCachedMap(applicationContext, s.accTrack, measured) }
        if (s.cancelled || activeVocalCal !== s || s.songIdentity != SongMatch.cacheIdentity(song)) return
        val oldOffset = (s.map ?: com.ld.ktv.player.VocalReferenceCalibrator.TimeMap.constant(s.provisionalOffsetAtCloseMs))
            .offsetAtOrig(s.closeOrigPosMs)
        val newOffset = measured.offsetAtOrig(s.closeOrigPosMs)
        s.map = measured
        s.mapIsMeasured = true
        DiagLog.i(
            "VOCAL_CAL_MAP_READY",
            "实测映射就绪 b=${measured.interceptMs.toInt()}ms scale=${"%.4f".format(measured.scale)} " +
                "锚点偏移=${newOffset}ms closedBack=${s.closedBackToAccomp}"
        )
        if (s.closedBackToAccomp && !exiting && !isFinishing &&
            currentTrack?.kind == TrackKind.PLATFORM_ACCOMP && vocalCalOwnerTrackToken == trackToken
        ) {
            val deltaShift = newOffset - oldOffset
            applyVocalCalibratedLyricNow(s, s.lastPair, currentTrack, trackToken, saveCacheNow = true, toast = true)
            val now = android.os.SystemClock.elapsedRealtime()
            if (catchUpTracker != null && catchUpRunnable != null) {
                if (deltaShift != 0L) catchUpTracker?.shiftExpectedBy(deltaShift, now)
            } else if (kotlin.math.abs(deltaShift) > com.ld.ktv.player.VocalReferenceCalibrator.TOLERANCE_MS) {
                val curPos = if (::player.isInitialized) player.currentPosition.coerceAtLeast(0L) else 0L
                startAccompCatchUpLoop(s, trackToken, curPos + deltaShift)
            }
        }
    }

    private fun applyVocalCalibratedLyricNow(
        s: VocalCalSession,
        pair: Pair<Lyric, String>?,
        track: Track?,
        myTrackToken: Int,
        saveCacheNow: Boolean,
        toast: Boolean
    ) {
        if (s.cancelled || exiting || isFinishing || myTrackToken != trackToken) return
        val ref = s.refLyric?.takeIf { it.lines.isNotEmpty() }
        val chosen = (when {
            ref != null -> Pair(ref, true)
            pair != null && pair.second != "vocal_cal_cache" &&
                !com.ld.ktv.player.VocalReferenceCalibrator.isBoundToAccompAxis(pair.second) -> Pair(pair.first, true)
            pair != null -> Pair(pair.first, false)
            else -> null
        } ?: return)
        val map = s.map ?: com.ld.ktv.player.VocalReferenceCalibrator.TimeMap.constant(s.provisionalOffsetAtCloseMs)
        val mapped = if (chosen.second) {
            com.ld.ktv.player.VocalReferenceCalibrator.mapOrigLyricToAccomp(chosen.first, map, s.closeOrigPosMs)
        } else chosen.first
        if (mapped.lines.isEmpty()) return

        val wasApplied = s.calibratedAppliedOnce
        applyLyric(mapped, precise = true)
        s.calibratedAppliedOnce = true
        if (saveCacheNow && track != null && canCacheLyric() && lyricLines.isNotEmpty()) {
            runCatching {
                CacheManager.writeLyric(
                    song,
                    com.ld.ktv.source.LyricCacheCodec.serialize(Lyric(lyricLines)),
                    com.ld.ktv.player.VocalReferenceCalibrator.vocalCalCacheScope(track)
                )
            }
        }
        DiagLog.i(
            "VOCAL_CAL_LYRIC",
            "歌词跟原唱时间轴 off=${map.offsetAtOrig(s.closeOrigPosMs)}ms origAxis=${chosen.second} " +
                "lines=${mapped.lines.size} firstMs=${mapped.lines.firstOrNull()?.timeMs}"
        )
        if (toast && !wasApplied) Snack.show(this, "已按原唱校准歌词与伴奏")
    }

    private fun startAccompCatchUpLoop(s: VocalCalSession, myTrackToken: Int, initialExpectedAccMs: Long) {
        stopAccompCatchUpLoop(restoreSpeed = true)
        val tracker = com.ld.ktv.player.VocalReferenceCalibrator.CatchUpTracker(initialExpectedAccMs)
        catchUpTracker = tracker
        val startWall = android.os.SystemClock.elapsedRealtime()
        val r = object : Runnable {
            override fun run() {
                if (catchUpRunnable !== this || catchUpTracker !== tracker) return
                val valid = !s.cancelled && s.closedBackToAccomp && myTrackToken == trackToken &&
                    !exiting && !isFinishing && !playerReleased && ::player.isInitialized &&
                    currentTrack?.kind == TrackKind.PLATFORM_ACCOMP
                if (!valid) {
                    stopAccompCatchUpLoop(restoreSpeed = true)
                    return
                }
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - startWall > 12_000L) {
                    DiagLog.i("VOCAL_CAL_SYNC_TIMEOUT", "校准追赶达12s保护上限，恢复1.0x正常播放 pos=${player.currentPosition}")
                    stopAccompCatchUpLoop(restoreSpeed = true)
                    return
                }
                val action = tracker.onTick(
                    now, player.isPlaying, player.currentPosition.coerceAtLeast(0L)
                )
                when (action) {
                    null -> handler.postDelayed(this, 150L)
                    is com.ld.ktv.player.VocalReferenceCalibrator.CatchUpAction.HoldNormal -> {
                        if (tempoCatchUpSpeed != 1f) {
                            tempoCatchUpSpeed = 1f
                            applyKey()
                        }
                        if (tracker.finished) {
                            DiagLog.i("VOCAL_CAL_SYNCED", "伴奏已追平原唱基准轴 pos=${player.currentPosition} 恢复1.0x")
                            catchUpTracker = null
                            catchUpRunnable = null
                            return
                        }
                        handler.postDelayed(this, 150L)
                    }
                    is com.ld.ktv.player.VocalReferenceCalibrator.CatchUpAction.Speed -> {
                        if (kotlin.math.abs(tempoCatchUpSpeed - action.speed) > 0.004f) {
                            tempoCatchUpSpeed = action.speed
                            applyKey()
                            DiagLog.i(
                                "VOCAL_CAL_SPEED",
                                if (action.speed > 1f) "伴奏偏慢→拉快速度=${action.speed}" else "伴奏略快→轻缓拉回速度=${action.speed}"
                            )
                        }
                        handler.postDelayed(this, 120L)
                    }
                    is com.ld.ktv.player.VocalReferenceCalibrator.CatchUpAction.Seek -> {
                        val before = player.currentPosition
                        runCatching { player.seekTo(action.targetMs) }
                        DiagLog.i("VOCAL_CAL_PULLBACK", "伴奏位置偏差拉齐 seek ${before}ms -> ${action.targetMs}ms")
                        handler.postDelayed(this, 150L)
                    }
                }
            }
        }
        catchUpRunnable = r
        handler.post(r)
    }

    private fun stopAccompCatchUpLoop(restoreSpeed: Boolean) {
        catchUpRunnable?.let { handler.removeCallbacks(it) }
        catchUpRunnable = null
        catchUpTracker = null
        val hadNonNormal = tempoCatchUpSpeed != 1f
        tempoCatchUpSpeed = 1f
        if (restoreSpeed && hadNonNormal && ::player.isInitialized && !playerReleased) {
            runCatching { applyKey() }
        }
    }

    private fun cancelVocalCalibrationSession(resetTempoOnPlayer: Boolean) {
        activeVocalCal?.cancelled = true
        activeVocalCal = null
        vocalCalMapTask?.cancel()
        vocalCalMapTask = null
        Async.cancelGroup("vocalCal")
        stopOrigPosSampler()
        stopAccompCatchUpLoop(restoreSpeed = resetTempoOnPlayer)
        vocalCalOwnerTrackToken = -1
    }

    /**
     * 轻量首声推算（2.2.22）：只取伴奏与原唱前段音频，解码到「第 1 声响起」即停，按
     * offset = 伴奏第 1 声时刻 - 原唱第 1 声时刻 整体平移酷狗官方 KRC（含逐字曲线），不改逐字间隔。
     */
    /**
     * 2.2.30：只在 2.2.23 原「非绑定伴奏歌词首声探测」入口上做扩展——
     * 先跑极冷门歌整句级错配严格门槛（双独立窗口组互证、纯常数偏移 2.5s~20s）；
     * 命中则整体常数平移（不拉伸逐字间隔），否则原封不动执行 2.2.23 的 ±2s 首声差探测。
     * 官方 hash 绑定词（kugou_hash_lrc）与网易云伴奏词（ne_accomp_lrc）在调用前已被 boundToAccAudio 拦截，绝不进入本函数。
     */
    private fun maybeRematchColdSongOrProbeFirstSound(
        baseLyric: Lyric,
        srcTag: String,
        target: Song,
        accTr: Track,
        token: Int,
        myTrackToken: Int,
        identity: String
    ) {
        if (vocalCalOwnerTrackToken == myTrackToken) return
        val tr = resolvedTrackForLyric ?: currentTrack
        if (tr == null || tr.kind != TrackKind.PLATFORM_ACCOMP || tr.url != accTr.url) return
        lyricAlignTask?.cancel()
        Async.cancelGroup("lyricAlign")
        val appCtx = applicationContext
        lyricAlignTask = Async.runInGroup("lyricAlign", lyricAlignExecutor, {
            val stopFlag = {
                Thread.currentThread().isInterrupted || token != lyricToken || myTrackToken != trackToken
            }
            if (stopFlag()) return@runInGroup null
            val kg = runCatching { SourceManager.get("kugou") }.getOrNull() as? com.ld.ktv.source.KugouSource
                ?: return@runInGroup null
            val dur = resolvedAudioDurMs.takeIf { it > 0L } ?: lastLyricRefDurMs
            val durTarget = if (dur > 0L) dur else target.durationMs
            val isLive = com.ld.ktv.source.VersionMatch.isLive("${target.name} ${target.album}")
            val singerTerm = com.ld.ktv.source.SongMatch.resolveEffectiveSinger(originOf(target).ifBlank { target.singer }, target.name)
            val ref = runCatching {
                kg.findAlignmentRefItems(target.name, singerTerm, durTarget, isLive, target.album)
                    .firstOrNull { !it.isAccompanimentBridge }
            }.getOrNull()
            val playable = ref?.let { r -> runCatching { kg.playableUrlAndHeadersForHash(r.hash, r.durationSec) }.getOrNull() }
                ?: return@runInGroup null
            if (stopFlag()) return@runInGroup null

            var coldShift: Long? = null
            if (ColdSongRematchGate.isEligibleLyricTag(srcTag) &&
                coldRematchAttemptedUrl != tr.url &&
                !com.ld.ktv.player.AccompanimentAudioAligner.isRobolectricEnvForAlign()
            ) {
                coldRematchAttemptedUrl = tr.url
                coldShift = measureColdSongConstantShift(appCtx, tr, playable.first, playable.second, stopFlag)
            }
            if (stopFlag()) return@runInGroup null
            if (coldShift != null && coldShift != 0L) {
                Pair(coldShift, true)
            } else {
                val off = runCatching {
                    com.ld.ktv.player.OfficialKrcTimeline.probeFirstSoundOffsetMs(
                        tr.url, tr.headers, playable.first, playable.second, appCtx.cacheDir, stopFlag
                    )
                }.getOrDefault(0L)
                if (off != 0L) Pair(off, false) else Pair(0L, false)
            }
        }) { result ->
            val pairRes = result.getOrNull()
            if (pairRes != null && pairRes.first != 0L && !exiting && !isFinishing && token == lyricToken && myTrackToken == trackToken &&
                identity == SongMatch.cacheIdentity(song) && (resolvedTrackForLyric ?: currentTrack)?.url == tr.url &&
                (resolvedTrackForLyric ?: currentTrack)?.kind == TrackKind.PLATFORM_ACCOMP &&
                vocalCalOwnerTrackToken != myTrackToken
            ) {
                val off = pairRes.first
                val isCold = pairRes.second
                val shifted = if (isCold) {
                    com.ld.ktv.player.LyricAudioAligner.shiftLyric(baseLyric, 1.0, off.toDouble())
                } else {
                    com.ld.ktv.player.OfficialKrcTimeline.applyGlobalOffset(baseLyric, off)
                }
                applyLyric(shifted, precise = true)
                alignedLyricTrackToken = myTrackToken
                if (isCold) {
                    DiagLog.i("LYRIC_COLD_REMATCH", "极冷门歌整句错轴重配 shift=${off}ms src=$srcTag firstMs=${shifted.lines.firstOrNull()?.timeMs}")
                } else {
                    DiagLog.i("LYRIC_OFFICIAL_SHIFT", "按首声差整体平移官方KRC ${off}ms firstMs=${shifted.lines.firstOrNull()?.timeMs}")
                }
                if (canCacheLyric()) {
                    runCatching {
                        CacheManager.writeLyric(
                            target,
                            com.ld.ktv.source.LyricCacheCodec.serialize(shifted),
                            com.ld.ktv.player.AccompanimentAudioAligner.alignedCacheScope(tr)
                        )
                    }
                }
            } else if (pairRes != null && !exiting && !isFinishing && token == lyricToken && myTrackToken == trackToken) {
                alignedLyricTrackToken = myTrackToken
            }
        }
    }

    /** 两路并行解码前 140s 音频，纯计算交由 [ColdSongRematchGate]；超时/切歌立即放弃并中断下载。 */
    private fun measureColdSongConstantShift(
        ctx: android.content.Context,
        accTr: Track,
        origUrl: String,
        origHeaders: Map<String, String>,
        stopFlag: () -> Boolean
    ): Long? {
        val aborted = java.util.concurrent.atomic.AtomicBoolean(false)
        val cancelled = { aborted.get() || stopFlag() || Thread.currentThread().isInterrupted }
        val fAcc = java.util.concurrent.FutureTask {
            com.ld.ktv.player.AccompanimentAudioAligner.downloadAudioPreview(ctx, accTr.url, accTr.headers, accTr.localFile, 140, cancelled)
        }
        val fOrig = java.util.concurrent.FutureTask {
            com.ld.ktv.player.AccompanimentAudioAligner.downloadAudioPreview(ctx, origUrl, origHeaders, null, 140, cancelled)
        }
        try {
            Thread(fAcc, "cold-rematch-acc").apply { isDaemon = true }.start()
            Thread(fOrig, "cold-rematch-orig").apply { isDaemon = true }.start()
            val deadline = System.currentTimeMillis() + 18_000L
            while ((!fAcc.isDone || !fOrig.isDone) && System.currentTimeMillis() < deadline) {
                if (cancelled()) return null
                Thread.sleep(80L)
            }
            if (!fAcc.isDone || !fOrig.isDone || cancelled()) return null
            val accPcm = runCatching { fAcc.get(100L, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull()
            val origPcm = runCatching { fOrig.get(100L, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull()
            if (accPcm == null || origPcm == null || cancelled()) return null
            val af = com.ld.ktv.player.LyricAudioAligner.extractFeatures(accPcm.pcm, com.ld.ktv.player.LyricAudioAligner.TARGET_SR)
            val of = com.ld.ktv.player.LyricAudioAligner.extractFeatures(origPcm.pcm, com.ld.ktv.player.LyricAudioAligner.TARGET_SR)
            if (af == null || of == null) return null
            return ColdSongRematchGate.measure(of, af)
        } catch (_: Throwable) {
            return null
        } finally {
            aborted.set(true)
            fAcc.cancel(true)
            fOrig.cancel(true)
        }
    }

    private fun maybeProbeFirstSoundOffset(
        baseLyric: Lyric,
        target: Song,
        accTr: Track,
        token: Int,
        myTrackToken: Int,
        identity: String
    ) {
        if (vocalCalOwnerTrackToken == myTrackToken) return
        val tr = resolvedTrackForLyric ?: currentTrack
        if (tr == null || tr.kind != TrackKind.PLATFORM_ACCOMP || tr.url != accTr.url) return
        lyricAlignTask?.cancel()
        Async.cancelGroup("lyricAlign")
        lyricAlignTask = Async.runInGroup("lyricAlign", lyricAlignExecutor, {
            val kg = runCatching { SourceManager.get("kugou") }.getOrNull() as? com.ld.ktv.source.KugouSource
                ?: return@runInGroup null
            val dur = resolvedAudioDurMs.takeIf { it > 0L } ?: lastLyricRefDurMs
            val durTarget = if (dur > 0L) dur else target.durationMs
            val isLive = com.ld.ktv.source.VersionMatch.isLive("${target.name} ${target.album}")
            val singerTerm = com.ld.ktv.source.SongMatch.resolveEffectiveSinger(originOf(target).ifBlank { target.singer }, target.name)
            val stopFlag = {
                Thread.currentThread().isInterrupted || token != lyricToken || myTrackToken != trackToken
            }
            if (stopFlag()) return@runInGroup null
            val ref = runCatching {
                kg.findAlignmentRefItems(target.name, singerTerm, durTarget, isLive, target.album)
                    .firstOrNull { !it.isAccompanimentBridge }
            }.getOrNull() ?: return@runInGroup null
            val playable = runCatching { kg.playableUrlAndHeadersForHash(ref.hash, ref.durationSec) }.getOrNull()
                ?: return@runInGroup null
            if (stopFlag()) return@runInGroup null
            val off = com.ld.ktv.player.OfficialKrcTimeline.probeFirstSoundOffsetMs(
                tr.url, tr.headers, playable.first, playable.second, applicationContext.cacheDir, stopFlag
            )
            off
        }) { result ->
            val off = result.getOrNull()
            if (off != null && off != 0L && !exiting && !isFinishing && token == lyricToken && myTrackToken == trackToken &&
                identity == SongMatch.cacheIdentity(song) && (resolvedTrackForLyric ?: currentTrack)?.url == tr.url &&
                (resolvedTrackForLyric ?: currentTrack)?.kind == TrackKind.PLATFORM_ACCOMP
            ) {
                val shifted = com.ld.ktv.player.OfficialKrcTimeline.applyGlobalOffset(baseLyric, off)
                applyLyric(shifted, precise = true)
                alignedLyricTrackToken = myTrackToken
                DiagLog.i("LYRIC_OFFICIAL_SHIFT", "按首声差整体平移官方KRC ${off}ms firstMs=${shifted.lines.firstOrNull()?.timeMs}")
                if (canCacheLyric()) {
                    runCatching {
                        CacheManager.writeLyric(
                            target,
                            com.ld.ktv.source.LyricCacheCodec.serialize(shifted),
                            com.ld.ktv.player.AccompanimentAudioAligner.alignedCacheScope(tr)
                        )
                    }
                }
            } else if (off != null && !exiting && !isFinishing && token == lyricToken && myTrackToken == trackToken) {
                alignedLyricTrackToken = myTrackToken
            }
        }
    }

    private fun canCacheLyric(): Boolean = runCatching { CacheManager.cacheAllowed(applicationContext) }.getOrDefault(false)

    /**
     * 非「伴奏自身干净绑定 KRC」的伴奏歌词：后台拉酷狗逐字 KRC 与参照音频做声学对齐。
     * 高置信通过后才整体替换（逐字曲线每个点同步按线性模型变换）并写入无损缓存；任何失败保持现有歌词不动。
     */
    private fun maybeStartAcousticLyricAlignment(
        pair: Pair<Lyric, String>,
        target: Song,
        token: Int,
        myTrackToken: Int,
        identity: String
    ) {
        // 2.2.22 起停用分段 DTW 声学重映射：实测会把官方 KRC 行时间扭歪并污染缓存，统一走官方 KRC 基准轴
        return
        if (pair.second == "cache_aligned") {
            alignedLyricTrackToken = myTrackToken
            return
        }
        // 与工程既有 Robolectric 短路约定一致：离线 JVM 单测不自动启动真实音频下载与硬解码，生产电视端正常执行
        if (com.ld.ktv.player.AccompanimentAudioAligner.isRobolectricEnvForAlign()) return
        if (alignedLyricTrackToken == myTrackToken) return
        val tr = (resolvedTrackForLyric ?: currentTrack)?.takeIf { it.kind == TrackKind.PLATFORM_ACCOMP }
        if (tr == null) {
            DiagLog.w("LYRIC_AC_ALIGN_SKIP", "当前无平台伴奏音轨，跳过声学对齐 trackKind=${(resolvedTrackForLyric ?: currentTrack)?.kind}")
            return
        }
        val curLyric = pair.first
        if (curLyric.lines.isEmpty()) return
        DiagLog.i("LYRIC_AC_ALIGN_START", "启动伴奏声学逐字校准 src=${pair.second} lines=${curLyric.lines.size} acc=${accTrackLabel(tr)}")
        val dur = resolvedAudioDurMs.takeIf { it > 0L } ?: lastLyricRefDurMs

        // 2.2.18 起所有非已核验歌词（含酷狗绑定词）均后台做一次声学核验：已吻合则保持不动并写核验缓存，偏差大才替换

        val accTrackForTask = tr
        val curSnapshot = curLyric
        val durForAlign = dur.takeIf { it > 0L } ?: target.durationMs
        lyricAlignTask?.cancel()
        Async.cancelGroup("lyricAlign")
        lyricAlignTask = Async.runInGroup("lyricAlign", lyricAlignExecutor, {
            val kg = runCatching { SourceManager.get("kugou") }.getOrNull() as? com.ld.ktv.source.KugouSource
                ?: return@runInGroup null
            val accQ = accTrackForTask.lyricHint?.let {
                com.ld.ktv.source.LyricFallback.accompanimentQueryText(target, it)
            }
            val qTitle = accQ?.first ?: target.name
            val qAlbum = accQ?.second ?: "${target.album} ${accTrackForTask.lyricHint?.album.orEmpty()}"
            val qSinger = com.ld.ktv.source.SongMatch.resolveEffectiveSinger(
                originOf(target).ifBlank { target.singer }, "$qTitle $qAlbum"
            )
            val out = com.ld.ktv.player.AccompanimentAudioAligner.compute(
                applicationContext, target, accTrackForTask, durForAlign, qTitle, qSinger, curSnapshot, kg, 300_000L
            ) {
                Thread.currentThread().isInterrupted || token != lyricToken || myTrackToken != trackToken
            }
            val canCacheNow = runCatching { CacheManager.cacheAllowed(applicationContext) }.getOrDefault(false)
            if (out != null) out to canCacheNow else null
        }) { result ->
            val resPair = result.getOrNull()
            val out = resPair?.first
            if (out != null && !exiting && !isFinishing && token == lyricToken && myTrackToken == trackToken &&
                identity == SongMatch.cacheIdentity(song) && alignedLyricTrackToken != myTrackToken
            ) {
                if (out.changed) applyLyric(out.lyric, precise = true)
                alignedLyricTrackToken = myTrackToken
                if (resPair.second) {
                    runCatching {
                        CacheManager.writeLyric(
                            target,
                            com.ld.ktv.source.LyricCacheCodec.serialize(out.lyric),
                            com.ld.ktv.player.AccompanimentAudioAligner.alignedCacheScope(accTrackForTask)
                        )
                    }
                }
                DiagLog.i("LYRIC_OK", "src=ac_aligned:${out.refHash.take(8)} lines=${out.lyric.lines.size} firstMs=${out.lyric.lines.firstOrNull()?.timeMs}")
            }
        }
    }

    private fun applyLyric(lyric: Lyric) = applyLyric(lyric, false)

    private fun applyLyric(lyric: Lyric, precise: Boolean) {
        val cleaned = LrcParser.cleanForSong(lyric.lines, song.name, song.singer)
            .asSequence()
            .sortedBy { it.timeMs }
            .distinctBy { it.timeMs to it.text }
            .take(800)
            .toList()
        val cleanLyric = Lyric(cleaned)
        lyricLoaded = !cleanLyric.isEmpty
        firstLineMs = cleanLyric.lines.firstOrNull()?.timeMs ?: -1L
        lyricLines = cleanLyric.lines
        // 气泡与歌词共用同一时间轴数组；句尾优先用逐字 KRC 的真实演唱结束时间，配合 >=10s 真间奏门槛杜绝每句冒泡
        bubbleTimes = LongArray(cleanLyric.lines.size) { cleanLyric.lines[it].timeMs }
        bubbleTexts = cleanLyric.lines.map { it.text }
        val exactEnds = LongArray(cleanLyric.lines.size) { cleanLyric.lines[it].endMs }
        bubbleEnds = BubbleTiming.estimateEndTimes(bubbleTimes, bubbleTexts, exactEnds)
        // 气泡规则对所有音源一致生效（酷狗、5sing、网易云等统一开启）
        bubbleEnabled = LyricsFlow.bubbleBranchEnabled(trackSourceIdOf(currentTrack), song.sourceId)
        resetBubbleState()
        val genderMode = com.ld.ktv.player.SingerGender.modeFor(originOf(song).ifBlank { song.singer }, song.name, cleanLyric.lines)
        lyricsView.setGenderMode(genderMode)
        // 稠密声学对齐歌词已直接对齐到伴奏音频时钟（逐字曲线每点已映射），不再叠加旧版经验性 +180ms 提前量；
        // 未经过声学校准的普通 KRC 仍保留原 180ms 补偿，避免既有试听习惯倒退。
        // 酷狗 KRC 逐字曲线本身按对应音频标注，不再叠加 +180ms 猜测偏移；精确校准结果同样为 0
        lyricsView.globalOffsetMs = 0L
        lyricsView.setLyric(cleanLyric, if (cleanLyric.isEmpty) "暂无歌词" else "")
    }

    // ---------- 播放中枢 ----------

    private fun syncFromHub() {
        val s = PlaybackHub.state
        if (s.song != null && s.song.id != song.id) {
            switchSong(s.song)
            return
        }
        syncing = true
        volumeBar.progress = s.volume
        syncing = false
        if (::player.isInitialized) player.volume = s.volume / 100f
        if (s.key != keyOffset) {
            keyOffset = s.key
            applyKey()
        }
        if (s.accompaniment != accompanimentMode && s.phase == PlaybackHub.Phase.READY) {
            accompanimentMode = s.accompaniment
            loadTrack(accompaniment = s.accompaniment, seekTo = player.currentPosition, userToggle = true)
            return
        }
        refreshMarquee()
        btnPlayPause.text = if (s.playing) "暂停" else "播放"
    }

    private fun accTrackLabel(t: Track): String = "${t.sourceId}:${t.lyricHint?.id ?: t.url.takeLast(16)}"

    private fun switchSong(next: Song) {
        val nowUp = android.os.SystemClock.elapsedRealtime()
        if (switchingInProgress) {
            DiagLog.i("SONG_SWITCH_DUP_SKIP", "切歌流程执行中，忽略重入switchSong id=${next.id}")
            return
        }
        val sameTrack = next.id == song.id || SongMatch.cacheIdentity(next) == SongMatch.cacheIdentity(song)
        if (sameTrack && !loadFailed &&
            (trackTask != null || nowUp - lastSwitchUptimeMs < 3_000L)
        ) {
            DiagLog.i("SONG_SWITCH_DUP_SKIP", "同曲目重复switchSong已幂等合并 id=${next.id}")
            return
        }
        switchingInProgress = true
        lastSwitchUptimeMs = nowUp
        endingStarted = false
        // 先更新 song 再清理旧播放器：cleanup 内 player.stop() 会同步回调 PlaybackHub.setPlaying -> syncFromHub，
        // 若 song 尚未更新会触发 syncFromHub 在主线程重入再次 switchSong，造成两条并行解析任务
        song = next
        try {
            cleanupPlaybackResources(releaseAudio = false)
            SongStore.addRecent(next)
            queueShownForSong = null
            refreshMarquee()
            DiagLog.i("SONG_SWITCH", "nextIdentity=${SongMatch.cacheIdentity(next)} javaMem=${MemoryMonitor.snapshot(applicationContext).javaUsedMb}MB")
            loadTrack(accompaniment = PlaybackHub.state.accompaniment, seekTo = null)
        } finally {
            switchingInProgress = false
        }
    }

    // ---------- PlaybackHub.Host（供网页端调用） ----------

    override fun hostPlay(song: Song, accompaniment: Boolean) {
        runOnUiThread {
            if (switchingInProgress) {
                DiagLog.i("TRACK_DUP_SKIP", "切歌流程执行中，忽略重入hostPlay id=${song.id}")
                return@runOnUiThread
            }
            if (song.id == this.song.id) {
                if (trackTask != null && lastRequestedAccompaniment == accompaniment && !loadFailed) {
                    DiagLog.i("TRACK_DUP_SKIP", "hostPlay 与 switchSong 双触发已幂等合并")
                } else {
                    loadTrack(accompaniment = accompaniment, seekTo = null)
                }
            } else {
                switchSong(song)
            }
        }
    }

    override fun hostPause() = runOnUiThread { if (::player.isInitialized) player.pause() }

    override fun hostResume() = runOnUiThread {
        if (::player.isInitialized && !loadFailed) player.play()
    }

    override fun hostAccompaniment(enabled: Boolean) = runOnUiThread {
        if (loadFailed) return@runOnUiThread
        if (trackTask != null && lastRequestedAccompaniment == enabled && accompanimentMode == enabled) return@runOnUiThread
        accompanimentMode = enabled
        loadTrack(accompaniment = enabled, seekTo = if (::player.isInitialized) player.currentPosition else 0L, userToggle = true)
    }

    override fun hostVolume(value: Int) = runOnUiThread {
        syncing = true
        volumeBar.progress = value.coerceIn(0, 100)
        syncing = false
        if (::player.isInitialized) player.volume = value.coerceIn(0, 100) / 100f
    }

    override fun hostKey(value: Int) = runOnUiThread {
        keyOffset = value.coerceIn(-12, 12)
        applyKey()
    }

    override fun hostRetry() = runOnUiThread { retry() }

    override fun hostRestart() = runOnUiThread {
        runCatching {
            stopAccompCatchUpLoop(restoreSpeed = true)
            if (::player.isInitialized) {
                player.seekTo(0)
                resetBubbleState()
                player.play()
                if (PlaybackHub.host === this@PlayerActivity) PlaybackHub.setPlaying(true)
            }
        }
    }

    override fun hostExit() = runOnUiThread { leave() }

    /**
     * 网页调音台「换伴奏」/快捷键换一条：只在本次播放会话内临时避开当前伴奏换另一条。
     * 2.2.19 起不再写入持久黑名单、不删除本地缓存、不录制声纹连坐，下次点歌或重进仍可正常选到。
     */
    override fun hostChangeAccompaniment() = runOnUiThread {
        if (exiting || isFinishing || endingStarted) return@runOnUiThread
        val cur = currentTrack
        if (cur != null && cur.kind == TrackKind.PLATFORM_ACCOMP) {
            sessionRejectedAccKeys.add(com.ld.ktv.player.AccompanimentBlocklist.trackKeyOf(cur))
            sessionRejectedAccKeys.add(com.ld.ktv.player.AccompanimentBlocklist.sourceKeyOf(cur))
            DiagLog.i("ACCOMP_CHANGE_USER", "用户换一条伴奏（仅本次会话临时避开，不拉黑） src=${cur.sourceId}")
        } else {
            DiagLog.i("ACCOMP_CHANGE_USER", "当前非平台伴奏或尚未就绪，直接按伴奏模式换一条")
        }
        val pos = if (::player.isInitialized) player.currentPosition.coerceAtLeast(0L) else 0L
        Snack.show(this, "正在换另一条伴奏…")
        loadTrack(
            accompaniment = true, seekTo = pos, skipBlockedAccomp = true,
            extraExcludeAccKeys = sessionRejectedAccKeys.toSet()
        )
    }

    // ---------- 遥控器 ----------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val focus = currentFocus
            val inBar = focus != null && isDescendantOfBar(focus)
            when (event.keyCode) {
                // OK 键：焦点不在控制条上时，直接暂停/继续；在控制条上则走选中
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (!inBar && !loadFailed && !exiting) {
                        togglePlayPause()
                        return true
                    }
                }
                // 媒体播放/暂停键同样直控
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (!loadFailed && !exiting) {
                        togglePlayPause()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (controlBar.visibility != View.VISIBLE) return true
                    if (!inBar) {
                        volumeBar.requestFocus()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (inBar) {
                        findViewById<View>(R.id.playerRoot).requestFocus()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun isDescendantOfBar(view: View): Boolean {
        var parent = view.parent
        while (parent != null) {
            if (parent === controlBar) return true
            parent = parent.parent
        }
        return false
    }

    override fun onBackPressed() {
        if (exiting || handingOffToMini) return
        if (loadFailed) {
            // 加载失败没有在唱：直接退
            leave()
            return
        }
        val tr = currentTrack
        if (tr != null && ::player.isInitialized && player.playbackState != Player.STATE_IDLE) {
            handOffToMiniAndFinish(tr)
        } else {
            // 仍在解析尚无声音：不弹选项直接退出
            leave()
        }
    }

    /** 退出播放页不弹任何确认框：音乐交给 MiniPlayerEngine 后台接着唱，MV/歌词交给首页/子页小窗预览。 */
    private fun handOffToMiniAndFinish(tr: Track) {
        val pos = runCatching { player.currentPosition.coerceAtLeast(0L) }.getOrDefault(0L)
        val wantPlay = player.playWhenReady || player.isPlaying
        val accMode = accompanimentMode
        val linesSnapshot = lyricLines.toList()
        val clipSnapshot = currentClip
        val keySnapshot = keyOffset
        handingOffToMini = true
        runCatching { player.pause() }
        runCatching { videoPlayer?.pause() }
        com.ld.ktv.play.MiniPlayerEngine.startFromPlayerSnapshot(
            applicationContext, song, tr, pos, accMode, wantPlay, linesSnapshot, clipSnapshot, keySnapshot
        )
        finish()
        Transitions.apply(this)
    }

    private fun leave() {
        exiting = true
        hubReport(playing = false)
        cleanupPlaybackResources(releaseAudio = true)
        handler.removeCallbacksAndMessages(null)
        finish()
        Transitions.apply(this)
    }

    private fun openLogin() {
        startActivity(
            Intent(this, LoginActivity::class.java).putExtra(LoginActivity.EXTRA_SOURCE, song.sourceId)
        )
        Transitions.apply(this)
    }

    // ---------- 正常结束与生命周期释放 ----------

    private fun cleanupPlaybackResources(releaseAudio: Boolean) {
        cancelVocalCalibrationSession(resetTempoOnPlayer = false)
        cancelTrackResolveWatchdog()
        cancelAudioBufferWatchdog()
        cancelEndGuard()
        trackToken++
        trackTask?.cancel()
        trackTask = null
        Async.cancelGroup("track")
        lyricToken++
        lyricTask?.cancel()
        lyricTask = null
        Async.cancelGroup("lyric")
        lyricAlignTask?.cancel()
        lyricAlignTask = null
        Async.cancelGroup("lyricAlign")
        com.ld.ktv.player.AccompanimentAudioAligner.cancelActiveDownload()
        stopVideoPlayback()
        stopTicker()
        if (::player.isInitialized) {
            runCatching { player.stop() }
            runCatching { player.clearMediaItems() }
            if (releaseAudio && !playerReleased) {
                playerReleased = true
                runCatching { player.release() }
            }
        }
        lyricsView.clearLyric()
        lyricLines = emptyList()
        bubbleTimes = LongArray(0)
        bubbleEnds = LongArray(0)
        bubbleTexts = emptyList()
        bubbleEnabled = false
        currentTrack = null
        CacheManager.unprotectAll()
        ImageLoader.trimForMemory(false)
        hideWelcomeBubbleNow()
        hideQueuePanelNow()
    }

    private fun onSongEnded() {
        if (endingStarted || exiting || isFinishing) return
        // 播完立即释放视频解码器/Surface/分片索引，再决定接下一首或片尾
        stopVideoPlayback()
        handler.removeCallbacks(ticker)
        ticking = false
        val next = PlaybackHub.takeNext()
        if (next != null) switchSong(next) else startEndingVideo()
    }

    internal fun startEndingVideo() {
        if (endingStarted) return
        endingStarted = true
        hubReport(playing = false, phase = PlaybackHub.Phase.IDLE)
        exiting = true
        cleanupPlaybackResources(releaseAudio = true)
        handler.removeCallbacksAndMessages(null)
        runCatching { startActivity(Intent(this, EndingVideoActivity::class.java)) }
        finish()
        Transitions.apply(this)
    }

    override fun onPause() {
        super.onPause()
        resetBubbleState()
        stopTicker()
        runCatching { videoPlayer?.playWhenReady = false }
        if (::player.isInitialized && !playerReleased && !endingStarted) {
            player.pause()
            if (!handingOffToMini) PlaybackHub.setPlaying(false)
        }
    }

    override fun onResume() {
        super.onResume()
        resetBubbleState()
        if (::player.isInitialized && !playerReleased && !endingStarted && !loadFailed &&
            player.playbackState != Player.STATE_IDLE
        ) {
            player.playWhenReady = true
            PlaybackHub.setPlaying(true)
        }
        refreshSwitchButton()
    }

    internal fun videoPlayerCountForTest(): Int = if (videoPlayer != null) 1 else 0
    internal fun bubbleEnabledForTest(): Boolean = bubbleEnabled
    internal fun bubbleLineCountForTest(): Int = bubbleTimes.size
    internal fun bubbleTimesForTest(): LongArray = bubbleTimes.copyOf()
    internal fun bubbleFlagsForTest(): Pair<Boolean, Boolean> = inIntro to inInterlude
    internal fun activeTrackTaskForTest(): Boolean = trackTask != null

    override fun onDestroy() {
        exiting = true
        runCatching { lyricAlignExecutor.shutdownNow() }
        cleanupPlaybackResources(releaseAudio = true)
        handler.removeCallbacksAndMessages(null)
        PlaybackHub.removeListener(hubListener)
        if (PlaybackHub.host === this@PlayerActivity) PlaybackHub.host = null
        super.onDestroy()
    }

}
