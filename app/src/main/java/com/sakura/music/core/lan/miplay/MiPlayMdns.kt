package com.sakura.music.core.lan.miplay

import android.content.Context
import android.util.Log
import com.sakura.music.core.lan.LanNet
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 自建的 mDNS 查询器。
 *
 * ## 为什么不能只靠 `NsdManager`
 *
 * `NsdManager` 底下依赖系统的 `mdnsd` 守护进程。这个进程**不是每台设备都有**：
 *
 * - **Android 模拟器根本没有 `/system/bin/mdnsd`**。实测 `dumpsys servicediscovery`
 *   里每次 `DISCOVER_SERVICES` 后面紧跟 `DAEMON_CLEANUP`，而应用侧拿到的是
 *   `onStartDiscoveryFailed(code=0)`（`FAILURE_INTERNAL_ERROR`），
 *   四个服务全部启动失败——**静默失败**，`onServiceFound` 一次都不调用。
 * - 部分精简 ROM、开了「隐私 DNS」的机型上同样缺失或受限。
 *
 * 而 DLNA 在同一个模拟器上是好的，因为它走自建 UDP socket 发 SSDP，完全不碰 `mdnsd`。
 * 这正是「DLNA 能扫到、妙播扫不到」的直接原因。
 *
 * 所以这里自己发 mDNS 查询、自己解 DNS 报文。桌面端（`cast/mdns.ts`）也是这么做的，
 * 理由相同：Electron 里没有可用的系统服务发现。
 *
 * ## 顺带解决的两个 `NsdManager` 缺陷
 *
 * 1. **resolve 并发限制**：`NsdManager` 同一进程同时只允许一个 resolve 在飞，
 *    第二个直接 `FAILURE_ALREADY_ACTIVE` 且不报错。一台设备广播多条服务时，
 *    只有第一条能解析成功。自建解析没有这个限制——一次响应里就带着
 *    PTR/SRV/TXT/A 全部记录，本来就是一次拿全。
 * 2. **discovery 配额**：和 Cast、其他应用抢那 4~8 个名额。自建查询是独立 socket。
 */
class MiPlayMdns(private val context: Context) {

    companion object {
        private const val TAG = "MiPlayMdns"
        private const val GROUP = "224.0.0.251"
        private const val PORT = 5353

        /** mDNS 报文上限。正常响应几百字节，9000 足够容纳多记录聚合。 */
        private const val MAX_PACKET = 9000

        /**
         * 单次 `receive` 的阻塞时间。
         *
         * 用 `soTimeout` 而不是 `withTimeoutOrNull`：后者中断不了阻塞在
         * `DatagramSocket.receive` 上的线程，只能等它自己返回，
         * 结果是取消要拖到下一个包到达——面板关掉了扫描还在跑。
         */
        private const val RECEIVE_SLICE_MS = 200

        /**
         * 常驻监听里两个 socket 的轮转间隔。
         *
         * `receive()` 是阻塞的，组播 socket 占着一个切片时单播应答读不到。
         * 所以常驻监听用比 [RECEIVE_SLICE_MS] 更短的 50ms 轮转：单播设备
         * （只回单播的那些，桌面端实测 `SoundFlow-Pad` 就是）最坏只多等 50ms。
         *
         * 不能用 1ms 或 0：那样循环会空转成忙等，白白吃 CPU。
         */
        private const val UNICAST_ROTATE_MS = 50

        /**
         * 收到过包之后，连续这么久没有新包就提前收工。
         *
         * 局域网里应答在几十毫秒内就全到齐，死等满整个窗口只是让用户干等。
         * 600ms 的静默期足够覆盖多台设备、分片响应、以及 PTR 与 SRV/TXT
         * 之间的间隔。
         */
        private const val IDLE_EXIT_MS = 600L

        /**
         * 持续监听时主动重发查询的间隔。
         *
         * mDNS 设备**不是一直广播**：多数只在被查询时应答，有的固件周期长达
         * 120 秒。30 秒兼顾「开机后及时被发现」和「不刷出可观流量」——
         * 一轮只有 4 个查询包。
         */
        private const val REQUERY_MS = 30_000L
    }

