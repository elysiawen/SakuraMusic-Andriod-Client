package com.sakura.music.core.player

import android.os.SystemClock
import com.sakura.music.data.connect.AddTrackPayload
import com.sakura.music.data.connect.CommandEvent
import com.sakura.music.data.connect.ConnectClient
import com.sakura.music.data.connect.ConnectOutcome
import com.sakura.music.data.connect.DeviceState
import com.sakura.music.data.connect.DeviceView
import com.sakura.music.data.connect.ModePayload
import com.sakura.music.data.connect.QueueIndexPayload
import com.sakura.music.data.connect.QueueSnapshotPayload
import com.sakura.music.data.connect.SeekPayload
import com.sakura.music.data.connect.TrackSummary
import com.sakura.music.data.connect.TransferPayload
import com.sakura.music.data.connect.VolumePayload
import com.sakura.music.data.connect.toTrackSummary
import com.sakura.music.data.connect.toUnifiedTrack
import com.sakura.music.core.lan.LanPlayback
import com.sakura.music.data.model.Platform
import com.sakura.music.data.model.Quality
import com.sakura.music.data.model.UnifiedTrack
import com.sakura.music.data.prefs.PlayMode
import com.sakura.music.data.prefs.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlin.math.abs
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlin.math.abs

/**
 * 让本机成为多设备网络里的一员：上报自己在放什么，执行别的设备发来的指令。
 *
 * 与 [ConnectClient] 的分工：那边只管通道（连、收、发），这边管**语义**——
 * 什么算状态变化、收到 `release` 要回传什么、`transfer` 过来的队列怎么载入。
 * 放在播放层是因为它必须调用和本地点击**完全相同**的那套播放器方法：
 * 单开一条「被遥控」的路径，两条路会慢慢长歪。
 *
 * ## 上报是纯事件驱动的，没有周期上报
 *
 * 协议明确要求：一台正常播放的设备，上行请求数应该是 **0**。进度由控制端拿
 * `positionAt` 自己推算，不需要我们每几秒报一次。代价是失去了「周期对表」的自愈能力，
 * 所以配了两样保险：
 *
 * - **失败重试**：丢一次就没人纠正了，必须退避重试；
 * - **偏差检测**：每秒在本地比一比「实际进度」和「按上报推算的进度」，
 *   兜住两类事件驱动看不见的情况——播放中拖进度条、以及音频卡顿。
 */
