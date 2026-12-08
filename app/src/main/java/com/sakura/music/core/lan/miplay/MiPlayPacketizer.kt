package com.sakura.music.core.lan.miplay

/**
 * 小米妙播音频打包管线：
 *
 * ```
 * AAC-LC AU（裸字节，不带 ADTS 头，1024 samples @ 48kHz stereo ≈ 21.33ms）
 *   → prepend ADTS（7 字节，profile=LC, sf=48k, ch=2）
 *   → PES 封装（PTS 90kHz）
 *   → MPEG-TS 分片（188 字节包，带 CRC32_MPEG）
 *   → RTP 头（PT=33 MP2T, SSRC=0xDEADBEEF）
 *   → TCP `$` + 24bit length interleaved
 * ```
 *
 * 协议字段值全部硬编码，与参考实现逐字节对齐。
 */
object MiPlayPacketizer {

    /** 一个 AU 的墙钟时长（微秒）：1024 samples @ 48kHz。 */
    const val AU_US: Double = 1_000_000.0 * 1024 / 48_000

    private const val PID_PAT = 0x0000
    private const val PID_PMT = 0x0100
    private const val PID_PCR = 0x1000
    private const val PID_AUDIO = 0x1100
    private const val STREAM_TYPE_AAC_ADTS = 0x0f

    /** 每个 RTP 包承载的 TS 包数（参考实现固定 7 个）。 */
    const val TS_PER_RTP = 7
    private const val RTP_PAYLOAD_MAX = TS_PER_RTP * 188

    private const val PT_MP2T = 33
    private const val SSRC = 0xdeadbeef.toInt()

    /** PCR 模数 = 2^33 * 300。必须用 Double/Long，`1 shl 33` 在 Kotlin 里是 2。 */
    private const val PCR_MOD = 8589934592.0 * 300

    /** PTS 是 33 位。 */
    private const val PTS_MOD = 8589934592L

    /* ============================================================
     * ADTS
     * ============================================================ */

    /**
     * ADTS 7 字节头。AAC-LC、无 CRC。
     *
     * `out[1] = 0xF1` 而不是 `0xF9`：`0xF9` 是 MPEG-2 标识，
     * AAC-LC 的接收端按 MPEG-2 解析会得到错误采样率。
     *
     * **采样率索引必须如实写。** 桌面端把这里写死成 48kHz（`out[2] = 0x4c`），
     * 因为它那边 WebCodecs 的输出被强制配置成 48kHz。安卓的编码器不重采样，
     * 源文件是 44.1kHz 时喂进去就是 44.1kHz 的 AU——头里仍写 48kHz 的话，
     * 设备会按 48kHz 播放 44.1kHz 的采样，整首歌变调（快 8.8%）。
     */
    fun prependAdts(raw: ByteArray, sampleRateIndex: Int, channelConfig: Int): ByteArray {
        val len = raw.size + 7
        require(len <= 0x1fff) { "AAC AU 超过 ADTS 的 13 位长度上限: $len" }
        val out = ByteArray(len)
        out[0] = 0xff.toByte()
        out[1] = 0xf1.toByte()
        // profile=1(LC) + sf_idx(4bit) + private=0 + ch_cfg 高位
        out[2] = (((1 shl 6) or ((sampleRateIndex and 0x0f) shl 2) or ((channelConfig shr 2) and 1))).toByte()
        // ch_cfg 低 2 位 + 长度高 2 位
        out[3] = ((((channelConfig and 0x03) shl 6) or ((len shr 11) and 0x03))).toByte()
        out[4] = ((len shr 3) and 0xff).toByte()
        out[5] = (((len and 0x07) shl 5) or 0x1f).toByte()
        // protection_absent=1 + adts_frame()=11111
        out[6] = 0xfc.toByte()
        raw.copyInto(out, 7)
        return out
    }

    /**
     * 采样率 → ADTS 的 4 位索引。
     *
     * 表是 MPEG-4 规范固定的，只有这 13 个值。其它采样率没有索引可用，
     * 只能拒绝——写个近似的索引会让设备按错误速率解码，比不投送更糟。
     */
    fun sampleRateIndex(sampleRate: Int): Int = when (sampleRate) {
        96000 -> 0
        88200 -> 1
        64000 -> 2
        48000 -> 3
        44100 -> 4
        32000 -> 5
        24000 -> 6
        22050 -> 7
        16000 -> 8
        12000 -> 9
        11025 -> 10
        8000 -> 11
        7350 -> 12
        else -> throw MiPlayException("不支持的采样率 $sampleRate（ADTS 无对应索引）")
    }

    /* ============================================================
     * CRC32 (MPEG)
     * ============================================================ */