    /**
     * 查一轮，返回解析成功的全部服务记录。
     *
     * @param services 服务类型列表，如 `_mi-connect._udp.local`。
     * @param timeoutMs 收包窗口。
     */
    suspend fun query(services: List<String>, timeoutMs: Long): List<MdnsPacket.Record> =
        withContext(Dispatchers.IO) {
            if (services.isEmpty()) return@withContext emptyList()

            /*
             * 组播锁仍然必须拿：不拿的话 Wi-Fi 芯片会把发出去的组播包和回来的
             * 单播响应一并过滤掉（见 LanNet 里的说明）。
             */
            val lock = LanNet.acquireMulticastLock(context, "sakura-miplay-rawmdns")
            var socket: DatagramSocket? = null
            try {
                val group = InetAddress.getByName(GROUP)
                socket = DatagramSocket(null).apply {
                    // 先 reuseAddress 再 bind：否则系统分配的临时端口可能和别的 socket 撞
                    reuseAddress = true
                    bind(InetSocketAddress(0))
                    soTimeout = RECEIVE_SLICE_MS
                }
                val s = socket

                for (service in services) {
                    val packet = buildQuery(service)
                    runCatching { s.send(DatagramPacket(packet, packet.size, group, PORT)) }
                        .onFailure { Log.d(TAG, "发送查询失败（$service）: ${it.message}") }
                }

                val acc = MdnsPacket.Accumulator()
                val deadline = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(MAX_PACKET)

                /*
                 * 收到过包之后，连续这么多毫秒没有新包就提前收工。
                 *
                 * 局域网里设备应答在几十毫秒内就全到齐了，死等满整个窗口
                 * （1200ms）纯属让用户干等——「搜索好慢」的直接来源之一。
                 *
                 * 600ms 的静默期足够覆盖：多台设备、分片响应、以及设备
                 * 先答 PTR 再补 SRV/TXT 的那点间隔。而如果一台设备都没有，
                 * 走不到这里（`acc.packets == 0`），仍然等满窗口——
                 * 否则「网里没设备」会被误判成「刚扫完」。
                 */
                var lastPacketAt = 0L
                while (System.currentTimeMillis() < deadline) {
                    val incoming = DatagramPacket(buf, buf.size)
                    // soTimeout 抛异常 = 这个 200ms 窗口没有包，继续等下一个窗口
                    val received = runCatching { s.receive(incoming); true }.getOrDefault(false)
                    if (!received) {
                        if (acc.packets > 0 &&
                            System.currentTimeMillis() - lastPacketAt >= IDLE_EXIT_MS
                        ) {
                            Log.d(TAG, "静默 ${IDLE_EXIT_MS}ms，提前结束")
                            break
                        }
                        continue
                    }
                    lastPacketAt = System.currentTimeMillis()
                    runCatching { acc.feed(buf, incoming.offset, incoming.length) }
                        .onFailure { Log.d(TAG, "解析响应失败: ${it.message}") }
                }

                val result = acc.finish()
                /*
                 * 日志要能区分三种「0 条」：没收到包、收到但解不出、解出了但没拼齐。
                 * 这三种的排查方向完全不同（网络 / 解析 / 分片），只打一个 0 等于没打。
                 */
                Log.d(
                    TAG,
                    "原生 mDNS: 查询 ${services.size} 个类型，收到 ${acc.packets} 个响应包，" +
                        "解析出 ${result.size} 条服务",
                )
                result
            } catch (e: Exception) {
                Log.d(TAG, "原生 mDNS 查询失败: ${e.message}")
                emptyList()
            } finally {
                runCatching { socket?.close() }
                runCatching { lock?.close() }
            }
        }

