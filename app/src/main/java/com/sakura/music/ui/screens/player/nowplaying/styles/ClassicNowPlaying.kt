package com.sakura.music.ui.screens.player.nowplaying.styles

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.sakura.music.ui.screens.player.nowplaying.NowPlayingActions
import com.sakura.music.ui.screens.player.nowplaying.NowPlayingSkin
import com.sakura.music.ui.screens.player.nowplaying.NowPlayingUiState
import com.sakura.music.ui.screens.player.nowplaying.common.DesktopCover
import com.sakura.music.ui.screens.player.nowplaying.common.DesktopLyricConfig
import com.sakura.music.ui.screens.player.nowplaying.common.DesktopLyricStage
import com.sakura.music.ui.screens.player.nowplaying.common.DesktopPalette
import com.sakura.music.ui.screens.player.nowplaying.common.DesktopRouteTag
import com.sakura.music.ui.screens.player.nowplaying.common.DesktopSeekBlock
import com.sakura.music.ui.screens.player.nowplaying.common.DesktopTag
import com.sakura.music.ui.screens.player.nowplaying.common.DesktopTransportRow
import com.sakura.music.ui.screens.player.nowplaying.common.NowPlayingTopBar
import com.sakura.music.ui.screens.player.nowplaying.common.materialDesktopPalette

/**
 * 「经典」全屏播放页：桌面端 `ClassicMode.vue` 的像素级复刻。
 *
 * ## 横竖屏两套布局
 *
 * - **横屏**：左封面 + 右歌词 + 底部控制，和桌面端原样一致；
 * - **竖屏**：上封面 + 中歌词 + 下控制，视觉语言（背景、字号、渐变胶囊键）
 *   完全沿用，只是把「左右」改成「上下」。
 *
 * 分叉在函数内部按宽高比判断——宿主（`PlayerScreen`）只管调用这一个入口，
 * 不需要知道方向。
 *
 * ## 为什么竖屏不回落另一套样式
 *
 * 早先这里是「竖屏回落另一套样式」。那是错的：用户选了这个样式，
 * 竖屏却看到另一套视觉（字号、对齐、进度条、按钮全不同），等于样式没生效。
 */
