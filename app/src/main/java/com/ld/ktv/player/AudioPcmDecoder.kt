package com.ld.ktv.player

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.ld.ktv.util.DiagLog
import android.os.Build
import java.io.File
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/**
 * 本地音频解码为 12kHz 单声道 Float PCM（供声学对齐特征提取）。
 * 边解码边按箱形均值低通下采样，原始采样率数据只保留几十到几千样本的小缓冲，不在内存里驻留整首高采样率 PCM。
 */
object AudioPcmDecoder {

    data class Result(val pcm: FloatArray, val durationMs: Long, val isComplete: Boolean = true)

    fun decodeMono12k(file: File, maxDurationSec: Int = 360, isCancelled: () -> Boolean = { false }): Result? {
        if (!file.exists() || file.length() <= 0L) {
            DiagLog.w("AUDIO_PCM_DEC_FAIL", "文件不存在或为空 path=${file.name}")
            return null
        }
        // MP3 优先走进程内 JLayer 解码（纯 CPU 无 MediaCodec 跨进程 IPC 乒乓，且天然支持超时截断文件解到最后一个完整帧）
        if (looksLikeMp3(file)) {
            val jRes = decodeMp3JLayer(file, maxDurationSec, isCancelled)
            if (jRes != null || isCancelled() || Thread.currentThread().isInterrupted) return jRes
            DiagLog.w("AUDIO_PCM_DEC_FALLBACK", "JLayer 产出过短，回退 MediaCodec 解码 name=${file.name}")
        }
        val decStartMs = System.currentTimeMillis()
        val maxOutSamples = maxDurationSec.coerceIn(30, 600) * LyricAudioAligner.TARGET_SR
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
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
            if (trackIndex < 0 || format == null) {
                DiagLog.w("AUDIO_PCM_DEC_FAIL", "MediaExtractor无音轨 trackCount=${extractor.trackCount} size=${file.length()} name=${file.name} costMs=${System.currentTimeMillis() - decStartMs}")
                return null
            }
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44_100
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            if (sampleRate <= 0 || channels <= 0) return null

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val estOut = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                val durUs = format.getLong(MediaFormat.KEY_DURATION).coerceAtMost(maxDurationSec * 1_000_000L)
                ((durUs / 1_000_000.0) * LyricAudioAligner.TARGET_SR + 48_000L).toInt().coerceAtMost(maxOutSamples)
            } else min(maxOutSamples, 6_000_000)
            var outArr = FloatArray(estOut.coerceAtLeast(120_000))
            var outCount = 0

            val ratio = sampleRate.toDouble() / LyricAudioAligner.TARGET_SR
            // 滑窗缓冲存放已解码的单声道源采样，只保留当前输出位置之后未消费的少量样本
            var winBuf = FloatArray(16_384)
            var winLen = 0
            var winStartGlobal: Long = 0L
            var outIndex: Long = 0L

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            var lastProgressMs = System.currentTimeMillis()
            var lastProgressOutCount = 0
            var deqInCount = 0
            // 硬上限由循环内 hardDeadlineMs 控制

            fun processMonoChunk(chunk: FloatArray) {
                if (chunk.isEmpty()) return
                // 丢弃当前输出采样已消费掉的旧样本
                val nextNeedGlobal = outIndex * ratio
                val drop = min(max(0.0, nextNeedGlobal - winStartGlobal).toInt(), winLen)
                if (drop > 0) {
                    val rem = winLen - drop
                    for (k in 0 until rem) winBuf[k] = winBuf[drop + k]
                    winLen = rem
                    winStartGlobal += drop
                }
                if (winLen + chunk.size > winBuf.size) {
                    var newCap = winBuf.size * 2
                    while (newCap < winLen + chunk.size) newCap *= 2
                    winBuf = winBuf.copyOf(newCap)
                }
                for (k in chunk.indices) winBuf[winLen + k] = chunk[k]
                winLen += chunk.size

                while (outCount < maxOutSamples) {
                    val spanStart = outIndex * ratio
                    val spanEnd = max(spanStart + 1.0, (outIndex + 1) * ratio)
                    val relStart = (spanStart - winStartGlobal).toInt()
                    val relEnd = (spanEnd - winStartGlobal).toInt().coerceAtMost(winLen)
                    if (relStart < 0 || relStart >= winLen) break
                    if (spanEnd > winStartGlobal + winLen) break
                    val s0 = relStart.coerceIn(0, winLen - 1)
                    val s1 = max(s0 + 1, relEnd).coerceAtMost(winLen)
                    var sum = 0.0
                    for (i in s0 until s1) sum += winBuf[i]
                    if (outCount >= outArr.size) {
                        if (outCount >= maxOutSamples) return
                        outArr = outArr.copyOf(min(maxOutSamples, outArr.size * 2))
                    }
                    outArr[outCount] = (sum / (s1 - s0)).toFloat()
                    outCount++
                    outIndex++
                }
            }

