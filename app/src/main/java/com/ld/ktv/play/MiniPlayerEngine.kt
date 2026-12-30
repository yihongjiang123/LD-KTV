package com.ld.ktv.play

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.TextureView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.ld.ktv.cache.CacheManager
import com.ld.ktv.data.Song
import com.ld.ktv.net.Http
import com.ld.ktv.player.MVResolver
import com.ld.ktv.player.TrackResolver
import com.ld.ktv.player.VocalReferenceCalibrator
import com.ld.ktv.source.LrcParser
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.SourceManager
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
import com.ld.ktv.util.DiagLog
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import kotlin.math.pow

/**
 * 应用级小播放引擎（2.2.24）：退出播放页回到首页/子页面后接管音频继续播放，
 * 并向首页 cardNowPlaying、子页面 shellMvWindow 提供静音 MV 画面与歌词时间轴。
 * 只持有 applicationContext 与弱引用 TextureView，不持有任何 Activity 或 View 强引用。
 */
@androidx.annotation.OptIn(UnstableApi::class)
object MiniPlayerEngine {

    @Volatile var isActive: Boolean = false
        private set

    private var appCtx: Context? = null
    private var audioPlayer: ExoPlayer? = null
    private var videoPlayer: ExoPlayer? = null
    private var attachedTexture: WeakReference<TextureView>? = null
    private var ownedManifestFile: File? = null

    @Volatile private var curSong: Song? = null
    @Volatile private var curTrack: Track? = null
    @Volatile private var curAccomp: Boolean = true
    @Volatile private var lyricLines: List<com.ld.ktv.source.LyricLine> = emptyList()
    @Volatile private var keyValue: Int = 0
    private var trackToken: Int = 0
    private var audioErrRetried: Boolean = false

