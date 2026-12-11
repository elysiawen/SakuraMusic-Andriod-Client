package com.sakura.music.ui.screens.player.nowplaying.common

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Flare
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.LocationCity
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WaterDrop
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sakura.music.data.prefs.NowPlayingStyle
import com.sakura.music.ui.screens.player.nowplaying.NowPlayingActions
import com.sakura.music.ui.screens.player.nowplaying.NowPlayingSkin
import com.sakura.music.ui.screens.player.nowplaying.NowPlayingUiState
import com.sakura.music.ui.screens.player.nowplaying.OutputTarget

/**
 * 「经典」用的黑胶唱片图标。
 *
 * Material 自带的 `Album` 中心是个实心点，看着像靶心；这里按黑胶的实物画：
 * 外圈 + 内圈两道光环，中心是空的轴孔（内外圈粗细、比例照着截图取）。
 */
private val RecordIcon: ImageVector = ImageVector.Builder(
    name = "SakuraRecord",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).addPath(
    // 四个同心圆走 even-odd：10→8.2 是外圈，4.6→2.9 是内圈，中心留下轴孔。
    pathData = PathParser()
        .parsePathString(listOf(10f, 8.2f, 4.6f, 2.9f).joinToString(" ") { circlePath(it) })
        .toNodes(),
    // 和 Material 图标一样填纯黑：实际颜色由 Icon 的 tint 覆盖。
    fill = SolidColor(Color.Black),
    pathFillType = PathFillType.EvenOdd,
).build()

/** 以 (12, 12) 为圆心、[radius] 为半径的一整圈，两段半圆弧拼成。 */
private fun circlePath(radius: Float): String =
    "M12,${12f - radius} " +
        "a$radius,$radius 0 1,0 0,${radius * 2} " +
        "a$radius,$radius 0 1,0 0,${-radius * 2} Z"

/** 每种播放页样式的小图标，顶栏菜单与设置页共用。 */
val NowPlayingStyle.icon: ImageVector
    get() = when (this) {
        // 经典：黑胶唱片——这张皮肤就是桌面端全屏播放页的复刻，唱片最好认。
        NowPlayingStyle.Classic -> RecordIcon
        NowPlayingStyle.Md3 -> Icons.Rounded.MusicNote
        NowPlayingStyle.Nebbia -> Icons.Rounded.WaterDrop
        NowPlayingStyle.Lumiere -> Icons.Rounded.Flare
        NowPlayingStyle.Machi -> Icons.Rounded.LocationCity
    }

/** 所有播放页样式共用的顶栏左右留白，切换样式时收起箭头不左右跳。 */
val TopBarHorizontalPadding = 16.dp

private val ActionWidth = 48.dp

/** 状态胶囊与右侧按钮之间的间隔；算胶囊最大宽度时必须一起扣掉。 */
private val StatusChipGap = 6.dp

/**
 * 状态胶囊的最小宽度。
 *
 * 只用来算「右侧还能放几枚按钮」——胶囊实际宽度是自适应的（见
 * `chipMaxWidth`），内容短就窄、内容长就宽，不再固定 140dp 硬截断。
 *
 * 100dp 的依据：图标 + 3 个汉字 + 关闭按钮大约这个宽度，再窄就连
 * 「跟随 小文」都显示不全，不如让它吃掉更多空间。
 */
private val StatusChipMin = 100.dp

/**
 * 顶栏无视各样式容器自己的左右留白，始终贴到屏幕上统一的 [TopBarHorizontalPadding]。
 *
 * 外层 Column 常带一整圈 content padding（MD3 24dp、经典 20/34dp 等），顶栏作为它的
 * 第一个子项会被一起推进去。这里把测量宽度补回差值、再平移回去：父容器看到的仍是
 * 原本的可用宽度（不会撑宽布局），而顶栏内容按「屏宽 - 2 * 统一留白」排布。
 * 各样式的正文布局因此完全不用改。
 */
