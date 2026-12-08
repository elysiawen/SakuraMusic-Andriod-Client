package com.sakura.music.core.lan.miplay

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.sakura.music.core.lan.LanNet
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * 小米妙播设备发现。
 *
 * 协议规范（参考实现实测）：
 * - 主服务 `_mi-connect._udp`：小米音箱/电视广播，SRV 端口 56666 或 5353；
 *   TXT 关键字段：`name`（用户自定义设备名）、`apps`（含 `[5]` 表示支持妙播）、
 *   `sec=2`（可能影响认证策略）、`dev`、`idHash`、`model`；
 * - 副服务 `_lyra-mdns._udp`：部分小米设备只广播这个；
 * - 控制通道端口固定 TCP **8899**（不是 SRV 宣告的那个）。
 *
 * 和 Cast 的 mDNS 区别：Cast 只扫一个服务，妙播要扫四个；同一台电视可能同时
 * 广播多条，要按「有 apps=[5] / _mi-connect / 有明确 name」优先级合并。
 *
 * ## 为什么还要扫 8899
 *
 * 和 Cast 那边同样的理由：实测那台小米电视在 HyperOS 下**一条 `_mi-connect`
 * 都不发**，但 8899 完全可用。只靠 mDNS 的话它永远不出现，用户会以为
 * 局域网里没有可投放设备。端口扫描发现的设备没有 mDNS TXT，名字只能是 IP，
 * 这时用 `GET_DEVICE_INFO` 的 legacy 明文查询补出真名。
 */
class MiPlayDiscovery(private val context: Context) {