    /** 多项式 `0x04C11DB7`，初值 `0xFFFFFFFF`，按位处理 MSB first。 */
    private fun crc32Mpeg(data: ByteArray): Int {
        var crc = 0xffffffff.toInt()
        for (b in data) {
            crc = crc xor ((b.toInt() and 0xff) shl 24)
            for (j in 0 until 8) {
                crc = if (crc and 0x80000000.toInt() != 0) {
                    (crc shl 1) xor 0x04c11db7
                } else {
                    crc shl 1
                }
            }
        }
        return crc
    }

    /* ============================================================
     * MPEG-TS
     * ============================================================ */

    /** TS 包头：`sync=0x47, PID(13), pusi, afc(4bit), cc(4bit)`。 */
    private fun tsHeader(pkt: ByteArray, pid: Int, pusi: Boolean, afc: Int, cc: Int) {
        pkt[0] = 0x47
        pkt[1] = (((if (pusi) 0x40 else 0) or ((pid shr 8) and 0x1f)) and 0xff).toByte()
        pkt[2] = (pid and 0xff).toByte()
        pkt[3] = (((afc and 0x0f) shl 4) or (cc and 0x0f)).toByte()
    }

    /** 构造一个带 CRC 的 PSI section（PAT / PMT 用）。 */
    private fun psiPacket(pid: Int, sectionWithoutCrc: ByteArray, cc: Cc): ByteArray {
        val pkt = ByteArray(188) { 0xff.toByte() }
        tsHeader(pkt, pid, true, 1, cc.v)
        cc.v = (cc.v + 1) and 0x0f
        pkt[4] = 0 // pointer_field
        sectionWithoutCrc.copyInto(pkt, 5)
        writeU32(pkt, 5 + sectionWithoutCrc.size, crc32Mpeg(sectionWithoutCrc))
        return pkt
    }

    /** PAT（固定内容：一个 program → PMT PID）。 */
    private fun pat(cc: Cc): ByteArray {
        val section = byteArrayOf(
            0x00, // table_id
            0xb0.toByte(), 0x0d, // section_length = 13
            0x00, 0x00, // transport_stream_id
            0xc3.toByte(), // version(1) + current(1)
            0x00, 0x00, // section_number + last_section_number
            0x00, 0x01, // program_number
            (0xe0 or ((PID_PMT shr 8) and 0x1f)).toByte(), (PID_PMT and 0xff).toByte(),
        )
        return psiPacket(PID_PAT, section, cc)
    }

    /** PMT（固定内容：PID PCR + PID_AUDIO, stream_type=0x0f AAC-ADTS）。 */
    private fun pmt(cc: Cc): ByteArray {
        val section = byteArrayOf(
            0x02, // table_id
            0xb0.toByte(), 0x12, // section_length = 18
            0x00, 0x01, // program_number
            0xc3.toByte(), // version + current
            0x00, 0x00, // section + last_section
            (0xe0 or ((PID_PCR shr 8) and 0x1f)).toByte(), (PID_PCR and 0xff).toByte(),
            0xf0.toByte(), 0x00, // program_info_length = 0
            STREAM_TYPE_AAC_ADTS.toByte(),
            (0xe0 or ((PID_AUDIO shr 8) and 0x1f)).toByte(), (PID_AUDIO and 0xff).toByte(),
            0xf0.toByte(), 0x00, // stream_info_length = 0
        )
        return psiPacket(PID_PMT, section, cc)
    }

    /**
     * 独立 PCR 包。`pcr27Mhz` 是 27MHz 时钟值。
     *
     * **PCR 模数必须用 `2^33 * 300`，不能用位运算。**
     * Kotlin 的 `1 shl 33` 会被截断成 `1 shl 1`，等于 2，于是模数变成 600，
     * 任何 PCR 值取模后都接近 0。电视收到的 PCR 恒为 0，时钟参考失效，
     * 无法排程播放。
     */
    private fun pcrPacket(pcr27Mhz: Double): ByteArray {
        val pkt = ByteArray(188) { 0xff.toByte() }
        // cc 固定 0（独立 PCR 不参与 continuity）
        tsHeader(pkt, PID_PCR, true, 2, 0)
        pkt[4] = 183.toByte() // adaptation_field_length
        pkt[5] = 0x10.toByte() // flags: PCR only
        val pcr = pcr27Mhz % PCR_MOD
        val base = (pcr / 300).toLong()
        val ext = (pcr % 300).toLong()
        pkt[6] = ((base shr 25) and 0xff).toByte()
        pkt[7] = ((base shr 17) and 0xff).toByte()
        pkt[8] = ((base shr 9) and 0xff).toByte()
        pkt[9] = ((base shr 1) and 0xff).toByte()
        pkt[10] = ((((base and 1) shl 7) or 0x7e or ((ext shr 8) and 1))).toByte()
        pkt[11] = (ext and 0xff).toByte()
        return pkt
    }