private fun Modifier.alignToTopBarEdge(
    outerHorizontalPadding: Dp,
): Modifier = layout { measurable, constraints ->
    if (!constraints.hasBoundedWidth) {
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    } else {
        val shift = (outerHorizontalPadding - TopBarHorizontalPadding).roundToPx()
        val contentWidth = (constraints.maxWidth + shift * 2).coerceAtLeast(0)
        val placeable = measurable.measure(
            constraints.copy(minWidth = contentWidth, maxWidth = contentWidth),
        )
        layout(constraints.maxWidth, placeable.height) { placeable.place(-shift, 0) }
    }
}

/* 跟右下角玻璃胶囊同一套色：中性深灰打底，强调色只走 App 主题色。 */
private val GlassSurface = Color(0xFF191B1F)
private val GlassStroke = Color.White.copy(alpha = 0.12f)
private val ChipShape = RoundedCornerShape(16.dp)

/**
 * 全屏播放页顶栏。
 *
 * 对应网页端的 `NowPlayingTopActions`：左半边是「收起 + 正在播放」，
 * 右半边收着页面操作。安卓端多出来的跟随 / 电台提示也在这里，
 * 换样式时不必再各自实现一份。
 *
 * 竖屏和横屏的布局现在**完全一致**：状态胶囊固定在收起按钮右侧，页面操作在右侧。
 * 胶囊宽度计入预算，剩下的空间不够就把「一起听」「投屏」依次收进「更多」的
 * 溢出菜单，任何屏宽都不会把按钮挤出屏幕。
 *
 * 顶栏位置由本组件统一负责：调用方只需用 [outerHorizontalPadding] 声明外层容器给
 * 正文加的左右留白，不要再用 modifier 给顶栏单独加水平 padding。
 *
 * @param skin MD3 页用 [NowPlayingSkin.Material]（跟主题色走）；
 *   网页端三套样式用 [NowPlayingSkin.Desktop]（深色玻璃、白字）。
 */
