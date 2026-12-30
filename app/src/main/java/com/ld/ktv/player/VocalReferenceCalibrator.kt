package com.ld.ktv.player

import com.ld.ktv.source.KugouKrc
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricLine
import com.ld.ktv.source.Track
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.round
import kotlin.math.roundToLong

/**
 * 「开一次原唱再关掉 = 校准一次」纯算法层（2.2.23，零 Android 依赖便于单测）。
 *
 * 时间轴约定：
 * - 原唱音频与酷狗官方 KRC 是参考真轴 t_orig；伴奏音频文件时间轴为 t_acc；
 * - 线性映射 t_acc = scale * t_orig + interceptMs（同版编曲一般 scale≈1.000，差值来自片头前导/编码填充）；
 * - 原唱在 origPosMs 时对应的伴奏文件位置 = map.origToAcc(origPosMs)；
 * - 原唱轴上的歌词行时间 t 映射到伴奏轴：整体平移 map.offsetAtOrig(anchorOrigMs)，行内逐字间隔不变。
 *
 * 快/慢追赶规则（关掉原唱回到伴奏后闭环执行）：
 * - lagMs = 期望伴奏位置 - 伴奏实际位置（lagMs>0 表示伴奏慢了/落后；lagMs<0 表示伴奏快了/超前）；
 * - 慢了：适度拉快速度（1.035x~1.14x，ExoPlayer Sonic 变速不变调，pitch 仍由 keyOffset 决定）追平后恢复 1.0x；
 *   落后超过 3s 属异常跳变，直接 seek 到目标位置，不长时间变速；
 * - 快了：超前 45~100ms 轻微减速 0.95x 拉回；超前 >100ms 直接小幅 seek 拉回去一点；
 * - |lag| <= 45ms 且连续稳定后恢复 1.0x 并结束校准。
 */
object VocalReferenceCalibrator {

    const val TOLERANCE_MS = 45L
    const val SMALL_LEAD_SEEK_MS = 100L
    const val MAX_LAG_SPEED_MS = 3_000L
    const val MAX_ABS_MAP_OFFSET_MS = 30_000L

    data class TimeMap(val scale: Double, val interceptMs: Double) {
        init {
            require(scale in 0.9..1.1) { "scale out of sane range: $scale" }
        }

        /** 原唱时间轴位置 → 伴奏文件时间轴位置。 */
        fun origToAcc(origMs: Long): Long =
            round(scale * origMs.toDouble() + interceptMs).toLong().coerceAtLeast(0L)

        /** 伴奏文件时间轴位置 → 原唱时间轴位置。 */
        fun accToOrig(accMs: Long): Long =
            round((accMs.toDouble() - interceptMs) / scale).toLong().coerceAtLeast(0L)

        /** 在原唱 anchor 时刻，伴奏相对原唱快/慢多少毫秒（正值=同一音乐事件在伴奏文件中更靠后）。 */
        fun offsetAtOrig(origMs: Long): Long = origToAcc(origMs) - origMs

        companion object {
            fun constant(offsetMs: Long): TimeMap = TimeMap(1.0, offsetMs.toDouble())
        }
    }

    /** 从色度互相关线性拟合结果构建可用映射；置信不足返回 null（调用方走连续位置/缓存兜底）。 */
    fun timeMapFromAlign(res: LyricAudioAligner.AlignResult?): TimeMap? {
        if (res == null) return null
        val ok = res.inlierCount >= 4 &&
            res.supportRatio >= 0.60 &&
            res.fitMadMs <= 90.0 &&
            res.meanCosine >= 0.20 &&
            res.scale in 0.985..1.015 &&
            abs(res.offsetMs) <= MAX_ABS_MAP_OFFSET_MS.toDouble()
        if (!ok) return null
        return TimeMap(res.scale, res.offsetMs)
    }

    sealed class CatchUpAction {
        object HoldNormal : CatchUpAction()
        data class Speed(val speed: Float) : CatchUpAction()
        data class Seek(val targetMs: Long) : CatchUpAction()
    }

    fun speedForLag(lagMs: Long): Float =
        (1.0 + lagMs / 3_800.0).coerceIn(1.035, 1.14).toFloat()

    fun catchUpActionForLag(expectedAccMs: Long, actualAccMs: Long): CatchUpAction {
        val lagMs = expectedAccMs - actualAccMs
        return when {
            abs(lagMs) <= TOLERANCE_MS -> CatchUpAction.HoldNormal
            lagMs > MAX_LAG_SPEED_MS -> CatchUpAction.Seek(expectedAccMs.coerceAtLeast(0L))
            lagMs > 0L -> CatchUpAction.Speed(speedForLag(lagMs))
            lagMs < -SMALL_LEAD_SEEK_MS -> CatchUpAction.Seek(expectedAccMs.coerceAtLeast(0L))
            else -> CatchUpAction.Speed(0.95f)
        }
    }