    /**
     * PES 封装：ADTS + PTS（90kHz）。
     *
     * 布局（与参考实现逐字节一致）：
     * `00 00 01 c0 | len16 | 84 80 07 | PTS(5B) | ff ff | ADTS`
     *
     * `PES_packet_length` = start code 之后的字节数，即
     * `flags(1) + header_len(1) + PTS(5) + 填充(2) + 载荷`。
     */
    private fun pesFromAdts(adts: ByteArray, pts90k: Long): ByteArray {
        val pts = ((pts90k % PTS_MOD) + PTS_MOD) % PTS_MOD
        val headerDataLen = 7 // PTS(5) + ff ff
        // PES_packet_length 从 stream_id 起算，不含 3 字节 start code
        val pesLen = 3 + headerDataLen + adts.size
        val v = ByteArray(6 + pesLen)

        v[0] = 0x00; v[1] = 0x00; v[2] = 0x01; v[3] = 0xc0.toByte() // start code + stream_id
        v[4] = ((pesLen shr 8) and 0xff).toByte()
        v[5] = (pesLen and 0xff).toByte()
        v[6] = 0x84.toByte() // data_alignment_indicator
        v[7] = 0x80.toByte()
        v[8] = headerDataLen.toByte()
        // PTS 5 字节
        // PTS 是 33 位 Long，位运算全部在 Long 域做完再截断成字节
        v[9] = (0x21L or ((pts shr 29) and 0x0eL)).toByte()
        v[10] = ((pts shr 22) and 0xffL).toByte()
        v[11] = (((pts shr 14) and 0xfeL) or 1L).toByte()
        v[12] = ((pts shr 7) and 0xffL).toByte()
        v[13] = (((pts shl 1) and 0xfeL) or 1L).toByte()
        v[14] = 0xff.toByte(); v[15] = 0xff.toByte() // stuffing
        adts.copyInto(v, 16)
        return v
    }

    /** 把一个 PES 切成若干个 188 字节 TS 包（PID_AUDIO）。 */
    private fun packetizePes(pes: ByteArray, cc: Cc): List<ByteArray> {
        val out = ArrayList<ByteArray>(pes.size / 184 + 2)
        var off = 0
        var first = true
        while (off < pes.size) {
            val chunkSize = minOf(pes.size - off, 184)
            val pkt = ByteArray(188) { 0xff.toByte() }
            if (chunkSize == 184) {
                tsHeader(pkt, PID_AUDIO, first, 1, cc.v)
                pes.copyInto(pkt, 4, off, off + 184)
            } else {
                tsHeader(pkt, PID_AUDIO, first, 3, cc.v)
                val af = 183 - chunkSize
                pkt[4] = af.toByte()
                if (af > 0) pkt[5] = 0
                pes.copyInto(pkt, 5 + af, off, off + chunkSize)
            }
            cc.v = (cc.v + 1) and 0x0f
            out.add(pkt)
            off += chunkSize
            first = false
        }
        return out
    }

    /* ============================================================
     * RTP
     * ============================================================ */

    /**
     * RTP v2, PT=33(MP2T), SSRC=0xDEADBEEF。
     *
     * marker 位在一串 TS 包最后一个 RTP 设 1，表示 AU 边界。
     */
    private fun rtpPacket(seq: Int, ts90k: Long, payload: ByteArray, marker: Boolean): ByteArray {
        val out = ByteArray(12 + payload.size)
        out[0] = 0x80.toByte() // V=2 P=0 X=0 CC=0
        out[1] = ((if (marker) 0x80 else 0) or PT_MP2T).toByte()
        out[2] = ((seq shr 8) and 0xff).toByte()
        out[3] = (seq and 0xff).toByte()
        writeU32(out, 4, ts90k.toInt())
        writeU32(out, 8, SSRC)
        payload.copyInto(out, 12)
        return out
    }

    /**
     * TCP interleaved 封装：`$` + 24bit 长度 + RTP 包。
     *
     * 长度上限 0xFFFF：更长的长度字段是 RTSP 控制消息，不是 RTP interleaved。
     */
    private fun dollar24(rtp: ByteArray): ByteArray {
        require(rtp.size <= 0xffff) { "RTP 包超过 interleaved 的 24 位长度上限: ${rtp.size}" }
        val out = ByteArray(4 + rtp.size)
        out[0] = 0x24
        out[1] = ((rtp.size shr 16) and 0xff).toByte()
        out[2] = ((rtp.size shr 8) and 0xff).toByte()
        out[3] = (rtp.size and 0xff).toByte()
        rtp.copyInto(out, 4)
        return out
    }

    /* ============================================================
     * 打包状态
     * ============================================================ */