@Composable
fun ClassicNowPlaying(
    state: NowPlayingUiState,
    actions: NowPlayingActions,
    collapseGesture: Modifier,
    modifier: Modifier = Modifier,
) {
    val palette = materialDesktopPalette()
    val scheme = MaterialTheme.colorScheme
    val track = state.track

    BoxWithConstraints(modifier = modifier.background(scheme.background)) {
        val w = maxWidth
        val h = maxHeight

        if (w < h) {
            ClassicNowPlayingPortrait(
                state = state,
                actions = actions,
                palette = palette,
                collapseGesture = collapseGesture,
            )
            return@BoxWithConstraints
        }

        /*
         * 内容区宽度：**最多占屏宽 76%，且不超过 960dp**。
         *
         * 桌面端 `.lyric-stage { max-width: 1180px; margin: 0 auto }`。安卓平板
         * 横屏只有 1164dp 宽，照搬 1180 等于铺满，封面和歌词会贴着两边。
         *
         * 86% 那版实测仍然偏左，用户第二轮反馈「再往中间推一推」，收到 76%。
         */
        val contentWidth = minOf(w * 0.76f, 960.dp)

        /*
         * 左栏宽度：`minmax(240px, 340px)` 取上限，但不超过内容区 32%——
         * 否则封面会把歌词挤没。
         */
        val asideWidth = minOf(320.dp, contentWidth * 0.32f).coerceAtLeast(160.dp)

        /*
         * 封面尺寸：`aspect-ratio: 1`，宽度撑满左栏。
         *
         * 网页端左栏 340px 宽、封面就 340px 见方。但横屏手机高度有限
         * （1080×2400 竖屏转过来只有 1080 高），340dp 会顶到顶栏，所以再按
         * 高度收一道。用户两轮反馈「封面有点太大」：0.46 → 0.40 → 0.36。
         */
        val coverSize = minOf(asideWidth * 0.86f, h * 0.36f)

        val gap = (w * 0.04f).coerceIn(32.dp, 72.dp)
        val outerPad = (w * 0.04f).coerceIn(24.dp, 56.dp)

        ClassicBackdrop(
            cover = track.album.cover,
            palette = palette,
            background = scheme.background,
            modifier = Modifier.fillMaxSize(),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            /*
             * 页内标题栏（`ClassicMode.vue:355-362`）。
             *
             * **不传 `outerHorizontalPadding`**。那个参数会让 `alignToTopBarEdge`
             * 把整条顶栏往左移 `outerPad - 16dp`，好让图标和正文左缘对齐。
             * 但这里的正文是居中限宽的，屏幕上会留出几十 dp 边距，位移量
             * 因此变得很大——实测 1164dp 宽的屏幕上 outerPad = 45dp，顶栏被
             * 推出屏幕左侧，「收起」箭头整个看不见了。
             */
            NowPlayingTopBar(
                state = state,
                actions = actions,
                skin = NowPlayingSkin.Material,
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    modifier = Modifier
                        .width(contentWidth)
                        .fillMaxHeight()
                        .padding(horizontal = outerPad),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ClassicAside(
                        state = state,
                        actions = actions,
                        palette = palette,
                        coverSize = coverSize,
                        collapseGesture = collapseGesture,
                        modifier = Modifier
                            .width(asideWidth)
                            .fillMaxHeight(),
                    )
                    Spacer(Modifier.width(gap))
                    /*
                     * 右侧歌词（`ClassicMode.vue:242-275`）。
                     *
                     * 字号 `clamp(19px, 1.9vw, 27px)`、行距 1.4、当前行缩放
                     * 1.045、距当前行越远越淡（1 / .46 / .30 / .20 / .12）。
                     * 这些都在 `classicLyricConfig()` 里按网页端取值。
                     */
                    DesktopLyricStage(
                        lyrics = state.lyrics,
                        currentIndex = state.lyricIndex,
                        synced = state.lyricSynced,
                        loading = state.lyricLoading,
                        positionMs = state.shownPositionMs,
                        isPlaying = state.isPlaying && !state.isBuffering,
                        wordByWord = state.lyricWordByWord,
                        scrubbing = state.scrubbing,
                        palette = palette,
                        config = classicLyricConfig(
                            activeSize = (w.value * 0.019f).coerceIn(19f, 27f),
                        ),
                        onSeek = actions.seek,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .padding(vertical = 10.dp),
                    )
                }
            }

            /*
             * 底部控制（`ClassicMode.vue:641-649`）。
             *
             * `padding: 0 8vw 22px`——左右各 8vw，底部 22px。进度条限宽
             * 720px（`TransportBar.vue:355`），和按键行同宽居中。
             */
            val controlsModifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth()

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = w * 0.08f,
                        end = w * 0.08f,
                        bottom = 22.dp,
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                /*
                 * 进度条：`is-pill` 外观，6dp 高、品牌渐变填充。
                 *
                 * `TransportBar.vue:319-329` 的 pill 版滑杆：轨道透明，底下铺
                 * 一层 `border-strong`，上面盖一层 accent→accent2 的渐变，
                 * 宽度由 `--fill` 控制。
                 */
                DesktopSeekBlock(
                    positionMs = state.shownPositionMs,
                    durationMs = state.durationMs,
                    palette = palette,
                    onScrub = actions.scrub,
                    onSeek = actions.seek,
                    modifier = controlsModifier,
                    barHeight = 6.dp,
                    activeBarHeight = 6.dp,
                )

                Spacer(Modifier.height(10.dp))

                /*
                 * 按键行：`gap: 12px`，胶囊播放键 54×40、圆角 999。
                 *
                 * 左到右：播放模式、上一首、播放/暂停、下一首、队列。
                 * 网页端末尾是音量（hover 弹层），安卓上音量在系统里，
                 * 这里换成队列——那是触屏上更常用的入口。
                 */
                DesktopTransportRow(
                    isPlaying = state.isPlaying,
                    canSkip = state.canSkip,
                    playMode = state.playMode,
                    showBuffering = state.showBuffering,
                    palette = palette,
                    onPlayMode = actions.cyclePlayMode,
                    onPrevious = actions.previous,
                    onToggle = actions.toggle,
                    onNext = actions.next,
                    onQueue = actions.openQueue,
                    modifier = controlsModifier,
                )
            }
        }
    }
}

/**
 * 经典的**竖屏**版：封面在上、歌词居中、控制在下。
 *
 * 视觉语言和横屏那套完全一致——同一个 [ClassicBackdrop]、同样的字号/颜色/
 * 渐变胶囊播放键，只是把「左封面 + 右歌词」改成「上封面 + 下歌词」。
 */
