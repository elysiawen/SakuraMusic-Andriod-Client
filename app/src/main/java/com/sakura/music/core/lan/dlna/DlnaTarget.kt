package com.sakura.music.core.lan.dlna

import com.sakura.music.core.lan.Didl
import com.sakura.music.core.lan.LanCastResult
import com.sakura.music.core.lan.LanDevice
import com.sakura.music.core.lan.LanMime
import com.sakura.music.core.lan.LanPlayback
import com.sakura.music.core.lan.LanProtocol
import com.sakura.music.core.lan.LanResolved
import com.sakura.music.core.lan.LanTarget
import com.sakura.music.core.lan.LanTrackInput
import com.sakura.music.core.lan.LanVolume
import com.sakura.music.core.lan.ResumeAt
import com.sakura.music.core.lan.UpnpException
import com.sakura.music.core.lan.UpnpSoap
import com.sakura.music.core.lan.UpnpXml
import com.sakura.music.core.lan.formatHms
import com.sakura.music.core.lan.hmsToSeconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * 一台 DLNA 渲染器（电视、音箱、Soundbar……）。
 *
 * 发现只给出 `LOCATION`（设备描述文档地址），真正的控制入口要从那份 XML 里挖：
 * 每个 `<service>` 带自己的 `serviceType` 与 `controlURL`，而 `controlURL` 是**相对路径**，
 * 必须相对 description 的 URL 解析——设备之间有的写 `/ctrl`，有的写 `./ctrl`，有的写全路径。
 *
 * 所有方法都是**幂等可重试**的只读 / 控制调用，不维护本地状态——真实状态永远问设备，
 * 因为用户可能用遥控器、电视自己的界面、或别的 App 改掉它。
 */
