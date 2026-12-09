package com.sakura.music.core.player

import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * 投送期间给系统媒体会话用的一份状态快照。
 *
 * 字段和 `LanCasting.aggregate` 一一对应：那个流每 250ms 外推一次进度，
 * 所以这里的 `positionMs` 拿到的就是「设备此刻大概播到哪」的连续值。
 */
data class CastSnapshot(
    val playing: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val title: String = "",
    val artist: String = "",
)

/**
 * [CastAwarePlayer] 与投送层之间的最小契约。
 *
 * 做成接口而不是直接依赖 `LanCasting`：播放服务在 `core/player`，投送在
 * `core/lan`，两边本来互不认识——中间只该有这么一层「读状态 / 下命令」。
 */
interface CastMediaBridge {
    /** 当前投送状态；没在投送时返回 null。 */
    fun snapshot(): CastSnapshot?

    /** 通知栏 / 锁屏 / 耳机键的播放暂停。 */
    fun setPlaying(playing: Boolean)

    /** 通知栏进度条的拖动。 */
    fun seekTo(positionMs: Long)
}

/**
 * 把「投送」伪装成本机播放的那一层。
 *
 * ## 为什么要有它
 *
 * 投送的设计理念是「歌还在这台设备上播，只是声音去了别处」。界面（播放页、
 * 底部播放条）早就按这个理念做了——它们读 `LanCasting.aggregate`，进度、歌词、
 * 播放态都是设备侧的真实值。
 *
 * 但系统媒体会话（通知栏、锁屏、Android 13 的媒体控件、蓝牙耳机按键）读的是
 * `MediaSession` 背后的 player，也就是本机 ExoPlayer。投送时本机是暂停/静音的，
 * 于是通知栏停在那儿不动、按了也没反应——和界面完全是两套状态。
 *
 * 这里把 `MediaSession` 的 player 换成本类：不投送时**逐字委托**给真播放器
 * （行为与直接用 ExoPlayer 完全一致），投送时只覆写「状态」和「传输命令」，
 * 队列/元数据/时间线仍然来自真播放器。
 *
 * ## 为什么是 `ForwardingSimpleBasePlayer` 而不是 `ForwardingPlayer`
 *
 * `ForwardingPlayer` 是按方法逐个转发的包装，MediaSession 对它做过身份/looper
 * 校验，之前试过会出现「系统媒体条整个消失」。`ForwardingSimpleBasePlayer`
 * 是 Media3 给「自定义 player 接 MediaSession」准备的官方基类：它把底层
 * player 的所有事件折算成一份 `SimpleBasePlayer.State`，我们只在 `getState()`
 * 里改几个字段，会话照常工作。
 *
 * ## 命令为什么不会打架
 *
 * 投送时的 `play/pause/seek` 只转发给投送层，**不碰本机播放器**——本机播放器
 * 在投送期间只负责推进队列（静音），它的 `playWhenReady` 由投送之前的状态决定，
 * 不该被通知栏按一下就改掉。反过来，本机播放器的状态变化也不会覆盖投送状态：
 * `getState()` 每次都用投送快照重算。
 */
