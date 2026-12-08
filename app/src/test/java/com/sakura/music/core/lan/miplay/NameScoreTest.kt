package com.sakura.music.core.lan.miplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 名字打分与记录合并的测试。
 *
 * 这些判据**移植自桌面端**（`discovery.ts` 的 `scoreName` / `speakerRank` /
 * `mergeSpeaker`），而桌面端那几条是踩过坑才定下来的：
 *
 * - 同一台设备可能同时广播友好名和 idHash，合并时要选前者；
 * - 纯数字型号是内部编号，不是人话，要当「不知道型号」；
 * - `_mi-connect` 那条通常带完整 TXT，`_lyra` 常常只有 idHash。
 */
class NameScoreTest {

    private fun found(
        name: String,
        host: String = "192.168.50.218",
        service: String = "mi-connect",
        advertises: Boolean = true,
        txt: Map<String, String> = emptyMap(),
        model: String = "",
    ) = MiPlayDiscovery.Found(
        id = host,
        name = name,
        model = model,
        host = host,
        srvPort = 8899,
        fromMdns = true,
        advertisesMiPlay = advertises,
        txt = txt,
        service = service,
    )

    /* ---------------- 打分 ---------------- */

    @Test
    fun `友好名得分高于 idHash`() {
        assertTrue(
            "SoundFlow-Pad 应高于 07396A95",
            MiPlayDiscovery.scoreName("SoundFlow-Pad") > MiPlayDiscovery.scoreName("07396A95"),
        )
    }

    @Test
    fun `中文名得分高于 idHash`() {
        // 桌面端额外加的汉字加分：miplay-cast 只有拉丁字母判据，
        // 短中文名（`电视`）会输给 `AB12` 这种不匹配十六进制规则的短串。
        assertTrue(
            "客厅电视 应高于 AB12",
            MiPlayDiscovery.scoreName("客厅电视") > MiPlayDiscovery.scoreName("AB12"),
        )
    }

    @Test
    fun `中文名得分高于纯IP`() {
        assertTrue(
            "我的平板 应高于 192.168.50.35",
            MiPlayDiscovery.scoreName("我的平板") > MiPlayDiscovery.scoreName("192.168.50.35"),
        )
    }

    @Test
    fun `纯IP得分是负的`() {
        assertTrue(MiPlayDiscovery.scoreName("192.168.50.35") < 0)
    }

    @Test
    fun `长十六进制得分是负的`() {
        // 16 位 MAC 风格的 idHash
        assertTrue(MiPlayDiscovery.scoreName("FC702E62F2DE") < 0)
    }

    /* ---------------- 合并 ---------------- */

    @Test
    fun `合并时选更象人话的名字`() {
        val friendly = found(name = "SoundFlow-Pad", txt = mapOf("name" to "SoundFlow-Pad"))
        val hash = found(name = "07396A95", service = "lyra", advertises = false)

        assertEquals("SoundFlow-Pad", MiPlayDiscovery.merge(hash, friendly).name)
        // 顺序反过来结果必须一样——合并不能依赖入参顺序
        assertEquals("SoundFlow-Pad", MiPlayDiscovery.merge(friendly, hash).name)
    }

    @Test
    fun `合并时中文名胜过 idHash`() {
        val chinese = found(name = "客厅电视", txt = mapOf("name" to "客厅电视"))
        val hash = found(name = "AB12", service = "lyra", advertises = false)

        assertEquals("客厅电视", MiPlayDiscovery.merge(hash, chinese).name)
    }

    @Test
    fun `mi-connect 比 lyra 优先级高`() {
        val connect = found(
            name = "SoundFlow-Pad",
            service = "mi-connect",
            txt = mapOf("name" to "SoundFlow-Pad", "apps" to "[5]"),
        )
        val lyra = found(
            name = "SoundFlow-Pad",
            service = "lyra",
            advertises = false,
            txt = mapOf("name" to "SoundFlow-Pad"),
        )

        assertEquals("mi-connect", MiPlayDiscovery.merge(lyra, connect).service)
    }

    @Test
    fun `TXT 两边合并且 base 优先`() {
        val a = found(
            name = "A",
            service = "mi-connect",
            txt = mapOf("name" to "A", "apps" to "[5]", "dev" to "tv"),
        )
        val b = found(
            name = "B",
            service = "lyra",
            advertises = false,
            txt = mapOf("name" to "B", "mediumType" to "audio"),
        )

        val merged = MiPlayDiscovery.merge(a, b)

        // 两边的键都要在：只有 lyra 才有的 mediumType 不能丢
        assertTrue("应保留 mi-connect 的 dev", merged.txt.containsKey("dev"))
        assertTrue("应保留 lyra 的 mediumType", merged.txt.containsKey("mediumType"))
        // 同名键取 base 的
        assertEquals("A", merged.txt["name"])
    }

    @Test
    fun `advertisesMiPlay 任一为真即为真`() {
        val a = found(name = "X", advertises = false)
        val b = found(name = "X", advertises = true, service = "lyra")

        assertTrue(MiPlayDiscovery.merge(a, b).advertisesMiPlay)
    }

    @Test
    fun `型号取非空的那个`() {
        val a = found(name = "X", model = "")
        val b = found(name = "X", model = "Redmi TV", service = "lyra")

        assertEquals("Redmi TV", MiPlayDiscovery.merge(a, b).model)
    }

    @Test
    fun `srvPort 取有效的那个`() {
        val a = found(name = "X").copy(srvPort = 0)
        val b = found(name = "X", service = "lyra").copy(srvPort = 56666)

        assertEquals(56666, MiPlayDiscovery.merge(a, b).srvPort)
    }
}
