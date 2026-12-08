package com.sakura.music.core.lan.miplay

import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 小米妙播 8899 控制会话。
 *
 * 三个阶段：Legacy 认证 bootstrap → preparePlayback → sendOpen + 反向连接等待。
 * 之后进入运行期：控制通道保持长连接，心跳 + 音量 + 进度 + 暂停/恢复都走这条 TCP。
 *
 * 安卓端和桌面端的差别只有一处是本质的：**这里用协程读泵 + Channel**，
 * 而不是 Node 的事件回调。原因是安卓没有「随时挂一个 data 监听器」的等价物，
 * 而阻塞式 `InputStream.read` 必须待在后台线程——用协程最省事。
 */
class MiPlayControl private constructor(
    private val targetHost: String,
    private val socket: Socket,
    private val scope: CoroutineScope,
) {

    /** 本机在 8899 连接上的 IP / 端口。authKey 派生要用四元组，这两个不能猜。 */
    var localIp: String = ""
        private set
    var localPort: Int = 0
        private set

    private val input: InputStream = socket.getInputStream()
    private val output: OutputStream = socket.getOutputStream()

    /**
     * 收到的帧队列。
     *
     * `Channel.UNLIMITED` 而不是容量 1：设备可能在我们忙着处理一帧时
     * 连发好几帧（比如 SET_POSITION_ACK 和 GET_VOLUME_ACK 挨着到），
     * 容量 1 会让读泵阻塞，进而把 TCP 接收窗口堵死。
     *
     * 队列长度实际是个位数，不用担心内存。
     */
    private val frames = Channel<MiPlayProtocol.Frame>(Channel.UNLIMITED)

    private var seqCounter = 0

    @Volatile
    private var closed = false

    /** 常驻读泵。关会话时要取消。 */
    private var readJob: Job? = null

    /**
     * 设备侧音量变化回调（`0x0022 NOTIFY` 的 `volume` 触发）。
     *
     * `@Volatile`：由 `MiPlaySession.start()` 赋值，由读泵协程调用。
     * 不加的话读泵可能永远看到 null——用户用遥控器改音量，我们这边数字不动。
     */
    @Volatile
    var onVolumeChanged: ((Int) -> Unit)? = null

    /** 设备侧播放状态变化回调（`0x0022 NOTIFY` 的 `state` 触发）。 */
    @Volatile
    var onStateChanged: ((Int) -> Unit)? = null

    /** 最后一次收到对端任何帧的时刻（毫秒）。存活检测用。 */
    @Volatile
    var lastReceivedAt: Long = 0
        private set

    private var volumeWriteCount = 0

    /* ---------- Safety 加密通道 ---------- */

    private var authKey: String? = null
    private var tx: MiPlayAuth.DirectionalCipher? = null
    private var rx: MiPlayAuth.DirectionalCipher? = null

    /** 双向 HMAC 互验完成后 true——之后所有业务帧都走加密信封。 */
    @Volatile
    private var secure = false

    val isSecure: Boolean get() = secure

    /* ---------- 设备状态 ---------- */

    /*
     * 这些由读泵协程写（收到 ACK / NOTIFY 时更新），由 UI 和轮询线程读。
     * `@Volatile` 是必需的：`volume` 不加的话轮询可能永远读到 null，
     * 音量滑杆就一直是灰的。
     */
    @Volatile
    var volume: Int? = null
        private set

    @Volatile
    var mirrorMode: Int? = null
        private set

    @Volatile
    var deviceState: Int? = null
        private set

    /** `GET_DEVICE_INFO` 读到的元数据。没读过是 null。 */
    @Volatile
    var deviceInfo: MiPlayDeviceInfo? = null
        private set

    /* ============================================================
     * 读泵
     * ============================================================ */

    /**
     * 常驻读泵。
     *
     * **这是设备主动推送能到达的唯一途径。**
     *
     * 如果把读放在 `waitFor` 里按需做，投送开始后没有任何代码再读 socket，
     * 设备推来的 `0x0022 NOTIFY` 就一直躺在内核缓冲区里——设备音量真的变了，
     * 我们永远不知道。所以读必须常驻，和「谁在等哪个 ACK」解耦。
     */
    private fun startReadPump() {
        readJob = scope.launch(Dispatchers.IO) {
            val buffer = ByteArray(64 * 1024)
            var pending = ByteArray(0)
            try {
                while (!closed) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    pending = if (pending.isEmpty()) {
                        buffer.copyOf(n)
                    } else {
                        pending + buffer.copyOf(n)
                    }
                    pending = drainFrames(pending)
                }
            } catch (e: Exception) {
                if (!closed) Log.d(TAG, "$targetHost 控制通道读取结束: ${e.message}")
            } finally {
                frames.close()
            }
        }
    }

    /**
     * 从缓冲里尽量解出完整帧，返回剩下的半包。
     *
     * 长度必须有上界：一次字节错位就能让读指针落到非帧边界，从错位数据里
     * 读出的长度很容易是 `0xFFFFFFFF` 量级；此后永远「不够一整帧」→
     * 永久等待，同时缓冲无界增长直到 OOM。不需要恶意对端，普通半包加一次
     * 错位就够。
     */
    private fun drainFrames(input: ByteArray): ByteArray {
        var buf = input
        while (true) {
            if (buf.size < MiPlayProtocol.FRAME_HEADER_LEN) return buf
            val decoded = try {
                MiPlayProtocol.decode(buf, 0)
            } catch (e: MiPlayFrameException) {
                // magic 不对 / 长度越界：丢 1 字节重新同步，别整块丢——
                // 后面可能还有完整帧。
                Log.w(TAG, "$targetHost 帧同步失败（${e.message}），丢 1 字节重试")
                buf = buf.copyOfRange(1, buf.size)
                continue
            }
            if (decoded == null) return buf

            buf = buf.copyOfRange(decoded.consumed, buf.size)
            deliver(decoded.frame)
        }
    }

    private fun deliver(frame: MiPlayProtocol.Frame) {
        // 解密：rx 已建立 + payload 以 SafetyData 前缀开头
        val encrypted = MiPlayAuth.isSafetyEnvelope(frame.payload)
        val plain = if (rx != null && encrypted) {
            try {
                rx!!.open(frame.payload)
            } catch (e: Exception) {
                Log.w(TAG, "$targetHost 解密失败（${e.message}），丢弃该帧")
                return
            }
        } else {
            frame.payload
        }
        val actual = MiPlayProtocol.Frame(frame.command, frame.sequence, plain)

        /*
         * NOTIFY 就地处理，不进队列。
         *
         * 进了队列就只有 `waitFor` 在等的时候才会被取走，而投送期间没人
         * `waitFor`——等于所有通知都被丢掉。表现就是「设备音量真的变了，
         * 但我们永远显示旧值」。
         */
        if (actual.command == MiPlayProtocol.CMD_NOTIFY) {
            lastReceivedAt = System.currentTimeMillis()
            handleNotify(actual.payload)
            return
        }

        lastReceivedAt = System.currentTimeMillis()
        frames.trySend(actual)
    }

    /**
     * 处理设备主动推送的 NOTIFY。
     *
     * 目前认两类：
     * - `volume`：音量变化（type `0x07` = u32BE）
     * - `state` / `first-audiopcm`：播放状态（type `0x03` = u8）
     *
     * 认不出的只记日志，不报错——通知是设备自主发的，种类会随 ROM 变化。
     */
    private fun handleNotify(payload: ByteArray) {
        val n = MiPlayProtocol.decodeNotify(payload)
        if (n == null) {
            Log.d(TAG, "$targetHost NOTIFY 无法解析: ${MiPlayAuth.toHex(payload)}")
            return
        }
        val value = n.value ?: return
        when (n.label) {
            "volume" -> {
                val v = value.coerceAtMost(MiPlayProtocol.VOLUME_CAP)
                volume = v
                onVolumeChanged?.invoke(v)
            }
            "state" -> {
                deviceState = value
                onStateChanged?.invoke(value)
            }
            else -> Log.d(TAG, "$targetHost NOTIFY ${n.label} = $value")
        }
    }

    /* ============================================================
     * 读写
     * ============================================================ */

    /**
     * 取下一帧。队列空就等，超时抛异常。
     *
     * 用 `withTimeoutOrNull` 而不是给 Channel 设容量：超时后直接放弃这一帧，
     * 不留下「半等」状态。
     */
    private suspend fun nextFrame(timeoutMs: Long): MiPlayProtocol.Frame {
        val f = withTimeoutOrNull(timeoutMs) { frames.receiveCatching().getOrNull() }
        return f ?: throw MiPlayException("等待帧超时（$targetHost）")
    }

    /**
     * 等一个特定命令的帧。
     *
     * **不匹配的帧要攒着，退出时按原顺序放回队列，不能丢。**
     *
     * 直接丢弃其余帧在单个查询时没事，但一旦有并发查询（同时读音量 +
     * 读设备信息），两条 `waitFor` 会互相偷走对方的应答：A 等 0x001f 却先
     * 拿到 0x000f 并丢掉，B 就永远等不到 → 双双超时。
     */
    private suspend fun waitFor(command: Int, timeoutMs: Long): MiPlayProtocol.Frame {
        val deadline = System.currentTimeMillis() + timeoutMs
        val skipped = ArrayList<MiPlayProtocol.Frame>()
        try {
            while (true) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) break
                val f = nextFrame(remaining.coerceAtLeast(50))
                if (f.command == command) return f
                skipped.add(f)
                // 攒太多说明对端在狂发我们不认识的东西，别把内存撑爆
                if (skipped.size > 64) break
            }
        } finally {
            // 放回队列头，保持原顺序
            skipped.asReversed().forEach { frames.trySend(it) }
        }
        throw MiPlayException("等待 0x${command.toString(16)} 超时（$targetHost）")
    }

    /**
     * 写一帧，返回**是否真的写出去了**。
     *
     * 返回值不是装饰：调用方（`setVolume` / `pause` / `setMediaInfo`）必须知道
     * 命令有没有落地。原来这里是 `Unit`，写失败只打一行日志，上层以为成功了——
     * 用户拖音量条、界面跟着动、设备毫无反应，就是「音量不能调」的由来。
     */
    private fun writeFrame(frame: MiPlayProtocol.Frame, forceSecure: Boolean = false): Boolean {
        if (closed) return false
        val useSecure = forceSecure || secure
        val payload = if (useSecure && tx != null) tx!!.seal(frame.payload) else frame.payload
        return try {
            output.write(MiPlayProtocol.encode(MiPlayProtocol.Frame(frame.command, frame.sequence, payload)))
            output.flush()
            true
        } catch (e: Exception) {
            /*
             * 写失败意味着**会话已经死了**（socket 被对端或本端关掉）。
             *
             * `e.message` 常常是 null（`SocketException` 的多数路径都是），
             * 所以必须把异常类名打出来，否则日志只有「写帧失败: null」，等于没写。
             */
            Log.w(
                TAG,
                "$targetHost 写帧失败（0x${frame.command.toString(16)}）: " +
                    "${e.javaClass.simpleName}: ${e.message}",
            )
            /*
             * **只有真正的 IO 失败才标记会话关闭。**
             *
             * `NetworkOnMainThreadException` 是调用方式错了（写到了主线程上），
             * socket 本身是好的。把它也当成「会话已死」的话，一次音量点击
             * 就把整个投送废掉，只能重投。
             *
             * 调用方必须切到 IO 线程再进来——见 `MiPlayTarget.setVolume` /
             * `setMuted` / `pause` / `resume` 里的 `withContext(Dispatchers.IO)`。
             */
            if (e !is android.os.NetworkOnMainThreadException) {
                closed = true
            }
            false
        }
    }

    /**
     * 序号是 16 位，必须取模。
     *
     * 单会话累计写帧数超过 65532（进度每秒 1 帧 + 心跳每 5 秒 1 帧，
     * 约 15 小时）就会溢出。协议本身就是 16 位序号，回绕是正常行为。
     */
    private fun nextSeq(): Int {
        seqCounter = (seqCounter + 1) and 0xffff
        return seqCounter
    }

    /* ============================================================
     * Legacy + Safety 完整 bootstrap
     * ============================================================ */

    /**
     * 完整 8899 通道认证流程。
     *
     * 1. 等设备发 `0x0028` 数字挑战；
     * 2. 本端 `0x0036` + `0x0029` + `0x1400` 三个帧背靠背（明文）；
     * 3. 从四元组派生 authKey → 建立 tx/rx 两条 DirectionalCipher；
     * 4. 设备 `0x1401`（选算法）→ 本端 `0x1402`（加密，给出我们的 nonce）；
     * 5. 设备 `0x1402`（加密）→ 本端 `0x1403`（加密，回 HMAC + result:"0"）；
     * 6. 设备 `0x1403`（加密，回 HMAC）→ 双向互验完成，此后所有帧加密；
     * 7. 进入业务帧：`SET_LOCAL_DEVICE_INFO` / `GET_MIRROR_MODE` / `HEARTBEAT`…
     */
    suspend fun bootstrapLegacy(sourceName: String) {
        // 1. 等挑战
        val challenge = waitFor(MiPlayProtocol.CMD_LEGACY_CHALLENGE, 10_000)

        /*
         * 挑战值只做**记录**，不因为它「看起来不标准」就中断。
         *
         * 响应算法是 `HMAC-SHA1(legacyKey, challenge)`，直接拿原始字节算，
         * 长度和字符集都不影响结果。这台电视偶尔会发 11 位的挑战值，
         * 按「必须 12~17 位」拒绝就会直接失败，而参考实现照常跑通。
         */
        if (!MiPlayAuth.isValidLegacyChallenge(challenge.payload)) {
            Log.d(TAG, "$targetHost 挑战值非标准长度/字符集（${challenge.payload.size}B），继续")
        }

        // 2. 三帧背靠背（明文）
        //
        // 这里用的是 **Safety 版本**（3.1.6030516\0），不是 legacy 版本：
        // 因为我们紧接着就发 0x1400 走 Safety 协商，设备按 Safety 路径处理。
        // 只读查询（fetchDeviceInfo）只发 legacy 三帧、不发 0x1400，
        // 那边必须用 legacy 版本——两处不能混。
        writeFrame(
            MiPlayProtocol.Frame(
                MiPlayProtocol.CMD_NATIVE_VERSION,
                1,
                "${MiPlayAuth.SAFETY_NATIVE_VERSION}\u0000".toByteArray(Charsets.US_ASCII),
            )
        )
        // 关键：0x0029 必须**回显 challenge 的 sequence**（参考项目实证）
        writeFrame(
            MiPlayProtocol.Frame(
                MiPlayProtocol.CMD_LEGACY_CHALLENGE_ACK,
                challenge.sequence,
                MiPlayAuth.legacyChallengeResponse(challenge.payload),
            )
        )
        writeFrame(
            MiPlayProtocol.Frame(
                MiPlayProtocol.CMD_SAFETY_INFO,
                2,
                MiPlayAuth.opackWrap("cmd", MiPlayAuth.SAFETY_INFO_OFFER.toByteArray(Charsets.UTF_8)),
            )
        )
        seqCounter = 3

        // 3. authKey 派生 + 两条方向独立的 CBC 链
        val key = MiPlayAuth.deriveAuthKey(targetHost, CONTROL_PORT, localIp, localPort)
        authKey = key
        tx = MiPlayAuth.DirectionalCipher(key.toByteArray(Charsets.US_ASCII))
        rx = MiPlayAuth.DirectionalCipher(key.toByteArray(Charsets.US_ASCII))

        // 4~6. Safety 双向 HMAC 握手
        val myAuthMsg = MiPlayAuth.newAuthMsg()
        var authAlg = 4 // 默认 SHA-256（参考实现实测电视选中 authAlgorithmType=4）
        var sentOurAuthMsg = false
        var answeredPeerAuthMsg = false
        var verifiedPeerAuthMsg = false

        val deadline = System.currentTimeMillis() + 20_000
        while (!answeredPeerAuthMsg || !verifiedPeerAuthMsg) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) throw MiPlayException("Safety 握手超时（$targetHost）")

            val f = nextFrame(remaining.coerceAtLeast(200))

            when (f.command) {
                // 设备版本横幅——记录但忽略
                MiPlayProtocol.CMD_NATIVE_VERSION_ACK -> Unit

                // SAFETY_INFO_ACK——设备选择加密算法
                MiPlayProtocol.CMD_SAFETY_INFO_ACK -> {
                    runCatching {
                        val json = String(MiPlayAuth.opackUnwrap(f.payload).data, Charsets.UTF_8)
                        Regex("\"authAlgorithmType\"\\s*:\\s*\"(\\d+)\"")
                            .find(json)?.groupValues?.get(1)?.toIntOrNull()
                            ?.let { authAlg = it }
                    }
                    // 立即发我们的 authMsg（加密！）
                    if (!sentOurAuthMsg) {
                        sentOurAuthMsg = true
                        val json = """{"authMsg":"$myAuthMsg"}""".toByteArray(Charsets.UTF_8)
                        /*
                         * 这一帧必须能看出来发了什么。
                         *
                         * 接收端报 `SafetyAuth is missing authMsg` 时，唯一能
                         * 区分「我们没发」「发的是空 authMsg」「加密后对端解不开」
                         * 的办法就是打出发出去的明文。
                         */
                        Log.d(TAG, "$targetHost → SAFETY_AUTH authMsg=$myAuthMsg（明文 $json 字节）")
                        writeFrame(
                            MiPlayProtocol.Frame(
                                MiPlayProtocol.CMD_SAFETY_AUTH,
                                nextSeq(),
                                MiPlayAuth.opackWrap("cmd", json),
                            ),
                            forceSecure = true,
                        )
                    }
                }

                // SAFETY_AUTH——设备给我们它的 authMsg（加密）
                MiPlayProtocol.CMD_SAFETY_AUTH -> {
                    val json = String(MiPlayAuth.opackUnwrap(f.payload).data, Charsets.UTF_8)
                    val peerAuthMsg = Regex("\"authMsg\"\\s*:\\s*\"([a-f0-9]+)\"")
                        .find(json)?.groupValues?.get(1)
                        ?: throw MiPlayAuthException("设备 SAFETY_AUTH 里找不到 authMsg: $json")

                    // 我们的应答：HMAC(authKey, peerAuthMsg, authAlg) + result:"0"
                    val hmac = MiPlayAuth.hmacAuth(
                        key, peerAuthMsg.toByteArray(Charsets.US_ASCII), authAlg,
                    )
                    val ackJson = """{"result":"0","authMsgAck":"$hmac"}""".toByteArray(Charsets.UTF_8)
                    writeFrame(
                        MiPlayProtocol.Frame(
                            MiPlayProtocol.CMD_SAFETY_AUTH_ACK,
                            nextSeq(),
                            MiPlayAuth.opackWrap("ack", ackJson),
                        ),
                        forceSecure = true,
                    )
                    answeredPeerAuthMsg = true
                }

                // SAFETY_AUTH_ACK——设备对我们 authMsg 的 HMAC 应答
                MiPlayProtocol.CMD_SAFETY_AUTH_ACK -> {
                    val json = String(MiPlayAuth.opackUnwrap(f.payload).data, Charsets.UTF_8)

                    val result = Regex("\"result\"\\s*:\\s*\"([^\"]+)\"")
                        .find(json)?.groupValues?.get(1)
                    if (result != null && result != "0") {
                        throw MiPlayAuthException("设备安全认证拒绝，result=$result")
                    }

                    val ack = Regex("\"authMsgAck\"\\s*:\\s*\"([a-f0-9]+)\"")
                        .find(json)?.groupValues?.get(1)
                        ?: throw MiPlayAuthException("设备 SAFETY_AUTH_ACK 没有 authMsgAck: $json")
                    val expected = MiPlayAuth.hmacAuth(
                        key, myAuthMsg.toByteArray(Charsets.US_ASCII), authAlg,
                    )
                    if (ack != expected) {
                        throw MiPlayAuthException("设备 authMsgAck 不匹配（$targetHost）")
                    }
                    verifiedPeerAuthMsg = true
                }
            }
        }

        // 双向 HMAC 互验完成 → 启用安全通道
        secure = true

        /*
         * 7. 握手后第一帧：告知 sourceName。
         *
         * 和参考实现的 `handshake()` 结尾严格一致——**只发这一帧**。
         * 多发会打乱 seq：电视按 seq 校验流程阶段，撞号后
         * `SET_PLAY_SOURCE` 的 ACK 永远不回，`OPEN` 之后也不回连。
         */
        writeFrame(
            MiPlayProtocol.textFrame(
                MiPlayProtocol.CMD_SET_LOCAL_DEVICE_INFO,
                nextSeq(),
                """{"sourceName":"${escapeSourceName(sourceName)}"}""",
            )
        )
    }

    /* ============================================================
     * 投送准备
     * ============================================================ */

    /**
     * `SET_PLAY_SOURCE` —— 告诉电视内容来源。
     *
     * 与参考实现的握手后流程严格对齐，那里只有 4 帧：
     * `handshake() → set_play_source() → set_mirror_key() → open_stream()`。
     *
     * **不发、也不等任何 ACK**。真机上 `SET_PLAY_SOURCE` 的 ACK(0x0041)
     * 从来不回（日志已证实），等它就是白等。
     */
    fun preparePlayback(refFunction: String = "single_room") {
        writeFrame(
            MiPlayProtocol.textFrame(
                MiPlayProtocol.CMD_SET_PLAY_SOURCE,
                nextSeq(),
                """{"ref_channel":"controlcenter","ref_function":"$refFunction","ref_content":"music_miui"}""",
            )
        )
    }

    /**
     * 发 `SET_MIRROR_KEY(0x006c)`：把媒体通道要用的三个密钥交给电视。
     *
     * 这三个 key 由**发送端随机生成**，不是从数据库或四元组推导的。
     * 不发这一帧，电视没有解密媒体的凭据，反向连接即使建得起来也不会真正出声。
     *
     * 注意：这是**媒体密钥**，和命令通道的 authKey 是两套体系。
     */
    fun setMirrorKey(mediaAuthKey: String, streamKey: String, streamIv: String, wlanIp: String) {
        writeFrame(
            MiPlayProtocol.textFrame(
                MiPlayProtocol.CMD_SET_MIRROR_KEY,
                nextSeq(),
                """{"wlan0ip":"$wlanIp","authKey":"$mediaAuthKey","streamKey":"$streamKey","streamIV":"$streamIv"}""",
            )
        )
    }

    /**
     * 发 `OPEN`，让电视反向连过来。
     *
     * 格式：`wfd://<local_ip>:<reverse_port>?mirrorMode=1\0`
     *
     * **末尾的 NUL 是协议的一部分，不能省**——参考实现的 `open_wfd_url()`
     * 就是这么拼的，去掉之后电视不回连。
     */
    fun sendOpen(localIp: String, reversePort: Int) {
        val url = "wfd://$localIp:$reversePort?mirrorMode=1\u0000"
        writeFrame(MiPlayProtocol.textFrame(MiPlayProtocol.CMD_OPEN, nextSeq(), url))
    }

    /* ============================================================
     * 运行期命令
     * ============================================================ */

    /**
     * 读设备当前音量（0..100）。
     *
     * 发空帧 `GET_VOLUME(0x000e)`，设备回 `GET_VOLUME_ACK(0x000f)`，
     * 载荷是 4 或 5 字节标量（见 [MiPlayProtocol.decodeScalar]）。
     *
     * 读失败返回 null，不抛异常——音量只是辅助信息，拿不到不该让整个投送失败。
     */
    suspend fun getVolume(timeoutMs: Long = 3000): Int? {
        /*
         * 记下发起时的写序号。
         *
         * `GET_VOLUME` 要等一个 ACK（最长 3 秒），这期间用户可能已经拖了滑杆
         * 触发 [setVolume]。ACK 回来时如果发现 `setVolume` 之后又发生过写，
         * 说明设备报的是**改之前**的旧值，丢弃它——
         * 否则表现就是「拖到 60，过几秒又跳回去」。
         */
        val startedAtWrite = volumeWriteCount
        return try {
            Log.d(TAG, "$targetHost → GET_VOLUME（读设备音量）")
            writeFrame(MiPlayProtocol.emptyFrame(MiPlayProtocol.CMD_GET_VOLUME, nextSeq()))
            val f = waitFor(MiPlayProtocol.CMD_GET_VOLUME_ACK, timeoutMs)
            val v = MiPlayProtocol.decodeVolumeAck(f.payload)
            if (v == null) {
                Log.w(TAG, "$targetHost GET_VOLUME_ACK 无法解析（${f.payload.size}B）")
                return null
            }
            if (volumeWriteCount != startedAtWrite) {
                Log.d(TAG, "$targetHost 读音量期间用户已改过音量，丢弃这次的旧值")
                return volume
            }
            val clamped = v.coerceAtMost(MiPlayProtocol.VOLUME_CAP)
            volume = clamped
            Log.d(TAG, "$targetHost 设备音量 = $clamped")
            clamped
        } catch (e: Exception) {
            Log.w(TAG, "$targetHost 读音量失败: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    fun setVolume(level: Int) {
        val clamped = level.coerceIn(0, MiPlayProtocol.VOLUME_CAP)
        /*
         * 打日志。
         *
         * 音量是「静默」的：`SET_VOLUME` 是单向命令，设备不回 ACK，所以从我们
         * 这侧完全看不出有没有发出去。排查「音量调不动」时，没有这行日志就
         * 分不清是「UI 没触发」「命令没发出」还是「设备收到了但没生效」。
         */
        Log.d(TAG, "$targetHost → SET_VOLUME $clamped")
        /*
         * 会话已死就**不要**假装成功。
         *
         * `writeFrame` 在 `closed` 时直接 return false，调用方无从得知。用户拖了
         * 音量条、界面跟着动了，但设备一点反应没有——这正是「音量不能调」
         * 的由来（真正的原因是会话早就断了，只是没人告诉 UI）。
         */
        val sent = writeFrame(
            MiPlayProtocol.Frame(
                MiPlayProtocol.CMD_SET_VOLUME,
                nextSeq(),
                MiPlayProtocol.encodeVolume(clamped),
            )
        )
        if (!sent) throw MiPlayException("妙播会话已断开，音量命令未送达（$targetHost）")
        /*
         * 立刻写回本地记录。
         *
         * 不写的话 UI 会「调完几秒又变回 -」：状态每次都从 `volume` 读，
         * 而它只在 [getVolume] 里被赋过值。设备不会主动回报音量变化
         * （`SET_VOLUME` 的 ACK 参考实现里也不等），本地记下来是唯一可靠来源。
         */
        volumeWriteCount++
        volume = clamped
    }

    /**
     * 心跳。载荷是 `u64 BE + 8 字节零`，不是空帧。
     *
     * **必须带当前播放位置。** 电视每 5 秒收到一次「播放位置 = 0」，
     * 会把自己内部的播放时钟往回拽，表现出来就是歌词越走越慢、追不上人声。
     */
    fun heartbeat(positionMs: Long = 0) {
        val payload = MiPlayProtocol.encodeU64(positionMs.coerceAtLeast(0)) + ByteArray(8)
        writeFrame(MiPlayProtocol.Frame(MiPlayProtocol.CMD_HEARTBEAT, nextSeq(), payload))
    }

    /**
     * 上报播放进度（毫秒）。电视据此更新进度条。
     *
     * 不发这个命令，电视上就只显示歌名歌手而没有进度条。
     */
    fun setPosition(positionMs: Long) {
        writeFrame(
            MiPlayProtocol.Frame(
                MiPlayProtocol.CMD_SET_POSITION,
                nextSeq(),
                MiPlayProtocol.encodeU64(positionMs.coerceAtLeast(0)),
            )
        )
    }

    fun pause() = writeFrame(MiPlayProtocol.emptyFrame(MiPlayProtocol.CMD_PAUSE, nextSeq()))

    fun resume() = writeFrame(MiPlayProtocol.emptyFrame(MiPlayProtocol.CMD_RESUME, nextSeq()))

    fun close() = writeFrame(MiPlayProtocol.emptyFrame(MiPlayProtocol.CMD_CLOSE, nextSeq()))

    /**
     * 推歌曲元数据。
     *
     * 字段顺序与抓包一致（14 个 key）：
     * `mArtist mAlbum mTitle mDuration id mCoverUrl status volume mExtension
     *  mArt mLrc mPackageName mSourceName mDeviceState`
     *
     * - `mDuration` 是毫秒，超过 int32 上限会让进度条溢出；
     * - `mPackageName` 决定电视上显示哪个来源应用，缺了会显示成未知；
     * - `mLrc` 是 base64(UTF-8 LRC)，**没有歌词就不发这个 key**
     *   （发空串会让电视预留歌词区却不填）。
     */
    fun sendMediaInfo(
        title: String,
        artist: String,
        sourceName: String,
        album: String = "",
        durationMs: Long = 0,
        coverBase64: String = "",
        lyricsBase64: String? = null,
        packageName: String = "com.sakura.music",
    ) {
        val sb = StringBuilder(256)
        sb.append("""{"mArtist":${quote(artist)}""")
        sb.append(""","mAlbum":${quote(album)}""")
        sb.append(""","mTitle":${quote(title)}""")
        sb.append(""","mDuration":${durationMs.coerceIn(0, 0x7fffffff)}""")
        sb.append(""","id":""""")
        sb.append(""","mCoverUrl":""""")
        sb.append(""","status":0""")
        sb.append(""","volume":${volume ?: 0}""")
        sb.append(""","mExtension":3""")
        sb.append(""","mArt":${quote(coverBase64)}""")
        if (!lyricsBase64.isNullOrEmpty()) sb.append(""","mLrc":${quote(lyricsBase64)}""")
        sb.append(""","mPackageName":${quote(packageName)}""")
        sb.append(""","mSourceName":${quote(sourceName)}""")
        sb.append(""","mDeviceState":0}""")
        writeFrame(MiPlayProtocol.textFrame(MiPlayProtocol.CMD_SET_MEDIA_INFO, nextSeq(), sb.toString()))
    }

    /* ============================================================
     * 关闭
     * ============================================================ */

    /** 只断开，不发 CLOSE——CLOSE 会改变设备状态（设备会真的停下来）。 */
    fun destroy() {
        if (closed) return
        closed = true
        runCatching { readJob?.cancel() }
        runCatching { socket.close() }
        runCatching { scope.cancel() }
        frames.close()
    }

    /**
     * 主动关会话：先发 CLOSE 让设备知道，再断开。
     *
     * **是 suspend 的**，因为要给 CLOSE 留一点时间落进内核缓冲区。用
     * `Thread.sleep` 会阻塞调用它的协程线程——那是 `Dispatchers.IO` 池里的
     * 线程，投送退出时正好是用户最可能连续操作的时刻，堵住一个线程纯属浪费。
     */
    suspend fun shutdown() {
        if (closed) return
        runCatching { close() }
        kotlinx.coroutines.delay(60)
        destroy()
    }

    /**
     * **同步**发一帧 CLOSE，不等待对端应答。
     *
     * 和 [shutdown] 的区别：`shutdown()` 是 suspend 的、会 delay 60ms 等
     * 对端处理，适合在 IO 协程里用；`sendClose()` 只做 write + flush，
     * 返回时数据已经在内核发送缓冲区里，适合在**不能挂起**的路径上用
     * （比如 `MiPlaySession.stop()`，它会被 UI 线程调用）。
     *
     * ## 为什么必须同步发出去
     *
     * 妙播控制通道是独占的：不通知设备就关 socket，设备那边的会话会一直
     * 挂着。紧接着建新连接时，设备把新旧状态混在一起，报
     * `SafetyAuth is missing authMsg` 并断开——用户看到的是
     * 「投上去没问题，一切歌就退出」。
     *
     * 只要 `flush()` 返回，数据就已经交给内核了，之后关 socket 不影响
     * 这段数据的发送（内核会把它发完再发 FIN）。
     */
    fun sendClose() {
        if (closed) return
        runCatching {
            writeFrame(MiPlayProtocol.emptyFrame(MiPlayProtocol.CMD_CLOSE, nextSeq()))
        }
    }

    /* ============================================================
     * 静态入口
     * ============================================================ */

    companion object {
        private const val TAG = "MiPlayControl"

        /** 妙播固定控制端口。 */
        const val CONTROL_PORT = 8899

        /**
         * 连上 8899 并起读泵。
         *
         * `localIp`/`localPort` 必须从**已连接的 socket** 读：authKey 是四元组
         * 派生的，端口猜不出来（内核随机分配）。
         */
        suspend fun connect(
            host: String,
            scope: CoroutineScope,
            connectTimeoutMs: Int = 10_000,
            @Suppress("UNUSED_PARAMETER") readTimeoutMs: Int = 10_000,
        ): MiPlayControl = withContext(Dispatchers.IO) {
            val socket = Socket()
            socket.tcpNoDelay = true
            /*
             * **`soTimeout` 必须是 0（无限）。**
             *
             * 设成 10 秒的话，读泵的 `input.read` 在设备 10 秒没说话时抛
             * `SocketTimeoutException`，被 catch 之后走 `finally { frames.close() }`
             * ——读泵**永久死掉**，而 socket 还开着。此后所有 `waitFor` 都
             * 立刻返回超时，心跳收不到任何 ACK，会话在 15 秒后以「设备无响应」
             * 结束。设备其实一直好好的。
             *
             * 真正的超时控制交给两处：`waitFor` 的 deadline（等某个具体 ACK）
             * 和心跳的存活检测（判断设备是否还在）。读泵本身只负责「有数据就搬」。
             *
             * 需要中断阻塞中的 `read` 时靠 `socket.close()`——`destroy()` 会调它。
             */
            socket.soTimeout = 0
            socket.connect(InetSocketAddress(host, CONTROL_PORT), connectTimeoutMs)
            val ctl = MiPlayControl(host, socket, scope)
            /*
             * `localIp` / `localPort` 是 authKey 派生的一半输入（四元组），
             * **必须从已连接的 socket 读**，不能猜——端口由内核随机分配。
             *
             * 安卓上有个坑：`socket.localAddress` 可能是 IPv6 的映射地址
             * （`::ffff:192.168.1.5`）。设备那边按字符串拼四元组，我们这里
             * 带 `::ffff:` 前缀的话两边算出的 authKey 完全不同，Safety 握手
             * 会静默失败（设备不报错，只是不回 ACK）。
             */
            val rawLocal = socket.localAddress?.hostAddress.orEmpty()
            ctl.localIp = rawLocal.removePrefix("::ffff:").ifEmpty { host }
            ctl.localPort = socket.localPort
            ctl.startReadPump()
            ctl
        }

        /**
         * 只读查设备元数据（设备名、型号、房间）。
         *
         * **这是发现阶段就能拿到设备真名的关键。** 端口扫描发现的设备没有
         * mDNS TXT，名字只能是 IP；而 `GET_DEVICE_INFO(0x001e)` 在
         * **legacy 明文阶段就能查**，不需要走完 Safety 握手，也不需要投送。
         *
         * 流程：
         * 1. 连接 8899；
         * 2. 读 `0x0028` 挑战；
         * 3. 发 `0x0036`(seq 0) + `0x0029`(挑战 seq) + `0x001e`(seq 1) 三帧背靠背；
         * 4. 等 `0x001f`(seq 1) → decodeKv；
         * 5. **直接 destroy，不发 CLOSE**。
         *
         * 约束：全程绝不发 `OPEN` / `CLOSE` / `SET_*`。
         *
         * 不干扰正在投送的会话：这是一个**独立连接**，查完就断。但设备同一
         * 时间只接受一个控制连接，所以**投送中的设备不要查**（调用方判断）。
         */
        suspend fun fetchDeviceInfo(host: String, timeoutMs: Int = 1200): MiPlayDeviceInfo? {
            var ctl: MiPlayControl? = null
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            return try {
                ctl = connect(host, scope, connectTimeoutMs = timeoutMs, readTimeoutMs = timeoutMs)
                val challenge = ctl.waitFor(MiPlayProtocol.CMD_LEGACY_CHALLENGE, timeoutMs.toLong())

                ctl.writeFrame(
                    MiPlayProtocol.Frame(
                        MiPlayProtocol.CMD_NATIVE_VERSION,
                        0,
                        MiPlayAuth.LEGACY_NATIVE_VERSION.toByteArray(Charsets.US_ASCII),
                    )
                )
                ctl.writeFrame(
                    MiPlayProtocol.Frame(
                        MiPlayProtocol.CMD_LEGACY_CHALLENGE_ACK,
                        challenge.sequence,
                        MiPlayAuth.legacyChallengeResponse(challenge.payload),
                    )
                )
                ctl.writeFrame(
                    MiPlayProtocol.emptyFrame(MiPlayProtocol.CMD_GET_DEVICE_INFO, 1)
                )

                /*
                 * 最多读 8 帧，只放过 `0x0037`（版本横幅）和心跳，
                 * 其余一律视为异常直接放弃。
                 *
                 * 对任何非 0x001f 的帧都「继续等」的话，设备一旦先回别的
                 * 业务帧就会白等到超时。
                 */
                val deadline = System.currentTimeMillis() + timeoutMs
                var result: MiPlayDeviceInfo? = null
                for (i in 0 until 8) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0) break
                    val f = runCatching { ctl.nextFrame(remaining.coerceAtLeast(50)) }.getOrNull()
                        ?: break
                    if (f.command == MiPlayProtocol.CMD_GET_DEVICE_INFO_ACK) {
                        val raw = MiPlayProtocol.decodeKv(f.payload)
                        if (raw.isEmpty()) {
                            Log.d(TAG, "$host 0x001f 解析不出字段（${f.payload.size}B）")
                            break
                        }
                        result = MiPlayDeviceInfo.from(raw)
                        break
                    }
                    if (f.command == MiPlayProtocol.CMD_NATIVE_VERSION_ACK ||
                        f.command == MiPlayProtocol.CMD_HEARTBEAT
                    ) {
                        continue
                    }
                    Log.d(TAG, "$host 等 0x001f 时收到意外帧 0x${f.command.toString(16)}，放弃")
                    break
                }
                result
            } catch (e: Exception) {
                Log.d(TAG, "$host 只读查询失败: ${e.message}")
                null
            } finally {
                // 只断开，不发 CLOSE——CLOSE 会改变设备状态
                ctl?.destroy()
                scope.cancel()
            }
        }

        /** JSON 字符串转义。曲名里的引号和反斜杠不转义会把整帧变成非法 JSON。 */
        private fun quote(s: String): String {
            val sb = StringBuilder(s.length + 2)
            sb.append('"')
            for (c in s) {
                when (c) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
                }
            }
            sb.append('"')
            return sb.toString()
        }
    }
}

