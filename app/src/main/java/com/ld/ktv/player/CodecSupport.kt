package com.ld.ktv.player

import android.media.MediaCodecInfo.VideoCapabilities
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

/**
 * H.264 硬解能力检测（单次扫描缓存 VideoCapabilities，避免每次 O(n²) 重建 MediaCodecList）。
 * 只用于给 H.264 流选“本机硬解支持的最高原始尺寸”，绝不触碰 AV1/HEVC，也不按网络波动降档。
 */
object CodecSupport {

    private val hardwareAvcCaps: List<VideoCapabilities> by lazy {
        runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { info -> isAvcHardware(info) }
                .mapNotNull { info ->
                    runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities }.getOrNull()
                }
        }.getOrDefault(emptyList())
    }

    private fun isAvcHardware(info: android.media.MediaCodecInfo): Boolean {
        val isAvc = runCatching {
            info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }
        }.getOrDefault(false)
        if (!isAvc) return false
        if (Build.VERSION.SDK_INT >= 29) return runCatching { info.isHardwareAccelerated }.getOrDefault(false)
        val n = info.name.lowercase()
        return !(n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.contains("software") ||
            n.startsWith("omx.ffmpeg") || n.contains("swdec"))
    }

    fun hardwareAvcCodecCount(): Int = hardwareAvcCaps.size

    fun chooseHighestHardwareSupported(
        candidates: List<Pair<Int, Int>>,
        supports: (Int, Int) -> Boolean
    ): Pair<Int, Int>? {
        val supported = candidates.filter { (w, h) -> supports(w, h) }
        return (if (supported.isNotEmpty()) supported else candidates).maxByOrNull { (w, h) -> w.toLong() * h }
    }

    fun canHardwareDecodeSize(width: Int, height: Int): Boolean {
        val list = hardwareAvcCaps
        if (list.isEmpty()) return false
        return list.any { vc -> runCatching { vc.isSizeSupported(width, height) }.getOrDefault(false) }
    }
}