    companion object {
        private const val TAG = "MiPlayDiscovery"

        /**
         * 妙播可能出现的全部 mDNS 服务名。
         *
         * 不同固件广播的服务不一样，只查其中一两个会「在我这儿能扫到」：
         * - `_mi-connect._udp`     主流，所有参考实现都查；
         * - `_lyra-mdns._udp`      HyperOS 3 的接续通道（平板只广播这个）；
         * - `_miplay_lan._tcp`     sound-share 探这个，能扫到前两个漏掉的；
         * - `_miplay_audio._tcp`   lx06 的 mpas 接收端注册的。
         *
         * 实测（2026-12）：电视走 `_mi-connect`，平板只走 `_lyra-mdns`。
         */
        private val ALL_SERVICES = listOf(
            "_mi-connect._udp.",
            "_lyra-mdns._udp.",
            "_miplay_lan._tcp.",
            "_miplay_audio._tcp.",
        )

        /** 妙播固定控制端口。 */
        const val CONTROL_PORT = 8899

        /**
         * 自建 mDNS 用的服务全名（**带 `.local` 后缀**）。
         *
         * 和 [ALL_SERVICES] 的区别：`NsdManager` 要的是不带 `.local` 且带尾点的
         * 格式，而自建查询要的是完整的 FQDN。两套格式混用会让查询一个都发不出去
         * （发出去也没人应答），所以明确分成两个常量。
         */
        val MDNS_SERVICES: List<String> = ALL_SERVICES.map { it.trimEnd('.').let { base -> "$base.local" } }

        /** 妙播在 TXT `apps` 数组里的应用 id。 */
        private const val APP_ID_MIPLAY = 5

    /**
     * 名字「像人话」到什么程度就不必再查米家真名。
     *
     * 见 [scoreName]：纯 IP 是 -50 上下，纯 idHash 是 -30 上下，
     * 正常名字（有字母/汉字）都在 20 以上。取 20 作为分界——
     * 低于它的都是「用户认不出来」的名字，值得多开一条 8899 连接去查。
     */
    private const val MI_NAME_THRESHOLD = 20

        private const val SCAN_CONCURRENCY = 64
        private const val CONNECT_TIMEOUT_MS = 400

        /**
         * 单条 mDNS 记录的解析超时。
         *
         * `NsdManager` 的 resolve 在设备不响应时**不会回调任何一个方法**
         * （既不 success 也不 failed），不设超时就是永久挂起。
         */
        private const val RESOLVE_TIMEOUT_MS = 700L

        /**
         * 串行解析阶段的总预算。
         *
         * 每条最多 700ms，但广播多的时候十几条就要七八秒——用户点开面板等十秒
         * 不可接受。真实场景里同一台设备的多条记录解析出同一个 host，
         * 前几条就够填满列表。
         */
        private const val RESOLVE_BUDGET_MS = 2_500L

        /**
         * 每个 mDNS 服务的最小发现窗口。
         *
         * 1 秒不够：`NsdManager` 要起查询、等响应，而很多固件的 `_mi-connect._udp`
         * 是「按查询才答」不是周期广播。窗口太短就一条都收不到。
         */
        private const val MIN_SERVICE_WINDOW_MS = 1_500L

        /**
         * 这个名字有多「像人话」。
         *
         * 对齐桌面端 `discovery.ts` 的 `scoreName`。
         *
         * 同一台设备可能同时广播友好名（`SoundFlow-Pad`）和纯 idHash
         * （`07396A95`、`EE207FBA`）。合并记录时要选前者。
         *
         * 判据（对照 miplay-cast `discovery.ts:159-167`，另加中文支持）：
         *   - 有连续 3 个以上拉丁字母 → 加分（`SoundFlow-Pad`、`Sakura.小文的电视`）
         *   - **含中日韩汉字 → 加分**（`客厅电视`、`我的平板`）
         *   - 含空格 → 加分
         *   - 纯十六进制 id → 大幅减分
         *   - 纯 IP → 大幅减分
         *
         * 中文那条是桌面端额外加的。miplay-cast 只有拉丁字母判据，
         * 对纯中文名只拿到长度分——`电视`（2 分）vs `AB12`（4 分，不匹配
         * `^[0-9A-F]{6,}$` 所以不扣分）会选错。加汉字分之后 `电视` 得 22 分，稳赢。
         */
        internal fun scoreName(name: String): Int {
            if (name.isEmpty()) return 0
            var score = name.length
            if (Regex("[a-zA-Z]{3,}").containsMatchIn(name)) score += 20
            // 中日韩汉字：中文设备名（`客厅电视`、`我的平板`）几乎必然是人起的
            if (Regex("[\\u3400-\\u4dbf\\u4e00-\\u9fff\\u3040-\\u30ff\\uac00-\\ud7af]").containsMatchIn(name)) {
                score += 20
            }
            if (name.any { it.isWhitespace() }) score += 10
            if (Regex("^[0-9A-Fa-f]{6,}$").matches(name)) score -= 40
            if (Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(name)) score -= 50
            return score
        }

        /**
         * 同一 IP 多条记录的优先级。
         *
         * 对齐桌面端 `discovery.ts` 的 `speakerRank`。
         *
         * `advertisesMiPlay` 最高（明确声明支持妙播）；
         * `mi-connect` 比 `lyra` 高——前者带完整 TXT（name/apps/version），
         * 后者常常只有 idHash。实测平板同时广播两个服务，`_mi-connect` 那条才有 `name`。
         */
        internal fun speakerRank(f: Found): Int {
            /*
             * `f.service` 由 `assemble` 填好（`mi-connect` / `lyra` / …）。
             *
             * 端口扫描那一路是空串——它本来就没有 mDNS 服务名，rank 只剩
             * `advertisesMiPlay` 的 8 分。这是对的：端口扫描拿到的信息最少。
             */
            val kind = f.service
            return (if (f.advertisesMiPlay) 8 else 0) +
                (if (kind == "mi-connect") 4 else 0) +
                (if (kind == "miplay-lan") 3 else 0) +
                (if (kind == "miplay-audio") 2 else 0) +
                (if (!f.txt["name"].isNullOrBlank()) 1 else 0)
        }

        /**
         * 同一 IP 两条记录合并。
         *
         * 对齐桌面端 `discovery.ts` 的 `mergeSpeaker`。
         *
         * **按字段合并，不是整条替换。**
         *
         * 同一台设备常同时广播 `_mi-connect` 和 `_lyra`：
         *   `_mi-connect` → name=`SoundFlow-Pad`、apps=`[5]`、dev、version
         *   `_lyra`       → 只有 AppData / MediumType，name 是 `07396A95` 这种 idHash
         *
         * 整条替换的话，谁 rank 高就全听谁的——rank 一旦因为
         * `advertisesMiPlay` 的实现细节翻转，名字就会从 `SoundFlow-Pad`
         * 退化成 `07396A95`。桌面端实测 rank 恰好是 mi-connect 高（13 vs 8），
         * 结果对，但那是巧合，不该依赖。
         *
         * 改成：rank 高的那条当基准，但**名字取更「像人话」的那个**，
         * TXT 两边合并（base 的键优先）。
         *
         * 对照 miplay-cast `discovery.ts:280-289`。
         */
        internal fun merge(a: Found, b: Found): Found {
            val aBetter = speakerRank(a) >= speakerRank(b)
            val primary = if (aBetter) a else b
            val secondary = if (aBetter) b else a
            return primary.copy(
                name = if (scoreName(secondary.name) > scoreName(primary.name)) {
                    secondary.name
                } else {
                    primary.name
                },
                model = primary.model.ifEmpty { secondary.model },
                srvPort = primary.srvPort.takeIf { it > 0 } ?: secondary.srvPort,
                advertisesMiPlay = primary.advertisesMiPlay || secondary.advertisesMiPlay,
                txt = secondary.txt + primary.txt,
            )
        }

    }

    /**
     * 一台妙播设备。
     *
     * @param id 稳定标识。mDNS 发现的用 `host`（设备可能换名字，IP 不会），
     *   端口扫描发现的也用 host——**不用 mDNS 实例名**，因为带 `(HEyl21v15g)`
     *   这种随机后缀，同一台设备换一次广播就变。
     */
    data class Found(
        val id: String,
        val name: String,
        val model: String,
        val host: String,
        val srvPort: Int,
        /** 是否来自 mDNS（true）还是端口扫描（false）。影响名字的可信度。 */
        val fromMdns: Boolean,
        /** 是否声明了 MiPlay 应用 `apps=[5]`。 */
        val advertisesMiPlay: Boolean,
        /** 原始 TXT 字段，排查兼容性用。 */
        val txt: Map<String, String> = emptyMap(),
        /**
         * 来自哪个 mDNS 服务（`mi-connect` / `lyra` / `miplay-lan` / `miplay-audio`）。
         *
         * 对齐桌面端 `MiPlaySpeaker.serviceType`。合并同一 IP 的多条记录时要用它
         * 算优先级（见 [speakerRank]）——`_mi-connect` 那条通常带完整 TXT，
         * `_lyra` 常常只有 idHash，不区分的话会把名字选错。
         *
         * 端口扫描那一路是空串。
         */
        val service: String = "",
    )