    /**
     * 持续监听：常驻收 mDNS 响应，收到新设备就回调。
     *
     * ## 为什么要它
     *
     * `query()` 是「问一轮、等 1.2 秒、收工」。设备如果在这之后才开机，
     * 或者第一次查询的包丢了，用户就得手动点刷新。
     *
     * 桌面端 `watchMiPlayServices()` 做的就是这件事（今天新增）：
     * 常驻监听 5353，设备周期广播一到就报上来。
     *
     * ## 为什么还要定期重发查询
     *
     * mDNS 设备**不是一直广播**：多数只在被查询时应答，或者周期很长（有的
     * 固件 120 秒一次）。所以光被动收包会漏掉「已经在线但没在广播」的设备。
     * 这里每隔 [REQUERY_MS] 主动问一次，兼顾「被动收」和「主动问」。
     *
     * @param services 要监听的服务类型。
     * @param onRecord 收到新记录时回调（调用方负责去重）。
     * @return 关掉监听用的句柄。
     */
    fun watch(
        services: List<String>,
        onRecord: (MdnsPacket.Record) -> Unit,
    ): AutoCloseable {
        if (services.isEmpty()) return AutoCloseable { }
        /*
         * 用 `AtomicBoolean` 而不是普通 `var`：这个标记由调用线程写
         * （`AutoCloseable.close()`），由协程线程读（`while (!closed)`）。
         * 普通 `var` 在 JIT 优化后可能被提升到寄存器，读线程**永远看不到关闭**
         * ——协程继续跑，socket 和组播锁都不释放，等于关不掉。
         *
         * `@Volatile` 只能标在字段上，局部变量用不了，所以用原子类。
         */
        val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        val scope = CoroutineScope(Dispatchers.IO)

        val job = scope.launch {
            val lock = runCatching {
                LanNet.acquireMulticastLock(context, "sakura-miplay-watch")
            }.getOrNull()
            var multicast: java.net.MulticastSocket? = null
            var unicast: java.net.DatagramSocket? = null
            try {
                val group = InetAddress.getByName(GROUP)
                /*
                 * **两个 socket，缺一不可。**
                 *
                 * 1. 绑 5353 收**组播**应答——大部分电视、音箱走这条路；
                 * 2. 绑临时端口收**单播**应答。
                 *
                 * 有些设备只回单播（桌面端实测小米平板 `SoundFlow-Pad`）：
                 * 它收到查询后不往 224.0.0.251 组播，而是直接发回请求方的源端口。
                 * 查询报文里的 QU 位（0x8001）就是「请单播回我」的意思，设备照做了，
                 * 但我们只绑 5353 的话，那个单播包发到临时端口，**永远收不到**。
                 *
                 * 桌面端 `mdns.ts` 的实测对照（同一网络、同一时刻）：
                 *     绑 5353    → 只扫到电视
                 *     绑临时端口 → 电视 + 平板 SoundFlow-Pad
                 */
                val m = java.net.MulticastSocket(null as java.net.SocketAddress?).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PORT))
                    soTimeout = RECEIVE_SLICE_MS
                }
                multicast = m
                /*
                 * 加入 224.0.0.251 组播组。
                 *
                 * 绑不上（系统 mdnsd 占着 5353）就退化成只能发查询、收不到组播响应
                 * ——那种情况下单播 socket 仍然可能收到应答，所以不当作致命错误。
                 */
                runCatching { m.joinGroup(group) }
                    .onFailure { Log.d(TAG, "加入 mDNS 组播组失败: ${it.message}") }

                /*
                 * 单播 socket：绑端口 0 让系统分配临时端口。
                 *
                 * **不加 joinGroup**：它只负责收单播应答，不需要组播成员身份。
                 * 加了反而会和上面那个抢组播分发。
                 *
                 * 绑不上就退化成只有组播——不当作致命错误。
                 */
                unicast = runCatching {
                    java.net.DatagramSocket(null as java.net.SocketAddress?).apply {
                        reuseAddress = true
                        bind(InetSocketAddress(0))
                        soTimeout = RECEIVE_SLICE_MS
                    }
                }.getOrElse {
                    Log.d(TAG, "单播 socket 没起来（只收组播）: ${it.javaClass.simpleName}")
                    null
                }

                val acc = MdnsPacket.Accumulator()
                var lastQueryAt = 0L
                val buf = ByteArray(4096)

