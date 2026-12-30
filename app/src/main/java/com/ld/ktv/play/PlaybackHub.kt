package com.ld.ktv.play

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.ld.ktv.data.Song
import com.ld.ktv.source.SourceManager
import com.ld.ktv.util.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 播放中枢：全局唯一的播放状态 + 待唱队列。
 *
 * 存在的意义是让「播放页」和「内网网页端」共用同一份状态：
 * 网页点歌、加队列、切伴奏、调音量都改这里，播放页订阅后立即跟随。
 */
object PlaybackHub {

    enum class Phase { IDLE, LOADING, READY, ERROR }

    data class State(
        val song: Song? = null,
        val phase: Phase = Phase.IDLE,
        val playing: Boolean = false,
        val accompaniment: Boolean = true,
        val volume: Int = 100,
        val key: Int = 0,
        val note: String = "",
        val error: PlaybackError? = null
    )

    /** 由播放页实现；播放页不在时所有命令只更新状态。 */
    interface Host {
        fun hostPlay(song: Song, accompaniment: Boolean)
        fun hostPause()
        fun hostResume()
        fun hostAccompaniment(enabled: Boolean)
        fun hostVolume(value: Int)
        fun hostKey(value: Int)
        fun hostRetry()
        fun hostRestart()
        fun hostExit()
        /** 避开当前伴奏（如广告伴奏）并换一条伴奏：默认空实现以兼容测试桩。 */
        fun hostChangeAccompaniment() {}
    }

    @Volatile
    var state = State()
        private set

    @Volatile
    var host: Host? = null

    @Volatile
    var appContext: Context? = null

    /** 由 App 注入：没有播放页时，网页点歌直接拉起播放页。 */
    @Volatile
    var launcher: ((Song) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())

    private val queue = mutableListOf<Song>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val lock = Any()

    @Volatile private var lastAutoLaunchAtMs: Long = 0L
    @Volatile private var loadingSinceMs: Long = 0L

    data class OrderResult(val added: Boolean, val autoPlayed: Boolean)