    /**
     * 一轮发现的结果。
     *
     * @param devices 找到的设备。
     * @param note 一句话说明「为什么一台都没有」。空串表示正常。
     *   没有它的话，用户只能看到「没有找到可投放的设备」，而这句话同时
     *   覆盖了「网里确实没有」和「权限/配额问题导致扫不动」两种情况，
     *   排查时完全无从下手。
     */
    data class Result(
        val devices: List<Found> = emptyList(),
        val note: String = "",
    )

    /**
     * 扫一轮。
     *
     * 三路并发：
     * 1. `NsdManager`（系统 mDNS）；
     * 2. **自建 mDNS**（[MiPlayMdns]）——模拟器和部分精简 ROM 上 `mdnsd` 缺失，
     *    系统那一路会静默返回空，必须自带一份；
     * 3. 8899 端口扫描。
     *
     * 前两路的结果按 IP 合并，端口扫描只用来**补充**没被 mDNS 覆盖的地址
     * （它只能给出 IP，名字要靠 `GET_DEVICE_INFO` 补）。
     *
     * @param excludeHosts 这些地址**不做 8899 探测**。正在投放的设备必须传进来：
     *   妙播控制通道同一时间只接受一个连接，探测会踢掉正在播放的会话。
     * @param onFound 每发现一台就回调一次（**不等整轮结束**）。用于界面渐进显示：
     *   妙播一轮要 1.2~2.5 秒，全部扫完才出结果的话用户会盯着空列表等。
     */
    suspend fun discover(
        timeoutMs: Long = 2_500,
        excludeHosts: Set<String> = emptySet(),
        onFound: ((Found) -> Unit)? = null,
    ): Result = coroutineScope {
        val nsd = async { discoverMdns(timeoutMs) }
        val raw = async { discoverRawMdns(timeoutMs) }
        val scanned = async { scanPorts() }

        val byHost = LinkedHashMap<String, Found>()

        /*
         * **自建 mDNS 先返回就先用，不等 `NsdManager`。**
         *
         * `NsdManager` 那条路要串行扫四个服务、每个至少 1.5 秒，合计 6 秒起步。
         * 而自建查询是一轮 UDP 出去、四条服务一起问，1.2 秒就能收齐。
         *
         * 原来的写法是 `nsd.await()` 再 `raw.await()`——**两个都等**，于是
         * 面板永远要等满那 6 秒，用户感受就是「搜索好慢」。
         *
         * 现在的策略：
         * - 自建先拿到设备 → 直接用，`NsdManager` 的结果**不再等**（它只是
         *   补充元数据，而自建那一路的 TXT 已经带了 name/apps/dev）；
         * - 自建一台都没有（模拟器、或 mDNS 全被挡） → 才去等 `NsdManager`，
         *   此时多等是值得的，因为没有别的来源了。
         */
        val rawDevices = raw.await()
        for (item in rawDevices) {
            val existing = byHost[item.host]
            byHost[item.host] = if (existing == null) item else merge(existing, item)
        }
        /*
         * 自建 mDNS 的结果先发布出去——这是最快的一路（1.2 秒左右），
         * 而端口扫描那一路还要再等 `fetchDeviceInfo` 的挑战往返。
         * 不等后面的，先把这几台显示出来。
         */
        rawDevices.forEach { onFound?.invoke(it) }

        val nsdResult = if (rawDevices.isEmpty()) {
            // 自建没结果，等系统那一路（它慢，但此刻是唯一来源）
            nsd.await().also { result ->
                for (item in result.devices) {
                    val existing = byHost[item.host]
                    byHost[item.host] = if (existing == null) item else merge(existing, item)
                }
                result.devices.forEach { onFound?.invoke(it) }
            }
        } else {
            /*
             * 自建已经拿到设备了。系统那一路不等，但**也不取消**：
             * 它跑完会把结果留在 Deferred 里，这一轮用不上，下一轮
             * `scan()` 时设备已经在表里，用户不会再看到「正在扫描」。
             *
             * 用 `Result()` 占位，只为让下面的 `nsdResult.note` 逻辑不变。
             */
            Result()
        }

        /*
         * 端口扫描只能给出 IP，界面上显示「192.168.50.35」用户根本认不出是哪台
         * 电视。8899 的 legacy 只读查询能报出米家里的设备名，拿不到才退回 IP。
         *
         * **并发查，不要串行。** `fetchDeviceInfo` 每次要等 `0x0028` 挑战、
         * 再等 `0x001f` 应答，最坏 3 秒。一台设备超时没关系，但局域网里
         * 扫到五六台（含误报）时串行就是十几秒——用户看到的是「一直在扫描」。
         *
         * ## 正在投放的设备**绝对不能碰**
         *
         * 8899 控制通道**同一时间只接受一个连接**，第二个连上去会把第一个踢掉。
         * `fetchDeviceInfo` 正是去连 8899 的，所以对正在投放的那台调用它，等于
         * 亲手掐掉自己的会话。
         *
         * 实测现象：投放正常出声 20 秒后，面板的后台刷新（`ensureScanned()` 会
         * 在已有结果时再扫一次）跑到端口扫描，`fetchDeviceInfo` 连上 8899，
         * 接收端报 `SafetyAuth is missing authMsg` 并 `media_channel_closed
         * {"reason":"peer_eof"}`——音频断掉，用户看到的是「放着放着又不行了」。
         *
         * 所以 `excludeHosts` 里那几台直接跳过：它们的名字早就有了（正在投放
         * 说明上一轮扫描已经拿到过），不需要再查。
         */
        val scannedHosts = scanned.await()
            .filterNot { byHost.containsKey(it) }
            .filterNot { it in excludeHosts }
        coroutineScope {
            scannedHosts.map { host ->
                async {
                    val info = MiPlayControl.fetchDeviceInfo(host)
                    host to Found(
                        id = host,
                        name = info?.displayName ?: host,
                        // 型号拿不到就留空，不要填协议名（见 `assemble` 的说明）
                        model = info?.model.orEmpty(),
                        host = host,
                        srvPort = CONTROL_PORT,
                        fromMdns = false,
                        advertisesMiPlay = true,
                        txt = info?.raw.orEmpty(),
                    )
                }
            }.awaitAll().forEach { (host, found) ->
                byHost[host] = found
                /*
                 * 端口扫描的结果也要立刻发布。
                 *
                 * 这一路最慢（每台都要走 0x0028 挑战 → 0x001f 应答，最坏 3 秒），
                 * 但它往往是**唯一**能找到「不广播 mDNS 的电视」的途径。
                 * 等全部查完再显示的话，用户要盯着空列表好几秒。
                 */
                onFound?.invoke(found)
            }
        }

        /*
         * mDNS 那几台也补查米家真名。
         *
         * 对齐桌面端 `MiPlayManager.discover` 结尾那段。mDNS 的 TXT `name` 是
         * **协议层**的名字（`SoundFlow-Pad`、`Sakura.小文的Redmi 智能电视`），
         * 而 `GET_DEVICE_INFO(0x001e)` 的 `miName` 才是用户在米家里起的名字
         * （「客厅电视」），更贴近用户认知。
         *
         * 三条约束和桌面端一致：
         *   1. **跳过正在投送的设备**——设备同一时间只接受一个控制连接，
         *      另开一条会把投送会话踢掉（这是实测踩过的坑，见上面 `excludeHosts`）；
         *   2. **并发查**，限制在设备数量级（局域网里通常个位数）；
         *   3. **超时短**（1200ms），查不到就用 mDNS 名字兜底，不能拖慢扫描。
         *
         * 只在「这个名字还不像人话」时查：TXT 里已经有中文名或正常名字就不必
         * 多开一条 8899 连接——每开一次都有踢掉投送的风险。
         */
        val needMiName = byHost.values.filter { found ->
            found.host !in excludeHosts &&
                found.txt["miName"].isNullOrBlank() &&
                scoreName(found.name) < MI_NAME_THRESHOLD
        }
        if (needMiName.isNotEmpty()) {
            coroutineScope {
                needMiName.map { found ->
                    async {
                        val info = MiPlayControl.fetchDeviceInfo(found.host, timeoutMs = 1_200)
                            ?: return@async null
                        val miName = info.miName?.trim().orEmpty()
                        if (miName.isEmpty()) return@async null
                        found.host to found.copy(
                            name = miName,
                            model = found.model.ifEmpty { info.model.orEmpty() },
                            txt = found.txt + mapOf(
                                "miName" to miName,
                                "roomName" to info.roomName.orEmpty(),
                            ),
                        )
                    }
                }.awaitAll().filterNotNull().forEach { (host, updated) ->
                    byHost[host] = updated
                    // 真名拿到了也要立刻发布：卡片标题会从 IP 变成「客厅电视」。
                    onFound?.invoke(updated)
                }
            }
        }

        /*
         * 一台都没找到时，给出可操作的原因。
         *
         * 「没有找到设备」这句话本身没有诊断价值——它同时覆盖了
         * 「网里真的没有」「mdnsd 缺失」「不在同一网段」三种情况，
         * 而用户的下一步动作完全不同。
         */
        /*
         * 顺序很重要：**先判断本机网络**，再看 mDNS 的失败原因。
         *
         * 模拟器上这两条会同时成立——`mdnsd` 缺失（`nsdResult.note` 有话说）
         * 而且组播出不了 NAT（自建那一路 0 响应）。但「mDNS 服务都没收到广播」
         * 会让用户去查路由器，而真正该做的是手填 IP。所以 NAT 的判断要压在上面。
         */
        val devices = byHost.values.toList()
        val note = when {
            devices.isNotEmpty() -> ""
            isBehindVirtualNat() -> virtualNatHint()
            nsdResult.note.isNotEmpty() -> nsdResult.note
            else -> offlineHint()
        }
        Result(devices = devices, note = note)
    }

