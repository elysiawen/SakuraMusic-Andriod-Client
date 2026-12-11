package com.sakura.music.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Downloading
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sakura.music.data.downloads.DownloadStatus
import com.sakura.music.data.model.Platform
import com.sakura.music.data.model.Quality
import com.sakura.music.data.model.UnifiedTrack
import com.sakura.music.ui.appContainer

/** 底部弹层统一的壳：标题 + 分隔线 + 内容。同模块的其它弹层也用它。 */
@Composable
internal fun SheetScaffold(
    title: String,
    onDismiss: () -> Unit,
    trailing: @Composable (() -> Unit)? = null,
    /** 标题下的滑块（两栏切换用）。不传就没有这一行。 */
    tabs: @Composable (() -> Unit)? = null,
    /**
     * 外层已经有 `ModalBottomSheet` 时传 false：只渲染标题 + 内容，不再套一层。
     *
     * 用它的场景是 [com.sakura.music.ui.components.OutputSheet]——那个面板要把
     * 「在线设备」和「局域网」两栏放进**同一个** sheet 里滑动切换。各自套一层
     * `ModalBottomSheet` 的话，切换只能「关掉一个再弹一个」，用户看到窗口闪一下。
     */
    wrapInSheet: Boolean = true,
    /**
     * 是否画标题行 + 滑块。
     *
     * 外层已经画过时传 false（比如 [com.sakura.music.ui.components.OutputSheet]
     * 把两栏套在同一个壳里，标题和滑块由它统一出）。不传的话会重复一遍。
     */
    showHeader: Boolean = true,
    content: @Composable () -> Unit,
) {
    if (!wrapInSheet) {
        SheetBody(
            title = title,
            trailing = trailing,
            tabs = tabs,
            showHeader = showHeader,
            content = content,
        )
        return
    }
    /*
     * 走 [AdaptiveSheet]：窄屏从底部弹，宽屏（平板 / 横屏）从右侧滑出。
     *
     * 原来这里直接是 `ModalBottomSheet`。宽屏上它很别扭——横屏手机常常只有
     * 400dp 高，底部弹层一展开就吃掉大半个屏幕，上面剩一条缝，列表还得在缝里滚。
     * 宽屏的富余在横向，所以侧边面板才对。
     */
    AdaptiveSheet(onDismiss = onDismiss) {
        SheetBody(
            title = title,
            trailing = trailing,
            tabs = tabs,
            showHeader = showHeader,
            content = content,
        )
    }
}

/**
 * [SheetScaffold] 的内容体：标题行 + 可选滑块 + 分隔线 + 内容。
 *
 * 不再自己加 `navigationBarsPadding`：窄屏由 `ModalBottomSheet` 负责，
 * 宽屏由 `AdaptiveSheet` 的侧边面板负责。两处都加会叠成双份，侧边面板
 * 底部会莫名多出一截空白。
 */
