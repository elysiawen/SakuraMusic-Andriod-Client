package com.sakura.music.data.prefs

/**
 * 全屏播放页（Now Playing）的样式。
 *
 * 与网页端 `nowPlayingModes` 是同一份思路：加一种样式 = 写一个 Composable + 在这张表里登记一行，
 * 顶栏的样式菜单与 `PlayerScreen` 的分发都读它，不用再去别处接线。
 *
 * 安卓端多出一项 [Md3]：原来那套播放页原样保留，作为可选项；
 * 默认样式是 [Classic]——桌面端全屏播放页的复刻，也是这里的主推版式。
 *
 * 两项的 `id` 仍是 `native` / `desktop`：它们是写进 DataStore 的存档键，
 * 改了会让老用户的偏好认不出来、直接掉回默认样式。显示名与源码文件名跟着
 * 现在的叫法走（MD3 / 经典），存档键保持原样。
 *
 * 沉浸（原 `immersive`）已移除：存档里留着这个值的老设备会经 [fromId] 回落到
 * [Default]，不会卡在一个渲染不出来的样式上。
 */
enum class NowPlayingStyle(val id: String, val label: String, val hint: String) {

    /**
     * 经典：按网页端 `ClassicMode.vue` 的 CSS **逐条**复刻。
     *
     * 横屏是桌面端的原样复刻（左封面 + 右歌词），竖屏改单列（上封面 + 中歌词
     * + 下控制），视觉语言一致。数值全部照桌面端真实值：
     * 340 / 720 / 1160 和 `clamp(32px, 4vw, 72px)`。
     *
     * 声明在最前：菜单按声明顺序排，默认样式排第一格，用户不用先找。
     */
    Classic(
        id = "desktop",
        label = "经典",
        hint = "封面歌词左右分栏 · 横竖屏自适应",
    ),

    /** 安卓原有的全屏播放页：封面居中 + 歌词卡片 + M3 控制条。 */
    Md3(
        id = "native",
        label = "MD3",
        hint = "封面居中 · 歌词卡片 · 紧凑版式",
    ),

    /** 网页端雾窗：WebGL 雨夜车窗，按笔顺写歌词。 */
    Nebbia(
        id = "nebbia",
        label = "雾窗",
        hint = "雨夜车窗 · 指尖按笔顺写歌词 · 雨点随歌声打窗",
    ),

    /** 网页端绘光：PixiJS 追光歌词与粒子。 */
    Lumiere(
        id = "lumiere",
        label = "绘光",
        hint = "追光歌词 · 光束与粒子",
    ),

    /** 网页端町景：three.js 街景剧场。 */
    Machi(
        id = "machi",
        label = "町景",
        hint = "街景剧场 · 相机与景深",
    );

    /** 是否来自网页端的样式（MD3 页的皮肤与它们不同）。 */
    val fromDesktop: Boolean
        get() = this != Md3

    /** 画布由 WebView 提供，需要 WebGL2。 */
    val isWebEffect: Boolean
        get() = this == Nebbia || this == Lumiere || this == Machi

    companion object {
        /** 没存过样式时用它：经典（桌面端全屏播放页的复刻）。 */
        val Default = Classic

        /**
         * 老存档里用过的 id。
         *
         * 「经典」这一项早期 id 就叫 `classic`，后来随复刻版一起改成了 `desktop`；
         * 已经存过 `classic` 的设备升级后要还能认出自己的选择，不能掉回默认。
         */
        private val LegacyIds = mapOf("classic" to Classic)

        /** 认不出的 id 回落到 [Default]，旧存档 / 手改过的偏好都有得渲染。 */
        fun fromId(id: String?): NowPlayingStyle =
            entries.firstOrNull { it.id == id } ?: LegacyIds[id] ?: Default
    }
}
