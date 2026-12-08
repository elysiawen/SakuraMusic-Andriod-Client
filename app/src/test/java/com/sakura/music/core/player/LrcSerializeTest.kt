package com.sakura.music.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证 [LrcParser.toLrc]——把解析后的歌词行序列化回标准 LRC。
 *
 * ## 为什么这个测试必须有
 *
 * 妙播的 `mLrc` 字段要的是 base64(UTF-8 LRC)，设备只会按 `[mm:ss.xx]文本`
 * 自己滚动。它**不认**逐字歌词（YRC/QRC）也不认 JSON，所以我们把已经解析好的
 * `LyricLine` 反向序列化回去。
 *
 * 序列化错了在真机上只有一个症状：**电视上不显示歌词或滚动错位**，
 * 而且没有任何报错——设备收到不合格式的字符串就当没有歌词。这种静默失败
 * 只能靠单测兜住格式。
 */
class LrcSerializeTest {

    @Test
    fun `基本行的时间戳格式是两位分秒两位毫秒`() {
        val lines = listOf(
            LyricLine(timeMs = 0, text = "第一行"),
            LyricLine(timeMs = 12_340, text = "第二行"),
            LyricLine(timeMs = 65_500, text = "第三行"),
        )
        val lrc = LrcParser.toLrc(lines)

        assertEquals(
            "[00:00.00]第一行\n[00:12.34]第二行\n[01:05.50]第三行\n",
            lrc,
        )
    }

    /** 毫秒要截到两位（10ms 精度），不能四舍五入到下一秒。 */
    @Test
    fun `毫秒位截断而不是进位`() {
        val lines = listOf(LyricLine(timeMs = 1_999, text = "x"))
        // 1999ms = 1 秒 999 毫秒 → [00:01.99]
        assertEquals("[00:01.99]x\n", LrcParser.toLrc(lines))
    }

    /**
     * 翻译作为**同一时间戳的第二行**输出。
     *
     * 合并成一行（`原文 / 翻译`）会让长句在电视上被截断，所以必须两行。
     */
    @Test
    fun `翻译输出成同时间戳的第二行`() {
        val lines = listOf(
            LyricLine(timeMs = 5_000, text = "Hello", trans = "你好"),
        )
        assertEquals("[00:05.00]Hello\n[00:05.00]你好\n", LrcParser.toLrc(lines))
    }

    /** 关掉翻译时只出原文。 */
    @Test
    fun `可以关掉翻译`() {
        val lines = listOf(LyricLine(timeMs = 5_000, text = "Hello", trans = "你好"))
        assertEquals("[00:05.00]Hello\n", LrcParser.toLrc(lines, includeTranslation = false))
    }

    /** 空列表返回空串（调用方据此判断「没有歌词」）。 */
    @Test
    fun `空列表返回空串`() {
        assertEquals("", LrcParser.toLrc(emptyList()))
    }

    /** 纯音乐占位行（无文本无翻译）要跳过，不能输出裸时间戳。 */
    @Test
    fun `纯空行被跳过`() {
        val lines = listOf(
            LyricLine(timeMs = 0, text = ""),
            LyricLine(timeMs = 1_000, text = "有内容"),
        )
        assertEquals("[00:01.00]有内容\n", LrcParser.toLrc(lines))
    }

    /** 只有翻译没有原文时，翻译本身要留下（有些歌的原文是空的）。 */
    @Test
    fun `只有翻译的行保留翻译`() {
        val lines = listOf(LyricLine(timeMs = 2_000, text = "", trans = "只有翻译"))
        assertEquals("[00:02.00]只有翻译\n", LrcParser.toLrc(lines))
    }

    /** 负时间要夹到 0，否则会输出 `[-1:-1.-1]` 这种垃圾。 */
    @Test
    fun `负时间夹到零`() {
        val lines = listOf(LyricLine(timeMs = -500, text = "x"))
        assertEquals("[00:00.00]x\n", LrcParser.toLrc(lines))
    }

    /**
     * **往返一致**：`parse(toLrc(lines))` 应该还原出相同的时间与文本。
     *
     * 这是最有价值的一条——它同时验证序列化和解析，格式一旦对不上
     * （比如时间戳位数写错）这里立刻红。
     */
    @Test
    fun `序列化后再解析能还原时间和文本`() {
        val original = listOf(
            LyricLine(timeMs = 0, text = "第一句"),
            LyricLine(timeMs = 15_230, text = "第二句"),
            LyricLine(timeMs = 125_990, text = "第三句"),
        )
        val lrc = LrcParser.toLrc(original, includeTranslation = false)
        val reparsed = LrcParser.parse(lrc)

        assertEquals(original.size, reparsed.size)
        original.zip(reparsed).forEach { (before, after) ->
            // 毫秒被截到 10ms 精度，所以允许 10ms 误差
            assertTrue(
                "时间 ${before.timeMs} vs ${after.timeMs}",
                kotlin.math.abs(before.timeMs - after.timeMs) <= 10,
            )
            assertEquals(before.text, after.text)
        }
    }

    /** 超长时长（超过 60 分钟）分秒不能溢出。 */
    @Test
    fun `超过一小时的时间戳`() {
        val lines = listOf(LyricLine(timeMs = 3_725_000, text = "x")) // 62 分 5 秒
        assertEquals("[62:05.00]x\n", LrcParser.toLrc(lines))
    }

    /** 输出的每一行都必须以时间戳开头，不能有裸文本行。 */
    @Test
    fun `每一行都以时间戳开头`() {
        val lines = listOf(
            LyricLine(timeMs = 0, text = "a", trans = "甲"),
            LyricLine(timeMs = 1_000, text = "b"),
        )
        val lrc = LrcParser.toLrc(lines)
        lrc.lineSequence().filter { it.isNotEmpty() }.forEach { line ->
            assertTrue("行没有时间戳前缀：$line", line.startsWith("["))
            assertTrue("时间戳格式不对：$line", Regex("""^\[\d{2}:\d{2}\.\d{2}]""").containsMatchIn(line))
        }
        assertFalse(lrc.contains("\n\n"))
    }
}