    /**
     * 闭环追赶状态机：按播放器真实播放倍速积分期望伴奏位置；暂停/缓冲时冻结期望位置；
     * seek 后给 350ms 落地宽限，避免把 ExoPlayer seek 往返延迟误判为「又慢了」。
     */
    class CatchUpTracker(private val initialExpectedAccMs: Long) {
        var expectedAccMs: Double = initialExpectedAccMs.toDouble()
            private set
        private var lastWallMs: Long = 0L
        private var graceUntilWallMs: Long = 0L
        private var started: Boolean = false
        private var wasPlaying: Boolean = false
        private var goodTicks: Int = 0
        var finished: Boolean = false
            private set

        fun shiftExpectedBy(deltaMs: Long, nowWallMs: Long) {
            if (finished) return
            expectedAccMs += deltaMs.toDouble()
            graceUntilWallMs = max(graceUntilWallMs, nowWallMs + 150L)
            goodTicks = 0
        }

        /** 返回 null 表示本拍无需改速度/位置（暂停、缓冲或宽限期内）。期望原唱轴按真实墙钟 1.0x 前进，伴奏按自身倍速追赶。 */
        fun onTick(nowWallMs: Long, playing: Boolean, actualAccMs: Long): CatchUpAction? {
            if (finished) return null
            if (!playing) {
                lastWallMs = nowWallMs
                wasPlaying = false
                return null
            }
            if (!started || !wasPlaying) {
                started = true
                wasPlaying = true
                lastWallMs = nowWallMs
                graceUntilWallMs = nowWallMs + 250L
                return null
            }
            val dt = (nowWallMs - lastWallMs).coerceIn(0L, 300L)
            lastWallMs = nowWallMs
            expectedAccMs += dt.toDouble()
            if (nowWallMs < graceUntilWallMs) return null

            val action = catchUpActionForLag(expectedAccMs.roundToLong(), actualAccMs)
            when (action) {
                is CatchUpAction.HoldNormal -> {
                    goodTicks++
                    if (goodTicks >= 2) finished = true
                }
                is CatchUpAction.Speed -> goodTicks = 0
                is CatchUpAction.Seek -> {
                    goodTicks = 0
                    expectedAccMs = action.targetMs.toDouble()
                    graceUntilWallMs = nowWallMs + 350L
                }
            }
            return action
        }
    }

    /**
     * 原唱轴歌词（官方 KRC 或 LRC）整体平移到伴奏轴：所有行统一平移 anchor 时刻的偏移量，
     * 行与行之间、字与字之间的相对间隔严格不变。
     */
    fun mapOrigLyricToAccomp(lyric: Lyric, map: TimeMap, anchorOrigMs: Long): Lyric {
        if (lyric.isEmpty) return lyric
        val shiftMs = map.offsetAtOrig(anchorOrigMs)
        if (shiftMs == 0L) return lyric
        val out = ArrayList<LyricLine>(lyric.lines.size)
        for (ln in lyric.lines) {
            val nt = max(0L, ln.timeMs + shiftMs)
            val ne = if (ln.endMs > ln.timeMs) max(nt, ln.endMs + shiftMs) else -1L
            val nc = ln.krcCurve?.takeIf { it.isNotEmpty() }?.let { c ->
                val pts = ArrayList<Pair<Long, Int>>(c.size)
                for (packed in c) {
                    val t = packed ushr 32
                    val p = (packed and 0xFFFFFFFFL).toInt()
                    pts.add(Pair(max(0L, t + shiftMs), p.coerceIn(0, 1_000)))
                }
                KugouKrc.packCurve(pts)
            }
            out.add(LyricLine(nt, ln.text, ne, nc, ln.role))
        }
        out.sortBy { it.timeMs }
        return Lyric(out)
    }

    /** 校准歌词专属缓存作用域：与 2.2.22 首声平移缓存隔离，避免互相覆盖。 */
    fun vocalCalCacheScope(accTrack: Track): String {
        val key = AccompanimentAudioAligner.stableTrackKey(accTrack)
        return "v2230_vocalcal_${key.hashCode().toLong() and 0xffffffffL}_${accTrack.kind.name}"
    }

    /** 判断某歌词来源是否绑定在伴奏自身音频轴上（此类词不再叠加原唱轴偏移）。 */
    fun isBoundToAccompAxis(tag: String): Boolean =
        tag.startsWith("kugou_hash_lrc:") || tag.startsWith("ne_accomp_lrc:") ||
            tag == "cache_aligned" || tag == "vocal_cal_cache"
}