@Composable
fun NowPlayingTopBar(
    state: NowPlayingUiState,
    actions: NowPlayingActions,
    skin: NowPlayingSkin,
    /** 只有带设置面板的网页端效果会传，其它样式不多一个用不上的按钮。 */
    onOpenEffectSettings: (() -> Unit)? = null,
    /** 外层容器（Column 等）已施加的左右留白，用于把顶栏对齐到统一位置。 */
    outerHorizontalPadding: Dp = 0.dp,
    modifier: Modifier = Modifier,
) {
    val desktop = skin == NowPlayingSkin.Desktop
    val tint = if (desktop) {
        Color.White.copy(alpha = 0.86f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val followingName = state.followingName
    val radioLabel = state.radioLabel
    /*
     * 投放状态和「跟随 / 电台」并列，但优先级最高。
     *
     * 投放期间本机是暂停的，页面上一切（进度、播放态、按钮）都指向那台设备。
     * 用户必须能一眼看到「现在不是手机在响」，否则会以为播放器坏了——
     * 这也是为什么它单独占一枚胶囊，而不是并进跟随 / 电台那一枚里。
     */
    val castingText = state.castingText
    /*
     * 「有别的设备在跟着我」。
     *
     * 和 [followingName]（我在跟着别人）是两件相反的事，必须各占一句：
     * - 我在跟随别人 → 声音从对方来，本机是遥控器；
     * - 别人在跟随我 → 声音从我这里来，但我关掉播放 / 拖进度，对方也会跟着动。
     *
     * 后一种状态原来完全没有提示——用户在这台平板上看不到「手机正跟着我」，
     * 关掉播放时另一台也停了，却不知道为什么。对齐桌面端
     * `useOutputHub.ts:339` 的 `followers` 分支。
     */
    val followersText = when (state.followers.size) {
        0 -> null
        1 -> "${state.followers.first().label} 跟随中"
        else -> "${state.followers.size} 台设备跟随中"
    }
    val hasStatus = followingName != null || radioLabel != null ||
        castingText != null || followersText != null

    BoxWithConstraints(
        modifier = modifier
            .alignToTopBarEdge(outerHorizontalPadding)
            .fillMaxWidth()
            .padding(top = 6.dp),
    ) {
        /*
         * 右侧按钮分两档，取舍顺序明确：
         *
         * - **不可省**：样式选择、更多。更多是溢出菜单的唯一入口，
         *   一旦被挤出屏幕，收进它里面的入口就再也找不回来——所以它永远画。
         * - **可省**：一起听、播放设备、效果设置。放不下就一律收进「更多」。
         */
        val effectSlot = if (onOpenEffectSettings != null) 1 else 0
        /** 收起按钮 + 右侧两枚不可省的按钮。 */
        val essentialWidth = ActionWidth * 3
        /*
         * 胶囊实测宽度。
         *
         * 先按最小宽度 [StatusChipMin] 估一帧，量到真值后再重算右侧按钮。
         * 之所以要实测而不是「先假设一个宽度」：胶囊的文案是动态的
         * （`投送到 客厅音箱 · 跟随 卧室平板 中` 会很长），写死一个预算值
         * 要么白白浪费空间、要么算错。
         *
         * 一帧的差异看不出来——首帧本来就在等数据，胶囊宽度也还没定。
         */
        var chipWidthPx by remember { mutableIntStateOf(0) }
        val chipWidth = if (chipWidthPx > 0) {
            with(LocalDensity.current) { chipWidthPx.toDp() }
        } else {
            StatusChipMin
        }
        /*
         * 右侧还剩多少空间。
         *
         * **胶囊优先**：它先占自己需要的宽度，剩下的才轮到「一起听」
         * 「播放设备」「效果设置」。放不下的那几枚收进「更多」，不再反过来
         * 压缩胶囊——用户要的是「胶囊可以顶掉右侧的按钮」。
         *
         * 早先是反过来的：先假设胶囊只占 [StatusChipMin]，把右侧按钮全部
         * 保住，再把胶囊压到剩余宽度。结果胶囊里那句 `跟随 卧室平板 中`
         * 被截成省略号，而右边三枚图标其实可以收起来。
         */
        val room = maxWidth - essentialWidth -
            (if (hasStatus) chipWidth + StatusChipGap else 0.dp)
        val showTogether = room >= ActionWidth
        val showDevices = room >= ActionWidth * 2
        val showEffect = effectSlot == 1 && room >= ActionWidth * 3
        val hasOverflow = !showTogether || !showDevices || (effectSlot == 1 && !showEffect)
        /*
         * 胶囊能长到多宽：只扣掉收起按钮和两枚不可省的按钮。
         *
         * 不再扣「一起听 / 播放设备 / 效果设置」——它们是可以被顶掉的，
         * 由上面的 `room` 决定谁留下。这样胶囊拿到的是**可用空间的上限**，
         * 文案放得下就完整显示。
         */
        val chipMaxWidth = if (hasStatus) {
            (maxWidth - essentialWidth - StatusChipGap).coerceAtLeast(StatusChipMin)
        } else {
            0.dp
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = actions.collapse) {
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = "收起",
                    tint = if (desktop) Color.White.copy(alpha = 0.86f) else MaterialTheme.colorScheme.onSurface,
                )
            }

            /*
             * **状态胶囊统一放在左侧，横竖屏一致。**
             *
             * 原来竖屏用 `PortraitStatusChip` 放左边、横屏用 `TopBarChip` 放右边，
             * 平板横屏时胶囊跑到右边，手机上却在左边——同一个应用、同一个页面，
             * 位置跟着屏幕方向变，用户找不到它。
             *
             * 现在两种方向都用同一枚 [StatusChip]、同一个位置（收起按钮右侧）。
             */
            AnimatedVisibility(
                visible = hasStatus,
                enter = fadeIn() + expandHorizontally(),
                exit = fadeOut() + shrinkHorizontally(),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.onSizeChanged { chipWidthPx = it.width },
                ) {
                    StatusChip(
                        followingName = followingName,
                        radioLabel = radioLabel,
                        castingText = castingText,
                        followersText = followersText,
                        desktop = desktop,
                        maxWidth = chipMaxWidth,
                        /*
                         * 下拉里要列的条目（对齐桌面端 `useOutputHub` 的
                         * `castTargets` + `followers`）。
                         *
                         * 只有一台投送、没有跟随者时**不展开**——胶囊本身
                         * 已经说清楚了，下拉里只有一行、唯一操作点胶囊也能做。
                         * 这是桌面端 `expandable = totalCount > 1` 的判据。
                         */
                        castTargets = state.castTargets,
                        followerTargets = state.followers,
                        onDetachCast = actions.detachCasting,
                        onStopFollower = actions.stopFollower,
                        /*
                         * 全部断开：三类状态各按自己的方式退出，对齐桌面端
                         * `detachAll`。不能只调 `detachCasting(null)`——
                         * 那只会断开投送，跟随关系还留着。
                         */
                        onDetachAll = {
                            actions.detachCasting(null)
                            state.followers.forEach { actions.stopFollower(it.id) }
                            if (followingName != null) actions.stopFollow()
                        },
                        onDismiss = when {
                            // 投放最先退出：它是「声音在哪」的问题，
                            // 跟随 / 电台是「内容从哪来」的问题，先解决出声那件事。
                            castingText != null -> actions.stopCasting
                            followingName != null -> actions.stopFollow
                            /*
                             * 只剩「别人在跟我」时，× 是「请所有跟随者停止」。
                             * 这时本机既没投放也没跟随，按原来的 else 分支会
                             * 误停电台——而电台可能根本没开。
                             */
                            followersText != null && radioLabel == null -> {
                                { state.followers.forEach { actions.stopFollower(it.id) } }
                            }
                            else -> actions.stopRadio
                        },
                    )
                    Spacer(Modifier.width(StatusChipGap))
                }
            }

            Spacer(Modifier.weight(1f))

            // 效果设置跟样式选择是一对，摆在它左边，不混进右边那排页面操作里。
            // 空间不够时它和一起听 / 播放设备一样收进「更多」，绝不挤掉「更多」本身。
            if (showEffect) {
                onOpenEffectSettings?.let { open ->
                    IconButton(onClick = open) {
                        Icon(
                            imageVector = Icons.Rounded.Tune,
                            contentDescription = "效果设置",
                            tint = tint,
                        )
                    }
                }
            }

            StylePicker(
                current = state.style,
                desktop = desktop,
                onPick = actions.setStyle,
            )

            if (showTogether) {
                TogetherButton(state = state, actions = actions, desktop = desktop, tint = tint)
            }
            if (showDevices) {
                DevicesButton(actions = actions, tint = tint)
            }

            /*
             * 「更多」永远最后一个画、永远不被折叠。
             *
             * 它是溢出菜单的唯一入口：被顶出屏幕，收进去的入口就再也点不到。
             * 所以它的位置固定，由其它按钮让位，反过来不成立。
             */
            OverflowMoreButton(
                tint = tint,
                hasOverflow = hasOverflow,
                showTogether = showTogether,
                showDevices = showDevices,
                showEffect = showEffect,
                onOpenEffectSettings = onOpenEffectSettings,
                actions = actions,
            )
        }
    }
}

