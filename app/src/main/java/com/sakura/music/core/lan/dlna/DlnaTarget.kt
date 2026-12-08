package com.sakura.music.core.lan.dlna

import android.util.Log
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
        private const val TAG = "DlnaTarget"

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
        val url = controlUrl(service)
        Log.d(TAG, "→ $action @ $url")
        val result = soap.call(url, service, action, args)
        Log.d(
            TAG,
            "← $action ok=${result.ok} status=${result.status} " +
                "fault=${result.fault?.code} error=${result.error}",
        )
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
            /*
             * 媒体已经交给设备了。先把标记立起来，再发 `Play`：
             *
             * `play()` 内部也有同样的赋值，但它在网络层失败时会先调
             * `startedDespiteSilence()`——那一步要读状态，而
             * [inferPlayback] 判「接口失明但其实在放」正需要这个标记。
             * 在这里提前立好，兜底路径才判得准。
             */
            hasIssuedPlay = true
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
            /*
             * 兜底：走到这里说明 `Play` 或后续步骤抛了。
             *
             * 但 `SetAVTransportURI` 已经成功，设备很可能**已经在放了**——
             * 只是那条控制连接被它掐了。这时候如果老实报失败，用户看到的就是
             * 「电视在响，平板说投送失败、进不了状态」。
             *
             * 所以最后再问一次设备：真的在放就当成功。`startedDespiteSilence`
             * 读不到状态时返回 false，不会把真失败伪装成成功。
             */
            if (runCatching { startedDespiteSilence() }.getOrDefault(false)) {
                return LanCastResult(
                    ok = true,
                    route = source.route,
                    mime = source.mime,
                    mimeSupported = mimeSupported,
                )
            }
            LanCastResult(
                ok = false,
                route = source.route,
                mime = source.mime,
                mimeSupported = mimeSupported,
                error = error.message ?: error.javaClass.simpleName,
            )
        }
    }

    /**
     * 开始播放。
     *
     * ## 为什么 `Play` 失败不能直接判定投送失败
     *
     * 有一类电视（实测家里那台）收到 `Play` 之后**会真的开始放**，但
     * 不按规矩回一个 HTTP 200 空信封——它直接把连接掐掉。OkHttp 于是抛
     * `unexpected end of stream on http://192.168.50.218:49152/...`。
     *
     * 结果是很别扭的一组现象：
     * - 电视上内容已经在放了（`SetAVTransportURI` 是前一步，成功了）；
     * - 平板这边因为 `load()` 返回 `ok = false`，**没进投放状态**，
     *   顶栏没有胶囊、进度条不动、按暂停也没反应；
     * - 用户还看到一条红色报错。
     *
     * 这正是用户报的「已经把内容投上去了，但平板并没有进连接的状态」。
     *
     * ## 判据：回头问设备
     *
     * `Play` 在网络层失败后，**再去读一次状态**。设备真的动起来了
     * （`PLAYING` / `TRANSITIONING`，或者已经有媒体在手），就说明那条
     * 断掉的连接只是它懒得回响应，投送其实是成功的——当作成功处理。
     *
     * 只有设备也说不清（读不到状态、状态还是 `STOPPED` 且没有媒体）时
     * 才把原始错误抛出去。这样既不掩盖真正的失败，也不会因为设备的
     * 实现瑕疵把成功的投送判成失败。
     */
    override suspend fun play() {
        val args = instanceArg() + "<Speed>1</Speed>"
        try {
            call(AVT, "Play", args)
            /*
             * 命令被设备正常应答了：记下「我发过 Play」。
             *
             * [inferPlayback] 靠这个标记区分两种情况：
             * - 从没投过、设备报 STOPPED → 真的没在放；
             * - 投过、设备**一直**报 STOPPED → 接口失明，实际在放。
             */
            hasIssuedPlay = true
        } catch (error: UpnpException) {
            /*
             * 只有**网络层**失败才值得复核。
             *
             * 有 UPnP Fault 或 HTTP 状态码时，设备是在正常应答「我不干」，
             * 那是真的失败（比如 `701 Transition not available`），
             * 复核只会把错误吞掉。
             */
            if (!error.isNetworkLevel) throw error
            if (!startedDespiteSilence()) throw error
            hasIssuedPlay = true
        }
    }

    /**
     * `Play` 没回响应之后，问设备到底动没动。
     *
     * 判据取宽：只要它报了媒体在手、或者状态不是 `STOPPED`/`NO_MEDIA_PRESENT`，
     * 就算起来了。**读状态本身也可能失败**（同一台电视可能连状态查询也不回），
     * 那种情况返回 false，让原始错误照常抛出去——宁可报错，也不要假装成功。
     */
    private suspend fun startedDespiteSilence(): Boolean {
        val state = runCatching { status() }.getOrNull() ?: return false
        if (state.hasMedia) return true
        return when (state.state.uppercase()) {
            "PLAYING", "TRANSITIONING", "PAUSED_PLAYBACK", "PAUSED_RECORDING" -> true
            else -> false
        }
    }

    override suspend fun pause() {
        /*
         * 容忍网络层失败，理由同 [stop]：这台电视对写命令一律不回包。
         *
         * 走 [withRetry] 是为了兜住端口变化——这台电视的 `controlURL`
         * 是非标准路径，休眠/唤醒后会换端口。
         */
        try {
            withRetry { call(AVT, "Pause", instanceArg()) }
        } catch (error: UpnpException) {
            if (!error.isNetworkLevel) throw error
            Log.d(TAG, "Pause 无响应（按已送达处理）：${error.message}")
        }
    }

    /**
     * 停止播放。
     *
     * ## 为什么必须容忍「没回包」
     *
     * 这台电视（Redmi A Pro 55，`192.168.50.218:49152`）对**写命令**
     * 一律掐连接、不回 HTTP 响应：
     *
     * | 动作 | 电视行为 |
     * |---|---|
     * | `GetTransportInfo` 等查询 | 规矩回 XML |
     * | `Play` | 执行了，掐连接 |
     * | `Stop` | 执行了，掐连接 |
     * | `SetVolume` | 执行了，掐连接 |
     *
     * OkHttp 在连接被掐时抛 `unexpected end of stream`，`UpnpSoap` 把它
     * 翻成 `Result(ok = false)`，`call()` 再抛 `UpnpException`。
     *
     * 于是原来这条路径必然失败：
     *
     * ```
     * 用户点退出 → stop() 抛异常 → release() 的 runCatching 吞掉
     *            → 电视继续放，平板却已退出投放
     * ```
     *
     * 这正是用户报的「我这边点断开了，电视端那边还在继续放」。
     *
     * ## 为什么别的 DLNA 设备没这个问题
     *
     * 它们正常回 200 空信封，`call()` 不抛，一切照常。所以这是**这台电视
     * 独有的毛病**，不能用通用的严格判定。
     *
     * ## 判据
     *
     * `Stop` 在 SOAP 规范里成功响应本来就是一个空信封，没有返回值。
     * 「拿到 200」和「连接被掐」在语义上等价——都说明请求发出去了。
     *
     * 所以：**只有网络层失败才吞掉**。UPnP Fault（设备明确拒绝，
     * 比如 `701 Transition not available`）和 HTTP 错误码照常抛，
     * 那些是设备在正常应答「我不干」，不能当成功。
     *
     * ## 端口变化也要兜住
     *
     * 这台电视的 `controlURL` 是非标准路径
     * （`/smartshare/render/_urn:schemas-upnp-org:service:AVTransport_control`），
     * 休眠/唤醒后端口会变。`withRetry` 会在网络层失败时重取一次描述拿新地址，
     * 对齐桌面端 `ipc.ts:247` 的 `manager.withRetry(id, r => r.stop())`。
     */
    override suspend fun stop() {
        try {
            withRetry { call(AVT, "Stop", instanceArg()) }
        } catch (error: UpnpException) {
            /*
             * 设备明确拒绝（有 Fault 或 HTTP 状态码）：真的没停，抛出去。
             */
            if (!error.isNetworkLevel) throw error
            /*
             * 网络层失败：命令已经发出去了，设备很可能执行了。
             * 这台电视就是这样——不回包，但真的停。
             */
            Log.d(TAG, "Stop 无响应（设备未回包，按已送达处理）：${error.message}")
        }
        /*
         * 停完就撤掉「投过」标记。
         *
         * 必须在 [stillPlaying] 之前撤：那一步读状态时，`inferPlayback`
         * 会用 `hasIssuedPlay` 判断「接口失明但其实在放」。留着 true 的话
         * 它会把 STOPPED 校正成 PLAYING，`stillPlaying()` 永远为真，
         * 于是每次 stop 都白补一条命令——而电视已经停了。
         */
        hasIssuedPlay = false
        if (stillPlaying()) {
            /*
             * 第一次没落地：补一次。部分电视对重复 Stop 才会真的停。
             *
             * 同样容忍网络层失败——否则补发这一下会把整个 stop() 变成
             * 抛异常，前面的成功反而被抹掉。
             */
            runCatching { withRetry { call(AVT, "Stop", instanceArg()) } }
        }
    }

    /**
     * 设备是否还在放。
     *
     * 这里**故意读原始状态**，不用 `status()` 的校正结果：校正层
     * 会把「接口失明的 STOPPED」翻成 PLAYING，那是给界面用的；
     * 判断「Stop 有没有落地」必须看设备自己说了什么。
     *
     * 读不到状态时返回 false（不纠缠）。
     */
    private suspend fun stillPlaying(): Boolean {
        val raw = runCatching {
            val xml = withRetry { call(AVT, "GetTransportInfo", instanceArg()) }
            UpnpXml.pickTagTrimmed(xml, "CurrentTransportState").orEmpty()
        }.getOrNull() ?: return false
        return raw.uppercase() in setOf("PLAYING", "TRANSITIONING", "PAUSED_PLAYBACK")
    }

    /** `H:MM:SS` 形态。容忍网络层失败，理由同 [stop]。 */
    override suspend fun seek(seconds: Double) {
        val args = instanceArg() +
            "<Unit>REL_TIME</Unit><Target>${escapeForSoap(formatHms(seconds))}</Target>"
        try {
            withRetry { call(AVT, "Seek", args) }
        } catch (error: UpnpException) {
            if (!error.isNetworkLevel) throw error
            Log.d(TAG, "Seek 无响应（按已送达处理）：${error.message}")
        }
    }

    /**
     * 上一轮看到的进度（秒），用来判断「声音到底在不在走」。
     *
     * `null` 表示还没读过——第一轮不能拿它做任何推断。
     */
    private var lastPositionSeconds: Double? = null

    /**
     * 上一轮校正后的状态，用来做「进度是否推进」的比较。
     *
     * 只存进度不够：设备报 STOPPED 且进度恒为 0 时，光看进度永远是 0→0，
     * 判不出「在播」；而设备报 STOPPED 但进度在涨，就是最有力的在播证据。
     */
    private var lastRawState: String? = null

    /**
     * 把设备上报的原始状态**校正**成真实状态。
     *
     * ## 为什么必须有这一步
     *
     * 照搬桌面端 `inferPlayback`（`stores/lan/dlna.ts:582-620`）。实测这台
     * Redmi 电视（`192.168.50.218:49152`）有个固定毛病：
     *
     * - 投送成功、电视确实在出声；
     * - 但 `GetTransportInfo` 一直回 `STOPPED`；
     * - `GetMediaInfo` 回 `NrTracks=0`、`CurrentURI` 空；
     * - `GetPositionInfo` 回 `RelTime=00:00:00`、`TrackDuration=00:00:00`。
     *
     * 也就是说**它对 DLNA 查询接口完全「失明」**，只认真执行 `SetAVTransportURI`
     * / `Play` 这类写命令。桌面端早就发现并绕过了（注释原话：
     * 「实测那台 Redmi 电视起播后会长期停在 TRANSITIONING，但声音已经在放了」）。
     *
     * 安卓端原来没有这一层，直接相信设备上报，于是：
     *
     * - `state` 永远是 `STOPPED` → 界面不认为在播 → 胶囊状态、进度条全错；
     * - `hasMedia` 永远是 false → `stillPlaying()` 判 false →
     *   **退出投放时补发的 `Stop` 逻辑失效**；
     * - `toggle()` 看 `playing` 判断该发 Play 还是 Pause，永远判成「没在放」。
     *
     * ## 判据
     *
     * 只有 `TRANSITIONING` / `STOPPED` 需要校正，其它状态设备报得准。
     * 判据是**进度有没有推进**：
     *
     * - 进度涨了 → 音频在正常解码输出，就是在播，改成 `PLAYING`；
     * - 进度大幅倒退（回到开头附近）→ 是收尾/换曲，不是缓冲，保持原状态
     *   （桌面端同一个坑：曲末设备也会报 `TRANSITIONING` 并把 `RelTime`
     *   归零，一校正就会让「播完自动切歌」永远等不到）。
     */
    private fun inferPlayback(
        rawState: String,
        transportStatus: String,
        positionSeconds: Double,
    ): String {
        val previous = lastPositionSeconds
        lastPositionSeconds = positionSeconds
        val previousRaw = lastRawState
        lastRawState = rawState

        // 设备自己报了传输错误：硬失败，别拿进度推进去覆盖。
        if (transportStatus == "ERROR_OCCURRED") return rawState

        if (rawState != "TRANSITIONING" && rawState != "STOPPED") return rawState

        // 没有上一轮数据：先按设备说的来。
        if (previous == null) return rawState

        /*
         * 进度大幅倒退 = 收尾/换曲，不是缓冲。
         *
         * 阈值和桌面端一致：上一轮已经过了 5 秒、这一轮掉回 5 秒以上，
         * 就是重头开始了。
         */
        val rewound = previous > 5 && positionSeconds < previous - 5
        if (rewound) return rawState

        if (positionSeconds > previous) return "PLAYING"

        /*
         * 进度没动，但设备**一直**报 STOPPED 而上一轮也是 STOPPED——
         * 这台电视的常态。此时如果上层刚刚发过 `Play`，真实情况就是
         * 在放，只是接口失明。
         *
         * 判据：`lastRawState` 与当前相同且都是 STOPPED，说明不是
         * 「刚停下」，而是「从来就没报对过」。这种情况下沿用上层
         * 已经通过 `startedDespiteSilence` 建立的「在播」判断，
         * 不在这里硬改成 STOPPED。
         */
        if (rawState == "STOPPED" && previousRaw == "STOPPED" && hasIssuedPlay) {
            return "PLAYING"
        }

        return rawState
    }

    /**
     * 这台设备是否收到过成功的 `Play`（或 `SetAVTransportURI`）。
     *
     * 只用于 [inferPlayback] 里那个「接口失明但确实在放」的兜底：
     * 没投过就绝不能凭空说在播。
     */
    @Volatile
    private var hasIssuedPlay = false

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

        val rawState = transport?.first?.ifEmpty { null } ?: "NO_MEDIA_PRESENT"
        val transportStatus = transport?.second.orEmpty()
        val positionSeconds = position?.first ?: 0.0

        /*
         * 状态校正：这台电视对查询接口失明，照搬桌面端 `inferPlayback`。
         * 不做这一步的话 `state` 永远是 STOPPED，界面、toggle、退出全错。
         */
        val state = inferPlayback(rawState, transportStatus, positionSeconds)

        return LanPlayback(
            state = state,
            transportStatus = transportStatus,
            /*
             * `NrTracks=0` 但状态已经被校正成在播，说明设备**确实载入了媒体**
             * 只是不报。`hasMedia` 要跟着校正后的状态走，否则上层
             * `stillPlaying()` 依旧判 false。
             */
            hasMedia = (media?.first ?: 0) > 0 || state == "PLAYING" || state == "PAUSED_PLAYBACK",
            title = parsed?.first.orEmpty(),
            artist = parsed?.second.orEmpty(),
            album = parsed?.third.orEmpty(),
            positionSeconds = positionSeconds,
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

    /**
     * 设音量。`0`–`100`，越界会被夹住而不是报错（部分设备越界会直接拒绝）。
     *
     * 容忍网络层失败，理由同 [stop]：这台电视收到 `SetVolume` 会真的调音量，
     * 但掐掉连接不回包。判成失败会让滑杆弹回原位——用户看到的是
     * 「音量调不动」。
     *
     * 设备明确拒绝（UPnP Fault / HTTP 错误码）照常抛。
     */
    override suspend fun setVolume(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        val args = instanceArg() + "<Channel>Master</Channel><DesiredVolume>$clamped</DesiredVolume>"
        try {
            withRetry { call(RCS, "SetVolume", args) }
        } catch (error: UpnpException) {
            if (!error.isNetworkLevel) throw error
            Log.d(TAG, "SetVolume 无响应（按已送达处理）：${error.message}")
        }
    }

    override suspend fun setMuted(mute: Boolean) {
        val args = instanceArg() +
            "<Channel>Master</Channel><DesiredMute>${if (mute) 1 else 0}</DesiredMute>"
        try {
            withRetry { call(RCS, "SetMute", args) }
        } catch (error: UpnpException) {
            if (!error.isNetworkLevel) throw error
            Log.d(TAG, "SetMute 无响应（按已送达处理）：${error.message}")
        }
    }

    /** 退出投放：停掉设备。连接是每请求一次的 HTTP，没有长连接要关。 */
    override suspend fun release() {
        runCatching { stop() }
        /*
         * 撤掉「投过」标记，并把校正用的历史清空。
         *
         * 不清的话，下次投同一台设备时 `inferPlayback` 会拿上一轮的旧进度
         * 做比较——上一轮停在 120 秒、这一轮从 0 开始，会被判成
         * 「大幅倒退」从而不校正，界面又回到「投了但不在放」。
         */
        hasIssuedPlay = false
        lastPositionSeconds = null
        lastRawState = null
    }

    private fun escapeForSoap(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
}
