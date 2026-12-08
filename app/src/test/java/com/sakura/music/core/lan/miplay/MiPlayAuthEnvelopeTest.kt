package com.sakura.music.core.lan.miplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 用**真实抓到的 SafetyData 信封**验证 [MiPlayAuth.DirectionalCipher]。
 *
 * 报文来自一台真实的小米妙播接收端（SoundFlow 1.2.5，`192.168.50.87:8899`）
 * 对 `0x1400` 的 `0x1402` 应答。它同时验证了三件事：
 *
 * 1. `deriveAuthKey` 的四元组拼法；
 * 2. `DirectionalCipher` 的初始 IV = key；
 * 3. `computeIntegrity` 的 byte-swapped CRC-32 表。
 *
 * ## 为什么这个测试必须有
 *
 * 线上现象是 `解密失败（SafetyData integrity mismatch）`——握手第一帧就挂，
 * 表现为「能搜到设备但投不了」。这种失败**没有任何可用的错误细节**：
 * 设备不会告诉我们它算出的 integrity 是多少，我们只知道自己的对不上。
 * 而「对不上」的可能原因有四个（四元组顺序、IV 初值、CRC 表、信封偏移），
 * 靠真机反复试每一次都要走完整套 mDNS + 下载流程。
 *
 * 把真实字节固化成测试，就能在秒级定位到具体是哪一环。
 */
class MiPlayAuthEnvelopeTest {

    /** 真实 `0x1402` 载荷：`00 07 01 e0 | pad | integrity | ct`。 */
    private val envelope = hex(
        "000701e002dfe305299886a92ca62c81f057220119259a3e8741753f7ff71f5086" +
            "4ad87f27aaf86424a6f769d4c43cdd691d6e5ad7bcdfd7ac23be4ff5206799a9" +
            "8cccac8dd8ccd198"
    )

    /**
     * 抓包时的连接四元组。
     *
     * 接收端 `192.168.50.87:8899`，发送端 `192.168.50.87:12612`。
     * 注意发送端 IP 也是 `.87`——那次抓包是在**同一台机器**上跑的，
     * 但四元组的拼法不变，对验证派生逻辑完全等价。
     */
    private val authKey = MiPlayAuth.deriveAuthKey(
        receiverIp = "192.168.50.87",
        receiverPort = 8899,
        senderIp = "192.168.50.87",
        senderPort = 12612,
    )

    @Test
    fun `deriveAuthKey 与真实抓包一致`() {
        // 这个值是从真实握手反推出来的（用它对真实信封能解出合法 JSON）
        assertEquals("2fd678a95fd719dd835e13b20f5f5ff8", authKey)
    }

    @Test
    fun `computeIntegrity 与真实信封一致`() {
        val ct = envelope.copyOfRange(9, envelope.size)
        val declared = readU32(envelope, 5)
        assertEquals("integrity 必须能对上，否则所有安全帧都会被丢弃", declared, MiPlayAuth.computeIntegrity(ct))
    }

    /**
     * 解真实信封，必须得到 `{"authMsg": "..."}`。
     *
     * 这是整条链路的端到端验证：IV 初值、AES 模式、padding、OPack 解包。
     */
    @Test
    fun `open 能解出真实 authMsg`() {
        val cipher = MiPlayAuth.DirectionalCipher(authKey.toByteArray(Charsets.US_ASCII))
        val plain = cipher.open(envelope)
        val opack = MiPlayAuth.opackUnwrap(plain)

        assertEquals("cmd", opack.tag)
        assertEquals(30, opack.type)

        val json = String(opack.data, Charsets.UTF_8)
        assertEquals(
            "解出的 JSON 必须含 authMsg",
            true,
            Regex("\"authMsg\"\\s*:\\s*\"[a-f0-9]{32}\"").containsMatchIn(json),
        )
    }

    /** seal 出来的信封必须能被同一个 key/IV 初值的另一个实例解开。 */
    @Test
    fun `seal 与 open 互为逆运算`() {
        val payload = "{\"authMsg\":\"0123456789abcdef0123456789abcdef\"}".toByteArray()
        val a = MiPlayAuth.DirectionalCipher(authKey.toByteArray(Charsets.US_ASCII))
        val sealed = a.seal(payload)

        val b = MiPlayAuth.DirectionalCipher(authKey.toByteArray(Charsets.US_ASCII))
        assertArrayEquals(payload, b.open(sealed))
    }

    /** 连发两帧，IV 链必须持续推进（第二帧用第一帧的密文尾做 IV）。 */
    @Test
    fun `连续两帧的 IV 链正确`() {
        val p1 = "first-frame-payload".toByteArray()
        val p2 = "second-frame-payload".toByteArray()

        val sender = MiPlayAuth.DirectionalCipher(authKey.toByteArray(Charsets.US_ASCII))
        val e1 = sender.seal(p1)
        val e2 = sender.seal(p2)

        val receiver = MiPlayAuth.DirectionalCipher(authKey.toByteArray(Charsets.US_ASCII))
        assertArrayEquals(p1, receiver.open(e1))
        assertArrayEquals("第二帧必须用第一帧推进后的 IV 才能解开", p2, receiver.open(e2))
    }

    private fun readU32(data: ByteArray, at: Int): Int =
        ((data[at].toInt() and 0xff) shl 24) or
            ((data[at + 1].toInt() and 0xff) shl 16) or
            ((data[at + 2].toInt() and 0xff) shl 8) or
            (data[at + 3].toInt() and 0xff)

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { i ->
            ((Character.digit(s[i * 2], 16) shl 4) or Character.digit(s[i * 2 + 1], 16)).toByte()
        }
}
