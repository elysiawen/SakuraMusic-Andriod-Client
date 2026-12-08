package com.sakura.music.core.lan.miplay

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 妙播需要的是**裸 AAC-LC AU**（不带 ADTS 头，每帧 1024 samples）。
 *
 * 桌面端在渲染进程用 WebCodecs 的 `AudioEncoder` 做这件事；安卓没有 WebCodecs，
 * 所以这里走 `MediaExtractor` + `MediaCodec`：
 *
 * ```
 * 音频文件 → MediaExtractor 解封装 → MediaCodec 解码器 → PCM 16bit
 *          → （必要时重采样到 48kHz）→ MediaCodec AAC 编码器 → 裸 AU
 * ```
 *
 * 一首 5 分钟的歌在本机 CPU 上大约 3~6 秒编完，和桌面端同量级。
 *
 * ## 采样率**必须**是 48 kHz，这是协议的硬要求
 *
 * 曾经这里写着「按源采样率配置编码器，44.1kHz 的 AAC-LC 完全合法」——
 * 从通用音频角度看没错，但妙播接收端不认：
 *
 * ```
 * [miplay] error {"message":"小米妙播音频流失败：unsupported MiPlay AAC
 *                 sample rate 44100 Hz; expected 48000 Hz"}
 * [miplay] media_channel_closed {"reason":"peer_eof"}
 * ```
 *
 * 接收端在收到第一个音频帧后校验采样率，不符就**直接关掉音频通道**
 * （`peer_eof`）。我们这边看到的只是 `streamLoop` 写 socket 时的
 * `Connection reset`——发出 13 帧之后连接就断了，编码器还在傻傻地
 * 把剩下 240 秒的 AU 全推给一个已经关掉的队列。
 *
 * 所以：解码出 44.1kHz 的 PCM 之后必须重采样到 48kHz 再编码。
 * 不重采样、直接把 44.1kHz 的 PCM 喂给配置成 48kHz 的编码器是错的
 * （声音快 8.8%，整首歌变调），必须真的做重采样。
 *
 * 重采样用线性插值：妙播是 128kbps 的 AAC 推流，接收端是电视扬声器，
 * 线性插值的失真在这个场景下完全听不出来，而它没有额外依赖、不会引入
 * 几十毫秒的滤波延迟（多相滤波器的群延迟会让首播更慢）。
 */
class MiPlayEncoder {

    /** 跨 `feedEncoder` 调用的重采样状态（相位、上一块的尾帧）。 */
    private val resampler = Resampler()

    /** 编码结果。采样率和声道数决定 ADTS 头和 AU 时长，必须回传给会话层。 */
    data class Result(
        val sampleRate: Int,
        val channelCount: Int,
        /** 已产出的 AU 数。 */
        val auCount: Int,
    ) {
        /** 一个 AU 的墙钟时长（微秒）：1024 samples。 */
        val auUs: Double get() = 1_000_000.0 * 1024 / sampleRate
    }

    /**
     * 把 [file] 解码并编码成 AAC AU。
     *
     * **这是个 suspend 函数**，虽然内部全是阻塞的 MediaCodec 调用。原因在
     * `onAu`：它要能挂起。编码速度（数千 AU/秒）和推流速度（46 AU/秒）差两个
     * 数量级，中间必须有背压——`onAu` 里 `pushAu` 挂起等队列腾位置时，整条
     * 编码流水线就自然停下来，不会把几千个 AU 全塞进内存或（更糟）被丢掉。
     *
     * @param onFormat 解码器吐出真实采样率/声道数时回调一次，**早于任何 onAu**。
     *   续播要按 AU 时长算「跳过几个 AU」，而这个时长依赖采样率——等第一个 AU
     *   才拿到就晚了，前面几个已经推出去了。
     * @param onAu 每产出一个 AU 就回调一次。可以挂起（背压）。
     * @param onProgress 0.0..1.0 的进度回调，只用于 UI 显示。
     * @param startUs 从文件的第几微秒开始编码。**必须让 extractor 直接跳过去**，
     *   不能「解码全部再丢掉前面」——见下面的说明。
     */
    suspend fun encode(
        file: File,
        onFormat: ((sampleRate: Int, channelCount: Int, startOffsetUs: Long) -> Unit)? = null,
        onAu: suspend (ByteArray) -> Unit,
        onProgress: ((Float) -> Unit)? = null,
        startUs: Long = 0L,
    ): Result {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        /** `seekTo` 之后解封装器的实际位置（微秒）；没 seek 时等于 startUs。 */
        var actualStartUs = startUs
        try {
            extractor.setDataSource(file.absolutePath)

            // 只处理第一条音频轨：视频轨（封面上常见）对我们没用
            var trackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    inputFormat = fmt
                    break
                }
            }
            if (trackIndex < 0 || inputFormat == null) {
                throw MiPlayException("文件里没有音频轨：${file.name}")
            }
            extractor.selectTrack(trackIndex)