class CastAwarePlayer(
    delegate: Player,
    private val bridge: CastMediaBridge,
) : ForwardingSimpleBasePlayer(delegate) {

    /**
     * 让会话重新读一次 [getState]。
     *
     * 必须在**主线程**调用（`SimpleBasePlayer` 的约定）。投送状态一变、
     * 或者进度漂了，播放服务就调它一下。
     */
    fun refreshCastState() {
        invalidateState()
    }

    override fun getState(): SimpleBasePlayer.State {
        val base = super.getState()
        // 没在投送：原样返回真播放器的状态，和直接用 ExoPlayer 没有任何区别。
        val snapshot = bridge.snapshot() ?: return base

        val index = base.currentMediaItemIndex
        val current = base.playlist.getOrNull(index) ?: return base

        /*
         * 只补真播放器「可能不知道」的两件事：时长和元数据。
         *
         * 投送时本机播放器通常已经 prepare 过（它在静音地推队列），时长和
         * 元数据都是现成的；但有两种情况会缺：
         *  - 刚投送就切歌，本机还没 prepare 新曲目 → 时长是 `TIME_UNSET`，
         *    通知栏没有总时长，进度条退化成一条静态线；
         *  - 冷启动恢复出来的会话停在 IDLE → 元数据为空，通知栏是空白的。
         *
         * 投送设备一定报得上来（`aggregate` 里就有），所以缺什么补什么。
         */
        var data = current
        val durationUs = if (snapshot.durationMs > 0) snapshot.durationMs * 1000 else data.durationUs
        if (durationUs != data.durationUs || !data.isSeekable) {
            data = data.buildUpon()
                .setDurationUs(durationUs)
                .setIsSeekable(true)
                .build()
        }
        val meta = data.mediaMetadata
        if (meta?.title == null && snapshot.title.isNotEmpty()) {
            data = data.buildUpon()
                .setMediaMetadata(
                    (meta?.buildUpon() ?: MediaMetadata.Builder())
                        .setTitle(snapshot.title)
                        .setArtist(snapshot.artist.takeIf { it.isNotEmpty() })
                        .build(),
                )
                .build()
        }
        val playlist = if (data === current) {
            base.playlist
        } else {
            base.playlist.toMutableList().also { it[index] = data }
        }

        /*
         * 位置必须钳在时长以内。
         *
         * `SimpleBasePlayer` 校验状态时断言「位置 <= 时长」，而设备报的时长经常
         * 是 0——部分 DLNA 渲染器的 `GetMediaInfo` 不返回 `MediaDuration`，
         * 妙播的 WFD 通道也没有时长回传。这时我们沿用真播放器的时长，两边基准
         * 不一致，片尾那几帧就会算出「播到 253 秒 / 总长 252 秒」，直接把会话
         * 带崩（`IllegalArgumentException`）。
         */
        val durationMs = if (snapshot.durationMs > 0) {
            snapshot.durationMs
        } else {
            data.durationUs.takeIf { it > 0 && it != C.TIME_UNSET }?.div(1000) ?: 0L
        }
        val positionMs = if (durationMs > 0) {
            snapshot.positionMs.coerceIn(0L, durationMs)
        } else {
            snapshot.positionMs.coerceAtLeast(0L)
        }

        var builder = base.buildUpon()
            /*
             * `STATE_READY` + `playWhenReady` 是通知栏显示「播放中 / 已暂停」的
             * 全部依据。投送设备在缓冲时 `aggregate.state` 是 `TRANSITIONING`，
             * 这里仍然报 READY——缓冲几百毫秒就报 `STATE_BUFFERING` 会让通知栏
             * 的暂停键闪成转圈，投送设备的缓冲本来也不归本机调度。
             */
            .setPlaybackState(Player.STATE_READY)
            .setPlayWhenReady(snapshot.playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            .setIsLoading(false)
            .setPlayerError(null)
            /*
             * 位置用常量而不是外推器：`aggregate` 本来就是按墙钟外推到「此刻」
             * 的值，再来一层外推就是重复计算。系统侧拿到 position + speed 之后
             * 自己会往前插值，我们只要在漂出 1 秒时纠正一次（见服务里的刷新）。
             */
            .setContentPositionMs(positionMs)
            .setAvailableCommands(castCommands(base.availableCommands))

        /*
         * **队列只在真的改过时才重新塞回去。**
         *
         * `setPlaylist` 会让 `SimpleBasePlayer` 重建 Timeline；而我们会每秒刷新
         * 好几次位置，每次都重建就等于每秒给所有监听者（`PlaybackCenter`、
         * 通知栏）发一串「时间线变了」。没改过就保持原对象，事件自然就没有。
         */
        if (playlist !== base.playlist) {
            builder = builder.setPlaylist(playlist)
        }
        return builder.build()
    }

    /**
     * 投送期间必须保证这几个命令可用。
     *
     * 真播放器如果正停在 IDLE（冷启动恢复、或刚投送还没 prepare），
     * `COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM` 是不在的——通知栏的进度条会变成
     * 不可拖。投送时拖进度条走的是投送层（`LanCasting.seek`），和本机能不能
     * seek 无关，所以这里无条件补上。
     *
     * 上下曲**不补**：那两个是「队列有没有下一首」决定的，补了会在队尾出现
     * 一个按了没反应的按钮。
     */
    private fun castCommands(base: Player.Commands): Player.Commands = base.buildUpon()
        .add(Player.COMMAND_PLAY_PAUSE)
        .add(Player.COMMAND_PREPARE)
        .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
        .add(Player.COMMAND_SEEK_BACK)
        .add(Player.COMMAND_SEEK_FORWARD)
        .add(Player.COMMAND_GET_TIMELINE)
        .add(Player.COMMAND_GET_METADATA)
        .add(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
        .build()

    /**
     * 投送期间 `playWhenReady` 只改投送设备，**不改本机播放器**。
     *
     * 本机那个 `playWhenReady` 是「静音推队列」用的，被通知栏按一下就变成
     * 「本机也继续/停止解码」，会和投送各走各的。
     */
    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (bridge.snapshot() != null) {
            bridge.setPlaying(playWhenReady)
            return Futures.immediateVoidFuture()
        }
        return super.handleSetPlayWhenReady(playWhenReady)
    }

    /**
     * 只拦「在同一首里拖动」，上下曲仍然交给真播放器。
     *
     * 上下曲走的是 `COMMAND_SEEK_TO_NEXT/PREVIOUS_MEDIA_ITEM`——那必须落到
     * 真播放器的队列上：投送的切歌是靠 `LanCasting` 监听「当前曲目变了」
     * （`startTrackWatch`）触发的，队列不动就永远不切。
     */
    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int,
    ): ListenableFuture<*> {
        if (seekCommand == Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM && bridge.snapshot() != null) {
            bridge.seekTo(positionMs)
            return Futures.immediateVoidFuture()
        }
        return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
    }
}