@Composable
private fun BoxWithConstraintsScope.ClassicNowPlayingPortrait(
    state: NowPlayingUiState,
    actions: NowPlayingActions,
    palette: DesktopPalette,
    collapseGesture: Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val w = maxWidth
    val h = maxHeight

    /*
     * 封面：`min(屏宽的 54%, 屏高的 24%, 280dp)`。
     *
     * 竖屏宽度是最紧的那条边，54% 让封面两侧留出呼吸空间；再用屏高的 24%
     * 封顶——平板竖屏很高，只按宽度算会顶到顶栏。
     *
     * 比原来的 56% / 26% / 300dp 收小一圈：封面和标题占掉的上半部越高，
     * 歌词区就越靠下，当前行也就越偏离页面中心。收 20dp 换回歌词区的
     * 垂直余量，封面看起来并没有变小多少。
     */
    val coverSize = minOf(w * 0.54f, h * 0.24f, 280.dp)

    /** 内容区水平内边距。顶栏不吃这个值——它要贴边。 */
    val contentPad = w * 0.07f

    ClassicBackdrop(
        cover = state.track.album.cover,
        palette = palette,
        background = scheme.background,
        modifier = Modifier.fillMaxSize(),
    )

    /*
     * 水平内边距只给**内容**，不给顶栏。
     *
     * 顶栏的语义就是贴边（它内部自己带 16dp 边距）。之前把内边距加在这个
     * Column 上，「收起」和「更多」被一起挤向中间。
     */
    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        NowPlayingTopBar(
            state = state,
            actions = actions,
            skin = NowPlayingSkin.Material,
        )

        Spacer(Modifier.height(14.dp))

        Box(
            modifier = Modifier
                .size(coverSize)
                .align(Alignment.CenterHorizontally)
                .then(collapseGesture)
                .clickable(onClick = actions.collapse),
        ) {
            DesktopCover(
                cover = state.track.album.cover,
                modifier = Modifier.fillMaxSize(),
            )
        }

        Spacer(Modifier.height(18.dp))

        /* 标题与标签：竖屏下居中，跟居中的封面走。 */
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = contentPad),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = state.track.title.ifBlank { "未知歌曲" },
                fontSize = 26.sp,
                lineHeight = 32.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = (-0.3).sp,
                color = palette.text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = state.subtitle,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                state.sourcePlatform?.let { platform ->
                    DesktopTag(text = platform.label, palette = palette)
                }
                DesktopRouteTag(route = state.route, palette = palette)
                if (state.trial) {
                    DesktopTag(text = "试听片段", palette = palette, accent = scheme.error)
                }
                if (state.inRoom) {
                    DesktopTag(text = "一起听中", palette = palette, accent = scheme.primary)
                }
                IconButton(
                    onClick = actions.toggleFavorite,
                    modifier = Modifier.size(24.dp),
                ) {
                    Icon(
                        imageVector = if (state.isFavorite) {
                            Icons.Filled.Favorite
                        } else {
                            Icons.Outlined.FavoriteBorder
                        },
                        contentDescription = if (state.isFavorite) "取消收藏" else "收藏",
                        tint = if (state.isFavorite) palette.accent else palette.muted,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        /*
         * 歌词区：**装在弹性容器里，自己按内容收缩**。
         *
         * ## 之前为什么会被切
         *
         * 上一版写的是 `heightIn(min = 260.dp, max = h * 0.45f)`。
         * `h` 是**整屏高度**，不是「扣掉顶栏/封面/标题/控制区之后剩多少」。
         * 这台 1097dp 高的机器上：
         *
         * ```
         * 顶栏 56 + 间距 18 + 封面 285 + 间距 24 + 标题区 110  = 493
         * 歌词 max = 1097 * 0.45                                = 493
         * 进度条 30 + 间距 18 + 按键 60 + 底部 28               = 136
         * 合计                                                  = 1122 > 1097
         * ```
         *
         * 超了 25dp，Column 只能压缩：中间的弹性留白先被压成 0，然后歌词
         * 底行直接贴到进度条上、再被遮罩切掉半行——用户截到的
         * 「与你无关泪自行吸收」紧贴进度条就是这个。
         *
         * ## 现在的做法
         *
         * 外层 `Box` 吃 `weight(1f)`，它拿到的**就是扣完其它元素后真实的
         * 剩余高度**，永远不会溢出。歌词组件放在里面、顶部对齐、最多 400dp。
         * 剩余空间大时歌词封顶 400dp、下方自然留白；剩余空间小时歌词跟着
         * 变小，绝不挤压控制区。
         */
        /*
         * 歌词框：**吃满剩余空间**，当前行按锚点落在整页视觉中心附近。
         *
         * 早先这里是 `weight(1f)` 的 Box 里放一个 `heightIn(max = 400.dp)`
         * 的歌词、顶部对齐。两个问题叠在一起：
         *
         * 1. 框只有 400dp、又贴顶，而 `anchorFraction` 是按**框自己**的高度
         *    算的——当前行落在 400dp 框的正中，也就落在页面上部偏下的位置；
         * 2. 框的高度和页面剩余空间无关，换个屏幕比例就跑偏。
         *
         * 现在框吃满剩余高度（不设上限），`anchorFraction` 才有意义：
         * 它直接对应「当前行在剩余空间里的相对位置」。锚点取 0.44 而不是
         * 0.5——封面和标题占掉页面上半部，歌词区本身偏下，锚点略上移
         * 才能让当前行落在整页的视觉中心，而不是歌词区自己的中心。
         */
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = contentPad),
            contentAlignment = Alignment.Center,
        ) {
            DesktopLyricStage(
                lyrics = state.lyrics,
                currentIndex = state.lyricIndex,
                synced = state.lyricSynced,
                loading = state.lyricLoading,
                positionMs = state.shownPositionMs,
                isPlaying = state.isPlaying && !state.isBuffering,
                wordByWord = state.lyricWordByWord,
                scrubbing = state.scrubbing,
                palette = palette,
                config = classicLyricConfig(
                    activeSize = (w.value * 0.052f).coerceIn(19f, 26f),
                ).copy(
                    textAlign = TextAlign.Center,
                    horizontalPadding = 0.dp,
                    lineVerticalPadding = 13.dp,
                    /*
                     * 竖屏的衰减曲线要比桌面端**平缓得多**。
                     *
                     * 桌面端 `ClassicMode.vue:64-73` 是 1 / .46 / .30 / .20 / .12，
                     * 那套配深色底（`--bg` 近黑）：0.12 的白字在黑底上仍是
                     * 可读的暗灰。我们的背景是封面模糊出来的浅色，0.12 的
                     * 深灰落在上面和底色几乎同亮度——用户看到的「一段空白」
                     * 就是这些还在、但淡到看不见的歌词行。
                     */
                    distanceAlpha = listOf(1f, 0.62f, 0.48f, 0.38f, 0.30f),
                    /*
                     * 锚点略高于正中。
                     *
                     * 歌词区从封面和标题之下才开始（约占页面 42% 起），
                     * 所以「框内居中」等于「页面偏下」。实测三档：
                     *
                     * | anchorFraction | 当前行在页面的位置 |
                     * |---|---|
                     * | 0.50 | 68% |
                     * | 0.44 | 63% |
                     * | 0.26 | 55% |
                     *
                     * 0.50 / 0.44 偏下，0.26 又偏上——用户两次都指出来了。
                     * 0.36 落在约 59%，是这中间的平衡点：当前行略低于视觉
                     * 中心，上方留两三行上下文，下方留出后续歌词的空间。
                     */
                    anchorFraction = 0.36f,
                    /* 遮罩收窄到最外侧 6%：7% 在矮视口里还不到半行，会切字。 */
                    maskStops = listOf(
                        0.0f to 0.0f,
                        0.06f to 1.0f,
                        0.94f to 1.0f,
                        1.0f to 0.0f,
                    ),
                ),
                onSeek = actions.seek,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        /*
         * 歌词与进度条之间的固定间隙。
         *
         * `Box(weight(1f))` 负责「不溢出」，这段负责「不贴边」——缺一不可：
         * 只靠 weight 的话，剩余空间刚好用满时歌词底行还是紧挨着进度条。
         */
        Spacer(Modifier.height(20.dp))

        /*
         * 进度条：**两端顶满**，时间沉到下面。
         *
         * 轨道独占一整行、时间落到下方左右两端：轨道长度多出两侧文字加
         * 间距的宽度（约 90dp），拖动精度更好；而且轨道两个端点与下方
         * 按键行的左右边缘对齐，整块控制区轮廓齐整。
         *
         * 粗细 8dp（拖动 11dp）——触屏上 4~6dp 的轨道手指容易滑出去。
         */
        DesktopSeekBlock(
            positionMs = state.shownPositionMs,
            durationMs = state.durationMs,
            palette = palette,
            onScrub = actions.scrub,
            onSeek = actions.seek,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = contentPad),
            barHeight = 8.dp,
            activeBarHeight = 11.dp,
            labelsBelow = true,
        )

        Spacer(Modifier.height(18.dp))

        /*
         * 按键行：五个键**均匀铺满整行**。
         *
         * `spread = true` 让每个键占一个等宽槽位、分到整行两端，第一个和
         * 最后一个的圆心正好压在进度条的两个端点上——参考图里「五个图标
         * 自然铺满一排」的做法，但图标、颜色、胶囊播放键全是我们自己的。
         *
         * 尺寸定在侧键 60、跳曲 58、胶囊 88×60，图标 34/30。
         * 68dp 那版试过，太大——图标撑满槽位、五个键连成一片，比原版还难看。
         * 60dp 放进 106dp 的槽位，左右各留 23dp，「排得匀但不挤」。
         */
        DesktopTransportRow(
            isPlaying = state.isPlaying,
            canSkip = state.canSkip,
            playMode = state.playMode,
            showBuffering = state.showBuffering,
            palette = palette,
            onPlayMode = actions.cyclePlayMode,
            onPrevious = actions.previous,
            onToggle = actions.toggle,
            onNext = actions.next,
            onQueue = actions.openQueue,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = contentPad),
            sideButtonSize = 60.dp,
            skipButtonSize = 58.dp,
            skipIconSize = 34.dp,
            playButtonWidth = 88.dp,
            playButtonHeight = 60.dp,
            playIconSize = 30.dp,
            spread = true,
        )

        Spacer(Modifier.height(28.dp))
    }
}