/**
 * 状态胶囊：投放 / 跟随 / 电台合并成一枚，横竖屏都用它、都在顶栏左侧。
 *
 * 原来横竖屏是两套实现（竖屏 `PortraitStatusChip` 在左、横屏 `TopBarChip`
 * 在右），同一个页面胶囊位置跟着屏幕方向跑，用户找不到它。现在合并成这一枚。
 *
 * ## 下拉（对齐桌面端 `OutputHub.vue` + `useOutputHub.ts`）
 *
 * 桌面端把胶囊做成「状态 + 明细」两层：
 * - 胶囊本体一句话（`summary`）：`投送到 X` / `N 台设备投送中`；
 * - 有多于一个目标时（`expandable = totalCount > 1`）点开下拉，
 *   逐台列出并可单独断开。
 *
 * 安卓端原来是「点 × 一项一项退」，多台时得点好几次，也看不到有哪几台。
 *
 * **触摸屏没有 hover，所以交互改成点按**：
 * - 目标只有 1 个：胶囊右侧是 ×，点一下断开（和原来一样快）；
 * - 目标 ≥ 2 个：右侧变成展开箭头，点一下展开下拉；下拉里每行一个 ×
 *   单独断开，最后一行是「全部断开」。
 *
 * 这样「一下全断」和「逐台断」都在，而且不会误触——单目标时 × 就是全断，
 * 多目标时必须先展开再选，符合触摸屏「先看清再动手」的直觉。
 *
 * @param maxWidth 顶栏实际能给这枚胶囊的宽度（调用方按剩余空间算）。
 *   内容放得下就完整显示，放不下才走省略号。
 */