    /**
     * 本机是不是在模拟器的 NAT 网段里。
     *
     * QEMU 的 user-mode 网络固定给 `10.0.2.0/24`（宿主 `10.0.2.2`、DNS `10.0.2.3`），
     * MuMu / 雷电等国产模拟器也用同一套。这个网段里的组播出不了 NAT，
     * 所以自动发现**必然**失败——不是代码问题，也不是路由器问题。
     */
    private fun isBehindVirtualNat(): Boolean =
        LanNet.localIPv4Addresses().any { it.address.startsWith("10.0.2.") }

    private fun virtualNatHint(): String {
        val shown = LanNet.localIPv4Addresses().joinToString("/") { it.address }
        return "当前是模拟器 NAT 网段（$shown），组播到不了你的局域网，" +
            "妙播/DLNA 的自动发现在这里不可能生效。请用手填地址 miplay://<设备IP> 直接投放。"
    }

    /**
     * 一台都没扫到时，拼一句能直接指导下一步的话。
     *
     * 要能区分开三种情况，因为用户该做的事完全不同：
     *
     * 1. **本机不在局域网上**（模拟器最典型：QEMU NAT 给的是 `10.0.2.15/24`，
     *    而设备在 `192.168.x.x`，组播出不了 NAT）。见 [virtualNatHint]。
     * 2. 本机在局域网上，但 `mdnsd` 缺失（自建那一路也没收到包）。
     * 3. 一切正常，网里就是没有妙播设备。
     */
    private fun offlineHint(): String {
        val shown = LanNet.localIPv4Addresses().joinToString("/") { it.address }
            .ifEmpty { "无 IPv4" }
        return "mDNS（系统 + 自建）和 8899 端口扫描都没有结果（本机网段：$shown）。" +
            "确认电视/音箱和手机在同一个 Wi-Fi，且设备上的「妙播」功能已打开；" +
            "也可以用 miplay://<设备IP> 手填。"
    }

