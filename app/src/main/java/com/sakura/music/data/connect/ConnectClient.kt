package com.sakura.music.data.connect

import android.os.SystemClock
import com.sakura.music.data.remote.ApiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import com.sakura.music.data.remote.ApiException
import com.sakura.music.data.room.RoomEnvelope
import com.sakura.music.data.room.RoomEntitlement
import com.sakura.music.data.room.RoomPlayback
import com.sakura.music.data.room.RoomStreamEvent
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 多设备播放入口（协议见仓库根目录 `connect-protocol.md`）。
 *
 * 三件事：维持一条 SSE 长连接拿到设备列表与指令、上报本机状态、给别的设备下发指令。
 * 音频一个字节都不经过这里——别的设备在放什么，我们只看见一行文字描述。
 */
class ConnectClient(
    private val api: ApiClient,
    private val baseUrlProvider: () -> String,
    httpClient: OkHttpClient,
    private val identity: DeviceIdentity,
    private val json: Json,
    private val scope: CoroutineScope,
) {

    val deviceId: String get() = identity.id

    /** 设备展示名（机型）。入房时作为成员名上报。 */
    val deviceName: String get() = identity.name

    /** 设备形态，协议里只认 `android` / `windows`，其余一律当 `web`。 */
    val deviceKind: String get() = identity.kind

    private val _devices = MutableStateFlow<List<DeviceView>>(emptyList())
    val devices: StateFlow<List<DeviceView>> = _devices.asStateFlow()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    /**
     * 本机时钟相对服务端的偏移（毫秒）：`服务端时间 - 本机单调时钟`。
     *
     * 用**单调时钟**而不是挂钟：系统校时、睡眠唤醒会让 `System.currentTimeMillis()`
     * 跳变，那次跳变会被误当成「目标设备瞬间走快/走慢」。映射关系是
     * `serverTimeNow = elapsedRealtime() + serverOffsetMillis`。
     */
    @Volatile
    var serverOffsetMillis: Long = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        private set

    /** 服务端**此刻**的时间（毫秒）。跟随推算用这个，而不是本机挂钟。 */
    val serverTimeNow: Long get() = SystemClock.elapsedRealtime() + serverOffsetMillis

    /** 是否已用往返测量校准过（校准后就不再被单程的 `serverNow` 覆盖）。 */
    @Volatile
    private var clockCalibrated = false

    /** 收到的控制指令。播放器那边订阅它来执行。 */
    private val _commands = MutableSharedFlow<CommandEvent>(extraBufferCapacity = 16)
    val commands: SharedFlow<CommandEvent> = _commands.asSharedFlow()

    /**
     * 「一起听」房间事件。
     *
     * 房间**不另开一条连接**：`room` 与 `room-playback` 就和设备列表走同一条 SSE。
     * 这里只把帧解出来转发，房间的语义（镜像播放、时长推演）全在 `RoomSync` 里。
     */
    private val _roomEvents = MutableSharedFlow<RoomStreamEvent>(extraBufferCapacity = 32)
    val roomEvents: SharedFlow<RoomStreamEvent> = _roomEvents.asSharedFlow()

    /**
     * SSE 用的 client。
     *
     * 读超时按协议建议的 60 秒，比服务端 25 秒的心跳宽出一大截：正常时每 25 秒被
     * 心跳刷新一次，而连接「半死」（网络断了但 TCP 还没断）时 60 秒收不到任何字节
     * 就会超时，我们据此重连——这正是协议要求的那个看门狗，不必自己数时间。
     *
     * 别把它压得太紧：中间代理只要缓冲掉一次心跳，或者网关事件循环稍微卡一下，
     * 就会被误判成「连接已死」而白白重连一次——每重连一次，设备列表里就会
     * 表演一次「掉线又上线」。
     *
     * 不能给成无限：那样半死的连接会一直挂着，设备列表不更新、指令也收不到。
     * 其余设置（Cookie、连接超时等）沿用传入的 client。
     */
    private val streamClient: OkHttpClient =
        httpClient.newBuilder().readTimeout(SSE_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS).build()

    private var eventSource: EventSource? = null
    private var retryJob: Job? = null
    private var attempts = 0
    private val running = AtomicBoolean(false)

    /** 登录之后调用；重复调用没有副作用。 */
    fun start() {
        if (!running.compareAndSet(false, true)) return
        attempts = 0
        connect()
    }

    /** 登出、或者会话过期时调用。 */
    fun stop() {
        running.set(false)
        retryJob?.cancel()
        retryJob = null
        eventSource?.cancel()
        eventSource = null
        _connected.value = false
        _devices.value = emptyList()
    }

    /**
     * 上报本机状态。
     *
     * 结果分四类，是为了让调用方决定「要不要重试」：
     * 网络异常 / 5xx 值得退避重试；4xx 重试没用；`ok:false` 更不是失败
     * （只说明这台设备不在线，等 SSE 接上后补报即可）。
     */
    suspend fun report(state: DeviceState): ConnectOutcome {
        val body = ReportBody(deviceId = identity.id, state = state)
        return post("/api/connect/state", json.encodeToJsonElement(ReportBody.serializer(), body))
    }

    /**
     * 给某台设备下发指令。
     *
     * `deviceId` 填的是**自己**：服务端拿它填 `command` 事件的 `from`，接管回传时要靠它
     * 找到收件人。漏填会让接管功能失效。
     *
     * 指令**不重试**：`next` 之类的动作重发一次就真的跳两首。
     */
    suspend fun sendCommand(
        target: String,
        action: String,
        payload: JsonObject? = null,
    ): ConnectOutcome {
        val body = CommandBody(
            deviceId = identity.id,
            target = target,
            action = action,
            payload = payload,
        )
        return post("/api/connect/command", json.encodeToJsonElement(CommandBody.serializer(), body))
    }

    private suspend fun post(path: String, body: JsonElement): ConnectOutcome = try {
        val ok = api.request(
            method = "POST",
            path = path,
            deserializer = OkResponse.serializer(),
            body = body,
        ).ok
        if (ok) ConnectOutcome.Delivered else ConnectOutcome.Offline
    } catch (error: ApiException) {
        // 4xx 是「这个请求本身有问题」，重发多少次都一样；其余（网络、5xx）值得再试。
        if (error.isNetworkError || error.status == 0 || error.status >= 500) {
            ConnectOutcome.Retryable
        } else {
            ConnectOutcome.Fatal
        }
    } catch (error: Throwable) {
        ConnectOutcome.Retryable
    }

    /* ------------------------------ SSE ------------------------------ */

    private fun connect() {
        val request = Request.Builder()
            .url(eventsUrl())
            .header("Accept", "text/event-stream")
            .build()
        eventSource = EventSources.createFactory(streamClient).newEventSource(request, listener)
    }

    private fun eventsUrl(): String {
        val base = baseUrlProvider().trim().trimEnd('/')
        return "$base/api/connect/events?deviceId=${identity.id}" +
            "&name=${encode(identity.name)}&kind=${identity.kind}"
    }

    private fun encode(text: String): String =
        java.net.URLEncoder.encode(text, "UTF-8")

    private val listener = object : EventSourceListener() {

        override fun onOpen(eventSource: EventSource, response: Response) {
            attempts = 0
            _connected.value = true
        }

        override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
            when (type) {
                // hello 与 devices 都是全量列表，处理方式一样，区别只是 hello 还带自己的 id。
                "hello" -> runCatching { json.decodeFromString(HelloEvent.serializer(), data) }
                    .onSuccess {
                        syncClock(it.serverNow)
                        _devices.value = it.devices
                        // 重连：房间那边要凭它补一次入房（冷启动、网关重启后都靠这一步）。
                        _roomEvents.tryEmit(RoomStreamEvent.Reconnected)
                    }

                "devices" -> runCatching { json.decodeFromString(DevicesEvent.serializer(), data) }
                    .onSuccess {
                        syncClock(it.serverNow)
                        _devices.value = it.devices
                    }

                "command" -> runCatching { json.decodeFromString(CommandEvent.serializer(), data) }
                    .onSuccess {
                        // 在播放线程之外执行：这里只是把指令转交给订阅者。
                        _commands.tryEmit(it)
                    }

                // 房间全量快照：`room` 为 null 表示房间没了（对方结束 / 网关重启）。
                "room" -> runCatching { json.decodeFromString(RoomEnvelope.serializer(), data) }
                    .onSuccess {
                        syncClock(it.serverNow)
                        _roomEvents.tryEmit(RoomStreamEvent.Snapshot(it))
                    }

                "room-playback" -> runCatching { json.decodeFromString(RoomPlayback.serializer(), data) }
                    .onSuccess {
                        syncClock(it.serverNow)
                        _roomEvents.tryEmit(RoomStreamEvent.Playback(it, it.serverNow))
                    }

                // 会员共享的授权状态（发起 / 确认 / 拒绝 / 撤销）。同样是全量，直接替换本地那份。
                "room-entitlement" ->
                    runCatching { json.decodeFromString(RoomEntitlement.serializer(), data) }
                        .onSuccess {
                            syncClock(it.serverNow)
                            _roomEvents.tryEmit(RoomStreamEvent.Entitlement(it, it.serverNow))
                        }
            }
        }

        override fun onClosed(eventSource: EventSource) {
            _connected.value = false
            scheduleRetry()
        }

        override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
            _connected.value = false
            // 401 不重连：会话过期了，再试也只会一直失败；等登录成功后重新 start。
            if (response?.code == 401) {
                running.set(false)
                return
            }
            scheduleRetry()
        }
    }

    /** 指数退避（1s 起、30s 封顶）。 */
    /** 用服务端带的时间对一次表。单程延迟只有几毫秒，作为粗校准够用。 */
    private fun syncClock(serverNow: Long?) {
        if (serverNow == null || clockCalibrated) return
        serverOffsetMillis = serverNow - SystemClock.elapsedRealtime()
    }

    /**
     * 往返对时：连采几次，取 RTT 最小的一条（误差约为 RTT/2）。
     *
     * 广播里的 `serverNow` 是单程估算，投递延迟会整体算进偏移；跟随同步恰好卡在
     * 这个量级上，所以跟随时用这个接口把精度压下去。返回是否采到了有效样本。
     */
    suspend fun calibrateClock(samples: Int = CLOCK_SAMPLES): Boolean {
        var bestRtt = Long.MAX_VALUE
        var bestOffset = serverOffsetMillis
        for (i in 0 until samples) {
            val sentAt = SystemClock.elapsedRealtime()
            val response = runCatching {
                // 带一个空对象：这个客户端的 POST 会给空体盖 application/json，
                // Fastify 对「JSON 内容类型 + 空体」会直接 400。
                api.request(
                    method = "POST",
                    path = "/api/connect/time",
                    deserializer = ServerTimeResponse.serializer(),
                    body = JsonObject(emptyMap()),
                )
            }.getOrNull() ?: break
            val receivedAt = SystemClock.elapsedRealtime()
            val rtt = receivedAt - sentAt
            if (rtt < bestRtt) {
                bestRtt = rtt
                bestOffset = response.serverNow - (sentAt + receivedAt) / 2
            }
        }
        if (bestRtt == Long.MAX_VALUE) return false
        serverOffsetMillis = bestOffset
        clockCalibrated = true
        return true
    }

    private fun scheduleRetry() {
        if (!running.get()) return
        retryJob?.cancel()
        retryJob = scope.launch {
            val wait = (1 shl attempts.coerceAtMost(5)).coerceAtMost(MAX_RETRY_SECONDS)
            attempts++
            delay(wait * 1000L)
            if (running.get()) connect()
        }
    }

    /** 上报/下发用的请求体。 */
    @Serializable
    private data class ReportBody(val deviceId: String, val state: DeviceState)

    @Serializable
    private data class CommandBody(
        val deviceId: String,
        val target: String,
        val action: String,
        val payload: JsonObject? = null,
    )

    @Serializable
    private data class OkResponse(val ok: Boolean = false)

    /** `POST /api/connect/time` 的应答。 */
    @Serializable
    private data class ServerTimeResponse(val serverNow: Long = 0L)

    private companion object {
        const val MAX_RETRY_SECONDS = 30

        /** 对时采样次数：取 RTT 最小的一条。 */
        const val CLOCK_SAMPLES = 5

        /**
         * 服务端心跳是 25 秒一次，这里按协议建议的 60 秒留出余量。
         *
         * 45 秒（余量只有 20 秒）太紧：中间代理只要缓冲掉一次心跳，或者网关事件
         * 循环稍微卡一下就会被误判成「连接已死」而白白重连一次 —— 每重连一次，
         * 设备列表里就会表演一次「掉线又上线」。
         */
        const val SSE_READ_TIMEOUT_SECONDS = 60L
    }
}

/**
 * 一次上报 / 下发的结局。
 *
 * 分开这几种是为了回答唯一一个问题：**要不要重试**。
 * 协议里明确区分了「网络异常、5xx」（值得重试）、「4xx」（重试没用）与
 * 「`ok: false`」（不是失败，只是设备当下不在线）。
 */
enum class ConnectOutcome {
    /** 已送达。 */
    Delivered,

    /** 这台设备此刻不在线（响应 `ok: false`）。等重连后补报即可，不要重试。 */
    Offline,

    /** 网络异常或 5xx：值得退避重试。 */
    Retryable,

    /** 4xx：会话过期、参数不合法之类，重试没用。 */
    Fatal,
}