@Composable
private fun StatusChip(
    followingName: String?,
    radioLabel: String?,
    /** 投放目标的描述；非空时优先显示它。 */
    castingText: String?,
    /** 「N 台设备跟随中」那句；非空表示有别的设备在跟我。 */
    followersText: String?,
    desktop: Boolean,
    maxWidth: Dp,
    /** 投送目标明细（下拉逐台断开用）。 */
    castTargets: List<OutputTarget>,
    /** 跟随本机的设备（下拉里可逐台请它停止）。 */
    followerTargets: List<OutputTarget>,
    /** 断开指定投送设备；传 null 表示全部断开。 */
    onDetachCast: (String?) -> Unit,
    /** 请某台设备停止跟随本机。 */
    onStopFollower: (String) -> Unit,
    /**
     * 全部断开（对齐桌面端 `detachAll`）：投送、跟随本机、本机跟随，
     * 三类各按自己的方式退出。
     *
     * 和 [onDetachCast]`(null)` 的区别：后者只处理投送，前者连跟随关系
     * 一起解掉。桌面端点胶囊本体走的就是这个「全断」语义。
     */
    onDetachAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    /*
     * 胶囊上的一句话，拼接方式照桌面端 `useOutputHub.ts:335` 的 `summary`：
     * 每类状态各自成句，用 ` · ` 连起来。
     *
     * 顺序也一样：投放 → 跟随别人 → 电台。投放排第一是因为它决定
     * 「声音从哪出来」，是用户最先要确认的事。
     *
     * 「我跟随别人」用「跟随 {名字} 中」：把设备名夹在「跟随」和「中」之间，
     * 一眼看出这是个**进行中的状态**，而不是「跟随」这个动作本身。
     *
     * 和「{名字} 跟随中」（名字在前）的区别是语序：名字在句首时，
     * 长设备名会把整句读成「某某设备」+「跟随中」两截；夹在中间则始终是
     * 一句完整的话，和「投送到 X」「N 台设备跟随中」并列时也更顺。
     */
    val text = buildList {
        castingText?.let { add(it) }
        followingName?.let { add("跟随 $it 中") }
        followersText?.let { add(it) }
        radioLabel?.let { add(it) }
    }.joinToString(" · ")
    /*
     * 图标分两种：讲「声音在哪」用 `Cast`，只讲「内容从哪来」用 `Radio`。
     *
     * 投放、跟随别人、别人跟随我——这三种说的都是同一件事：
     * **声音现在在哪台设备上**。所以它们共用一枚 `Cast`，让用户一眼认出
     * 「这枚胶囊讲的是输出路由」，而不是去分辨 `Sync` / `Groups` / `Cast`
     * 三个形状的差别。（早先按状态换图标，实际效果是三个都认不出来，
     * 尤其 `Sync` 会被读成「正在同步」，和「跟随」不是一回事。）
     *
     * **但电台不属于这一类。** 电台是「内容从哪来」——声音仍然从这台手机
     * 出来，没有任何设备被接管。以前它跟着 `Cast` 走，用户看到投放图标
     * 会以为手机把声音投到别的设备上去了。所以「只有电台、没有任何路由
     * 状态」时换成 `Radio`。
     *
     * 两者同时存在（边投送边听电台）仍然用 `Cast`：那时候「声音在哪」比
     * 「内容从哪来」更该被一眼看到，电台那半句文案会照常跟在后面。
     *
     * 状态之间的区别主要还是交给文案（`跟随 X 中` / `2 台设备跟随中` /
     * `投送到 X` / `网易云电台`），文字永远比图标准确。
     */
    val hasRoute = castingText != null || followingName != null || followersText != null
    val icon = if (hasRoute) Icons.Rounded.Cast else Icons.Rounded.Radio
    val foreground = if (desktop) {
        Color.White.copy(alpha = 0.9f)
    } else {
        MaterialTheme.colorScheme.onPrimaryContainer
    }
    /*
     * 可展开的目标数（对齐桌面端 `useOutputHub.ts:353-366` 的 `totalCount`）。
     *
     * **不算电台**：电台是「内容从哪来」，不是「声音在哪」，下拉里没有它的行。
     *
     * **算「我跟随的设备」**：它在下拉里占一行（可单独停止跟随），桌面端同样计入。
     * 但要注意这不等于「有一台设备就展开」——见下面的 `expandable`：
     * 只有一台时一律不展开，胶囊上那句话已经把事说清楚了。
     */
    val totalCount = castTargets.size + followerTargets.size + if (followingName != null) 1 else 0
    /*
     * 只有一台设备时不展开下拉。
     *
     * 一条目标时下拉里就一行，和胶囊上写的是同一句话，展开纯属多余；
     * 那一行唯一的操作（断开）点胶囊本身也能做——只有一台时胶囊右侧是 ×，
     * 一下就是全断。两个以上才需要「先看清是哪几台，再决定断哪台」。
     *
     * 这是桌面端 `expandable = totalCount > 1` 的判据，也符合用户的要求：
     * 「只有一个设备不需要下拉框」。
     */
    val expandable = totalCount > 1
    var open by remember { mutableStateOf(false) }
    /*
     * 目标减到 1 个（断掉其中一台）时自动收起。
     *
     * 对齐桌面端 `watch(expandable, ...)`：不留一个空壳浮在那里。
     */
    LaunchedEffect(expandable) {
        if (!expandable) open = false
    }

    Box {
        Surface(
            shape = ChipShape,
            color = if (desktop) {
                GlassSurface.copy(alpha = 0.82f)
            } else {
                MaterialTheme.colorScheme.primaryContainer
            },
            border = BorderStroke(
                1.dp,
                if (desktop) GlassStroke else MaterialTheme.colorScheme.primary.copy(alpha = 0.35f),
            ),
            /*
             * 只限上限，不限下限：`widthIn(max = ...)` 让 Surface 按内容自适应，
             * 内容短就窄（不留空），内容长才顶到 `maxWidth` 然后由下面的
             * `TextOverflow.Ellipsis` 收尾。
             */
            modifier = Modifier.widthIn(max = maxWidth),
        ) {
            Row(
                modifier = Modifier.height(30.dp).padding(start = 8.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 3.dp, height = 14.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(MaterialTheme.colorScheme.primary),
                )
                Spacer(Modifier.width(6.dp))
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = foreground,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    text = text,
                    fontSize = 11.sp,
                    color = foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(4.dp))
                /*
                 * 右侧那个按钮：可展开时是箭头，不可展开时是 ×。
                 *
                 * 触摸屏没有 hover，所以「展开」和「断开」必须由这一下点击区分：
                 * - 只有一个目标（`expandable == false`）：点 = 直接断开，
                 *   和原来一样快，也不需要为一行内容展开一个下拉；
                 * - 多于一个目标：点 = 展开，让用户先看清有哪几台再决定断哪台。
                 *   这是触摸屏比鼠标更需要的一步——桌面上有 hover 可以边看边点，
                 *   手指按下去就挡住了屏幕。
                 */
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .clickable {
                            if (expandable) open = !open else onDismiss()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (expandable) {
                            if (open) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown
                        } else {
                            Icons.Rounded.Close
                        },
                        contentDescription = when {
                            expandable && open -> "收起输出明细"
                            expandable -> "展开输出明细"
                            else -> "退出当前状态"
                        },
                        tint = foreground.copy(alpha = 0.7f),
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
        }

        /*
         * 输出明细下拉（对齐桌面端 `OutputHub.vue` 的 `output-pop`）。
         *
         * 桌面端分三段：「投送中」「跟随我的设备」「我跟随的设备」。
         * 安卓端原来只有前两段——「我跟随的设备」没列出来，理由是「胶囊上
         * 已经写了「跟随 X 中」。但桌面端把它列出来是有道理的：那一行给的是
         * **针对这台设备的操作**（停止跟随），和胶囊上「断开全部」不是一回事。
         * 现在补齐，三段与桌面端一一对应。
         *
         * 每行右侧是 ×，单独断开那一台；最后一行「全部断开」对应桌面端
         * 点胶囊本体的行为（`detachAll`）。
         */
        DropdownMenu(
            expanded = open && expandable,
            onDismissRequest = { open = false },
        ) {
            if (castTargets.isNotEmpty()) {
                Text(
                    text = "投送中",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
                castTargets.forEach { target ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = target.label,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        onClick = {
                            open = false
                            onDetachCast(target.id)
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.Cast,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                        trailingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "断开这台",
                                modifier = Modifier.size(14.dp),
                            )
                        },
                    )
                }
            }
            if (followerTargets.isNotEmpty()) {
                Text(
                    text = "跟随我的设备",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
                followerTargets.forEach { follower ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = follower.label,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        onClick = {
                            open = false
                            onStopFollower(follower.id)
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.Cast,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                        trailingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "让它停止跟随",
                                modifier = Modifier.size(14.dp),
                            )
                        },
                    )
                }
            }
            /*
             * 「我跟随的设备」：本机正在跟着别人。
             *
             * 桌面端 `OutputHub.vue:305-314` 同样单列一段，行尾是「停止跟随」。
             * 这台设备既是状态也是操作对象，光在胶囊上写一句不够——
             * 用户想单独停掉它时，得有个能点的地方。
             */
            if (followingName != null) {
                Text(
                    text = "我跟随的设备",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
                DropdownMenuItem(
                    text = {
                        Text(
                            text = followingName,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    onClick = {
                        open = false
                        onDismiss()
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Cast,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    trailingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "停止跟随",
                            modifier = Modifier.size(14.dp),
                        )
                    },
                )
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text("全部断开") },
                onClick = {
                    open = false
                    onDetachAll()
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.PowerSettingsNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                },
            )
        }
    }
}

