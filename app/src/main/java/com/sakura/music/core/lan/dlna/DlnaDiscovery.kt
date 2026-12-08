package com.sakura.music.core.lan.dlna

import com.sakura.music.core.lan.LanNet
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * SSDP 发现。
 *
 * 只在**局域网**里有意义：`239.255.255.250` 是本地链路组播地址，不会跨路由、更不会跨公网。
 * 所以这段代码只能在客户端跑（桌面 / 安卓），放在 VPS 上的网关里是发现不到任何东西的。
 *
 * 只搜 `MediaRenderer:1`：我们要的是「能把音频播出来的设备」。用 `ssdp:all` 会把路由器、
 * 打印机、NAS 媒体服务器一起捞进来——实测路由器会响应 rootdevice 但没有 AVTransport，
 * 混在列表里纯属噪音。
 */
object DlnaDiscovery {

    private const val SSDP_ADDRESS = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val TAG = "DlnaDiscovery"

    /**
     * 收到过应答之后，连续这么久没有新应答就提前结束搜索。
     *
     * 局域网里 SSDP 应答通常几十毫秒内到齐，死等满整个窗口只是让用户干等。
     * 700ms 够覆盖多台设备以及 `MX` 带来的随机延迟抖动。
     */
    private const val IDLE_EXIT_MS = 700L
    private const val MEDIA_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"

    /** 一次扫描的默认等待窗口。局域网设备通常几十毫秒内就回，3 秒足够覆盖慢的。 */
    const val DEFAULT_SEARCH_MS = 3_000L

    data class Hit(
        /** 设备描述文档地址，后续所有信息都从这里来。 */
        val location: String,
        /** 应答方 IP，用于拼 controlURL 与给用户看。 */
        val address: String,
        /** 设备自己报的 USN，作为稳定身份（同一设备换 IP 也不变）。 */
        val usn: String,
        /** 设备报的 SERVER 头，能看出厂商与 UPnP 版本。 */
        val server: String,
    )

    /** 一轮扫描的结果。`error` 非空说明 socket 层就没起来，空列表不代表局域网里没有设备。 */
    data class Result(val hits: List<Hit>, val error: String)

    private fun buildSearch(st: String, mxSeconds: Int): ByteArray = buildString {
        append("M-SEARCH * HTTP/1.1\r\n")
        append("HOST: ").append(SSDP_ADDRESS).append(':').append(SSDP_PORT).append("\r\n")
        append("MAN: \"ssdp:discover\"\r\n")
        append("MX: ").append(mxSeconds).append("\r\n")
        append("ST: ").append(st).append("\r\n")
        append("\r\n")
    }.toByteArray(Charsets.ISO_8859_1)

    private fun headerValue(text: String, name: String): String {
        val pattern = Regex("(?im)^$name:\\s*(.+)$")
        return pattern.find(text)?.groupValues?.get(1)?.trim().orEmpty()
    }

