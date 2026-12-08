package com.sakura.music.core.lan.miplay

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 小米妙播的 WFD RTSP 握手消息编解码。
 *
 * 发送端（本机）作为 RTSP **服务端**：音箱/电视收到 8899 的 `OPEN` 后主动连过来。
 *
 * 完整时序（来自参考实现实测）：
 * ```
 *  S→R  OPTIONS * RTSP/1.0 (CSeq=1, Require: org.wfa.wfd1.0, wfd_timer_server_port:<u32 ip>:<udp port>)
 *  R→S  200 OK (CSeq=1)               // 应答
 *  R→S  OPTIONS * RTSP/1.0            // 音箱也发 OPTIONS 探测
 *  S→R  200 OK (CSeq=1)               // 回它的 OPTIONS
 *  S→R  GET_PARAMETER rtsp://localhost/wfd1.0 (CSeq=2)
 *  R→S  200 OK + body                  // 音箱能力；含 "wfd_audio_codecs: AAC 00000001 00"
 *  S→R  SET_PARAMETER (CSeq=3)         // 指定 AAC + TCP interleaved + presentation URL
 *  R→S  200 OK (CSeq=3)
 *  S→R  SET_PARAMETER (CSeq=4)         // wfd_trigger_method: SETUP
 *  R→S  200 OK (CSeq=4)
 *  R→S  SETUP (CSeq=?, Transport: RTP/AVP/TCP;interleaved=0-1)
 *  S→R  200 OK (CSeq=setup seq, Session=xxx)
 *  R→S  PLAY (CSeq=?)
 *  S→R  200 OK + Range: npt=now-
 *  S→R  TIME_OFFSET (CSeq=5, TimeOffset:<us>)
 *  R→S  200 OK (CSeq=5)
 * ```
 *
 * 运行期：音箱周期发 OPTIONS / GET_PARAMETER（保活），回 200 即可；
 * 偶发 VIDEO_LATENCY 请求（无 body），可忽略。
 */
object MiPlayRtsp {