/* ------------------------------ 局部组件 ------------------------------ */

/**
 * 氛围背景，四层叠加，逐层对应 `ClassicMode.vue:315-347`。
 *
 * ```
 * 1. 底色 var(--bg)
 * 2. .lyric-backdrop  封面图，blur(64px) saturate(1.6)，opacity .5，inset -14%
 * 3. .lyric-scrim     两团 radial：accent 24% @16%/4%，accent-2 16% @92%/96%
 * 4. .lyric-scrim     竖向 linear：bg 78% → 90%(55%) → 96%
 * ```
 *
 * ## 为什么封面要放大
 *
 * 模糊会把边缘往外「吃」，直接铺满时四边会出现一圈半透明的暗边（采样到
 * 容器外的透明像素）。网页端用 `inset: -14%` + `scale(1.18)` 把这条边推出
 * 可视区，这里用 `graphicsLayer` 缩放达到同样效果。
 *
 * ## 为什么叠两层模糊
 *
 * 网页端 `saturate(1.6)` 提高饱和度，Compose 的 `blur` 没有对应参数。
 * 叠第二层同一张图（更大 alpha、更大模糊）能把颜色「压」回来：
 * 第一层给出形状，第二层补上饱和度。少了这层，模糊后的封面色偏灰，
 * 整页看着还是发白。
 *
 * ## blur 为什么是 24dp
 *
 * 网页端 `blur(64px)`。桌面窗口是 1x，64px 就是 64dp；但那是配 340px
 * 见方封面、1200+ 宽窗口的。安卓平板 440dpi 下 1dp = 2.75px，64dp = 176px，
 * 糊得比桌面端重得多，颜色散成一片灰白。实测 24dp 才和桌面端观感对得上。
 */
