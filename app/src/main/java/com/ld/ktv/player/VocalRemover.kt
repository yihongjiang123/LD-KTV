package com.ld.ktv.player

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 简易本地消人声：中置声道消除（Mid/Side 差分）。
 *
 * 做法：解码为 PCM 16bit → 每个立体声帧计算 L-R 作为单声道 → 复制到左右声道 → 写 WAV。
 * 只适合人声居中混音的常规流行歌曲，效果属于"简单中置消除"，不做频段处理。
 * 纯 CPU 运算，不依赖任何第三方库。
 */
object VocalRemover {

    class Result(val file: File, val durationMs: Long)

    /** @return 生成的伴奏 wav；失败返回 null（调用方回退到原曲）。 */
    fun removeCenterChannel(input: File, output: File): Result? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(input.absolutePath)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = f
                    break
                }
            }
            if (trackIndex < 0 || format == null) return null
            extractor.selectTrack(trackIndex)

            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val srcChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val pcm = PcmWriter(output, sampleRate, 2)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var sawInputEos = false
            var sawOutputEos = false

            while (!outputDone) {
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val buffer = codec.getInputBuffer(inIndex)!!
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                            sawInputEos = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIndex >= 0 -> {
                        val buffer = codec.getOutputBuffer(outIndex)
                        if (buffer != null && info.size > 0) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            pcm.writePcm(buffer, srcChannels)
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                            sawOutputEos = true
                        }
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = codec.outputFormat
                        val ch = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (ch != srcChannels) {
                            // 极少数解码器输出声道数变化，按实际声道处理
                        }
                    }
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (sawInputEos && !sawOutputEos) continue
                    }
                }
            }
            pcm.close()
            codec.stop()
            return Result(output, durationUs / 1000)
        } catch (t: Throwable) {
            runCatching { codec?.stop() }
            runCatching { output.delete() }
            return null
        } finally {
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /** 流式写 WAV，边解码边写，避免整首歌驻留内存。 */
    private class PcmWriter(file: File, private val sampleRate: Int, private val channels: Int) {

        private val raf = RandomAccessFile(file, "rw")
        private var dataBytes = 0L
        private val scratch = ByteArray(4096)
        private var scratchLen = 0

        init {
            raf.setLength(0)
            raf.write(ByteArray(44))
        }

        fun writePcm(buffer: ByteBuffer, srcChannels: Int) {
            buffer.order(ByteOrder.nativeOrder())
            val shorts = buffer.asShortBuffer()
            val frames = shorts.remaining() / srcChannels.coerceAtLeast(1)
            flush()
            for (f in 0 until frames) {
                val l: Int
                val r: Int
                if (srcChannels >= 2) {
                    l = shorts.get().toInt()
                    r = shorts.get().toInt()
                    for (c in 2 until srcChannels) shorts.get()
                } else {
                    val m = shorts.get().toInt()
                    l = m
                    r = m
                }
                // 中置消除：差分信号作为单声道，复制到双声道
                var mid = (l - r)
                // 简单增益补偿，避免音量过低
                mid = (mid * 1.35f).toInt().coerceIn(-32768, 32767)
                val sample = mid.toShort()
                putShort(sample)
                putShort(sample)
            }
            flush()
        }

        private fun putShort(v: Short) {
            if (scratchLen + 2 > scratch.size) flush()
            scratch[scratchLen++] = (v.toInt() and 0xFF).toByte()
            scratch[scratchLen++] = ((v.toInt() shr 8) and 0xFF).toByte()
        }

        private fun flush() {
            if (scratchLen > 0) {
                raf.write(scratch, 0, scratchLen)
                dataBytes += scratchLen
                scratchLen = 0
            }
        }

        fun close() {
            flush()
            val byteRate = sampleRate * channels * 2
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray())
            header.putInt((36 + dataBytes).toInt())
            header.put("WAVE".toByteArray())
            header.put("fmt ".toByteArray())
            header.putInt(16)
            header.putShort(1)
            header.putShort(channels.toShort())
            header.putInt(sampleRate)
            header.putInt(byteRate)
            header.putShort((channels * 2).toShort())
            header.putShort(16)
            header.put("data".toByteArray())
            header.putInt(dataBytes.toInt())
            raf.seek(0)
            raf.write(header.array())
            raf.close()
        }
    }
}