            var cancelledByCaller = false
            val hardDeadlineMs = 60_000L
            while (!outputDone) {
                val nowLoop = System.currentTimeMillis()
                if (isCancelled() || Thread.currentThread().isInterrupted) {
                    cancelledByCaller = true
                    break
                }
                if (nowLoop > decStartMs + hardDeadlineMs || outCount >= maxOutSamples) break
                // 只有真正产出 PCM 才算进展；无产出超过 15s 才判停滞
                if (outCount != lastProgressOutCount) {
                    lastProgressOutCount = outCount
                    lastProgressMs = nowLoop
                }
                if (nowLoop - lastProgressMs > 15_000L) {
                    DiagLog.w("AUDIO_PCM_DEC_FAIL", "解码器15秒无PCM产出停滞 outSamples=$outCount deqIn=$deqInCount inputDone=$inputDone elapsedMs=${nowLoop - decStartMs}")
                    break
                }

                var didWork = false
                try {
                // 1) 一次性塞满当前所有空闲输入缓冲，避免每帧往返阻塞
                if (!inputDone) {
                    while (true) {
                        val inIndex = codec.dequeueInputBuffer(0L)
                        if (inIndex < 0) break
                        val inputBuf = codec.getInputBuffer(inIndex)
                        val size = if (inputBuf != null) extractor.readSampleData(inputBuf, 0) else -1
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                            deqInCount++
                        }
                        didWork = true
                        if (inputDone) break
                    }
                }

                // 2) 先阻塞等首批输出（本轮已塞输入或无输出才短等），随后 0ms 非阻塞连续排空全部输出缓冲
                var firstOut = true
                while (!outputDone && outCount < maxOutSamples) {
                    val waitUs = if (firstOut) (if (didWork) 2_000_000L else 5_000_000L) else 0L
                    firstOut = false
                    val outIndexCodec = codec.dequeueOutputBuffer(info, waitUs)
                    when {
                        outIndexCodec >= 0 -> {
                            val buffer = codec.getOutputBuffer(outIndexCodec)
                            if (buffer != null && info.size > 0) {
                                buffer.order(ByteOrder.LITTLE_ENDIAN)
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                val ch = channels.coerceAtLeast(1)
                                if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                    val frameBytes = 4 * ch
                                    val frames = (info.size / frameBytes).coerceAtLeast(0)
                                    val chunk = FloatArray(frames)
                                    for (f in 0 until frames) {
                                        var acc = 0f
                                        for (c in 0 until ch) acc += buffer.float
                                        chunk[f] = acc / ch
                                    }
                                    processMonoChunk(chunk)
                                } else {
                                    val frameBytes = 2 * ch
                                    val frames = (info.size / frameBytes).coerceAtLeast(0)
                                    val chunk = FloatArray(frames)
                                    if (frames > 0) {
                                        val dup = buffer.duplicate()
                                        dup.order(ByteOrder.LITTLE_ENDIAN)
                                        val sb = dup.asShortBuffer()
                                        val raw = ShortArray(frames * ch)
                                        sb.get(raw, 0, frames * ch)
                                        val scale = 1f / (32768f * ch)
                                        for (f in 0 until frames) {
                                            var acc = 0
                                            val base = f * ch
                                            for (c in 0 until ch) acc += raw[base + c].toInt()
                                            chunk[f] = acc * scale
                                        }
                                    }
                                    processMonoChunk(chunk)
                                }
                            }
                            codec.releaseOutputBuffer(outIndexCodec, false)
                            didWork = true
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                outputDone = true
                                break
                            }
                        }
                        outIndexCodec == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val of = codec.outputFormat
                            val ch = if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) of.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else channels
                            val sr = if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) of.getInteger(MediaFormat.KEY_SAMPLE_RATE) else sampleRate
                            channels = ch.coerceAtLeast(1)
                            sampleRate = if (sr > 0) sr else sampleRate
                            if (Build.VERSION.SDK_INT >= 24 && of.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                pcmEncoding = of.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            }
                            didWork = true
                        }
                        else -> break
                    }
                }
                } catch (ct: Throwable) {
                    // 部分/损坏帧触发 CodecException 时保留已解码的干净 PCM 前缀，不再整段丢弃
                    if (isCancelled() || Thread.currentThread().isInterrupted) cancelledByCaller = true
                    DiagLog.w("AUDIO_PCM_CODEC_BREAK", "解码中断保留已出PCM durMs=${outCount * 1_000L / LyricAudioAligner.TARGET_SR} ex=${ct.javaClass.simpleName}:${ct.message}")
                    break
                }
            }
            // 不在对齐主线程同步调用 codec.stop()（异常/部分帧后模拟器软解码 stop 可能永久阻塞）
            if (cancelledByCaller) {
                DiagLog.i("AUDIO_PCM_DEC_CANCEL", "解码随任务取消提前退出 outDurMs=${outCount * 1_000L / LyricAudioAligner.TARGET_SR} deqIn=$deqInCount")
                return null
            }
            val durOutMs = outCount * 1_000L / LyricAudioAligner.TARGET_SR
            val complete = outputDone || outCount >= maxOutSamples
            if (outCount < LyricAudioAligner.TARGET_SR * 20) {
                DiagLog.w("AUDIO_PCM_DEC_FAIL", "解码产出过短 durMs=$durOutMs inputDone=$inputDone outputDone=$outputDone deqIn=$deqInCount elapsedMs=${System.currentTimeMillis() - decStartMs} mime=$mime")
                return null
            }
            val pcm = if (outCount == outArr.size) outArr else outArr.copyOf(outCount)
            if (!complete) {
                DiagLog.w("AUDIO_PCM_DEC_PARTIAL", "解码未达EOS即中止 durMs=$durOutMs inputDone=$inputDone outputDone=$outputDone costMs=${System.currentTimeMillis() - decStartMs}")
            } else {
                DiagLog.i("AUDIO_PCM_DEC_OK", "解码完成 durMs=$durOutMs costMs=${System.currentTimeMillis() - decStartMs}")
            }
            return Result(pcm, durOutMs, complete)
        } catch (t: Throwable) {
            DiagLog.w("AUDIO_PCM_DEC_FAIL", "解码异常 ${t.javaClass.simpleName}:${t.message} elapsedMs=${System.currentTimeMillis() - decStartMs} name=${file.name}")
            return null
        } finally {
            val cRef = codec
            val exRef = extractor
            codec = null
            Thread {
                runCatching { cRef?.stop() }
                runCatching { cRef?.release() }
                runCatching { exRef.release() }
            }.apply { isDaemon = true; name = "pcm-codec-release"; start() }
        }
    }

    /** MP3 帧头校验：11 位同步 + 非 00 Layer 字段（AAC ADTS 第二字节为 0xF1/0xF9，Layer 位恰为 00，据此排除）+ 合法码率与采样率索引。 */
    private fun isMp3Sync(b0: Int, b1: Int, b2: Int): Boolean {
        if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return false
        if ((b1 and 0x06) == 0) return false // AAC ADTS 在此落入 Layer=00
        if ((b2 shr 4) !in 1..14) return false
        if ((b2 and 0x0C) == 0x0C) return false
        return true
    }

    /** 通过文件头（跳过 ID3v2 标签）判断 MP3 帧同步字，不依赖文件扩展名（下载临时文件后缀为 .audio）。 */
    internal fun looksLikeMp3(file: File): Boolean {
        return try {
            file.inputStream().use { ins ->
                val head = ByteArray(10)
                var read = 0
                while (read < 10) {
                    val n = ins.read(head, read, 10 - read)
                    if (n < 0) break
                    read += n
                }
                if (read < 4) return false
                if (head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) return true
                if (isMp3Sync(head[0].toInt() and 0xFF, head[1].toInt() and 0xFF, head[2].toInt() and 0xFF)) return true
                if (read >= 10) {
                    val tagLen = 10 + ((head[6].toInt() and 0x7F) shl 21) + ((head[7].toInt() and 0x7F) shl 14) +
                        ((head[8].toInt() and 0x7F) shl 7) + (head[9].toInt() and 0x7F)
                    if (tagLen > 10 && tagLen + 2L <= file.length()) {
                        ins.skip(tagLen - 10L)
                        val b0 = ins.read()
                        val b1 = ins.read()
                        val b2 = ins.read()
                        return isMp3Sync(b0, b1, b2)
                    }
                }
                false
            }
        } catch (_: Throwable) { false }
    }

    /** 进程内 JLayer MP3 解码 + 盒式均值降采样为 12kHz 单声道；帧流末尾被截断时保留已解码的全部完整帧。 */
    private fun decodeMp3JLayer(file: File, maxDurationSec: Int, isCancelled: () -> Boolean): Result? {
        val startMs = System.currentTimeMillis()
        val targetSr = LyricAudioAligner.TARGET_SR
        val maxOutSamples = maxDurationSec.coerceIn(30, 600) * targetSr
        var outArr = FloatArray(((maxDurationSec * targetSr) + 48_000).coerceAtMost(maxOutSamples).coerceAtLeast(240_000))
        var outCount = 0
        var outIndex = 0L
        var tailBuf = FloatArray(0)
        var tailStartGlobal = 0L
        var frames = 0
        var cleanEof = false
        var hardErr = false
        var cancelled = false

        val fis = java.io.FileInputStream(file)
        // 必须包大缓冲：JLayer Bitstream 默认逐字节 read()，裸 FileInputStream 会每字节一次 read 系统调用（百万级 syscall）
        val bitstream = javazoom.jl.decoder.Bitstream(java.io.BufferedInputStream(fis, 64 * 1024))
        val decoder = javazoom.jl.decoder.Decoder()
        try {
            while (outCount < maxOutSamples) {
                if (isCancelled() || Thread.currentThread().isInterrupted) {
                    cancelled = true
                    break
                }
                val h: javazoom.jl.decoder.Header? = try {
                    bitstream.readFrame()
                } catch (_: Throwable) {
                    hardErr = true
                    null
                }
                if (h == null) {
                    cleanEof = true
                    break
                }
                val sb = try {
                    decoder.decodeFrame(h, bitstream) as? javazoom.jl.decoder.SampleBuffer
                } catch (_: Throwable) {
                    hardErr = true
                    null
                }
                runCatching { bitstream.closeFrame() }
                if (sb == null) break
                val ch = sb.channelCount.coerceAtLeast(1)
                val raw = sb.buffer
                val totalShorts = sb.bufferLength.coerceAtMost(raw.size)
                val monoN = totalShorts / ch
                if (monoN <= 0) continue
                val sr = if (sb.sampleFrequency > 0) sb.sampleFrequency else h.frequency().takeIf { it > 0 } ?: 44_100
                val chunk = FloatArray(monoN)
                val scale = 1f / (32768f * ch)
                for (i in 0 until monoN) {
                    var acc = 0
                    val bIdx = i * ch
                    for (c in 0 until ch) acc += raw[bIdx + c].toInt()
                    chunk[i] = acc * scale
                }
                val all = FloatArray(tailBuf.size + chunk.size)
                System.arraycopy(tailBuf, 0, all, 0, tailBuf.size)
                System.arraycopy(chunk, 0, all, tailBuf.size, chunk.size)
                val ratio = sr.toDouble() / targetSr
                val allEndGlobal = tailStartGlobal + all.size
                while (outCount < maxOutSamples) {
                    val spanStart = outIndex * ratio
                    val spanEnd = (outIndex + 1) * ratio
                    if (spanEnd > allEndGlobal + 1e-6) break
                    val i0 = kotlin.math.floor(spanStart - tailStartGlobal).toInt().coerceIn(0, all.size - 1)
                    val i1 = kotlin.math.floor(spanEnd - tailStartGlobal).toInt().coerceIn(i0 + 1, all.size)
                    var sum = 0.0
                    for (i in i0 until i1) sum += all[i]
                    if (outCount >= outArr.size) outArr = outArr.copyOf(min(maxOutSamples, outArr.size * 2))
                    outArr[outCount] = (sum / (i1 - i0)).toFloat()
                    outCount++
                    outIndex++
                }
                val keepFrom = kotlin.math.floor(outIndex * ratio - tailStartGlobal).toInt().coerceIn(0, all.size)
                tailBuf = all.copyOfRange(keepFrom, all.size)
                tailStartGlobal += keepFrom
                frames++
            }
        } catch (t: Throwable) {
            DiagLog.w("AUDIO_PCM_DEC_FAIL", "JLayer MP3 解码异常 ${t.javaClass.simpleName}:${t.message}")
            return null
        } finally {
            runCatching { bitstream.close() }
            runCatching { fis.close() }
        }
        if (cancelled) {
            DiagLog.i("AUDIO_PCM_DEC_CANCEL", "JLayer 解码随任务取消退出 durMs=${outCount * 1_000L / targetSr} frames=$frames")
            return null
        }
        val durMs = outCount * 1_000L / targetSr
        if (outCount < targetSr * 5) {
            DiagLog.w("AUDIO_PCM_DEC_FAIL", "JLayer 解码产出过短 durMs=$durMs frames=$frames")
            return null
        }
        // 只有非异常自然读到流末尾或达到目标秒数上限才算完整；截断异常结束交由上层按时长比例判定
        val complete = (cleanEof || outCount >= maxOutSamples) && !hardErr || outCount >= maxOutSamples
        DiagLog.i("AUDIO_PCM_DEC_OK", "JLayer 解码完成 durMs=$durMs frames=$frames costMs=${System.currentTimeMillis() - startMs} complete=$complete")
        return Result(outArr.copyOf(outCount), durMs, complete)
    }
}
