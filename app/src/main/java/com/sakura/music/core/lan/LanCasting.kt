package com.sakura.music.core.lan

import android.content.Context
import com.sakura.music.core.lan.dlna.DlnaDiscovery
import com.sakura.music.core.lan.dlna.DlnaTarget
import com.sakura.music.core.lan.miplay.MiPlayControl
import com.sakura.music.core.lan.miplay.MiPlayDiscovery
import com.sakura.music.core.lan.miplay.MiPlayMdns
import com.sakura.music.core.lan.miplay.MiPlayTarget
import com.sakura.music.core.player.PlaybackCenter
import com.sakura.music.core.player.PlayRequest
import com.sakura.music.core.player.PlaybackRoute
import com.sakura.music.core.player.PlaybackRouteTracker
import androidx.media3.datasource.DataSource
import com.sakura.music.data.model.Platform
import com.sakura.music.data.model.Quality
import com.sakura.music.data.model.UnifiedTrack
import com.sakura.music.data.prefs.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import android.util.Log
import com.sakura.music.core.player.LyricLine
import com.sakura.music.data.prefs.PlayMode
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap

/**
 * 局域网投放的总控。
 *
 * 桌面端那一套（`sakura-desktop/src/main/lan/`）在安卓上的等价物：发现设备 → 把 CDN
 * 直链交给设备 → 轮询状态 → 播完自动切下一首 → 退出投放。
 *
 * 与「同账号设备」（`data/connect`）是两套东西，故意分开：
 *
 * - `connect` 里的设备是**跑着 Sakura 的客户端**，靠网关 SSE 同步，支持跟随、队列转移；
 * - 这里的设备是**局域网里的哑渲染器**（电视、音箱、妙播设备），网关根本不知道它们
 *   存在。投过去之后只有「放 / 停 / 进度 / 音量」，没有队列，也没法让它跟随。
 *
 * 混在一起会污染「跟随」「一起听席位」的判断（它们默认对端也跑着 Sakura），
 * 所以 UI 上并排展示、状态上各管各的。
 */