    /** 一条 RTSP 消息。header key 统一小写。 */
    data class Message(
        val startLine: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    ) {
        val isResponse: Boolean get() = startLine.startsWith("RTSP/")
        val method: String get() = startLine.substringBefore(' ')
        val cseq: Int get() = headers["cseq"]?.toIntOrNull() ?: 0

        fun header(name: String): String? = headers[name.lowercase(Locale.US)]

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Message) return false
            return startLine == other.startLine &&
                headers == other.headers &&
                body.contentEquals(other.body)
        }

        override fun hashCode(): Int =
            (startLine.hashCode() * 31 + headers.hashCode()) * 31 + body.contentHashCode()
    }

    /**
     * 从缓冲里解一条 RTSP 消息。
     *
     * 返回 `null` 表示数据还不够（半包），调用方保留缓冲继续等；
     * 抛异常表示数据本身有问题。
     *
     * `Content-Length` 必须尊重：body 里可能含 `\r\n`，不按长度切会把
     * 下一条消息的头当成 body。
     */
    fun parse(buffer: ByteArray, offset: Int = 0): Parsed? {
        val headerEnd = indexOfCrlfCrlf(buffer, offset)
        if (headerEnd < 0) return null

        val headerText = String(buffer, offset, headerEnd - offset, Charsets.US_ASCII)
        val lines = headerText.split("\r\n")
        val startLine = lines.firstOrNull().orEmpty()
        val headers = LinkedHashMap<String, String>(lines.size)
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                    line.substring(colon + 1).trim()
            }
        }
        val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
        val bodyStart = headerEnd + 4
        val total = bodyStart + contentLen
        if (buffer.size < total) return null

        val body = buffer.copyOfRange(bodyStart, total)
        return Parsed(Message(startLine, headers, body), total - offset)
    }

    data class Parsed(val message: Message, val consumed: Int)

    private fun indexOfCrlfCrlf(buf: ByteArray, offset: Int): Int {
        var i = offset
        while (i + 3 < buf.size) {
            if (buf[i] == 13.toByte() && buf[i + 1] == 10.toByte() &&
                buf[i + 2] == 13.toByte() && buf[i + 3] == 10.toByte()
            ) {
                return i
            }
            i++
        }
        return -1
    }

    /* ---------------- 消息构造 ---------------- */

    /**
     * 这两个头**冒号后不加空格**。
     *
     * 不是风格问题：`wfd_timer_server_port` 的解析是按 `:` 直接切数字的，
     * 多一个空格设备就把地址解析失败；`TimeOffset` 同理。
     */
    private val NO_SPACE_HEADERS = setOf("wfd_timer_server_port", "TimeOffset")

    private fun dateString(): String {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT")
        return fmt.format(Date())
    }

    private fun encode(
        startLine: String,
        headers: List<Pair<String, String>>,
        body: ByteArray,
    ): ByteArray {
        val sb = StringBuilder(256)
        sb.append(startLine).append("\r\n")
        for ((k, v) in headers) {
            if (k in NO_SPACE_HEADERS) {
                sb.append(k).append(':').append(v).append("\r\n")
            } else {
                sb.append(k).append(": ").append(v).append("\r\n")
            }
        }
        sb.append("\r\n")
        val header = sb.toString().toByteArray(Charsets.US_ASCII)
        return if (body.isEmpty()) header else header + body
    }

    /* ---------------- 源端（本机）角色 ---------------- */

    /**
     * 源端配置。
     *
     * `timerPort` 是 UDP 时钟服务的真实端口——**必须是真的绑定端口**，
     * 写 0 会让设备按端口 0 做时钟对齐请求，永远打不到我们。
     */
    data class SourceConfig(
        val localIp: String,
        val timerPort: Int,
        val sessionId: String,
    )

    /**
     * `OPTIONS *` —— 源端发出去的第一条，携带 timer_server_port。
     *
     * 载荷是 `<u32 ip>:<udp port>`，IP 按大端整数编码。
     *
     * **不能用有符号运算**：`192.168.50.146` 累加出来在有符号 32 位里是
     * 负数，发出去的头会变成 `wfd_timer_server_port:-1062718830:PORT`，
     * 设备按 u32 解析拿到错误地址，时钟对齐打不到我们。
     */
    fun m1Options(cfg: SourceConfig): ByteArray {
        val ipU32 = cfg.localIp.split('.')
            .mapNotNull { it.toIntOrNull() }
            .fold(0L) { acc, n -> ((acc shl 8) or (n.toLong() and 0xff)) and 0xffffffffL }
        return encode(
            "OPTIONS * RTSP/1.0",
            listOf(
                "Date" to dateString(),
                "Server" to "",
                "CSeq" to "1",
                "Require" to "org.wfa.wfd1.0",
                "wfd_timer_server_port" to "$ipU32:${cfg.timerPort}",
            ),
            ByteArray(0),
        )
    }

    /** 音箱 OPTIONS 的应答。 */
    fun optionsResponse(cfg: SourceConfig, cseq: Int, withSession: Boolean = false): ByteArray {
        val headers = mutableListOf(
            "Date" to dateString(),
            "Server" to "",
            "CSeq" to cseq.toString(),
        )
        if (withSession) headers.add("Session" to "${cfg.sessionId};timeout=60")
        headers.add(
            "Public" to
                "org.wfa.wfd1.0, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER, SET_PARAMETER"
        )
        return encode("RTSP/1.0 200 OK", headers, ByteArray(0))
    }

    /**
     * `GET_PARAMETER` —— 要求对端报告音频编码能力。
     *
     * 查询体必须**同时**包含 v1 和 v2 两个字段。
     *
     * 这是设备兼容的关键：音箱/电视走 `wfd_audio_codecs`（v1），
     * 手机/平板（audio-display 类）只认 `wfd_audio_codecs_v2`，
     * 应答里只有 `wfd_audio_codecs_v2: 15 3 3`，没有 v1 那一行。
     *
     * 只查 v1 的话平板只回 v2 的能力体，我们却按 v1 匹配，
     * 于是判定「没声明 AAC」直接失败。
     */
    fun m3GetCapabilities(): ByteArray {
        val bodyText = listOf(
            "wfd_content_SP_protection",
            "wfd_video_formats",
            "wfd_audio_codecs",
            "wfd_audio_codecs_v2",
            "wfd_client_rtp_ports",
            "wfd_tcp_enable",
            "wfd_tcp_multi_session_enable",
            "wfd_image_enable",
            "wfd_image_enable_v2",
            "wfd_dynamic_video_enable",
            "wfd_standby_resume_capability",
            "wfd_video_bitrate",
            "wfd_current_video_info",
            "wfd_support_secure_win",
            "wfd_mirror_control_enable",
        ).joinToString("\r\n", postfix = "\r\n")
        val body = bodyText.toByteArray(Charsets.US_ASCII)
        return encode(
            "GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0",
            listOf(
                "Date" to dateString(),
                "Server" to "",
                "CSeq" to "2",
                "Content-Type" to "text/parameters",
                "Content-Length" to body.size.toString(),
            ),
            body,
        )
    }

    /**
     * `SET_PARAMETER` —— 告诉对端用 AAC + TCP interleaved。
     *
     * 按对端在 M3 里声明的能力选 body：
     * - 只声明 v1（音箱/电视）→ 只发 `wfd_audio_codecs`；
     * - 声明了 v2（手机/平板）→ 额外发 `wfd_type_encryp` + `wfd_audio_codecs_v2`；
     * - 一条都没声明 → 按 v2 兜底。
     *
     * `wfd_type_encryp: 0 1 1 0 0` 首字段 `0` = 音频明文，
     * 和我们实际推流方式一致（媒体不加密）。
     */
    fun m4SetParams(cfg: SourceConfig, hasV1: Boolean, hasV2: Boolean): ByteArray {
        val useV2 = hasV2 || !hasV1
        val sb = StringBuilder(256)
        if (useV2) {
            sb.append("wfd_type_encryp: 0 1 1 0 0\r\n")
            sb.append("wfd_audio_codecs_v2: 1 1\r\n")
        }
        if (hasV1) {
            sb.append("wfd_audio_codecs: AAC 00000001 00\r\n")
        }
        sb.append("wfd_client_rtp_ports: RTP/AVP/TCP;interleaved mode=play\r\n")
        sb.append("wfd_presentation_URL: rtsp://${cfg.localIp}/wfd1.0/streamid=0 none\r\n")
        val body = sb.toString().toByteArray(Charsets.US_ASCII)
        return encode(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0",
            listOf(
                "Date" to dateString(),
                "Server" to "",
                "CSeq" to "3",
                "Content-Type" to "text/parameters",
                "Content-Length" to body.size.toString(),
            ),
            body,
        )
    }

    /** `SET_PARAMETER wfd_trigger_method=SETUP` —— 触发音箱发 SETUP。 */
    fun m5TriggerSetup(): ByteArray {
        val body = "wfd_trigger_method: SETUP\r\n".toByteArray(Charsets.US_ASCII)
        return encode(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0",
            listOf(
                "Date" to dateString(),
                "Server" to "",
                "CSeq" to "4",
                "Content-Type" to "text/parameters",
                "Content-Length" to body.size.toString(),
            ),
            body,
        )
    }

    /**
     * 对音箱 SETUP 的 200 OK。
     *
     * `CSeq` 必须回显对方 SETUP 的 CSeq——**不能写死**。写死的话设备会
     * 认为 SETUP 没被应答，重发直到超时。
     */
    fun setupResponse(cfg: SourceConfig, cseq: Int, transport: String): ByteArray {
        val t = if (transport.endsWith(";")) transport else "$transport;"
        return encode(
            "RTSP/1.0 200 OK",
            listOf(
                "Date" to dateString(),
                "Server" to "",
                "CSeq" to cseq.toString(),
                "Session" to "${cfg.sessionId};timeout=60",
                "Transport" to t,
            ),
            ByteArray(0),
        )
    }

    /** PLAY 应答 + `Range: npt=now-`。CSeq 同样必须回显。 */
    fun playResponse(cfg: SourceConfig, cseq: Int): ByteArray = encode(
        "RTSP/1.0 200 OK",
        listOf(
            "Date" to dateString(),
            "Server" to "",
            "CSeq" to cseq.toString(),
            "Session" to "${cfg.sessionId};timeout=60",
            "Range" to "npt=now-",
        ),
        ByteArray(0),
    )

    /**
     * `TIME_OFFSET` —— 起播/运行期同步基准。
     *
     * 值是发送端时钟上「媒体 PTS=0 的播放时刻」，单位微秒。
     * 设备据此算当前该播到哪、以及延迟是否为正。只算不发，电视会把 latency
     * 钳到 0，渲染器不启动——进度条走但没声音。
     */
    fun timeOffset(cseq: Int, offsetUs: Long): ByteArray = encode(
        "TIME_OFFSET rtsp://localhost/wfd1.0 RTSP/1.0",
        listOf(
            "Date" to dateString(),
            "Server" to "",
            "CSeq" to cseq.toString(),
            "Content-Type" to "text/parameters",
            "TimeOffset" to offsetUs.toString(),
            "Content-Length" to "0",
        ),
        ByteArray(0),
    )

    /** 通用 200 OK（CSeq 匹配即可）。 */
    fun genericOk(cfg: SourceConfig, cseq: Int): ByteArray = encode(
        "RTSP/1.0 200 OK",
        listOf(
            "Date" to dateString(),
            "Server" to "",
            "CSeq" to cseq.toString(),
            "Session" to "${cfg.sessionId};timeout=60",
            "Content-Length" to "0",
        ),
        ByteArray(0),
    )
}