    fun addListener(l: () -> Unit) {
        listeners.addIfAbsent(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    private fun publish(mutate: (State) -> State = { it }) {
        synchronized(lock) { state = mutate(state) }
        val notify = { listeners.forEach { runCatching { it() } } }
        if (Looper.myLooper() == Looper.getMainLooper()) notify() else main.post(notify)
    }

    // ---------- 队列 ----------

    /** 仅用于测试/异常恢复：清空队列与状态，不影响监听者。 */
    fun reset() {
        synchronized(lock) {
            queue.clear()
            state = State()
            lastAutoLaunchAtMs = 0L
            loadingSinceMs = 0L
        }
        host = null
        listeners.clear()
        publish()
    }

    fun queueSnapshot(): List<Song> = synchronized(lock) { queue.toList() }

    fun queueSize(): Int = synchronized(lock) { queue.size }

    fun enqueue(song: Song): Boolean = synchronized(lock) {
        if (queue.any { it.sourceId == song.sourceId && it.id == song.id }) return false
        queue.add(song)
        true
    }

    /**
     * 网页端「点歌」：点完即可自动播放，不再要求用户再点一次「切歌」。
     * - 当前空闲/暂停/出错，或电视端根本没有打开播放页：立即取出队首自动开唱；
     * - 刚自动拉起播放页的 6 秒启动宽限期内，后续连点的歌留在队列里排队，避免互相抢切；
     * - 正在正常演唱中：排进待唱队列，本首唱完由播放页自动接下一首；
     * - 加载卡死超过 10 秒（无宿主或卡 LOADING）：视为未在播，点新歌可直接救场切走。
     */
    fun orderFromWeb(song: Song): OrderResult {
        val now = System.currentTimeMillis()
        var toPlay: Song? = null
        synchronized(lock) {
            if (queue.any { it.sourceId == song.sourceId && it.id == song.id }) return OrderResult(false, false)
            val cur = state.song
            if (cur != null && cur.sourceId == song.sourceId && cur.id == song.id &&
                (state.phase == Phase.LOADING || (state.phase == Phase.READY && state.playing))
            ) return OrderResult(false, false)
            queue.add(song)

            val idleLike = state.phase == Phase.IDLE || state.phase == Phase.ERROR ||
                (state.phase == Phase.READY && !state.playing)
            val loadingStuck = state.phase == Phase.LOADING && now - loadingSinceMs > 10_000L
            val noHostNotBusy = host == null && state.phase != Phase.LOADING
            val inStartupGrace = state.phase == Phase.LOADING && !loadingStuck && now - lastAutoLaunchAtMs < 6_000L
            if (!inStartupGrace && (idleLike || noHostNotBusy || loadingStuck) && queue.isNotEmpty()) {
                toPlay = queue.removeAt(0)
                lastAutoLaunchAtMs = now
            }
        }
        val target = toPlay
        if (target != null) playNow(target)
        return OrderResult(added = true, autoPlayed = target != null)
    }

    fun removeAt(index: Int): Boolean = synchronized(lock) {
        if (index !in queue.indices) return false
        queue.removeAt(index)
        true
    }

    fun moveTop(index: Int): Boolean = synchronized(lock) {
        if (index !in queue.indices || index == 0) return false
        val item = queue.removeAt(index)
        queue.add(0, item)
        true
    }

    fun clearQueue() = synchronized(lock) { queue.clear() }

    /** 取走队首，用于正常结束后接下一首。 */
    fun takeNext(): Song? = synchronized(lock) {
        if (queue.isEmpty()) null else queue.removeAt(0)
    }

    // ---------- 播放控制 ----------

    /** 仅上报"正在准备"状态，不负责拉起播放页（由当前 Activity 直接 startActivity）。 */
    fun reportLoading(song: Song) {
        loadingSinceMs = System.currentTimeMillis()
        publish { it.copy(song = song, phase = Phase.LOADING, playing = false, error = null, note = "") }
    }

    fun playNow(song: Song) {
        reportLoading(song)
        val h = host
        if (h != null) {
            h.hostPlay(song, state.accompaniment)
        } else {
            launchPlayer(song)
        }
    }

    /** 网页端"下一首"：有队列就切到队首，没有就只更新提示。 */
    fun skipToNext(): Boolean {
        val next = takeNext() ?: return false
        playNow(next)
        return true
    }

    fun togglePlayPause() {
        val h = host ?: return
        if (state.playing) h.hostPause() else h.hostResume()
    }

    fun setPlaying(playing: Boolean) {
        publish { it.copy(playing = playing) }
    }

    fun setAccompaniment(enabled: Boolean) {
        publish { it.copy(accompaniment = enabled) }
        host?.hostAccompaniment(enabled)
    }

    fun setVolume(value: Int) {
        val v = value.coerceIn(0, 100)
        publish { it.copy(volume = v) }
        host?.hostVolume(v)
    }

    fun setKey(value: Int) {
        val k = value.coerceIn(-12, 12)
        publish { it.copy(key = k) }
        host?.hostKey(k)
    }

    fun retry() {
        host?.hostRetry()
    }

    /** 重唱：从当前这首的第一句重新开始；没有播放页就直接把这首歌重新拉起来。 */
    fun restart() {
        val h = host
        if (h != null) {
            h.hostRestart()
        } else {
            state.song?.let { launchPlayer(it) }
        }
    }

    fun exitPlayback() {
        host?.hostExit()
    }

    /** 网页调音台「换伴奏」：避开当前伴奏换一条。 */
    fun changeAccompaniment() {
        host?.hostChangeAccompaniment()
    }

    /** 由播放页汇报状态变化。 */
    fun report(
        song: Song? = state.song,
        phase: Phase = state.phase,
        playing: Boolean = state.playing,
        accompaniment: Boolean = state.accompaniment,
        note: String = state.note,
        error: PlaybackError? = state.error
    ) {
        publish {
            it.copy(
                song = song,
                phase = phase,
                playing = playing,
                accompaniment = accompaniment,
                note = note,
                error = error
            )
        }
    }

    fun currentSourceId(): String =
        state.song?.sourceId ?: runCatching { Prefs.currentSource() }.getOrDefault(Prefs.DEFAULT_SOURCE)

    /** 手机 / 电视都能从网页端点歌：播放页没开就把它拉起来。 */
    private fun launchPlayer(song: Song) {
        appContext ?: return
        val l = launcher ?: return
        main.post { runCatching { l(song) } }
    }

    // ---------- 给网页端的 JSON ----------

    fun stateJson(): JSONObject = JSONObject().apply {
        put("phase", state.phase.name)
        put("playing", state.playing)
        put("accompaniment", state.accompaniment)
        put("volume", state.volume)
        put("key", state.key)
        put("note", state.note)
        put("song", state.song?.toJson() ?: JSONObject.NULL)
        put("error", state.error?.let {
            JSONObject().put("title", it.title).put("detail", it.detail).put("needLogin", it.needLogin)
        } ?: JSONObject.NULL)
        put("sourceId", runCatching { SourceManager.current().id }.getOrDefault(""))
        put("queue", queueJson())
    }

    fun queueJson(): JSONArray = JSONArray().apply {
        queueSnapshot().forEach { put(it.toJson()) }
    }
}
