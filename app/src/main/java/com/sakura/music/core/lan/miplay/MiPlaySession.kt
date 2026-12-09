package com.sakura.music.core.lan.miplay

import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 一次小米妙播投送会话。
 *
 * 完整流程：
 *
 * ```
 *  1. 连 8899 + Legacy/Safety 认证
 *  2. 起本地 TCP listener（等设备反向连）
 *  3. 起 UDP TimerServer（WFD 时钟对齐）
 *  4. SET_PLAY_SOURCE → SET_MIRROR_KEY → OPEN
 *  5. 等反向 TCP（第一条是 RTSP 控制通道）
 *  6. RTSP 握手（M1..M5 + SETUP + PLAY）
 *  7. 发 TIME_OFFSET（起播时钟基准）
 *  8. 起 RTSP 运行期应答 / 进度上报 / 心跳
 *  9. 推流循环：AU → ADTS → PES → TS → RTP → interleaved
 * ```
 *
 * ## 安卓端与桌面端的两处本质差异
 *
 * 1. **音频编码在本机进程内做**（[MiPlayEncoder]），不依赖渲染进程。
 *    桌面端靠 Electron 的 WebCodecs，安卓没有等价物，只能用 MediaCodec。
 * 2. **`localIp` 必须显式指定**。桌面端可以从 socket 的 `localAddress` 读，
 *    安卓在 Wi-Fi 与蜂窝并存时 `Socket.localAddress` 可能返回蜂窝地址，
 *    那条地址设备根本连不到——所以要由调用方从 `WifiManager` 那边传进来。
 */
