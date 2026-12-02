package com.sakura.music.data.prefs

/**
 * 播放 VIP 歌曲时会不会借用别人分享的会员。
 *
 * **每个平台单独设**：两个平台的会员权益互相独立，借到网易云的会员不代表 QQ 音乐也能借。
 * 普通歌曲永远用自己的账号，不受这个开关影响。
 */
enum class VipShareMode(val id: String, val label: String, val hint: String) {

    /** 默认：自己播不了、或只能试听时才借。 */
    Auto(
        id = "auto",
        label = "自动",
        hint = "自己播不了或只能试听时，才借用对方分享的会员",
    ),

    /** 有 VIP 歌曲就优先借：适合自己没有会员、对方会员更稳的场景。 */
    Shared(
        id = "shared",
        label = "优先 TA 的",
        hint = "VIP 歌曲优先用对方分享的会员取流",
    ),

    /** 从不借用：VIP 歌按自己账号的权限处理。 */
    Own(
        id = "own",
        label = "仅自己",
        hint = "从不借用，VIP 歌曲按自己账号的权限播放",
    ),
    ;

    companion object {
        /** 没设过就是自动——这也是会员共享出现之前的行为。 */
        val Default = Auto

        fun fromId(id: String?): VipShareMode =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: Default
    }
}