@Composable
private fun ClassicBackdrop(
    cover: String?,
    palette: DesktopPalette,
    background: Color,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier) {
        // 1. 底色。
        Box(Modifier.fillMaxSize().background(background))

        // 2. 封面模糊图 + 补饱和度的一层。
        if (!cover.isNullOrBlank()) {
            AsyncImage(
                model = cover,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alpha = 0.5f,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = 1.18f
                        scaleY = 1.18f
                    }
                    .blur(24.dp, edgeTreatment = BlurredEdgeTreatment.Unbounded),
            )
            AsyncImage(
                model = cover,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alpha = 0.28f,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = 1.24f
                        scaleY = 1.24f
                    }
                    .blur(52.dp, edgeTreatment = BlurredEdgeTreatment.Unbounded),
            )
        }

        /*
         * 3 + 4. 光晕与底色渐隐。
         *
         * 网页端这两层在**同一个元素**上（`background` 里三个渐变按顺序叠加），
         * 后面的画在上面。这里用一次 Canvas 按同样顺序画，避免拆成多层后
         * 顺序搞错——早先就是光晕画完被渐变压掉了，整页一片白。
         */
        Canvas(Modifier.fillMaxSize()) {
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(palette.accent.copy(alpha = 0.24f), Color.Transparent),
                    center = Offset(size.width * 0.16f, size.height * 0.04f),
                    radius = size.maxDimension * 0.64f,
                ),
            )
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(palette.accent2.copy(alpha = 0.16f), Color.Transparent),
                    center = Offset(size.width * 0.92f, size.height * 0.96f),
                    radius = size.maxDimension * 0.62f,
                ),
            )
            /*
             * 竖向渐隐。**必须是「半透明 → 更不透明」**：顶部只盖 70%，
             * 让封面色和光晕透出来；底部盖到 96%，收成底色。
             * 写成从 0 开始整页一片糊，从 1 开始上面两层白画。
             */
            drawRect(
                brush = Brush.verticalGradient(
                    0.0f to background.copy(alpha = 0.70f),
                    0.55f to background.copy(alpha = 0.86f),
                    1.0f to background.copy(alpha = 0.96f),
                ),
            )
        }
    }
}