class MiPlaySession(
    private val targetHost: String,
    private val localIp: String,
    private val sourceName: String,
    private val scope: CoroutineScope,
) {

    /** 会话阶段。UI 用它区分「连接中」和「真的在放」。 */
    enum class Phase {
        IDLE, CONNECTING, BOOTSTRAPPING, WAITING_REVERSE, RTSP_HANDSHAKE, STREAMING, STOPPED, ERROR
    }

    @Volatile
    var phase: Phase = Phase.IDLE
        private set

    @Volatile
    var error: String? = null
        private set

    /** 设备音量（0..100）。握手后读一次，之后跟着 NOTIFY 和 setVolume 更新。 */
    val volume: Int? get() = control?.volume

    /**
     * 这条会话还能不能用来换曲。
     *
     * 只看 `phase == STREAMING` 不够：socket 可能已经断了，但 `phase` 还没被
     * 读泵改成 ERROR（读泵是异步的，中间有个窗口）。这时候复用会话换曲，
     * 元数据和 AU 全写进一个死 socket，用户看到的是「切歌后彻底没声音」。
     *
     * 所以同时检查 `stopped` 和 socket 是否真的连着。
     */
    val isAlive: Boolean
        get() = !stopped.get() &&
            phase == Phase.STREAMING &&
            (rtspSocket?.isConnected == true && rtspSocket?.isClosed == false)

    /** 设备元数据。握手后读一次。 */
    val deviceInfo: MiPlayDeviceInfo? get() = control?.deviceInfo

    @Volatile
    var paused: Boolean = false
        private set

    /** 这首的 AU 是否已全部推出。 */
    @Volatile
    private var sourceEnded = false

    /** 这首是否已经播完（所有 AU 送完且都播到了）。 */
    @Volatile
    var finished: Boolean = false
        private set

    /** 起播延迟（微秒）。设备缓冲这一段时间后才真正出声。 */
    var playbackDelayUs: Long = DEFAULT_DELAY_US

    /*
     * 下面这几个都跨协程访问（`start()` 里赋值，推流 / 心跳 / 保活 / 轮询协程里读），
     * 全部 `@Volatile`。少加一个的后果是那个协程可能永远看到 null：
     * 推流循环读到 `audioOut == null` 就 `break`，会话静默死掉，日志里什么都没有。
     */
    @Volatile
    private var control: MiPlayControl? = null

    @Volatile
    private var listener: ServerSocket? = null

    @Volatile
    private var timerServer: TimerServer? = null

    @Volatile
    private var rtspConfig: MiPlayRtsp.SourceConfig? = null

    @Volatile
    private var rtspSocket: Socket? = null

    /**
     * RTSP / 音频通道的**写锁**。
     *
     * 单连接模式下 `audioSocket === rtspSocket`，有三条路径会在不同线程往同一个
     * fd 上写：
     *
     * - `streamLoop`（推流协程）：每个 AU 的 RTP 帧；
     * - `sendTimeOffset`：切歌 / seek（`load` 所在的 IO 线程）、恢复播放（UI 线程）、
     *   首帧兜底（推流协程）；
     * - `startRtspKeepalive`（保活协程）：应答设备的 OPTIONS / GET_PARAMETER。
     *
     * `SocketOutputStream.write` 不是原子的：两条线程同时写会把字节**交错**在
     * 一起——设备收到半个 RTP 包加半条 RTSP 消息，轻则丢帧，重则整条流错位。
     * 表现是偶发的「卡一下」甚至断流，而且只在切歌 / 暂停恢复 / 设备发 OPTIONS
     * 撞在一起的时刻出现，最难查。
     *
     * 写的数据量都很小（一帧 ~1.4KB、一条 RTSP 几十字节），一把锁的争用可以忽略。
     */
    private val writeLock = Any()

    /**
     * 握手读泵已经读到、但还没被消费的字节。
     *
     * 交接给运行期保活泵。丢掉的话，设备在 PLAY 之后立刻发的第一条 OPTIONS
     * 就永远没人应答——它会重发，但重发也有概率正好落在交接窗口里。
     */
    @Volatile
    private var rtspLeftover: ByteArray = ByteArray(0)

    @Volatile
    private var audioSocket: Socket? = null

    @Volatile
    private var audioOut: OutputStream? = null

    @Volatile
    private var auxSocket: Socket? = null

    /**
     * 打包状态。
     *
     * `@Volatile` 是必需的：`setSampleRate()` 由**编码协程**调用（它才知道真实
     * 采样率），而 `streamLoop()` 在另一个协程里读。不加的话推流协程可能一直
     * 看到旧的 null 或旧的采样率——ADTS 头里的采样率索引错了，设备会按错误
     * 速率解码，整首歌变调。
     */
    @Volatile
    private var packetizer: MiPlayPacketizer.State? = null

    /**
     * 媒体时间轴起点（微秒）：媒体 PTS=0 对应的播放位置。
     *
     * `@Volatile`：由 `seekToStart()`（UI / 轮询线程）写，由 `streamLoop()`
     * 和 `currentPositionMs()`（推流协程 / 轮询线程）读。不加的话推流协程可能
     * 一直用旧的基准算 PTS，而设备那边 TIME_OFFSET 已经按新基准发过了——
     * 音画错位到没法听。
     */
    @Volatile
    private var basePositionUs: Double = 0.0

    /** 已送出的 AU 数。 */
    @Volatile
    private var sentCount: Int = 0

    /** 最后一次真正写出 AU 的墙钟时刻（微秒）。播完判定要用。 */
    @Volatile
    private var lastSendUs: Long = 0

    /**
     * 需要重锚推流节奏基准。
     *
     * `seekToStart` / `resume` 把 `sentCount` 清零后置真，推流循环看到它就把
     * `tStart` 平移到当前时刻。不这么做的话，`index` 归零而 `tStart` 还停在
     * 起播时刻，`waitMs` 恒为负 → 等待被完全跳过 → 积压的 AU 瞬间全灌进 socket。
     */
    /**
     * 需要重锚节奏基准。
     *
     * **必须 `@Volatile`。** 写方是 UI 线程（`seekToStart` 拖进度条、
     * `resume` 恢复播放、`switchToTrack` 切歌），读方是推流协程。
     * 没有 `@Volatile` 时 JMM 不保证推流协程能看到这次写入——它可能
     * 一直读到缓存的 `false`，于是：
     *
     * - `tStart` 不重锚，节奏公式里 `index` 已经归零而基准还是旧的；
     * - `targetMs` 落在过去，`waitMs` 恒为负 → 不等待；
     * - 队列里的 AU 被全速灌进 socket；
     * - 设备缓冲堆满，为了「按时播完」加速追赶。
     *
     * 表现就是切歌后**先静十几二十秒，然后猛地窜出来**。这个 bug 是间歇性的
     * （取决于 JIT 和 CPU 缓存），所以「有时候好有时候坏」。
     */
    @Volatile
    private var pendingReanchor: Boolean = false

    /**
     * 这次重锚是不是「热 seek」（拖动进度条）。
     *
     * 决定 `runway` 给多少：
     * - 热 seek：链路一直在 streaming、电视缓冲满 → runway 降到 2，不白等；
     * - 切歌 / 暂停恢复：新曲目或缓冲状态未知 → 给完整 runway。
     *
     * 桌面端 `session.ts` 用 `this.hotSeek` 做同一件事。
     */
    @Volatile
    private var hotSeek: Boolean = false

    /** 最后一次上报给设备的位置（毫秒）。暂停时冻结在这里。 */
    @Volatile
    private var lastReportedPositionMs: Long = 0

    /**
     * 节奏基准（毫秒）：第 0 帧「本应」在哪个墙钟时刻送出。
     *
     * 节奏公式是 `targetMs = tStart + (index + runway) * auUs`。
     * 重锚（seek / 切歌 / 暂停恢复）和暂停平移都会改它，所以必须是成员字段
     * 而不是 `streamLoop` 的局部变量。
     */
    @Volatile
    private var tStart: Long = System.currentTimeMillis()

    /**
     * 当前承诺给设备的 `TIME_OFFSET`（微秒）：PTS=0 落在哪个墙钟时刻。
     *
     * 设备算播放点用 `位置 = base + (now - timeOffsetUs)`。暂停恢复时要把
     * 它按暂停时长平移，否则设备会认为暂停那段时间也过去了——详见 [resume]。
     */
    @Volatile
    private var timeOffsetUs: Double = 0.0

    /**
     * 按下暂停的时刻（微秒）。0 表示当前没有暂停基准。
     *
     * 恢复时用 `now - pausedAtUs` 算平移量。`seekToStart()` 会把它清零，
     * 因为 seek 自己会重设 `TIME_OFFSET`，再用旧基准平移就补多了。
     */
    @Volatile
    private var pausedAtUs: Double = 0.0

    /** 这首的总时长（毫秒）。0 表示未知。 */
    @Volatile
    private var durationMs: Long = 0

    /** 诊断：AU 丢弃只打前几次，避免刷爆日志。 */
    @Volatile
    private var dropCount = 0

    @Volatile
    private var loggedStopDrop = false

    @Volatile
    private var loggedNullQueueDrop = false

    private var auQueue: Channel<ByteArray>? = null
    private var streamJob: Job? = null
    private var heartbeatJob: Job? = null
    private var positionJob: Job? = null
    private var keepaliveJob: Job? = null

    /** 一个 AU 的墙钟时长（微秒），跟着实际采样率走。 */
    @Volatile
    private var auUs: Double = MiPlayPacketizer.AU_US

    private val stopped = AtomicBoolean(false)

    /* ============================================================
     * 启动
     * ============================================================ */

    /**
     * 走完握手，进入 streaming。
     *
     * 抛异常时 [phase] 已是 ERROR，[error] 有原因，调用方直接展示。
     */
    suspend fun start(volume: Int? = null) {
        try {
            phase = Phase.CONNECTING

            // 1. 8899 控制通道 + 完整认证
            val ctl = MiPlayControl.connect(targetHost, scope)
            control = ctl
            /*
             * 设备侧音量变化回调。
             *
             * 设备用遥控器改音量时推 `0x0022 NOTIFY`（`06 'volume' 07 u32be`），
             * 读泵解出来后就调这里。上层不用等 1.5 秒轮询，数字立刻跟着动。
             */
            ctl.onVolumeChanged = { v -> if (v > 0) savedVolume = v }

            phase = Phase.BOOTSTRAPPING
            ctl.bootstrapLegacy(sourceName)

            // 2. 本地 listener（等设备反向连）
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(InetAddress.getByName(localIp), 0))
            listener = ss
            val reversePort = ss.localPort

            // 3. UDP TimerServer（WFD 时钟对齐）
            timerServer = TimerServer(localIp).also { it.bind(); it.start(targetHost) }

            // 4. 三帧业务消息：来源 → 媒体密钥 → OPEN
            ctl.preparePlayback()
            /*
             * 媒体密钥由**发送端随机生成**，不是从数据库或四元组推导。
             * 不发这一帧，电视没有解密媒体的凭据，反向连接即使建得起来
             * 也不会真正出声。
             */
            ctl.setMirrorKey(
                mediaAuthKey = MiPlayAuth.randomHex16(),
                streamKey = MiPlayAuth.randomHex16(),
                streamIv = MiPlayAuth.randomHex16(),
                wlanIp = localIp,
            )
            ctl.sendOpen(localIp, reversePort)

            // 5. 等反向 TCP
            phase = Phase.WAITING_REVERSE
            val socks = acceptReverse(ss)
            if (socks.isEmpty()) throw MiPlayException("设备没有回连（OPEN 之后 10 秒无连接）")
            rtspSocket = socks[0]

            // 6. RTSP 握手
            phase = Phase.RTSP_HANDSHAKE
            val sessionId = (100_000_000..999_999_999).random().toString()
            val cfg = MiPlayRtsp.SourceConfig(localIp, timerServer!!.port, sessionId)
            rtspConfig = cfg
            packetizer = MiPlayPacketizer.State()
            /*
             * **先拍快照再握手。**
             *
             * `socks` 是 `MutableList`，后台 accept 协程还在往里加（设备的
             * Aux/Audio 两条连接是 RTSP 交互过程中陆续到的）。握手里要
             * `forEachIndexed` 遍历它——遍历期间被另一个线程修改会直接抛
             * `ConcurrentModificationException`，握手当场失败。
             *
             * 而握手本来也只关心「此刻有哪些连接」，快照正是它需要的语义：
             * 握手过程中新到的连接由后台 accept 收进 `socks`，握手结束后
             * 再从最新的 `socks` 里取音频通道。
             */
            val handshakeSocks = synchronized(socks) { socks.toList() }
            runRtspHandshake(cfg, handshakeSocks)

            /*
             * 音频通道：最后到的那条。只有一条时就用同一条（单连接 interleaved）。
             *
             * 取的是**握手之后**的最新列表——Aux/Audio 两条连接正是在握手
             * 过程中到的，用握手前的快照会漏掉它们，退化成单连接模式。
             *
             * **但如果握手时已经按 MultiPort 认领过音频通道，就不要覆盖。**
             * 平板（audio-display 类）的音频在**指定端口**那条连接上，而不是
             * 「最后 accept 到的那条」；accept 顺序不保证，`last()` 很可能拿到
             * 的是 image/aux 通道——往那里写音频，设备一个字节都收不到，
             * 表现是「握手全过、连接全通、就是没声音」。
             */
            val finalSocks = synchronized(socks) { socks.toList() }
            if (audioSocket == null) {
                audioSocket = finalSocks.last()
            }
            audioOut = audioSocket!!.getOutputStream()
            if (finalSocks.size >= 2 && auxSocket == null) {
                auxSocket = finalSocks.firstOrNull { it !== audioSocket }
            }

            // 7. 起播时钟基准（由调用方紧接着的 seekToStart 宣告）
            phase = Phase.STREAMING
            val nowUs = nowUs()
            /*
             * **这里不发 TIME_OFFSET，等 `seekToStart()` 发。**
             *
             * 握手完成时我们还不知道这一首要投到第几秒（`basePositionUs`）、
             * 首帧什么时候能编出来。此刻按「现在 + 800ms」宣告，编码慢一点
             * （打开解码器、读 moov、初始化 MediaCodec，实测 115ms 起，
             * 大文件几秒都可能）设备就会到点没音频可播；等音频终于到时，
             * 那些帧相对 TIME_OFFSET 已经「迟到」，设备为了按排程播完会
             * **加速播放**——就是用户说的「前面很快的加速」。
             *
             * `MiPlayTarget.load()` 在 `start()` 返回后立刻调 `seekToStart()`，
             * 那里会按真实的起点宣告一次；`streamLoop` 的首帧分支只在编码
             * 真的慢到把余量吃掉时才兜底重发。
             */
            lastSendUs = nowUs

            // 8. 运行期应答 / 进度 / 心跳
            startRtspKeepalive(cfg, rtspSocket!!)
            startPositionReporting(ctl)
            startHeartbeat(ctl)

            /*
             * 9. 音量：**只有调用方明确给了才发。**
             *
             * 没传就默认 100 等于每次投送都把设备音量强行拉到满，用户原本
             * 调到 30 也会被覆盖，而且 `setVolume` 会写回本地记录，
             * 把刚读到的真实值冲掉（表现是「刚连上有值，几秒后变了」）。
             * 没指定就保留设备当前音量，这才是用户期待的默认行为。
             */
            if (volume != null) {
                ctl.setVolume(volume.coerceIn(0, MiPlayProtocol.VOLUME_CAP))
            } else {
                /*
                 * 没指定音量时**主动读一次**设备当前值。
                 *
                 * 不读的话 `savedVolume` 一直是初始的 0，而音量面板打开时
                 * 拿到的就是 0——滑杆显示在最左边，用户以为设备静音了，
                 * 其实设备在正常出声。读完 `savedVolume` 才是真实值。
                 */
                runCatching {
                    val v = ctl.getVolume()
                    if (v != null) savedVolume = v
                }
            }

            // 10. 起推流循环
            /*
             * 队列容量：一首 5 分钟的歌约 13800 个 AU（46/秒）。
             *
             * 给 256（约 5.5 秒音频）而不是无界：编码比推流快两个数量级，
             * 无界队列会让整首歌（十几 MB）一直躺在内存里。256 加上
             * `pushAu` 的挂起背压，内存占用恒定在几 MB，编码协程会被自然地
             * 节流到和推流同速。
             */
            auQueue = Channel(256)
            streamJob = scope.launch(Dispatchers.IO) { streamLoop() }
        } catch (e: Exception) {
            error = e.message ?: e.toString()
            phase = Phase.ERROR
            cleanup()
            throw e
        }
    }

    /**
     * 等设备反向连接。
     *
     * 第一条必须等住（RTSP 控制通道），剩下的 Aux/Audio 会在 RTSP 交互过程中
     * 陆续到（实测 M3 GET_PARAMETER 之后才齐），所以起后台 accept 继续收，
     * 同时开始握手——不能等齐再握手，设备在等我们发 M1。
     */
    private suspend fun acceptReverse(ss: ServerSocket): MutableList<Socket> {
        val socks = mutableListOf<Socket>()

        /*
         * 第一条必须等住（RTSP 控制通道），10 秒超时。
         *
         * **`accept()` 是阻塞调用，`withTimeoutOrNull` 对它的取消无效**——
         * 超时之后协程返回了，但底层线程还卡在 `accept` 上，之后设备真连进来
         * 时被这个已经「放弃」的调用接走，而它返回的值没人要。
         *
         * 正确做法是用 `soTimeout` 让 `accept` 自己抛 `SocketTimeoutException`，
         * 这样超时是**真实生效**的，不会留下一个挂着等连接的线程。
         */
        val deadline = System.currentTimeMillis() + REVERSE_ACCEPT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline && !stopped.get()) {
            ss.soTimeout = 500
            val s = runCatching { ss.accept() }.getOrNull()
            if (s == null) {
                // 500ms 内没连进来：回到循环头重新判 deadline。
                // 这里**不能**用 `continue` 加 `?:` 的短路写法，否则
                // `getOrNull()` 返回 null 时会跳过 deadline 判断。
                continue
            }
            s.tcpNoDelay = true
            socks.add(s)
            break
        }
        if (socks.isEmpty()) return socks

        // 后台继续收，最多再等 5 秒
        scope.launch(Dispatchers.IO) {
            val bgDeadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < bgDeadline && !stopped.get()) {
                ss.soTimeout = 500
                val s = runCatching { ss.accept() }.getOrNull()
                if (s == null) continue
                s.tcpNoDelay = true
                synchronized(socks) { socks.add(s) }
            }
        }
        return socks
    }

    /* ============================================================
     * RTSP 握手
     * ============================================================ */

    private suspend fun runRtspHandshake(cfg: MiPlayRtsp.SourceConfig, socks: List<Socket>) {
        val control0 = rtspSocket ?: throw MiPlayException("rtsp socket 缺失")
        val out = control0.getOutputStream()

        /**
         * 在所有 socket 里扫完整 RTSP 消息。
         *
         * 设备的三条反向连接里，RTSP 控制消息**可能出现在任意一条**上
         * （平板会把 SETUP/PLAY 发到数据连接），只读 `socks[0]` 会漏。
         */
        val buffers = socks.map { ByteArray(0) }.toMutableList()
        val lock = Any()

        /**
         * 握手期的读泵。
         *
         * **必须在握手结束后全部取消。**
         *
         * `startRtspKeepalive` 也要读同一条 socket（运行期的 OPTIONS /
         * GET_PARAMETER）。两个协程同时 `read` 同一条 `InputStream` 是数据竞争：
         * 内核会把字节随机分给其中一个，握手泵拿到的那部分直接丢进
         * `buffers` 而**没有任何人再消费它**——保活泵收不到请求，设备发几次
         * OPTIONS 没人应就判定会话失效，十几秒后主动断开。
         *
         * 表现是「播十几秒就退出」，而日志里握手是成功的。
         */
        val pumpJobs = mutableListOf<Job>()

        fun pump(socket: Socket, index: Int) {
            pumpJobs.add(
                scope.launch(Dispatchers.IO) {
                    val buf = ByteArray(8192)
                    try {
                        val input: InputStream = socket.getInputStream()
                        while (!stopped.get() && currentCoroutineContext().isActive) {
                            val n = input.read(buf)
                            if (n < 0) break
                            synchronized(lock) {
                                buffers[index] = buffers[index] + buf.copyOf(n)
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            )
        }
        socks.forEachIndexed { i, s -> pump(s, i) }

        /** 摘掉握手泵，把已经读到但没消费的字节留给保活泵。 */
        fun stopPumps() {
            pumpJobs.forEach { it.cancel() }
            pumpJobs.clear()
        }

        suspend fun readMessage(timeoutMs: Long): MiPlayRtsp.Message {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                synchronized(lock) {
                    for (i in buffers.indices) {
                        val parsed = runCatching { MiPlayRtsp.parse(buffers[i], 0) }.getOrNull()
                        if (parsed != null) {
                            buffers[i] = buffers[i].copyOfRange(parsed.consumed, buffers[i].size)
                            return parsed.message
                        }
                    }
                }
                delay(20)
            }
            throw MiPlayException("RTSP 握手超时（等消息 ${timeoutMs}ms）")
        }

        // M1: 我们发 OPTIONS（带 timer_server_port）
        out.write(MiPlayRtsp.m1Options(cfg))
        out.flush()

        // M2: 等音箱的 OPTIONS 或对 CSeq=1 的 200
        var gotOk = false
        var gotReq = false
        while (!(gotOk && gotReq)) {
            val msg = readMessage(30_000)
            when {
                msg.startLine.startsWith("RTSP/1.0 200") && msg.cseq == 1 -> gotOk = true
                msg.startLine.startsWith("OPTIONS") -> {
                    gotReq = true
                    out.write(MiPlayRtsp.optionsResponse(cfg, msg.cseq, false))
                    out.flush()
                }
            }
        }

        // M3: GET_PARAMETER 能力协商
        out.write(MiPlayRtsp.m3GetCapabilities())
        out.flush()
        val capsMsg = readMessage(10_000)
        val capsText = String(capsMsg.body, Charsets.ISO_8859_1)
        /*
         * 能力应答只做**记录**，不因为它没写 AAC 就中断。
         *
         * 参考实现的态度：Python 只警告并继续，sound-share 完全不校验，
         * 只有 cozyting 硬校验——而它只对音箱，没考虑手机/平板。
         * 而 M4 里我们本来就**主动告诉**对端要用 AAC，不依赖它先声明。
         */
        val hasV1 = Regex("wfd_audio_codecs\\s*:").containsMatchIn(capsText)
        val hasV2 = capsText.contains("wfd_audio_codecs_v2")
        if (!capsText.contains("AAC 00000001") && !capsText.contains("15 3")) {
            Log.d(TAG, "$targetHost 对端未声明 AAC 00000001（继续，M4 会主动指定）")
        }

        // M4: 指定 codec + TCP interleaved
        out.write(MiPlayRtsp.m4SetParams(cfg, hasV1, hasV2))
        out.flush()
        val m4 = readMessage(5_000)
        if (!m4.startLine.contains(" 200 ")) throw MiPlayException("M4 失败: ${m4.startLine}")

        // M5: 触发 SETUP
        out.write(MiPlayRtsp.m5TriggerSetup())
        out.flush()
        val m5 = readMessage(5_000)
        if (!m5.startLine.contains(" 200 ")) throw MiPlayException("M5 失败: ${m5.startLine}")

        // 等 SETUP
        val setup = readMessage(15_000)
        if (!setup.startLine.startsWith("SETUP")) {
            throw MiPlayException("期望 SETUP，收到 ${setup.startLine}")
        }

        /*
         * MultiPort：手机/平板（audio-display 类）用**独立的音频连接**。
         *
         * 音箱/电视的 SETUP 只有 `Transport: RTP/AVP/TCP;interleaved=0-1`，
         * 音频直接走 RTSP 那条 TCP 的 interleaved 通道。
         *
         * 平板（版本串形如 `2.1.5071614`）会多带 `MultiPort: image_port=P1;multi_port=P2`，
         * P1/P2 是**设备侧本地端口**，即设备反向连到我们时用的源端口。
         * 我们已经在 accept 那批连接里，只是不知道哪条是音频——按 remotePort
         * 认领即可，**不要主动外连**（设备并没有在 P1/P2 上监听）。
         */
        val multiPort = setup.header("multiport").orEmpty()
        if (multiPort.isNotEmpty()) {
            val audioPort = parseMultiPortField(multiPort, "multi_port")
            if (audioPort != null) {
                val claimed = claimMultiPortSocket(audioPort, socks)
                if (claimed != null) audioSocket = claimed
            }
        }

        out.write(MiPlayRtsp.setupResponse(cfg, setup.cseq, setup.header("transport").orEmpty()))
        out.flush()

        // 等 PLAY，途中跳过后端保活请求
        val play = waitForPlay(cfg, out, ::readMessage)
            ?: throw MiPlayException("等 PLAY 超时")
        out.write(MiPlayRtsp.playResponse(cfg, play.cseq))
        out.flush()

        /*
         * 握手结束，摘掉读泵。
         *
         * 从这一刻起这条 socket 归 `startRtspKeepalive` 独占——两个协程同时
         * 读同一条 `InputStream` 会把字节随机分掉，保活请求收不全，设备
         * 发几次 OPTIONS 没人应就主动断开（「播十几秒就退出」）。
         *
         * 已经读进 `buffers[0]` 但还没被 `readMessage` 消费的字节要**交给**
         * 保活泵，否则设备在 PLAY 之后立刻发的那条 OPTIONS 就丢了。
         */
        stopPumps()
        // 读泵已取消，此刻没有并发写入，直接取即可。
        val leftover = buffers[0]
        buffers[0] = ByteArray(0)
        if (leftover.isNotEmpty()) rtspLeftover = leftover
    }

    /**
     * 等 PLAY 请求，跳过途中无关的 RTSP 消息。
     *
     * SETUP 之后设备会先回我们 TIME_OFFSET 的 200 OK，然后才发 PLAY。
     * 也可能夹带 GET_PARAMETER / OPTIONS 等保活请求，都要应答掉，
     * 否则对端会一直等。
     */
    private suspend fun waitForPlay(
        cfg: MiPlayRtsp.SourceConfig,
        out: OutputStream,
        readMessage: suspend (Long) -> MiPlayRtsp.Message,
    ): MiPlayRtsp.Message? {
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            val msg = runCatching {
                readMessage(maxOf(200, deadline - System.currentTimeMillis()))
            }.getOrNull() ?: return null

            if (msg.startLine.startsWith("PLAY")) return msg
            if (msg.isResponse) continue

            when (msg.method) {
                "OPTIONS" -> out.write(MiPlayRtsp.optionsResponse(cfg, msg.cseq, true))
                "GET_PARAMETER", "VIDEO_LATENCY" -> out.write(MiPlayRtsp.genericOk(cfg, msg.cseq))
                else -> {
                    Log.d(TAG, "$targetHost 等 PLAY 期间收到未知消息: ${msg.startLine}")
                    continue
                }
            }
            out.flush()
        }
        return null
    }

    /** `MultiPort: image_port=P1;multi_port=P2` 里取某个字段。 */
    private fun parseMultiPortField(header: String, field: String): Int? =
        Regex("$field\\s*=\\s*(\\d+)").find(header)?.groupValues?.get(1)?.toIntOrNull()

    /** 按设备侧源端口认领已 accept 的连接。认不到返回 null（退回单连接 interleaved）。 */
    private fun claimMultiPortSocket(port: Int, socks: List<Socket>): Socket? {
        val claimed = setOfNotNull(rtspSocket, auxSocket)
        return socks.firstOrNull { it !in claimed && it.port == port }
    }

    /* ============================================================
     * 运行期
     * ============================================================ */

    /**
     * 应答运行期 RTSP 请求，防止设备主动断开会话。
     *
     * **这是关键缺失**：没有这个循环，设备发来的 OPTIONS / GET_PARAMETER /
     * TEARDOWN 都没人应答，几秒到十几秒后它就判定会话失效直接断开——
     * 表现为「播了一会儿就退出」。
     *
     * `VIDEO_LATENCY` 是设备上报的渲染延迟，不是请求，直接忽略。
     */
    private fun startRtspKeepalive(cfg: MiPlayRtsp.SourceConfig, socket: Socket) {
        keepaliveJob = scope.launch(Dispatchers.IO) {
            // 接着握手读泵留下的半包继续处理
            var buf = rtspLeftover
            rtspLeftover = ByteArray(0)
            val chunk = ByteArray(4096)
            val input = socket.getInputStream()
            val out = socket.getOutputStream()
            try {
                /*
                 * **不要用 `withTimeoutOrNull` 包 `input.read`。**
                 *
                 * 那是个阻塞的 JDK 调用，协程的取消对它无效：超时之后协程
                 * 表面返回了，实际线程还卡在 `read` 上，下一次循环又开一个新
                 * 的——每 200ms 泄漏一个线程，而且多条线程同时读同一条
                 * `InputStream` 会把字节随机分掉。跑几分钟就是几百个线程
                 * 加一堆乱序数据。
                 *
                 * 正确做法是让它**一直阻塞在 `read` 上**，靠 `socket.close()`
                 * 打断（`cleanup()` 会调）。这也是桌面端 `data` 事件的语义：
                 * 有数据就来，没数据就等。
                 */
                while (!stopped.get() && isActive) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    if (n > 0) buf += chunk.copyOf(n)

                    while (true) {
                        val parsed = runCatching { MiPlayRtsp.parse(buf, 0) }.getOrNull() ?: break
                        buf = buf.copyOfRange(parsed.consumed, buf.size)
                        val msg = parsed.message
                        if (msg.isResponse) continue
                        if (msg.method == "VIDEO_LATENCY") continue

                        if (msg.method == "TEARDOWN") {
                            Log.d(TAG, "$targetHost 设备发来 TEARDOWN，结束投送")
                            synchronized(writeLock) {
                                out.write(MiPlayRtsp.genericOk(cfg, msg.cseq))
                                out.flush()
                            }
                            stop()
                            return@launch
                        }
                        /*
                         * 应答也要和推流、TIME_OFFSET 互斥（见 [writeLock]）：
                         * 这条 socket 在单连接模式下就是音频通道，两条线程同时写
                         * 会把 RTSP 文本掺进 RTP 帧里。
                         */
                        synchronized(writeLock) {
                            if (msg.method == "OPTIONS") {
                                out.write(MiPlayRtsp.optionsResponse(cfg, msg.cseq, true))
                            } else {
                                out.write(MiPlayRtsp.genericOk(cfg, msg.cseq))
                            }
                            out.flush()
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 进度上报。
     *
     * 设备的进度条只认 `SET_POSITION(0x0056)`。不发这个命令，播放卡片上
     * 就只有歌名歌手而没有进度——和实际现象一致。
     *
     * 上报**原始 PTS**，不扣缓冲：参考实现就是 `position_ms = int(pts_us / 1000)`。
     * 扣掉 `playbackDelayUs` 会让上报值比设备实际播放点小 1 秒多，
     * 设备拿这个数字驱动歌词滚动 → 歌词整体滞后、从头就错。
     */
    private fun startPositionReporting(ctl: MiPlayControl) {
        positionJob = scope.launch(Dispatchers.IO) {
            while (!stopped.get() && isActive) {
                delay(POSITION_INTERVAL_MS)
                if (paused) continue
                runCatching {
                    val pos = currentPositionMs()
                    lastReportedPositionMs = pos
                    ctl.setPosition(pos)
                }
            }
        }
    }

    /**
     * 心跳 + 存活检测。
     *
     * **存活检测是「设备退出之后还在往下放」的根治点。** 用户从电视上切走
     * App 时，电视那边的播放器停了，但 TCP 连接还在——我们继续写音频照样
     * 成功，socket 一声不响。设备正常时每秒回 `SET_POSITION_ACK`、
     * 每 5 秒回 `HEARTBEAT_ACK`，所以「超过两个心跳周期什么都没收到」
     * 就是明确的异常信号。
     */
    private fun startHeartbeat(ctl: MiPlayControl) {
        heartbeatJob = scope.launch(Dispatchers.IO) {
            while (!stopped.get() && isActive) {
                delay(HEARTBEAT_INTERVAL_MS)

                /*
                 * **只在真正推流中才做存活检测。**
                 *
                 * 握手阶段（`CONNECTING`/`BOOTSTRAPPING`/`WAITING_REVERSE`/
                 * `RTSP_HANDSHAKE`）设备还没开始回 ACK，`lastReceivedAt` 可能
                 * 还是 0 或者停留在挑战帧那一刻。这时候按 15 秒判定「无响应」
                 * 是误判——设备只是在等我们发 OPEN。
                 *
                 * 实测换歌时，`load()` 里下载 + 重编码要十几秒，旧会话已经
                 * `stop()`、新会话还在握手，正好落进这个窗口。
                 */
                if (phase != Phase.STREAMING) {
                    runCatching { ctl.heartbeat(currentPositionMs()) }
                    continue
                }

                val lastRecv = ctl.lastReceivedAt
                if (lastRecv > 0 && System.currentTimeMillis() - lastRecv > LIVENESS_TIMEOUT_MS) {
                    Log.d(TAG, "$targetHost 控制通道 ${LIVENESS_TIMEOUT_MS / 1000} 秒无响应，判定已退出")
                    fail("设备无响应（可能已退出播放）")
                    return@launch
                }
                runCatching { ctl.heartbeat(currentPositionMs()) }
            }
        }
    }

    /* ============================================================
     * 推流
     * ============================================================ */

    /**
     * 推入一个 AU（裸 AAC，不带 ADTS 头）。由 [MiPlayEncoder] 的回调驱动。
     *
     * ## 队列必须够大，而且满了要**等**，不能丢
     *
     * 编码和推流是两个完全不同的速度：
     * - 编码：一首 5 分钟的歌在手机上 3~6 秒编完，即 **数千 AU/秒**；
     * - 推流：按墙钟节奏，**46 AU/秒**（1024 samples @ 44.1kHz）。
     *
     * 所以 `load()` 之后几秒内编码就全跑完了，剩下的 AU 全堆在队列里慢慢送。
     * 队列容量小的话（`Channel.BUFFERED` 默认 64），`trySend` 会在第 64 个之后
     * 全部返回失败——**99% 的音频被静默丢掉**，设备听到的是前 1.4 秒之后直接
     * 跳到结尾。
     *
     * 这里用 `send`（挂起）而不是 `trySend`：队列满时编码协程就停在那里等，
     * 天然形成背压。代价是编码任务会持续几十分钟（跟着播放走），但这本来
     * 就是唯一正确的行为——数据没地方放的时候就该停下来。
     */
    suspend fun pushAu(au: ByteArray) {
        if (stopped.get()) {
            if (!loggedStopDrop) {
                loggedStopDrop = true
                Log.w(TAG, "$targetHost 推流已停止，后续 AU 全部丢弃（不再重复打印）")
            }
            return
        }
        val queue = auQueue ?: run {
            if (!loggedNullQueueDrop) {
                loggedNullQueueDrop = true
                Log.w(TAG, "$targetHost auQueue 还没建好，AU 被丢弃（不再重复打印）")
            }
            return
        }
        /*
         * `send` 的失败**必须打日志**。
         *
         * 原来这里是 `runCatching { queue.send(au) }`——协程被取消时 `send`
         * 抛 `CancellationException`，`runCatching` 把它吞得干干净净：
         * 编码侧以为「推出去了」，实际一个字节都没进队列，于是编码一路
         * 跑到尾（241 秒的音频 32 秒编完），而推流侧什么都没收到。
         */
        try {
            queue.send(au)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (dropCount++ < 3) {
                Log.w(TAG, "$targetHost 推入 AU 失败: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /**
     * 诊断用：队列里还压着多少帧、已经送出去多少帧、编码侧结束没有。
     *
     * 「播完判定不触发」这类问题，光看日志看不出是队列没空、位置没追到、
     * 还是 `sourceEnded` 压根没置位。把这些内部计数暴露出来，一行日志就能定位。
     */
    fun debugState(): String =
        "phase=$phase sent=$sentCount " +
            "sourceEnded=$sourceEnded finished=$finished paused=$paused " +
            "pos=${currentPositionMs()}ms dur=${durationMs}ms base=${(basePositionUs / 1000)}ms"

    /** 编码侧说没有更多 AU 了。 */
    fun markSourceEnded() {
        sourceEnded = true
        /*
         * 立刻判一次。
         *
         * `streamLoop` 是在「队列空」的分支里每秒调一次 `checkFinished()`，
         * 但如果队列里刚好还有几帧没送完，要等到全送完才会再判。
         * 这里先判一次，能覆盖「音频极短、AU 早已全部送出」的情况。
         *
         * 注意 `checkFinished()` 自己会检查 `auQueue.isEmpty`，所以这里
         * 提前调用是安全的——队列非空时它会直接返回。
         */
        checkFinished()
    }

    /** 设置这首的时长（毫秒），播完判定要用。 */
    fun setDuration(ms: Long) {
        durationMs = ms
    }

    /**
     * 设置实际采样率，决定 AU 墙钟时长和 ADTS 头里的采样率索引。
     *
     * ## 换曲时**不能**把 RTP 序号 / TS continuity counter 归零
     *
     * 这个函数由 `onFormat` 调用，而 `onFormat` **每首**编码任务开头都会跑一次
     * （切歌、seek 重投都算）。原来的写法是直接 `State(sampleRate, channelCount)`，
     * 于是每次切歌：
     *
     * - `rtpSeq` 从已经涨到几千的值**跳回 0**，SSRC 却还是 `0xdeadbeef`；
     * - `audioCc` / `patCc` / `pmtCc` 归零，TS 连续性断裂；
     * - `auIndex` 归零，PAT/PMT/PCR 提前重发。
     *
     * 同一个 RTP 会话里序号倒流，接收端 demuxer 会判定「大量丢包 / 顺序错乱」，
     * 严格的设备（实测红米电视这类）会 flush 音频解码器重新缓冲——表现就是
     * **切完歌头几秒一顿一顿，等序号爬回去才恢复**；宽松的设备完全不理，所以
     * 是「有些设备会卡」。桌面端 `session.ts` 的 `packetizer` 只在 `start()`
     * 里建一次（`createPacketizerState()`），切歌 / seek 都不重建，序号全程连续。
     *
     * 所以这里把计数器从旧对象**搬过去**：换采样率是为了 ADTS 头里的索引，
     * 和 RTP/TS 的连续性无关，两者不该绑在一起重置。
     */
    fun setSampleRate(sampleRate: Int, channelCount: Int) {
        auUs = 1_000_000.0 * 1024 / sampleRate
        val old = packetizer
        val fresh = MiPlayPacketizer.State(sampleRate, channelCount)
        if (old != null) {
            fresh.rtpSeq = old.rtpSeq
            fresh.audioCc.v = old.audioCc.v
            fresh.patCc.v = old.patCc.v
            fresh.pmtCc.v = old.pmtCc.v
            fresh.auIndex = old.auIndex
        }
        packetizer = fresh
    }

    /**
     * 推流主循环：按 AU 墙钟节奏写 audio socket。
     *
     * 两个时间轴要分清：
     * - **媒体时间轴**（PTS）：从 `basePositionUs` 起算，每 AU 加 `auUs`。
     *   这是流内部的时间。
     * - **墙钟时间轴**：由 TIME_OFFSET 告诉设备「PTS=0 落在哪个墙钟时刻」。
     *
     * 把 PTS 直接写成墙钟会让设备收到一个十几亿微秒的 PTS，和 TIME_OFFSET
     * 对不上，于是算出负延迟 → 不渲染。
     *
     * `runway` 是「已送出的帧比播放点领先多少帧」，全程保持不变——它决定设备
     * 手里始终压着多少缓冲，不是一个只在开头生效的预热开关。
     */
    private suspend fun streamLoop() {
        val queue = auQueue ?: return
        Log.d(TAG, "$targetHost 推流循环启动")
        try {
            /*
             * `runway` 必须可变量：热 seek 时要降到 2（见下面 `pendingReanchor` 分支）。
             *
             * 冷启动灌满 runway 是为了让电视一开始就有数据可播；而热 seek 时
             * 电视缓冲还是满的，再灌一遍等于白等 300ms——用户拖完进度条
             * 要等一会儿才有声音。
             */
            var runway = startupRunwayAus(playbackDelayUs)
            /*
             * `tStart` 和 `sentCount` 是一对：节奏公式是
             * `targetMs = tStart + (index + runway) * auUs`，其中 `index` 是
             * **绝对**的已送帧数。
             *
             * 所以任何把 `sentCount` 清零的操作（seek、切歌、恢复）都必须同步
             * 重锚 `tStart`，否则 `index` 从 0 重新开始而 `tStart` 还是旧的：
             * `targetMs` 变成「很久以前」，`waitMs` 恒为负 → 等待被完全跳过 →
             * 队列里积压的 AU 瞬间全灌进 socket。表现是「拖一下进度条，
             * 声音猛地窜出去然后卡住」。
             *
             * `@Volatile` 让推流协程能看到别的线程写的重锚值。
             *
             * 注意 `tStart` 是**成员字段**而不是局部变量：`resume()` 需要按
             * 暂停时长平移它（`tStart += pausedUs`），局部变量在协程外拿不到。
             * 见 [resume] 里那段推导。
             */
            tStart = System.currentTimeMillis()

            /*
             * **第一帧到达前不要用 `tStart` 算节奏。**
             *
             * 这个循环在 `start()` 里就起来了，但编码器是在 `start()` 返回
             * **之后**才启动的（`MiPlayTarget` 要等 `sess.start()` 结束才
             * `encodeAndPush`）。而编码器打开解码器、读 moov、初始化 MediaCodec
             * 要 100~2000ms（实测冷启动 115ms，大文件更久）。
             *
             * 这段时间队列一直是空的，循环在 `receiveCatching` 上等。等第一帧
             * 终于到达时，`tStart` 已经是「很久以前」：
             *
             * - `targetMs = tStart + (0 + runway) * auUs` 落在过去；
             * - `waitMs` 恒为负 → 不等待，把队列里已经积压的 AU **全速灌进 socket**；
             * - 设备收到一大批时间戳密集的帧，缓冲瞬间堆满；
             * - 它为了让这些帧「按时」播完，会**加速播放**去追赶。
             *
             * 用户看到的就是「前面带很快的加速」，以及「十几二十秒才出声」
             * （缓冲堆太多，设备要先吃掉一大段才开始出声）。
             *
             * 所以：**拿到第一帧时重锚 `tStart`**。这才是音频真正开始流动的时刻。
             */
            var anchored = false

            // `streamLoop` 是 suspend fun，不是 CoroutineScope——`isActive` 要显式取
            // 当前协程上下文里的那个，否则会解析到别的扩展属性上。
            while (!stopped.get() && currentCoroutineContext().isActive) {
                /*
                 * 重锚：`seekToStart` / `resume` 会把 `sentCount` 清零并把
                 * `pendingReanchor` 置真。这里减掉 `sentCount` 的补偿量——
                 * 但那时它已经是 0 了，所以等价于「从现在开始，留 runway 帧预热」，
                 * 和冷启动完全一致。
                 */
                if (pendingReanchor) {
                    pendingReanchor = false
                    /*
                     * **`tStart` 必须减掉当前的 `sentCount`。**
                     *
                     * 节奏公式是 `targetMs = tStart + (index + runway) * auUs`，
                     * 里面的 `index` 是**绝对**的已送帧数。
                     *
                     * 直接写 `tStart = now` 只有 `index == 0` 时才成立：
                     *
                     *   - **seek / 切歌**：`seekToStart()` 把 `sentCount` 清零
                     *     → 正常；
                     *   - **暂停恢复**：`sentCount` 保持不变（比如 30 秒处是
                     *     1400）→ `targetMs = now + (1400 + runway) * 21.33ms
                     *     ≈ now + 30 秒` → `waitMs` 恒为 30000 左右，被
                     *     `minOf(waitMs, 200)` 截成每帧等 200ms。
                     *
                     * 后果：恢复后推流速度从 46 AU/s 掉到 **5 AU/s**，电视的
                     * 缓冲半分钟内被抽干 → 声音一卡一卡，卡到缓冲耗尽再慢慢
                     * 补回来。
                     *
                     * 减去 `sentCount` 之后：
                     *   `targetMs = now - index*auUs + (index + runway)*auUs
                     *            = now + runway*auUs`
                     * 即「从现在开始，留 runway 帧预热」——和冷启动完全一致。
                     * 冷启动和 seek 时 `sentCount == 0`，行为不变。
                     *
                     * 这段桌面端 `session.ts:1550` 有，安卓移植时漏了。
                     */
                    tStart = System.currentTimeMillis() - (sentCount * auUs / 1000).toLong()
                    /*
                     * **热 seek 时把 runway 降到 2；切歌 / 恢复时保持完整 runway。**
                     *
                     * 三者的缓冲状态不同：
                     *
                     * - **拖动进度条（热 seek）**：链路一直在 streaming，电视
                     *   缓冲是满的，不需要重新灌。再灌一遍等于白等 300ms——
                     *   用户拖完进度条要等一会儿才出声。
                     * - **切歌**：新曲目、队列空，等于冷启动，必须灌满 runway
                     *   否则电视一开始没数据可播（「切完歌先静一下」）。
                     * - **暂停恢复**：缓冲状态不确定（可能一直压着，也可能
                     *   已被放空），按冷启动给满更稳。
                     *
                     * 所以只在 `hotSeek` 为真时才降。桌面端 `session.ts:1526`
                     * 用 `this.hotSeek` 判断，逻辑一致。
                     */
                    runway = if (hotSeek) 2 else startupRunwayAus(playbackDelayUs)
                    /*
                     * `hotSeek` 用完就复位。
                     *
                     * 它是一次性的：标记「这一次重锚算热路径」。不复位的话会一直
                     * 停在 true，之后切歌（本该冷启动、灌满 runway）也被当成热
                     * seek，只给 2 帧预热——电视一开始没数据可播，就是「切完歌
                     * 先静一下」。
                     *
                     * 桌面端 `session.ts` 在 `resumePlayback()` / `seekToStart()`
                     * 里各写一次 `hotSeek`，同样靠重锚消费。
                     */
                    hotSeek = false
                    /*
                     * 重锚之后**必须重新等首帧**。
                     *
                     * `seekToStart` / `resume` 把 `sentCount` 清零，`index` 从 0
                     * 重新开始。此时队列可能还是空的（seek 后要重新解码），
                     * 也可能已经有帧（resume）。两种情况都得让下面的
                     * 「首帧到达」分支再跑一次：它会补发 TIME_OFFSET，
                     * 把新的起播时刻告诉设备。
                     *
                     * 不重置的话，seek 之后设备还拿着旧的 TIME_OFFSET，
                     * 新推的 PTS 相对它已经「迟到」，设备就会加速追赶。
                     */
                    anchored = false
                }

                /*
                 * **暂停中不要消费队列。**
                 *
                 * 先取一帧再丢掉的话：队列被抽干，恢复时要等编码器重新产出，
                 * 这段空窗期设备的缓冲被放空，恢复后先卡一两秒才出声；
                 * 而且已经编好的 AU 被整批丢弃，音频内容有缺口。
                 *
                 * 改成在取帧**之前**就等待：队列原样保留，恢复后立刻能续上。
                 */
                if (paused) {
                    delay(100)
                    continue
                }

                val au = withTimeoutOrNull(1000) { queue.receiveCatching().getOrNull() }
                if (au == null) {
                    /*
                     * 队列空。三种情况要分开：
                     * 1. 编码侧已经完成（`sourceEnded`）→ 等最后一个 AU 播到，
                     *    然后置 finished，让上层切下一首；
                     * 2. 还在编码 → 继续等；
                     * 3. 用户切歌中 → 继续等。
                     *
                     * 无条件 continue 会让 `phase` 永远停在 STREAMING，
                     * 播完判定永远不触发，自动切下一首就永远不来。
                     */
                    if (sourceEnded) {
                        checkFinished()
                        /*
                         * 队列空 + 编码结束，但还没判成播完：每秒打一行状态。
                         *
                         * 这是「放完不切歌 → 15 秒后判失去响应」那个 bug 的唯一
                         * 可见点。没有这行日志，`checkFinished()` 不触发时整个
                         * 会话是静默的，只能靠猜。
                         */
                        if (!finished) Log.d(TAG, "$targetHost 等播完：${debugState()}")
                    }
                    continue
                }

                /*
                 * **拿到 AU 就清掉播完标记。**
                 *
                 * 这是「上一首放完之后，下一首播不出来」的根因。
                 *
                 * `finished` 一旦置真，`checkFinished()` 第一行就是
                 * `if (finished || !sourceEnded) return` —— 之后什么都不做。
                 * 而 `status()` 看到 `finished == true` 会一直报 `STOPPED`，
                 * 上层据此认为「这首还在结束状态」，于是：
                 *
                 * - 新歌的 AU 已经在推了，设备也收到了，但界面不认；
                 * - 上层不断尝试推进到下一首，而我们这边永远报「已结束」；
                 * - 表现就是「有的时候下一首播不出来」——为什么是「有的时候」：
                 *   只有在「上一首完整放到尾 → finished 置真」这条路径上才会踩到，
                 *   手动切歌走 `switchToTrack()` 会重置，所以不复现。
                 *
                 * 桌面端 `session.ts` 在同一个位置有这段（`streamLoop` 里取到
                 * AU 之后），注释是「又有数据了：说明是切歌/seek，清掉播完标记」。
                 * 安卓移植时漏了。
                 *
                 * `sourceEnded` 也要一起清：它是编码侧的信号，新歌开始编码后
                 * 编码协程会重新置位，但在它置位之前这里必须先是 false，
                 * 否则 `checkFinished()` 会在新歌刚开始时就拿旧的
                 * `sourceEnded = true` 去判「播完了」。
                 */
                if (finished) {
                    finished = false
                    sourceEnded = false
                    Log.d(TAG, "$targetHost 新数据到达，清除播完标记（续上新一首）")
                }

                val index = sentCount
                /*
                 * **第一帧到达时重锚 `tStart`。**
                 *
                 * 循环在 `start()` 里就起来了，而编码器要到 `start()` 返回之后
                 * 才启动（`MiPlayTarget` 的顺序）。这段时间 `tStart` 已经定了，
                 * 但一帧都没送出。等第一帧到达时 `tStart` 早已过期，节奏公式
                 * 算出的目标时刻全在过去 → 不等待 → 积压的 AU 全速灌进 socket
                 * → 设备缓冲堆满 → 加速追赶。
                 *
                 * 重锚之后 `targetMs = now + (0 + runway) * auUs`，节奏从这一刻
                 * 重新起算，和 TIME_OFFSET 里承诺的起播时刻对齐。
                 *
                 * 只做一次：`anchored` 置真后不再重锚，否则每帧都重锚等于没有
                 * 节奏，声音会变成无节制的全速推送。
                 */
                if (!anchored) {
                    anchored = true
                    tStart = System.currentTimeMillis()
                    /*
                     * **首帧到达时只在「这一帧真的要迟到了」时才重发 TIME_OFFSET。**
                     *
                     * 判据三个条件，和桌面端 `session.ts:1416 refreshTimeOffsetIfStale()`
                     * 逐条对齐：
                     *
                     * 1. **`sentCount == 0`**——只有 `start()` / `seekToStart()`
                     *    之后的第一帧才允许改。**恢复播放必须靠这条排除掉**：
                     *    `resume()` 已经按暂停时长平移过 `timeOffsetUs`，这里再发
                     *    一次会把它当场覆盖成 `now + 800ms`，设备收到两个互相矛盾
                     *    的时间基准，只能丢掉缓冲重新对齐——就是用户说的
                     *    「暂停后再播放卡几下」。
                     *
                     *    实测日志（旧写法）：
                     *
                     *    ```
                     *    19:37:51.369 恢复播放：TIME_OFFSET 平移 29224ms     ← 平移
                     *    19:37:51.400 首帧到达，重锚节奏基准并补发 TIME_OFFSET ← 覆盖
                     *    ```
                     *
                     * 2. **`!paused`**——`pause()` 与「首帧刚被取出来」之间有窗口，
                     *    那时 `timeOffsetUs` 还停在暂停前的值，按下面的余量算会被
                     *    判成过期并重锚，等于把用户的暂停点往后推。
                     *    `resume()` 会做正确的平移，这里不要抢它的活。
                     *
                     * 3. **余量不够**——`timeOffsetUs` 的语义是「PTS=0 落在哪个
                     *    墙钟时刻」，播了一会儿之后它**必然**在现在之前（每过一秒
                     *    就更早一秒）。所以 `timeOffsetUs <= now` 这个判据几乎永远
                     *    为真，等于「每次都重发」。
                     *
                     *    真正要问的是另一个问题：**这次宣告已经过去多久了？**
                     *    健康路径下首帧在宣告后 `runway * auUs`（约 107ms）就写出，
                     *    此时 `timeOffsetUs - now` 还剩 `delay - 107ms ≈ 693ms`。
                     *    只有当它被消耗到 `max(250ms, delay/2)` 以下，才说明编码侧
                     *    真的慢到了需要重新宣告的程度（`seekToStart` 之后要重新
                     *    打开解码器、seek 到关键帧、初始化编码器）。
                     *
                     *    这里**不能**把 `basePositionUs` 加进来：那会让「第 90 秒
                     *    起投」在编码慢几秒时算出 90 秒的余量，永远不兜底——设备
                     *    等的就是那一段。桌面端 `session.ts:1439` 也是只看
                     *    `timeOffsetUs - now`。
                     */
                    val leadUs = timeOffsetUs - nowUs()
                    val minLeadUs = maxOf(MIN_TIME_OFFSET_LEAD_US, playbackDelayUs / 2.0)
                    val stale = sentCount == 0 && !paused && leadUs < minLeadUs
                    if (stale) {
                        /*
                         * 起播时刻取 `now + playbackDelayUs`：留出设备缓冲的时间，
                         * 和 `runway` 一起保证设备手里一开始就有几百毫秒的数据。
                         */
                        val offsetUs = nowUs() + playbackDelayUs
                        sendTimeOffset(offsetUs.toDouble())
                        /*
                         * 起播点挪了，`tStart` 跟着挪：从现在开始留 runway 帧。
                         *
                         * 减掉 `sentCount` 是为了让公式里的绝对下标和节奏基准
                         * 对齐（`targetMs = tStart + (index + runway) * auUs`
                         * 推出 `now + runway * auUs`）。这条分支现在只在
                         * `sentCount == 0` 时才会进来，减法实际是 0，但保留它
                         * 才能和桌面端 `reanchor()` 的写法一致——两边公式必须
                         * 完全相同，否则以后加新路径又会跑偏。
                         */
                        tStart = System.currentTimeMillis() - (sentCount * auUs / 1000).toLong()
                        Log.d(
                            TAG,
                            "$targetHost 首帧到达且起播点已过期，重发 TIME_OFFSET" +
                                "（延迟 ${playbackDelayUs / 1000}ms，runway $runway 帧）",
                        )
                    } else {
                        /*
                         * 余量还够（绝大多数情况走这条）：不动 TIME_OFFSET，
                         * 只让节奏从「现在」起算。
                         *
                         * 恢复播放也走这条——`sentCount != 0` 直接排除了重发，
                         * `resume()` 里按暂停时长做的平移得以保留。
                         */
                        tStart = System.currentTimeMillis() - (sentCount * auUs / 1000).toLong()
                        Log.d(
                            TAG,
                            "$targetHost 首帧到达，起播点仍有效（不重发 TIME_OFFSET）" +
                                "（runway $runway 帧）",
                        )
                    }
                    lastSendUs = nowUs()
                }
                val ptsUs = basePositionUs + index * auUs
                /*
                 * 节奏：让「已送出的帧」始终领先播放点 `runway` 帧。
                 *
                 * 公式里的 `runway` 是**领先量**，不是「前 N 帧免等待」。
                 * 第 index 帧在 `tStart + (index + runway) * auUs` 时刻送出，
                 * 而它的播放时刻是 `TIME_OFFSET + index * auUs`（`TIME_OFFSET`
                 * 已经是 `tStart + playbackDelayUs`），所以设备手里始终压着
                 * `playbackDelay - runway * auUs` 的余量。
                 *
                 * 把 `runway` 在送完首帧后清零会打乱这个关系：之后每帧的目标
                 * 时刻突然提前 300ms，循环会一口气把队列里的 AU 全灌进 socket
                 * 直到追上墙钟——表现为开头猛地窜出去、然后卡住。
                 */
                val targetMs = tStart + ((index + runway) * auUs / 1000).toLong()
                val waitMs = targetMs - System.currentTimeMillis()
                if (waitMs > 0) delay(minOf(waitMs, 200))

                val out = audioOut ?: break
                /*
                 * **打包器每帧现取，不能在循环外缓存。**
                 *
                 * `setSampleRate()` 会把整个 `packetizer` 换掉（采样率决定 ADTS
                 * 头里的索引，而索引错了设备会按错误速率解码——整首歌变调）。
                 * 而它是在编码器吐出真实采样率时才调的，那时 `streamLoop`
                 * 已经在跑了。缓存一份的话会一直用默认的 48kHz 打头。
                 */
                val state = packetizer ?: break
                /*
                 * **写失败必须当成会话结束，不能吞掉。**
                 *
                 * 设备断开后 `OutputStream.write` 会抛 `IOException`（TCP RST）
                 * 或直接返回——和 Node 不同，Java 的 socket 流没有「写进缓冲
                 * 假装成功」的行为，但**上层看不到异常就等于不知道设备走了**。
                 * 而这里的异常会被外层 catch 转成 `fail()`，那才是正确路径：
                 * 上层据此摘设备，而不是让循环继续空转、进度条继续走。
                 */
                val frames = MiPlayPacketizer.packetizeAu(au, ptsUs, state, nowUs())
                /*
                 * 一整个 AU 的帧必须**连着**写完，中间不能被别的线程插进来
                 * （见 [writeLock] 的说明）。锁只包住写，不包等帧，所以不会
                 * 拖慢节奏。
                 */
                synchronized(writeLock) {
                    for (frame in frames) {
                        out.write(frame)
                    }
                    out.flush()
                }

                sentCount++
                lastSendUs = nowUs()
            }
        } catch (e: Exception) {
            if (!stopped.get()) {
                /*
                 * **异常也要走上层通知。**
                 *
                 * 只记日志的话，打包抛错（比如 AU 超过 ADTS 的 13 位长度上限）
                 * 时推流循环静默死掉，上层把它当成「这首放完了」继续切歌。
                 * 会话处于半死状态，只能靠轮询兜底。
                 */
                fail(e.message ?: "推流失败")
            }
        }
    }

    /**
     * 判断这首是不是播完了。
     *
     * 三个条件：
     * 1. 编码侧说没更多 AU 了；
     * 2. 本地队列已经空了；
     * 3. 最后一个 AU 也已经播到设备——即「已送出时长」达到了这首的时长。
     *
     * 第 3 条不能省：AU 送完不等于播完，设备那边还压着 `playbackDelayUs`
     * 的缓冲没放。
     */
    private fun checkFinished() {
        if (finished) return
        if (auQueue?.isEmpty != true) return
        // 暂停中不判播完：位置是冻结的，`sourceEnded` 可能确实为真，
        // 此时判「播完」→ 切下一首，用户按的是暂停却看到跳歌。
        if (paused) return

        /*
         * **播完判定用 `pushedPositionMs()`，不是显示位置。**
         *
         * 显示位置减掉了 `playbackDelayUs`（让进度条和耳朵对齐），拿它做判定
         * 会永远差 800ms 到不了终点——实测 `pos=251200 dur=252000` 卡死，
         * 设备播完静止，3 秒后判超时摘设备。
         *
         * 判定问的是「还有没有东西可推」，那正是 `pushedPositionMs()` 的含义。
         */
        val playedMs = pushedPositionMs()

        /*
         * **播完判定不能只看元数据时长。**
         *
         * `durationMs` 来自平台元数据，而实际编出来的音频可能比它短——
         * 实测一首歌元数据报 227 秒，解码出来只有 203 秒（差 24 秒）。
         * 只看 `durationMs` 的话 `playedMs + 100 >= totalMs` 永远不成立，
         * `finished` 永远不置位，于是：
         *
         * 1. 设备把最后一个 AU 播完就静止了；
         * 2. 我们这边还在等「播完」，不切下一首；
         * 3. 设备不再回 ACK，15 秒后存活检测判定「设备无响应」→ 摘掉设备。
         *
         * 用户看到的就是「换这首歌又不行了」——其实音频早就播完了，
         * 只是我们不肯承认。
         *
         * 所以用**实际音频长度**兜底：`sourceEnded` 为真、队列已空、
         * 且已送出全部 AU，说明音频侧已经没有东西可播了。
         */
        val audioMs = ((basePositionUs + sentCount * auUs) / 1000).toLong()
        val totalMs = when {
            durationMs > 0 -> durationMs
            else -> audioMs
        }

        /*
         * 两个条件取「或」：
         * - 播到元数据时长（正常情况）；
         * - 音频已全部送出、队列已空，且位置已经追上**实际音频长度**
         *   （元数据偏长的情况）。
         *
         * 后者要加一个缓冲余量：`sentCount` 是「已写入 socket」的帧数，
         * 设备手里还压着 `playbackDelayUs` 的缓冲没放。余量取 1 秒，
         * 比 `playbackDelayUs`（默认 800ms）略大。
         */
        val reachedMeta = playedMs + 100 >= totalMs
        val reachedAudio = sourceEnded && playedMs + 1_000 >= audioMs

        if (reachedMeta || reachedAudio) {
            finished = true
            Log.d(
                TAG,
                "$targetHost 播完（位置 ${playedMs}ms，元数据 ${totalMs}ms，" +
                    "实际音频 ${audioMs}ms，sent=$sentCount）",
            )
        }
    }

    /**
     * 设备此刻播到的位置（毫秒）——**给 UI 显示用**。
     *
     * 减掉了设备手里的缓冲，所以和耳朵听到的对得上。
     *
     * 播完判定**不能**用这个值，要用 [pushedPositionMs]（见那里的说明）。
     */
    private fun currentPositionMs(): Long {
        if (paused) return lastReportedPositionMs
        val pushed = pushedPositionMs()
        /*
         * 减掉设备手里的缓冲。
         *
         * 送出去的 AU 里，最后一小段还在设备的缓冲里没出声。不减的话进度条
         * 永远比声音快一个 `playbackDelayUs`（实测约 800ms）。
         *
         * 但不能减到起点之前：刚 seek 完缓冲还没建立，减下去会变成负数。
         */
        return maxOf(0L, maxOf(pushed - playbackDelayUs / 1000, basePositionUs.toLong() / 1000))
    }

    /**
     * 已**推送**到的位置（毫秒）——**给播完判定用**。
     *
     * 这个值不减缓冲：它回答的是「我们还有没有东西可推」，不是「设备放到哪」。
     *
     * ## 为什么必须和显示位置分开
     *
     * 原来两者是同一个函数。给显示位置减掉 `playbackDelayUs` 之后，
     * 播完判定跟着一起少了 800ms，于是：
     *
     * - `pos` 涨到 `dur - 800` 就被 `minOf(durationMs)` 钳住，永远差 800ms；
     * - `reachedMeta`（`pos + 100 >= dur`）永远不成立；
     * - `reachedAudio`（`pos + 1000 >= audioMs`）也差一点；
     * - `finished` 永远不置位 → 设备播完静止 → 不切下一首 → 15 秒后
     *   存活检测判「设备无响应」把设备摘掉。
     *
     * 实测日志：`pos=251200ms dur=252000ms finished=false`，卡了 3 秒后被判超时。
     *
     * 显示和判定是两个不同的问题，必须用两个不同的数。
     */
    private fun pushedPositionMs(): Long {
        if (sentCount == 0) return (basePositionUs / 1000).toLong()

        var playingUs = basePositionUs + sentCount * auUs

        /*
         * AU 送完之后播放点要按墙钟继续往前走。
         *
         * 只用 `sentCount` 的话，最后一个 AU 送出去之后它就冻住了，
         * 播完判定永远不成立，自动切下一首就永远不触发。
         */
        if (sourceEnded) {
            playingUs += maxOf(0.0, (nowUs() - lastSendUs).toDouble())
            if (durationMs > 0) playingUs = minOf(playingUs, durationMs * 1000.0)
        }
        return maxOf(0L, playingUs.toLong() / 1000)
    }

    /* ============================================================
     * 控制
     * ============================================================ */

    /** 播放位置（毫秒）。UI 读这个显示进度。 */
    fun positionMs(): Long = currentPositionMs()

    /** 时长（毫秒）。0 表示未知。 */
    fun durationSeconds(): Double = durationMs / 1000.0

    fun pause() {
        paused = true
        /*
         * 记下暂停的时刻，恢复时要按这个量平移时间轴。
         *
         * 见 [resume] 里那段推导——`timeOffsetUs` 不平移的话，设备会认为
         * 「暂停那两分钟也过去了」，把播放位置算到暂停点之后两分钟去。
         */
        pausedAtUs = nowUs().toDouble()
        /*
         * **不要清空 AU 队列。**
         *
         * 暂停的语义是「停在这里，等着继续」，不是「丢掉已经准备好的数据」。
         * `streamLoop` 会在 `paused` 时原地等待，队列原样保留。
         */
        runCatching { control?.pause() }
    }

    /**
     * 恢复播放。
     *
     * ## 核心：平移时间轴，而不是重锚
     *
     * 设备算自己此刻该播到哪儿用的是：
     *
     *     位置 = base + (now - timeOffsetUs)
     *
     * 暂停期间媒体时间不推进、墙钟照走。如果**不**动 `timeOffsetUs`，
     * 设备会认为「已经过了暂停的那两分钟」，位置算到暂停点之后两分钟去——
     * 它要么跳过一大段，要么因为算出的位置超过已收到的内容而卡住。
     *
     * 所以要平移，平移量正好是暂停时长：
     *
     *     timeOffsetUs += (now - pausedAtUs)
     *
     * 平移之后 `位置 = base + (now - timeOffsetUs)` 恒等于暂停那一刻的位置，
     * 播放点连续、不跳、不回退。
     *
     * ## 之前两种写法为什么都不对
     *
     * 1. **重发 `TIME_OFFSET = now + delay`**（安卓原来的写法）：等于告诉设备
     *    「base 从现在+800ms 才开始播」，也就是「回到曲首重新来」。设备手上
     *    已经有的 PTS 和新基准冲突，得先丢掉缓冲重新对齐——用户听到的就是
     *    「暂停后再播放会很卡，一顿一顿的，过一会儿才好」。
     * 2. **保持 `timeOffsetUs = tStart + delay` 不变式但不平移**：位置变成
     *    `base + sentCount*AU - delay`，比暂停点倒退 800ms，设备会把缓冲里
     *    已经播过的 800ms 重放一遍。
     *
     * 平移法没有这两个问题：它只补回暂停时长，其余基准一律不动。
     *
     * 这段逻辑桌面端 `session.ts:1892 resumePlayback()` 有，安卓移植时漏了。
     */
    fun resume() {
        paused = false
        /*
         * 按暂停时长平移时间轴。
         *
         * 没有暂停基准（从没暂停过、或暂停与恢复之间被 seek 打断）就跳过——
         * `seekToStart()` 会把 `paused` 清成 false 并自己重设 TIME_OFFSET，
         * 那种情况下 `pausedAtUs` 已经过期，再用它平移等于多补一段时间。
         */
        val pausedUs = if (pausedAtUs > 0) {
            maxOf(0.0, nowUs() - pausedAtUs)
        } else {
            0.0
        }
        pausedAtUs = 0.0
        if (pausedUs > 0) {
            /*
             * 两条时间轴一起平移，维持 `timeOffsetUs = tStart + delay` 这个不变式。
             *
             * 只平移一条会让位置偏掉——见上面第 2 种错误写法的推导。
             */
            tStart += (pausedUs / 1000).toLong()
            timeOffsetUs += pausedUs
            sendTimeOffset(timeOffsetUs)
            Log.d(
                TAG,
                "$targetHost 恢复播放：TIME_OFFSET 平移 ${(pausedUs / 1000).toLong()}ms",
            )
        }
        /*
         * **重置 `lastSendUs`。**
         *
         * `currentPositionMs()` 在 `sourceEnded` 分支用 `now - lastSendUs`
         * 推算播放点，而 `lastSendUs` 只在真正写出一帧时才更新，暂停期间
         * 完全冻结。暂停 2 分钟再恢复，elapsed 就凭空多出 120 秒，
         * 位置被钳到曲尾 → 判「播完」→ 切下一首。
         */
        lastSendUs = nowUs()
        /*
         * 恢复时按**热路径**给最小 runway，不要按冷启动灌满。
         *
         * 暂停期间 `streamLoop` 原地等待、队列原样保留，所以恢复那一刻
         * socket 里还压着暂停前没送完的 AU（稳态下约 800ms），设备侧缓冲
         * 也是满的。给满 runway 等于在已有积压之上再灌 5 帧，设备侧表现为
         * 「先静一下，然后猛地出声」。
         *
         * 恢复本质上是「接着上次的位置继续」，和热 seek 一样是热路径。
         */
        hotSeek = true
        pendingReanchor = true
        runCatching { control?.resume() }
    }

    fun setVolume(level: Int) {
        // 用户直接设音量时把「静音前的音量」也更新掉，取消静音才能还原到
        // 用户刚设的值，而不是更早的旧值。设成 0 时不更新——那是静音本身。
        if (level > 0) savedVolume = level
        runCatching { control?.setVolume(level) }
    }

    /**
     * 静音 / 取消静音。
     *
     * MiPlay **没有**独立的静音命令——`SET_VOLUME` 只有音量值，所以「静音」
     * 就是把音量设成 0。**取消静音要回到静音前的音量，不能写死一个数**：
     * 用户把音量调到 56 再静音、再点回来，回到 80 会被炸一下。
     */
    fun setMuted(muted: Boolean) {
        val current = control?.volume
        if (muted) {
            // 已经在静音态就不要再记一次，否则 savedVolume 会被记成 0，
            // 再取消静音就回到默认值了。
            if (current != null && current > 0) savedVolume = current
            runCatching { control?.setVolume(0) }
        } else {
            val target = if (savedVolume > 0) savedVolume else DEFAULT_UNMUTE_VOLUME
            runCatching { control?.setVolume(target) }
        }
    }

    /** 静音前的音量。 */
    @Volatile
    private var savedVolume: Int = 0

    /**
     * 推歌曲元数据。设备上显示歌名/歌手/封面/歌词。
     *
     * 要在 PLAY 之后推：此时设备的播放卡片已经建立，正等着这些字段。
     * 太早推设备可能还没准备好接收。
     */
    fun setMediaInfo(
        title: String,
        artist: String,
        album: String = "",
        durationMs: Long = 0,
        coverBase64: String = "",
        lyricsBase64: String? = null,
    ) {
        this.durationMs = if (durationMs > 0) durationMs else this.durationMs
        runCatching {
            control?.sendMediaInfo(
                title = title,
                artist = artist,
                sourceName = sourceName,
                album = album,
                durationMs = durationMs,
                coverBase64 = coverBase64,
                lyricsBase64 = lyricsBase64,
            )
        }
    }

    /**
     * 从头（或从 [startMs]）重新开始推。
     *
     * 用于 seek：清掉已送出计数、重置媒体时间轴、重新发 TIME_OFFSET。
     *
     * @param startMs 从第几毫秒开始。
     * @param hot 是不是「热 seek」（拖动进度条）。
     *   热 seek 时链路一直在 streaming、电视缓冲满，`runway` 会降到 2，
     *   不必重新灌预热帧；切歌走的是冷路径（`hot = false`），要给满 runway。
     */
    fun seekToStart(startMs: Long = 0, hot: Boolean = true) {
        /*
         * 会话已停就别改状态。
         *
         * 和 `switchToTrack` 同理：`seek()` 是 UI 直接调进来的（拖进度条），
         * 而会话可能刚好因为断连被 `fail()` 掉。此时改 `sentCount` /
         * `basePositionUs` 没有意义，只会让 `status()` 报出一个凭空捏造的
         * 位置——用户看到进度条跳到一个根本没播过的地方。
         */
        if (stopped.get()) return
        sentCount = 0
        basePositionUs = maxOf(0L, startMs) * 1000.0
        lastReportedPositionMs = maxOf(0L, startMs)
        lastSendUs = nowUs()
        finished = false
        sourceEnded = false
        /*
         * 清掉暂停态。暂停时切歌/拖进度条，`paused` 还留着 true：
         * 位置不动、推流循环跳过、进度上报整个跳过——表现就是
         * 「暂停状态下切歌，新歌一点声音都没有，进度条也不动」。
         * seek 是一个明确的「从这里重新开始」的意图，理应解除暂停。
         */
        paused = false
        /*
         * 清掉暂停基准：seek 会自己重设 TIME_OFFSET，再用旧基准平移就补多了。
         *
         * 桌面端 `session.ts:1899` 的注释说得很清楚：`seekToStart()` 会把
         * `paused` 清成 false 并自己重设 TIME_OFFSET，那种情况下 `pausedAtUs`
         * 已经过期。
         */
        pausedAtUs = 0.0
        /*
         * 先写 `hotSeek` 再写 `pendingReanchor`。
         *
         * 顺序有讲究：推流协程看到 `pendingReanchor == true` 就会去读
         * `hotSeek` 决定 runway。反过来的话有一个窗口它可能读到旧的
         * `hotSeek`——热 seek 被当成冷启动（白等 300ms），或者切歌被当成
         * 热 seek（预热不足，开头可能卡一下）。
         *
         * 两个字段都是 `@Volatile`，写入本身有序（happens-before 由
         * volatile 保证），这里先写 `hotSeek` 保证读方看到 `pendingReanchor`
         * 为真时 `hotSeek` 一定已经是新值。
         */
        hotSeek = hot
        /*
         * **在这里就把新的起播点宣告出去**，和桌面端 `session.ts:2102-2104` 一致。
         *
         * ## 为什么必须早发
         *
         * 切歌时本端要清空队列、重启编码器，首帧要 100~500ms 才到（慢设备、
         * 大文件更久）。这段时间设备手里只剩上一首尾部的缓冲，而它还不知道
         * 新曲目的起播点——缓冲一空只能干等，等首帧到了才重新对表。用户听到
         * 的就是「切歌处先静一下、然后一顿」。
         *
         * 早发之后，`streamLoop` 的首帧分支只负责**兜底**：万一编码慢到把这段
         * 余量吃掉（`lead < 250ms` 或 `delay/2`），才重新宣告一次。那里的
         * `sentCount == 0` 保证恢复播放不会走重发路径，`resume()` 的平移不会被覆盖。
         *
         * 用 `nowUs()` 而不是 `tStart`：`tStart` 是毫秒级的**节奏**基准，会被首帧
         * 分支按 `sentCount` 重新校准；这里要的是「PTS=0 落在哪个墙钟时刻」。
         */
        timeOffsetUs = nowUs().toDouble() + playbackDelayUs
        sendTimeOffset(timeOffsetUs)
        pendingReanchor = true
    }

    /**
     * 在**同一个会话里**换到新的一首：清队列 + 重置时间轴 + 换元数据。
     *
     * ## 为什么需要这个（而不是直接 `seekToStart`）
     *
     * 复用会话切歌时，推流队列里还压着上一首的 AU（编码器比推流快两个数量级，
     * 队列里通常有几十到几百帧）。`seekToStart` 只清计数、不清队列，于是：
     *
     * - 新歌的元数据已经推出去了（电视上歌名换了）；
     * - 但先放出来的是**上一首的尾巴**（队列里剩下的旧 AU）；
     * - 听着像「切歌后先响一下刚才那首」。
     *
     * 所以切歌必须把队列清空。`seekToStart` 保持原样（它用于拖动进度条，
     * 那时队列里的确实是同一首的音频，清不清都行，不清反而少一次抖动）。
     *
     * ## 为什么不用 `stop()` + 重建
     *
     * 那会把 socket、8899 控制通道、握手全部重来一遍，设备上表现为
     * 「投放结束 → 新投放开始」——用户看到的就是「先退出再进入」。
     * 桌面端和其他实现都是会话常驻，只换元数据和音频流。
     *
     * @param durationMs 新曲时长，播完判定要用。
     * @param startMs 从新曲的第几毫秒开始。
     */
    fun switchToTrack(durationMs: Long, startMs: Long) {
        /*
         * 会话已经停了就什么都不做。
         *
         * `switchToTrack` 由 `MiPlayTarget` 在复用路径调用，而 `stop()` 可能
         * 在另一个线程（`release` / `dropRenderer` / 读泵检测到断连）同时发生。
         * 这里不挡的话会往一个已经关掉的会话写状态——`seekToStart` 里那句
         * `sendTimeOffset` 会写进死 socket，`cleanup()` 之后还会再碰一次。
         *
         * 上层（`load()`）靠 `isAlive` 判断该不该复用，但那是**几毫秒之前**
         * 的判断，中间有窗口。这里补一道。
         */
        if (stopped.get()) {
            Log.d(TAG, "$targetHost 会话已停止，忽略换曲请求")
            return
        }
        /*
         * **先重置时间轴和结束标记，再清队列。**
         *
         * 顺序反了会误判播完：清空队列的瞬间，推流循环会从
         * `receiveCatching` 拿到 null，走「队列空」分支。如果那时
         * `sourceEnded` 还是上一首留下的 true，它就认为「编码结束且队列空了
         * = 这一首放完了」，直接 `checkFinished()` → 触发上层切下一首。
         *
         * 用户看到的是「一点下一首，连跳好几首」。
         *
         * `seekToStart` 会把 `sourceEnded` 和 `finished` 都清成 false，
         * 所以它必须在清队列之前跑。
         */
        this.durationMs = durationMs
        /*
         * `hot = false`：切歌是**冷路径**。
         *
         * 新曲目的队列是空的（上面刚清过、编码任务还没起来），等于一次冷启动，
         * 必须给满 runway 预热，否则电视一开始没数据可播——表现是「切完歌
         * 先静一下才出声」。只有拖进度条（`seek()`）才是热 seek。
         */
        seekToStart(startMs, hot = false)

        /*
         * 清空队列。用 `tryReceive` 循环而不是 `close()`：
         * 关掉之后这个 Channel 就废了，推流循环会退出，会话也就死了。
         * 我们要的是「倒掉旧数据、继续用」。
         */
        val queue = auQueue
        if (queue != null) {
            var drained = 0
            while (queue.tryReceive().isSuccess) drained++
            if (drained > 0) Log.d(TAG, "$targetHost 切歌清掉 $drained 个残留 AU")
        }
    }

    /**
     * 结束会话。
     *
     * `CLOSE` 那一帧走 `shutdown()`（suspend，要给设备 60ms 收尾），但**不能在
     * 调用方的协程里等**：`stop()` 会被 UI 的退出投放路径同步调用，等 60ms
     * 会让按钮看起来卡了一下。所以扔到会话自己的 scope 里发，然后立刻
     * 清理本地资源——设备那边的 CLOSE 只是一句「我走了」的礼貌通知，
     * 我们已经不再依赖它。
     */
    /**
     * 收掉会话，并确保 CLOSE 帧在关 socket **之前**写出去。
     *
     * ## 为什么不能 fire-and-forget
     *
     * 原来的写法是把 `ctl.shutdown()` 扔进一个独立 scope，然后立刻
     * `cleanup()` 关掉 socket。`cleanup()` 里 `control.destroy()` 会关 8899
     * 的 socket——**CLOSE 帧还没写出去就被关掉了**。
     *
     * 后果在切歌时最明显：设备没收到 CLOSE，它那边的会话还挂着；我们
     * 马上建新连接，设备把新旧两段状态混在一起，报
     * `SafetyAuth is missing authMsg` 并 `peer_eof` 断开。
     * 用户看到的就是「投上去没问题，一切歌就退出」。
     *
     * ## 但不能用 `runBlocking`
     *
     * `stop()` 会被 UI 的退出投放路径调用。`runBlocking` 在那里会阻塞
     * 主线程 60ms（严重时触发掉帧/ANR），而且它会**阻塞等待 IO 线程池**，
     * 在池被占满时可能死锁。
     *
     * 所以：**同步把 CLOSE 写进 socket 的发送缓冲区**（这一步只是
     * `output.write` + `flush`，不阻塞等对端），然后立刻关 socket。
     * 内核会把缓冲区里的数据发出去，对端收到 CLOSE 后自己收尾。
     *
     * 不需要真的等 60ms——那 60ms 在桌面端是为了等 `socket.end()` 的回调，
     * Java 这边 `flush()` 返回时数据已经在内核缓冲区里了。
     */
    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        phase = Phase.STOPPED
        /*
         * 打调用栈：`stop()` 有多个触发点（退出投放、切歌、`dropRenderer`），
         * 出问题时必须能看出是哪一个。没有这行日志时，「投放中突然中断」
         * 完全无法归因。
         */
        Log.d(TAG, "$targetHost 会话停止（sent=$sentCount）\n${Throwable().stackTraceToString()}")
        val ctl = control
        if (ctl != null) {
            /*
             * `sendClose()` 是**同步**的：只做 write + flush，不等对端应答。
             * 必须在 `cleanup()` 之前调用，否则 socket 已经关了。
             */
            runCatching { ctl.sendClose() }
        }
        cleanup()
    }
    private fun fail(message: String) {
        if (stopped.get()) return
        error = message
        phase = Phase.ERROR
        stopped.set(true)
        /*
         * **必须打日志。**
         *
         * 这个函数是会话进入 ERROR 的唯一入口，但原来它是完全静默的：
         * 日志里只会看到「推流已停止，后续 AU 全部丢弃」，看不到是谁、
         * 为什么停的。排查时只能靠猜，而真正的原因（控制通道 15 秒无响应 /
         * 设备 TEARDOWN / RTSP 写失败）就藏在这一行缺失的日志里。
         */
        Log.w(TAG, "$targetHost 会话失败：$message（phase=${phase}，sent=$sentCount）", Throwable(message))
        cleanup()
    }

    private fun sendTimeOffset(offsetUs: Double) {
        /*
         * 记下当前承诺的 TIME_OFFSET。
         *
         * 暂停恢复要靠它做平移（`timeOffsetUs += pausedUs`），不记的话每次
         * 恢复都得重算，很容易和实际发出去的值对不上——那就会「恢复时跳到
         * 别的位置」。
         */
        timeOffsetUs = offsetUs
        val socket = rtspSocket ?: return
        runCatching {
            synchronized(writeLock) {
                val out = socket.getOutputStream()
                out.write(MiPlayRtsp.timeOffset(nextTimeOffsetCseq(), offsetUs.toLong()))
                out.flush()
            }
        }
    }

    /** TIME_OFFSET 的 CSeq 从 5 起，每次 +1。 */
    private var timeOffsetCseq = 4
    private fun nextTimeOffsetCseq(): Int = (++timeOffsetCseq).coerceAtMost(0x7fffffff)

    private fun cleanup() {
        runCatching { streamJob?.cancel() }
        runCatching { heartbeatJob?.cancel() }
        runCatching { positionJob?.cancel() }
        runCatching { keepaliveJob?.cancel() }
        runCatching { auQueue?.close() }
        runCatching { timerServer?.stop() }
        runCatching { listener?.close() }
        for (s in listOfNotNull(rtspSocket, audioSocket, auxSocket)) {
            runCatching { s.close() }
        }
        runCatching { control?.destroy() }
    }

    /**
     * 当前时刻（微秒）。
     *
     * **必须和 TimerServer 回包用同一个时基**，否则设备算出的延迟毫无意义：
     * 它拿 `TIME_OFFSET` 和「它认为我们现在的时刻」相减得到起播延迟，
     * 而后者是从 timer server 的应答里推出来的。两边一个用 epoch、一个用
     * `nanoTime`，差值会是个天文数字，设备要么不渲染，要么立刻判定超时。
     *
     * 用 epoch（而不是 `nanoTime`）是为了和参考实现一致——那套已经在真机上
     * 跑通了，时基这种没有标准答案的东西不值得另立一套。
     */
    private fun nowUs(): Long = System.currentTimeMillis() * 1000

    /**
     * 起播预热帧数（= 「已送出的帧比播放点领先多少帧」）。
     *
     * ## 为什么从 14/8/5/2 降到 5/4/3/2
     *
     * 大 runway 是当年用来**补偿 TIME_OFFSET 已经过期**的：那时 TIME_OFFSET 在
     * 握手里就发了，编码器打开解码器要几百毫秒到几秒，设备到点时手里没数据，
     * 只能靠多灌几帧把缓冲重新垫起来。
     *
     * 现在由 `seekToStart` / 首帧分支按时宣告起播点（见那边的注释），
     * runway 只需要覆盖**设备解码器启动**那一下，剩下几百毫秒余量由
     * `playbackDelayUs` 本身提供，不需要再叠。
     *
     * 而且 runway 是**领先量**：`targetMs = tStart + (index + runway) * auUs`
     * 意味着第一帧要等到 `tStart + runway * auUs` 才发出。runway 越大，
     * 首帧越晚发、设备手里的余量越少（`delay - runway * auUs`）：
     *
     * - 14 帧 → 首帧晚 299ms，余量只剩约 500ms；
     * - 5 帧 → 首帧晚 107ms，余量约 693ms。
     *
     * 解码器启动慢的设备（实测红米电视这类）在 500ms 余量下会欠载，
     * 开头几秒一顿一顿；693ms 就够。数值与桌面端 `session.ts:192` 一致。
     */
    private fun startupRunwayAus(delayUs: Long): Int = when {
        delayUs >= 700_000 -> 5
        delayUs >= 350_000 -> 4
        delayUs >= 200_000 -> 3
        else -> 2
    }

    /* ============================================================
     * UDP TimerServer
     * ============================================================ */

    /**
     * 极简 WFD 时钟服务。
     *
     * 设备发 40 字节请求，我们回 40 字节响应（前 20 字节原样回显 + 8 字节当前
     * 微秒）。不实现完整双向同步——实测设备只是需要一个 UDP 通道来请求时钟
     * 对齐，回任何 40 字节响应都能让它认为 timer server 可用。
     * 关键是**要快速回**，不能让设备等超时。
     */
    private class TimerServer(private val localIp: String) {
        /**
         * 实际绑定的端口。
         *
         * **必须在 [bind] 里写回。** 只把真实端口作为返回值给出去、
         * 字段仍是 0 的话，`OPTIONS` 会发出 `wfd_timer_server_port:<ip>:0`，
         * 设备按端口 0 做时钟对齐请求，永远打不到我们绑定的随机端口——
         * 整个 TimerServer 都是死代码。
         */
        var port: Int = 0
            private set

        private var socket: DatagramSocket? = null
        private var job: Job? = null
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var stopped = false

        fun bind() {
            val s = DatagramSocket(0, InetAddress.getByName(localIp))
            s.soTimeout = 1000
            socket = s
            port = s.localPort
        }

        fun start(targetHost: String) {
            val s = socket ?: return
            job = scope.launch {
                val buf = ByteArray(64)
                while (!stopped && isActive) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        s.receive(packet)
                        if (packet.address.hostAddress != targetHost) continue

                        /*
                         * 时基必须和 `MiPlaySession.nowUs()` 一致（epoch 微秒）。
                         *
                         * 设备拿这个时间戳和 TIME_OFFSET 相减，算出「现在离
                         * PTS=0 还有多久」。两边时基不同的话那个差值毫无意义，
                         * 设备要么判定延迟为负而不渲染，要么直接超时。
                         */
                        val now = System.currentTimeMillis() * 1000
                        val reply = ByteArray(40)
                        System.arraycopy(packet.data, packet.offset, reply, 0, minOf(packet.length, 20))
                        for (i in 0 until 8) {
                            reply[20 + i] = ((now ushr ((7 - i) * 8)) and 0xff).toByte()
                        }
                        s.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                    } catch (_: Exception) {
                        // 超时或 socket 已关，继续下一轮
                    }
                }
            }
        }

        fun stop() {
            stopped = true
            runCatching { job?.cancel() }
            runCatching { socket?.close() }
            runCatching { scope.cancel() }
        }
    }

    companion object {
        private const val TAG = "MiPlaySession"

        /** 起播延迟（微秒）。800ms 是参考实现的值。 */
        const val DEFAULT_DELAY_US = 800_000L

        /** 取消静音时，如果不知道静音前的音量，回到这个值。 */
        private const val DEFAULT_UNMUTE_VOLUME = 50

        private const val HEARTBEAT_INTERVAL_MS = 5_000L
        private const val POSITION_INTERVAL_MS = 1_000L

        /**
         * 多久没收到任何帧就判定设备退出了。
         *
         * 设备正常时每秒回 `SET_POSITION_ACK`、每 5 秒回 `HEARTBEAT_ACK`，
         * 15 秒给了 15 个 ACK 周期的余量——Wi-Fi 抖一下不会误判。
         */
        private const val LIVENESS_TIMEOUT_MS = 15_000L

        private const val REVERSE_ACCEPT_TIMEOUT_MS = 10_000L

        /**
         * 起播点重锚的最小余量（微秒），对应桌面端 `session.ts:1438`。
         *
         * 第一帧写出时，如果「下一帧距离它该播的时刻」还剩这么多，就认为起播点
         * 仍然有效，**不重发 TIME_OFFSET**。健康路径下第一帧写出时余量约
         * `playbackDelayUs - runway * auUs`（≈ 500~700ms），远超这个门槛，
         * 不会误触发；只有编码侧真的慢了几百毫秒以上才会重锚。
         *
         * 取 250ms（而不是 0）是为了留出「设备收到 TIME_OFFSET 再排程」的
         * 处理时间——余量只剩几十毫秒时，命令到达设备就已经过期了，等于没发。
         */
        private const val MIN_TIME_OFFSET_LEAD_US = 250_000.0
    }
}
