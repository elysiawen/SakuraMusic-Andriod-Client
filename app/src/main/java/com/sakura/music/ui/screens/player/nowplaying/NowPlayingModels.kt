package com.sakura.music.ui.screens.player.nowplaying

import androidx.compose.ui.text.AnnotatedString
import com.sakura.music.core.player.LyricLine
import com.sakura.music.core.player.PlaybackRoute
import com.sakura.music.data.model.Platform
import com.sakura.music.data.model.UnifiedTrack
import com.sakura.music.data.prefs.NowPlayingStyle
import com.sakura.music.data.prefs.PlayMode
import com.sakura.music.data.room.RoomMemberView

/**
 * 播放页样式共享的只读状态。
 *
 * 状态由 `PlayerScreen`（宿主）收集，样式层只负责画。房间分流、跟随、电台这些
 * 「播放逻辑」留在宿主里，样式不需要知道指令最后交给了房间还是本地播放器。
 */
data class NowPlayingUiState(
    val track: UnifiedTrack,
    /** 歌手 · 专辑，两边的名字各自可点。 */
    val subtitle: AnnotatedString,
    /** 播放器报上来的真实进度。 */
    val positionMs: Long,
    /** 拖动进度条时的预览值；没在拖时等于 [positionMs]。 */
    val shownPositionMs: Long,
    /** 正在拖进度条（歌词跟手，但先不打扰播放器）。 */
    val scrubbing: Boolean,
    val durationMs: Long,
    val isPlaying: Boolean,
    val isBuffering: Boolean,
    /** 缓冲超过宽限期后才亮的小转圈（见宿主的 BUFFER_GRACE_MS）。 */
    val showBuffering: Boolean,
    val trial: Boolean,
    val lyrics: List<LyricLine>,
    val lyricLoading: Boolean,
    val lyricWordByWord: Boolean,
    val lyricSynced: Boolean,
    val lyricIndex: Int,
    val playMode: PlayMode,
    val route: PlaybackRoute,
    val canSkip: Boolean,
    val volume: Float,
    /** 这一路实际来自哪个平台，网页端样式的来源标签用。 */
    val sourcePlatform: Platform?,
    /** 还有别的音源可切——试听提示里会写「可在更多里切换音源」。 */
    val hasMultipleSources: Boolean,
    /** 账号在房间里（可能放音在另一台设备上）。 */
    val inRoom: Boolean,
    /** 封面下沿那句「我们一起听了 …」/「一起听在「某台设备」上播放」。 */
    val roomTogetherText: String,
    val me: RoomMemberView?,
    val partner: RoomMemberView?,
    /** 正在跟随哪台设备；null = 没在跟随。 */
    val followingName: String?,
    /** 电台播放中的提示（含平台名）；null = 没在听电台。 */
    val radioLabel: String?,
    val isFavorite: Boolean,
    val style: NowPlayingStyle,
    /**
     * 正在投放到局域网设备。
     *
     * 这时页面上的进度、播放态、以及播放 / 暂停 / 拖动都应该指向**那台设备**，
     * 而不是本机——本机已经被我们暂停了，照本机显示会让用户以为投送失败了。
     */
    val casting: Boolean = false,
    /** 投放目标的名字，用于封面下沿那行提示；没在投放时为 null。 */
    val castingText: String? = null,
    /**
     * 正在跟随本机的设备（对齐桌面端 `useOutputHub` 的 `followers`）。
     *
     * 空列表 = 没有别的设备在跟我。顶栏胶囊要显示这件事——
     * 用户关掉手机声音时得知道另一台也会跟着停。
     */
    val followers: List<OutputTarget> = emptyList(),
    /**
     * 正在投送的目标明细（设备 id + 名字），用于下拉逐台断开。
     *
     * 和 [castingText] 的区别：后者是给胶囊看的一句话，这个是给列表看的。
     * 对齐桌面端 `castTargets`。
     */
    val castTargets: List<OutputTarget> = emptyList(),
)

/**
 * 输出中心里的一个目标：一台投送设备，或一台跟随我的设备。
 *
 * 对齐桌面端 `useOutputHub.ts` 里的 `{ id, label }`。
 */
data class OutputTarget(val id: String, val label: String)

/**
 * 播放页样式共享的操作。
 *
 * 全部由宿主实现：样式层点一下，宿主决定这是本地播放器还是房间同步。
 */
data class NowPlayingActions(
    val collapse: () -> Unit,
    /** 松手后的最终位置——只有这一下才真的去 seek。 */
    val seek: (Long) -> Unit,
    /** 拖动过程中的位置；传 null 表示松手。 */
    val scrub: (Long?) -> Unit,
    val toggle: () -> Unit,
    val previous: () -> Unit,
    val next: () -> Unit,
    val cyclePlayMode: () -> Unit,
    val setVolume: (Float) -> Unit,
    val openQueue: () -> Unit,
    val openActions: () -> Unit,
    val openTogether: () -> Unit,
    val openDevices: () -> Unit,
    val openArtist: (Platform, String, String) -> Unit,
    val openAlbum: (Platform, String, String) -> Unit,
    val stopFollow: () -> Unit,
    val stopRadio: () -> Unit,
    /** 退出局域网投放，把声音接回本机。 */
    val stopCasting: () -> Unit,
    /**
     * 断开**指定的那一台**投送设备（对齐桌面端 `detachCast(id)`）。
     *
     * 多台一起投时，用户可能只想断掉其中一台（电视要关了，音箱继续）。
     * 传 null 表示断开全部——和 [stopCasting] 等价，留着这个重载是为了
     * 让下拉里的「全部断开」和「断开这台」共用同一条路径。
     */
    val detachCasting: (String?) -> Unit = { stopCasting() },
    /**
     * 请某台设备停止跟随本机（对齐桌面端 `stopFollower(id)`）。
     *
     * 只在 [NowPlayingUiState.followers] 非空时有意义。
     */
    val stopFollower: (String) -> Unit = {},
    val setStyle: (NowPlayingStyle) -> Unit,
    val toggleFavorite: () -> Unit,
)

/** 皮肤的粗分：MD3 页走 Material，网页端三套样式走深色玻璃。 */
enum class NowPlayingSkin { Material, Desktop }