/**
 * 源端名字转义：`/` 转义为 `\/`。
 *
 * 设备把 `sourceName` 当 JSON 值直接回显到 UI，不转义斜杠会让某些 ROM
 * 解析失败（表现为电视上来源名显示成空白）。
 */
private fun escapeSourceName(name: String): String =
    name.replace("\\", "\\\\").replace("/", "\\/")

/** `GET_DEVICE_INFO_ACK` 里我们关心的字段。 */
data class MiPlayDeviceInfo(
    /** 用户在米家里给设备起的名字，如「客厅电视」。最贴近用户认知。 */
    val miName: String? = null,
    /** 米家房间名，如「客厅」。 */
    val roomName: String? = null,
    /** 硬件型号，如 "Android TV"。不同 ROM 差异大。 */
    val model: String? = null,
    val deviceType: String? = null,
    /** 米家设备 ID（`miotDid`），全局唯一，可用于识别同一台设备。 */
    val miotDid: String? = null,
    val serialNumber: String? = null,
    val romVersion: String? = null,
    /** 声道（center / left / right），多房间音频用。 */
    val channel: String? = null,
    val groupName: String? = null,
    /** 原始 KV，未识别的字段也留着（排查 ROM 差异时要看）。 */
    val raw: Map<String, String> = emptyMap(),
) {
    /** 展示名：优先米家名字，其次房间 + 型号，最后型号。 */
    val displayName: String
        get() = miName
            ?: listOfNotNull(roomName, model).takeIf { it.isNotEmpty() }?.joinToString(" ")
            ?: model
            ?: "小米妙播设备"

    companion object {
        fun from(raw: Map<String, String>): MiPlayDeviceInfo {
            fun pick(vararg keys: String): String? =
                keys.firstNotNullOfOrNull { raw[it]?.trim()?.takeIf(String::isNotEmpty) }

            return MiPlayDeviceInfo(
                miName = pick("miName"),
                roomName = pick("roomName"),
                model = pick("model"),
                deviceType = pick("deviceType"),
                miotDid = pick("miotDid"),
                serialNumber = pick("serialNumber", "sn"),
                romVersion = pick("romVersion"),
                channel = pick("channel"),
                groupName = pick("groupName"),
                raw = raw,
            )
        }
    }
}

/** 控制通道的运行时错误。 */
class MiPlayException(message: String) : Exception(message)
