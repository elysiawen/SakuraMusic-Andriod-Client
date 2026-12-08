package com.sakura.music.core.lan.miplay

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 静音/取消静音的音量还原逻辑。
 *
 * 这段判据移植自桌面端 `session.ts` 的 `setMuted`，桌面端的注释记了踩过的坑：
 *
 *   - 取消静音**不能写死一个数**。原来 `manager.setMuted()` 直接
 *     `setVolume(muted ? 0 : 80)`，用户把音量调到 56 再静音、再点回来变成 80，
 *     比原来还大，耳朵会被炸一下。
 *   - 重复点静音**不能覆盖已记住的值**。第二次静音时当前音量是 0，
 *     记下来会让取消静音还原成 0（等于没恢复）。
 *   - 静音前本来就是 0 时**回落到默认值**，否则用户点两次音量图标都是静音，
 *     看起来像坏了。
 *
 * 这里把这段决策逻辑抽成纯函数来测——`MiPlaySession.setMuted` 本身要连 socket，
 * 单测里跑不起来。
 */
class MuteRestoreTest {

    /**
     * 复刻 `MiPlaySession.setMuted` 的决策，只保留和音量有关的计算。
     *
     * 参数都是那次调用里能拿到的输入：
     * @param current 当前设备音量（`control?.volume`，可能为 null = 还不知道）
     * @param saved   上次记住的「静音前音量」
     * @param muted   这次要切到静音（true）还是取消静音（false）
     * @return (要发出的音量, 新的 saved)
     */
    private fun decide(current: Int?, saved: Int, muted: Boolean): Pair<Int, Int> {
        return if (muted) {
            // 已经在静音态（current == 0）就不要记，否则 saved 被记成 0
            val nextSaved = if (current != null && current > 0) current else saved
            0 to nextSaved
        } else {
            val restore = if (saved > 0) saved else DEFAULT_UNMUTE
            restore to saved
        }
    }

    @Test
    fun `静音记住当前音量`() {
        val (send, saved) = decide(current = 56, saved = 0, muted = true)
        assertEquals(0, send)
        assertEquals(56, saved)
    }

    @Test
    fun `取消静音还原到静音前的值`() {
        // 用户调到 5 → 静音 → 取消静音，必须回到 5
        val (send, _) = decide(current = 5, saved = 5, muted = false)
        assertEquals(5, send)
    }

    @Test
    fun `取消静音不是固定值`() {
        // 桌面端踩过的坑：写死 80 会把用户调的 56 冲掉
        val (send, _) = decide(current = 56, saved = 56, muted = false)
        assertEquals(56, send)
        assert(send != 80)
    }

    @Test
    fun `重复点静音不覆盖已记住的值`() {
        // 第一次静音：current=5 → saved=5
        val (_, afterFirst) = decide(current = 5, saved = 0, muted = true)
        assertEquals(5, afterFirst)
        // 第二次静音：current 已经是 0，不能把 saved 记成 0
        val (send, afterSecond) = decide(current = 0, saved = afterFirst, muted = true)
        assertEquals(0, send)
        assertEquals(5, afterSecond)
        // 取消静音仍然能回到 5
        val (restored, _) = decide(current = 0, saved = afterSecond, muted = false)
        assertEquals(5, restored)
    }

    @Test
    fun `静音前是 0 时取消静音回落到默认值`() {
        // 从没调过音量就点静音：saved 还是 0，取消静音要给一个能听见的值
        val (send, _) = decide(current = 0, saved = 0, muted = false)
        assertEquals(DEFAULT_UNMUTE, send)
    }

    @Test
    fun `不知道当前音量时保留原来的 saved`() {
        // control 还没握手完，current 是 null：不能把 saved 清掉
        val (_, saved) = decide(current = null, saved = 42, muted = true)
        assertEquals(42, saved)
    }

    private companion object {
        /** 和 `MiPlaySession.DEFAULT_UNMUTE_VOLUME` 保持一致。 */
        const val DEFAULT_UNMUTE = 50
    }
}