@Composable
private fun TogetherButton(
    state: NowPlayingUiState,
    actions: NowPlayingActions,
    desktop: Boolean,
    tint: Color,
) {
    IconButton(onClick = actions.openTogether) {
        Box(contentAlignment = Alignment.TopEnd) {
            Icon(
                imageVector = Icons.Rounded.Groups,
                contentDescription = "一起听",
                tint = if (state.inRoom) {
                    if (desktop) Color.White else MaterialTheme.colorScheme.primary
                } else {
                    tint
                },
            )
            if (state.inRoom) {
                Box(
                    modifier = Modifier
                        .padding(top = 3.dp, end = 1.dp)
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(
                            if (desktop) Color.White else MaterialTheme.colorScheme.primary
                        ),
                )
            }
        }
    }
}

@Composable
private fun DevicesButton(actions: NowPlayingActions, tint: Color) {
    IconButton(onClick = actions.openDevices) {
        Icon(
            imageVector = Icons.Rounded.Cast,
            contentDescription = "播放到其它设备",
            tint = tint,
        )
    }
}

/**
 * 宽度够时「更多」照旧一键打开歌曲操作面板；放不下时先弹溢出菜单，
 * 把被折叠的页面操作列出来，歌曲操作作为最后一项，不额外多占一个按钮。
 *
 * 这枚按钮**不参与折叠**：它是溢出菜单的唯一入口，被挤出屏幕就等于
 * 把收进去的入口全部弄丢。窄屏下让位的是「一起听」「播放设备」「效果设置」。
 */
