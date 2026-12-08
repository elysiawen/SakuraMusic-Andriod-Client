package com.sakura.music.ui.screens.player.nowplaying.common

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sakura.music.data.prefs.PlayMode
import com.sakura.music.ui.screens.player.nowplaying.NowPlayingActions
import com.sakura.music.ui.screens.player.nowplaying.NowPlayingUiState
import com.sakura.music.ui.util.formatDuration

/**
 * 网页端三套样式共用的一套颜色。
 *
 * 网页端把这些写在 CSS 变量里（`--accent` / `--text-primary` / `--border-strong`…），
 * Compose 里用一个数据类在样式入口处现算，子组件只认字段名。
 */
data class DesktopPalette(
    val accent: Color,
    val accent2: Color,
    val onAccent: Color,
    val text: Color,
    val muted: Color,
    val border: Color,
    val surface: Color,
    val surfaceStrong: Color,
    val isDark: Boolean,
)

/** 经典模式：跟着 App 的明暗主题走，和网页端一样不锁死深色。 */
@Composable
fun materialDesktopPalette(): DesktopPalette {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.background.luminance() < 0.5f
    return DesktopPalette(
        accent = scheme.primary,
        accent2 = scheme.secondary,
        onAccent = scheme.onPrimary,
        text = scheme.onBackground,
        muted = scheme.onSurfaceVariant,
        border = scheme.outlineVariant,
        surface = scheme.surfaceContainerLow.copy(alpha = if (dark) 0.72f else 0.82f),
        surfaceStrong = scheme.surface.copy(alpha = 0.92f),
        isDark = dark,
    )
}

/** 雾窗：雨夜车窗，固定深色，青色偏冷一点。 */
@Composable
fun nebbiaDesktopPalette(): DesktopPalette {
    val scheme = MaterialTheme.colorScheme
    return DesktopPalette(
        accent = scheme.primary,
        accent2 = scheme.secondary,
        onAccent = scheme.onPrimary,
        text = Color(0xFFE9EEF4),
        muted = Color(0xFFB7C0CB).copy(alpha = 0.62f),
        border = Color.White.copy(alpha = 0.12f),
        surface = Color.White.copy(alpha = 0.06f),
        surfaceStrong = Color(0xFF16161F).copy(alpha = 0.82f),
        isDark = true,
    )
}

/* ------------------------------ 进度 ------------------------------ */