    /** continuity counter（4 bit，0..15 循环）。用可变包装类，因为要跨调用持续递增。 */
    class Cc(var v: Int = 0)

    class State(
        /** 源采样率，决定 ADTS 头的采样率索引。 */
        val sampleRate: Int = 48_000,
        /** 声道数，决定 ADTS 头的 channel_config。 */
        val channelCount: Int = 2,
    ) {
        val audioCc = Cc(0)
        val patCc = Cc(0)
        val pmtCc = Cc(0)

        /** 采样率索引，构造时算一次（非法采样率会在这里就抛出，而不是每帧都抛）。 */
        val sampleRateIndex: Int = sampleRateIndex(sampleRate)

        /** RTP seq（每发一个 RTP 包 +1，16 位回绕）。 */
        var rtpSeq: Int = 0

        /** 已打包的 AU 数，决定 PSI 何时重发。 */
        var auIndex: Int = 0
    }

    /**
     * PSI 重发节奏（参考实现）：第 0 个 AU 发一次，之后从第 13 个起每 5 个发一次。
     *
     * 不是每个 AU 都发——每帧都塞 PAT/PMT 会白占带宽，电视也会当成重复包。
     */
    fun tablesDue(auIndex: Int): Boolean =
        auIndex == 0 || (auIndex >= 13 && (auIndex - 13) % 5 == 0)

    /**
     * 把一个 AU 打成若干 TCP interleaved 帧。
     *
     * 每个 RTP 包最多 7 个 TS 包，最后一个 RTP 置 marker 位。
     *
     * @param ptsUs 这一帧的媒体时间戳（微秒），从 0 起算，每 AU 加 [AU_US]。
     * @param nowUs 墙钟时刻（微秒）。**PCR 用这个值**——PCR 是接收端的参考时钟，
     *   跟真实时间走，不能跟 PTS 走。用 PTS 算会让 PCR 失去时钟参考的作用。
     */
    fun packetizeAu(au: ByteArray, ptsUs: Double, state: State, nowUs: Long): List<ByteArray> {
        /*
         * PTS 换算：µs → 90kHz。
         *
         *   90kHz = ptsUs * 90 / 1000     （不是 /1_000_000！）
         *
         * 90kHz 表示每秒 90000 个 tick，所以 1µs = 0.09 tick。
         * 写成 `ptsUs * 90 / 1_000_000` 等于又除了 1000，AU 1 算出 PTS=2
         * 而不是 1919 —— 整条流的 PTS 几乎全是 0，电视完全无法排程，
         * 这是「投送成功但没声音」的根因。
         */
        val pts90k = (ptsUs * 90 / 1000).toLong()

        // PCR 用墙钟，不是媒体时间
        val pcr27mhz = (nowUs.toDouble() * 27) % PCR_MOD

        val tsChunks = ArrayList<ByteArray>(12)
        /*
         * PCR 只在发表的时候一起发。
         *
         * 参考实现的 `packetize` 里 PCR 和 PAT/PMT 是同一个 if 分支，
         * 没有 else。给非表 AU 也塞 PCR 包会让每个 AU 多 188 字节，
         * TS 包数和参考实现完全对不上。
         */
        if (tablesDue(state.auIndex)) {
            tsChunks.add(pat(state.patCc))
            tsChunks.add(pmt(state.pmtCc))
            tsChunks.add(pcrPacket(pcr27mhz))
        }

        val adts = prependAdts(au, state.sampleRateIndex, state.channelCount)
        val pes = pesFromAdts(adts, pts90k)
        tsChunks.addAll(packetizePes(pes, state.audioCc))

        val tsBytes = ByteArray(tsChunks.sumOf { it.size })
        var off = 0
        for (chunk in tsChunks) {
            chunk.copyInto(tsBytes, off)
            off += chunk.size
        }

        val out = ArrayList<ByteArray>(2)
        val total = (tsBytes.size + RTP_PAYLOAD_MAX - 1) / RTP_PAYLOAD_MAX
        for (i in 0 until total) {
            val from = i * RTP_PAYLOAD_MAX
            val to = minOf(from + RTP_PAYLOAD_MAX, tsBytes.size)
            val chunk = tsBytes.copyOfRange(from, to)
            val isLast = i == total - 1
            out.add(dollar24(rtpPacket(state.rtpSeq, pts90k, chunk, isLast)))
            state.rtpSeq = (state.rtpSeq + 1) and 0xffff
        }

        state.auIndex += 1
        return out
    }

    private fun writeU32(buf: ByteArray, at: Int, value: Int) {
        buf[at] = ((value ushr 24) and 0xff).toByte()
        buf[at + 1] = ((value ushr 16) and 0xff).toByte()
        buf[at + 2] = ((value ushr 8) and 0xff).toByte()
        buf[at + 3] = (value and 0xff).toByte()
    }
}
