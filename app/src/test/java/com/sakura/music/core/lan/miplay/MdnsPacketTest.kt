package com.sakura.music.core.lan.miplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用**真实抓到的 mDNS 报文**验证 [MdnsPacket] 的解析。
 *
 * 这些 hex 是从局域网里一台小米手机（`192.168.50.146`）上抓的原始响应，
 * 不是手工构造的。差别很关键：手写的报文永远是「自己想得到的形状」，
 * 而真实报文里有名字压缩指针、`QDCOUNT=0`、AAA​A 记录混在 AR 段里、
 * TXT 里带 base64 这些只有真实设备才会发的东西。
 *
 * ## 为什么这个测试非有不可
 *
 * 这段解析器存在的理由是「模拟器上 `mdnsd` 缺失，`NsdManager` 完全不可用」。
 * 也就是说它在**目标环境里没法靠肉眼验证**——模拟器连不到局域网，
 * 而真机又不需要它。唯一能证明它没错的办法就是拿真实报文离线跑。
 */
class MdnsPacketTest {

    /**
     * `_mi-connect._udp.local` 的真实响应。
     *
     * 结构：`QDCOUNT=0`，1 条 PTR（`_mi-connect` → 实例名）、
     * 1 条 SRV（端口 56666）、1 条 TXT、1 条 A（192.168.50.146）、1 条 AAAA。
     *
     * TXT 里的 `apps=[5]` 就是妙播的 app id——发现逻辑靠它判断
     * 「这台设备到底支不支持妙播」。
     */
    private val miConnectPacket = hex(
        "0000840000000001000000040b5f6d692d636f6e6e656374045f756470056c6f63616c00000c00010000000a001c1953" +
            "6f756e64466c6f772d506164284845796c32317631356729c00cc02e002180010000000a002200000000dd5a19536f75" +
            "6e64466c6f772d506164284845796c32317631356729c01dc02e001080010000000a00640e76657273696f6e3d313936" +
            "36303808617070733d5b355d0a666c6167733d4367453d126e616d653d536f756e64466c6f772d5061640b6964486173" +
            "683d53455635056465763d34057365633d321561707073446174613d6751414542494d6977773d3dc05c000180010000" +
            "000a0004c0a83292c05c001c80010000000a00102408823c4e104da01fa457ca09d5b4fc"
    )

    /** `_lyra-mdns._udp.local` 的真实响应，服务端口 5353。 */
    private val lyraPacket = hex(
        "0000840000000001000000040a5f6c7972612d6d646e73045f756470056c6f63616c00000c00010000000a000b083735" +
            "454536384239c00cc02d002180010000000a00110000000014e9083735454536384239c01cc02d001080010000000a00" +
            "bc40417070446174613d414541466465356f755141464753515141514d4b41774861726745426741494e55323931626d" +
            "5247624739334c5642685a43554241773d3d0f4d656469756d547970653d383139320443483d30544465627567496e66" +
            "6f3d7b6d73673a7265706c792c2069666e616d653a776c616e302c2076343a3139322e24292b2e28232e3134362c2076" +
            "363a666538303a3a3b233d3e3a2a3c40403a403f25233a323830667d1054533d31373936353634323937303136c04a00" +
            "0180010000000a0004c0a83292c04a001c80010000000a0010fe80000000000000a0cd7bfffe20280f"
    )

    @Test
    fun `解析 mi-connect 的真实响应`() {
        val acc = MdnsPacket.Accumulator()
        acc.feed(miConnectPacket)
        val records = acc.finish()

        assertEquals("应当解析出 1 条服务", 1, records.size)
        val r = records.single()

        assertEquals("192.168.50.146", r.host)
        assertEquals("SRV 宣告的端口", 56666, r.port)
        assertTrue("实例名应含设备名: ${r.instance}", r.instance.startsWith("SoundFlow-Pad"))
        assertEquals("_mi-connect._udp.local", r.service)

        // TXT 是判断「支不支持妙播」的唯一依据，字段名不能错
        assertEquals("[5]", r.txt["apps"])
        assertEquals("SoundFlow-Pad", r.txt["name"])
        assertEquals("196608", r.txt["version"])
        assertEquals("4", r.txt["dev"])
    }

    @Test
    fun `解析 lyra-mdns 的真实响应`() {
        val acc = MdnsPacket.Accumulator()
        acc.feed(lyraPacket)
        val records = acc.finish()

        assertEquals(1, records.size)
        val r = records.single()

        assertEquals("192.168.50.146", r.host)
        assertEquals(5353, r.port)
        assertEquals("_lyra-mdns._udp.local", r.service)
        // lyra 这条没有 apps 字段，靠服务类型本身认它
        assertTrue("lyra 不应带 apps: ${r.txt["apps"]}", r.txt["apps"] == null)
    }

    /**
     * 两条不同服务的响应累积到同一个 Accumulator 里，应当都能解出来。
     *
     * 这正是真实场景：一轮查询会收到多条包，每条只带自己那个服务。
     */
    @Test
    fun `多包累积`() {
        val acc = MdnsPacket.Accumulator()
        acc.feed(miConnectPacket)
        acc.feed(lyraPacket)
        val records = acc.finish()

        assertEquals(2, records.size)
        assertEquals(2, acc.packets)
        val services = records.map { it.service }.toSet()
        assertTrue(services.contains("_mi-connect._udp.local"))
        assertTrue(services.contains("_lyra-mdns._udp.local"))
    }

    /** 查询包（QR=0）是自家查询的回声，必须跳过，否则会解出垃圾。 */
    @Test
    fun `查询包被忽略`() {
        val query = hex("0000000000000001000000000000")
        val acc = MdnsPacket.Accumulator()
        acc.feed(query)
        assertEquals(0, acc.packets)
        assertTrue(acc.finish().isEmpty())
    }

    /** 截断/畸形报文不能抛异常，也不能把后面的记录带歪。 */
    @Test
    fun `畸形报文不崩溃`() {
        val acc = MdnsPacket.Accumulator()
        // 逐字节截断真实报文，每一段都必须安全返回
        for (len in 0 until miConnectPacket.size) {
            acc.feed(miConnectPacket.copyOf(len))
        }
        // 全 0xFF 也试一遍：名字长度、指针全都会指到越界位置
        acc.feed(ByteArray(200) { 0xFF.toByte() })
        // 到这里没抛异常就算通过；finish 也不能炸
        acc.finish()
    }

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { i ->
            ((Character.digit(s[i * 2], 16) shl 4) or Character.digit(s[i * 2 + 1], 16)).toByte()
        }
}