    /**
     * 自建 mDNS 查询。
     *
     * 存在的理由是 `NsdManager` 依赖系统的 `mdnsd`，而这个守护进程**并非每台设备都有**：
     * Android 模拟器（AVD / MuMu 等）根本没有 `/system/bin/mdnsd`，
     * `dumpsys servicediscovery` 里每次 `DISCOVER_SERVICES` 后面紧跟
     * `DAEMON_CLEANUP`，`onServiceFound` 一次都不调用——静默失败。
     *
     * 这正好解释了「DLNA 能扫到、妙播扫不到」：DLNA 走自建 UDP socket 发 SSDP，
     * 完全不碰 `mdnsd`。
     */
    private suspend fun discoverRawMdns(timeoutMs: Long): List<Found> {
        /*
         * `ALL_SERVICES` 是给 `NsdManager` 用的格式：**不带** `.local`、**带**尾点
         * （`_mi-connect._udp.`）。自建查询要的是完整域名（`_mi-connect._udp.local`）。
         *
         * 直接传过去的话，`buildQuery` 按 `.` 切分、跳过空 label，生成的是
         * `_mi-connect._udp`——缺了 `.local` 后缀，应答方不会认，
         * 表现就是「发出去了但一条回应都没有」。这个后缀必须补。
         */
        val fullNames = ALL_SERVICES.map { it.trimEnd('.').let { base -> "$base.local" } }
        val records = MiPlayMdns(context).query(fullNames, timeoutMs)
        if (records.isEmpty()) return emptyList()

        return records.mapNotNull { record ->
            /*
             * 复用 [assemble]，不要在这里再拼一遍。
             *
             * 这里原来有一份独立的「拼设备」逻辑，和 [assemble] 逐渐分叉：
             * model 的兜底值不一样（这里是「小米妙播 (mi-connect)」，那边是
             * 「小米妙播」）、`service` 字段干脆没填。同一台设备从两条路径
             * 出来长得不一样，合并时就会选错名字。
             */
            toFound(record)
        }
    }

    /* ---------------- mDNS ---------------- */