            /*
             * **直接跳到起点，不要「解码全部再丢前面」。**
             *
             * 原来续播靠的是「解出 AU 后丢掉前 N 个」。那意味着 seek 到 2 分 33 秒
             * 时，编码器要把前 153 秒（约 7000 帧）**完整解码 + 编码**一遍再丢掉：
             * 实测花了 **16~23 秒**，这段时间设备一个字节音频都收不到。
             *
             * 用户看到的正是「画面出来了，声音要等十几二十秒才响」。
             *
             * `MediaExtractor.seekTo` 让解封装器直接跳到关键帧，解码器只需要处理
             * 目标位置附近的数据。代价是跳到的是**关键帧**（音频通常 0.5~2 秒一个），
             * 所以实际起点可能比要求的位置略早——这正好，多出来的部分由
             * `MiPlayTarget` 里原有的 `skipAus` 逻辑补丢掉（那时只剩几十帧，
             * 开销可以忽略）。
             */
            if (startUs > 0) {
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                /*
                 * 记下**解封装器实际落在哪里**。
                 *
                 * `seekTo(PREVIOUS_SYNC)` 跳到的是目标位置之前最近的关键帧，
                 * 实际位置可能比 `startUs` 早 0.5~2 秒。调用方要按这个差值
                 * 补丢几十帧，否则声音会比用户要求的早开始。
                 *
                 * `sampleTime` 在 `seekTo` 之后就是新的当前位置（微秒）。
                 */
                val landed = extractor.sampleTime
                if (landed >= 0) actualStartUs = landed
            }

            val mime = inputFormat.getString(MediaFormat.KEY_MIME)!!
            val durationUs = inputFormat.getLongOrDefault(MediaFormat.KEY_DURATION, 0L)

            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()

