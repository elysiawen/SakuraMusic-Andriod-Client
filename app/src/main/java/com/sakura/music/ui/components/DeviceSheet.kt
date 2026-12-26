package com.sakura.music.ui.components

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Web
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sakura.music.data.connect.DeviceState
import com.sakura.music.data.connect.DeviceView
import com.sakura.music.ui.appContainer
import com.sakura.music.ui.util.formatDuration
import kotlinx.coroutines.delay

/**
 * 设备列表：同一账号下**当前在线**的设备（离线的不在 `devices` 里）。
 *
 * 这一层只负责「看」——谁在线、哪台在放什么。要动它就点进去，控制都在
 * [DeviceControlSheet] 里，免得列表本身挂满按钮、每行都挤成一团。
 *
 * `wrapInSheet = false` 时只渲染内容，由 [OutputSheet] 统一套一层
 * `ModalBottomSheet`——这样两栏切换是同一个窗口里滑过去，不会闪。
 */
@Composable
fun DeviceSheet(
    onDismiss: () -> Unit,
    onMessage: (String) -> Unit,
    /**
     * 打开「局域网投放」面板（DLNA / 小米妙播）。
     *
     * 两块能力并排放在同一处入口：用户想的是「把声音放到别的设备上」，
     * 不该先分辨对面那台跑没跑 Sakura。
     */
    onOpenLan: (() -> Unit)? = null,
    wrapInSheet: Boolean = true,
) {
    val container = appContainer()
    val connected by container.connectClient.connected.collectAsStateWithLifecycle()
    val devices by container.connectClient.devices.collectAsStateWithLifecycle()
    val selfId = container.connectClient.deviceId
    /*
     * 一起听期间「哪台在放房间的歌」。标出来的用处：它是唯一只读的设备，
     * 也是唯一不该出现「让声音切到这台」的设备——用户点进去之前就该知道。
     */
    val room by container.roomSync.room.collectAsStateWithLifecycle()
    val roomSeatId = room?.let { container.roomSync.myAccountMember()?.deviceId }

    var controlTarget by remember { mutableStateOf<String?>(null) }

    // 各设备的进度每秒重算一次：对方在播时它会自己走。
    var now by remember { mutableLongStateOf(container.connectClient.serverTimeNow) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = container.connectClient.serverTimeNow
        }
    }

    SheetScaffold(
        title = "在线设备",
        onDismiss = onDismiss,
        wrapInSheet = wrapInSheet,
        /*
         * 被外层套住时（`wrapInSheet = false`）标题和滑块都由外层画，
         * 这里只出内容——否则「在线设备」会重复两遍。
         *
         * 独立使用（`wrapInSheet = true`）时照常画自己的标题和滑块。
         */
        showHeader = wrapInSheet,
        tabs = {
            /*
             * 两栏滑块。和桌面端 `DevicesView.vue` 的 `.tabs` 一致：
             * 账号设备与局域网设备语义不同（前者能跟随、能转队列，后者只能投送），
             * 并排会让人以为局域网电视也能「跟随」，所以一次只显示一栏。
             *
             * 局域网两个协议都没开时整条滑块不出现——否则用户切过去会看到一片空白，
             * 以为页面坏了。`onOpenLan == null` 就是这个信号。
             */
            OutputTabSlider(
                selected = OutputTab.Account,
                accountCount = devices.count { it.deviceId != selfId } + 1,
                lanCount = 0,
                accountLive = devices.any { it.state?.playing == true },
                lanLive = false,
                onSelect = { tab ->
                    if (tab == OutputTab.Lan) onOpenLan?.invoke()
                },
                visible = onOpenLan != null,
            )
        },
    ) {
        /*
         * 高度策略分两种，和 `LanSheet` 保持一致：
         *
         * - **独立弹层**（`wrapInSheet = true`，底部弹出）：`heightIn(max = 560.dp)`
         *   压住高度，设备一多也不顶到屏幕顶上去。
         * - **被侧边面板套住**（`wrapInSheet = false`）：面板高度铺满，这里
         *   要 `fillMaxSize` 吃掉 `SheetBody` 留出来的整块区域，否则内容被
         *   压扁、底部设备看不见也滚不到。
         *
         * 两种都保留滚动。
         */
        val scrollState = rememberScrollState()
        val listModifier = if (wrapInSheet) {
            Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(scrollState)
        } else {
            Modifier.fillMaxSize().verticalScroll(scrollState)
        }
        Column(
            modifier = listModifier.padding(bottom = 12.dp),
        ) {
            val hint = when {
                !connected -> "还没连上。登录后会自动连接，稍等片刻再打开这里。"
                devices.none { it.deviceId != selfId } ->
                    "只有这一台在线。在另一台设备上登录同一账号，它就会出现在这里。"

                else -> null
            }

            if (hint != null) {
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                )
            }

            // 本机永远置顶。
            val ordered = devices.sortedBy { if (it.deviceId == selfId) 0 else 1 }
            ordered.forEach { device ->
                DeviceRow(
                    device = device,
                    isSelf = device.deviceId == selfId,
                    inRoomSeat = device.deviceId == roomSeatId,
                    followsSelf = device.state?.following == selfId,
                    serverNow = now,
                    onClick = { controlTarget = device.deviceId },
                )
            }

            /*
             * 局域网投放的入口。
             *
             * 与上面那些设备是两套东西：上面是**跑着 Sakura 的客户端**（靠网关同步、
             * 能跟随、能转移队列），下面这些是局域网里的哑渲染器（电视、音箱、妙播设备），
             * 网关根本不知道它们存在。并排放在同一处入口是因为用户想的是
             * 「把声音放到别的设备上」，不该先分辨对面那台跑没跑 Sakura。
             *
             * 现在改成**顶部滑块**（和桌面端一致），不再用底部那一行跳转：
             * 底部入口在设备多的时候会被推到看不见的地方，而滑块一直在标题下面。
             */
        }
    }

    controlTarget?.let { deviceId ->
        DeviceControlSheet(
            deviceId = deviceId,
            onDismiss = { controlTarget = null },
            onMessage = onMessage,
        )
    }
}

