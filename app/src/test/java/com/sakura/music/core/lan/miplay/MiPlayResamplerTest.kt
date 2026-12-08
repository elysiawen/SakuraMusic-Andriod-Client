package com.sakura.music.core.lan.miplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 验证 [MiPlayEncoder] 的重采样器。
 *
 * ## 为什么这个测试必须有
 *
 * 妙播接收端**强制要求 48 kHz**，而绝大多数源是 44.1 kHz，所以每次投送都
 * 必然走重采样。重采样一旦越界或算错相位：
 *
 * - 越界：`index=-2 out of bounds (limit=18432)` → 整首歌编码失败，
 *   表现为「点了投放没反应」；
 * - 相位错：每块接缝处丢/重采样 → 周期性爆音，且**总时长会漂移**，
 *   让「播完判定」失效（正是「这首歌放完不切歌」那一类问题）。
 *
 * 这两类错误在真机上只能看到最终症状，看不到是重采样出的问题。
 * 所以用纯 JVM 单测直接验证采样点数、时长守恒、跨块连续性。
 */
class MiPlayResamplerTest {

    /**
     * 重采样器是 [MiPlayEncoder] 的私有内部类。
     *
     * 这里用反射拿它，而不是把 `Resampler` 改成 public——它只是实现细节，
     * 公开出去会诱导别处误用（它**有状态**，同一个实例不能并发用）。
     */
    private fun newResampler(): Any {
        val cls = Class.forName("com.sakura.music.core.lan.miplay.MiPlayEncoder\$Resampler")
        val ctor = cls.getDeclaredConstructor()
        ctor.isAccessible = true
        return ctor.newInstance()
    }

    private fun resample(r: Any, pcm: ByteArray, src: Int, dst: Int, ch: Int): ByteArray {
        val m = r.javaClass.getDeclaredMethod(
            "resample", ByteArray::class.java, Int::class.java, Int::class.java, Int::class.java,
        )
        m.isAccessible = true
        return m.invoke(r, pcm, src, dst, ch) as ByteArray
    }

    /** 造一段 16bit PCM：左右声道都是同一个正弦波。 */
    private fun tone(frames: Int, freq: Double, rate: Int, ch: Int = 2): ByteArray {
        val out = ByteArray(frames * ch * 2)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for (i in 0 until frames) {
            val v = (kotlin.math.sin(2 * Math.PI * freq * i / rate) * 16000).toInt().toShort()
            repeat(ch) { buf.put(v) }
        }
        return out
    }

    private fun frameCount(pcm: ByteArray, ch: Int) = pcm.size / (ch * 2)

    /**
     * 44.1k → 48k：输出帧数必须约等于 `输入帧数 × 48/44.1`。
     *
     * 允许 ±1% 的误差（跨块相位累积的正常量级），但**不能差一个数量级**
     * ——差太多说明比例算反了（会变成 44.1/48，声音慢 8%）。
     */
    @Test
    fun `44点1k 重采样到 48k 的比例正确`() {
        val r = newResampler()
        val ch = 2
        val inFrames = 44100 // 1 秒
        val pcm = tone(inFrames, 440.0, 44100, ch)

        val out = resample(r, pcm, 44100, 48000, ch)
        val outFrames = frameCount(out, ch)

        val expected = 48000
        val ratio = outFrames.toDouble() / expected
        assertTrue(
            "输出 $outFrames 帧，期望约 $expected（比例 $ratio）",
            ratio in 0.99..1.01,
        )
    }

    /** 已经是 48k 时不该再被重采样（走的是 `feedEncoder` 里的短路分支）。 */
    @Test
    fun `48k 源不重采样`() {
        val r = newResampler()
        val ch = 2
        val pcm = tone(48000, 440.0, 48000, ch)
        // 直接验证「比例 1.0 时输出等于输入帧数」
        val out = resample(r, pcm, 48000, 48000, ch)
        assertEquals(48000, frameCount(out, ch))
    }

    /**
     * **跨块连续性**：分多块喂，总输出帧数要和一次性喂一致。
     *
     * 这正是原来那个 bug 的形态——第一块正常，第二块相位算成负数，
     * 直接越界抛异常。分块喂能复现它。
     */
    @Test
    fun `分块重采样的总帧数与一次性一致`() {
        val ch = 2
        val totalInFrames = 44100

        // 一次性
        val oneShot = resample(newResampler(), tone(totalInFrames, 440.0, 44100, ch), 44100, 48000, ch)
        val oneShotFrames = frameCount(oneShot, ch)

        // 分成 4 块（模拟 32KB PCM_CHUNK_BYTES 的切分）
        val r = newResampler()
        val chunkFrames = totalInFrames / 4
        var sum = 0
        for (i in 0 until 4) {
            val n = if (i == 3) totalInFrames - chunkFrames * 3 else chunkFrames
            val chunk = tone(n, 440.0, 44100, ch)
            sum += frameCount(resample(r, chunk, 44100, 48000, ch), ch)
        }

        val diff = kotlin.math.abs(sum - oneShotFrames)
        assertTrue(
            "分块 $sum 帧 vs 一次性 $oneShotFrames 帧，差 $diff（应 ≤ 8 帧）",
            diff <= 8,
        )
    }

    /** 极端小块（比一个插值区间还短）不能崩。 */
    @Test
    fun `极小块不越界`() {
        val r = newResampler()
        val ch = 2
        // 1 帧、2 帧、3 帧
        for (n in 1..3) {
            val out = resample(r, tone(n, 440.0, 44100, ch), 44100, 48000, ch)
            assertTrue("n=$n 时输出不应为负长度", out.size >= 0)
        }
    }

    /** 空输入返回空，不抛异常。 */
    @Test
    fun `空输入返回空`() {
        val out = resample(newResampler(), ByteArray(0), 44100, 48000, 2)
        assertEquals(0, out.size)
    }

    /** 单声道也要能处理（`channels = 1` 时不能按立体声读）。 */
    @Test
    fun `单声道重采样`() {
        val r = newResampler()
        val pcm = tone(44100, 440.0, 44100, ch = 1)
        val out = resample(r, pcm, 44100, 48000, 1)
        val frames = out.size / 2
        assertTrue("单声道输出 $frames 帧，期望约 48000", frames in 47500..48500)
    }
}