class LanCasting(
    private val context: Context,
    private val playable: LanPlayable,
    private val playbackCenter: PlaybackCenter,
    private val settings: SettingsStore,
    /**
     * 局域网设备专用的 HTTP client（不带会话 Cookie）。
     *
     * 由容器注入而不是每台设备自己 new 一个：OkHttp 的连接池和线程池都挂在实例上，
     * 一个设备一份的话，扫到 10 台电视就是 10 套线程池——这在手机上直接是内存问题。
     */
    private val httpClient: OkHttpClient,
    /**
     * 角标上报：投送时把**实际取流路线**写回去。
     *
     * 默认空实现，让单元测试和不需要角标的地方能直接构造。
     *
     * 为什么必须由投送方上报：投送走的不是本机播放器那条路（妙播是手机下载
     * 整首再编码、DLNA 是电视自己取流），`PlaybackRouteTracker` 自己看不到，
     * 角标会冻在投放开始前那一刻——实测就是「投放中一直 CDN，退出后变缓存」。
     * 详见 [PlaybackRouteTracker.reportCastRoute]。
     */
    private val routeTracker: PlaybackRouteTracker? = null,
    /**
     * 播放器的取流工厂：妙播投送时优先从这里取字节（缓存命中就零流量）。
     *
     * null 表示缓存被关掉，妙播退回自己联网下载。
     *
     * 传 `playbackDataSourceFactory` 而不是自己拼：它已经串好了
     * `CacheDataSource → SakuraDataSource`（未命中自动回源）、缓存键
     * `平台:ID:音质`、以及「仅 Wi-Fi」约束——妙播复用同一套，
     * 本机播过的歌投送时就不必再下一遍。
     */
    private val cacheReader: DataSource.Factory? = null,
    /**
     * 这首歌在播放器缓存里是不是**整首**都有（判「投送到底联没联网」）。
     *
     * null 表示拿不到缓存信息，妙播会一律按「联网」算——宁可标 CDN，
     * 也不能把刚下的歌标成缓存。
     */
    private val isFullyCached: ((cacheKey: String) -> Boolean)? = null,
    /** 投送音质；拼缓存键要用它，和本机播放一致才命中同一份缓存。 */
    private val castQuality: () -> Quality = { Quality.Default },
    private val scope: CoroutineScope,
) {

    /** 轮询间隔：局域网里一次 GetPositionInfo 只有几百字节，1.5 秒足够跟上遥控器。 */
    private val pollMs = 1_500L
    /** 设备没有响应时，连续失败这么多次就停止轮询，别一直骚扰它。 */
    private val maxFailures = 5

    /**
     * 换歌时等歌词就绪的上限。
     *
     * 歌词是异步请求的，而妙播的 `mLrc` 只随 `SET_MEDIA_INFO` 发一次
     * （后面不补推）。不等就会推一份空歌词出去，电视上永远没有歌词。
     *
     * 但不能等太久：歌词接口慢或挂了也要让声音先出来。800ms 够覆盖正常
     * 的接口往返（局域网 + 网关缓存通常 100~300ms），超时就照常投送。
     */
    private val lyricWaitMs = 800L
    private val evidence = LanEvidenceBook()

    /**
     * 常驻发现监听（DLNA 的 SSDP NOTIFY、妙播的 mDNS 广播）。
     *
     * ## 为什么需要常驻
     *
     * 主动扫描是「问一次、等几秒、收工」。设备如果在那之后才开机，或者在
     * 扫描窗口之后才应答，用户就必须再点一次刷新——而桌面端不是这样的：
     * `manager.startWatching()` / `watchMiPlayServices()` 一直挂着，
     * 设备一上线就出现在列表里。
     *
     * 两个 watcher 各自独立，任一协议关掉就只停那一个。
     */
    private var dlnaWatcher: AutoCloseable? = null
    private var miplayWatcher: AutoCloseable? = null

    /** 已经通过 watcher 报上来的 DLNA 设备 USN，用来去重（周期通告会重复报）。 */
    private val watchedDlna = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** 每个协议一套开关。没有独立的总闸——全关就是彻底停用。 */
    private val _dlnaEnabled = MutableStateFlow(false)
    private val _miplayEnabled = MutableStateFlow(false)

    val dlnaEnabled: StateFlow<Boolean> = _dlnaEnabled.asStateFlow()
    val miplayEnabled: StateFlow<Boolean> = _miplayEnabled.asStateFlow()

    private val _devices = MutableStateFlow<List<LanDevice>>(emptyList())
    val devices: StateFlow<List<LanDevice>> = _devices.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _scanned = MutableStateFlow(false)
    val scanned: StateFlow<Boolean> = _scanned.asStateFlow()

    /**
     * 协议层的错误（端口被占用、组播被拦……）。
     *
     * 与「没扫到设备」是两回事：这个非空说明监听根本没起来，空列表不代表局域网里没有设备。
     */
    private val _error = MutableStateFlow("")
    val error: StateFlow<String> = _error.asStateFlow()

    /** 正在投放的目标设备 id 列表（空 = 没在投）。顺序有意义：第一个是「主设备」。 */
    private val _activeIds = MutableStateFlow<List<String>>(emptyList())
    val activeIds: StateFlow<List<String>> = _activeIds.asStateFlow()

    /**
     * 已经断开（轮询连续失败被摘掉）的设备 id。和「播完」分开记。
     *
     * 界面上要能区分「没投过」和「投了但掉了」：后者再点投放大概率还是掉，
     * 用户需要知道该去看一眼电视是不是休眠了，而不是反复点。
     */
    private val _lostIds = MutableStateFlow<Set<String>>(emptySet())
    val lostIds: StateFlow<Set<String>> = _lostIds.asStateFlow()

    /**
     * 设备**最近一次上报**的原始状态。只用来做锚点，别直接拿去显示。
     *
     * 进度要显示 [nowPlaying]（带外推），原因见那边的说明。
     */
    private val _nowPlaying = MutableStateFlow<Map<String, LanPlayback>>(emptyMap())

    /**
     * 每台设备的进度锚点：`上报的秒数` + `采样的墙钟时刻`。
     *
     * 只在 [pollOnce] 里写。外推全靠它。
     */
    private val anchors = java.util.concurrent.ConcurrentHashMap<String, ProgressAnchor>()

    /**
     * 在线设备列表用的进度：**按墙钟外推**，不再死等设备上报。
     *
     * ## 为什么需要外推
     *
     * 投送的设计理念是「歌还在本机播，只是声音去了别处」。所以投放期间
     * 进度条、歌词、以及别的设备上看到的状态，都该像本机在放一样连续走。
     *
     * 但本机播放器在投放时是 `pause()` 的（否则手机和电视两个不同步的声源
     * 同时响），进度只能靠设备上报。而设备上报有两条硬伤：
     *
     * 1. **慢**：`pollMs` 是 2 秒一轮，进度条会一跳一跳；
     * 2. **有的设备压根不报**：部分 DLNA 渲染器的 `GetPositionInfo`
     *    始终返回 `00:00:00`，妙播的 WIFI Display 通道也没有进度回传。
     *    这种情况下进度条**完全不动**——用户实测到的就是这个。
     *
     * 桌面端 `player.ts` 的 `preciseTime()` 解决同一件事：远端接管时本机
     * audio 也是暂停的，它按「最近一次采样的时刻」用墙钟往前推，轮询回来
     * 再校准。这里照做。
     *
     * ## 为什么不改 `_nowPlaying` 本身
     *
     * 那个值还要给「收回投放时续播位置」「加入第二台时的起点」用，必须是
     * 设备真实上报的数字，掺进外推会让误差累积。
     */
    val nowPlaying: StateFlow<Map<String, LanPlayback>> = combine(
        _nowPlaying,
        // 每 250ms 推一次，够进度条和歌词平滑，又不至于让整棵 UI 太频繁重组。
        progressTicker(),
    ) { reported: Map<String, LanPlayback>, tickAt: Long ->
        if (reported.isEmpty()) {
            reported
        } else {
            reported.mapValues { (id, state) -> extrapolate(id, state, tickAt) }
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyMap<String, LanPlayback>())

    /**
     * 把一条上报状态外推到「此刻」。
     *
     * 只在**播放中**外推：暂停/停止时进度就该停住。
     * 也不越过总时长——设备卡住不报时，进度条会一直顶到末尾，比不动更误导。
     *
     * ## 外推量必须有上限
     *
     * 对齐桌面端 `nowPlaying/remote.ts` 的 `EXTRAPOLATE_LIMIT`。
     *
     * 没有上限的话：设备掉线、轮询连续失败、或者主线程卡住时，锚点停在
     * 最后一次上报的时刻，而墙钟一直在走——外推值会**一路跑飞**，等下一次
     * 上报回来又猛退一截。用户看到的就是逐字歌词「几秒几秒地跳」。
     *
     * 2.5 秒的依据和桌面端一致：正常轮询是 2 秒一拍（`pollMs`），心跳 250ms，
     * 两次采样之间最多插 2 秒；留到 2.5 秒够兜住常见的网络抖动。
     */
    private fun extrapolate(id: String, state: LanPlayback, nowMs: Long): LanPlayback {
        val anchor = anchors[id] ?: return state
        if (!state.playing) return state
        val elapsed = ((nowMs - anchor.atMs).coerceAtLeast(0L)) / 1000.0
        val next = anchor.seconds + elapsed.coerceAtMost(EXTRAPOLATE_LIMIT_SECONDS)
        val total = state.durationSeconds
        val clamped = if (total > 0) next.coerceAtMost(total) else next
        return state.copy(positionSeconds = clamped)
    }

    /**
     * 250ms 一次的心跳，只发一个时间戳。
     *
     * 用一个独立的 Flow 而不是 `while(true) delay()` + `_nowPlaying` 自增：
     * 自增会让「设备真实上报」和「本地外推」混在同一个流里，锚点永远被自己
     * 写的值覆盖，误差越滚越大。这里锚点只在 [pollOnce] 写，心跳只负责
     * 触发重组。
     */
    private fun progressTicker(): Flow<Long> = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(PROGRESS_TICK_MS)
        }
    }

    /** 进度锚点：上报的秒数 + 采样的墙钟时刻。 */
    private data class ProgressAnchor(val seconds: Double, val atMs: Long)

    /**
     * 多台设备汇总成的**一个**状态，给播放页用。
     *
     * 播放页只认一个「当前在放什么」，而这里可能同时投着三台。汇总规则都是为了让界面
     * 别乱跳：
     *
     * - 进度取**最远**那台：几台设备同时起播本来就会差几百毫秒，取平均会让指针比
     *   实际听感慢，取最远的看起来最自然；
     * - 时长取**最大**：某台设备报 0（播完后归零、或不支持上报时长）时不能被它拖成 0/0；
     * - `playing` 取**任一**：只要还有一台在响，界面就该显示「播放中」，
     *   否则用户会以为整组停了；
     * - 状态词按「最能说明问题」的顺序挑：有人在放就是播放中，否则有暂停就是已暂停。
     */
    val aggregate: StateFlow<LanPlayback?> = combine(_activeIds, nowPlaying) { ids, states ->
        val alive = ids.mapNotNull { states[it] }
        if (alive.isEmpty()) {
            null
        } else {
            LanPlayback(
                state = alive.firstOrNull { it.state == "PLAYING" }?.state
                    ?: alive.firstOrNull { it.state == "PAUSED_PLAYBACK" }?.state
                    ?: alive.first().state,
                transportStatus = alive.firstOrNull { it.transportStatus.isNotEmpty() }
                    ?.transportStatus.orEmpty(),
                hasMedia = alive.any { it.hasMedia },
                // 标题取第一台报出来的：多设备投的是同一首，各台报的都一样。
                title = alive.firstOrNull { it.title.isNotEmpty() }?.title.orEmpty(),
                artist = alive.firstOrNull { it.artist.isNotEmpty() }?.artist.orEmpty(),
                album = alive.firstOrNull { it.album.isNotEmpty() }?.album.orEmpty(),
                positionSeconds = alive.maxOf { it.positionSeconds },
                durationSeconds = alive.maxOf { it.durationSeconds },
            )
        }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    private val _volumes = MutableStateFlow<Map<String, LanVolume>>(emptyMap())
    val volumes: StateFlow<Map<String, LanVolume>> = _volumes.asStateFlow()

    /** 正在投送（可能有多台并发）。按设备分开记，不能用一个全局标志。 */
    private val castingIds = ConcurrentHashMap.newKeySet<String>()

    private val _busy = MutableStateFlow(false)

    /** 有任意一台正在投送。 */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /**
     * 正在投送的设备 id 集合。
     *
     * 界面用它做**按设备**的转圈：点「投放」之后只有那一行转圈表示「在连接」，
     * 其余行灰掉但不转圈。
     *
     * 原来界面只有全局的 [busy]，于是投一台的时候**所有行一起转圈**——
     * 用户根本看不出到底在连哪一台。
     *
     * 用 `MutableStateFlow<Set<String>>` 而不是直接暴露 `castingIds`：
     * 后者是 `ConcurrentHashMap.newKeySet()`，Compose 观察不到它的变化。
     */
    private val _casting = MutableStateFlow<Set<String>>(emptySet())
    val casting: StateFlow<Set<String>> = _casting.asStateFlow()

    /** 把 [castingIds] 的当前内容同步给界面。 */
    private fun publishCasting() {
        _casting.value = castingIds.toSet()
        _busy.value = castingIds.isNotEmpty()
    }

    private val targets = ConcurrentHashMap<String, LanTarget>()

    /**
     * 每台设备一把音量锁。
     *
     * 用户快速拖两次音量条时，两次 `setVolume` 是并发协程。没有锁的话
     * 两条 SOAP 会同时飞出去，电视可能按错误顺序执行、`_volumes` 也会
     * 乱序写回——表现是「第二次拖不生效」。
     *
     * 只锁「下发 + 写回」这一小段，不含轮询，不会互相拖死。
     */
    private val volumeLocks = ConcurrentHashMap<String, Mutex>()
    private val failures = ConcurrentHashMap<String, Int>()
    private val advanceLock = Mutex()

    /**
     * 跨协议的独占登记：`address` → 正在投送它的协议。
     *
     * 一台小米电视会同时被 DLNA 和 Cast 扫到（两个协议都支持），用户在列表里
     * 看到的是两行。投送到其中一行之后，另一行**不能**再去碰它：
     *
     * - DLNA 的 `InstanceID 0` 只有一个通道，妙播那边一接管就会把 DLNA 的
     *   状态顶掉，两台控制端开始互相踩；
     * - 每多一个控制端，设备每秒就多收一轮 SOAP 请求，电视的处理能力
     *   本来就吃紧（实测一台 Redmi 电视每秒能处理的 SOAP 请求只有个位数）。
     *
     * 所以按**地址**登记，而不是按设备 id：两个协议的 id 语义完全不同
     * （DLNA 用 UDN，妙播用 IP），唯一能对上的就是 IP。
     */
    private val occupancy = ConcurrentHashMap<String, LanProtocol>()

    private var pollJob: Job? = null
    private var volumeJob: Job? = null
    private var trackWatchJob: Job? = null

    /** 正在投送的那一首；用于「设备播完了 → 切下一首」的比对。 */
    @Volatile
    private var castingKey: String? = null

    /*
     * 这里原来有个 `resumeLocalOnRelease`：「首次投放那一刻本机在不在放」，
     * 收回投放时据此决定要不要 `play()`。
     *
     * 现在**不用了**。用户明确要求「无论什么情况下，包括投放也好，包括我
     * 收回也好，一定要从当前的进度条继续往下放，不要出现任何归零」。
     * 收回投放本身就是「我要继续听」的动作，不该静音收场。
     *
     * 而且那个标志本来就不可靠：投放期间切歌走 `next()`，本机换曲后仍是
     * 暂停态；连投两台时第二台走 `wasFirstCast == false` 分支，标志保留旧值。
     */

    /**
     * 正在预取的曲目 key 集合。
     *
     * 用 `ConcurrentHashMap.newKeySet()` 而不是 `mutableSetOf()`：`prefetchNext()`
     * 从切歌观察者和 `castTrack` 两条路径调用，都在协程里，普通 `HashSet`
     * 并发 `add` 会丢元素（两个线程同时扩容时），去重就失效了。
     */
    private val prefetching = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    val isCasting: Boolean get() = _activeIds.value.isNotEmpty()

    /* ---------------- 开关 ---------------- */

    fun setDlnaEnabled(next: Boolean) {
        if (_dlnaEnabled.value == next) return
        _dlnaEnabled.value = next
        if (next) {
            /*
             * 打开就挂常驻监听。
             *
             * 不等用户点「扫描」——设备本来就在网里广播，主动去问反而慢。
             * 用户打开面板时列表里已经有东西，这是桌面端的行为。
             */
            startDlnaWatcher()
        } else {
            // 关掉不只是隐藏界面：DLNA 的设备列表清掉，避免下次打开看到一批过期条目。
            dropProtocol(LanProtocol.DLNA)
        }
    }

    fun setMiplayEnabled(next: Boolean) {
        if (_miplayEnabled.value == next) return
        _miplayEnabled.value = next
        if (next) {
            startMiplayWatcher()
        } else {
            dropProtocol(LanProtocol.MIPLAY)
        }
    }

    private fun dropProtocol(protocol: LanProtocol) {
        _devices.update { list -> list.filter { it.protocol != protocol } }
        targets.entries.removeIf { it.value.device.protocol == protocol }
        occupancy.entries.removeIf { it.value == protocol }
        /*
         * **暂存区也要清。**
         *
         * 不清的话：用户关掉 DLNA 时正在扫描，那一轮的 DLNA 结果晚到、
         * 已经进了 `scanBuffer`。之后任何一次 `scan()` 收尾时用
         * `scanBuffer.values` 拼表，这条被关掉协议的设备又会被写回列表——
         * 用户看到的是「DLNA 明明关了，列表里还有 DLNA 设备」。
         */
        scanBuffer.entries.removeIf { it.value.protocol == protocol }
        when (protocol) {
            LanProtocol.DLNA -> {
                dlnaWatcher?.let { runCatching { it.close() } }
                dlnaWatcher = null
                watchedDlna.clear()
            }
            LanProtocol.MIPLAY -> {
                miplayWatcher?.let { runCatching { it.close() } }
                miplayWatcher = null
            }
        }
    }

    /**
     * 启动 DLNA 的常驻通告监听。
     *
     * 只在开关打开时跑：关着的时候不该有任何组播流量。
     *
     * 收到 `ssdp:alive` 就建 target 并发布到列表——**不等用户点扫描**。
     * 设备上线后通常 1~2 秒内就有一次通告，用户打开面板就能看到。
     *
     * 收到 `ssdp:byebye` 时**不立刻摘掉**：很多设备关机时发的 byebye
     * 不可靠（或者根本没发），而正在投放的那台一旦被摘掉，轮询和
     * `release()` 都会拿不到 target。交给轮询的连续失败判定更稳。
     */
    private fun startDlnaWatcher() {
        if (dlnaWatcher != null) return
        dlnaWatcher = runCatching {
            DlnaDiscovery.watch(
                onAlive = { hit ->
                    scope.launch {
                        /*
                         * 去重：同一台设备每 30~60 秒重播一次 alive。
                         *
                         * 已在本轮报过、且列表里还在的，直接跳过——
                         * 否则每次重播都会重建一遍 DlnaTarget、重拉一遍
                         * description.xml，白白给电视加压。
                         */
                        if (!watchedDlna.add(hit.usn)) return@launch
                        val provisional = LanDevice(
                            id = hit.usn,
                            name = hit.address,
                            model = "",
                            manufacturer = "",
                            address = hit.address,
                            protocol = LanProtocol.DLNA,
                            location = hit.location,
                        )
                        val target = DlnaTarget(provisional, client = httpClient)
                        if (runCatching { target.describe() }.isFailure) {
                            // 描述拉不到：不是可放音的渲染器（路由器 / NAS），下次重播再试
                            watchedDlna.remove(hit.usn)
                            return@launch
                        }
                        if (!targets.containsKey(target.device.id)) {
                            targets[target.device.id] = target
                        }
                        publish(target.device)
                    }
                },
                onByeBye = { usn ->
                    // 只清去重标记，让设备下次上线能重新报上来；列表条目交给扫描/轮询处理。
                    watchedDlna.remove(usn)
                },
            )
        }.getOrNull()
    }

    /**
     * 启动妙播的常驻 mDNS 监听。
     *
     * 妙播的广播比 DLNA 稀疏（很多固件只在被查询时应答），所以 `watch`
     * 内部会每 30 秒主动补一次查询。
     *
     * **不碰 8899**：这里只解析 mDNS 记录，不做 `fetchDeviceInfo`。
     * 那个查询会占用妙播的控制通道，正在投放时调它等于亲手掐掉会话。
     * 设备名从 mDNS 的 TXT 里取（自建解析已经带了 name/apps）。
     */
    private fun startMiplayWatcher() {
        if (miplayWatcher != null) return
        // 解析器不依赖任何状态，建一个复用即可（`fromRecord` 只是纯函数）。
        val parser = MiPlayDiscovery(context)
        miplayWatcher = runCatching {
            MiPlayMdns(context).watch(
                services = MiPlayDiscovery.MDNS_SERVICES,
                onRecord = { record ->
                    scope.launch {
                        val found = parser.fromRecord(record) ?: return@launch
                        // 不广播妙播的设备（只支持 Miracast 的）不要
                        if (!found.advertisesMiPlay) return@launch
                        val device = MiPlayTarget.deviceOf(found)
                        if (targets[device.id] !is MiPlayTarget) {
                            targets[device.id] = newMiplayTarget(device)
                        }
                        publish(device)
                    }
                },
            )
        }.getOrNull()
    }

    /**
     * 这个地址现在归别的协议用着吗。
     *
     * 只挡**别的**协议：自己协议重投同一台是正常操作（用户可能想换一首歌重投）。
     */
    private fun freeFor(protocol: LanProtocol, address: String): Boolean {
        val owner = occupancy[address] ?: return true
        return owner == protocol
    }

    private fun occupy(protocol: LanProtocol, address: String) {
        if (address.isBlank()) return
        occupancy[address] = protocol
    }

    private fun vacate(protocol: LanProtocol, address: String) {
        if (address.isBlank()) return
        if (occupancy[address] == protocol) occupancy.remove(address)
    }

    /* ---------------- 发现 ---------------- */

    /**
     * 选一个「设备能连回来」的本机地址。
     *
     * **不能直接用 `localIPv4Addresses().first()`。** 手机上同时有 Wi-Fi、蜂窝、
     * VPN 时这个列表有好几条，`first()` 拿到哪条完全看网卡枚举顺序。选中蜂窝
     * 或 VPN 地址的话，设备反向连过来必然失败——而 OPEN 帧已经发出去了，
     * 设备那边显示「正在连接」，我们这边等 10 秒超时，用户看到的是「投送失败」
     * 却不知道为什么。
     *
     * 判据：取和目标**同网段**的那条（/24 前缀一致）。都不匹配时退回第一条
     * 非 VPN 的地址——跨网段手填 IP 的场景下这是唯一可能的答案。
     */
    private fun pickLocalIpFor(targetHost: String): String {
        val interfaces = LanNet.localIPv4Addresses()
        val candidates = interfaces.map { it.address }.filter { it.isNotBlank() }
        if (candidates.isEmpty()) return ""

        /*
         * 只对 IPv4 字面量做 /24 比较。
         *
         * 手填地址允许写主机名（`miplay://livingroom-tv`），`split('.')` 取三段
         * 拼出来的前缀会是个没意义的字符串，然后「谁都不匹配」——虽然结果和
         * 直接跳过一样，但白算一遍还容易误判（主机名里恰好有点号时前缀可能
         * 撞上某个网段的前三段）。
         */
        if (Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(targetHost)) {
            val targetPrefix = targetHost.split('.').take(3).joinToString(".")
            val sameSubnet = candidates.firstOrNull { local ->
                local.split('.').take(3).joinToString(".") == targetPrefix
            }
            if (sameSubnet != null) return sameSubnet
        }

        // VPN 网卡（tun/ppp）和蜂窝（rmnet）上的地址设备一定连不到，优先排除
        val nonVpn = interfaces.firstOrNull { local ->
            val name = local.iface.lowercase()
            !name.startsWith("tun") && !name.startsWith("ppp") && !name.startsWith("rmnet")
        }
        return nonVpn?.address ?: candidates.first()
    }

    /**
     * 扫一轮局域网。
     *
     * 三个协议**并发**扫：串行的话 DLNA 的 3 秒窗口之后才轮到 Cast、再到妙播，
     * 用户要等十几秒才看到第一台设备。任一开启就扫，结果合并成一张表——界面上
     * 不分组，用户只关心「有哪些能投的设备」。
     */
    suspend fun scan(timeoutMs: Long = 3_000) {
        if (_scanning.value) return
        val dlna = _dlnaEnabled.value
        val miplay = _miplayEnabled.value
        if (!dlna && !miplay) {
            _error.value = "局域网投放已在设置里关闭"
            return
        }

        _scanning.value = true
        _error.value = ""
        /*
         * 清空暂存区并**立刻清空列表**。
         *
         * 清列表是为了让「重新扫描」有一个明确的起点：用户点了刷新，
         * 看到旧列表消失、新设备陆续出现，这比「旧列表一直挂着、
         * 最后突然整体换掉」更符合预期。
         *
         * 但**正在投放的设备不能消失**：它们可能只是这轮还没扫到
         * （电视休眠会停广播），从列表里拿掉会让用户以为投送断了。
         * 所以先放进暂存区，它们一开始就在。
         */
        scanBuffer.clear()
        for (id in _activeIds.value) {
            targets[id]?.device?.let { scanBuffer[it.id] = it }
        }
        _devices.value = scanBuffer.values.toList()
        try {
            val found = coroutineScope {
                val dlnaJob = async { if (dlna) scanDlna(timeoutMs) else ScanOutcome() }
                /*
                 * 妙播单独给更长的窗口。
                 *
                 * 它要串行扫四个 mDNS 服务（`NsdManager` 对并发 discovery 有
                 * 数量限制，串行是唯一可靠做法），每个服务至少 600ms——
                 * 和 DLNA 共享同一个 3 秒的话，第四个服务根本扫不到。
                 */
                val miplayJob = async {
                    /*
                     * 妙播的窗口现在不需要 4 秒了。
                     *
                     * 以前必须给 4 秒，是因为它要串行扫四个 mDNS 服务、每个
                     * 至少 1.5 秒。现在自建 mDNS 一次把四个服务都问了，
                     * 收齐后还有 600ms 静默就提前返回——正常情况 1 秒内就有结果。
                     *
                     * 2.5 秒是留给「自建没结果、要回退去等 `NsdManager`」那条路，
                     * 以及端口扫描（254 个地址分 4 批）。
                     */
                    if (miplay) scanMiplay(maxOf(timeoutMs, 2_500)) else ScanOutcome()
                }
                dlnaJob.await() + miplayJob.await()
            }

            /*
             * **整表替换，不是合并。**
             *
             * 原来的写法是「把新结果并进旧表、旧条目一律保留」，本意是
             * 「这次组播丢了别把列表清空」。但它带来一个更严重的问题：
             * **关掉的协议留下的条目永远不会消失**。
             *
             * 用户关掉 DLNA 只留妙播，`setDlnaEnabled(false)` 会 `dropProtocol`
             * 清一次表；可只要之后任何一次扫描曾经在关开关之前跑过、或者正好
             * 和关开关并发，DLNA 条目就会被重新并回列表里——而且此后永远在，
             * 因为再没有任何代码删它。用户看到的就是「DLNA 明明关了，
             * 列表里还有 DLNA 设备」。
             *
             * 正确做法是让**本次扫描的结果就是全部**：没扫到的设备就是不在
             * 网里/不广播，本来也不该继续显示。真要容忍偶发丢包，靠的是
             * 面板打开时重扫，而不是靠留着一份陈旧的表。
             */
            /*
             * 写回之前**按当前开关再过滤一次**。
             *
             * 扫描是异步的：用户可能在扫描进行中就去设置里关掉了 DLNA。
             * 那一轮的 DLNA 结果晚到，不拦的话又会把刚清掉的条目塞回来——
             * 这和上面「整表替换」要解决的是同一类问题的两个入口。
             */
            val allowed = buildSet {
                if (_dlnaEnabled.value) add(LanProtocol.DLNA)
                if (_miplayEnabled.value) add(LanProtocol.MIPLAY)
            }
            val byId = LinkedHashMap<String, LanDevice>()
            /*
             * 以**暂存区**为底，而不是只用 `found.devices`。
             *
             * 暂存区里除了这轮扫到的，还有开头放进去的「正在投放的设备」。
             * 只用 `found.devices` 的话，那几台如果这轮没广播就会被抹掉，
             * 而它们明明还在正常播放。
             *
             * `found.devices` 再覆盖一遍，保证拿到的是最新的设备信息
             * （名字、型号可能在两轮之间变了）。
             */
            for (device in scanBuffer.values) {
                if (device.protocol !in allowed) continue
                byId[device.id] = device
            }
            for (device in found.devices) {
                if (device.protocol !in allowed) continue
                byId[device.id] = device
            }
            /*
             * 正在投放的设备无论本轮是否扫到都保留。
             *
             * 电视休眠会停掉 SSDP / mDNS 广播，但我们的会话还活着
             * （DLNA 是每请求一次的 HTTP，妙播是长连接）。把它从列表里
             * 拿掉会让用户以为投送断了，而实际还在放。
             */
            for (id in _activeIds.value) {
                val device = targets[id]?.device ?: continue
                if (device.protocol !in allowed) continue
                byId.putIfAbsent(device.id, device)
            }
            _devices.value = byId.values.toList()

            /*
             * 顺带清掉已经不存在的设备留下的 target。
             *
             * 不清的话 `targets` 会一直变大，而其中某些还挂着长连接
             * （Cast 的 TLS、妙播的 8899）。**正在投放的设备不能清**——
             * 它们可能只是这轮没广播（电视休眠时会停 mDNS），
             * 清了就把正在用的会话对象弄丢了。
             */
            val liveIds = byId.keys
            val active = _activeIds.value.toSet()
            targets.entries.removeIf { (id, _) -> id !in liveIds && id !in active }

            if (found.error.isNotEmpty()) _error.value = found.error
            _scanned.value = true
        } catch (error: Exception) {
            _error.value = error.message ?: "扫描失败"
            /*
             * 扫描中途失败时，**已经渐进显示出来的设备要留下**。
             *
             * 它们是通过 `publish()` 进 `scanBuffer` 的（真的扫到了、也拉到了
             * 设备描述），不该因为另一个协议抛异常就一起丢掉——用户看到的是
             * 「设备闪一下又没了」。
             *
             * 这里按开关过滤后写回，和正常收尾走同一套判据。
             */
            val allowedOnError = buildSet {
                if (_dlnaEnabled.value) add(LanProtocol.DLNA)
                if (_miplayEnabled.value) add(LanProtocol.MIPLAY)
            }
            val partial = scanBuffer.values.filter { it.protocol in allowedOnError }
            if (partial.isNotEmpty()) _devices.value = partial
        } finally {
            _scanning.value = false
        }
    }

    /** 一轮扫描的结果。两个协议各返回一份，由 [scan] 相加。 */
    private data class ScanOutcome(
        val devices: List<LanDevice> = emptyList(),
        val error: String = "",
    ) {
        operator fun plus(other: ScanOutcome) = ScanOutcome(
            devices = devices + other.devices,
            // 只留第一条错误：两个协议都报错时并列展示没有意义，用户看一条就够。
            error = error.ifEmpty { other.error },
        )
    }

    /**
     * 扫描期间「发现一台就发布一台」的暂存区。
     *
     * ## 为什么需要它
     *
     * 原来的 `scan()` 是**等所有协议都扫完**才一次性写 `_devices`：DLNA 3 秒 +
     * 妙播 2.5 秒，用户盯着一个空白列表看两三秒，然后所有设备同时冒出来。
     * 而实际上第一台设备往往几百毫秒就找到了——那两秒纯属白等。
     *
     * 现在每个协议在自己的发现循环里调 [publish]，设备一出现就进列表。
     *
     * ## 为什么用可变集合而不是 `MutableStateFlow.update`
     *
     * 两个协议的协程会并发调 `publish`。直接对 `_devices` 做「读-改-写」有
     * 竞态（两个协程同时读到旧表，各自加一台，后写的覆盖先写的，丢设备）。
     * 所以先把结果收进一个并发集合，`publish` 时整体快照替换——`StateFlow`
     * 的赋值本身是原子的。
     */
    private val scanBuffer = java.util.concurrent.ConcurrentHashMap<String, LanDevice>()

    /**
     * 把一台设备立刻显示出来。
     *
     * 扫描期间（`scanBuffer` 正被 `scan()` 管理）由两个协议的发现循环调用，
     * 发现一台就进列表；扫描之外由常驻监听（watcher）调用。
     *
     * **不能只依赖 `scanBuffer`**：watcher 是常驻的，它调 `publish()` 时
     * 可能根本没有扫描在跑。原来无条件往 `scanBuffer` 里塞，而 `scan()`
     * 开头会 `clear()` 它——于是 watcher 发现的设备会在下一次扫描开头被抹掉，
     * 而 watcher 那边的 `watchedDlna` 已经记了这台，不会再报，
     * **设备从此永久消失**（直到它重新广播或用户重启应用）。
     *
     * 所以分两种情况：
     * - 扫描进行中：进 `scanBuffer`，由 `scan()` 统一收尾（保证最终列表精确）；
     * - 没有扫描：直接改 `_devices`，watcher 的结果立刻可见。
     */
    private fun publish(device: LanDevice) {
        // 协议可能在扫描途中被用户关掉，这一台的协议已不允许就不显示。
        if (!isProtocolEnabled(device.protocol)) return
        if (_scanning.value) {
            if (scanBuffer.put(device.id, device) == null) {
                _devices.value = scanBuffer.values.toList()
            }
            return
        }
        // 没有扫描在跑：直接并入当前列表（按 id 去重，已有的替换成最新信息）。
        _devices.update { list ->
            val index = list.indexOfFirst { it.id == device.id }
            if (index < 0) {
                list + device
            } else {
                list.toMutableList().also { it[index] = device }
            }
        }
        /*
         * 常驻监听已经报上来设备，就算「扫过了」。
         *
         * 不置真的话 `ensureScanned()` 每次打开面板都会触发一轮完整扫描
         * （DLNA 3 秒 + 妙播 2.5 秒），把 watcher 刚显示出来的设备清空再重扫——
         * 用户看到的是「设备先出现、又消失、再出现」，而且白等两秒多。
         */
        _scanned.value = true
    }

    private fun isProtocolEnabled(protocol: LanProtocol): Boolean = when (protocol) {
        LanProtocol.DLNA -> _dlnaEnabled.value
        LanProtocol.MIPLAY -> _miplayEnabled.value
    }

    private suspend fun scanDlna(timeoutMs: Long): ScanOutcome {
        val result = DlnaDiscovery.search(context, timeoutMs)
        if (result.hits.isEmpty()) return ScanOutcome(error = result.error)

        /*
         * 逐台拉设备描述，**并发**拉。
         *
         * 串行的话每台最多 6 秒超时，扫到一台不回描述的 NAS 就能把整轮拖到几十秒，
         * 而用户看到的是「一直在扫描」。发现阶段只有 IP，界面上显示「192.168.50.218」
         * 用户根本认不出是哪台电视，所以这个描述必须拉——但没必要一台一台等。
         */
        val described = coroutineScope {
            result.hits.map { hit ->
                async {
                    val provisional = LanDevice(
                        id = hit.usn,
                        name = hit.address,
                        model = "",
                        manufacturer = "",
                        address = hit.address,
                        protocol = LanProtocol.DLNA,
                        location = hit.location,
                    )
                    val target = DlnaTarget(provisional, client = httpClient)
                    // 拉不到描述的（只有 rootdevice 的路由器 / NAS）直接丢掉——它们不能放音。
                    val ok = runCatching { target.describe() }.isSuccess
                    if (ok) {
                        /*
                         * **描述一拉到就立刻发布。**
                         *
                         * 每台设备的 `describe()` 是一次 HTTP 请求，快的几十毫秒、
                         * 慢的（休眠的电视被唤醒）能到几秒。并发之后总耗时等于
                         * 最慢那台，但用户不需要等最慢那台——先到的先显示。
                         */
                        publish(target.device)
                        target
                    } else {
                        null
                    }
                }
            }.awaitAll().filterNotNull()
        }

        for (target in described) {
            /*
             * 已经在表里的（上次扫到的）**保留原来那个对象**。
             *
             * 重扫发生在面板刷新、用户点「重新扫描」的时候，很可能正在投放。
             * 换一个新对象的话，`targets[id]` 和投放中的那个实例就对不上了：
             * 轮询走新的、`release()` 也走新的，而真正跟设备打过交道的那个
             * 再也拿不到——DLNA 是每请求一次的 HTTP 所以看不出来，Cast 那边
             * 就是「长连接还在，但没人再读它」，会话永远不关。
             */
            if (!targets.containsKey(target.device.id)) {
                targets[target.device.id] = target
            }
        }
        return ScanOutcome(devices = described.map { it.device }, error = result.error)
    }

    private suspend fun scanMiplay(timeoutMs: Long): ScanOutcome {
        /*
         * 正在投放的设备地址要排除掉 8899 探测。
         *
         * 妙播控制通道**同一时间只接受一个连接**，而发现流程里的端口扫描会用
         * `fetchDeviceInfo` 去连 8899 查设备名——对正在投放的那台调用它，
         * 等于亲手把会话踢掉。实测表现是「放着放着（约 20 秒）突然断了」，
         * 接收端日志是 `SafetyAuth is missing authMsg` + `peer_eof`。
         *
         * `_activeIds` 里存的就是设备地址（妙播的 id 就是 IP），直接传过去。
         */
        val busy = _activeIds.value.toSet()
        val result = MiPlayDiscovery(context).discover(
            timeoutMs,
            excludeHosts = busy,
            /*
             * 发现一台就立刻建 target 并发布。
             *
             * 妙播的三条发现路径耗时差很多（自建 mDNS 1.2s / 系统 mDNS 6s /
             * 端口扫描最坏 3s），等全部收齐再显示的话，用户会盯着空列表
             * 看两三秒。回调里立刻发布，先到先显示。
             */
            onFound = { item ->
                val device = MiPlayTarget.deviceOf(item)
                if (targets[device.id] !is MiPlayTarget) {
                    targets[device.id] = newMiplayTarget(device)
                }
                publish(device)
            },
        )
        val devices = result.devices.map { item ->
            val device = MiPlayTarget.deviceOf(item)
            // 已在表里的（上次扫到的）保留原来那个 target，避免会话被无谓重建。
            if (targets[device.id] !is MiPlayTarget) {
                targets[device.id] = newMiplayTarget(device)
            }
            device
        }
        /*
         * 妙播是唯一一个「扫不到时用户完全无从下手」的协议：
         * DLNA/Cast 扫不到通常是网里真没有设备，而妙播还多了
         * 「mDNS 配额被占」「四个服务一个都没广播」这些安卓特有的原因。
         * 把 `note` 带出去，面板上就能直接看到该做什么。
         */
        return ScanOutcome(devices = devices, error = result.note)
    }

    /**
     * 建一个妙播会话。
     *
     * 和 Cast 一样挂 `onEnded`：妙播的断开信号比轮询快得多——编码失败、
     * 控制通道 15 秒无响应、设备发 TEARDOWN，任一发生都立刻走这里，
     * 不用等 5 次轮询失败（约 7.5 秒）。
     *
     * `localIp` 是这里现算的：设备要靠它反向连回来，而 Wi-Fi 与蜂窝并存时
     * `Socket.localAddress` 可能返回蜂窝地址，那条地址设备根本连不到。
     */
    private fun newMiplayTarget(device: LanDevice): MiPlayTarget =
        MiPlayTarget(
            device = device,
            context = context,
            client = httpClient,
            localIp = pickLocalIpFor(device.address),
            /*
             * 源端身份：用设置里的「设备名」。
             *
             * 对齐桌面端 `MiPlayManager.cast` 的 `identity.sourceName`。写死成
             * "Sakura" 的话，用户在设置里改了名字对局域网投送不起作用——
             * 电视的投送卡片上永远显示 "Sakura"。
             *
             * 每次建 target 时现取（`settings.lanDeviceName` 是 Flow，
             * 这里同步读一次缓存值），因为用户随时可能在设置里改名。
             * 取不到或为空就退回默认值，不要让投送因为一个名字失败。
             */
            sourceName = deviceNameOrDefault(),
            /*
             * 投送取流结果回传角标：本地文件 → 缓存，联网 → CDN / 中转。
             *
             * 妙播是手机自己下载整首再编码推流，不经过 ExoPlayer 的缓存层，
             * 所以 `PlaybackRouteTracker` 完全看不到它——不上报的话角标会
             * 冻在投放开始前那一刻（实测：投放中一直 CDN，退出后变缓存）。
             */
            onRoute = { key, route -> routeTracker?.reportCastRoute(key, route) },
            // 本机播过的歌，投送时直接从播放器缓存取，不再下一遍。
            cacheReader = cacheReader,
            isFullyCached = isFullyCached,
            qualityOf = castQuality,
        ).also { target ->
            target.onEnded = { reason ->
                scope.launch {
                    if (target.device.id in _activeIds.value) {
                        _error.value = "${target.device.name} 已断开：$reason"
                        dropRenderer(target.device.id)
                    }
                }
            }
        }

    /* ============================================================
     * 投送取流结果 → 封面角标
     * ============================================================ */

    /*
     * 投送和本机播放是两条独立的取流路径，角标必须跟着切换。
     *
     * 不切的话它会**冻在投放开始前那一刻**的结论上——实测用户看到
     * 「投放中一直显示 CDN，退出投放后立刻变缓存」，那个 CDN 是投放前
     * 本机播放留下的，和投送这件事毫无关系。
     *
     * 妙播：`MiPlayTarget.download()` 真的去取文件时会上报（命中本地
     * 文件报 Cached、联网报 Direct），比这里准，所以这里只给个初值。
     *
     * DLNA：手机一个字节都不碰，URL 交给电视由它自己取，手机端
     * **无从得知**电视那边是不是也缓存了。能确定的只有解析结果：
     * `Direct` = 直连 CDN、`Proxy` = 经网关，两种都是网络。
     */
    /*
     * DLNA 的角标：手机一个字节都不碰，URL 交给电视由它自己取。
     *
     * 手机端**无从得知**电视那边缓存没缓存，能确定的只有解析结果：
     * 直连 CDN 还是经网关。所以投送开始就落定。
     *
     * 妙播不走这里——它自己下载文件，真实结果（本地缓存 / 网络）要等
     * 那一刻才知道，提前置值会让已缓存的歌先闪一下 CDN。
     */
    private fun publishCastRoute(input: LanTrackInput, route: LanRoute) {
        routeTracker?.reportCastRoute(
            /*
             * 必须是 `平台:ID:音质` 三段——`PlaybackRouteTracker` 的 `currentKey`
             * 就是这个（由 `sakuraCacheKeyFactory` 从 URI 解出来）。用
             * `input.key`（两段）会永远对不上，界面不会更新。
             */
            PlayRequest(
                platform = Platform.fromId(input.platform),
                id = input.id,
                quality = castQuality(),
            ).cacheKey,
            if (route == LanRoute.Direct) PlaybackRoute.Direct else PlaybackRoute.Proxy,
        )
    }

        /** 当前的「设备名」，空值退回默认。
     *
     * 用一个 `@Volatile` 缓存而不是每次去读 DataStore：
     * `newMiplayTarget` 在扫描协程里被调用，`runBlocking` 会阻塞 IO 线程，
     * 而 `settings.lanDeviceName` 是 Flow，同步读本来就没有接口。
     *
     * 缓存由 [AppContainer] 在构造时收集维护（见那边的 `settings.lanDeviceName.collect`），
     * 改名后新扫到的设备会拿到新值；已经在投送的那台保持不变——这和桌面端一致，
     * 会话建立后再改名不该影响正在投的那一台。
     */
    @Volatile
    var deviceName: String = defaultDeviceName()

    private fun deviceNameOrDefault(): String =
        deviceName.trim().ifEmpty { defaultDeviceName() }

    /** 打开面板时调用：有结果就直接用，没结果才扫。 */
    suspend fun ensureScanned() {
        if (_scanned.value) {
            /*
             * 有结果时**不后台重扫**。
             *
             * 原来的写法是「有结果也顺手 refresh 一次，设备可能刚上线」，
             * 但这个刷新会连 8899 查设备名，而妙播控制通道同一时间只接受
             * 一个连接——正在投放时刷新一次就把自己的会话踢掉了。
             *
             * 用户打开面板的真实需求是「看到设备列表」，不是「立刻知道
             * 网里有没有新设备」。需要刷新时面板上有刷新按钮（`scan()`），
             * 那是用户的明确意图，而且此时 `scanMiplay` 会排除正在投放的设备。
             */
            return
        }
        scan()
    }

    /**
     * 手填地址接入。
     *
     * 跨网段时 SSDP 过不了路由器，但手填 IP 仍然可用——这是那种场景的兜底。
     */
    suspend fun addByLocation(text: String): Result<LanDevice> {
        val input = text.trim()
        if (input.isEmpty()) return Result.failure(IllegalArgumentException("请填写设备地址"))

        // `miplay://192.168.1.10` 明确指定妙播。不加这个前缀的话，
        // 纯 IP 会被 Cast 抢走——而妙播和 Cast 的端口完全不同（8899 / 8009）。
        if (input.startsWith("miplay://", ignoreCase = true)) {
            val host = input.removePrefix("miplay://").removePrefix("MIPLAY://")
                .substringBefore('/').substringBefore(':')
            if (!Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(host)) {
                return Result.failure(IllegalArgumentException("妙播地址要写成 miplay://192.168.1.10"))
            }
            // 用 8899 的 legacy 只读查询补真名。查不到就用 IP——这只是「更友好」，
            // 不是「能不能用」的前提。
            val info = MiPlayControl.fetchDeviceInfo(host)
            val device = MiPlayTarget.deviceOf(
                MiPlayDiscovery.Found(
                    id = host,
                    name = info?.displayName ?: host,
                    /*
                     * 型号拿不到就留空串，不要填「小米妙播」。
                     *
                     * 对齐桌面端 `addByAddress`：'MiPlay' / '小米妙播' 是**协议名**，
                     * 不是硬件型号。填在这里会让卡片副标题显示成
                     * 「小米妙播 · 192.168.50.146」，用户看不出是什么设备。
                     */
                    model = info?.model.orEmpty(),
                    host = host,
                    srvPort = MiPlayDiscovery.CONTROL_PORT,
                    fromMdns = false,
                    advertisesMiPlay = true,
                    txt = info?.raw ?: emptyMap(),
                )
            )
            targets[device.id] = newMiplayTarget(device)
            if (_devices.value.none { it.id == device.id }) {
                _devices.value = _devices.value + device
            }
            return Result.success(device)
        }

        /*
         * 剩下的都按 DLNA 处理。
         *
         * 原来这里按「带不带 `http://` 前缀」分成 Cast 和 DLNA 两支：纯 IP
         * 交给 Cast（8009 端口），带前缀的当 DLNA 描述地址。删掉 Cast 之后
         * 纯 IP 也只能走 DLNA——补上 `http://` 去请求设备描述，能连就是 DLNA，
         * 不能就连不上并报错，没有第三种可能。
         */
        val location = if (input.startsWith("http", ignoreCase = true)) input else "http://$input"
        val provisional = LanDevice(
            id = location,
            name = location,
            model = "",
            manufacturer = "",
            address = location.substringAfter("://").substringBefore('/'),
            protocol = LanProtocol.DLNA,
            location = location,
        )
        val target = DlnaTarget(provisional, client = httpClient)
        /*
         * 先 `describe()` 确认它真的是 DLNA 设备，再登记。
         *
         * 用显式 `try/catch` 而不是 `runCatching {}.onFailure { return }`：
         * 后者在 Kotlin 里返回类型是 `Result<Unit>`，编译器无法确认后面那句
         * `Result.success` 一定可达，会报 `Missing return statement`。
         */
        try {
            target.describe()
        } catch (error: Exception) {
            return Result.failure(error)
        }
        targets[target.device.id] = target
        if (_devices.value.none { it.id == target.device.id }) {
            _devices.value = _devices.value + target.device
        }
        return Result.success(target.device)
    }

    /* ---------------- 投送 ---------------- */

    /**
     * 把当前播放的这首投到一台设备。
     *
     * 单台时行为和桌面端一致；已经在投别的设备时**加入**这一台（多设备同时出声），
     * 已在放的那几台不受影响。
     */
    suspend fun castCurrent(deviceId: String): Result<Unit> {
        val track = playbackCenter.state.value.current
            ?: return Result.failure(IllegalStateException("当前没有在放的歌"))
        val target = targets[deviceId]
            ?: return Result.failure(IllegalStateException("设备不在列表里，请先扫描局域网"))

        /*
         * 同一台电视会同时被 DLNA 和妙播扫到，列表里是两行。
         *
         * 在 A 协议投着它的时候再从 B 协议投过去，两个控制端会互相踩：DLNA 的
         * `InstanceID 0` 只有一个通道，妙播那边一接管就把 DLNA 的状态顶掉，
         * 而且设备每秒要多收一轮请求。这里直接挡掉并说清楚该怎么换协议。
         */
        if (!freeFor(target.device.protocol, target.device.address)) {
            val owner = occupancy[target.device.address]
            return Result.failure(
                IllegalStateException(
                    "这台设备正被 ${owner?.label ?: "另一个协议"} 投送着。" +
                        "同一台电视只能由一个协议控制，请先退出那个协议的投放",
                ),
            )
        }

        val input = toInput(track)
            ?: return Result.failure(IllegalStateException("这首歌没有可用的音频来源"))

        /*
         * 起点位置的取法分两种情况：
         *
         * - 第一台：本机正在放，取本机进度；
         * - 已经在投别的设备时**加入**第二台：本机早已暂停，`currentPositionMs` 停在
         *   「按下投放那一刻」，可能已经过去好几分钟。这时要用主设备上报的实时进度，
         *   否则第二台会从几分钟前开始放，两台声音完全错开。
         */
        val startSeconds = _activeIds.value.firstOrNull()
            ?.let { _nowPlaying.value[it]?.positionSeconds }
            ?.takeIf { it > 0 }
            ?: (playbackCenter.currentPositionMs() / 1000.0)

        val quality = settings.quality.first()
        return castTrack(target, input, quality, startSeconds = startSeconds)
    }

    private suspend fun castTrack(
        target: LanTarget,
        input: LanTrackInput,
        quality: Quality,
        startSeconds: Double,
    ): Result<Unit> {
        val id = target.device.id
        /*
         * 锁必须按设备分，不能用一个全局标志。
         *
         * 多台一起放时是**并发**给每台调这个方法；用全局锁的话第二台一进来就看到
         * 「正在投放」，直接返回失败——表现是「点了第二台没反应」，而且不报错。
         */
        if (!castingIds.add(id)) return Result.failure(IllegalStateException("这台设备正在投送中"))
        publishCasting()

        return try {
            val resolved = playable.resolve(input, quality).getOrElse { error ->
                return Result.failure(error)
            }

            /*
             * 先把角标从「本机播放的结论」切到「这次投送的路线」。
             *
             * 必须在 `load` 之前：`load` 里妙播要下载整首（慢的时候十几秒），
             * 那段时间角标还挂着上一首的结论，用户会以为投送在用缓存。
             * 妙播随后会用真实结果（命中本地文件 / 联网）覆盖这里的初值。
             */
            if (target !is MiPlayTarget) {
                publishCastRoute(input, resolved.route)
            }

            // 每首新歌都要重置播放证据：上一首的「最远进度」留着的话，
            // 新歌一开播就会被判成「已经到了尾部」，直接跳到下一首。
            evidence.reset(id, input.durationMs / 1000.0)

            val result = target.load(input, resolved, startSeconds)
            if (!result.ok) {
                return Result.failure(IllegalStateException(result.error ?: "投送失败"))
            }

            if (!result.mimeSupported) {
                // 设备没声明支持这个容器：投送本身成功了，但很可能没声音。
                // 这不算失败（部分设备只是没列全），界面给一句提示即可。
                _error.value = "${target.device.name} 未声明支持 ${result.mime}，可能没有声音"
            }

            _activeIds.update { current -> if (id in current) current else current + id }
            _lostIds.update { it - id }
            castingKey = input.key
            // 登记独占：另一个协议从此不再碰这台设备，直到这边退出投放。
            occupy(target.device.protocol, target.device.address)

            /*
             * 初始锚点：投送起点 + 此刻。
             *
             * 有了它，就算设备一次进度都不报（部分 DLNA 渲染器
             * `GetPositionInfo` 恒返回 0），进度条也能从正确的起点开始走。
             * 首次轮询回来会用设备真实值校准。
             */
            anchors[id] = ProgressAnchor(startSeconds, System.currentTimeMillis())
            /*
             * 本机**继续播，但静音**。
             *
             * 早先是 `pause()`：本机一停，通知栏/锁屏/底部播放条的进度全跟着停，
             * 用户看到一首歌卡在中间不动。
             *
             * 改成静音之后本机播放器照常推进位置，所有进度界面自然同步，
             * 而用户听到的声音仍然只从投送设备出来。
             */
            playbackCenter.setCastingSilent(true)

            startPolling()
            startVolumePolling()
            startTrackWatch()
            /*
             * 首次投放成功后立刻预取下一首。
             *
             * 妙播的起播延迟几乎全在「整首下载」上，而这一步是硬性的
             * （`MediaExtractor` 要随机访问，不能边下边编）。唯一能救延迟的
             * 就是趁用户在听这一首时把下一首下好——切歌时 `download()` 直接
             * 命中缓存，起播从「下载 + 编码」变成「编码」。
             *
             * 放这里而不是只放在 `startTrackWatch` 里：首次投放走的是
             * `castCurrent → castTrack`，不经过 track watch，只在那边调的话
             * 第一次投送永远不预取。
             */
            prefetchNext()
            Result.success(Unit)
        } catch (error: Exception) {
            Result.failure(error)
        } finally {
            castingIds.remove(id)
            publishCasting()
        }
    }

    /**
     * 退出投放。
     *
     * @param id 只退这一台；不传则退出全部
     */
    suspend fun release(id: String? = null) {
        val all = _activeIds.value
        if (all.isEmpty()) {
            Log.w("LanCasting", "退出投放被跳过：activeIds 为空（id=$id）")
            return
        }
        /*
         * **id 匹配不上时要按地址兜底，否则设备面板的退出会静默失效。**
         *
         * ## 两条路的唯一区别就是这个 id
         *
         * - 顶栏胶囊 → `release()`，`id = null` → 直接走 `all`，一直正常；
         * - 设备面板 → `release(device.id)`，要精确匹配 `_activeIds`。
         *
         * ## 为什么 id 会变
         *
         * `DlnaTarget.describe()` 拉到 description.xml 之后会把
         * `device.id` 从 **SSDP 的 location**（`http://192.168.50.218:49152/...`）
         * 改写成 **UDN**（`uuid:62945350-...`）。
         *
         * 而 UI 列表里那一行的 id 取决于它是在描述**之前**还是**之后**发布的：
         * `publish()` 在 `describe()` 成功后就立刻调一次（先到先显示），
         * 那时 id 已经是 UDN；但 `scanBuffer` / `_devices` 里可能还留着
         * 描述前那一条（id 是 location）。用户点的是后者。
         *
         * 于是 `listOf(location).filter { it in listOf(udn) }` 得到空列表，
         * 函数在这里**静默 return**——电视继续放，界面却提示「已退出」。
         * 用户完全看不出发生了什么，这正是「面板里点退出没用」的成因。
         *
         * ## 兜底
         *
         * 匹配不上就按**设备地址**再找一次：同一台电视的 DLNA 与妙播是两个
         * 不同 id，但地址相同，所以还要限定协议，避免把妙播那条误停。
         */
        var ids = if (id == null) all else listOf(id).filter { it in all }
        if (ids.isEmpty() && id != null) {
            /*
             * 用户传的 id 可能来自「描述前」的设备条目。它身上带着
             * location / address，用它在 `targets` 里反查真正在投放的那个 id。
             */
            val clicked = _devices.value.firstOrNull { it.id == id }
                ?: scanBuffer[id]
            if (clicked != null) {
                val resolved = targets.values.firstOrNull { candidate ->
                    candidate.device.address == clicked.address &&
                        candidate.device.protocol == clicked.protocol &&
                        candidate.device.id in all
                }
                if (resolved != null) {
                    Log.i(
                        "LanCasting",
                        "退出投放：id=$id 未命中，按地址 ${clicked.address} " +
                            "回退到 ${resolved.device.id}",
                    )
                    ids = listOf(resolved.device.id)
                }
            }
        }
        if (ids.isEmpty()) {
            Log.w("LanCasting", "退出投放被跳过：id=$id 不在 activeIds=$all 里，按地址也没找到")
            return
        }

        /*
         * **收回之前先把设备上的进度拿回来。**
         *
         * 投放期间本机是暂停的，位置停在「按下投放那一刻」。电视那边一直在
         * 往前走，所以直接 `play()` 会让本机从投放时刻重放——用户听到的是
         * 「收回后又倒回去了」。
         *
         * 更糟的是投放期间切过歌：`startTrackWatch` 会调
         * `PlaybackCenter.next()`，本机播放器跟着换曲、位置归零。收回时
         * `play()` 就是**从零开始放**。
         *
         * 所以：先读一次设备进度，`seekTo` 到那个位置，再 `play()`。
         */
        val resumeAt = ids.firstNotNullOfOrNull { deviceId ->
            _nowPlaying.value[deviceId]?.positionSeconds?.takeIf { it > 0 }
        }

        for (deviceId in ids) {
            val target = targets[deviceId]
            /*
             * 退出投放必须留下痕迹。
             *
             * `runCatching` 会把 `stop()` 的失败吞掉，没有日志的话
             * 「电视还在放」这件事完全查不出来——只能靠反复试。
             */
            if (target == null) {
                Log.w("LanCasting", "退出投放：targets 里没有 $deviceId，无法发送 Stop")
            } else {
                val result = runCatching { target.release() }
                result.onFailure {
                    Log.w("LanCasting", "退出投放：${target.device.name} 的 Stop 失败：${it.message}")
                }
                if (result.isSuccess) {
                    Log.i("LanCasting", "退出投放：${target.device.name} 的 Stop 已发送")
                }
            }
            evidence.forget(deviceId)
            _nowPlaying.update { it - deviceId }
            failures.remove(deviceId)
            // 放开独占：另一个协议下一轮就能重新碰到这台设备。
            target?.let { vacate(it.device.protocol, it.device.address) }
        }

        _activeIds.value = all - ids.toSet()
        if (_activeIds.value.isEmpty()) {
            castingKey = null
            /*
             * 清掉预取去重表。
             *
             * 退出投放时可能有预取正在进行（用户切歌后立刻退出）。那些协程的
             * `finally` 会移除自己的 key，但如果协程已经被 `scope` 取消，
             * `finally` 不一定会跑到——残留的 key 会让**下次投放同一首歌时
             * 预取被去重逻辑挡掉**，用户感觉「第二遍投就没预取了，切歌又变慢」。
             *
             * 这里直接清空，代价是「可能有一个重复下载」，可接受。
             */
            prefetching.clear()
            stopPolling()
            stopVolumePolling()
            stopTrackWatch()
            /*
             * 把声音接回本机，**并且从设备当前的进度继续**。
             *
             * 顺序不能反：必须先 `seekTo` 再 `play()`。反过来会先出声一小段
             * 旧位置，再跳走——听感上像「响了一下又跳」。
             *
             * `seekTo` 是异步的（内部 `mainScope.launch`），但它会把
             * `precisePositionMs` 和 `_state.positionMs` 立刻更新，所以紧接着
             * 的 `play()` 用的是新位置。
             *
             * **收回投放后一律继续播放。**
             *
             * 原来这里看 `resumeLocalOnRelease`（「首次投放那一刻本机在不在放」），
             * 只在「投一台」时准确。实测两个场景会失准：
             *
             * - 投放期间切歌：`startTrackWatch` 走 `next()`，本机换曲后
             *   仍是暂停态，但用户听到的是电视在放——他期望收回后接着放；
             * - 连投两台再退出：第二台走的是 `wasFirstCast == false` 分支，
             *   标志保留旧值。
             *
             * 用户的原话是「无论什么情况下，包括投放也好，包括我收回也好，
             * 一定要从当前的进度条继续往下放」。所以这里无条件 `play()`：
             * 收回投放本身就是一个「我要继续听」的动作，不该静音收场。
             */
            /*
             * 先解除投送静音，再对齐进度。
             *
             * 投送期间本机是「继续播但音量 0」，所以此刻它其实一直在推进。
             * 但两台设备的时钟不会严丝合缝，收回时按设备报回来的进度重新
             * 对齐一次，听感上才是无缝接上。
             */
            playbackCenter.setCastingSilent(false)
            if (resumeAt != null && resumeAt > 0) {
                Log.d("LanCasting", "收回投放，本机从 ${resumeAt.toInt()}s 继续")
                playbackCenter.playFrom((resumeAt * 1000).toLong())
            } else {
                playbackCenter.play()
            }
            /*
             * 投送期间的取流结论要丢掉，让本机播放器重新判一次。
             *
             * `reportCastRoute` 把这首歌记成了 Direct（投送确实联网取了文件），
             * 而 `reportCachedRead` / `onSourceOpened` 遇到 Direct 会**直接返回**
             * ——那是为了防角标在缓存和 CDN 之间闪烁（见 `PlaybackRoute.kt`
             * 里那段说明）。于是这条记录会一直压着：收回后本机明明在读缓存，
             * 角标却还是 CDN。用户实测到的正是这个。
             *
             * 清掉之后，本机数据源重新打开时会重新判：整首在缓存里就报 Cached。
             */
            forgetCastRoutes()
        }
    }

    /** 丢掉投送写下的路线结论，让本机播放器重新判一次（见 [PlaybackRouteTracker.forgetCastRoutes]）。 */
    private fun forgetCastRoutes() {
        routeTracker?.forgetCastRoutes()
    }

    /* ---------------- 传输控制 ---------------- */

    /** 对全部投放中的设备广播一个动作。单设备时退化成一次调用。 */
    private suspend fun broadcast(action: suspend (LanTarget) -> Unit) {
        val ids = _activeIds.value
        if (ids.isEmpty()) return
        // 先全部发起、再一起等：串行发的话十台设备能差出好几秒。
        val jobs = ids.mapNotNull { targets[it] }.map { target ->
            scope.launch {
                runCatching { action(target) }
                    .onFailure { _error.value = it.message ?: "设备指令失败" }
            }
        }
        jobs.forEach { it.join() }
    }

    suspend fun play() {
        broadcast { it.play() }
        /*
         * 命令发出后**立刻**把本地状态改成「播放中」。
         *
         * 见 [pause] 那段说明——同理，不抢先改的话要等下一次轮询（2 秒）
         * 才反映过来，这期间别的设备看到的是暂停。
         */
        applyPlayState(playing = true)
    }

    suspend fun pause() {
        broadcast { it.pause() }
        /*
         * 命令发出后**立刻**把本地状态改成「暂停」。
         *
         * ## 为什么必须在这里改，不能等轮询
         *
         * 设备的状态靠 [pollOnce] 每 2 秒拉一次。用户点了暂停，命令送出去了，
         * 但 `_nowPlaying` 里还留着上一轮拿到的 `PLAYING`——于是：
         *
         * 1. 本机的进度外推还在继续跑（`extrapolate` 只看 `state.playing`），
         *    进度条继续往前走，看起来像没暂停；
         * 2. 本机通过 `ConnectSync` 上报的 `playing` 还是 `true`
         *    （`snapshot()` 读的就是 `castingProgress()`），别的设备看到的
         *    是「这台还在放」。
         *
         * 用户的原话：「在投送的时候就是暂停，它这个暂停好像不会上报，
         * 别的设备看这个设备还在继续放，实际上这个已经被暂停了。」
         *
         * 轮询回来后会用设备的真实状态覆盖这里，所以抢先改不会长期失真。
         */
        applyPlayState(playing = false)
    }

    /**
     * 把「刚发出去的那条播放/暂停命令」抢先反映到本地状态。
     *
     * 只动 `state` 和进度锚点，不动 `positionSeconds`——暂停时进度就停在
     * 当前值（由锚点算出来），播放时锚点重置到当前值再继续外推。
     *
     * 多设备时全部一起改：`broadcast` 是发给所有设备的，状态也该一致。
     */
    private fun applyPlayState(playing: Boolean) {
        val now = System.currentTimeMillis()
        val ids = _activeIds.value
        if (ids.isEmpty()) return
        for (id in ids) {
            val current = _nowPlaying.value[id] ?: continue
            /*
             * 先把「此刻该停在哪」算出来当新锚点。
             *
             * 不能直接调 `extrapolate`——它内部会看 `state.playing`，而这里
             * 正是要把 playing 改掉的那个时刻，读到的还是旧值。所以自己按
             * 锚点算一遍：暂停时进度停在外推到的位置（不是上一轮上报的旧值，
             * 那样会往回跳一截），播放时从同一位置接着走。
             */
            val anchor = anchors[id]
            val at = when {
                anchor == null -> current.positionSeconds
                current.playing -> anchor.seconds + (now - anchor.atMs) / 1000.0
                else -> anchor.seconds
            }.let { pos ->
                val total = current.durationSeconds
                if (total > 0) pos.coerceIn(0.0, total) else pos.coerceAtLeast(0.0)
            }
            anchors[id] = ProgressAnchor(at, now)
            _nowPlaying.update {
                it + (id to current.copy(
                    state = if (playing) "PLAYING" else "PAUSED_PLAYBACK",
                    positionSeconds = at,
                ))
            }
        }
    }

    suspend fun toggle() {
        // 用「主设备」状态判定：多设备下要么全在放要么全在停，拿第一台当代表就行。
        val primary = _activeIds.value.firstOrNull()?.let { _nowPlaying.value[it] }
        if (primary?.playing == true) pause() else play()
    }

    suspend fun seek(seconds: Double) {
        broadcast { it.seek(seconds) }
        /*
         * 和 [pause] 同理：命令发出后立刻把本地进度挪过去。
         *
         * 不这样的话，用户拖完进度条，本机的进度条要等下一次轮询（2 秒）
         * 才跳过去——拖动回弹、看起来像没生效。锚点也要一起重置，
         * 否则外推会从旧位置继续算。
         */
        val now = System.currentTimeMillis()
        for (id in _activeIds.value) {
            val current = _nowPlaying.value[id] ?: continue
            val at = seconds.coerceIn(0.0, current.durationSeconds.takeIf { it > 0 } ?: seconds)
            anchors[id] = ProgressAnchor(at, now)
            _nowPlaying.update { it + (id to current.copy(positionSeconds = at)) }
        }
    }

    suspend fun setVolume(deviceId: String, percent: Int) {
        val target = targets[deviceId] ?: return
        /*
         * 命令**真的送出去**了才更新界面。
         *
         * 原来的写法是无条件 `applyVolume`：会话已经断了（socket 关闭），
         * `SET_VOLUME` 静默失败，但界面照样跳到新值——用户拖了音量条、
         * 数字变了、设备毫无反应，这就是「音量不能调」的由来。
         *
         * 现在 `setVolume` 在写失败时抛异常，这里就不再覆盖界面值：
         * 滑杆会停在实际位置，轮询也会把真实音量拉回来。
         */
        val clamped = percent.coerceIn(0, 100)
        /*
         * 拖到非零音量就解除静音——但**不要再单独发一次 `setMuted(false)`**。
         *
         * 静音期间 `mute` 标志是 true，滑杆会被 UI 打回 0。用户拖到 30 之后
         * 如果不清掉 `mute`，滑杆立刻弹回 0，看起来像「拖了没用」。
         *
         * 最初这里写的是「先 `setMuted(false)` 再 `setVolume(30)`」，实测发现
         * 电视会先响一下：`setMuted(false)` 内部会发 `SET_VOLUME(savedVolume)`，
         * 而 `savedVolume` 在从没调过音量时是 0，于是回落到
         * `DEFAULT_UNMUTE_VOLUME = 50`——日志里就是
         *
         *     SET_VOLUME 50
         *     SET_VOLUME 5      ← 用户真正要的
         *
         * 用户拖到 5，电视先炸一下 50。所以取消静音这一步**直接并进
         * `setVolume`**：把目标音量发过去，设备自然解除静音。
         *
         * 两个协议都成立：妙播的「静音」本来就是音量 0；DLNA 的 `SetVolume`
         * 不改变 `CurrentMute`，所以 DLNA 那边**确实**需要先 `SetMute(0)`，
         * 否则下一轮轮询读到 `mute=1` 又把 UI 翻回静音。按协议分开处理。
         */
        val wasMuted = _volumes.value[deviceId]?.mute == true
        val needsDlnaUnmute = wasMuted && clamped > 0 && target.device.protocol == LanProtocol.DLNA

        /*
         * **同一台设备的音量命令必须串行。**
         *
         * 用户快速拖两次音量条时，两次 `setVolume` 会各自 `scope.launch` 成
         * 独立协程，并发对同一台电视发 SOAP。后果是：
         *
         * - 两条 `SetVolume` 的到达顺序不保证，电视可能先收 30 再收 19，
         *   最终停在旧值上——用户看到的就是「第二次拖不生效」；
         * - `applyVolume` 同样乱序写回 `_volumes`，滑杆跟着跳。
         *
         * DLNA 一次往返几百毫秒，这个窗口足够用户拖第二下。妙播还要等 ACK，
         * 窗口更大。
         *
         * 用 `Mutex` 按设备串行：第二次会等第一次真正完成再发，最终落在
         * 最后一次用户操作的值上。锁只保护「下发 + 写回」这一小段，
         * 不包含轮询，不会互相拖死。
         */
        val lock = volumeLocks.getOrPut(deviceId) { Mutex() }
        lock.withLock {
            runCatching {
                if (needsDlnaUnmute) target.setMuted(false)
                target.setVolume(clamped)
            }
                .onSuccess {
                    /*
                     * 拖到 0 就是静音，不是「音量 0 但没静音」。
                     *
                     * 两个协议在这里表现一致：妙播的 `SET_VOLUME(0)` 本身就是静音
                     * （协议没有独立静音命令）；DLNA 的 `SetVolume(0)` 之后设备也
                     * 不出声。所以 `mute` 要跟着 `clamped == 0` 走，否则图标还是
                     * 「喇叭」，用户以为还有声音。
                     */
                    applyVolume(deviceId, LanVolume(volume = clamped, mute = clamped <= 0))
                }
                .onFailure { Log.w("LanCasting", "调音量失败（$deviceId）：${it.message}") }
        }
    }

    suspend fun setMuted(deviceId: String, mute: Boolean) {
        val target = targets[deviceId] ?: return
        /*
         * 静音后界面怎么显示，两个协议要分开处理。
         *
         * **妙播**：静音就是 `SET_VOLUME(0)`，`MiPlaySession.savedVolume`
         * 记着静音前的值（会被遥控器推的 NOTIFY 更新）。`readVolume()`
         * 读的是 `control.volume`，本地已同步，**不产生网络请求**。
         *
         * **DLNA**：`SetMute(1)` 之后 `GetVolume` 仍返回原值（比如 25），
         * 所以「现在出声多少」只能看 `CurrentMute`。这里**不再回读**——
         * `setMuted` 已经是一次 SOAP，回读要再发 `GetVolume` + `GetMute`
         * 两次，每次最坏 2 秒超时，用户点一下静音要等 6 秒才看到反应。
         *
         * 那 DLNA 取消静音后显示多少？用静音前缓存的 `volume` 就够了：
         * DLNA 的 `SetMute` 不改音量，所以静音前后 `volume` 本来就一样，
         * 缓存值就是对的。只有「用遥控器在静音期间改了音量」这种极端情况
         * 会短暂不准，下一轮轮询（2 秒）会纠正。
         */
        val before = _volumes.value[deviceId]
        runCatching { target.setMuted(mute) }
            .onSuccess {
                applyVolume(
                    deviceId,
                    if (mute) {
                        // 静音：妙播的 volume 已经是 0；DLNA 保留原值，由 UI 按 mute 压到 0。
                        if (target.device.protocol == LanProtocol.DLNA) {
                            LanVolume(volume = before?.volume, mute = true)
                        } else {
                            LanVolume(volume = 0, mute = true)
                        }
                    } else {
                        // 取消静音：DLNA 音量没变过，妙播回到 savedVolume。
                        LanVolume(volume = before?.volume, mute = false)
                    },
                )
            }
            .onFailure { Log.w("LanCasting", "静音切换失败（$deviceId）：${it.message}") }
    }

    /** 只读音量：面板打开时重新读一次，不能信缓存（设备音量会被遥控器改掉）。 */
    suspend fun readVolume(deviceId: String) {
        val target = targets[deviceId] ?: return
        runCatching { applyVolume(deviceId, target.readVolume()) }
    }

    /* ---------------- 轮询 ---------------- */

    private fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (isActive) {
                delay(pollMs)
                /*
                 * **投放期间本机不该出声。**
                 *
                 * `castTrack` 和 `startTrackWatch` 都会 `pause()`，但那是**异步**的
                 * （`PlaybackCenter.pause()` 内部是 `mainScope.launch`），而
                 * `PlaybackCenter.next()` 的 `seekToNextMediaItem()` 也是异步的。
                 * 两者有竞态：`pause` 可能先执行，然后播放器才开始放新歌。
                 *
                 * 用户点「下一首」时正好撞上这个窗口，本机扬声器就出声了——
                 * 和电视形成两个不同步的声源。
                 *
                 * 所以每轮轮询都检查一次：还在放就再 pause 一次。代价是一次
                 * 状态读取，很便宜；收益是无论怎么切歌都不会漏。
                 */
                /*
                 * 换了曲目本机会重新起播（新曲目 volume 还是 1），这里再静音一次。
                 *
                 * 不再 pause：pause 会把通知栏和进度条一起停掉。静音只是把
                 * 控制器音量置 0，播放照常推进。
                 */
                if (isCasting) {
                    playbackCenter.setCastingSilent(true)
                }
                /*
                 * 多台设备**并发**问，不要一台一台等。
                 *
                 * 每台一次 SOAP 往返，慢设备能占到 3~6 秒；串行轮询三台的话
                 * 一轮就超过 10 秒，进度条会一跳一跳地走。并发之后一轮的耗时等于最慢
                 * 那一台，而不是它们的和。
                 */
                val ids = _activeIds.value.filter { (failures[it] ?: 0) < maxFailures }
                if (ids.isEmpty()) continue
                coroutineScope {
                    ids.forEach { id -> launch { pollOnce(id) } }
                }
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
        failures.clear()
    }

    private suspend fun pollOnce(id: String) {
        val target = targets[id] ?: return
        val state = try {
            target.status()
        } catch (_: Exception) {
            null
        }

        if (state == null) {
            val next = (failures[id] ?: 0) + 1
            failures[id] = next
            if (next == maxFailures) dropRenderer(id)
            return
        }

        failures.remove(id)
        _nowPlaying.update { it + (id to state) }
        /*
         * 记锚点，供 [nowPlaying] 外推。
         *
         * ## 播放中不让锚点回退
         *
         * 对齐桌面端 `nowPlaying/remote.ts` 的锚点更新逻辑。
         *
         * 两次采样之间，界面已经按本地墙钟外推走了一段。新采样若因为网络延迟
         * 比外推值**落后**，直接赋值会让画面往回跳一下——这正是逐字歌词
         * 「几秒几秒地跳」的另一半原因（另一半是外推没有上限，见 [extrapolate]）。
         *
         * 所以播放中取两者较靠前的那个，但仍夹在「采样值 + 一个外推窗口」内，
         * 避免外推跑太远时收不回来。
         *
         * 暂停、切歌不走这条：那两种情况本来就该直接对齐采样值。
         *
         * ## 设备不报进度时
         *
         * 部分 DLNA 渲染器的 `GetPositionInfo` 恒返回 `00:00:00`。这时不能把锚点
         * 设成 0（进度条会永远停在开头），改用已有的锚点按墙钟往前推。
         */
        val now = System.currentTimeMillis()
        val previous = anchors[id]
        val reported = state.positionSeconds
        val anchorSeconds = when {
            // 设备真的报了进度。
            reported > 0.0 -> {
                if (previous != null && state.playing) {
                    val projected = previous.seconds + (now - previous.atMs) / 1000.0
                    projected.coerceIn(reported, reported + EXTRAPOLATE_LIMIT_SECONDS)
                } else {
                    reported
                }
            }
            // 设备不报：沿用旧锚点往前推，没有旧锚点就从 0 起。
            previous != null -> previous.seconds + (now - previous.atMs) / 1000.0
            else -> 0.0
        }
        anchors[id] = ProgressAnchor(anchorSeconds, now)
        evidence.note(id, state)

        /*
         * **这里不要同步本机播放器的位置。**
         *
         * 曾经写过一版：每轮轮询（2 秒）把设备进度 `seekTo` 到本机，想让
         * 「收回投放时位置是对的」。结果引入了两个问题：
         *
         * 1. **封面右上角的 CDN 角标每次都闪一下。** `seekTo` 会让 ExoPlayer
         *    在新位置重新打开数据源，`SakuraDataSource` 于是重跑一遍「先问
         *    缓存 → 没命中就连 CDN」，`PlaybackRouteTracker` 的结论跟着变，
         *    角标就在「缓存」和「CDN」之间跳。用户看到的就是「进度条每走
         *    一次，角标闪一下」。
         * 2. 暂停状态下反复 seek 会不停重建解码器，纯属浪费。
         *
         * 而它想解决的问题根本不需要轮询：`release()` 里直接从 `_nowPlaying`
         * 读一次设备进度就够了（见那里的 `resumeAt`）。投放期间本机保持
         * 暂停、位置不动，对用户没有任何影响——他听的是电视。
         */

        if (shouldAdvance()) advance()
    }

    /**
     * 一台设备彻底失联。
     *
     * 只摘掉这一台，不动别的设备——多设备时掉线的往往只有一台（电视休眠、音箱换网段），
     * 停掉整张表会让还活着的设备一起失去状态更新。
     */
    private fun dropRenderer(id: String) {
        /*
         * **先记下掉线那一刻的进度**，再清 `_nowPlaying`。
         *
         * 顺序反了就永远读不到——`_nowPlaying` 一旦移除这台，位置信息就没了，
         * 本机只能从「投放那一刻」或者 0 开始重放。用户的要求是「无论什么
         * 情况下都要从当前进度继续」，掉线也算。
         */
        val lostAt = _nowPlaying.value[id]?.positionSeconds?.takeIf { it > 0 }

        _lostIds.update { it + id }
        evidence.forget(id)
        _nowPlaying.update { it - id }
        val remaining = _activeIds.value - id
        _activeIds.value = remaining
        val target = targets[id]
        scope.launch { runCatching { target?.release() } }
        // 掉线也要放开独占，否则这台设备以后被另一个协议扫到时永远显示「正被占用」，
        // 用户看到的是「点了投放没反应」，而设备其实早就空下来了。
        target?.let { vacate(it.device.protocol, it.device.address) }
        if (remaining.isEmpty()) {
            castingKey = null
            // 见 `release()` 里的说明：残留的预取 key 会挡住下次投放的预取。
            prefetching.clear()
            stopPolling()
            stopVolumePolling()
            stopTrackWatch()
            /*
             * 掉线不是用户主动退出的，接回本机声音更符合直觉：
             * 电视那边已经没声了，手机这边再不出声就是「彻底没声了」。
             *
             * 同样要**从掉线时的进度继续**，不能从零开始。
             */
            playbackCenter.setCastingSilent(false)
            if (lostAt != null) {
                Log.d("LanCasting", "设备掉线，本机从 ${lostAt.toInt()}s 继续")
                playbackCenter.playFrom((lostAt * 1000).toLong())
            } else {
                playbackCenter.play()
            }
        }
        /*
         * 报错要说清是**哪一台**。
         *
         * 原来是一句固定的「有设备失去响应，已退出该设备」：多设备时用户
         * 根本不知道掉的是哪一台，也不知道其余的还在不在放。
         */
        val name = target?.device?.name ?: id
        _error.value = if (remaining.isEmpty()) {
            "$name 失去响应，已退出投放"
        } else {
            "$name 失去响应，已从投放中移除（其余设备继续）"
        }
    }

    /**
     * 这一首在所有存活设备上是否都放完了。
     *
     * 多设备取「全部」而不是「任一」：一台先放完就切歌，另一台会被硬生生打断。
     * 已摘掉的设备（`lostIds`）不参与判断——它们的 `nowPlaying` 里还留着最后一帧。
     */
    private fun shouldAdvance(): Boolean {
        val alive = _activeIds.value
        if (alive.isEmpty()) return false
        return alive.all { id ->
            val state = _nowPlaying.value[id] ?: return@all false
            evidence.ended(id, state)
        }
    }

    /**
     * 设备播完了：让本地队列往前走一首，投送逻辑会跟着把新歌推过去。
     *
     * 这里调的是 `playbackCenter.next()`——它只移动队列指针，本机声音仍是暂停的。
     * 新曲目会被 [startTrackWatch] 的观察者看到，然后重新投送。
     *
     * **单曲循环要单独处理**：`next()` 在 `PlayMode.Single` 下回到同一首，曲目 key
     * 不变，观察者那句 `track.key == castingKey` 会直接把它当「没换歌」跳过。
     * 结果是电视上那一首放完就停住，手机这边什么都不发生——用户只会觉得投放坏了。
     */
    private suspend fun advance() {
        if (!advanceLock.tryLock()) return
        try {
            if (!shouldAdvance()) return
            val playing = castingKey
            /*
             * **先判断是不是「本来就不会换歌」**，而不是等 800ms 看 key 变没变。
             *
             * 原来的写法是「调 `next()` → 等 800ms → key 没变就当成单曲循环」。
             * 这个推断是错的：`next()` 走的是 `controller.seekToNextMediaItem()`，
             * 要经过主线程、ExoPlayer 内部状态机、`onMediaItemTransition` 回调，
             * 再更新 `_state`。电视刚播完那一瞬手机 CPU 正忙（编码线程在收尾、
             * 设备在发收尾命令），800ms 经常不够——于是**正常换歌被误判成单曲循环**，
             * 接着把同一首歌重新推一遍。
             *
             * 用户看到的正是「播完之后又从头放同一首」，而不是下一首。
             *
             * 正确判据是播放模式 + 队列长度：`PlayMode.Single`（单曲循环）或
             * 队列只有一首时，`next()` 本来就该回到同一首，这时才主动重投；
             * 其余情况一律交给观察者，它会在 key 变化时接手。
             */
            val mode = playbackCenter.playMode.value
            val state = playbackCenter.state.value
            val queueSize = state.queue.size
            /*
             * 只有**单曲循环**、或队列只有一首时，`next()` 才会回到同一首。
             *
             * `PlayMode.Order`（顺序播放，播完即停）走到队尾时 `next()` 也不会换歌，
             * 但那时**不该重投**——用户要的就是停下。所以它单独归到「不重投」那一支，
             * 让队列真的停在那里。
             */
            val atQueueEnd = state.index >= queueSize - 1 && mode == PlayMode.Order
            val repeatsSameTrack = !atQueueEnd && (mode == PlayMode.One || queueSize <= 1)

            playbackCenter.next()

            /*
             * **换歌之后必须用「新曲目的时长」重置证据，不能传 0。**
             *
             * 这是「下一首有的时候播不出来」的真正原因：传 0 之后
             * `Evidence.expected` 是 0，而设备的陈旧上报（上一首的
             * `238000ms` 进度 + `238000ms` 时长）会被 `note()` 当成**新歌的真实数据**
             * 学进去：
             *
             *   - `duration` 学到 238s；
             *   - `peak` 学到 238s；
             *   - `stale` 过滤条件是 `position > total + 2`，而 `total` 正是
             *     这条陈旧数据自己，所以它永远抓不住自己。
             *
             * 于是 `ended()` 立刻再次成立 → `advance()` 再切一次。
             * 实测日志里就是「谁稀罕」加载 0.9 秒后被「七月的极光」顶掉，
             * 用户听到的是那一首刚起头就被跳过。
             *
             * 传新曲目的真实时长后，陈旧进度（238s）会超过新歌时长（比如 193s）
             * 而被 `stale` 分支丢掉，等设备真正开始报新歌进度时证据才重新累积。
             *
             * **必须先等换歌完成**：`next()` 只是往主线程投了个指令，
             * 立刻读 `current` 拿到的还是旧曲目，那样传进去的时长还是上一首的，
             * 等于没修。这里等到 key 真的变了再取时长。
             */
            val upcoming = if (repeatsSameTrack || atQueueEnd) {
                /*
                 * 这两种情况 `current` 本来就不会变（单曲循环回到同一首、
                 * 顺序播放到队尾停住），不需要等。
                 *
                 * `atQueueEnd` 尤其不能等：等满 3 秒再走下面的 `upcoming == null`
                 * 分支会误报「队列没有前进」，而那是**预期停止**。
                 */
                playbackCenter.state.value.current
            } else {
                var changed: UnifiedTrack? = null
                for (attempt in 0 until 30) {
                    delay(100)
                    val current = playbackCenter.state.value.current
                    if (current != null && current.key != playing) {
                        changed = current
                        break
                    }
                }
                changed
            }
            val expectedSeconds = (upcoming?.durationMs ?: 0L) / 1000.0
            _activeIds.value.forEach { evidence.reset(it, expectedSeconds) }

            if (!repeatsSameTrack) {
                /*
                 * 顺序播放走到队尾：用户要的就是停下，不该报错也不该重投。
                 *
                 * 这时 `next()` 不会换歌，但那是**预期行为**。设备的最后一首
                 * 已经放完，保持现状即可。
                 */
                if (atQueueEnd) {
                    Log.d("LanCasting", "顺序播放已到队尾，停止推进（mode=$mode）")
                    return
                }
                /*
                 * 正常换歌：观察者会在 `track.key != castingKey` 时接手投送。
                 *
                 * 前面已经等过一轮（`upcoming` 那段），这里只需要确认结果：
                 * `upcoming == null` 说明等了 3 秒队列指针都没动，那是真的卡住了
                 * （控制器为 null、队列指针异常），要报出来，否则用户看到的是
                 * 「电视放完就没声了」而日志里什么都没有。
                 */
                if (upcoming == null) {
                    Log.w(
                        "LanCasting",
                        "播完后 3 秒仍未换歌（mode=$mode 队列=$queueSize），" +
                            "检查队列指针或播放器状态",
                    )
                    _error.value = "队列没有前进，请手动切歌"
                }
                return
            }

            // 走到这里才是真正的单曲循环 / 单曲队列：主动重投同一首。
            val track = playbackCenter.state.value.current ?: return
            if (track.key != playing) return
            val input = toInput(track) ?: return
            val quality = settings.quality.first()
            castingKey = track.key
            for (id in _activeIds.value) {
                val target = targets[id] ?: continue
                if (!castingIds.add(id)) continue
                publishCasting()
                try {
                    evidence.reset(id, input.durationMs / 1000.0)
                    val resolved = playable.resolve(input, quality).getOrNull() ?: continue
                    // 换歌也要切角标（妙播自己会报，见 `castTrack` 里的说明）。
                    if (target !is MiPlayTarget) publishCastRoute(input, resolved.route)
                    target.load(input, resolved, 0.0)
                } catch (_: Exception) {
                    // 单台失败不影响其它：下一轮轮询会把它算成失败并最终摘掉。
                } finally {
                    castingIds.remove(id)
                    publishCasting()
                }
            }
        } finally {
            advanceLock.unlock()
        }

        /*
         * 投放成功后**顺手预取下一首**。
         *
         * 妙播的起播延迟几乎全在「整首下载」上（无损 30~100 MB，3~15 秒），
         * 而这一步是硬性的：`MediaExtractor` 要随机访问，不能边下边编。
         * 所以真正能救延迟的只有「趁用户在听这一首时把下一首下好」。
         *
         * 放在投放循环之后、不等它完成：预取慢不该影响当前这首出声。
         */
        prefetchNext()
    }

    /**
     * 后台预取队列里的下一首（只对妙播有效）。
     *
     * 只预取**一首**：妙播是整首下载，无损一首 30~100 MB，多预取几首就是
     * 几百 MB，手机上不划算。而且用户经常听一首就切走，预取太深纯属浪费。
     *
     * 失败完全静默——这只是优化，切歌时该下还是会下。
     */
    private fun prefetchNext() {
        val state = playbackCenter.state.value
        val queue = state.queue
        if (queue.isEmpty()) return
        /*
         * 播放模式是**独立的 StateFlow**，不在 `state` 里。
         *
         * 这里用 `.value` 读当前值（`StateFlow` 总是有值，不会挂起），
         * 不能对 `Flow` 用 `.first()`——那是挂起调用，而本函数不是 suspend。
         */
        val mode = playbackCenter.playMode.value
        /*
         * 自己按 queue + index 算下一首，不用 `PlaybackCenter.next()`：
         * 那个会真的切歌。这里只想「看一眼下一首是什么」。
         *
         * 单曲循环时不预取：下一首就是当前这首，文件已经在缓存里了。
         */
        if (mode == PlayMode.One) return
        val nextIndex = when {
            // 随机播放：下一首是哪个不确定，预取当前索引 +1 没有意义。
            // 真要预取就得复制一份洗牌逻辑，而洗牌结果只有播放器知道——
            // 预错了等于白下几十 MB，不如不预取。
            mode == PlayMode.Shuffle -> return
            state.index < queue.lastIndex -> state.index + 1
            // 列表循环：末尾的下一首是第一首
            mode == PlayMode.All -> 0
            // 顺序播放到底：没有下一首
            else -> return
        }
        val next = queue.getOrNull(nextIndex) ?: return
        if (next.key == state.current?.key) return
        /*
         * **同一首只预取一次。**
         *
         * `prefetchNext()` 在每次切歌、每次 `castTrack` 成功后都会调。快速
         * 连切时同一个 `next.key` 会被反复触发，于是为同一首歌起好几个
         * 并发下载——每个都是几十 MB，白跑好几遍还互相抢带宽。
         *
         * `prefetching` 记录「正在预取的 key」，同时最多一个。下载完成（无论
         * 成败）后移除，允许下次再试（失败可能是临时的网络问题）。
         */
        if (!prefetching.add(next.key)) return

        val input = toInput(next) ?: run {
            prefetching.remove(next.key)
            return
        }
        scope.launch {
            try {
                val quality = settings.quality.first()
                val resolved = playable.resolve(input, quality).getOrNull() ?: return@launch
                // 只给妙播预取：DLNA / Cast 是设备自己去拉流，本地下载没用。
                for (id in _activeIds.value) {
                    val target = targets[id] as? MiPlayTarget ?: continue
                    target.prefetch(input, resolved)
                }
            } catch (_: Exception) {
                // 预取失败完全静默：切歌时该下还是会下。
            } finally {
                prefetching.remove(next.key)
            }
        }
    }

    /**
     * 换歌观察者。
     *
     * 投送期间本机不发声，所以「设备上放完了」是唯一的推进信号；队列换到下一首之后
     * 必须把新歌推过去，否则电视会停在上一次投送的曲子上。
     */
    private fun startTrackWatch() {
        if (trackWatchJob?.isActive == true) return
        trackWatchJob = scope.launch {
            playbackCenter.state.collect { state ->
                val track = state.current ?: return@collect
                if (!isCasting) return@collect
                if (track.key == castingKey) return@collect
                /*
                 * 有投送正在进行时**等它结束**，而不是直接放弃。
                 *
                 * 原来的写法是 `if (castingIds.isNotEmpty()) return@collect`——
                 * 直接丢弃这一次。但 `state` 是 StateFlow，同一个值**不会重发**，
                 * 所以这一首就永远投不出去了：用户看到的是「切了歌，电视没反应」，
                 * 而日志里什么都没有。
                 *
                 * 典型触发场景：用户快速连切两首，第一首还在 `castTrack` 里
                 * （下载 + 握手要几秒），第二首的状态变化被丢弃。
                 *
                 * 改成轮询等待：投送结束后重新读当前曲目再判断。最多等 10 秒，
                 * 超时就放弃（那时多半是设备有问题，轮询会把设备摘掉）。
                 */
                /*
                 * 等超时了**也不能放弃这一首**。
                 *
                 * `state` 是 StateFlow，同一个值不会重发——`return@collect`
                 * 等于把这一次换歌永久丢弃，用户看到的是「切了歌，电视
                 * 一点声音都没有」，而且下一首也不会自动接上（`castingKey`
                 * 还停在上一首）。
                 *
                 * 所以超时后继续往下走：`castingIds` 里那台设备的投送
                 * 确实卡住了，但 `target.load()` 内部有 `Mutex` 串行化，
                 * 新的一次 `load` 会排队等它释放，最终仍然会投出去。
                 * 最坏情况是多等几秒，比「整首没声」好得多。
                 */
                val idle = waitCastingIdle()
                if (!idle) {
                    Log.w(
                        "LanCasting",
                        "等投送空闲超时（${castingIds.size} 台仍在投送），" +
                            "仍尝试投送当前曲目——否则这一首会被永久丢弃",
                    )
                }
                /*
                 * 等待期间用户可能又切歌了，重新读一次当前曲目。
                 *
                 * 读到的 `latest` 就是**用户最终想听的那一首**——中间的几首
                 * 被有意折叠掉了（连点 4 次「下一首」不该依次投送 4 首，
                 * 那会让电视上一首接一首地响 2 秒）。
                 *
                 * 但折叠必须**收敛到同一个值**：投送完成后 `castingKey` 记的是
                 * `latest.key`，队列指针也停在 `latest` 上，两者一致。否则会出现
                 * 「队列在第 7 首、电视在放第 9 首」这种错位。
                 */
                val latest = playbackCenter.state.value.current ?: return@collect
                if (!isCasting) return@collect
                if (latest.key == castingKey) return@collect

                val lyric = awaitLyrics(latest.key)

                val input = toInput(latest, lyric) ?: return@collect
                val quality = settings.quality.first()
                val ids = _activeIds.value
                /*
                 * **切歌也要把本机静音。**
                 *
                 * 首次投放时 `castTrack` 会 `playbackCenter.pause()`，但用户点
                 * 「下一首」走的是 `PlaybackCenter.next()` → `seekToNextMediaItem()`，
                 * 那是**继续播放**：本机播放器自动接着放新歌。
                 *
                 * 于是同一首歌从手机扬声器和电视同时出来，而且是两个不同步的
                 * 声源（电视那边还要下载+编码，晚几百毫秒）。
                 *
                 * 这里 `pause()` 之后，本机位置会停在换曲后的 0 秒。不要紧：
                 * 收回投放时 `release()` 直接从 `_nowPlaying` 读设备进度，
                 * 再 `playFrom` 从那里接着放——本机这个 0 秒不会被用户看到。
                 */
                playbackCenter.setCastingSilent(true)
                /*
                 * **`castingKey` 只在投送成功后更新，不能提前设。**
                 *
                 * 这个字段是「已经投出去的曲目」，`collect` 开头拿它做去重：
                 * `if (track.key == castingKey) return@collect`。
                 *
                 * 原来在投送**之前**就赋值了。投送失败时（`resolved == null`：
                 * 音源解析失败、VIP 曲、网络问题）`castingKey` 已经是新歌的 key，
                 * 而设备上还在放上一首。下一轮 `collect` 一看「当前曲目等于
                 * castingKey」，直接跳过——**这首歌永远投不出去**，界面还显示
                 * 「正在投放」，用户只能手动退出重投。
                 *
                 * 改成全部成功之后再赋值。
                 */
                var anySucceeded = false
                for (id in ids) {
                    val target = targets[id] ?: continue
                    if (!castingIds.add(id)) continue
                    publishCasting()
                    try {
                        evidence.reset(id, input.durationMs / 1000.0)
                        // `getOrElse` 里的 `continue` 是非局部跳转，Kotlin 2.0 要求显式开启
                        // 实验特性；这里改成显式分支，行为一致且不需要编译开关。
                        val resolved = playable.resolve(input, quality).getOrNull()
                        if (resolved != null) {
                            // 换歌也要切角标（妙播自己会报，见 `castTrack` 里的说明）。
                            if (target !is MiPlayTarget) publishCastRoute(input, resolved.route)
                            // 换歌从头放：设备上那一首是完整的一首，不该继承上一首的进度。
                            val result = target.load(input, resolved, 0.0)
                            if (result.ok) anySucceeded = true
                        }
                    } catch (_: Exception) {
                        // 单台失败不影响其它：下一轮轮询会把它算成失败并最终摘掉。
                    } finally {
                        castingIds.remove(id)
                        publishCasting()
                    }
                }
                /*
                 * 全部设备都投送成功后才记下「已经投出去的曲目」。
                 *
                 * 见上面 `anySucceeded` 的说明：提前赋值会让失败的曲目被
                 * 去重逻辑永久跳过。
                 *
                 * 多台设备时只要有一台成功就算成功——其余台下一轮轮询会重试
                 * 或摘掉，不该因为一台失败就把整首歌卡住。
                 */
                if (anySucceeded) castingKey = track.key
            }
        }
    }

    private fun stopTrackWatch() {
        trackWatchJob?.cancel()
        trackWatchJob = null
    }

    /**
     * 等所有进行中的投送结束，最多等 10 秒。
     *
     * 返回 false 表示等超时（多半是设备卡住了，轮询会把那台摘掉）。
     *
     * 为什么需要它：`state` 是 StateFlow，同一个值不会重发。如果在投送进行中
     * 直接丢弃一次换歌通知，那一首就永远不会被投出去——用户看到「切了歌，
     * 电视没反应」，日志里却什么都没有。等待比丢弃安全。
     */
    private suspend fun waitCastingIdle(timeoutMs: Long = 10_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (castingIds.isNotEmpty()) {
            if (System.currentTimeMillis() >= deadline) return false
            delay(100)
        }
        return true
    }

    /**
     * 等这一首的歌词就绪，最多等 [LYRIC_WAIT_MS]。
     *
     * 换歌时 `PlaybackCenter` 先把 `lyric` 清空再异步请求，所以投送如果
     * 立刻发生就会推一份空歌词出去（妙播的 `mLrc` 只随 `SET_MEDIA_INFO`
     * 发一次，后面不补推）。
     *
     * **不能无限等**：歌词接口慢或挂了也要让声音先出来。所以超时就返回
     * 当前拿到的（可能是空列表），投送照常进行。
     *
     * 用 `state.first { ... }` 而不是轮询：`state` 是 StateFlow，
     * 条件满足时会立刻返回，不用 sleep 轮询。
     */
    private suspend fun awaitLyrics(trackKey: String): List<LyricLine> {
        /*
         * **歌词没在加载时就别等。**
         *
         * 纯音乐、未收录歌词的曲子，`state.lyric` 永远是空列表，原来的条件
         * `state.lyric.isNotEmpty()` 永远不成立 —— 每一首这样的歌都要白等满
         * 800ms 才开始投送。用户感知就是「有的歌切过去很慢，有的很快」。
         *
         * 判据：先看当前状态。`PlaybackCenter` 换歌时会先清空歌词再异步请求，
         * 所以「刚换歌的瞬间 lyric 为空」既可能是「正在加载」也可能是「这首没有」。
         * 两者分不开，于是用**短超时**探一下：给 250ms 让加载中的歌词到位，
         * 没到就认为这首没有歌词，直接投送。
         *
         * 250ms 的依据：局域网 + 网关缓存的歌词接口正常在 100~300ms 内回来，
         * 而 800ms 的完整等待只在「确实有歌词、只是慢」时才值得。
         */
        val first = withTimeoutOrNull(LYRIC_PROBE_MS) {
            playbackCenter.state.first { state ->
                state.current?.key == trackKey && state.lyric.isNotEmpty()
            }.lyric
        }
        if (first != null) return first

        /*
         * 探测窗口内没拿到。再给一次完整等待，但**只在确实还在加载时**——
         * 用「曲目没变」作为还在加载的弱信号：如果这期间曲目又换了，
         * 说明用户连续切歌，没必要再为上一首等歌词。
         */
        return withTimeoutOrNull(lyricWaitMs - LYRIC_PROBE_MS) {
            playbackCenter.state.first { state ->
                state.current?.key == trackKey && state.lyric.isNotEmpty()
            }.lyric
        } ?: run {
            /*
             * 兜底也要认曲目。
             *
             * 直接 `state.value.lyric` 会把**上一首**的歌词推给设备：用户切到一首
             * 没有歌词的歌，屏幕上却还是上一首的歌词。曲目已经不是这一首时就给
             * 空列表——那正是「这首没歌词」的结论。
             */
            val current = playbackCenter.state.value
            if (current.current?.key == trackKey) current.lyric else emptyList()
        }
    }

    internal companion object {
        /**
         * 进度外推的心跳间隔（毫秒）。
         *
         * 250ms：进度条和逐字歌词都够平滑，又不至于让整棵播放页太频繁重组。
         * 桌面端用的是同一个量级（`preciseTime()` 靠 requestAnimationFrame 外推，
         * 每帧一次，但那边只改一个数字；这边是 Compose，重组的代价更高）。
         */
        private const val PROGRESS_TICK_MS = 250L

        /**
         * 进度外推的上限（秒）。
         *
         * 对齐桌面端 `nowPlaying/remote.ts` 的 `EXTRAPOLATE_LIMIT = 2.5`。
         *
         * 正常轮询 2 秒一拍（[pollMs]），两次采样之间最多插 2 秒；留到 2.5 秒
         * 够兜住常见的网络抖动。没有上限的话，设备掉线 / 轮询连续失败时锚点
         * 停住而墙钟一直在走，外推值会一路跑飞，等下一次上报回来又猛退一截——
         * 逐字歌词「几秒几秒地跳」正是这个。
         */
        private const val EXTRAPOLATE_LIMIT_SECONDS = 2.5

        /**
         * 歌词探测窗口（毫秒）。
         *
         * 先等这么久看有没有歌词；没有就认为这首本来没歌词，立刻投送。
         * 见 [awaitLyrics] 的说明。
         */
        const val LYRIC_PROBE_MS = 250L

        /**
         * 设置里没填「设备名」时的兜底值。
         *
         * **用机型，和 [DeviceIdentity] 的兜底完全一致。**
         *
         * 原来这里写死 `"Sakura"`，而设备联动那边用机型（`2410CRP4CC`）。
         * 同一台手机，投到电视上叫 "Sakura"，在别人的设备列表里叫机型——
         * 用户根本对不上这是同一台设备。
         *
         * 桌面端是单一 `config.deviceName`，默认 `${hostname()} · ${platformLabel()}`，
         * 两处都用它（`manager.ts:326` / `devices.ts:1030`）。安卓端对应过来就是机型。
         *
         * 机型为空时退回 "Android"——`Build.MODEL` 在某些定制 ROM 上确实是空串。
         */
        fun defaultDeviceName(): String {
            val model = android.os.Build.MODEL?.trim().orEmpty()
            return model.ifEmpty { "Android" }.take(MAX_DEVICE_NAME_LENGTH)
        }

        /** 服务端把设备名截到 40 字符，局域网这边也截一下，两边显示才一致。 */
        const val MAX_DEVICE_NAME_LENGTH = 40
    }

    /**
     * 音量轮询。
     *
     * 比状态轮询慢：用户按遥控器调音量不会像拖进度那样密集，2 秒足够跟上，
     * 而 `GetVolume` 是每台设备一次 SOAP 往返，设备多时这个频率更划算。
     *
     * **只轮询正在投放的设备**：音量滑杆只在投放中的那一行展开，没在投的设备读了也没人看，
     * 而每台设备一次往返，扫到十台电视就是每两秒十次无用请求。
     *
     * 不读缓存是有原因的：实测那台电视的音量在几小时内被外部改过两次（3 → 5 → 0），
     * 全程没有代码调用 `SetVolume`。来源可能是遥控器、电视自己的 UI 或息屏行为，
     * 所以「上次读到的值」随时可能是错的。
     */
    private fun startVolumePolling() {
        if (volumeJob?.isActive == true) return
        volumeJob = scope.launch {
            while (isActive) {
                delay(2_000)
                /*
                 * 只问**还活着**的设备，并且并发问。
                 *
                 * 已经连续失败的设备不再问：它每两秒一次超时，会把这轮轮询拖到
                 * 十几秒，其它设备的音量条跟着一起卡住。
                 */
                val ids = _activeIds.value.filter { (failures[it] ?: 0) < maxFailures }
                if (ids.isEmpty()) continue
                coroutineScope {
                    ids.forEach { id ->
                        launch {
                            val target = targets[id] ?: return@launch
                            runCatching { applyVolume(id, target.readVolume()) }
                        }
                    }
                }
            }
        }
    }

    private fun stopVolumePolling() {
        volumeJob?.cancel()
        volumeJob = null
    }

    private fun applyVolume(id: String, volume: LanVolume) {
        // 只在真读到音量时才写回：`Unknown` 写回去会把卡片上已有的数字抹成「-」。
        if (volume.volume == null && volume.mute == null) return
        _volumes.update { it + (id to volume) }
    }

    /* ---------------- 杂项 ---------------- */

    /** 统一曲目 → 投送输入。两个协议的需求完全一样，所以只写一份。 */
    fun toInput(
        track: UnifiedTrack,
        lyric: List<LyricLine> = playbackCenter.state.value.lyric,
    ): LanTrackInput? {
        // 渲染器要从 CDN 直接取音频，必须有一个可解析的来源。
        val source = track.primarySource ?: return null
        if (source.id.isBlank()) return null
        return LanTrackInput(
            key = track.key,
            title = track.title,
            artist = track.artistText,
            album = track.album.name,
            cover = track.album.cover,
            durationMs = track.durationMs,
            platform = source.platform.id,
            id = source.id,
            vip = track.vip,
            /*
             * 歌词从播放器状态里取。
             *
             * 播放器那边已经解析过了（逐字、翻译都合并进 `LyricLine`），
             * 直接复用，不再单独请求一次歌词接口——那样既慢又可能拿到
             * 不同版本（缓存命中与否会给出不同结果）。
             *
             * 只有妙播用得到：DLNA / Cast 的元数据字段里没有歌词，
             * 那两个协议会忽略这个字段。
             */
            lyric = lyric,
        )
    }

    /**
     * 把所有会话关掉。
     *
     * 应用退出 / 用户关掉全部协议时调。这里**不**调 `playbackCenter.play()`：
     * 那是在退出应用，不该突然出声。
     */
    fun dispose() {
        /*
         * 解除投送静音：静音是写在控制器上的（`controller.volume = 0`），
         * 不解除的话下次启动播放器是静音的，用户会以为「没声音了」。
         */
        playbackCenter.setCastingSilent(false)
        stopPolling()
        stopVolumePolling()
        stopTrackWatch()
        /*
         * **常驻监听也必须关。**
         *
         * 它们各自持有一个 UDP socket 和一把 `WifiManager.MulticastLock`。
         * 不关的话：socket 一直绑着 1900 / 5353（下次启动 bind 会失败，
         * `watch` 静默退化成空操作），组播锁一直持有（Wi-Fi 芯片无法进省电，
         * 后台耗电明显上升）。
         */
        dlnaWatcher?.let { runCatching { it.close() } }
        dlnaWatcher = null
        miplayWatcher?.let { runCatching { it.close() } }
        miplayWatcher = null
        watchedDlna.clear()
        for ((_, target) in targets) {
            scope.launch { runCatching { target.release() } }
        }
        targets.clear()
        evidence.clear()
        scanBuffer.clear()
        prefetching.clear()
        failures.clear()
        occupancy.clear()
        _devices.value = emptyList()
        _activeIds.value = emptyList()
        _nowPlaying.value = emptyMap()
        _lostIds.value = emptySet()
        _volumes.value = emptyMap()
        castingKey = null
    }
}