/** 一行设备：图标、名字、它在放什么。 */
@Composable
private fun DeviceRow(
    device: DeviceView,
    isSelf: Boolean,
    /** 这台设备正在放一起听的歌（房间的席位在它身上）。 */
    inRoomSeat: Boolean,
    /** 这台设备正在跟随本机（靠它上报的 `following` 判断）。 */
    followsSelf: Boolean,
    serverNow: Long,
    onClick: () -> Unit,
) {
    val state = device.state
    val track = state?.track

    val subtitle = when {
        state == null || track == null -> "空闲"
        else -> listOf(
            track.artists.takeIf { it.isNotBlank() }.orEmpty(),
            formatDuration((livePositionSeconds(state, serverNow) * 1000).toLong()),
        ).filter { it.isNotBlank() }.joinToString(" · ")
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 图标垫一层圆底：三种设备一眼可辨，列表也有了纵向的节奏；
        // 本机的图标染成主色，省得在几台设备里找自己。
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.size(38.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = iconFor(device.kind),
                    contentDescription = null,
                    tint = if (isSelf) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        Spacer(Modifier.width(14.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = when {
                    isSelf && inRoomSeat -> "${device.name}（本机 · 一起听）"
                    isSelf -> "${device.name}（本机）"
                    // 「谁跟着谁」得让被跟随的一方能确认：光看都在放同一首歌，
                    // 分不清是跟着走还是各放各的。
                    inRoomSeat -> "${device.name}（一起听）"
                    followsSelf -> "${device.name}（正在跟随本机）"
                    else -> device.name
                },
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.padding(top = 2.dp))
            Text(
                text = if (track == null) subtitle else "${track.title} · $subtitle",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (state?.playing == true) {
            Spacer(Modifier.width(10.dp))
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                Icon(
                    imageVector = Icons.Rounded.GraphicEq,
                    contentDescription = "正在播放",
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(6.dp).size(14.dp),
                )
            }
        }
    }
}

/**
 * 协议里 kind 按系统分 android / windows / macos / linux / web，其余（含 unknown）按网页端图标兜底。
 *
 * 三类设备在列表里并排出现，图标挑各自最有辨识度的形象——
 * 安卓机器人、Windows 那扇窗、macOS / Linux 显示器、浏览器窗口。
 */
internal fun iconFor(kind: String): ImageVector = when (kind) {
    "android" -> Icons.Rounded.Android
    "windows" -> Icons.Rounded.DesktopWindows
    "macos", "linux" -> Icons.Rounded.Computer
    // web 端是「一个标签页一台设备」，浏览器窗口比地球更贴切。
    else -> Icons.Rounded.Web
}

/**
 * 目标设备**此刻**的进度（秒）。
 *
 * 上报的是「那一刻」的值，播放中要往前推；并且**必须掐上界**——没有周期上报之后，
 * 上一次上报可能已经过去很久，播完那一刻位置会越过曲长，看着像在放一首已经结束的歌。
 *
 * 时间基准用服务端时间（`positionAt` 也是服务端盖的）：两台机器的时钟差多少，
 * 推算就整体偏多少，而且永远不会自愈。
 */
internal fun livePositionSeconds(state: DeviceState, serverNow: Long): Double {
    val advanced = if (state.playing) {
        val elapsed = (serverNow - (state.positionAt ?: serverNow)) / 1000.0
        state.position + elapsed
    } else {
        state.position
    }
    val clamped = if (state.duration > 0) advanced.coerceAtMost(state.duration) else advanced
    return clamped.coerceAtLeast(0.0)
}