    /**
     * 发一轮 M-SEARCH 并收集应答。
     *
     * 广播 + 组播**两个目标都发**：多数设备只听组播，但少数（尤其老旧电视）只认
     * `255.255.255.255` 广播。实测那台 Redmi 电视两种都回，但这不是普遍规律。
     *
     * [onSocketError] 用来把「socket 根本没起来」和「局域网里没有设备」区分开：前者是
     * 协议层失败（无网卡、1900 被占、防火墙拦 UDP），用户需要知道该去关哪个服务；
     * 不区分的话界面只会说「没有找到设备」，方向完全错了。
     */
    suspend fun search(
        context: android.content.Context,
        timeoutMs: Long = DEFAULT_SEARCH_MS,
    ): Result = withContext(Dispatchers.IO) {
        val hits = LinkedHashMap<String, Hit>()
        var failure = ""

        // 不拿组播锁的话，Wi-Fi 芯片会把 1900 的组播直接丢掉。
        LanNet.acquireMulticastLock(context, "sakura-dlna-ssdp").use {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    // 绑在 0 端口：我们只发查询、收单播应答，不需要占 1900
                    // （1900 在 Android 上常被系统或别的 DLNA 应用占着，抢它只会失败）。
                    bind(InetSocketAddress(0))
                    soTimeout = RECEIVE_SLICE_MS
                    broadcast = true
                }

                /*
                 * MX 必须**小于**监听窗口。
                 *
                 * SSDP 允许设备在 0~MX 秒内随机延迟应答。MX 等于窗口时，最晚那批应答
                 * 正好落在收工之后——慢设备（电视休眠唤醒、Wi-Fi 省电模式）会被随机漏掉，
                 * 重扫一次又能出来，就是典型的「有时扫得到有时扫不到」。留 1 秒余量。
                 */
                val mx = maxOf(1, (timeoutMs / 1000).toInt() - 1)
                val packet = buildSearch(MEDIA_RENDERER, mx)
                val targets = listOf(
                    InetAddress.getByName(SSDP_ADDRESS),
                    InetAddress.getByName("255.255.255.255"),
                )
                for (target in targets) {
                    runCatching {
                        socket.send(DatagramPacket(packet, packet.size, InetSocketAddress(target, SSDP_PORT)))
                    }
                }

                val deadline = System.currentTimeMillis() + timeoutMs
                val buffer = ByteArray(4096)
                /*
                 * 收到过应答之后，连续这么久没有新应答就提前收工。
                 *
                 * 局域网里 SSDP 应答通常在几十毫秒内到齐，死等满整个窗口
                 * （默认 3 秒）纯属让用户干等——这是「搜索好慢」的主要来源之一。
                 *
                 * 700ms 的静默期够覆盖：多台设备、以及 `MX` 让设备随机延迟应答
                 * 的那点抖动。一台设备都没有时走不到这里（`hits` 为空），
                 * 仍然等满窗口——否则「网里没设备」会被误判成「扫完了」。
                 */
                var lastHitAt = 0L
                while (System.currentTimeMillis() < deadline) {
                    val response = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(response)
                    } catch (_: SocketTimeoutException) {
                        if (hits.isNotEmpty() &&
                            System.currentTimeMillis() - lastHitAt >= IDLE_EXIT_MS
                        ) {
                            Log.d(TAG, "SSDP 静默 ${IDLE_EXIT_MS}ms，提前结束（已收 ${hits.size} 台）")
                            break
                        }
                        continue
                    } catch (_: Exception) {
                        break
                    }
                    val text = String(response.data, 0, response.length, Charsets.ISO_8859_1)
                    // 只看 M-SEARCH 的应答（HTTP/1.1 200 OK），NOTIFY 通告走另一条路径。
                    if (!text.startsWith("HTTP/1.1 200", ignoreCase = true) &&
                        !text.startsWith("HTTP/1.0 200", ignoreCase = true)
                    ) {
                        continue
                    }

                    val location = headerValue(text, "LOCATION")
                    if (location.isEmpty()) continue

                    val usn = headerValue(text, "USN")
                    val st = headerValue(text, "ST")
                    /*
                     * 有的设备对 MediaRenderer 的搜索会顺带回 rootdevice / 各 service，
                     * 只要它确实是个 MediaRenderer 就收下；其余丢弃。
                     */
                    val lowerSt = st.lowercase()
                    val lowerUsn = usn.lowercase()
                    if (st.isNotEmpty() &&
                        !lowerSt.contains("mediarenderer") &&
                        !lowerUsn.contains("mediarenderer")
                    ) {
                        continue
                    }

                    val key = usn.ifEmpty { location }
                    if (hits.containsKey(key)) continue
                    /*
                     * 应答的源地址要取 IPv4。
                     *
                     * 双栈网络里 `DatagramPacket.address` 可能是 `::ffff:192.168.50.218`
                     * 或纯 IPv6，而设备的 `LOCATION` 通常是 IPv4 地址、SOAP 也只走 IPv4。
                     * 拿 IPv6 字符串当显示地址会出现「192.168.50.218 和 fe80::1 是同一台」
                     * 这种重复行，跨协议独占登记（按 IP 对）也会失效。
                     */
                    val address = response.address?.hostAddress.orEmpty()
                        .removePrefix("::ffff:")
                        .takeIf { it.isNotEmpty() && !it.contains(':') }
                        .orEmpty()
                    hits[key] = Hit(
                        location = location,
                        address = address,
                        usn = usn.ifEmpty { "location:$location" },
                        server = headerValue(text, "SERVER"),
                    )
                    // 记下最后一次命中的时刻，供上面的静默提前退出判断
                    lastHitAt = System.currentTimeMillis()
                }
            } catch (error: Exception) {
                /*
                 * socket 层失败要报出去：`BindException` 说明端口被别的 DLNA 软件占了，
                 * `SecurityException` / 网络不通是权限或网卡问题。两种情况都不会有设备应答，
                 * 但和「局域网里真的没有电视」是两回事。
                 */
                failure = when (error) {
                    is java.net.BindException -> "SSDP 端口被占用（可能有别的 DLNA 软件在跑）"
                    is SecurityException -> "SSDP 被系统拒绝（网络权限或防火墙）"
                    else -> "SSDP 监听失败：${error.message ?: error.javaClass.simpleName}"
                }
            } finally {
                runCatching { socket?.close() }
            }
        }

        Result(hits.values.toList(), failure)
    }

    /** 单个 recv 的等待切片。切成小段是为了能及时看到超时并退出循环。 */
    private const val RECEIVE_SLICE_MS = 250

    /**
     * 持续监听 SSDP 通告（`NOTIFY`），设备一上线就回调。
     *
     * ## 为什么要它
     *
     * `search()` 是「主动问一次、等几秒、收工」。用户打开面板时看到的空白列表
     * 就是这几秒——而设备可能在上次扫描之后才开机，或者在扫描窗口之后才应答。
     *
     * 桌面端 `watchAnnouncements()` 做的就是这件事：常驻监听 1900 端口，
     * 收到 `ssdp:alive` 立刻报设备、收到 `ssdp:byebye` 立刻摘掉。设备在
     * 面板打开后开机也能自动出现，不需要用户再点刷新。
     *
     * ## 和 `search()` 的分工
     *
     * - `search()`：用户主动点「扫描」时的即时结果，3 秒内出全；
     * - `watch()`：常驻，补上「扫描之后才上线的设备」。
     *
     * 两者结果都进同一张表，所以**必须按 USN 去重**——同一台设备会被
     * 两条路径各报一次。
     *
     * @param onAlive 设备上线（含周期性重播，调用方需自行去重）。
     * @param onByeBye 设备下线，参数是它的 USN。
     * @return 关掉监听用的句柄。
     */
    fun watch(
        onAlive: (Hit) -> Unit,
        onByeBye: (String) -> Unit,
    ): AutoCloseable {
        /*
         * 用 `MulticastSocket` 而不是 `DatagramSocket`。
         *
         * `joinGroup` 在安卓上只有 `MulticastSocket` 提供——`DatagramSocket`
         * 没有这个方法（桌面 JDK 的 `DatagramSocket` 有，安卓的没有，这是个
         * 容易踩的移植差异）。
         *
         * 构造时传 `null` 表示「先不绑定」，随后显式 `bind(1900)`：
         * 需要 `reuseAddress` 生效才能和系统自带的 DLNA 服务共存。
         */
        val socket = java.net.MulticastSocket(null as java.net.SocketAddress?).apply {
            reuseAddress = true
        }
        /*
         * 用 `AtomicBoolean` 而不是普通 `var`：这个标记由调用线程写
         * （`AutoCloseable.close()`），由协程线程读（`while (!closed)`）。
         * 普通 `var` 在 JIT 优化后可能被提升到寄存器，读线程**永远看不到关闭**
         * ——协程继续跑，socket 和组播锁都不释放。`@Volatile` 只能标在字段上，
         * 局部变量用不了，所以用原子类。
         */
        val closed = java.util.concurrent.atomic.AtomicBoolean(false)

        /*
         * 绑定 1900 收 NOTIFY。
         *
         * 安卓上这一步**可能失败**：系统自带的 DLNA 服务、其它投屏应用
         * 经常已经占着 1900。失败不是致命错误——`search()` 仍然可用，
         * 只是「扫描之后才上线的设备」发现不了。所以这里吞掉异常，
         * 让 `watch` 退化成空操作而不是让整个模块崩掉。
         */
        val bound = runCatching {
            socket.bind(java.net.InetSocketAddress(SSDP_PORT))
            /*
             * 加入组播组。多网卡 / 权限不足时也会失败，同样不致命：
             * socket 还在，只是收不到组播通告（单播的 NOTIFY 仍能收到）。
             */
            runCatching {
                /*
                 * 单参 `joinGroup(InetAddress)` 会自己选默认网卡。
                 *
                 * 带 `NetworkInterface` 的重载在部分安卓版本上不可用，
                 * 而多网卡场景下选错也只是收不到组播通告——`search()`
                 * 那条路完全不受影响，所以不值得为它加版本分支。
                 */
                socket.joinGroup(InetAddress.getByName(SSDP_ADDRESS))
            }
            true
        }.getOrElse {
            Log.d(TAG, "SSDP 通告监听没起来（${it.javaClass.simpleName}），只靠主动搜索")
            false
        }

        if (!bound) {
            runCatching { socket.close() }
            return AutoCloseable { }
        }

        val job = CoroutineScope(Dispatchers.IO).launch {
            val buffer = ByteArray(4096)
            while (isActive && !closed.get()) {
                try {
                    socket.soTimeout = RECEIVE_SLICE_MS
                    val packet = java.net.DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val text = String(packet.data, 0, packet.length, Charsets.ISO_8859_1)
                    // 只处理 NOTIFY，M-SEARCH 的应答走 search() 那条路
                    if (!Regex("(?i)^NOTIFY\\s+\\*\\s+HTTP/1\\.1").containsMatchIn(text)) continue

                    val nt = headerValue(text, "NT")
                    if (!nt.lowercase().contains("mediarenderer")) continue
                    val nts = headerValue(text, "NTS").lowercase()
                    val usn = headerValue(text, "USN")

                    if (nts == "ssdp:alive") {
                        val location = headerValue(text, "LOCATION")
                        if (location.isEmpty()) continue
                        val address = packet.address?.hostAddress.orEmpty()
                            .removePrefix("::ffff:")
                            .takeIf { it.isNotEmpty() && !it.contains(':') }
                            .orEmpty()
                        runCatching {
                            onAlive(
                                Hit(
                                    location = location,
                                    address = address,
                                    usn = usn.ifEmpty { "location:$location" },
                                    server = headerValue(text, "SERVER"),
                                ),
                            )
                        }
                    } else if (nts == "ssdp:byebye" && usn.isNotEmpty()) {
                        runCatching { onByeBye(usn) }
                    }
                } catch (_: java.net.SocketTimeoutException) {
                    // 切片超时：回到循环头重新判 closed
                } catch (_: Exception) {
                    if (closed.get()) break
                }
            }
        }

        return AutoCloseable {
            closed.set(true)
            job.cancel()
            runCatching { socket.close() }
        }
    }
}