            // 采样率/声道数要到解码器输出格式里才准（容器声明的可能和实际不同）
            var sampleRate = inputFormat.getIntOrDefault(MediaFormat.KEY_SAMPLE_RATE, 44100)
            var channelCount = inputFormat.getIntOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 2)
            var pcmEncoding = android.media.AudioFormat.ENCODING_PCM_16BIT

            val sink = AuSink(onAu)
            var auCount = 0

            /* ---------------- 解码 ---------------- */
            val info = MediaCodec.BufferInfo()
            val pcm = ByteArrayOutputStream(1 shl 18)
            var sawInputEos = false
            var sawOutputEos = false
            var encoderReady = false

            while (!sawOutputEos) {
                // 喂输入
                if (!sawInputEos) {
                    val inIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val buf = decoder.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(
                                inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            sawInputEos = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                // 取输出
                val outIdx = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val out = decoder.outputFormat
                    sampleRate = out.getIntOrDefault(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                    channelCount = out.getIntOrDefault(MediaFormat.KEY_CHANNEL_COUNT, channelCount)
                    pcmEncoding = out.getIntOrDefault(
                        MediaFormat.KEY_PCM_ENCODING,
                        android.media.AudioFormat.ENCODING_PCM_16BIT,
                    )
                    /*
                     * 编码器**永远**按 48kHz 起：这是妙播的硬要求，不是偏好。
                     *
                     * 源是 44.1kHz 时下面的 `feedEncoder` 会先把 PCM 重采样
                     * 到 48kHz 再喂进来，所以这里不能再用 `sampleRate`。
                     */
                    encoder = startEncoder(TARGET_SAMPLE_RATE, channelCount)
                    encoderReady = true
                    // 回调里报 48kHz：会话层要用它算 AU 墙钟时长（1024/48000）
                    onFormat?.invoke(TARGET_SAMPLE_RATE, channelCount, actualStartUs)
                } else if (outIdx >= 0) {
                    val buf = decoder.getOutputBuffer(outIdx)!!
                    if (info.size > 0) {
                        val chunk = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.get(chunk, 0, info.size)
                        pcm.write(chunk)

                        // 还没拿到输出格式时先攒着；一旦编码器就绪就边攒边推
                        if (encoderReady && pcm.size() >= PCM_CHUNK_BYTES) {
                            auCount += feedEncoder(encoder!!, pcm.toByteArray(), sampleRate, channelCount, pcmEncoding, sink)
                            pcm.reset()
                        }
                    }
                    decoder.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        sawOutputEos = true
                    }

                    if (durationUs > 0 && onProgress != null) {
                        onProgress((info.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f))
                    }
                }
            }

            /* ---------------- 编码收尾 ---------------- */
            if (!encoderReady) {
                // 极短的文件可能一直没触发 INFO_OUTPUT_FORMAT_CHANGED
                encoder = startEncoder(TARGET_SAMPLE_RATE, channelCount)
                encoderReady = true
                onFormat?.invoke(TARGET_SAMPLE_RATE, channelCount, actualStartUs)
            }
            if (pcm.size() > 0) {
                auCount += feedEncoder(encoder!!, pcm.toByteArray(), sampleRate, channelCount, pcmEncoding, sink)
                pcm.reset()
            }
            auCount += drainEncoder(encoder!!, sink, endOfStream = true)
            onProgress?.invoke(1f)

            Log.d(
                TAG,
                "编码完成：${file.name} 源 ${sampleRate}Hz ${channelCount}ch → " +
                    "${TARGET_SAMPLE_RATE}Hz，$auCount 个 AU",
            )
            return Result(TARGET_SAMPLE_RATE, channelCount, auCount)
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { extractor.release() }
        }
    }

    /* ============================================================
     * 编码器
     * ============================================================ */

    private fun startEncoder(sampleRate: Int, channelCount: Int): MediaCodec {
        val fmt = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount,
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            /*
             * 128kbps 是妙播场景的合理值：
             * 设备端是电视/音箱的扬声器，再高听不出差别，而这条流是
             * **手机上行**——码率直接等于用户 Wi-Fi 的持续占用。
             */
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        return codec
    }

    /**
     * 把一段 PCM 喂进编码器，并把编出来的 AU 立刻交出去。
     *
     * 每次喂完都排空一次输出缓冲：AAC 编码器内部有延迟，不排空会让
     * 已编好的 AU 压在 codec 里，首播那几个 AU 迟迟出不来。
     *
     * **源采样率不是 48kHz 时先重采样。** 编码器始终按 48kHz 配置
     * （妙播的硬要求），把 44.1kHz 的 PCM 直接喂进去会让声音快 8.8%、
     * 整首歌变调；而把编码器配成 44.1kHz 则会被接收端直接拒绝
     * （`unsupported MiPlay AAC sample rate 44100 Hz`）。
     */
    private suspend fun feedEncoder(
        encoder: MediaCodec,
        pcm: ByteArray,
        sampleRate: Int,
        channelCount: Int,
        pcmEncoding: Int,
        sink: AuSink,
    ): Int {
        val decoded = if (pcmEncoding == android.media.AudioFormat.ENCODING_PCM_FLOAT) {
            floatToShort(pcm)
        } else {
            pcm
        }

        /*
         * 重采样。用 `Resampler` 而不是一次性函数：它是**有状态**的，
         * 要在两次调用之间记住上一块 PCM 的尾巴，否则每块的接缝处会
         * 出现一次相位跳变（听感上是每 186ms 一个轻微的「咔」）。
         */
        val data = if (sampleRate != TARGET_SAMPLE_RATE) {
            resampler.resample(decoded, sampleRate, TARGET_SAMPLE_RATE, channelCount)
        } else {
            decoded
        }

        var offset = 0
        var produced = 0
        val bytesPerFrame = 2 * channelCount
        var noInputRounds = 0
        while (offset < data.size) {
            val inIdx = encoder.dequeueInputBuffer(TIMEOUT_US)
            if (inIdx < 0) {
                // 输入缓冲暂时没有：先排空输出再试。
                // **必须有退出条件**：编码器卡死时这里会永远循环下去。
                produced += drainEncoder(encoder, sink, endOfStream = false)
                if (++noInputRounds > 50) {
                    Log.w(TAG, "编码器输入缓冲长时间不可用，丢弃剩余 PCM")
                    return produced
                }
                continue
            }
            noInputRounds = 0
            val buf = encoder.getInputBuffer(inIdx)!!
            buf.clear()
            // 必须按整帧喂：半个采样帧会让编码器把左右声道错位
            val room = (buf.capacity() / bytesPerFrame) * bytesPerFrame
            val n = minOf(room, data.size - offset)
            buf.put(data, offset, n)
            encoder.queueInputBuffer(inIdx, 0, n, 0, 0)
            offset += n
            produced += drainEncoder(encoder, sink, endOfStream = false)
        }
        return produced
    }

    /**
     * 线性插值重采样器，**跨块保持状态**。
     *
     * 每次调用只处理一块 PCM（约 186ms），块与块之间必须保留：
     * - `lastFrame`：上一块的最后一个采样帧，用作本块第一个输出点的左邻；
     * - `fracPos`：跨块的相位小数部分。
     *
     * 不保留的话每块开头都会从相位 0 重新起算，接缝处丢/重几个采样，
     * 累积起来就是周期性爆音。
     *
     * 声道数按帧处理（L/R 交错），不能按单个采样点插值——那会把左右声道混在一起。
     */
    private class Resampler {
        /** 上一块的最后一个采样帧，作为本块的左邻。 */
        private var lastFrame: ShortArray? = null
        /** 跨块保留的相位小数部分，取值 `[0, 1)`。 */
        private var fracPos = 0.0

        fun resample(src: ByteArray, srcRate: Int, dstRate: Int, channels: Int): ByteArray {
            val srcBuf = ByteBuffer.wrap(src).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val srcFrames = srcBuf.remaining() / channels
            if (srcFrames <= 0) return ByteArray(0)

            /*
             * 把「上一块的尾帧」当成虚拟第 0 帧，本块从虚拟第 1 帧开始。
             *
             * 这样跨块的插值区间天然连续：本块第一个输出点的左邻就是上一块的
             * 尾帧，不需要任何特判。
             *
             * 之前的写法用 `pos - srcFrames` 求跨块相位，算出的是**负数**
             * （`-1 + 1/ratio`），于是 `idx * channels + ch` 变成 `-2`，
             * 直接抛 `index=-2 out of bounds`，整首歌编码失败。
             */
            val hasPrev = lastFrame != null
            val virtualCount = srcFrames + if (hasPrev) 1 else 0

            // 虚拟下标取帧：0 是上一块尾帧（若有），其余是本源块
            fun frameAt(vIdx: Int, ch: Int): Double = when {
                hasPrev && vIdx == 0 -> lastFrame!![ch].toDouble()
                else -> srcBuf.get((vIdx - if (hasPrev) 1 else 0) * channels + ch).toDouble()
            }

            val ratio = dstRate.toDouble() / srcRate
            // 起始虚拟下标：有左邻时从 1 开始（第一个真实采样点）
            val startPos = if (hasPrev) 1.0 + fracPos else fracPos
            val maxPos = (virtualCount - 1).toDouble()
            if (startPos >= maxPos) {
                lastFrame = ShortArray(channels) { ch -> frameAt(virtualCount - 1, ch).toInt().toShort() }
                fracPos = 0.0
                return ByteArray(0)
            }

            val outFrames = ((maxPos - startPos) * ratio).toInt() + 1
            if (outFrames <= 0) {
                lastFrame = ShortArray(channels) { ch -> frameAt(virtualCount - 1, ch).toInt().toShort() }
                return ByteArray(0)
            }

            val out = ByteArray(outFrames * channels * 2)
            val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()

            var pos = startPos
            for (i in 0 until outFrames) {
                val clamped = pos.coerceIn(0.0, maxPos)
                val idx = clamped.toInt().coerceIn(0, virtualCount - 1)
                val frac = clamped - idx

                for (ch in 0 until channels) {
                    val a = frameAt(idx, ch)
                    val b = if (idx + 1 < virtualCount) frameAt(idx + 1, ch) else a
                    val v = (a + (b - a) * frac).toInt().coerceIn(-32768, 32767)
                    outBuf.put(v.toShort())
                }
                pos += 1.0 / ratio
            }

            lastFrame = ShortArray(channels) { ch -> frameAt(virtualCount - 1, ch).toInt().toShort() }
            // 剩余相位：相对「本块最后一帧之后」的位置，归一到 [0,1)
            val leftover = pos - maxPos
            fracPos = if (leftover.isFinite()) leftover.coerceIn(0.0, 0.999999) else 0.0
            return out
        }
    }

    /**
     * 排空编码器输出。返回这次交出去的 AU 数。
     *
     * 收尾（`endOfStream = true`）时给 TRY_AGAIN 设了次数上限：正常情况编码器
     * 收到 EOS 后会在几十毫秒内吐出最后几个 AU，但某些 ROM 的 AAC 编码器在
     * 输入缓冲全满时会一直回 TRY_AGAIN。没有上限的话这里就是个死循环——
     * 而它跑在 `Dispatchers.IO` 上，用户看到的是「投送一直不结束、也不报错」。
     */
    private suspend fun drainEncoder(encoder: MediaCodec, sink: AuSink, endOfStream: Boolean): Int {
        val info = MediaCodec.BufferInfo()
        var count = 0
        if (endOfStream) {
            val inIdx = encoder.dequeueInputBuffer(TIMEOUT_US)
            if (inIdx >= 0) {
                encoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
        }
        var idleRounds = 0
        while (true) {
            val outIdx = encoder.dequeueOutputBuffer(info, if (endOfStream) TIMEOUT_US else 0)
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) return count
                // 收尾阶段最多空转 50 轮（约 500ms），到点就放弃
                if (++idleRounds > 50) {
                    Log.w(TAG, "编码器收尾超时，放弃剩余输出")
                    return count
                }
                continue
            }
            idleRounds = 0
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (outIdx < 0) continue

            val buf: ByteBuffer = encoder.getOutputBuffer(outIdx)!!
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                /*
                 * **必须跳过 CODEC_CONFIG。**
                 *
                 * 编码器启动后会先吐一个 `BUFFER_FLAG_CODEC_CONFIG` 缓冲，
                 * 里面是 AudioSpecificConfig（2 字节解码器配置），不是音频数据。
                 * 当成 AU 送出去的话，设备会拿它去解 ADTS 帧头，
                 * 整条流的帧边界从此错位——表现是「连上了但没声音」。
                 */
                val au = ByteArray(info.size)
                buf.position(info.offset)
                buf.get(au, 0, info.size)
                sink.accept(au)
                count++
            }
            encoder.releaseOutputBuffer(outIdx, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return count
        }
    }

    /**
     * 解码器输出 float PCM 时转成 16bit。
     *
     * 少数设备（尤其带音效后处理的）解码器输出 `ENCODING_PCM_FLOAT`，
     * 直接当 16bit 喂给编码器会把波形解释成噪声。
     */
    private fun floatToShort(pcm: ByteArray): ByteArray {
        val n = pcm.size / 4
        val out = ByteArray(n * 2)
        val src = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val dst = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for (i in 0 until n) {
            dst.put((src.get(i).coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        }
        return out
    }

    /** 把 AU 交出去的小包装。`accept` 是 suspend，把背压一路传回编码循环。 */
    private class AuSink(private val onAu: suspend (ByteArray) -> Unit) {
        suspend fun accept(au: ByteArray) = onAu(au)
    }

    private fun MediaFormat.getIntOrDefault(key: String, default: Int): Int =
        if (containsKey(key)) getInteger(key) else default

    private fun MediaFormat.getLongOrDefault(key: String, default: Long): Long =
        if (containsKey(key)) getLong(key) else default

    companion object {
        private const val TAG = "MiPlayEncoder"
        private const val TIMEOUT_US = 10_000L

        /**
         * 妙播音频流的**强制采样率**。
         *
         * 不是「推荐值」——接收端收到第一个音频帧后会校验，不符就直接
         * 关掉音频通道（实测 SoundFlow 报
         * `unsupported MiPlay AAC sample rate 44100 Hz; expected 48000 Hz`，
         * 随后 `media_channel_closed {"reason":"peer_eof"}`）。
         */
        const val TARGET_SAMPLE_RATE = 48_000

        /**
         * 攒到 32KB PCM 再喂编码器。
         *
         * 太小会让 `dequeueInputBuffer` 的调用频率高到占满 CPU；
         * 太大则首播延迟变长（32KB @ 44.1k stereo ≈ 186ms）。
         */
        private const val PCM_CHUNK_BYTES = 32 * 1024
    }
}
