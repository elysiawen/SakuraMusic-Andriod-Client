package com.sakura.music.core.lan.miplay

/**
 * mDNS 报文解析（纯逻辑，无 Android 依赖）。
 *
 * 抽出来的唯一目的是**可测**：这段代码要处理名字压缩指针、分片响应、
 * 畸形长度，全都是靠真实报文才验证得了的东西。绑在 `Context` 上的话
 * 只能在设备上跑，而设备恰恰是最难反复试的环境。
 *
 * ## 为什么要支持名字压缩
 *
 * 应答方几乎总是把 `_mi-connect._udp.local` 压缩成两字节指针指回报文前面的
 * Question 段（省带宽）。不处理压缩指针的话，解出来的名字是空串或乱码，
 * 「一条设备都认不出来」。
 *
 * ## 为什么要跨包累积
 *
 * mDNS 的响应是**分片**的：PTR 一条包、SRV 一条包、TXT 又一条包、A 记录
 * 可能单独一条。必须收齐同一轮里的所有包才能把「实例名 → 地址」拼起来。
 */
object MdnsPacket {

    /**
     * 一条解析完成的 mDNS 服务记录。
     *
     * 刻意定义在这里而不是 `MiPlayMdns` 里：本文件必须能脱离 Android 编译，
     * 才能用真实报文跑单元测试（见 `test/.../MdnsPacketTest.kt`）。
     */
    data class Record(
        /** 完整实例名，如 `Sakura.小文的Redmi 智能电视._mi-connect._udp.local`。 */
        val instance: String,
        /** 来自哪个服务类型。 */
        val service: String,
        /** IPv4 地址。 */
        val host: String,
        /** SRV 宣告的端口（**不是**控制端口 8899）。 */
        val port: Int,
        /** TXT 键值对。 */
        val txt: Map<String, String>,
    )

    private const val TYPE_A = 1
    private const val TYPE_PTR = 12
    private const val TYPE_TXT = 16
    private const val TYPE_SRV = 33

    /** 单个响应包里最多解这么多记录，防止畸形报文把 CPU 占满。 */
    private const val MAX_RECORDS = 512

    /**
     * 把一轮里收到的多个响应包累积起来，最后 join 成完整记录。
     *
     * 线程不安全：调用方保证串行 `feed`（读 socket 的循环本来就是串行的）。
     */
    class Accumulator {
        private val ptrs = LinkedHashSet<String>()
        private val srv = HashMap<String, Pair<String, Int>>()
        private val txts = HashMap<String, Map<String, String>>()
        private val addrs = HashMap<String, String>()
        private val services = HashMap<String, String>()

        /** 收到过多少个有效响应包。用来区分「没收到包」和「收到但解不出」。 */
        var packets = 0
            private set