    private val main = Handler(Looper.getMainLooper())
    private val ioExecutor by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "mini-player-io").apply { isDaemon = true } }
    }

    fun positionMs(): Long = runCatching { audioPlayer?.currentPosition ?: 0L }.getOrDefault(0L).coerceAtLeast(0L)
    fun isPlaying(): Boolean = runCatching { audioPlayer?.isPlaying ?: false }.getOrDefault(false)
    fun lyricSnapshot(): List<com.ld.ktv.source.LyricLine> = lyricLines
    fun currentAccompaniment(): Boolean = curAccomp
    fun hasVideo(): Boolean = videoPlayer != null

    /**
     * 从正在退出的 PlayerActivity 接管现场：PlayerActivity 先暂停自身 player，再调本函数，再 finish()。
     */
    fun startFromPlayerSnapshot(
        context: Context,
        song: Song,
        track: Track,
        positionMs: Long,
        accompaniment: Boolean,
        wantPlaying: Boolean,
        lyrics: List<com.ld.ktv.source.LyricLine>,
        clip: MVResolver.MvClip?,
        keyOffset: Int
    ) {
        val ctx = context.applicationContext ?: context
        appCtx = ctx
        releaseInternal(stopService = false, clearHost = false)
        isActive = true
        curSong = song
        curAccomp = accompaniment
        keyValue = keyOffset
        lyricLines = lyrics
        PlaybackHub.host = miniHost

        playTrackOnAudio(ctx, track, positionMs.coerceAtLeast(0L), wantPlaying)
        if (clip != null) startMiniVideo(ctx, clip, wantPlaying, positionMs.coerceAtLeast(0L))
        PlaybackHub.report(
            song = song,
            phase = PlaybackHub.Phase.READY,
            playing = wantPlaying,
            accompaniment = accompaniment,
            note = "",
            error = null
        )
        MiniPlaybackService.start(ctx)
        DiagLog.i("MINI_PLAY_START", "退出播放页转后台续播 song=${song.name} pos=${positionMs}ms accomp=$accompaniment lyrics=${lyrics.size}")
    }

    /** 完整播放页要接管（或用户从外部点新歌回播放页）时调用：停掉小播放引擎的声画并释放资源。 */
    fun stopForFullPlayer() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            releaseInternal(stopService = true, clearHost = true)
        } else {
            runCatching { audioPlayer?.pause() }
            runCatching { videoPlayer?.pause() }
            isActive = false
            main.post { releaseInternal(stopService = true, clearHost = true) }
        }
    }

    private fun releaseInternal(stopService: Boolean, clearHost: Boolean) {
        trackToken++
        isActive = false
        attachedTexture = null
        val ap = audioPlayer
        audioPlayer = null
        if (ap != null) {
            runCatching { ap.stop() }
            runCatching { ap.release() }
        }
        val vp = videoPlayer
        videoPlayer = null
        if (vp != null) {
            runCatching { vp.clearVideoSurface() }
            runCatching { vp.stop() }
            runCatching { vp.release() }
        }
        ownedManifestFile?.let { f -> runCatching { if (f.name.startsWith("mini_mpd_")) f.delete() } }
        ownedManifestFile = null
        curTrack = null
        lyricLines = emptyList()
        if (clearHost && PlaybackHub.host === miniHost) PlaybackHub.host = null
        if (stopService) appCtx?.let { MiniPlaybackService.stop(it) }
    }

    fun attachVideo(ttv: TextureView): Boolean {
        val vp = videoPlayer ?: return false
        val prev = attachedTexture?.get()
        if (prev != null && prev !== ttv) {
            runCatching { vp.clearVideoTextureView(prev) }
        }
        attachedTexture = WeakReference(ttv)
        runCatching { vp.setVideoTextureView(ttv) }
        vp.playWhenReady = audioPlayer?.playWhenReady ?: true
        return true
    }

    fun detachVideo(ttv: TextureView) {
        if (attachedTexture?.get() === ttv) {
            attachedTexture = null
            runCatching { videoPlayer?.clearVideoTextureView(ttv) }
        }
    }

    // ---------- 音频 ----------

    private fun httpFactory(ctx: Context, headers: Map<String, String>): DefaultDataSource.Factory {
        val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value ?: Http.UA
        val props = headers.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(ua)
            .setConnectTimeoutMs(8_000)
            .setReadTimeoutMs(20_000)
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(props)
        return DefaultDataSource.Factory(ctx, http)
    }

    private fun playTrackOnAudio(ctx: Context, track: Track, posMs: Long, wantPlaying: Boolean) {
        curTrack = track
        audioErrRetried = false
        val ap: ExoPlayer = audioPlayer ?: ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory(ctx, track.headers)))
            .build()
            .also { created ->
                audioPlayer = created
                created.trackSelectionParameters = created.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
                created.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(playing: Boolean) {
                        if (!isActive) return
                        PlaybackHub.setPlaying(playing)
                        videoPlayer?.playWhenReady = playing
                    }

                    override fun onPlaybackStateChanged(state: Int) {
                        if (!isActive) return
                        if (state == Player.STATE_ENDED) playNextOrHold()
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (!isActive) return
                        DiagLog.w("MINI_AUDIO_ERR", "后台音频异常 code=${error.errorCodeName} 尝试重解析一次")
                        if (!audioErrRetried && curTrack != null) {
                            audioErrRetried = true
                            switchTrackAsync(curAccomp, force = true)
                        } else {
                            PlaybackHub.setPlaying(false)
                        }
                    }
                })
            }
        // 音源若换了不同 headers 的 URL，直接更新当前数据源
        val uri = track.localFile?.let { Uri.fromFile(it) } ?: Uri.parse(track.url)
        runCatching { ap.setMediaSource(DefaultMediaSourceFactory(httpFactory(ctx, track.headers)).createMediaSource(MediaItem.fromUri(uri))) }
        ap.volume = PlaybackHub.state.volume / 100f
        ap.playbackParameters = PlaybackParameters(1f, 2.0.pow(keyValue / 12.0).toFloat())
        ap.prepare()
        if (posMs > 0L) ap.seekTo(posMs)
        ap.playWhenReady = wantPlaying
        videoPlayer?.playWhenReady = wantPlaying
    }

    private fun switchTrackAsync(wantAccomp: Boolean, force: Boolean = false, avoidUrl: String? = null) {
        val ctx = appCtx ?: return
        val song = curSong ?: return
        if (!force && wantAccomp == curAccomp) return
        val myToken = ++trackToken
        val pos = positionMs()
        val wasPlayWhenReady = audioPlayer?.playWhenReady ?: true
        curAccomp = wantAccomp
        PlaybackHub.report(accompaniment = wantAccomp, note = "")
        ioExecutor.execute {
            val outcome = runCatching {
                if (avoidUrl != null && wantAccomp) {
                    TrackResolver.resolveExcluding(ctx, song, true, avoidUrl = avoidUrl, extraExcludeKeys = setOf(avoidUrl))
                } else {
                    TrackResolver.resolve(ctx, song, wantAccomp)
                }
            }.getOrNull()
            val resolved = outcome ?: return@execute
            main.post {
                if (!isActive || myToken != trackToken) return@post
                val effAccomp = wantAccomp && resolved.accompaniment
                curAccomp = effAccomp
                playTrackOnAudio(ctx, resolved.track, pos, wasPlayWhenReady)
                PlaybackHub.report(
                    song = song,
                    phase = PlaybackHub.Phase.READY,
                    playing = wasPlayWhenReady,
                    accompaniment = effAccomp,
                    note = resolved.note,
                    error = null
                )
                val dur = runCatching { audioPlayer?.duration ?: 0L }.getOrDefault(0L)
                loadLyricsAsync(ctx, song, resolved.track, if (dur > 0) dur else song.durationMs, myToken)
            }
        }
    }

    private fun playNextOrHold() {
        val next = PlaybackHub.takeNext()
        val ctx = appCtx ?: return
        if (next == null) {
            // 退出播放页在后台唱完且队列已空：切到公益广告页，并先停干净后台播放与前台保活服务
            runCatching { audioPlayer?.playWhenReady = false }
            runCatching { audioPlayer?.pause() }
            runCatching { videoPlayer?.playWhenReady = false }
            PlaybackHub.report(phase = PlaybackHub.Phase.IDLE, playing = false)
            releaseInternal(stopService = true, clearHost = true)
            runCatching {
                ctx.startActivity(
                    android.content.Intent(ctx, com.ld.ktv.ui.EndingVideoActivity::class.java)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return
        }
        curSong = next
        ++trackToken
        val myToken = trackToken
        PlaybackHub.report(song = next, phase = PlaybackHub.Phase.LOADING, playing = false)
        // 换曲后旧 MV 不再对应新歌，释放旧 MV 画面（歌词与声音继续）
        val ttv = attachedTexture?.get()
        attachedTexture = null
        videoPlayer?.let { vp ->
            runCatching { ttv?.let { v -> vp.clearVideoTextureView(v) } }
            runCatching { vp.stop(); vp.release() }
        }
        videoPlayer = null
        ownedManifestFile?.let { f -> runCatching { f.delete() } }
        ownedManifestFile = null

        ioExecutor.execute {
            val outcome = runCatching { TrackResolver.resolve(ctx, next, curAccomp) ?: TrackResolver.resolve(ctx, next, false) }.getOrNull()
            if (outcome == null) return@execute
            main.post {
                if (!isActive || myToken != trackToken) return@post
                curSong = next
                curAccomp = outcome.accompaniment
                playTrackOnAudio(ctx, outcome.track, 0L, true)
                PlaybackHub.report(
                    song = next, phase = PlaybackHub.Phase.READY, playing = true,
                    accompaniment = outcome.accompaniment, note = outcome.note, error = null
                )
                MiniPlaybackService.start(ctx)
                val dur = runCatching { audioPlayer?.duration ?: 0L }.getOrDefault(0L)
                loadLyricsAsync(ctx, next, outcome.track, if (dur > 0) dur else next.durationMs, myToken)
            }
        }
    }

    private fun loadLyricsAsync(ctx: Context, targetSong: Song, track: Track, durMs: Long, myToken: Int) {
        ioExecutor.execute {
            val lines = resolveMiniLyrics(ctx, targetSong, track, durMs)
            main.post {
                if (!isActive || myToken != trackToken) return@post
                lyricLines = lines
            }
        }
    }

    private fun resolveMiniLyrics(ctx: Context, targetSong: Song, track: Track, durMs: Long): List<com.ld.ktv.source.LyricLine> {
        val parse = { raw: String? ->
            raw?.let {
                runCatching { com.ld.ktv.source.LyricCacheCodec.parseOrLrc(it).lines }.getOrNull()
            }
        }
        val candidates = listOfNotNull(
            parse(runCatching { CacheManager.readLyric(targetSong, com.ld.ktv.player.AccompanimentAudioAligner.alignedCacheScope(track)) }.getOrNull()),
            parse(runCatching { CacheManager.readLyric(targetSong) }.getOrNull())
        )
        for (c in candidates) {
            val cl = LrcParser.cleanForSong(c, targetSong.name, targetSong.singer)
            if (cl.size >= 8) return cl
        }
        val kg = runCatching { SourceManager.get("kugou") }.getOrNull() as? com.ld.ktv.source.KugouSource
        if (kg != null) {
            val krc = runCatching {
                kg.lyricFor(targetSong.name, targetSong.singer.ifBlank { targetSong.extra["origin"].orEmpty() }, durMs, targetSong.album)
            }.getOrNull()
            if (krc != null && krc.lines.isNotEmpty()) return LrcParser.cleanForSong(krc.lines, targetSong.name, targetSong.singer)
        }
        val fromSrc = runCatching { SourceManager.get(targetSong.sourceId).lyric(targetSong) }.getOrNull()
        return LrcParser.cleanForSong(fromSrc?.lines ?: emptyList(), targetSong.name, targetSong.singer)
    }

    // ---------- MV 画面 ----------

    private fun copyManifestForMini(clip: MVResolver.MvClip?): File? {
        val uri = clip?.manifestUri?.takeIf { it.startsWith("file://") } ?: return null
        return try {
            val orig = File(uri.removePrefix("file://"))
            if (!orig.exists()) null else {
                val copy = File(orig.parentFile, "mini_mpd_${System.nanoTime()}_${orig.name}")
                orig.inputStream().use { ins -> copy.outputStream().use { out -> ins.copyTo(out) } }
                copy
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun startMiniVideo(ctx: Context, clip: MVResolver.MvClip, wantPlaying: Boolean, startPosMs: Long = 0L) {
        val localManifest = copyManifestForMini(clip)
        ownedManifestFile = localManifest
        val uri = localManifest?.let { Uri.fromFile(it) } ?: Uri.parse(clip.manifestUri ?: clip.url)
        val vp = ExoPlayer.Builder(ctx).build()
        videoPlayer = vp
        vp.volume = 0f
        vp.repeatMode = Player.REPEAT_MODE_ONE
        vp.trackSelectionParameters = vp.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        vp.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                DiagLog.w("MINI_MV_ERR", "小窗 MV 播放异常 code=${error.errorCodeName}，仅停画面不影响音乐")
                if (videoPlayer === vp) {
                    runCatching { vp.release() }
                    videoPlayer = null
                }
            }
        })
        val ua = clip.headers["User-Agent"] ?: MVResolver.BILI_MEDIA_UA
        val reqProps = clip.headers.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
        val httpDs = DefaultHttpDataSource.Factory()
            .setUserAgent(ua)
            .setConnectTimeoutMs(4_000)
            .setReadTimeoutMs(6_000)
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(reqProps)
        val localAndHttp = DefaultDataSource.Factory(ctx, httpDs)
        val ms = when (clip.streamKind) {
            MVResolver.StreamKind.HLS -> HlsMediaSource.Factory(localAndHttp).createMediaSource(
                MediaItem.Builder().setUri(uri).setMimeType(MimeTypes.APPLICATION_M3U8).build()
            )
            MVResolver.StreamKind.DASH_H264 -> androidx.media3.exoplayer.dash.DashMediaSource.Factory(localAndHttp)
                .createMediaSource(MediaItem.Builder().setUri(uri).build())
            MVResolver.StreamKind.PROGRESSIVE_H264 -> ProgressiveMediaSource.Factory(httpDs)
                .createMediaSource(MediaItem.fromUri(uri))
        }
        runCatching {
            vp.setMediaSource(ms)
            vp.prepare()
            if (startPosMs > 0L) vp.seekTo(startPosMs)
            vp.playWhenReady = wantPlaying
        }.onFailure {
            runCatching { vp.release() }
            if (videoPlayer === vp) videoPlayer = null
        }
    }

    // ---------- PlaybackHub.Host ----------

    private val miniHost = object : PlaybackHub.Host {
        override fun hostPlay(song: Song, accompaniment: Boolean) {
            val ctx = appCtx ?: return
            stopForFullPlayer()
            PlaybackHub.reportLoading(song)
            runCatching {
                ctx.startActivity(
                    com.ld.ktv.ui.PlayerActivity.intentOf(ctx, song, -1L, accompaniment)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }

        override fun hostPause() { audioPlayer?.pause() }
        override fun hostResume() { audioPlayer?.play() }

        override fun hostAccompaniment(enabled: Boolean) {
            switchTrackAsync(enabled, force = false)
        }

        override fun hostVolume(value: Int) {
            audioPlayer?.volume = value.coerceIn(0, 100) / 100f
        }

        override fun hostKey(value: Int) {
            keyValue = value.coerceIn(-12, 12)
            audioPlayer?.playbackParameters = PlaybackParameters(1f, 2.0.pow(keyValue / 12.0).toFloat())
        }

        override fun hostRetry() { switchTrackAsync(curAccomp, force = true) }

        override fun hostRestart() {
            audioPlayer?.seekTo(0L)
            videoPlayer?.seekTo(0L)
            audioPlayer?.play()
            PlaybackHub.setPlaying(true)
        }

        override fun hostExit() {
            releaseInternal(stopService = true, clearHost = true)
            PlaybackHub.report(phase = PlaybackHub.Phase.IDLE, playing = false)
        }

        override fun hostChangeAccompaniment() {
            val avoid = curTrack?.url
            switchTrackAsync(true, force = true, avoidUrl = avoid)
        }
    }
}
