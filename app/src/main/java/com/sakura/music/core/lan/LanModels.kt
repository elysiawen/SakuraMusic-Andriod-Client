package com.sakura.music.core.lan

/**
 * 局域网投放的公共模型。
 *
 * 与「同账号设备」那条 SSE 通道（`data/connect`）是两套东西，故意分开：
 * 那边的设备是**跑着 Sakura 的客户端**，能跟随、能转移队列、能一起听；
 * 这里的设备是**局域网里的哑渲染器**（电视、音箱、妙播设备），网关根本不知道
 * 它们存在，投过去之后只有「放 / 停 / 进度 / 音量」，没有队列。
 *
 * 协议差异（DLNA / 小米妙播）全部收在各自的 Target 实现里，上层只认
 * [LanTarget]——和桌面端 `RemoteOutput` 的位置一样。
 */

/** 支持的局域网协议。 */
enum class LanProtocol(val id: String, val label: String) {
    DLNA("dlna", "DLNA"),

    /**
     * 小米妙播。
     *
     * 和 DLNA 有本质区别：DLNA 是「设备自己去 CDN 拉流」，妙播是 WFD 镜像
     * 通道——**手机把音频编码成 AAC 推给设备**，上行带宽和编码 CPU 都在手机上。
     * 所以它在设置里是独立开关，界面上也要说清楚这一点。
     */
    MIPLAY("miplay", "小米妙播"),
}

/** 音频实际从哪来：平台 CDN 直连，还是经网关转发。 */
enum class LanRoute { Direct, Proxy }

/** 局域网里发现到的一台可投放设备。 */
data class LanDevice(
    /** 稳定身份：DLNA 用 UDN/USN，Cast 用 mDNS TXT 里的 id。 */
    val id: String,
    val name: String,
    val model: String,
    val manufacturer: String,
    /** 当前 IP（DHCP 续租会变，所以不拿它当身份）。 */
    val address: String,
    val protocol: LanProtocol,
    /** DLNA 的设备描述地址；Cast 是 `host:port`。手填接入时也要它。 */
    val location: String,
)

/** 交给设备的曲目信息。地址由 [LanPlayable] 现解析，这里只带坐标与展示元数据。 */
data class LanTrackInput(
    val key: String,
    val title: String,
    /** 已拼好的歌手串（多歌手用 ` / ` 连接）。 */
    val artist: String,
    val album: String,
    val cover: String?,
    val durationMs: Long,
    val platform: String,
    val id: String,
    /** 会员专享；null = 不知道，`play/resolve` 不带这个字段。 */
    val vip: Boolean? = null,
    /**
     * 已解析好的歌词行（供妙播推 `mLrc`）。
     *
     * 只有妙播用得到：DLNA/Cast 是「设备自己去 CDN 取流」，歌词走不了协议
     * （DLNA 的 `CurrentTrackMetadata` 没有歌词字段，Cast 的 `metadata`
     * 也没有），所以这两个协议忽略它。
     *
     * 传 `List<LyricLine>` 而不是现成的 LRC 文本，是因为播放器那边已经解析过
     * 一遍了（逐字歌词、翻译都合并在里面），再存一份原始字符串等于维护两份
     * 真相；推给设备时由 [MiPlayControl] 序列化回 LRC。
     */
    val lyric: List<com.sakura.music.core.player.LyricLine> = emptyList(),
)

/** 解析出来的可播放地址。 */
data class LanResolved(
    val url: String,
    val route: LanRoute,
    val mime: String,
    /** 直连时上游要求的请求头（少数 CDN 需要）。 */
    val headers: Map<String, String> = emptyMap(),
)

/** 一次投送的结果。 */
data class LanCastResult(
    val ok: Boolean,
    val route: LanRoute = LanRoute.Direct,
    val mime: String = "",
    /** 设备是否声明支持这个 MIME。false 时界面要提示，否则用户只会听到静音。 */
    val mimeSupported: Boolean = true,
    val error: String? = null,
)

/**
 * 设备上报的播放状态。
 *
 * `state` 用的是 DLNA 的词汇表，Cast 的 `playerState` 会被映射过来——界面因此
 * 只需要一套渲染逻辑，播完判定（`LanEvidenceBook`）也只写一份。
 */
data class LanPlayback(
    /** `PLAYING` / `PAUSED_PLAYBACK` / `STOPPED` / `TRANSITIONING` / `NO_MEDIA_PRESENT`。 */
    val state: String,
    /** `CurrentTransportStatus`；`ERROR_OCCURRED` 表示解码或取流失败。 */
    val transportStatus: String = "",
    val hasMedia: Boolean = false,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val positionSeconds: Double = 0.0,
    val durationSeconds: Double = 0.0,
) {
    val playing: Boolean get() = state == "PLAYING"
    val errored: Boolean get() = transportStatus == "ERROR_OCCURRED"
}

/**
 * 音量。
 *
 * `null` 表示**没读到**，与 `0`（真的静音）必须分开：写成 `volume ?: 0` 会把
 * 「设备暂时不答」当成「音量为 0」，界面上的滑杆会自己跳到最左。
 */
data class LanVolume(val volume: Int?, val mute: Boolean?) {
    companion object {
        val Unknown = LanVolume(null, null)
    }
}

/**
 * 一台可控制的局域网设备。
 *
 * 两个协议都实现它，`LanCasting` 只对着这个接口写——加第三个协议（AirPlay）时
 * 上层的投送、轮询、多设备并发、播完判定都不用改。
 */
interface LanTarget {
    val device: LanDevice

    /**
     * 把地址交给设备并起播。
     *
     * `startSeconds` 大于 1 时表示要从中途开始：由实现方在设备起播后
     * 带确认地反复 seek（见 [ResumeAt]），不能只发一次。
     */
    suspend fun load(input: LanTrackInput, source: LanResolved, startSeconds: Double): LanCastResult

    suspend fun play()
    suspend fun pause()
    suspend fun stop()
    suspend fun seek(seconds: Double)

    /** 读一次当前状态；设备不可达时抛异常，由调用方计数。 */
    suspend fun status(): LanPlayback?

    suspend fun readVolume(): LanVolume

    /** 0–100。 */
    suspend fun setVolume(percent: Int)
    suspend fun setMuted(mute: Boolean)

    /** 退出投放：停掉设备并释放连接。 */
    suspend fun release()
}

/** 秒数转 DLNA 的 `H:MM:SS`。续播定位与 seek 必须拼出同一种格式。 */
fun formatHms(seconds: Double): String {
    val target = maxOf(0L, seconds.toLong())
    val h = target / 3600
    val m = (target % 3600) / 60
    val s = target % 60
    return "$h:${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')}"
}

/** `H:MM:SS` / `H:MM:SS.mmm` 转秒。解析不了返回 0。 */
fun hmsToSeconds(value: String): Double {
    val match = HMS.matchEntire(value.trim()) ?: return 0.0
    val (h, m, s) = match.destructured
    return h.toDouble() * 3600 + m.toDouble() * 60 + s.toDouble()
}

private val HMS = Regex("^(\\d+):(\\d{2}):(\\d{2})(?:\\.\\d+)?$")