        fun feed(data: ByteArray, offset: Int = 0, length: Int = data.size) {
            val end = offset + length
            if (length < 12) return
            val reader = Reader(data, offset, end)

            reader.u16()                        // ID
            val flags = reader.u16()
            // 只看响应（QR=1）；查询包（我们自己的回声）跳过
            if (flags and 0x8000 == 0) return
            packets++

            val qdCount = reader.u16()
            val anCount = reader.u16()
            val nsCount = reader.u16()
            val arCount = reader.u16()

            // 跳过 Question 段
            repeat(qdCount) {
                reader.name()
                reader.u16()
                reader.u16()
            }

            val total = anCount + nsCount + arCount
            var index = 0
            while (index < total && index < MAX_RECORDS) {
                index++
                val owner = reader.name()
                val type = reader.u16()
                reader.u16()                    // CLASS
                reader.u32()                    // TTL
                val rdLength = reader.u16()
                val rdStart = reader.p
                if (rdStart + rdLength > end) return

                when (type) {
                    TYPE_PTR -> {
                        // owner 是服务类型，rdata 是实例名
                        val instance = reader.name()
                        if (instance.isNotEmpty()) {
                            ptrs.add(instance)
                            services[instance] = owner
                        }
                    }

                    TYPE_SRV -> {
                        reader.u16()            // priority
                        reader.u16()            // weight
                        val port = reader.u16()
                        val target = reader.name()
                        if (owner.isNotEmpty() && target.isNotEmpty()) {
                            srv[owner] = target to port
                        }
                    }

                    TYPE_TXT -> {
                        val map = LinkedHashMap<String, String>()
                        while (reader.p < rdStart + rdLength) {
                            val len = reader.u8()
                            if (len == 0) continue
                            if (reader.p + len > rdStart + rdLength) break
                            val entry = String(data, reader.p, len, Charsets.UTF_8)
                            reader.p += len
                            val eq = entry.indexOf('=')
                            if (eq > 0) {
                                map[entry.substring(0, eq)] = entry.substring(eq + 1)
                            } else if (entry.isNotEmpty()) {
                                map[entry] = ""
                            }
                        }
                        if (owner.isNotEmpty()) txts[owner] = map
                    }

                    TYPE_A -> {
                        if (rdLength == 4) {
                            val ip = "${data[reader.p].toInt() and 0xFF}." +
                                "${data[reader.p + 1].toInt() and 0xFF}." +
                                "${data[reader.p + 2].toInt() and 0xFF}." +
                                "${data[reader.p + 3].toInt() and 0xFF}"
                            addrs[owner] = ip
                        }
                    }
                }
                // 无论上面怎么读，都跳到 rdata 末尾——畸形记录不会让指针跑飞
                reader.p = rdStart + rdLength
            }
        }

        fun finish(): List<Record> {
            val all = LinkedHashSet<String>()
            all.addAll(ptrs)
            all.addAll(srv.keys)

            val out = ArrayList<Record>(all.size)
            for (instance in all) {
                val (target, port) = srv[instance] ?: continue
                /*
                 * 地址来源有两种：A 记录（正常情况），或 SRV target 本身
                 * 就是 IP 字面量（少数设备这么发）。都没有就跳过——
                 * 没有 IP 的记录投送不了。
                 */
                val host = addrs[target]
                    ?: target.takeIf { Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(it) }
                    ?: continue
                out.add(
                    Record(
                        instance = instance,
                        service = services[instance].orEmpty(),
                        host = host,
                        port = port,
                        txt = txts[instance].orEmpty(),
                    )
                )
            }
            return out
        }
    }

    /**
     * 极简 DNS 报文读取器。
     *
     * 只实现 mDNS 用得到的那部分：大端整数、以及**名字压缩指针**。
     */
    private class Reader(private val data: ByteArray, var p: Int, private val end: Int) {

        fun u8(): Int = if (p < end) data[p++].toInt() and 0xFF else 0

        fun u16(): Int = (u8() shl 8) or u8()

        fun u32(): Long = (u16().toLong() shl 16) or u16().toLong()

        /**
         * 读一个域名。
         *
         * 压缩指针（高两位置 1）会把读取位置跳到报文前面的某处，所以要记住
         * 「跳完之后该回到哪里」，否则读下一个记录时指针就错了。
         * `guard` 防环：畸形报文里指针可以指回自己。
         */
        fun name(): String {
            val sb = StringBuilder()
            var guard = 0
            var resumeAt = -1
            while (guard++ < 128) {
                if (p >= end) break
                val len = data[p].toInt() and 0xFF
                if (len == 0) {
                    p++
                    break
                }
                if (len and 0xC0 == 0xC0) {
                    if (p + 1 >= end) break
                    val pointer = ((len and 0x3F) shl 8) or (data[p + 1].toInt() and 0xFF)
                    if (resumeAt < 0) resumeAt = p + 2
                    if (pointer >= end) break
                    p = pointer
                    continue
                }
                p++
                if (p + len > end) break
                if (sb.isNotEmpty()) sb.append('.')
                sb.append(String(data, p, len, Charsets.UTF_8))
                p += len
            }
            if (resumeAt >= 0) p = resumeAt
            return sb.toString()
        }
    }
}