class ConnectSync(
    private val client: ConnectClient,
    private val playback: PlaybackCenter,
    private val settings: SettingsStore,
    private val json: Json,
    private val scope: CoroutineScope,
    /**
     * 本机正占着一起听的席位吗（由容器注入 `roomSync.seatActive`）。
     *
     * 席位设备放的是**房间的歌**，它不听别人指挥：遥控打进来只会和房间的镜像互相拽
     * （这边切了一首，200 毫秒后被拉回房间那一首）。所以它对自己的遥控**只读**——
     * 反过来它照样能遥控别的设备，房间里单向就够了。
     */
    private val roomSeat: () -> Boolean = { false },
    /**
     * 收到「把一起听的席位接过去」。
     *
     * 指令本身不带任何状态：目标设备自己知道房间码（旁观时也一直在收房间快照），
     * 由它调用 `join` 接席位——名字、设备形态、个人现场都由那台设备如实处理。
     */
    private val onTakeSeat: () -> Unit = {},
    /**
     * 当前的投送进度（没有在投放时返回 null）。
     *
     * 用 lambda 而不是直接传 `LanCasting`：容器里 `ConnectSync` 比 `LanCasting`
     * 先构造（后者依赖前者要用的 `playbackCenter` 等），直接传会形成循环。
     *
     * 为什么要它：投放期间本机播放器是暂停的，`currentPositionMs()` 冻住不动，
     * 上报出去的进度也就冻住——别的设备看到的那台机器「进度条不变」。
     * 详见 [snapshot] 的说明。
     */
    private val castingProgress: () -> LanPlayback? = { null },
    /**
     * 投送状态的**流**，用来监听播放/暂停的变化。
     *
     * 和 [castingProgress] 的区别：那个是「此刻读一次」，够 [snapshot] 用；
     * 这个是「变了通知我」，够触发上报用。
     *
     * 为什么必须单独给：投放时本机播放器是暂停的，`playback.state` 不变化，
     * 上面那条 `playback.state.collect` 永远不会触发——用户点了暂停，
     * 命令送到设备了，但**没有任何东西通知这里重报一次**，别的设备看到的
     * 还是「在放」。详见 [init] 里那段说明。
     *
     * 为 null 表示没有投送能力（测试里构造时就是这样）。
     */
    private val castingProgressFlow: (() -> Flow<LanPlayback?>)? = null,
) {

    /** 音质只用于上报显示，跟着设置走。 */
    private val quality = MutableStateFlow(Quality.Default.id)

    /**
     * 正在跟随哪台设备。跟随 = 本机变成对方的镜像输出：曲目、播放态、进度都跟着它走。
     *
     * **必须声明在 [init] 块之前**：init 启动的协程跑在别的线程上，会立刻访问它——
     * 声明在后面的话，构造器还没给字段赋值，拿到的就是 null（`StateFlowImpl` 上的
     * NPE，启动瞬间随机崩）。
     */
    private val _following = MutableStateFlow<FollowTarget?>(null)

    /** 非 null 表示正在跟随。界面据此显示状态与「停止」入口。 */
    val following: StateFlow<FollowTarget?> = _following.asStateFlow()

    /**
     * 正在跟随**本机**的设备。
     *
     * 对齐桌面端 `useOutputHub.ts:101` 的 `followers`：判据是对端上报的
     * `state.following == 本机 deviceId`——每台设备都会把「我在跟着谁」写进
     * 自己的广播，所以这里读到的是对方亲口说的，不靠猜。
     *
     * **离线的不列**：它连不上，列出来只会让人以为还在同步。
     *
     * 顶栏胶囊要用它——「有别的设备在跟我」是用户需要知道的事，
     * 否则他关掉手机声音时不知道另一台也会跟着停。
     */
    val followers: StateFlow<List<FollowTarget>> = client.devices
        .map { devices ->
            val selfId = client.deviceId
            // 没连上时 selfId 是空串，`following == ''` 会误匹配，先挡掉。
            if (selfId.isEmpty()) {
                emptyList()
            } else {
                devices
                    .filter { it.online && it.state?.following == selfId }
                    .map { FollowTarget(it.deviceId, it.name) }
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** 正在跟随哪台设备。跟随 = 本机变成对方的镜像输出：曲目、播放态、进度都跟着它走。 */
    data class FollowTarget(val deviceId: String, val name: String)

    /**
     * 控制端缓存的对方播放列表（`queue` 请求的应答），按 deviceId 索引。
     *
     * 队列体积大（每首都带取流坐标），不放进每次变化都要全量广播的 [DeviceState]，
     * 所以只在用户展开某台设备的列表时按需索取一份。设备下线后自动丢弃。
     */
    data class RemoteQueue(val queue: List<TrackSummary>, val index: Int, val receivedAt: Long)

    private val _remoteQueues = MutableStateFlow<Map<String, RemoteQueue>>(emptyMap())

    /** 界面要显示的「对方队列」；没拉到时没有这个 key。 */
    val remoteQueues: StateFlow<Map<String, RemoteQueue>> = _remoteQueues.asStateFlow()

    /** 上报串行化：重试与事件上报撞在一起时，别让基准位置互相盖掉。 */
    private val reportLock = Mutex()

    /** 上次**成功**上报时的位置（秒）与本地单调时刻，偏差检测的基准。 */
    private var reportedPositionSec = 0.0
    private var reportedAtMono = 0L
    private var lastDriftReportAt = 0L

    /**
     * 跟随目标开始「在列表里缺席」的时刻（单调时钟毫秒）。0 表示它在列表里。
     *
     * 单看一帧列表分不清「下线」和「瞬断重连」：设备重连时旧连接被摘除与新连接
     * 入册之间会短暂不在列表里。以前一帧看不见就放弃跟随，一次毫秒级的中断就能
     * 把同步播放永久打断，而且恢复不了（following 已经清掉了）。
     */
    private var followMissingSinceMono = 0L

    /**
     * 跟随目标的进度锚点：收到广播时钉住，之后按单调时钟推进。
     *
     * 不用「每次节拍都用挂钟重算」：那会把本机时钟的抖动直接叠进目标进度里，
     * 正是来回摆动的来源之一。
     */
    private var followAnchor: FollowAnchor? = null

    /** 上一次因跟随而 seek 的时刻（单调毫秒）：用于冷却，防 seek 风暴。 */
    private var lastFollowSeekAtMono = 0L

    /** 起播稳定窗口的截止时刻；窗口内用更小的 seek 阈值。 */
    private var settleUntilMono = 0L

    /** 本次稳定窗口内已经补过几次 seek。 */
    private var settleSeeks = 0

    /** 正在装载的目标曲目。播放器装载是异步的，节拍别在完成前重复触发。 */
    private var switchingTo: String? = null
    private var switchingAtMono = 0L

    /** 跟随状态由「广播收集」与「250ms 节拍」两个协程驱动，串行化避免重复装载。 */
    private val followLock = Any()

    private data class FollowAnchor(
        val deviceId: String,
        val trackKey: String,
        val positionMs: Double,
        val atMono: Long,
        val playing: Boolean,
        val durationSec: Double,
    )

    init {
        scope.launch {
            settings.quality.collect { quality.value = it.id }
        }

        // 状态真的变了才报：一次切歌会连着改好几个字段，合并一下别发三遍。
        scope.launch {
            playback.state
                .map {
                    Snapshot(
                        playing = it.isPlaying,
                        index = it.index,
                        key = it.current?.key,
                        queue = it.queue.size,
                        volume = it.volume,
                    )
                }
                .distinctUntilChanged()
                .collectLatest {
                    delay(CHANGE_DEBOUNCE_MS)
                    report()
                }
        }

        /*
         * **投放期间的播放/暂停也要触发上报。**
         *
         * 上面那条只盯 `playback.state`，而投放时本机播放器是 `pause()` 的
         * （避免手机和电视两个不同步的声源同时响）——它的 `isPlaying` 从头到尾
         * 都是 false，`distinctUntilChanged()` 之后再也不发。于是用户点了暂停，
         * 命令确实送到设备了，`lanCasting` 的 `_nowPlaying` 也改了，但**没有任何
         * 东西通知 `ConnectSync` 去重报一次**，别的设备看到的还是「在放」。
         *
         * 用户的原话：「投送的时候就是暂停，它这个暂停好像不会上报，别的设备
         * 看这个设备还在继续放，实际上这个已经被暂停了。」
         *
         * 所以这里单独订阅投放状态里的 `playing`：它一变就报一次。
         * 只取 `playing` 而不是整个 `LanPlayback`——后者带进度，每 250ms 外推
         * 一次，拿它做 `distinctUntilChanged` 等于每 250ms 报一次，太费。
         */
        scope.launch {
            val flow = castingProgressFlow?.invoke() ?: return@launch
            flow
                .map { it?.state == "PLAYING" }
                .distinctUntilChanged()
                .collect {
                    delay(CHANGE_DEBOUNCE_MS)
                    report()
                }
        }

        // 拖进度条：进度跳变不产生任何状态变化，不主动说一声别的设备就看不到。
        // 播放中和暂停中都要报——暂停时拖完，控制端显示的位置也该跟着动。
        scope.launch {
            playback.seeks.collect { report() }
        }

        // 刚连上（含重连）就补报一次：中间断过，本地状态可能与服务端记得的不一致。
        scope.launch {
            client.connected.collect { connected ->
                if (connected) {
                    report()
                } else if (_following.value != null) {
                    // 连接断了：对方的状态不再更新，先别追了。速率也要复位，
                    // 否则重连之前这段时间会一直挂着个「快/慢几个百分点」的播放器。
                    playback.resetPlaybackSpeed()
                }
            }
        }

        // following 一变就要立刻上报——对端正是靠它确认「对方到底跟上了没有」。
        scope.launch {
            _following.collect { report() }
        }

        // 播放模式也一样：遥控端的面板靠它高亮「它现在用的是哪种」。
        scope.launch {
            playback.playMode.collect { report() }
        }

        // 偏差检测：纯本地，不产生网络请求。
        scope.launch {
            while (true) {
                delay(DRIFT_CHECK_INTERVAL_MS)
                detectDrift()
                // 目标彻底下线后不会再有广播，光靠 devices 事件是等不到第二次判定的。
                expireFollowIfTargetGone()
            }
        }

        scope.launch {
            client.commands.collect { handle(it) }
        }

        // 跟随：目标那边一动，`devices` 事件就会推过来，照它对一遍账即可。
        scope.launch {
            client.devices.collect { devices ->
                updateFollowAnchor(devices)
                syncFollow(devices)
                pruneRemoteQueues(devices)
            }
        }

        // 跟随的本地节拍：广播是稀疏的，两次广播之间目标仍在走。
        scope.launch {
            while (true) {
                delay(FOLLOW_TICK_MS)
                syncFollow(client.devices.value)
            }
        }

        // 跟随期间每 60 秒重新对一次表，抵消晶振漂移。
        scope.launch {
            while (true) {
                delay(CLOCK_REFRESH_MS)
                if (_following.value != null) client.calibrateClock()
            }
        }
    }

    /* ------------------------------ 上报 ------------------------------ */

    private suspend fun report() {
        // 没连上就别发：服务端会回 ok:false，白白多一次请求。
        if (!client.connected.value) return
        reportLock.withLock {
            reportLocked()
        }
    }

    private suspend fun reportLocked() {
        // 0.8s、2.4s 两次退避，加上首次共 3 次。
        RETRY_DELAYS_MS.forEach { wait ->
            if (wait > 0) delay(wait)
            val state = snapshot()
            when (client.report(state)) {
                ConnectOutcome.Delivered -> {
                    // 只有真的报进去了才更新基准：ok:false 与失败都没在服务端留下痕迹。
                    reportedPositionSec = state.position
                    reportedAtMono = SystemClock.elapsedRealtime()
                    return
                }

                // 不在线不是失败；4xx 重试也没用。两种情况都就此打住。
                ConnectOutcome.Offline, ConnectOutcome.Fatal -> return

                ConnectOutcome.Retryable -> Unit
            }
        }
    }

    /**
     * 实际进度与「按上次上报推算的进度」对不上就补报一次。
     *
     * 时间基准用单调时钟（[SystemClock.elapsedRealtime]）而不是挂钟：
     * 系统校时、睡眠唤醒会让挂钟跳变，那会被误判成「用户拖了进度」。
     */
    private suspend fun detectDrift() {
        /*
         * 投放期间本机播放器是暂停的，`isPlaying` 为 false——照原来的判断
         * 会直接 return，于是投放期间**一次都不补报**，「我的设备」页面上
         * 那台设备的进度就彻底冻住。
         *
         * 投放时改用投送进度做基准：只要设备在放，就按投放的进度对表。
         */
        val casting = castingProgress()
        val castingPlaying = casting?.state == "PLAYING"
        if (!castingPlaying && !playback.state.value.isPlaying) return
        if (reportedAtMono == 0L) return

        val now = SystemClock.elapsedRealtime()
        val actual = casting?.positionSeconds ?: (playback.currentPositionMs() / 1000.0)
        val expected = reportedPositionSec + (now - reportedAtMono) / 1000.0
        if (abs(actual - expected) <= DRIFT_THRESHOLD_SECONDS) return

        // 卡顿时偏差会一直存在，必须冷却，否则补报比原来的周期上报还频繁。
        if (now - lastDriftReportAt < DRIFT_COOLDOWN_MS) return
        lastDriftReportAt = now
        report()
    }

    private fun snapshot(): DeviceState {
        val state = playback.state.value
        /*
         * **投放期间位置要报投送进度，不能报本机播放器。**
         *
         * 投送的设计理念是「歌还在本机播，只是声音去了别处」——所以别的设备
         * （以及「我的设备」页面）看到的进度应该像本机在放一样连续走。
         *
         * 但本机播放器在投放时是 `pause()` 的（否则手机和电视两个不同步的
         * 声源同时响），`currentPositionMs()` 会一直停在按下投放那一刻。
         * 用户实测到的就是「全屏播放页的进度条在动，但『我的设备』页面上
         * 那台设备的进度数字不变」——前者读的是投送进度（带外推），
         * 后者读的是这里上报的值。
         *
         * `lanCasting.aggregate` 已经是「设备上报 + 墙钟外推」的结果，
         * 直接用它。
         */
        val casting = castingProgress()
        return DeviceState(
            track = state.current?.toTrackSummary(),
            /*
             * 投放期间「在放」的判定也要跟着投送走。
             *
             * 本机 `isPlaying` 是 false（暂停着），照实报的话别的设备会显示
             * 「已暂停」，而电视明明在响。
             */
            playing = casting?.let { it.state == "PLAYING" } ?: state.isPlaying,
            // 直接读控制器：state.positionMs 由 400ms 轮询刷新，上报会最多差 400ms。
            position = casting?.positionSeconds ?: (playback.currentPositionMs() / 1000.0),
            duration = casting?.durationSeconds?.takeIf { it > 0 }
                ?: (state.durationMs / 1000.0),
            volume = state.volume.toDouble(),
            quality = quality.value,
            queueLength = state.queue.size,
            // 模式也报上去：遥控端据此显示、并允许远程切换。
            playMode = PlayMode.wireOf(playback.playMode.value),
            // 「谁跟着谁」要让对端看得见：光看两台都在放同一首歌，分不清是同步播放
            // 还是各放各的，被跟随的一方就没法确认对方到底跟上了没有。
            following = _following.value?.deviceId,
        )
    }

    /** 判断「状态是否真的变了」用的几个字段。 */
    private data class Snapshot(
        val playing: Boolean,
        val index: Int,
        val key: String?,
        val queue: Int,
        /**
         * 音量不参与跟随同步（各设备的输出音量各自管），但它要显示在别的设备的
         * 面板上，所以本机一调就得报一次——漏了的话对方看到的永远是旧值。
         */
        val volume: Float,
    )

    /* ------------------------------ 收指令 ------------------------------ */

    private suspend fun handle(event: CommandEvent) {
        /*
         * 队列快照的往返不改变任何播放状态，也不该触发一次全量广播：
         * 一个是要一份列表，一个只是把列表记下来。
         */
        when (event.action) {
            ACTION_QUEUE_STATE -> {
                rememberQueue(event)
                return
            }

            ACTION_QUEUE -> {
                replyQueue(event.from)
                return
            }
        }

        /*
         * 一起听占着席位：本机对遥控**只读**——别人看得到它在放什么，但动不了它。
         *
         * 例外只有两个：
         * - `volume` 调的是这台设备的输出音量，与播放内容无关（协议 7.2），房间里也不冲突；
         * - `unfollow` 是幂等的取消动作，不会和房间抢播放器。
         *
         * 其余指令一律忽略，但仍然补报一次状态：控制端就是靠「上报没变」判断它没生效的。
         * 想操作一起听，请从房间面板发（那条路走服务端广播，两端一起变）。
         */
        if (roomSeat() && event.action !in READ_ONLY_ALLOWED) {
            report()
            return
        }

        when (event.action) {
            // play 可以带队列（等于 transfer），不带就是 resume。
            "play" -> event.transferPayload()?.let(::loadAndPlay) ?: playback.play()

            "pause" -> playback.pause()
            "toggle" -> playback.toggle()
            "next" -> playback.next()
            "prev" -> playback.previous()

            "seek" -> event.decode(SeekPayload.serializer())?.let {
                playback.seekTo((it.position * 1000).toLong())
            }

            // 调的是这台设备的输出音量，与播放内容无关（协议 7.2）。
            "volume" -> event.decode(VolumePayload.serializer())?.let {
                playback.setVolume(it.volume.toFloat())
            }

            /*
             * 播放模式。一起听进行中时本机的模式归房间：这里改的是「用户自己那份」
             * （退房后还给他），界面与播放器仍按房间走——遥控端看到模式没立刻变，
             * 就明白该去房间里改。
             */
            "mode" -> event.decode(ModePayload.serializer())?.mode
                ?.let { id -> PlayMode.fromIdOrNull(id) }
                ?.let { mode -> settings.setPlayMode(mode) }

            "playAt" -> event.decode(QueueIndexPayload.serializer())?.let {
                playback.playAt(it.index)
            }

            "remove" -> event.decode(QueueIndexPayload.serializer())?.let {
                playback.removeAt(it.index)
            }

            "add" -> event.decode(AddTrackPayload.serializer())?.track?.let(playback::addToQueue)

            // 对方要求本机跟随它。发起方（`from`）就是要跟随的对象——
            // 「让谁跟随谁」这个意图没法靠广播推断，只能有人明确要求一次。
            // 注意请求方不因此获得任何持久权限：随时可以自己停掉（unfollow 或本机操作）。
            // 若会构成互指，startFollow 会先请对方停止（与 Web/桌面端一致）。
            "follow" -> if (event.from.isNotEmpty()) startFollow(event.from, nameOf(event.from))

            // 只清理「跟着这个发起方」的那条关系：别人的过期 unfollow 不该误伤当前目标。
            "unfollow" -> if (event.from.isEmpty() || _following.value?.deviceId == event.from) stopFollow()

            "transfer" -> event.transferPayload()?.let(::loadAndPlay)

            "release" -> handOver(event.from)

            // 一起听：让我把房间的席位接过来——声音切到我这台。
            ACTION_TAKE_SEAT -> onTakeSeat()

            else -> return
        }
        /*
         * 先让主线程把刚发出去的动作做完，再补报。
         *
         * 播放器只能从主线程碰，所以上面那些方法都是往主线程投递一下就返回。
         * 不等它们落地就上报的话，报的还是改动之前的状态（进度、音量），
         * 控制端据此判断就会以为指令没生效——而这正是它唯一的送达判据。
         */
        withContext(Dispatchers.Main.immediate) { Unit }
        // 执行完立刻补报：这不只是「让进度刷新得快一点」，控制端就是靠它确认指令送达的。
        report()
    }

    /**
     * 收到 `release`：暂停自己，并把整条队列回传给发起方。
     *
     * 这是整套协议里唯一的往返：发起方只表达「我要接手」，队列得由持有方回传——
     * 它本来就不掌握别人的队列。收件人是 `command.from`，所以发起方漏填自己的
     * `deviceId` 时这一步会静默失败。
     */
    private suspend fun handOver(target: String) {
        playback.pause()
        if (target.isBlank()) return
        client.sendCommand(target, ACTION_TRANSFER, transferPayload())
    }

    /* ------------------------------ 播放列表快照 ------------------------------ */

    /**
     * `queue`：把本机队列回传给请求方（`queueState`）。
     *
     * 只回**看列表需要的那几项**：对方拿它显示与点选，真正播放用的是它自己队列里的那份。
     * 截到 [MAX_QUEUE_SNAPSHOT] 首，免得一条指令超过网关的 512KB 上限。
     */
    private suspend fun replyQueue(target: String) {
        if (target.isBlank()) return
        val state = playback.state.value
        val payload = QueueSnapshotPayload(
            queue = state.queue.take(MAX_QUEUE_SNAPSHOT).map { it.toTrackSummary() },
            index = state.index.coerceAtLeast(0),
        )
        client.sendCommand(
            target,
            ACTION_QUEUE_STATE,
            encode(QueueSnapshotPayload.serializer(), payload),
        )
    }

    /** `queueState`：记下对方那份队列。 */
    private fun rememberQueue(event: CommandEvent) {
        if (event.from.isBlank()) return
        val snapshot = event.decode(QueueSnapshotPayload.serializer()) ?: return
        val entry = RemoteQueue(
            queue = snapshot.queue.take(MAX_QUEUE_SNAPSHOT),
            index = snapshot.index,
            receivedAt = System.currentTimeMillis(),
        )
        _remoteQueues.update { it + (event.from to entry) }
    }

    /** 设备下线后它那份队列缓存就没用了：留着的话，它重新上线时会先闪一屏旧列表。 */
    private fun pruneRemoteQueues(devices: List<DeviceView>) {
        val alive = devices.mapTo(HashSet()) { it.deviceId }
        _remoteQueues.update { queues ->
            if (queues.keys.all { it in alive }) queues else queues.filterKeys { it in alive }
        }
    }

    private fun <T> encode(serializer: SerializationStrategy<T>, value: T): JsonObject =
        json.encodeToJsonElement(serializer, value) as JsonObject

    /**
     * 已经收到过几次对端的 `transfer`（回程）。
     *
     * 「接管」是个往返：本机发 `release`，对方才把队列回传过来。所以该等的确认是
     * **回程到没到**，而不是 `release` 有没有送出去。用计数器比对比队列内容更可靠：
     * 两台设备恰好放同一份队列时，比内容会分不出「接过来了」和「本来就一样」。
     */
    private val transferSeq = AtomicLong()

    private fun loadAndPlay(payload: TransferPayload) {
        // `sources` 缺了就播不出来——接收方要靠 platform + id 去解析播放地址。
        val tracks = payload.queue.filter { it.sources.isNotEmpty() }
        if (tracks.isEmpty()) return
        val index = payload.index.coerceIn(0, tracks.lastIndex)
        // 位置跟着建队列一起给：先 play 再 seek 的话，那个 seek 会落到旧队列上被吞掉。
        // 协议建议：偏移不超过半秒就不必跳，「刚播就跳」的观感更差。
        val startMs = if (payload.position > MIN_SEEK_SECONDS) {
            (payload.position * 1000).toLong()
        } else {
            0L
        }
        // 直接驱动：接管 / 交接是设备之间的事，不该被本机所在的房间拦下来改成「点歌」。
        // 换队列前先结束私人电台：否则续播会继续往被跟随的队列后面追加，
        // 播放模式也还按电台算。Web / 桌面端在 `playTrack` 里做的是同一件事。
        playback.stopRadioOnMain()
        playback.playDirect(tracks, index, startMs)
        // 回程到了：正等着的 [requestTakeOver] 靠它判成功。
        transferSeq.incrementAndGet()
    }

    /* ------------------------------ 界面用的动作 ------------------------------ */

    /**
     * 把本机正在放的整条队列交给 [target]，并暂停自己（协议里的场景 B）。
     *
     * 顺序是「先停、再等、失败回滚」：先停是为了对方接手时不出现两个声音；
     * 等的是对方补报状态（见 [awaitAck]，一到就返回，不睡满）；
     * 没交出去就把本机恢复成原来的播放状态——否则用户会以为已经投过去了。
     */
    suspend fun transferTo(target: String): AckResult {
        /*
         * 本机占着一起听席位时不往外投放：投出去的是房间的歌单和进度，而且这里会让本机暂停——
         * 200 毫秒后房间又会把它叫起来，两端互相拽。房间里换设备只有「转移到本机」一条路。
         */
        if (roomSeat()) return AckResult.Failed
        val state = playback.state.value
        if (state.queue.isEmpty()) return AckResult.Failed

        val before = positionAtOf(target)
        val wasPlaying = playback.state.value.isPlaying
        return when (client.sendCommand(target, ACTION_TRANSFER, transferPayload())) {
            ConnectOutcome.Delivered -> {
                /*
                 * 先停下再等确认：让对方接手时本机继续出声，就是两个声音叠在一起。
                 * 但没交出去必须回滚——停在那里会让用户以为「已经投过去了」，
                 * 实际是一片安静，还得自己去按播放。
                 */
                playback.pause()
                val result = awaitAck(target, before)
                if (result == AckResult.NoResponse && wasPlaying) playback.play()
                result
            }

            ConnectOutcome.Offline -> AckResult.Offline
            ConnectOutcome.Fatal, ConnectOutcome.Retryable -> AckResult.Failed
        }
    }

    /**
     * 把**这一首歌**交给 [target] 播放，本机的队列不动。
     *
     * 与 [transferTo] 的差别只在「搬什么」：
     *
     * - [transferTo] 交的是**整条队列**连同播到哪 —— 用户是「换台设备接着听」，
     *   交完两边是同一份歌单；
     * - 这里只交**一首**，对方放完就停，本机队列、播放模式、进度全都原封不动。
     *
     * 场景是「这首歌我想让它在那台设备上放」：不打算换设备接着听，只是让另一个
     * 房间出声（曲目菜单里的「投送到设备」）。所以本机要暂停 —— 两处同时响是最
     * 糟的体验；但失败必须回滚，否则用户看到的是「投送成功」的提示、实际一片安静。
     *
     * 协议上就是一条 `transfer`，只是 `queue` 里只有一首、`position` 为 0。
     * 接收端走的是同一条 `loadAndPlay`，不需要任何新指令 —— 老客户端也能收。
     */
    suspend fun castTrackTo(target: String, track: UnifiedTrack): AckResult {
        /*
         * 一起听占着席位时不往外投，和 [transferTo] 同一道闸：房间的队列与进度由
         * 服务端说了算，本机把一首歌丢出去，下一拍房间又会把播放器拽回房间那一首，
         * 两端互相拽。
         */
        if (roomSeat()) return AckResult.Failed
        if (target.isBlank() || target == client.deviceId) return AckResult.Failed
        /*
         * 没有取流坐标的歌投过去对方也放不出来。
         *
         * 协议只传 `platform` + `id`，音频永远由出声那台自己取。少了这两样，
         * 接收端 `loadAndPlay` 会把它过滤掉、整条队列变空，然后**什么都不做**——
         * 用户这边只会看到一次 3.5 秒的超时。与其让它静默失败，不如当场拒绝。
         */
        if (track.sources.none { it.platform.isKnown && it.id.isNotBlank() }) {
            return AckResult.Failed
        }

        /*
         * 对方正在跟随本机的话，先让它别再跟了。
         *
         * 跟随是**它在追本机的状态**：本机把一首歌投过去，它照做了，但下一轮漂移
         * 检查发现「我和本机放的不是同一首」，又把自己拽回本机那首 —— 用户看到的
         * 正是「投送了，但它跳回去了」。协议里没有「踢掉跟随者」的专用指令，
         * 走的是给对方发 `unfollow`（同 [requestUnfollow]）。
         *
         * 不等确认：紧跟其后的就是 `transfer`，两条指令按序到它那边即可；
         * 等一个送达确认会让投送多花一整个往返（最坏 3.5 秒）。
         */
        val followsMe = client.devices.value
            .firstOrNull { it.deviceId == target }
            ?.state?.following == client.deviceId
        if (followsMe) client.sendCommand(target, ACTION_UNFOLLOW)

        val before = positionAtOf(target)
        val wasPlaying = playback.state.value.isPlaying
        val payload = json.encodeToJsonElement(
            TransferPayload.serializer(),
            // `playing = true`：只交一首时，对方必须知道「交过来是要播的」。
            TransferPayload(queue = listOf(track), index = 0, position = 0.0, playing = true),
        ) as JsonObject
        return when (client.sendCommand(target, ACTION_TRANSFER, payload)) {
            ConnectOutcome.Delivered -> {
                // 先停下再等确认：对方接手时本机还在出声，就是两个声音叠在一起。
                playback.pause()
                val result = awaitAck(target, before)
                // 没送到要回滚：停在那里会让用户以为「已经投过去了」。
                if (result == AckResult.NoResponse && wasPlaying) playback.play()
                result
            }

            ConnectOutcome.Offline -> AckResult.Offline
            ConnectOutcome.Fatal, ConnectOutcome.Retryable -> AckResult.Failed
        }
    }

    /**
     * 请 [target] 把它的播放交给我（协议里的场景 A）。
     *
     * 我们只表达意图：对方收到 `release` 后会暂停自己，再以 `transfer` 把队列回传过来，
     * 那时本机才真正开始播。
     *
     * **不做送达确认**：这是个往返，确认应该看回程的 `transfer` 有没有到，
     * 在 `release` 之后就下结论是错的。
     */
    suspend fun requestTakeOver(target: String): AckResult {
        // 同 [transferTo]：占着席位时不搬别的设备的队列进来，那会把房间的队列顶掉。
        if (roomSeat()) return AckResult.Failed
        // 记下回程计数：`release` 送出去只是「请了」，队列回来才算数。
        val seen = transferSeq.get()
        return when (client.sendCommand(target, ACTION_RELEASE)) {
            ConnectOutcome.Delivered -> {
                val arrived = withTimeoutOrNull(TAKE_OVER_TIMEOUT_MS) {
                    while (transferSeq.get() <= seen) delay(TAKE_OVER_POLL_MS)
                    true
                } ?: false
                if (arrived) AckResult.Delivered else AckResult.NoResponse
            }

            ConnectOutcome.Offline -> AckResult.Offline
            ConnectOutcome.Fatal, ConnectOutcome.Retryable -> AckResult.Failed
        }
    }

    /**
     * 发一条指令，**不等送达确认**。
     *
     * 拖进度、拖音量都是连续操作：每次都等 3~5 秒的确认会让手感彻底没法用。
     * 这类指令本来就是「尽力而为」——下一轮 `devices` 事件会把结果告诉我们。
     */
    suspend fun send(target: String, action: String, payload: JsonObject? = null): ConnectOutcome =
        client.sendCommand(target, action, payload)

    /**
     * 让 [target] 把一起听的席位接过去（设备面板上的「让声音切到这台」）。
     *
     * 只是**通知**：它收到后会自己 `join` 接席位，再由房间队列接管它的播放器。
     * 所以这里只能告诉你「指令送到了没」，真正的反馈是它随后开始播房间的歌。
     */
    suspend fun takeSeat(target: String): ConnectOutcome =
        client.sendCommand(target, ACTION_TAKE_SEAT)

    /* ------------------------------ 遥控模式与播放列表 ------------------------------ */

    /** 要一份对方的播放列表快照（`queue` → 对方回 `queueState`）。 */
    suspend fun requestQueue(target: String): ConnectOutcome =
        client.sendCommand(target, ACTION_QUEUE)

    /** 切换对方的播放模式。 */
    suspend fun remoteMode(target: String, mode: PlayMode): ConnectOutcome =
        client.sendCommand(
            target,
            ACTION_MODE,
            encode(ModePayload.serializer(), ModePayload(PlayMode.wireOf(mode))),
        )

    /** 播放对方队列里的第 [index] 首。*/
    suspend fun remotePlayAt(target: String, index: Int): ConnectOutcome =
        client.sendCommand(
            target,
            ACTION_PLAY_AT,
            encode(QueueIndexPayload.serializer(), QueueIndexPayload(index)),
        )

    /** 从对方队列里移除第 [index] 首。*/
    suspend fun remoteRemoveAt(target: String, index: Int): ConnectOutcome =
        client.sendCommand(
            target,
            ACTION_REMOVE,
            encode(QueueIndexPayload.serializer(), QueueIndexPayload(index)),
        )

    /** 往对方队列末尾追加一首（对方已有同一 `key` 时会拒绝，由它自己提示）。 */
    suspend fun remoteAddTrack(target: String, track: UnifiedTrack): ConnectOutcome =
        client.sendCommand(
            target,
            ACTION_ADD,
            encode(AddTrackPayload.serializer(), AddTrackPayload(track)),
        )

    /** 简单遥控：暂停、继续、下一首、上一首这类不需要 payload 的动作，发完做送达确认。 */
    suspend fun remote(target: String, action: String): AckResult {
        // 房间里不新开跟随（"让它跟随我"）：跟随与房间互斥，见 [startFollow]。
        if (roomSeat() && action == "follow") return AckResult.Failed
        val before = positionAtOf(target)
        return when (client.sendCommand(target, action)) {
            ConnectOutcome.Delivered -> awaitAck(target, before)
            ConnectOutcome.Offline -> AckResult.Offline
            ConnectOutcome.Fatal, ConnectOutcome.Retryable -> AckResult.Failed
        }
    }

    /**
     * 送达确认（协议 7.4）。
     *
     * 网关返回 `ok: true` 只代表「已经写进那条连接」，不代表对方还在——网络中断的设备
     * 仍然挂在列表里（TCP 要过一会儿才发现）。判据是现成的：对方执行完指令会**立即补报状态**，
     * 所以看它的 `positionAt` 有没有往前走。
     *
     * **轮询而不是定时睡满**：局域网里对方通常一百毫秒内就补报了，固定睡满 [ACK_WAIT_MS]
     * 只会让「已经成功了」这个结论凭空晚三秒才说出口。这里每 [ACK_POLL_MS] 查一次，
     * 一到就返回；睡满才叫没响应。
     */
    private suspend fun awaitAck(target: String, before: Long?): AckResult {
        var gone = false
        val acked = withTimeoutOrNull(ACK_WAIT_MS) {
            var ok = false
            while (true) {
                val device = client.devices.value.firstOrNull { it.deviceId == target }
                if (device == null) {
                    // 等它的时候从列表里消失了：是真下线，不用再耗到超时。
                    gone = true
                    break
                }
                val after = device.state?.positionAt
                // 目标本来就空闲（没有上报过状态）：现在有状态了，就是它执行并补报过。
                // 早先这里要求 before != null，给一台空设备投放必然被判成「没响应」。
                if (after != null && (before == null || after > before)) {
                    ok = true
                    break
                }
                delay(ACK_POLL_MS)
            }
            ok
        }
        return when {
            acked == true -> AckResult.Delivered
            gone -> AckResult.Offline
            else -> AckResult.NoResponse
        }
    }

    private fun positionAtOf(deviceId: String): Long? =
        client.devices.value.firstOrNull { it.deviceId == deviceId }?.state?.positionAt

    /* ------------------------------ 跟随播放 ------------------------------ */

    /**
     * 开始跟随。协议 7.5：不需要任何新协议，目标的状态本来就通过 `devices` 事件广播过来。
     */
    fun startFollow(deviceId: String, name: String) {
        /*
         * 房间与跟随是互斥的：本机占着席位时放的是房间的歌，再跟一台设备就是两套镜像
         * 同时驱动同一个播放器（入房时已经停过一次跟随，这里堵的是事后重新点的那一下）。
         */
        if (roomSeat()) return
        // 与 Web/桌面端一致：目标自己也在跟别人时直接跟到链尾，少一跳镜像。
        val sourceId = resolveFollowSource(deviceId)
        if (sourceId == client.deviceId) return
        /*
         * 防循环：源头正在跟随本机的话，先请它停止。双向互跟没有权威，
         * 两边只会用速率互相拖拽，永远稳不下来。
         */
        val source = client.devices.value.firstOrNull { it.deviceId == sourceId }
        if (source?.state?.following == client.deviceId) {
            scope.launch { remote(sourceId, "unfollow") }
        }
        val sourceName = if (sourceId == deviceId) name else source?.name ?: name
        synchronized(followLock) {
            followMissingSinceMono = 0L
            followAnchor = null
            lastFollowSeekAtMono = 0L
            switchingTo = null
            // 刚开始跟随也是一次「起播」：本地可能还在半路，给一段更紧的对齐窗口。
            settleUntilMono = SystemClock.elapsedRealtime() + FOLLOW_SETTLE_MS
            settleSeeks = 0
            _following.value = FollowTarget(sourceId, sourceName)
            // 先把时钟校准起来、再钉锚点：第一个节拍就可能用到目标进度。
            updateFollowAnchor(client.devices.value)
            // 立刻对一次账，不用干等下一个 devices 事件。
            syncFollowLocked(client.devices.value)
        }
        scope.launch { client.calibrateClock() }
    }

    /**
     * 目标自己也在跟随别人时，把目标挪到链尾的源头。
     *
     * 与 Web/桌面端的 `resolveFollowSource` 同一套规则：链尾找不到、或已经绕回圈里，
     * 就停在当前这台。跟着「正在跟随别人」的设备播放会多一跳镜像，误差逐级叠加。
     *
     * 成环时停在**最初请求的那台**（`id`）：停在环上前一台的话，下一个节拍会从新的
     * 当前设备再算一遍而得到另一个答案，目标会在环上来回跳，并持续触发上报。
     */
    private fun resolveFollowSource(
        id: String,
        devices: List<DeviceView> = client.devices.value,
    ): String {
        if (id == client.deviceId) return id
        val seen = mutableSetOf(client.deviceId, id)
        var current = id
        while (true) {
            val next = devices.firstOrNull { it.deviceId == current }?.state?.following
                ?: return current
            if (next in seen) return id
            if (devices.none { it.deviceId == next }) return current
            seen += next
            current = next
        }
    }

    /**
     * 请**另一台**设备停止跟随本机（对齐桌面端 `stopFollower(id)`）。
     *
     * 协议里没有「踢掉跟随者」的专用指令，走的是给对方发 `unfollow`——
     * 对方收到后自己清掉跟随状态，效果和它自己点「停止跟随」一样。
     * `ConnectSync` 防循环时用的也是这条路径（见 `startFollow` 里那段）。
     *
     * 只在「我在被别人跟随」时有意义：`followers` 非空时界面才给这个入口。
     */
    suspend fun requestUnfollow(deviceId: String): AckResult =
        runCatching { remote(deviceId, "unfollow") }.getOrDefault(AckResult.Offline)

    fun stopFollow() {
        if (_following.value == null) return
        synchronized(followLock) {
            followMissingSinceMono = 0L
            followAnchor = null
            lastFollowSeekAtMono = 0L
            switchingTo = null
            settleUntilMono = 0L
            settleSeeks = 0
            _following.value = null
        }
        // 收尾：留着调速会得到一个「莫名快慢几个百分点」的播放器。
        playback.resetPlaybackSpeed()
    }

    /** 设备名只用于展示；列表里查不到（比如刚下线）就给个通用说法。 */
    private fun nameOf(deviceId: String): String =
        client.devices.value
            .firstOrNull { it.deviceId == deviceId }
            ?.name
            ?.takeIf { it.isNotBlank() }
            ?: "另一台设备"

    /**
     * 收到广播时给跟随目标钉一个锚点。
     *
     * 之后的本地节拍用 `锚点位置 + 单调流逝时间` 推进，而不是每次都用挂钟重算。
     */
    private fun updateFollowAnchor(devices: List<DeviceView>) {
        synchronized(followLock) { updateFollowAnchorLocked(devices) }
    }

    private fun updateFollowAnchorLocked(devices: List<DeviceView>) {
        val targetId = _following.value?.deviceId
        if (targetId == null) {
            followAnchor = null
            return
        }
        val state = devices.firstOrNull { it.deviceId == targetId }?.state
        val track = state?.track
        if (state == null || track == null) {
            followAnchor = null
            return
        }

        val at = SystemClock.elapsedRealtime()
        val base = if (state.playing) {
            val positionAt = state.positionAt ?: client.serverTimeNow
            state.position + ((client.serverTimeNow - positionAt) / 1000.0).coerceAtLeast(0.0)
        } else {
            state.position
        }
        val position = if (state.duration > 0) base.coerceAtMost(state.duration) else base
        followAnchor = FollowAnchor(
            deviceId = targetId,
            trackKey = track.key,
            positionMs = position.coerceAtLeast(0.0) * 1000.0,
            atMono = at,
            playing = state.playing,
            durationSec = state.duration,
        )
    }

    /** 目标此刻的进度（毫秒）：从锚点按单调时钟推进；没有锚点时退回逐次推算。 */
    private fun followPositionMs(state: DeviceState, trackKey: String): Long {
        val anchor = followAnchor
        if (anchor != null &&
            anchor.trackKey == trackKey &&
            anchor.deviceId == _following.value?.deviceId
        ) {
            val advanced = if (anchor.playing) {
                anchor.positionMs + (SystemClock.elapsedRealtime() - anchor.atMono)
            } else {
                anchor.positionMs
            }
            val limit = anchor.durationSec * 1000.0
            val clamped = if (limit > 0) advanced.coerceAtMost(limit) else advanced
            return clamped.coerceAtLeast(0.0).toLong()
        }
        return livePositionMs(state)
    }

    /**
     * 把本机对齐到跟随目标。
     *
     * 做成**单向镜像**：本机的传输控制不转发给对方（协议也是这么建议的）。这样不必去拦
     * 播放条上的每个按钮，用户想自己控制时先停止跟随即可，语义清楚。
     */
    private fun syncFollow(devices: List<DeviceView>) {
        synchronized(followLock) { syncFollowLocked(devices) }
    }

    private fun syncFollowLocked(devices: List<DeviceView>) {
        val requested = _following.value ?: return
        /*
         * 目标自己也在跟随别人时，跟着它只是多一跳镜像。Web / 桌面端每个节拍都会顺着
         * `following` 链重定源头，这里保持一致：源头中途换了人也能自动跟上。
         */
        val targetId = resolveFollowSource(requested.deviceId, devices)
        if (targetId != requested.deviceId) {
            _following.value = FollowTarget(
                targetId,
                devices.firstOrNull { it.deviceId == targetId }?.name ?: requested.name,
            )
        }
        val device = devices.firstOrNull { it.deviceId == targetId }
        if (device == null) {
            /*
             * 目标不在列表里：先别急着收手。
             *
             * 设备重连时会在列表里缺席一小会儿（旧连接被摘除、新连接还没入册），
             * 一帧看不见就清掉 following 的话，一次毫秒级的中断就能把同步永久打断，
             * 而且对方回来也不会自动恢复。先记下缺席起点，交给宽限期去判
             * （见 [expireFollowIfTargetGone]）——确实下线了才收手。
             */
            if (followMissingSinceMono == 0L) {
                followMissingSinceMono = SystemClock.elapsedRealtime()
            }
            return
        }
        followMissingSinceMono = 0L

        val state = device.state ?: return
        val summary = state.track ?: return
        val local = playback.state.value
        val now = SystemClock.elapsedRealtime()

        // 装载是异步的：同一首还在装载时别让 250ms 节拍重复触发；超时则允许重试。
        if (switchingTo != null && now - switchingAtMono > FOLLOW_SWITCH_TIMEOUT_MS) {
            switchingTo = null
        }

        if (local.current?.key != summary.key) {
            if (switchingTo == summary.key) return
            // 曲目不同：用 `sources` 重建它正放着的那首，并从同一个进度起播。
            // 重建不出来（对方没带 sources）只能不动——这正是协议要求 sources 的原因。
            val rebuilt = summary.toUnifiedTrack() ?: return
            switchingTo = summary.key
            switchingAtMono = now
            // 跟随是**单向镜像**，本身就是"把队列装进播放器"，走直接通道。
            // 起播位置必须跟着 setMediaItems 一起给出（见 playDirect 的注释）。
            // 与 Web / 桌面端一致：换队列前先结束私人电台，别让续播往跟随队列后面追加。
            playback.stopRadioOnMain()
            val startAt = followPositionMs(state, summary.key)
            playback.playDirect(listOf(rebuilt), 0, startAt)
            if (!state.playing) playback.pause()
            playback.resetPlaybackSpeed()
            // 起播残差常落在 120~800ms：开一段稳定窗口，按实测偏差补 seek。
            settleUntilMono = now + FOLLOW_SETTLE_MS
            // 与 Web / 桌面端一致：起播位置几乎是 0 时不算一次 seek，也不占冷却时间。
            if (startAt > 500) {
                settleSeeks = 1
                lastFollowSeekAtMono = now
            } else {
                settleSeeks = 0
                lastFollowSeekAtMono = 0L
            }
            return
        }
        switchingTo = null

        // 同一首：先对齐播放态。
        if (state.playing != local.isPlaying) {
            if (state.playing) playback.play() else playback.pause()
        }

        /*
         * 再看进度，按代价从低到高分三段（协议 7.5「把偏差压到最小」）：
         *
         * - 大偏差：seek 过去，并复位速率——跳完就是准的；
         * - 小偏差：比例速率微调，每秒追回一点，听感上几乎察觉不到；
         * - 够准（死区）：速率复位。
         *
         * 速率每个节拍按当前偏差重算，偏差一缩修正量就跟着缩，不会像固定 ±5%
         * 那样追过头、来回摆。
         */
        val targetPositionMs = followPositionMs(state, summary.key)
        // 直接读控制器：state.positionMs 是 400ms 轮询出来的，用它算偏差会慢半拍。
        val drift = playback.currentPositionMs() - targetPositionMs
        val absDrift = abs(drift)
        val settling = now < settleUntilMono

        val seekThreshold =
            if (settling) FOLLOW_SETTLE_SEEK_MS else FOLLOW_SEEK_THRESHOLD_MS
        val cooldown =
            if (settling) FOLLOW_SETTLE_COOLDOWN_MS else FOLLOW_SEEK_COOLDOWN_MS

        // seek 刚下发时 currentTime 还是旧值，冷却期内别再动手，否则会连续 seek。
        if (now - lastFollowSeekAtMono < cooldown) {
            playback.resetPlaybackSpeed()
            return
        }

        when {
            absDrift > seekThreshold -> {
                // 稳定窗口内必须等本地真正出声：装载 / 缓冲期间 seek 会被吞掉或打断起播。
                if (settling && state.playing && !local.isPlaying) {
                    playback.resetPlaybackSpeed()
                    return
                }
                // 次数用完就先收手，避免缓冲不完成时在窗口里反复 seek。
                if (settling && settleSeeks >= FOLLOW_SETTLE_SEEK_LIMIT) {
                    playback.resetPlaybackSpeed()
                    return
                }
                playback.resetPlaybackSpeed()
                playback.seekTo(targetPositionMs)
                lastFollowSeekAtMono = now
                if (settling) settleSeeks += 1
            }

            state.playing && absDrift > FOLLOW_DEADBAND_MS -> {
                val adjust = (drift / 1000.0 * FOLLOW_TRIM_GAIN)
                    .coerceIn(-FOLLOW_TRIM_MAX.toDouble(), FOLLOW_TRIM_MAX.toDouble())
                playback.setPlaybackSpeed((1.0 - adjust).toFloat())
            }

            else -> playback.resetPlaybackSpeed()
        }
    }

    /**
     * 目标缺席太久就真的收手。
     *
     * 由每秒的本地定时器兜底（见 [init]）：目标彻底下线之后不再有任何广播，
     * 只靠 `devices` 事件驱动是等不到第二次判定的。
     */
    private fun expireFollowIfTargetGone() {
        if (_following.value == null || followMissingSinceMono == 0L) return
        if (SystemClock.elapsedRealtime() - followMissingSinceMono < FOLLOW_GRACE_MS) return

        followMissingSinceMono = 0L
        synchronized(followLock) {
            // 确实下线了：镜像一个不在的东西没有意义。
            _following.value = null
            followAnchor = null
            lastFollowSeekAtMono = 0L
            switchingTo = null
            settleUntilMono = 0L
            settleSeeks = 0
        }
        // 收尾：留着调速会得到一个「莫名快慢几个百分点」的播放器。
        playback.resetPlaybackSpeed()
    }

    /**
     * 目标设备**此刻**的进度（毫秒）。
     *
     * 收到的是「上报那一刻」的值，播放中要往前推；并且必须**掐上界**——没有周期上报之后，
     * 上一次上报可能已经过去很久，播完那一刻会越过曲长。
     *
     * 时间基准用服务端时间（`positionAt` 也是服务端盖的），不是本机挂钟：两台机器的时钟
     * 差多少，推算就整体偏多少，而且永远不自愈。偏移量来自每次广播带的 `serverNow`。
     */
    private fun livePositionMs(state: DeviceState): Long {
        val serverNow = client.serverTimeNow
        val advanced = if (state.playing) {
            val elapsed = (serverNow - (state.positionAt ?: serverNow)) / 1000.0
            state.position + elapsed
        } else {
            state.position
        }
        val clamped = if (state.duration > 0) advanced.coerceAtMost(state.duration) else advanced
        return (clamped.coerceAtLeast(0.0) * 1000).toLong()
    }

    private fun transferPayload(): JsonObject {
        val state = playback.state.value
        val payload = TransferPayload(
            queue = state.queue,
            index = state.index.coerceAtLeast(0),
            position = state.positionMs / 1000.0,
        )
        return json.encodeToJsonElement(TransferPayload.serializer(), payload) as JsonObject
    }

    private fun <T> CommandEvent.decode(
        deserializer: kotlinx.serialization.DeserializationStrategy<T>,
    ): T? = runCatching {
        payload?.let { json.decodeFromJsonElement(deserializer, it as JsonElement) }
    }.getOrNull()

    private fun CommandEvent.transferPayload(): TransferPayload? = decode(TransferPayload.serializer())

    private companion object {
        /** 首次 + 两次退避，与协议建议的「0.8s、2.4s，共 2~3 次」一致。 */
        val RETRY_DELAYS_MS = listOf(0L, 800L, 2400L)

        const val CHANGE_DEBOUNCE_MS = 300L
        const val DRIFT_CHECK_INTERVAL_MS = 1_000L
        const val DRIFT_THRESHOLD_SECONDS = 1.5
        const val DRIFT_COOLDOWN_MS = 5_000L
        /** 等对方补报状态的上限：到点还没动静就算没响应。 */
        const val ACK_WAIT_MS = 3_500L

        /** 等补报时的查询间隔。只是读一个本地列表，代价可以忽略。 */
        const val ACK_POLL_MS = 80L

        /** 等「接管」的回程（对方把队列 `transfer` 回来）最长多久。 */
        const val TAKE_OVER_TIMEOUT_MS = 5_000L

        /** 等回程时的轮询间隔：只是查一个计数，便宜。 */
        const val TAKE_OVER_POLL_MS = 100L
        const val MIN_SEEK_SECONDS = 0.5

        /** 跟随的进度偏差超过它就直接 seek（协议 7.5 的三段式）。 */
        const val FOLLOW_SEEK_THRESHOLD_MS = 800L

        /** 死区：低于它就说明已经对齐了。独立缓冲/解码的稳态误差常在 ±100~300ms，太窄会来回微调。 */
        const val FOLLOW_DEADBAND_MS = 120L

        /** 比例系数：偏差（秒）× 0.5 得到速率修正量，再截到 ±5%。 */
        const val FOLLOW_TRIM_GAIN = 0.5

        /** 速率修正量的上限：±5%，听感上几乎察觉不到。 */
        const val FOLLOW_TRIM_MAX = 0.05f

        /** seek 之后的冷却：跳转与 currentTime 更新都有延迟，防 seek 风暴。 */
        const val FOLLOW_SEEK_COOLDOWN_MS = 1_800L

        /**
         * 换曲 / 刚开始跟随后的起播稳定窗口。
         *
         * 起播要解析地址、等缓冲，目标在这段时间里已经往前走了一段；残差常落在
         * 120ms~800ms 之间，正常规则只会用 5% 速率慢慢追，要十几秒才对齐。窗口内
         * 改用更小的 seek 阈值和更短的冷却，按实测偏差补 seek（必须等本地真正出声）。
         */
        const val FOLLOW_SETTLE_MS = 3_000L
        const val FOLLOW_SETTLE_SEEK_MS = 200L
        const val FOLLOW_SETTLE_COOLDOWN_MS = 500L

        /** 窗口内最多补几次 seek，防止缓冲迟迟不完成时反复 seek。 */
        const val FOLLOW_SETTLE_SEEK_LIMIT = 5

        /** 本地节拍间隔：广播是稀疏的，两次广播之间目标仍在走。 */
        const val FOLLOW_TICK_MS = 250L

        /** 换曲装载的超时：超过它还没装好就允许重试。 */
        const val FOLLOW_SWITCH_TIMEOUT_MS = 3_000L

        /** 跟随期间重新对时的间隔，抵消晶振漂移。 */
        const val CLOCK_REFRESH_MS = 60_000L

        /**
         * 目标在列表里缺席多久才认定它真的下线。
         *
         * 设备重连时会在列表里缺席一小会儿，那段时间不该被当成「目标下线」：
         * 它一回来就该自动接着同步，而不是让用户重新点一次「跟随」。
         */
        const val FOLLOW_GRACE_MS = 15_000L
        const val ACTION_TRANSFER = "transfer"
        const val ACTION_RELEASE = "release"
        const val ACTION_UNFOLLOW = "unfollow"

        /** 一起听：请目标设备接走房间席位（声音切到它）。 */
        const val ACTION_TAKE_SEAT = "takeSeat"
        const val ACTION_MODE = "mode"
        const val ACTION_PLAY_AT = "playAt"
        const val ACTION_REMOVE = "remove"
        const val ACTION_ADD = "add"
        const val ACTION_QUEUE = "queue"
        const val ACTION_QUEUE_STATE = "queueState"

        /** 队列快照最多回传这么多首：网关对指令 payload 有 512KB 上限（协议 7.6）。 */
        const val MAX_QUEUE_SNAPSHOT = 200

        /**
         * 占着一起听席位时**仍然接受**的遥控。
         *
         * 只有「调这台设备的输出音量」和「取消跟随」——两者都不碰播放内容，
         * 也就不会和房间的镜像打架。
         */
        val READ_ONLY_ALLOWED = setOf("volume", "unfollow")
    }
}

/** 一条遥控指令的送达结果（协议 7.4）。 */
enum class AckResult {
    /** 对方执行了，而且状态确实更新了。 */
    Delivered,

    /** 对方可能已经离线：不在设备列表里，或者发送时就不在线。 */
    Offline,

    /** 发出去了，但对方迟迟没更新状态——可能没响应。 */
    NoResponse,

    /** 我们这边就没发成功（网络问题），可以重试。 */
    Failed,
}