/** MD3 页的进度条：Material 滑块 + 两端时间。 */
@Composable
fun MaterialSeekBlock(
    positionMs: Long,
    durationMs: Long,
    onScrub: (Long) -> Unit,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(0f) }

    val sliderMax = durationMs.toFloat().coerceAtLeast(1f)
    val shown = if (dragging) dragValue.toLong() else positionMs

    Slider(
        value = shown.toFloat().coerceIn(0f, sliderMax),
        onValueChange = {
            dragging = true
            dragValue = it
            onScrub(it.toLong())
        },
        onValueChangeFinished = {
            onSeek(dragValue.toLong())
            dragging = false
        },
        valueRange = 0f..sliderMax,
        enabled = durationMs > 0,
        modifier = modifier.fillMaxWidth(),
        colors = SliderDefaults.colors(),
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = formatDuration(shown),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = formatDuration(durationMs),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 网页端样式的进度条：两段渐变填充、按压缩出一根小圆点。
 *
 * 网页端在 hover 时才把 4px 拉到 6px 并露出 thumb；手机没有 hover，
 * 所以只把「按下 / 拖动」当成同一个态，静息时保持干净的 4px。
 */
@Composable
fun DesktopSeekBlock(
    positionMs: Long,
    durationMs: Long,
    palette: DesktopPalette,
    onScrub: (Long?) -> Unit,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    barHeight: Dp = 4.dp,
    activeBarHeight: Dp = 6.dp,
    labelSize: Boolean = true,
    /**
     * 时间标签放到进度条**下面**，且进度条两端顶满。
     *
     * 默认（false）是桌面端的形态：`时间 —— 进度条 —— 时间` 横排一行，
     * 进度条被两侧文字挤在中间。
     *
     * 竖屏平板/手机上，一行里塞两段时间会把轨道压得很短，拖动精度差；
     * 改成「轨道顶满一整行、时间沉到下面左右两端」之后，轨道长度直接多出
     * 两侧文字加间距的宽度（约 90dp），而且和下方按键行的左右边缘对齐，
     * 整块控制区的轮廓更整齐。
     */
    labelsBelow: Boolean = false,
) {
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(0f) }
    val shown = if (dragging) dragValue.toLong() else positionMs
    val max = durationMs.coerceAtLeast(1L)

    /*
     * 手势块要拿**最新**的回调，不能拿创建 `pointerInput` 时那一版。
     *
     * `pointerInput(max)` 只在 `max` 变化时重建，而宿主传进来的 `onScrub` /
     * `onSeek` 每次重组都是新的闭包，内部绑定着当时的 `casting` 等状态。
     * 直接闭包捕获的话，用户「先拖动、再开始投屏、又拖动」时，松手调到的
     * 还是投屏之前那个 `onSeek`——它以为没在投屏，会顺手把 scrub 位置清掉，
     * 进度条于是弹回设备还没跟上的旧位置。
     *
     * `rememberUpdatedState` 让手势块始终读最新值，重建与否都不影响。
     */
    val currentScrub by rememberUpdatedState(onScrub)
    val currentSeek by rememberUpdatedState(onSeek)

    val height by animateDpAsState(
        targetValue = if (dragging) activeBarHeight else barHeight,
        animationSpec = tween(180),
        label = "seekBarHeight",
    )

    @Composable
    fun Track() {
        val density = LocalDensity.current
        val thumbRadiusPx = with(density) { 6.dp.toPx() }
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(24.dp)
                .pointerInput(max) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        dragging = true
                        fun update(x: Float) {
                            val fraction = (x / size.width.toFloat()).coerceIn(0f, 1f)
                            dragValue = fraction * max
                            currentScrub(dragValue.toLong())
                        }
                        update(down.position.x)
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            update(change.position.x)
                            change.consume()
                        }
                        /*
                         * 松手只上报 seek，**不要在这里顺手 `onScrub(null)`**。
                         *
                         * 拖动中的位置归这个组件管，松手后该显示哪个位置由宿主决定：
                         * 本机 / 房间的 seek 是即时的，宿主会立刻清掉 scrub 位置；
                         * 而投屏（妙播）的 seek 是「重新投送」，设备要 1~4 秒才从新
                         * 位置出声，宿主必须把 scrub 位置留住，等设备追上来再交还。
                         *
                         * 早先这里多调了一次 `onScrub(null)`，把宿主刚设好的目标位置
                         * 无条件清掉，进度条于是退回设备**还没跟上来**的旧位置——
                         * 表现就是「拖到 2:30，松手弹回 0:50，过几秒又跳到 2:30」。
                         * MD3 那条进度条没有这一句，所以它不出这个问题。
                         */
                        currentSeek(dragValue.toLong())
                        dragging = false
                    }
                },
        ) {
            val barH = height.toPx()
            val top = (size.height - barH) / 2f
            val radius = CornerRadius(barH / 2f)
            drawRoundRect(
                color = palette.border,
                topLeft = Offset(0f, top),
                size = Size(size.width, barH),
                cornerRadius = radius,
            )
            val fraction = (shown.toFloat() / max).coerceIn(0f, 1f)
            val filled = size.width * fraction
            if (filled > 0f) {
                drawRoundRect(
                    brush = Brush.horizontalGradient(
                        colors = listOf(palette.accent, palette.accent2),
                        startX = 0f,
                        endX = size.width.coerceAtLeast(1f),
                    ),
                    topLeft = Offset(0f, top),
                    size = Size(filled, barH),
                    cornerRadius = radius,
                )
            }
            if (dragging) {
                drawCircle(
                    color = palette.text,
                    radius = thumbRadiusPx,
                    center = Offset(filled.coerceIn(thumbRadiusPx, size.width - thumbRadiusPx), size.height / 2f),
                )
            }
        }
    }

    if (labelSize && labelsBelow) {
        /*
         * 竖屏形态：轨道顶满，时间沉到下面。
         *
         * 两段时间用 `SpaceBetween` 分居左右，和轨道的两个端点对齐——
         * 一眼能看出「这一整行有多长」。
         */
        Column(modifier = modifier.fillMaxWidth()) {
            Track()
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = formatDuration(shown),
                    fontSize = 11.5.sp,
                    color = palette.muted,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = formatDuration(durationMs),
                    fontSize = 11.5.sp,
                    color = palette.muted,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    } else if (labelSize) {
        Row(
            modifier = modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = formatDuration(shown),
                fontSize = 11.5.sp,
                color = palette.muted,
                fontWeight = FontWeight.Medium,
            )
            Box(Modifier.weight(1f)) { Track() }
            Text(
                text = formatDuration(durationMs),
                fontSize = 11.5.sp,
                color = palette.muted,
                fontWeight = FontWeight.Medium,
            )
        }
    } else {
        Box(modifier = modifier.fillMaxWidth()) { Track() }
    }
}

