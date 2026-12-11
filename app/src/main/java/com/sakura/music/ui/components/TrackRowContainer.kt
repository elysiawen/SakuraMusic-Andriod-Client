package com.sakura.music.ui.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sakura.music.data.model.Platform
import com.sakura.music.data.model.UnifiedTrack
import com.sakura.music.data.remote.friendlyMessage
import com.sakura.music.ui.appContainer
import kotlinx.coroutines.launch

/**
 * 列表里的「一行歌」——把 [TrackRow] 与它背后的一整套动作接起来。
 *
 * 收藏、下一首播放、加入歌单、切换音源全都一样，所有列表页共用这一个入口，
 * 页面只需要说「点了这一首要干什么」。
 *
 * @param onPlay 点整行的行为（一般是把所在列表整段交给播放器）。
 * @param onMessage 需要给用户一句反馈时回调（页面负责弹 snackbar）。
 */
@Composable
fun TrackRowContainer(
    track: UnifiedTrack,
    onPlay: () -> Unit,
    onMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
    index: Int? = null,
    subtitle: String? = null,
    trailingText: String? = null,
    showFavorite: Boolean = true,
    /**
     * 操作菜单里要不要「收藏」这一项。
     *
     * 行内那个爱心已经是一键收藏了，有些列表（比如搜索结果）里菜单再放一条就重复，
     * 所以和 [showFavorite] 分开控制。
     */
    showFavoriteAction: Boolean = true,
    showPlatform: Boolean = true,
    /** 追加到操作菜单里的动作，例如「从歌单移除」。 */
    extraActions: List<SheetAction> = emptyList(),
    /** 收藏状态变化后的回调：收藏列表靠它把取消收藏的那一行拿走。 */
    onFavoriteToggled: ((Boolean) -> Unit)? = null,
) {
    val container = appContainer()
    val scope = rememberCoroutineScope()
    val favorites by container.libraryRepository.favoriteKeys.collectAsStateWithLifecycle()
    val playback by container.playbackCenter.state.collectAsStateWithLifecycle()

    var showActions by remember { mutableStateOf(false) }
    var showAddToPlaylist by remember { mutableStateOf(false) }
    var showCastTargets by remember { mutableStateOf(false) }

    val isFavorite = favorites.contains(track.key)
    val isCurrent = playback.current?.key == track.key
    /*
     * 高亮哪个平台：正在播的那一首看**实际在用的音源**，其余行看主来源（与网页端的
     * activeSourcePlatform 同一套判断）。
     *
     * 正在播、但音源还没解析出来的那一小段，`playback.activePlatform` 是空的 ——
     * 这时退回主来源；否则整行的点会一起变空心，看着像「哪个都不用」。
     * 列出来的是 `track.sources`（见 TrackRow），这里只决定哪个画实心。
     */
    val highlight = (if (isCurrent) playback.activePlatform else null) ?: track.primarySource?.platform

    val toggleFavorite: () -> Unit = {
        scope.launch {
            runCatching { container.libraryRepository.toggleFavorite(track) }
                .onSuccess { favorite ->
                    onMessage(if (favorite) "已收藏" else "已取消收藏")
                    onFavoriteToggled?.invoke(favorite)
                }
                .onFailure { onMessage(it.friendlyMessage()) }
        }
    }

    TrackRow(
        track = track,
        onClick = onPlay,
        modifier = modifier,
        index = index,
        isCurrent = isCurrent,
        isPlaying = isCurrent && playback.isPlaying,
        isFavorite = isFavorite,
        showFavorite = showFavorite,
        activePlatform = highlight,
        showSources = showPlatform,
        subtitle = subtitle,
        trailingText = trailingText,
        onFavoriteClick = if (showFavorite) toggleFavorite else null,
        onMoreClick = { showActions = true },
    )

    if (showActions) {
        TrackActionsSheet(
            track = track,
            isFavorite = isFavorite,
            activePlatform = playback.activePlatform ?: Platform.UNKNOWN,
            onDismiss = { showActions = false },
            onToggleFavorite = if (showFavorite && showFavoriteAction) toggleFavorite else null,
            onAddToPlaylist = { showAddToPlaylist = true },
            // 切换音源只对正在播的那一首有意义。
            onSwitchPlatform = if (isCurrent) {
                { platform ->
                    container.playbackCenter.switchPlatform(platform)
                    onMessage("已切换到 ${platform.label}")
                }
            } else {
                null
            },
            onPlayNext = {
                /*
                 * 房间里没有「插队」这个动作：共享队列的排法由服务端说了算，
                 * 本机插一首进去，下一拍就会被镜像装回房间那一份。所以退化成「加到队尾」。
                 */
                if (container.roomSync.seatActive) {
                    container.roomSync.addTrack(track)
                    onMessage("已加入一起听队列")
                } else {
                    container.playbackCenter.playNext(track)
                    onMessage("已插入下一首播放")
                }
            },
            /*
             * 投送到设备：只交这一首给同账号的另一台设备，本机队列不动。
             *
             * 二级面板由这里持有状态而不是 `TrackActionsSheet` 内部：那张菜单是被
             * `if (showActions)` 控制挂载的，它自己 `onDismiss()` 之后组件就没了，
             * 内部状态跟着一起销毁，二级面板永远弹不出来。
             */
            onCastToDevice = { showCastTargets = true },
            extraActions = extraActions,
        )
    }

    if (showCastTargets) {
        CastTargetSheet(
            track = track,
            onDismiss = { showCastTargets = false },
            onMessage = onMessage,
        )
    }

    if (showAddToPlaylist) {
        AddToPlaylistSheet(
            track = track,
            onMessage = onMessage,
            onDismiss = { showAddToPlaylist = false },
        )
    }
}