@Composable
private fun OverflowMoreButton(
    tint: Color,
    hasOverflow: Boolean,
    showTogether: Boolean,
    showDevices: Boolean,
    showEffect: Boolean,
    onOpenEffectSettings: (() -> Unit)?,
    actions: NowPlayingActions,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { if (hasOverflow) expanded = true else actions.openActions() }) {
            Icon(
                imageVector = Icons.Rounded.MoreVert,
                contentDescription = "更多",
                tint = tint,
            )
        }
        if (hasOverflow) {
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                // 效果设置只在带设置面板的网页端效果里有，折叠时排在最前——
                // 它是当前样式的调参入口，比页面级操作更贴近此刻在做的事。
                if (!showEffect && onOpenEffectSettings != null) {
                    DropdownMenuItem(
                        text = { Text("效果设置") },
                        leadingIcon = { Icon(Icons.Rounded.Tune, contentDescription = null) },
                        onClick = {
                            expanded = false
                            onOpenEffectSettings()
                        },
                    )
                }
                if (!showTogether) {
                    DropdownMenuItem(
                        text = { Text("一起听") },
                        leadingIcon = { Icon(Icons.Rounded.Groups, contentDescription = null) },
                        onClick = {
                            expanded = false
                            actions.openTogether()
                        },
                    )
                }
                if (!showDevices) {
                    DropdownMenuItem(
                        text = { Text("播放到其它设备") },
                        leadingIcon = { Icon(Icons.Rounded.Cast, contentDescription = null) },
                        onClick = {
                            expanded = false
                            actions.openDevices()
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text("歌曲操作…") },
                    leadingIcon = { Icon(Icons.Rounded.MusicNote, contentDescription = null) },
                    onClick = {
                        expanded = false
                        actions.openActions()
                    },
                )
            }
        }
    }
}

/**
 * 样式菜单：与网页端顶栏的 `NowPlayingModePicker` 同一位置、同一职责。
 * 选中即写入偏好，页面切换由宿主统一处理。
 */
@Composable
private fun StylePicker(
    current: NowPlayingStyle,
    desktop: Boolean,
    onPick: (NowPlayingStyle) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                imageVector = current.icon,
                contentDescription = "播放页样式",
                tint = if (desktop) Color.White.copy(alpha = 0.86f) else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            NowPlayingStyle.entries.forEach { style ->
                DropdownMenuItem(
                    text = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = style.icon,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                            Column {
                                Text(style.label, style = MaterialTheme.typography.labelLarge)
                                Text(
                                    text = style.hint,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.weight(1f))
                            if (style == current) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    },
                    onClick = {
                        expanded = false
                        if (style != current) onPick(style)
                    },
                )
            }
        }
    }
}
