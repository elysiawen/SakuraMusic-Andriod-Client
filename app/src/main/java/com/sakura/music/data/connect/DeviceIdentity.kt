package com.sakura.music.data.connect

import android.content.Context
import android.os.Build
import java.util.UUID

/**
 * 本机在多设备列表里的身份。
 *
 * `deviceId` 只在首次运行生成一次，之后一直沿用——它决定了「这台设备是不是上次那台」。
 * 换掉就等于换了台新设备（旧的那条会随连接断开从别人的列表里消失，不会留幽灵，
 * 只是名字得重新起）。
 *
 * 粒度是**一个播放实例**一个：Android 上一台设备一个，所以用设备级持久化就够了。
 *
 * ## 名字和局域网投送共用一个
 *
 * 桌面端只有一个 `config.deviceName`，两处都用它：
 * - `manager.ts:326` → 妙播的 `identity.sourceName`（电视投送卡片上的名字）
 * - `devices.ts:1030` → 多设备列表里的名字
 *
 * 安卓端原来是两套：这里用机型（`2410CRP4CC`），局域网那边用另一个设置项
 * （默认 `Sakura`）。结果同一台设备在「设备联动」列表里叫一个名字、投到电视上
 * 又叫另一个，用户改了一处另一处不变。
 *
 * 现在统一走 [SettingsStore.lanDeviceName]：设置页那一个输入框同时决定
 * 「别人在设备列表里看到的名字」和「电视上显示的投送来源名」。
 * 名字为空时退回机型——这是 [DeviceIdentity] 原本的默认值，也是唯一能保证
 * 两台同型号手机不重名的信息。
 *
 * @param nameProvider 现取当前设备名。做成回调而不是构造时读一次：
 *   用户改名后不用重建容器，下一次上报（`ConnectSync` 每轮都会读 `name`）就是新值。
 */
class DeviceIdentity(
    context: Context,
    private val nameProvider: () -> String = { "" },
) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 服务端要求非空且 ≤ 64 字符，UUID 去掉横线正好 32 位。 */
    val id: String = prefs.getString(KEY_DEVICE_ID, null)
        ?: UUID.randomUUID().toString().replace("-", "").also { generated ->
            prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
        }

    /**
     * 展示用名称。
     *
     * 优先用设置里填的名字（和局域网投送同一个），空则退回机型——
     * 机型在多设备列表里也能一眼认出是哪台，比「我的手机」有用。
     * 服务端会截到 40 字符，这里也顺手截一下。
     *
     * **每次读都现算**，不缓存：用户改名后要立刻生效。
     */
    val name: String
        get() = nameProvider().trim().take(MAX_NAME_LENGTH)
            .ifEmpty { fallbackName().take(MAX_NAME_LENGTH) }

    /** 供界面挑图标：协议里按具体系统分 android / windows / macos / linux，其余一律当 web。 */
    val kind: String = KIND_ANDROID

    /**
     * 名字没填时的兜底：机型。
     *
     * 用机型而不是「我的手机」之类：多设备列表里一眼能认出是哪台。
     */
    private fun fallbackName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        return model.ifEmpty { "Android" }
    }

    private companion object {
        const val PREFS_NAME = "sakura_device"
        const val KEY_DEVICE_ID = "device_id"

        /**
         * 旧版本把名字存在这里。
         *
         * 不再使用（统一到 `SettingsStore.lanDeviceName`），但**不清除**：
         * 用户可能从旧版本升级上来，那个值还有参考价值；更重要的是
         * 删掉它对现在的行为没有任何影响，反而多一次写盘。
         */
        @Suppress("unused")
        const val KEY_DEVICE_NAME_LEGACY = "device_name"

        const val KIND_ANDROID = "android"
        const val MAX_NAME_LENGTH = 40
    }
}