class DlnaTarget(
    initial: LanDevice,
    /** 拉设备描述与 SOAP 共用的 client（不带会话 Cookie）。 */
    private val client: OkHttpClient = defaultClient(),
    private val soap: UpnpSoap = UpnpSoap(client),
) : LanTarget {

    companion object {
        const val AVT = "urn:schemas-upnp-org:service:AVTransport:1"
        const val RCS = "urn:schemas-upnp-org:service:RenderingControl:1"
        const val CM = "urn:schemas-upnp-org:service:ConnectionManager:1"

        private const val DESCRIPTION_TIMEOUT_MS = 6_000L

        /**
         * 描述缓存的有效期。
         *
         * 对齐桌面端 `manager.ts` 的 `DESCRIPTION_TTL_MS`（10 分钟）。
         *
         * 描述（`description.xml`）本身很少变，每次控制都重拉是浪费；但设备重启后
         * `controlURL` 可能换端口，缓存**必须能过期**，否则会一直打到旧地址上。
         */
        private const val DESCRIPTION_TTL_MS = 10 * 60 * 1000L

    /**
     * 描述失效后多久内不再重复失效（[withRetry] 的节流窗）。
     *
     * 见 [withRetry] 里的注释：`status()` 一轮会调三次 `withRetry`，
     * 设备掉线时三次都会走到重取路径。3 秒够覆盖一轮（每次 SOAP 超时 2 秒），
     * 又远小于描述 TTL，不会挡住设备恢复后的正常重取。
     */
    private const val INVALIDATE_THROTTLE_MS = 3_000L

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    /**
     * 对外描述。拉过描述之后会被补成「真名 + 型号 + UDN」——发现阶段只有 IP，
     * 界面上显示「192.168.50.218」用户根本认不出是哪台电视。
     */
    override var device: LanDevice = initial
        private set

    /** 服务类型 → 绝对 controlURL。 */
    private var controlUrls: Map<String, String> = emptyMap()
    private var udn: String = ""
    private var friendlyName: String = ""
    private var modelName: String = ""
    private var manufacturer: String = ""
    private var sinkProtocols: List<String>? = null

    /** 描述是否已经拉过。 */
    private var described = false

    /**
     * 描述是什么时候拉的。
     *
     * 对齐桌面端 `manager.ts` 的 `DESCRIPTION_TTL_MS`：描述很少变，但**必须能失效**。
     * 设备重启后 `controlURL` 可能换端口（实测那台电视是 49152，换了端口就全错了），
     * 此时旧地址会一直 500/连接被拒，而 `described` 一旦为真就再也不重拉。
     */
    private var describedAt = 0L

    /** 拉过描述没有（上层用它决定要不要在列表里刷新名字）。 */
    val isDescribed: Boolean get() = described

    /**
     * 描述缓存是否还新鲜。
     *
     * 过期之后 [describe] 会重新拉一次。见 [DESCRIPTION_TTL_MS]。
     */
    private val descriptionFresh: Boolean
        get() = described && System.currentTimeMillis() - describedAt < DESCRIPTION_TTL_MS

    /**
     * 最近一次因网络失败而失效描述的时间。
     *
     * 用来节流 [withRetry] 里的重取：设备掉线时 `status()` 的三次调用会
     * 各触发一次重取，每次超时 6 秒，而轮询每 2 秒一轮——不节流的话请求
     * 会堆积。见 [INVALIDATE_THROTTLE_MS]。
     */
    @Volatile
    private var lastInvalidatedAt = 0L

    /**
     * 让描述缓存失效，下次调用会重新拉。
     *
     * 对齐桌面端 `RendererManager.invalidate`。
     */
    fun invalidate() {
        described = false
        describedAt = 0L
        // 协议列表也跟着失效：设备换了端口后能力表可能一起变。
        sinkProtocols = null
    }

    /**
     * 拉一次设备描述并解析服务表。失败抛 [UpnpException]。
     *
     * 拉成功之后 `device` 会被就地补全（名字 / 型号 / UDN），界面上那一行随之更新。
     */
    suspend fun describe() {
        if (descriptionFresh) return
        val request = Request.Builder().url(device.location).build()
        val scoped = client.newBuilder()
            .callTimeout(DESCRIPTION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()

        val xml = withContext(Dispatchers.IO) {
            try {
                scoped.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw UpnpException("设备描述返回 HTTP ${response.code}", status = response.code)
                    }
                    response.body?.string().orEmpty()
                }
            } catch (error: UpnpException) {
                throw error
            } catch (error: Exception) {
                throw UpnpException("拉设备描述失败：${error.message ?: error.javaClass.simpleName}")
            }
        }

        val urls = mutableMapOf<String, String>()
        val wanted = setOf(AVT, RCS, CM)
        for (block in UpnpXml.pickTagAll(xml, "service")) {
            val type = UpnpXml.pickTagTrimmed(block, "serviceType") ?: continue
            if (type !in wanted) continue
            val control = UpnpXml.pickTagTrimmed(block, "controlURL") ?: continue
            urls[type] = resolveUrl(device.location, control)
        }
        // 有 AVTransport 才算播放目标：只有 rootdevice 的路由器 / NAS 会在这里被挡掉。
        if (!urls.containsKey(AVT)) {
            throw UpnpException("该设备没有 AVTransport 服务，不能作为播放目标")
        }

        udn = UpnpXml.pickTagTrimmed(xml, "UDN").orEmpty()
        friendlyName = UpnpXml.pickTagTrimmed(xml, "friendlyName").orEmpty()
        modelName = UpnpXml.pickTagTrimmed(xml, "modelName").orEmpty()
        manufacturer = UpnpXml.pickTagTrimmed(xml, "manufacturer").orEmpty()
        controlUrls = urls
        described = true
        describedAt = System.currentTimeMillis()

        device = device.copy(
            // 对外 id 用 UDN（不带 `::urn:...` 后缀，更干净），SSDP 的 USN 仍作为别名。
            id = udn.ifEmpty { device.id },
            name = friendlyName.ifEmpty { modelName.ifEmpty { device.address } },
            model = modelName,
            manufacturer = manufacturer,
        )
    }

    private suspend fun ensureDescribed() {
        if (!described) describe()
    }

    private fun controlUrl(service: String): String =
        controlUrls[service] ?: throw UpnpException("设备缺少服务 $service")

    /**
     * 把相对 controlURL 解析成绝对地址。
     *
     * `URI.resolve` 已经处理了 `/abs`、`./rel`、`../up` 三种形态，不需要手写拼接逻辑。
     */
    private fun resolveUrl(base: String, relative: String): String = runCatching {
        java.net.URI(base).resolve(relative).toString()
    }.getOrDefault(relative)

    /** 发一个动作，失败抛 [UpnpException]。 */
    private suspend fun call(service: String, action: String, args: String): String {
        ensureDescribed()
        val result = soap.call(controlUrl(service), service, action, args)
        if (!result.ok) throw soapError(action, result)
        return result.xml
    }

    /**
     * 带一次自动重取的控制调用。
     *
     * 对齐桌面端 `RendererManager.withRetry`。
     *
     * 设备重启后 `controlURL` 可能变（端口换了），此时旧的缓存地址会连接失败。
     * 失效重取一次就能恢复，不需要用户手动刷新。
     *
     * ## 只在「连不上」时重取
     *
     * 桌面端踩过的坑，照抄过来：任何错误都重取的话，**合法的 UPnP Fault**
     * （`701 Transition not available`、`714 Illegal MIME-type`、`402 Invalid Args`、
     * `710 Seek mode not supported`）也会触发重取。那些跟 `controlURL` 变没变
     * 毫无关系，而音量轮询每秒一次，会被放大成持续的 `description.xml` 请求。
     *
     * 更糟的是重取本身可能失败（设备休眠、网络慢），于是抛出的
     * 「设备描述获取失败」**覆盖掉原始的 UPnP 错误码**，用户看到的排查方向是错的。
     *
     * 所以：有 `fault`（UPnP 错误码）或 `status`（HTTP 状态码）就直接抛，
     * 只有网络层失败才重取。
     */
    private suspend fun <T> withRetry(block: suspend () -> T): T {
        try {
            return block()
        } catch (error: UpnpException) {
            if (!error.isNetworkLevel) throw error
            /*
             * **节流：刚失效过就不要再拉一次描述。**
             *
             * 设备真的掉线时（拔网线、休眠），`status()` 里三次 `withRetry`
             * 会各自走到这里，各拉一次 `description.xml`，每次超时
             * `DESCRIPTION_TIMEOUT_MS = 6 秒`——一轮最坏 18 秒。而轮询每 2 秒
             * 就调一次 `status()`，请求会**堆积**，界面卡死，其它设备的音量条
             * 也跟着不更新（轮询是同一个协程）。
             *
             * 桌面端没这个问题：它的 `withRetry` 包在整个操作外层，一次操作
             * 只重取一次。安卓端这里包得太细，所以用时间窗补上。
             *
             * 窗口取 3 秒：够覆盖一次 `status()` 的三次调用（每次 SOAP 超时
             * 2 秒左右），又远小于描述 TTL（10 分钟），不会挡住真正的恢复。
             */
            val now = System.currentTimeMillis()
            val recentlyInvalidated = now - lastInvalidatedAt < INVALIDATE_THROTTLE_MS
            if (!recentlyInvalidated) {
                lastInvalidatedAt = now
                invalidate()
            }
            return try {
                block()
            } catch (refreshError: Exception) {
                /*
                 * 重取失败时**保留原始错误**：那才是「为什么这次操作失败」。
                 * 重取的失败只是附带信息。
                 */
                error.addSuppressed(refreshError)
                throw error
            }
        }
    }

    private fun soapError(action: String, result: UpnpSoap.Result): UpnpException {
        val fault = result.fault
        return if (fault != null) {
            UpnpException(
                buildString {
                    append(action).append(" 失败：UPnP 错误 ").append(fault.code)
                    if (fault.description.isNotEmpty()) append("（").append(fault.description).append('）')
                },
                fault = fault,
            )
        } else {
            UpnpException(
                "$action 失败：${result.error ?: "HTTP ${result.status}"}",
                status = result.status.takeIf { it > 0 },
            )
        }
    }

    private fun instanceArg() = UpnpSoap.instanceArg(0)

    /**
     * 设备支持的 Sink 协议列表。
     *
     * 用途是**在投送前判断能不能放**：实测那台电视只列 `audio/x-flac` 而没有
     * `audio/flac`，提前问一次就能避免「投过去、静默失败、用户一脸茫然」。
     */
    suspend fun sinkProtocols(): List<String> {
        sinkProtocols?.let { return it }
        val xml = runCatching { call(CM, "GetProtocolInfo", "") }.getOrNull()
            ?: return emptyList()
        val sink = UpnpXml.pickTagTrimmed(xml, "Sink").orEmpty()
        val list = sink.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        sinkProtocols = list
        return list
    }

    /**
     * 投送一首歌。
     *
     * 流程：SetAVTransportURI → Play →（需要时）带确认地 seek 到起始位置。
     *
     * 续播**不能只 seek 一次**：`SetAVTransportURI` 返回 200 只代表设备收下了 URL，
     * 此刻它多半还在 `TRANSITIONING`。这时候发 Seek，电视会回 `701 Transition not available`
     * 或静默丢弃——声音从 0 开始，用户听到的就是「投上去从头放」。
     */
    override suspend fun load(
        input: LanTrackInput,
        source: LanResolved,
        startSeconds: Double,
    ): LanCastResult {
        val sink = runCatching { sinkProtocols() }.getOrDefault(emptyList())
        val mimeSupported = LanMime.sinkSupports(sink, source.mime)

        return try {
            val args = instanceArg() +
                "<CurrentURI>${escapeForSoap(source.url)}</CurrentURI>" +
                "<CurrentURIMetaData>${escapeForSoap(Didl.build(input, source.url, source.mime))}</CurrentURIMetaData>"
            withRetry { call(AVT, "SetAVTransportURI", args) }
            play()

            if (startSeconds > 1.0) {
                ResumeAt.run(
                    targetSeconds = startSeconds,
                    attempt = object : ResumeAt.Attempt {
                        override suspend fun position(): Double? = status()?.positionSeconds
                        // 必须显式限定到外层：匿名对象里的 `seek(...)` 解析到自己身上，
                        // 会变成无限递归（编译器也会因为递归类型推断直接报错）。
                        override suspend fun seek(seconds: Double) = this@DlnaTarget.seek(seconds)
                    },
                )
            }
            LanCastResult(ok = true, route = source.route, mime = source.mime, mimeSupported = mimeSupported)
        } catch (error: Exception) {
            LanCastResult(
                ok = false,
                route = source.route,
                mime = source.mime,
                mimeSupported = mimeSupported,
                error = error.message ?: error.javaClass.simpleName,
            )
        }
    }

    override suspend fun play() {
        call(AVT, "Play", instanceArg() + "<Speed>1</Speed>")
    }

    override suspend fun pause() {
        call(AVT, "Pause", instanceArg())
    }

    override suspend fun stop() {
        call(AVT, "Stop", instanceArg())
    }

    /** `H:MM:SS` 形态。 */
    override suspend fun seek(seconds: Double) {
        val args = instanceArg() +
            "<Unit>REL_TIME</Unit><Target>${escapeForSoap(formatHms(seconds))}</Target>"
        call(AVT, "Seek", args)
    }

    /**
     * 读当前状态。
     *
     * **三个 action 各自独立降级，不能一个失败就整体失败。** 有些设备实现了
     * `GetTransportInfo`，但 `GetMediaInfo` 或 `GetPositionInfo` 会回 401/500
     * （老电视、部分音箱只实现子集）。一路放大之后用户看到的是「明明在放，
     * 界面什么都不显示，几秒后设备失联」。
     *
     * 三个都失败才算这一轮失败——那说明设备真的不可达，交给上层计数并最终摘除。
     */
    override suspend fun status(): LanPlayback? {
        val transport = runCatching {
            val xml = withRetry { call(AVT, "GetTransportInfo", instanceArg()) }
            UpnpXml.pickTagTrimmed(xml, "CurrentTransportState").orEmpty() to
                UpnpXml.pickTagTrimmed(xml, "CurrentTransportStatus").orEmpty()
        }.getOrNull()

        val media = runCatching {
            val xml = withRetry { call(AVT, "GetMediaInfo", instanceArg()) }
            val tracks = UpnpXml.pickTagTrimmed(xml, "NrTracks")?.toIntOrNull() ?: 0
            val metadata = UpnpXml.pickTagTrimmed(xml, "CurrentURIMetaData").orEmpty()
            tracks to metadata
        }.getOrNull()

        val position = runCatching {
            val xml = withRetry { call(AVT, "GetPositionInfo", instanceArg()) }
            hmsToSeconds(UpnpXml.pickTagTrimmed(xml, "RelTime").orEmpty()) to
                hmsToSeconds(UpnpXml.pickTagTrimmed(xml, "TrackDuration").orEmpty())
        }.getOrNull()

        if (transport == null && media == null && position == null) {
            throw UpnpException("设备没有返回任何播放信息")
        }

        /*
         * 只有「通过 DLNA 投进来的流」能读出标题：设备回读 `CurrentURIMetaData` 里的
         * 就是当初投进去的 DIDL。用户用电视遥控器自己打开的视频不会出现在这里
         * （`NrTracks` 保持 0），这是协议边界，不是实现缺陷。
         */
        val parsed = media?.second?.takeIf { it.isNotEmpty() }?.let { Didl.parse(it) }

        return LanPlayback(
            state = transport?.first?.ifEmpty { null } ?: "NO_MEDIA_PRESENT",
            transportStatus = transport?.second.orEmpty(),
            hasMedia = (media?.first ?: 0) > 0,
            title = parsed?.first.orEmpty(),
            artist = parsed?.second.orEmpty(),
            album = parsed?.third.orEmpty(),
            positionSeconds = position?.first ?: 0.0,
            durationSeconds = position?.second ?: 0.0,
        )
    }

    /**
     * 读音量。
     *
     * **`0` 是合法值**，必须和「没读到」区分开：写成 `Number(v) || fallback` 会把静音
     * 误判成读取失败然后重置成默认音量——用户会被突然放大的声音吓到。
     *
     * 另外 `SetMute` 和 `SetVolume` 是两个独立维度：静音后 `GetVolume` 仍返回原值
     * （比如 25），不会变成 0。取消静音必须靠 `SetMute(0)`。
     */
    override suspend fun readVolume(): LanVolume {
        val volumeXml = runCatching {
            withRetry { call(RCS, "GetVolume", instanceArg() + "<Channel>Master</Channel>") }
        }.getOrNull()
        val muteXml = runCatching {
            withRetry { call(RCS, "GetMute", instanceArg() + "<Channel>Master</Channel>") }
        }.getOrNull()

        val volume = volumeXml?.let { xml ->
            UpnpXml.pickTagTrimmed(xml, "CurrentVolume")?.toIntOrNull()?.coerceIn(0, 100)
        }
        val mute = muteXml?.let { xml ->
            val raw = UpnpXml.pickTagTrimmed(xml, "CurrentMute")
            // `0` = 未静音，`1` = 静音。不能用真值判断（字符串 "0" 是真值）。
            when {
                raw == null -> null
                raw == "1" -> true
                raw == "0" -> false
                else -> raw.equals("true", ignoreCase = true)
            }
        }
        return LanVolume(volume, mute)
    }

    /** 设音量。`0`–`100`，越界会被夹住而不是报错（部分设备越界会直接拒绝）。 */
    override suspend fun setVolume(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        val args = instanceArg() + "<Channel>Master</Channel><DesiredVolume>$clamped</DesiredVolume>"
        call(RCS, "SetVolume", args)
    }

    override suspend fun setMuted(mute: Boolean) {
        val args = instanceArg() +
            "<Channel>Master</Channel><DesiredMute>${if (mute) 1 else 0}</DesiredMute>"
        call(RCS, "SetMute", args)
    }

    /** 退出投放：停掉设备。连接是每请求一次的 HTTP，没有长连接要关。 */
    override suspend fun release() {
        runCatching { stop() }
    }

    private fun escapeForSoap(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
}