@Composable
internal fun SheetBody(
    title: String,
    trailing: @Composable (() -> Unit)? = null,
    tabs: @Composable (() -> Unit)? = null,
    /**
     * false 时标题文字和滑块都不画（外层已经画过）。
     *
     * **但 `trailing` 照画**——它是「重新扫描」这类功能按钮，不是标题装饰。
     * 曾经跟着一起丢过，结果局域网那栏的刷新按钮凭空消失。
     *
     * 位置固定在 × 的**左边**：用户要求「刷新的按钮放到那个叉号的左边」。
     * 关闭是「离开这个面板」，刷新是「在这个面板里重做一次」，前者在最外侧，
     * 后者挨着它，视觉上也符合「越靠右越接近退出」的惯例。
     */
    showHeader: Boolean = true,
    content: @Composable () -> Unit,
) {
    /*
     * 根容器必须 `fillMaxHeight`。
     *
     * 不填满的话，下面那个 `Box(Modifier.weight(1f))` 拿不到「剩余高度」——
     * `weight` 分配的是父容器高度减去固定子项之后的余量，父容器自己没有确定
     * 高度时余量算不出来，内容就被压到很小甚至 0，底部的「停止全部投放」
     * 直接被截掉（用户实测到的那张截图）。
     *
     * 窄屏底部弹层里父级是 `ModalBottomSheet`，它按内容测量，`fillMaxHeight`
     * 在那种场合等价于「按需撑开」，不会撑爆——内容自己的 `heightIn(max)`
     * 仍然生效。
     */
    Column(modifier = Modifier.fillMaxWidth().fillMaxHeight()) {
        /*
         * 标题行只在 `showHeader = true` 时画。
         *
         * `showHeader = false` 意味着「外层已经有一套标题行了」（`OutputSheet`
         * 把两栏套在同一个壳里），这时连按钮也不能画——否则会出现两行按钮：
         * 上面一行是外层的「刷新 + ×」，下面又冒出一行一模一样的。
         * 用户实测截图里正是这个：标题下面多出一条刷新和叉号。
         *
         * 所以「功能按钮不能跟着丢」这条要由**外层**保证：`OutputSheet` 在
         * 套 `LanSheet` 时得自己把刷新按钮传进它那层 `SheetBody` 的 `trailing`。
         */
        if (showHeader) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 12.dp, top = 8.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                // 刷新在左，关闭在右。
                trailing?.invoke()
                /*
                 * 侧边面板的关闭按钮。
                 *
                 * 长在标题行最右侧而不是浮在面板右上角：浮着会和标题文字抢位置
                 * （长标题会被压短），长在行内则永远有一格是它自己的。
                 *
                 * 窄屏（底部弹层）下 `LocalSheetClose` 是 null——那种形态下滑走
                 * 或点遮罩就关了，再加个 × 是多余的。
                 */
                LocalSheetClose.current?.let { close ->
                    IconButton(onClick = close) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "关闭",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (tabs != null) {
                tabs()
                Spacer(Modifier.height(10.dp))
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        /*
         * 内容区吃掉标题行以下的全部剩余高度。
         *
         * 用 `weight(1f)` 而不是让内容自己 `fillMaxHeight()`：侧边面板的高度是
         * 铺满的（可能 900dp 以上），内容若只按自己的 `heightIn(max = 560.dp)`
         * 排，底部那些「停止全部投放」之类的按钮就被挤出可见区——用户实测到的
         * 那张截图就是按钮露半截、下面看不见。
         *
         * 内容自己仍然可以滚动（`verticalScroll`），这里只是给它一个**明确的
         * 可用高度**，让 `weight` 在它内部也能生效。
         */
        Box(modifier = Modifier.weight(1f)) {
            content()
        }
    }
}

/**
 * 「在线设备 / 局域网」两栏切换滑块。
 *
 * 对齐桌面端 `DevicesView.vue` 的那条 `.tabs`：两栏一次只显示一栏，
 * 拇指滑到选中那一侧。
 *
 * ## 为什么必须分开
 *
 * 这两类设备的语义差得太远：
 *
 * - **在线设备**（跑着 Sakura 的客户端）靠网关 SSE，能跟随、能转队列、能遥控；
 * - **局域网设备**（DLNA / 妙播）是哑渲染器，只能投送，能读的只有播放状态和音量。
 *
 * 并排放在同一屏里，用户会以为局域网电视也能「跟随」。分开之后，
 * 同一个入口仍然只有一处（用户想的是「把声音放到别的设备上」，
 * 不该先分辨对面那台跑没跑 Sakura），但不会混。
 *
 * @param count 该栏的设备数。0 时显示 0，不隐藏——「这一栏是空的」
 *   本身就是信息（说明还没发现设备，而不是这一栏不存在）。
 * @param live 该栏有设备正在播放/投放。切到另一栏时也要能看见，
 *   否则用户会以为投放断了。
 */
@Composable
internal fun OutputTabSlider(
    selected: OutputTab,
    accountCount: Int,
    lanCount: Int,
    accountLive: Boolean,
    lanLive: Boolean,
    onSelect: (OutputTab) -> Unit,
    /** 局域网全部关闭时整条滑块不出现：只留在线设备一栏。 */
    visible: Boolean = true,
) {
    if (!visible) return
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .height(44.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        val half = maxWidth / 2
        val offset by animateDpAsState(
            targetValue = if (selected == OutputTab.Account) 0.dp else half,
            animationSpec = tween(220, easing = FastOutSlowInEasing),
            label = "outputTabThumbOffset",
        )
        // 拇指：半宽减去两侧 3dp 的内缩。
        Box(
            modifier = Modifier
                .offset(x = offset)
                .width(half)
                .fillMaxHeight()
                .padding(3.dp)
                .clip(RoundedCornerShape(19.dp))
                .background(MaterialTheme.colorScheme.primaryContainer),
        )
        Row(modifier = Modifier.fillMaxSize()) {
            OutputTabButton(
                label = "在线设备",
                count = accountCount,
                live = accountLive,
                active = selected == OutputTab.Account,
                onClick = { onSelect(OutputTab.Account) },
                modifier = Modifier.weight(1f),
            )
            OutputTabButton(
                label = "局域网",
                count = lanCount,
                live = lanLive,
                active = selected == OutputTab.Lan,
                onClick = { onSelect(OutputTab.Lan) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** 滑块的两栏。 */
enum class OutputTab { Account, Lan }

@Composable
private fun OutputTabButton(
    label: String,
    count: Int,
    live: Boolean,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(19.dp))
            .clickable(onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (active) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.labelSmall,
            color = if (active) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        /*
         * 「这一栏正在放」的小圆点。
         *
         * 切到另一栏时它还在，用户就不会以为投放断了——这是桌面端
         * `lanCasting` 那个 `tab-live` 的同一个作用。
         */
        if (live) {
            Spacer(Modifier.width(5.dp))
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
            )
        }
    }
}

/** 单选弹层：音质、音源、播放模式都用它。 */
@Composable
fun <T> ChoiceSheet(
    title: String,
    options: List<T>,
    selected: T?,
    optionLabel: (T) -> String,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
    optionSubtitle: ((T) -> String?)? = null,
) {
    SheetScaffold(title = title, onDismiss = onDismiss) {
        // 音质面板每档现在有「体积 · 规格」一行 + 状态一行，7 档在短屏上会顶出弹层：
        // 让选项区可滚动，别把下面几档裁掉。选项少时滚动不会有任何视觉变化。
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            options.forEach { option ->
                val isSelected = option == selected
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            onSelect(option)
                            onDismiss()
                        }
                        .padding(horizontal = 24.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = optionLabel(option),
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (isSelected) MaterialTheme.colorScheme.primary else Color.Unspecified,
                        )
                        optionSubtitle?.invoke(option)?.takeIf { it.isNotBlank() }?.let { subtitle ->
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

/** 播放队列。序号即队列下标——同一首歌可能在队列里出现多次，只能靠下标定位。 */
@Composable
fun QueueSheet(
    tracks: List<UnifiedTrack>,
    currentIndex: Int,
    onPlayAt: (Int) -> Unit,
    onRemoveAt: (Int) -> Unit,
    /**
     * 清空整条队列。给 null 表示**不给清空**——一起听的队列是共享的，
     * 一个人「清空」等于把对方正在听的歌也抹掉，所以那种情况下这个动作不出现。
     */
    onClear: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val listState = rememberLazyListState()
    /*
     * 打开时定位到正在播的那一首，队列很长时才不用自己找。
     *
     * 键用 `Unit`（而不是 `currentIndex`）是**故意的**：这个 sheet 每次打开都是一次新的组合，
     * 只在这里定位一次就够。跟着 `currentIndex` 走的话，在列表里点一首别的歌（或自动切歌、
     * 或删掉前面某首导致下标平移）都会把列表拽上去——刚点的那首被顶到最上面，正在翻的位置就丢了。
     */
    LaunchedEffect(Unit) {
        if (currentIndex >= 0) listState.scrollToItem(currentIndex)
    }

    SheetScaffold(
        title = "播放队列（${tracks.size}）",
        onDismiss = onDismiss,
        trailing = {
            if (tracks.isNotEmpty() && onClear != null) {
                TextButton(onClick = onClear) { Text("清空") }
            }
        },
    ) {
        if (tracks.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "队列是空的",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@SheetScaffold
        }

        QueueList(
            listState = listState,
            tracks = tracks,
            currentIndex = currentIndex,
            onPlayAt = onPlayAt,
            onRemoveAt = onRemoveAt,
        )
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun QueueList(
    listState: LazyListState,
    tracks: List<UnifiedTrack>,
    currentIndex: Int,
    onPlayAt: (Int) -> Unit,
    onRemoveAt: (Int) -> Unit,
) {
    LazyColumn(
        state = listState,
        /*
         * `fillMaxSize()`，不是 `heightIn(max = 460.dp)`。
         *
         * 之前硬编码 460dp 上限，在**竖屏底部弹层**里是对的（那时父级按内容
         * 测量，需要自己封顶）。但横屏走的是右侧面板，`SheetBody` 已经给了
         * `Box(Modifier.weight(1f))`——那里是「铺满剩余高度」，可能 900dp 以上。
         *
         * 子组件再封 460dp，列表只画到一半就停，下面那截被裁掉：用户看到的
         * 「播放队列被截断」就是这个。投放面板当初是同一个毛病，修在
         * `LanSheet`/`DeviceSheet` 里；这次直接修在源头，队列、以及后续任何
         * 走 `SheetBody` 的列表都不会再犯。
         */
        modifier = Modifier.fillMaxSize(),
    ) {
            itemsIndexed(tracks, key = { index, track -> "$index:${track.key}" }) { index, track ->
                val isCurrent = index == currentIndex
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPlayAt(index) }
                        .padding(start = 24.dp, end = 4.dp, top = 11.dp, bottom = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = (index + 1).toString(),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isCurrent) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.width(28.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = track.title.ifBlank { "未知歌曲" },
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (isCurrent) MaterialTheme.colorScheme.primary else Color.Unspecified,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                // 带权重但不撑满：歌名过长时自己截断，别把会员角标挤出这一行
                                // （账户中心昵称那行是同一个写法）。
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (track.vip == true) {
                                Spacer(Modifier.width(6.dp))
                                VipBadge()
                            }
                        }
                        Text(
                            text = track.artistText.ifBlank { "未知歌手" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (isCurrent) {
                        Icon(
                            imageVector = Icons.Rounded.GraphicEq,
                            contentDescription = "正在播放",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(onClick = { onRemoveAt(index) }, modifier = Modifier.size(40.dp)) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "从队列移除",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
    }
}

/**
 * 菜单里的下载一行：未下载 / 下载中 / 已下载三种样子。
 *
 * 单独抽出来是因为它要自己订阅下载中心的状态——菜单本身只是个壳，
 * 不该为了这一行去收集一堆流。
 */
@Composable
private fun DownloadAction(
    track: UnifiedTrack,
    platform: Platform?,
) {
    val container = appContainer()
    val quality by container.settings.quality
        .collectAsStateWithLifecycle(initialValue = Quality.Default)
    val downloads by container.downloadCenter.downloads.collectAsStateWithLifecycle()
    val progress by container.downloadCenter.progress.collectAsStateWithLifecycle()
    // downloads / progress 进 remember 的键：这两个流变了，这一行就要重算。
    val state = remember(downloads, progress, track.key, quality, platform) {
        container.downloadCenter.downloadState(track, quality, platform)
    }
    val center = container.downloadCenter

    when (state.status) {
        DownloadStatus.None -> ActionRow(
            label = "下载到本地",
            icon = Icons.Rounded.Download,
            onClick = { center.start(track, quality, platform) },
        )

        DownloadStatus.Downloading -> ActionRow(
            label = if (state.percent != null) "取消下载（${state.percent}%）" else "取消下载",
            icon = Icons.Rounded.Downloading,
            tint = MaterialTheme.colorScheme.primary,
            onClick = { center.cancel(track, quality, platform) },
        )

        DownloadStatus.Done -> ActionRow(
            label = "已下载 · 删除本地文件",
            icon = Icons.Rounded.Delete,
            tint = MaterialTheme.colorScheme.error,
            onClick = { center.remove(track) },
        )
    }
}

/** 单曲操作菜单里的自定义项。 */
data class SheetAction(
    val label: String,
    val icon: ImageVector,
    val onClick: () -> Unit,
    val destructive: Boolean = false,
)

/**
 * 单曲操作菜单。
 *
 * 歌单详情里会通过 [extraActions] 追加「从歌单移除」，历史页追加「从历史删除」之类，
 * 主菜单本身保持全站一致。
 */
@Composable
fun TrackActionsSheet(
    track: UnifiedTrack,
    isFavorite: Boolean,
    activePlatform: Platform,
    onDismiss: () -> Unit,
    onToggleFavorite: (() -> Unit)? = null,
    onAddToPlaylist: (() -> Unit)? = null,
    onSwitchPlatform: ((Platform) -> Unit)? = null,
    onPlayNext: (() -> Unit)? = null,
    /**
     * 打开「投送到设备」（只交这一首给同账号的另一台设备）。
     *
     * 传 null 或者当前没有别的在线设备时，这一行不出现 —— 一台设备都没登录的时候
     * 摆一个点进去只有空态入口，等于给用户添一次无用的点击。
     */
    onCastToDevice: (() -> Unit)? = null,
    /** 当前音质标签；给了它就会出现「音质」这一行。 */
    qualityLabel: String? = null,
    onPickQuality: (() -> Unit)? = null,
    extraActions: List<SheetAction> = emptyList(),
) {
    /*
     * 有几台「别的」设备在线。
     *
     * 只用来决定「投送到设备」这一行出不出现。读的是连接通道的实时列表，
     * 所以在另一台设备登录 / 登出之后，下次打开菜单就是新的结果。
     *
     * 放在这个组件里而不是让每个调用方各传一个数：这张菜单有十几处入口
     * （列表行、播放页、各处详情页），参数一多每处都要抄一遍同样的三行。
     */
    val container = appContainer()
    val castDevices by container.connectClient.devices.collectAsStateWithLifecycle()
    val castSelfId = container.connectClient.deviceId
    val castTargetCount = remember(castDevices, castSelfId) {
        castDevices.count { it.deviceId != castSelfId }
    }

    SheetScaffold(title = track.title.ifBlank { "未知歌曲" }, onDismiss = onDismiss) {
        /*
         * 外层套滚动：横屏侧边面板的高度是固定的（屏幕高减标题行），这首的
         * 动作行多起来（音质 / 下一首 / 收藏 / 添加 / 歌手 / 专辑 / 更多）
         * 会超出一屏，没有滚动的话最后两行就永远看不见——和「一起听记录」
         * 那张被裁半行的面板是同一类毛病。
         */
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 4.dp),
        ) {
            /*
             * ## 哪些行关菜单、哪些行不关
             *
             * **打开二级面板的三行（音质 / 投送到设备 / 加入歌单）不调 `onDismiss()`**：
             * 一级菜单留在下面，二级叠上来。这是全站统一的层级做法——设备列表
             * 点进设备详情就是这样（`DeviceSheet` 一直挂着，`DeviceControlSheet`
             * 盖上去）。反过来「先关一级再开二级」有三个问题：
             *
             * 1. 一级瞬间消失（`ModalBottomSheet` 的退场动画没机会播），新面板
             *    凭空出现，像换了个页面；
             * 2. `AdaptiveSheet` 的遮罩只由**第一层**画，一级一走遮罩跟着走，
             *    二级就没有背景压暗了（用户实测：「呼出二级菜单之后，旁边那个
             *    压暗的就没了」）；
             * 3. 想从二级退回一级看看别的操作，得重新点开菜单。
             *
             * **即时动作（下一首播放 / 收藏 / 切换音源 / extraActions）仍然先关**：
             * 那些做完就没有「回到菜单继续操作」的必要，留着反而是个挡板。
             *
             * 二级面板自己完成动作后会关掉自己（`ChoiceSheet` 选中即关、
             * `AddToPlaylistSheet` 加入后关），于是自然退回一级。
             */
            if (onPickQuality != null && qualityLabel != null) {
                ActionRow(
                    label = "音质（当前：$qualityLabel）",
                    icon = Icons.Rounded.HighQuality,
                    onClick = onPickQuality,
                )
            }
            if (onPlayNext != null) {
                ActionRow(
                    label = "下一首播放",
                    icon = Icons.Rounded.PlaylistPlay,
                    onClick = { onDismiss(); onPlayNext() },
                )
            }
            /*
             * 投送到设备：紧挨着「下一首播放」，因为两者都是「这首歌往哪儿去」，
             * 和下面那些「改这首歌本身」（收藏 / 加歌单 / 下载）不是一类。
             *
             * 是否出现由「有没有别的在线设备」决定，见参数注释。
             */
            if (onCastToDevice != null && castTargetCount > 0) {
                ActionRow(
                    label = "投送到设备",
                    icon = Icons.Rounded.Cast,
                    onClick = onCastToDevice,
                )
            }
            if (onToggleFavorite != null) {
                ActionRow(
                    label = if (isFavorite) "取消收藏" else "收藏",
                    icon = if (isFavorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    tint = if (isFavorite) MaterialTheme.colorScheme.primary else null,
                    onClick = { onDismiss(); onToggleFavorite() },
                )
            }
            if (onAddToPlaylist != null) {
                ActionRow(
                    label = "加入歌单",
                    icon = Icons.Rounded.PlaylistAdd,
                    onClick = onAddToPlaylist,
                )
            }

            // 下载：按当前音质把整首歌存下来，之后离线也能播。
            DownloadAction(
                track = track,
                platform = activePlatform.takeIf { it.isKnown },
            )

            // 这首歌在多个平台都有实体时才给「切换音源」。
            val sources = remember(track) { track.sources.map { it.platform }.filter { it.isKnown }.distinct() }
            if (onSwitchPlatform != null && sources.size > 1) {
                Spacer(Modifier.height(4.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.padding(horizontal = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SwapHoriz,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(14.dp))
                    Text(
                        text = "切换音源",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        sources.forEach { platform ->
                            PlatformBadge(
                                platform = platform,
                                selected = platform == activePlatform,
                                onClick = { onDismiss(); onSwitchPlatform(platform) },
                            )
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
            }

            extraActions.forEach { action ->
                ActionRow(
                    label = action.label,
                    icon = action.icon,
                    tint = if (action.destructive) MaterialTheme.colorScheme.error else null,
                    onClick = { onDismiss(); action.onClick() },
                )
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
private fun ActionRow(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    tint: Color? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint ?: MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(14.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = tint ?: Color.Unspecified,
        )
    }
}

/** 通用动作弹层：把一串 [SheetAction] 竖着排开。 */
@Composable
fun ActionsSheet(
    title: String,
    actions: List<SheetAction>,
    onDismiss: () -> Unit,
) {
    SheetScaffold(title = title, onDismiss = onDismiss) {
        // 动作条数由调用方决定，横屏侧边面板装不下时要能滚（理由同 `TrackActionSheet`）。
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 4.dp),
        ) {
            actions.forEach { action ->
                ActionRow(
                    label = action.label,
                    icon = action.icon,
                    tint = if (action.destructive) MaterialTheme.colorScheme.error else null,
                    onClick = { onDismiss(); action.onClick() },
                )
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}

/** 确认弹层：删除歌单、清空历史这类不可撤销的操作都过一下它。 */
@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String = "确定",
    dismissLabel: String = "取消",
    destructive: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            TextButton(onClick = { onDismiss(); onConfirm() }) {
                Text(
                    text = confirmLabel,
                    color = if (destructive) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(dismissLabel) }
        },
    )
}