/* ------------------------------ 传输条 ------------------------------ */

/** MD3 页控制排：两边各一个功能键，中间三个传输键。 */
@Composable
fun MaterialTransportRow(
    isPlaying: Boolean,
    canSkip: Boolean,
    playMode: PlayMode,
    showBuffering: Boolean,
    onPlayMode: () -> Unit,
    onQueue: () -> Unit,
    onPrevious: () -> Unit,
    onToggle: () -> Unit,
    onNext: () -> Unit,
    playButtonSize: Dp = 70.dp,
) {
    val skipSize = playButtonSize * 0.686f
    val iconSize = playButtonSize * 0.486f
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        IconButton(onClick = onPlayMode) {
            Icon(
                imageVector = playMode.icon,
                contentDescription = playMode.label,
                tint = if (playMode == PlayMode.Order) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.primary
                },
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            FilledIconButton(
                onClick = onPrevious,
                enabled = canSkip,
                modifier = Modifier.size(skipSize),
            ) {
                Icon(Icons.Rounded.SkipPrevious, contentDescription = "上一首")
            }

            Spacer(Modifier.width(12.dp))

            FilledIconButton(onClick = onToggle, modifier = Modifier.size(playButtonSize)) {
                if (showBuffering) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(iconSize),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                } else {
                    Icon(
                        imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = if (isPlaying) "暂停" else "播放",
                        modifier = Modifier.size(iconSize),
                    )
                }
            }

            Spacer(Modifier.width(12.dp))

            FilledIconButton(
                onClick = onNext,
                enabled = canSkip,
                modifier = Modifier.size(skipSize),
            ) {
                Icon(Icons.Rounded.SkipNext, contentDescription = "下一首")
            }
        }

        IconButton(onClick = onQueue) {
            Icon(
                imageVector = Icons.Rounded.PlaylistPlay,
                contentDescription = "播放队列",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 网页端样式的控制排：`[循环] [上一首] [播放胶囊] [下一首] [播放队列]`。
 *
 * 队列键直接交给宿主的 `openQueue`（底部弹层 QueueSheet），控制排自己不碰队列数据。
 */
@Composable
fun DesktopTransportRow(
    isPlaying: Boolean,
    canSkip: Boolean,
    playMode: PlayMode,
    showBuffering: Boolean,
    palette: DesktopPalette,
    onPlayMode: () -> Unit,
    onPrevious: () -> Unit,
    onToggle: () -> Unit,
    onNext: () -> Unit,
    onQueue: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * 按键尺寸与间距。
     *
     * 网页端 `TransportBar.vue:199-256`：`gap: 12px`、侧键 38×38、胶囊播放键 54×40。
     * 那是**鼠标**的尺寸——触屏上 38dp 的点击热区偏小（Material 建议 48dp），
     * 而且平板上按钮小得像贴纸。经典那套把这一组整体放大，
     * 默认值保持不变，其它样式不受影响。
     */
    sideButtonSize: Dp = 46.dp,
    skipButtonSize: Dp = 44.dp,
    skipIconSize: Dp = 26.dp,
    playButtonWidth: Dp = 62.dp,
    playButtonHeight: Dp = 42.dp,
    playIconSize: Dp = 20.dp,
    gap: Dp = 14.dp,
    /**
     * 按键行是否**均匀铺满**整行。
     *
     * 默认 false 时用 `spacedBy(gap, Center)`：五个键挤在中间，两侧留大片空白。
     * 那是桌面端的排法——鼠标点击，聚拢一点更顺手。
     *
     * true 时每个键占一个等宽槽位、`SpaceBetween` 分到整行两端，
     * 和上方进度条的两个端点对齐。触屏上按键更分散、更好点，而且
     * 整块控制区的左右轮廓是齐的。
     */
    spread: Boolean = false,
) {
    val iconTint = palette.text.copy(alpha = 0.86f)
    val playSize by animateFloatAsState(
        targetValue = if (showBuffering) 0.92f else 1f,
        animationSpec = tween(240),
        label = "playPulse",
    )


    Box(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (spread) {
                Arrangement.SpaceBetween
            } else {
                Arrangement.spacedBy(gap, Alignment.CenterHorizontally)
            },
        ) {
            TransportSlot(spread) {
            IconButton(onClick = onPlayMode, modifier = Modifier.size(sideButtonSize)) {
                Icon(
                    imageVector = playMode.icon,
                    contentDescription = playMode.label,
                    tint = if (playMode == PlayMode.Order) {
                        iconTint.copy(alpha = 0.55f)
                    } else {
                        palette.accent
                    },
                    modifier = Modifier.size(skipIconSize * 0.77f),
                )
            }
            }

            TransportSlot(spread) {
            IconButton(
                onClick = onPrevious,
                enabled = canSkip,
                modifier = Modifier.size(skipButtonSize),
            ) {
                Icon(
                    imageVector = Icons.Rounded.SkipPrevious,
                    contentDescription = "上一首",
                    tint = iconTint.copy(alpha = if (canSkip) 0.86f else 0.3f),
                    modifier = Modifier.size(skipIconSize),
                )
            }
            }

            TransportSlot(spread) {
            Surface(
                onClick = onToggle,
                shape = RoundedCornerShape(playButtonHeight / 2),
                color = Color.Transparent,
                shadowElevation = 10.dp,
                modifier = Modifier.size(width = playButtonWidth, height = playButtonHeight),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(playButtonHeight),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(Modifier.fillMaxWidth().height(playButtonHeight)) {
                        drawRoundRect(
                            brush = Brush.horizontalGradient(
                                listOf(palette.accent, palette.accent2),
                            ),
                            cornerRadius = CornerRadius(size.height / 2f),
                        )
                    }
                    if (showBuffering) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(playIconSize * 0.9f * playSize),
                            strokeWidth = 2.dp,
                            color = palette.onAccent,
                        )
                    } else {
                        Icon(
                            imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = if (isPlaying) "暂停" else "播放",
                            tint = palette.onAccent,
                            modifier = Modifier.size(playIconSize),
                        )
                    }
                }
            }
            }

            TransportSlot(spread) {
            IconButton(
                onClick = onNext,
                enabled = canSkip,
                modifier = Modifier.size(skipButtonSize),
            ) {
                Icon(
                    imageVector = Icons.Rounded.SkipNext,
                    contentDescription = "下一首",
                    tint = iconTint.copy(alpha = if (canSkip) 0.86f else 0.3f),
                    modifier = Modifier.size(skipIconSize),
                )
            }
            }

            // 播放队列：点开宿主的 QueueSheet 底部弹层。
            TransportSlot(spread) {
            // 和上一首/下一首对齐：PlaylistPlay 本身留白多，给同样的尺寸才不显小。
            IconButton(onClick = onQueue, modifier = Modifier.size(sideButtonSize)) {
                Icon(
                    imageVector = Icons.Rounded.PlaylistPlay,
                    contentDescription = "播放队列",
                    tint = iconTint,
                    modifier = Modifier.size(skipIconSize),
                )
            }
            }
        }
    }
}

/**
 * 传输条里单个按键的槽位。
 *
 * `spread = false`：槽位按内容宽度，`Row` 用 `spacedBy` 把五个键聚在中间
 * （桌面端的鼠标排法）。
 *
 * `spread = true`：槽位 `weight(1f)` 平分整行，配合 `SpaceBetween` 让第一个
 * 贴左、最后一个贴右——圆心正好压在进度条的两个端点上（触屏排法）。
 */
@Composable
private fun RowScope.TransportSlot(
    spread: Boolean,
    content: @Composable () -> Unit,
) {
    if (spread) {
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.Center,
        ) { content() }
    } else {
        Box(contentAlignment = Alignment.Center) { content() }
    }
}