/**
 * 横屏左栏：封面、标题、标签。
 *
 * 对应 `ClassicMode.vue:230-240` 的 `.lyric-aside`：封面在上、标题居中在
 * 封面下方、标签一行。整栏垂直居中（父 `Row` 的 `CenterVertically`）。
 */
@Composable
private fun ClassicAside(
    state: NowPlayingUiState,
    actions: NowPlayingActions,
    palette: DesktopPalette,
    coverSize: Dp,
    collapseGesture: Modifier,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(coverSize)
                .then(collapseGesture)
                .clickable(onClick = actions.collapse),
        ) {
            DesktopCover(
                cover = state.track.album.cover,
                modifier = Modifier.fillMaxSize(),
            )
        }

        Spacer(Modifier.height(18.dp))

        /*
         * 标题：**整行宽、不带收藏键**。
         *
         * 收藏键原本在这个 Row 里，占掉 36dp，长标题会被挤成两行。
         * 挪到下面的标签行之后，标题可以独占整行。
         */
        Text(
            text = state.track.title.ifBlank { "未知歌曲" },
            fontSize = 30.sp,
            lineHeight = 37.5.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = (-0.3).sp,
            color = palette.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(6.dp))

        Text(
            text = state.subtitle,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = palette.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(14.dp))

        Row(
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            state.sourcePlatform?.let { platform ->
                DesktopTag(text = platform.label, palette = palette)
            }
            DesktopRouteTag(route = state.route, palette = palette)
            if (state.trial) {
                DesktopTag(text = "试听片段", palette = palette, accent = scheme.error)
            }
            if (state.inRoom) {
                DesktopTag(text = "一起听中", palette = palette, accent = scheme.primary)
            }
            IconButton(
                onClick = actions.toggleFavorite,
                modifier = Modifier.size(24.dp),
            ) {
                Icon(
                    imageVector = if (state.isFavorite) {
                        Icons.Filled.Favorite
                    } else {
                        Icons.Outlined.FavoriteBorder
                    },
                    contentDescription = if (state.isFavorite) "取消收藏" else "收藏",
                    tint = if (state.isFavorite) palette.accent else palette.muted,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/**
 * 歌词参数，逐条对应 `ClassicMode.vue` 的 CSS。
 *
 * - 字号 `clamp(19px, 1.9vw, 27px)`（`:561`）；
 * - 字重 700（网页端 `font-weight: 700`）；
 * - 行距 1.4（`:564`）；
 * - 当前行缩放 1.045（`:592`）；
 * - 距离衰减 1 / .46 / .30 / .20 / .12（`:64-73`）；
 * - 翻译行 `0.58em`（`:582-588`）；
 * - 当前行落在视口 36%（`:122`）。
 */
private fun classicLyricConfig(activeSize: Float): DesktopLyricConfig = DesktopLyricConfig(
    activeSize = activeSize.sp,
    idleSize = activeSize.sp,
    activeWeight = FontWeight.Bold,
    idleWeight = FontWeight.Bold,
    textAlign = TextAlign.Start,
    horizontalPadding = 4.dp,
    distanceAlpha = listOf(1f, 0.46f, 0.30f, 0.20f, 0.12f),
    activeScale = 1.045f,
    // 网页端 `.lyric-line.is-active .lyric-text { text-shadow: 0 0 26px accent 40% }`。
    glow = true,
    translationSize = (activeSize * 0.58f).sp,
    translationAlpha = 0.72f,
    anchorFraction = 0.36f,
)