                while (isActive && !closed.get()) {
                    /*
                     * 定期主动查询。
                     *
                     * 30 秒：短到设备开机后半分钟内一定被发现，长到不会在
                     * 局域网上刷出可观的流量（一轮 4 个查询包）。
                     *
                     * **两个 socket 都发**：设备两种回法（组播 / 单播到源端口）
                     * 才能都到达我们。发到 5353 的包对端看到源端口是 5353 时
                     * 可能回组播；从临时端口发出时对端多半回单播。
                     */
                    val now = System.currentTimeMillis()
                    if (now - lastQueryAt >= REQUERY_MS) {
                        lastQueryAt = now
                        for (service in services) {
                            val packet = buildQuery(service)
                            runCatching {
                                m.send(DatagramPacket(packet, packet.size, group, PORT))
                            }
                            unicast?.let { u ->
                                runCatching {
                                    u.send(DatagramPacket(packet, packet.size, group, PORT))
                                }
                            }
                        }
                    }

                    /*
                     * 两个 socket 轮转收。
                     *
                     * **组播 socket 的超时必须短**：`receive()` 是阻塞的，
                     * 单播应答要等组播这一整个切片结束才能被读到。切片给 200ms
                     * 的话，单播设备（只回单播的那些）最坏要多等 200ms 才被发现。
                     *
                     * 50ms 的取舍：每轮多几次系统调用（可忽略），换来单播延迟
                     * 从「一个切片」降到 50ms。查询是 30 秒一次，平时没有流量，
                     * 空转成本主要是 `delay(10)` 的唤醒。
                     */
                    var got = false
                    try {
                        m.soTimeout = UNICAST_ROTATE_MS
                        val incoming = DatagramPacket(buf, buf.size)
                        m.receive(incoming)
                        got = true
                        dispatch(acc, buf, incoming, onRecord)
                    } catch (_: java.net.SocketTimeoutException) {
                        // 组播切片超时：接着看单播
                    } catch (e: Exception) {
                        if (closed.get()) break
                        Log.d(TAG, "组播监听出错: ${e.javaClass.simpleName}")
                    } finally {
                        runCatching { m.soTimeout = RECEIVE_SLICE_MS }
                    }
                    /*
                     * 单播 socket 用 1ms 超时轮询：它平时没有流量，
                     * 设了超时也只是白等一小会儿。
                     */
                    val u = unicast
                    if (u != null) {
                        try {
                            u.soTimeout = 1
                            val incoming = DatagramPacket(buf, buf.size)
                            u.receive(incoming)
                            dispatch(acc, buf, incoming, onRecord)
                        } catch (_: java.net.SocketTimeoutException) {
                            // 没有单播应答，正常
                        } catch (e: Exception) {
                            if (closed.get()) break
                            Log.d(TAG, "单播监听出错: ${e.javaClass.simpleName}")
                        } finally {
                            runCatching { u.soTimeout = RECEIVE_SLICE_MS }
                        }
                    }
                    if (!got) {
                        // 两个 socket 都没数据：让出 CPU，避免空转
                        delay(UNICAST_ROTATE_MS.toLong())
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "mDNS 监听没起来: ${e.javaClass.simpleName}")
            } finally {
                runCatching { multicast?.close() }
                runCatching { unicast?.close() }
                runCatching { lock?.close() }
            }
        }

        return AutoCloseable {
            closed.set(true)
            /*
             * 只 cancel，不直接关 socket。
             *
             * `socket` 是协程内的局部变量，外面拿不到；而 `job.cancel()` 会让
             * `receive()` 抛 `CancellationException` 跳出循环，`finally` 里
             * 照常关闭 socket 和组播锁。这样关闭路径只有一条，不会双重关闭。
             */
            job.cancel()
        }
    }

    /**
     * 把一个收到的 UDP 包喂进累积器，有新增记录就回调。
     *
     * 组播和单播两个 socket 共用这一份逻辑——报文结构完全一样，
     * 只是传输方式不同（组播 vs 单播）。
     */
    private fun dispatch(
        acc: MdnsPacket.Accumulator,
        buf: ByteArray,
        incoming: DatagramPacket,
        onRecord: (MdnsPacket.Record) -> Unit,
    ) {
        val before = acc.packets
        runCatching { acc.feed(buf, incoming.offset, incoming.length) }
        /*
         * 只有**收到新的有效响应包**才回调，否则每个周期广播都会触发一次
         * （TXT 里的时间戳每次都不同，按内容比对永远不等）。
         *
         * `finish()` 是幂等的快照，重复调用只是把当前累积的记录再拼一遍
         * ——调用方按 host 去重，重复上报无害。
         */
        if (acc.packets > before) {
            acc.finish().forEach { record ->
                runCatching { onRecord(record) }
            }
        }
    }

    /**
     * 构造一条 PTR 查询。
     *
     * ID 用 0：mDNS 规定 ID 无意义（响应可能来自任意应答方），也便于忽略
     * 「响应 ID 与请求 ID 不一致」这类无意义的校验。
     */
    private fun buildQuery(name: String): ByteArray {
        val out = ByteArrayOutputStream(64)
        out.write(0); out.write(0)          // ID = 0
        out.write(0); out.write(0)          // Flags：标准查询
        out.write(0); out.write(1)          // QDCOUNT = 1
        out.write(0); out.write(0)          // ANCOUNT
        out.write(0); out.write(0)          // NSCOUNT
        out.write(0); out.write(0)          // ARCOUNT
        for (label in name.split('.')) {
            if (label.isEmpty()) continue
            val bytes = label.toByteArray(Charsets.UTF_8)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)                        // 名字结束
        out.write(0); out.write(12)         // QTYPE = PTR
        out.write(0); out.write(1)          // QCLASS = IN
        return out.toByteArray()
    }
}
