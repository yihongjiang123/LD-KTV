package com.ld.ktv.player

import kotlin.math.abs

/**
 * 极个别冷门歌「整句级错轴」重配门槛（2.2.30，基于 2.2.23 代码隔离新增）。
 *
 * 原则：普通歌曲绝不触碰——
 *  1. 只在「未绑定伴奏音频 hash 的非原生轴歌词」（kugou_lrc 等）上允许评估，官方 hash 绑定词与网易云伴奏词一律不走本门槛；
 *  2. 只接受「纯常数大偏移」：偏移绝对值 >= 2.5s（普通伴奏首声差只有零点几秒到一两秒，2.2.23 首声探测本身处理），且 <= 20s；
 *  3. 两组独立窗口布局（不同窗长/窗数/搜索范围）必须各自满足：
 *     窗口一致率 supportRatio >= 0.85、拟合中位残差 fitMAD <= 35ms、平均色度余弦 >= 0.25、scale 在 0.995..1.005 内；
 *  4. 两组独立测出的偏移量相差 <= 80ms（排除局部副歌/和声段撞上同旋律假峰）。
 * 全部通过才返回常数偏移毫秒（不拉伸逐字间隔）；任一不满足返回 null，调用方回退 2.2.23 原首声探测逻辑。
 */
object ColdSongRematchGate {

    const val MIN_ABS_SHIFT_MS = 2_500L
    const val MAX_ABS_SHIFT_MS = 20_000L
    const val MIN_SUPPORT_RATIO = 0.85
    const val MAX_FIT_MAD_MS = 35.0
    const val MIN_MEAN_COSINE = 0.25
    const val MIN_SCALE = 0.995
    const val MAX_SCALE = 1.005
    const val MAX_PAIR_DIFF_MS = 80.0

    /** 标签是否属于可评估的「非绑定伴奏轴」歌词（严格排除官方绑定词与缓存校准词）。 */
    fun isEligibleLyricTag(tag: String): Boolean =
        tag == "kugou_lrc" || tag == "cache_exact" || tag.startsWith("matched:") || tag.startsWith("target_src:")

    /** 两组独立色度对齐结果的严格一致性裁决；返回常数平移毫秒（t_acc = t_orig + shiftMs）。 */
    fun decideConstantShift(a: LyricAudioAligner.AlignResult?, b: LyricAudioAligner.AlignResult?): Long? {
        if (!passesSingle(a) || !passesSingle(b)) return null
        a!!
        b!!
        if (abs(a.offsetMs - b.offsetMs) > MAX_PAIR_DIFF_MS) return null
        val avg = ((a.offsetMs + b.offsetMs) / 2.0)
        val ms = kotlin.math.round(avg).toLong()
        return if (abs(ms) in MIN_ABS_SHIFT_MS..MAX_ABS_SHIFT_MS) ms else null
    }

    fun passesSingle(r: LyricAudioAligner.AlignResult?): Boolean {
        if (r == null) return false
        return r.supportRatio >= MIN_SUPPORT_RATIO &&
            r.fitMadMs <= MAX_FIT_MAD_MS &&
            r.meanCosine >= MIN_MEAN_COSINE &&
            r.inlierCount >= 8 &&
            r.scale in MIN_SCALE..MAX_SCALE &&
            abs(r.offsetMs) <= MAX_ABS_SHIFT_MS.toDouble()
    }

    /** 用两组不同窗口参数实测原曲→伴奏常数偏移。纯计算，可在单测直接验证。 */
    fun measure(orig: LyricAudioAligner.Features, acc: LyricAudioAligner.Features): Long? {
        val ra = LyricAudioAligner.align(orig, acc, loLagS = -25.0, hiLagS = 25.0, windowCount = 16, windowDurS = 20.0)
        if (!passesSingle(ra)) return null
        val rb = LyricAudioAligner.align(orig, acc, loLagS = -20.0, hiLagS = 20.0, windowCount = 12, windowDurS = 24.0)
        return decideConstantShift(ra, rb)
    }
}