    /**
     * 用系统的 `NsdManager` 做 mDNS。
     *
     * 不自己发 5353 的 UDP：Android 上自建 socket 要额外处理组播锁、网卡绑定、
     * 以及各 ROM 对 `224.0.0.251` 的不同态度，而 `NsdManager` 这些都已经处理好了。
     *
     * **四个服务不能同时 discover**：`NsdManager` 对并发 discovery 有数量限制
     * （不同 ROM 是 4~8 个，但和 Cast/其他应用共享），超了会
     * `onStartDiscoveryFailed(FAILURE_ALREADY_ACTIVE)` 静默失败。
     * 所以这里**串行**扫，每个服务分到的时间是总超时的四分之一。
     */
    private suspend fun discoverMdns(timeoutMs: Long): Result = withContext(Dispatchers.IO) {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
            ?: return@withContext Result(note = "系统没有提供 mDNS 服务（NsdManager 不可用）")
        val found = LinkedHashMap<String, Found>()
        val lock = Any()

        /** 发现阶段只收集，解析留到全部服务扫完之后串行做（见 `onServiceFound`）。 */
        val pending = LinkedHashSet<NsdServiceInfo>()

        /** discovery 启动失败的记录。上层用它解释「为什么一台都扫不到」。 */
        val failures = mutableListOf<String>()

        /*
         * 每个服务的发现窗口。
         *
         * 原来按「总超时 / 4」均分，而 `scan()` 传进来的是 4000ms，
         * 于是每个服务只有 1 秒。**1 秒对 mDNS 是不够的**：
         * `NsdManager` 自己要先起查询、等第一轮响应，设备在休眠边缘时
         * 应答要几百毫秒，再加上 `_mi-connect._udp` 这类服务很多固件是
         * 「按查询才答」而非周期广播——窗口太短就一条都收不到。
         *
         * 改成下限 1500ms：四个服务共 6 秒，比原来多 2 秒，换来的是
         * 真能扫到。用户点「重新扫描」时多等两秒，远好过扫不到。
         */
        val perService = (timeoutMs / ALL_SERVICES.size).coerceAtLeast(MIN_SERVICE_WINDOW_MS)

        LanNet.acquireMulticastLock(context, "sakura-miplay-mdns").use {
            for (serviceType in ALL_SERVICES) {
                val listener = object : NsdManager.DiscoveryListener {
                    override fun onStartDiscoveryFailed(type: String?, errorCode: Int) {
                        /*
                         * **这个失败必须留下痕迹。**
                         *
                         * `FAILURE_ALREADY_ACTIVE` 是最常见的一种：`NsdManager`
                         * 的 discovery 配额是全系统共享的，Cast 那边或别的应用
                         * 占着时这里就启动不了。原来只打一行 Log.d，
                         * 而用户侧看到的是「妙播扫描不到」——完全无法归因。
                         *
                         * 记进 `failures` 让上层能把原因显示出来。
                         */
                        Log.w(TAG, "$type 启动失败 code=$errorCode")
                        synchronized(lock) { failures.add("$type:$errorCode") }
                    }

                    override fun onStopDiscoveryFailed(type: String?, errorCode: Int) = Unit
                    override fun onDiscoveryStarted(type: String?) = Unit
                    override fun onDiscoveryStopped(type: String?) = Unit
                    override fun onServiceLost(serviceInfo: NsdServiceInfo?) = Unit

                    /*
                     * **只收集，不在这里 resolve。**
                     *
                     * 原来在 `onServiceFound` 里直接调 `nsd.resolveService()`。
                     * 这是 Android 上一个经典坑：`NsdManager` **每个进程同时只允许
                     * 一个 resolve 在飞**，第二个立刻 `onResolveFailed(
                     * FAILURE_ALREADY_ACTIVE)`，而且这个失败被吞掉什么也看不见。
                     *
                     * 一台小米电视会同时广播好几条服务，局域网里也常有两三台设备，
                     * 于是 `onServiceFound` 短时间被调十几次——只有第一个能解析成功，
                     * 其余全部静默丢弃。表现就是**「妙播扫描不到」**：明明广播了，
                     * 列表里一台都没有。
                     *
                     * 改成先全部收下来，等 discovery 全部结束之后再**串行**解析。
                     */
                    override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                        val info = serviceInfo ?: return
                        synchronized(lock) { pending.add(info) }
                    }
                }

                /*
                 * **必须 `try/finally` 收 discovery。**
                 *
                 * `NsdManager` 的并发 discovery 配额是全系统共享的（4~8 个，
                 * 还要和 Cast、其他应用抢）。扫描被取消（用户退出局域网面板、
                 * 切协议）时如果不收，这个 listener 会一直占着一个名额——
                 * 试几次之后整个应用的 mDNS 发现全部失效，而日志里只有
                 * `FAILURE_ALREADY_ACTIVE`，看不出是泄漏。
                 *
                 * 用 `NonCancellable` 是因为收尾本身不能被取消——否则在
                 * 「取消」这个时刻正好又被取消一次，就还是没收。
                 */
                runCatching { nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener) }
                try {
                    delay(perService)
                } finally {
                    withContext(NonCancellable) {
                        runCatching { nsd.stopServiceDiscovery(listener) }
                    }
                }
            }
        }

        /*
         * 四个服务都扫完了，现在**串行**解析收到的全部服务。
         *
         * 串行不是保守，是 `NsdManager` 的硬限制：同一进程同时只能有一个
         * resolve 在飞，并发调用第二个直接 `FAILURE_ALREADY_ACTIVE` 且不报错。
         *
         * 每个 resolve 给 700ms。设太小会把响应慢的设备（休眠唤醒中的电视）
         * 全部漏掉；而这是扫描的收尾阶段，用户已经等了四秒，多等一两秒
         * 换「能扫到」是划算的。
         */
        val snapshot = synchronized(lock) { pending.toList() }
        val startFailures = synchronized(lock) { failures.toList() }
        Log.d(
            TAG,
            "mDNS 收到 ${snapshot.size} 条服务，开始串行解析" +
                if (startFailures.isEmpty()) "" else "（启动失败：$startFailures）",
        )
        /*
         * 解析阶段的总时限。
         *
         * 串行解析是 `NsdManager` 的硬要求（同时只能有一个 resolve 在飞），
         * 但每条最多 700ms，局域网里广播多的时候（每台设备 2~3 条、好几台设备）
         * 十几条就要七八秒。用户点开面板等十秒是不可接受的。
         *
         * 给整个阶段 2.5 秒的预算：够解析 3~4 条，而真实场景里同一台设备的
         * 多条记录会解析出同一个 host，前几条就够填满列表了。
         */
        val resolveDeadline = System.currentTimeMillis() + RESOLVE_BUDGET_MS
        for (info in snapshot) {
            if (System.currentTimeMillis() >= resolveDeadline) {
                Log.d(TAG, "解析预算用尽，剩余 ${snapshot.size} 条未解析")
                break
            }
            resolveOne(nsd, info)?.let { item ->
                synchronized(lock) {
                    val existing = found[item.host]
                    found[item.host] = if (existing == null) item else merge(existing, item)
                }
            }
        }
        synchronized(lock) {
            val devices = found.values.toList()
            val note = when {
                devices.isNotEmpty() -> ""
                startFailures.isNotEmpty() ->
                    "mDNS 发现被系统拒绝（$startFailures）。可能有其它应用正在使用 mDNS，" +
                        "关掉投屏类应用后重试。"
                snapshot.isEmpty() -> "四个妙播 mDNS 服务都没有收到任何广播。"
                else -> "收到了 ${snapshot.size} 条广播但都没解析成功（设备可能已休眠）。"
            }
            Result(devices = devices, note = note)
        }
    }

    /**
     * 解析一条服务记录。失败返回 null。
     *
     * 用 `suspendCancellableCoroutine` 把回调式 API 包成挂起函数，这样才能
     * 保证「上一个 resolve 结束之后才发下一个」——这正是 `NsdManager` 要求的。
     */
    private suspend fun resolveOne(nsd: NsdManager, info: NsdServiceInfo): Found? =
        withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val resumed = java.util.concurrent.atomic.AtomicBoolean(false)
                /*
                 * 两个回调都可能**在超时之后**才到（`NsdManager` 不保证
                 * 在合理时间内回调，设备休眠时可能几秒后才失败）。
                 * 此时 continuation 已经取消，再 `resume` 会抛
                 * `IllegalStateException`，把整轮扫描炸掉。
                 *
                 * `AtomicBoolean` 挡重复回调，`isActive` 挡「已取消」。
                 */
                fun finish(value: Found?) {
                    if (resumed.compareAndSet(false, true) && cont.isActive) {
                        cont.resume(value)
                    }
                }
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(si: NsdServiceInfo?, errorCode: Int) {
                        Log.d(TAG, "解析失败 ${si?.serviceName} code=$errorCode")
                        finish(null)
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo?) {
                        finish(toFound(resolved))
                    }
                })
            }
        }

    /** `NsdServiceInfo` → [Found]。信息不全（无 IPv4 地址）时返回 null。 */
    private fun toFound(target: NsdServiceInfo?): Found? {
        if (target == null) return null
        val host = target.host?.hostAddress ?: return null
        // 解析回来的地址可能是 IPv6，8899 只在 IPv4 上有意义
        if (host.contains(':')) return null

        val txt = runCatching { target.attributes }
            .getOrNull()
            .orEmpty()
            .mapValues { (_, v) -> String(v, Charsets.UTF_8) }

        return assemble(
            host = host,
            txt = txt,
            instance = target.serviceName.orEmpty(),
            serviceType = target.serviceType.orEmpty(),
            srvPort = target.port.takeIf { it > 0 } ?: CONTROL_PORT,
        )
    }

    /** [MdnsPacket.Record] → [Found]。给常驻监听用（见 `MiPlayMdns.watch`）。 */
    private fun toFound(record: MdnsPacket.Record): Found? {
        if (record.host.isBlank()) return null
        // A 记录可能给回 IPv6，8899 只在 IPv4 上有意义
        if (record.host.contains(':')) return null

        return assemble(
            host = record.host,
            txt = record.txt,
            instance = record.instance,
            serviceType = record.service,
            srvPort = record.port.takeIf { it > 0 } ?: CONTROL_PORT,
        )
    }

    /**
     * [MdnsPacket.Record] → [Found]，供外部（`LanCasting` 的常驻监听）调用。
     *
     * 内部转调私有重载：两条发现路径共用 [assemble]，保证产出的 [Found]
     * 在名字、端口、TXT 上完全一致，否则同一台设备会被报成两行。
     */
    fun fromRecord(record: MdnsPacket.Record): Found? = toFound(record)

    /**
     * 两条发现路径（`NsdManager` 与自建 mDNS）共用的「拼一台设备」逻辑。
     *
     * 抽出来是为了保证两条路径产出的 [Found] **完全一致**——否则同一台设备
     * 会被两条路径报成两个不同的名字，列表里出现重复行。
     */
    private fun assemble(
        host: String,
        txt: Map<String, String>,
        instance: String,
        serviceType: String,
        srvPort: Int,
    ): Found {
        val advertises = advertisesMiPlay(txt["apps"].orEmpty())
        /*
         * 不支持妙播的记录也要留着。
         *
         * 看起来应该过滤掉（「反正投不了」），但 `apps` 字段在很多固件上
         * 根本不发——过滤等于把这些设备全丢掉。真正判断「能不能投」留到
         * 会话建立时：那时连不上会给出准确错误，比扫描阶段静默隐藏好得多。
         */
        val name = txt["name"]?.trim()?.takeIf(String::isNotEmpty)
            ?: cleanInstanceName(instance, serviceType)
            ?: host
        /*
         * 型号：优先 TXT `model`，否则留空串交给显示层兜底。
         *
         * 对齐桌面端 `toSpeaker`。两个坑：
         *
         * 1. TXT 里的 `model` 有时是**数字**（电视回 `"2"`、平板回 `"4"`），
         *    那是内部机型编号，不是人话。纯数字要当成「不知道型号」。
         * 2. 兜底值不能填协议名。桌面端注释写得很清楚：'MiPlay' 是**协议名**，
         *    不是硬件型号，填在副标题里用户看不出是什么设备。
         */
        val rawModel = txt["model"]?.trim().orEmpty()
        val model = if (Regex("^[0-9]+$").matches(rawModel)) "" else rawModel

        return Found(
            id = host,
            name = name,
            model = model,
            host = host,
            srvPort = srvPort,
            fromMdns = true,
            advertisesMiPlay = advertises,
            txt = txt,
            service = kindOf(serviceType),
        )
    }

    /**
     * `apps` TXT 字段里是否含妙播。
     *
     * 字段格式是 `[2, 5, 7]`（也可能没空格）。**必须解析成数字再比**，
     * 不能用 `apps.contains("5")`——那是子串匹配，会把这些误判成支持妙播：
     *
     * ```
     * [15]        ← 含字符 '5'
     * [51]        ← 含字符 '5'
     * [2, 50, 7]  ← 含字符 '5'
     * ```
     *
     * 误判的后果不是「多显示一台」这么轻：`advertisesMiPlay` 参与
     * [merge] 的优先级，一条误判记录会盖掉同一 IP 上真实记录的名字。
     */
    private fun advertisesMiPlay(apps: String): Boolean {
        if (apps.isEmpty()) return false
        return apps.replace("[", "").replace("]", "")
            .split(',')
            .mapNotNull { it.trim().toIntOrNull() }
            .contains(APP_ID_MIPLAY)
    }

    /**
     * 实例名里去掉服务后缀，并剥掉 mDNS 的唯一性后缀 `(HEyl21v15g)`。
     *
     * mDNS 会为了「同名冲突」在实例名后加随机串：
     * `SoundFlow-Pad(HEyl21v15g)` → `SoundFlow-Pad`。
     * 实测平板和电视都带这个后缀，不剥掉的话卡片标题会显示成
     * 「SoundFlow-Pad(HEyl21v15g)」，比 IP 好但依然难看。
     */
    private fun cleanInstanceName(instance: String, serviceType: String): String? {
        if (instance.isEmpty()) return null
        var name = instance
        val suffix = "." + serviceType.trimEnd('.')
        if (name.lowercase(Locale.US).endsWith(suffix.lowercase(Locale.US))) {
            name = name.dropLast(suffix.length)
        }
        name = Regex("\\s*\\([A-Za-z0-9_-]{6,}\\)\\s*$").replace(name, "")
        return name.trim().ifEmpty { null }
    }

    /** 服务名 → 内部标识。 */
    private fun kindOf(service: String): String = when {
        service.contains("lyra") -> "lyra"
        service.contains("miplay_lan") -> "miplay-lan"
        service.contains("miplay_audio") -> "miplay-audio"
        else -> "mi-connect"
    }


    /* ---------------- 端口扫描 ---------------- */

    /**
     * 扫一遍本网段的 8899。
     *
     * 只做「端口是否可连」，不做认证：真正的验证交给用户点击投放时的会话建立——
     * 那里失败会给出准确错误，而扫描阶段跑一遍 Legacy 认证会让一轮扫描慢上好几秒。
     */
    private suspend fun scanPorts(): List<String> = withContext(Dispatchers.IO) {
        val targets = LanNet.addressesInLocalSubnets()
        if (targets.isEmpty()) return@withContext emptyList()

        // TCP 探测本身不需要组播锁，但拿一下能让 Wi-Fi 保持活跃、扫描更快。
        LanNet.acquireMulticastLock(context, "sakura-miplay-scan").use {
            val found = mutableListOf<String>()
            coroutineScope {
                targets.chunked(SCAN_CONCURRENCY).map { chunk ->
                    async { chunk.filter { probe(it) } }
                }.awaitAll().forEach { found.addAll(it) }
            }
            found
        }
    }

    private fun probe(host: String): Boolean {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(host, CONTROL_PORT), CONNECT_TIMEOUT_MS)
            true
        } catch (_: Exception) {
            false
        } finally {
            runCatching { socket.close() }
        }
    }
}
