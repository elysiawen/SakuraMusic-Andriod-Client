package com.sakura.music.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sakura.music.core.player.AckResult
import com.sakura.music.data.connect.DeviceView
import com.sakura.music.data.model.UnifiedTrack
import com.sakura.music.ui.appContainer
import kotlinx.coroutines.launch

/**
 * 「投送到设备」：把**这一首**交给同账号的另一台设备播放。
 *
 * ## 和「转移播放」不是一回事
 *
 * 设备页那张卡片上的动作是**转移**（`ConnectSync.transferTo`）：整条队列连进度一起
 * 搬过去，本机停下，两边从此是同一份歌单。那是「我要换台设备接着听」。
 *
 * 这里只丢**一首**过去：对方放完就停，本机队列、播放模式、进度全都不动。
 * 用户想的是「这首歌让它在那台设备上放一下」，不是搬家。
 *
 * 本机还是会暂停 —— 两个房间同时出声是最糟的体验；但队列留着，
 * 点一下播放就接着听原来的。
 *
 * ## 只列同账号设备
 *
 * 局域网（DLNA / 妙播）走设备页的局域网栏，这里不做。两条路的语义差得远
 * （账号设备能跟随、能转移队列；局域网设备只能收一个地址），混进同一张列表
 * 用户分不清点下去会发生什么。
 */
@Composable
fun CastTargetSheet(
    track: UnifiedTrack,
    onDismiss: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val container = appContainer()
    val scope = rememberCoroutineScope()
    val devices by container.connectClient.devices.collectAsStateWithLifecycle()
    val selfId = container.connectClient.deviceId

    /**
     * 正在投送的那台。
     *
     * 投送是个往返（发指令 → 等对方补报状态，最多 3.5 秒），期间再点一台会把
     * 两件事叠在一起。整体串行，只允许一件在途。
     */
    var castingTo by remember { mutableStateOf<String?>(null) }

    // 本机不在列表里：投给自己没有意义。
    val targets = remember(devices, selfId) { devices.filter { it.deviceId != selfId } }

    /*
     * 一起听占着席位时不能往外投。
     *
     * 房间的队列和进度由服务端说了算：本机把一首歌丢出去，下一拍房间又会把
     * 播放器拽回房间那一首，两端互相拽。协议层已经拒了（`castTrackTo` 的第一道闸），
     * 但那边只能回一个笼统的「失败」，所以这里先把原因说出来。
     */
    val seatActive = container.roomSync.seatActive

    SheetScaffold(title = "投送到设备", onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 12.dp),
        ) {
            Text(
                text = if (seatActive) {
                    "一起听进行中，播放由房间统一调度，不能把歌投到别的设备。"
                } else {
                    "只把这一首交给它播放，你的队列不动。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 10.dp),
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            if (targets.isEmpty()) {
                /*
                 * 空态：能点进来说明这一行是显示的，那就得说清「为什么没人」，
                 * 而不是给一张空白面板。
                 */
                Text(
                    text = "没有其它在线设备。在另一台设备上登录同一账号，它就会出现在这里。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 14.dp),
                )
                return@Column
            }

            targets.forEach { device ->
                CastTargetRow(
                    device = device,
                    busy = castingTo == device.deviceId,
                    // 有在途请求时整列都点不动：串行是有意为之，见 `castingTo`。
                    enabled = castingTo == null && !seatActive,
                    onClick = {
                        castingTo = device.deviceId
                        scope.launch {
                            val result = container.connectSync.castTrackTo(device.deviceId, track)
                            castingTo = null
                            onMessage(castMessage(device.name, result))
                            // 只有真投出去了才收面板；失败留在原地，用户可以换一台再试。
                            if (result == AckResult.Delivered) onDismiss()
                        }
                    },
                )
            }
        }
    }
}

/** 一行目标设备：图标、名字、它现在在放什么。 */
@Composable
private fun CastTargetRow(
    device: DeviceView,
    /** 这一台正在投送中。 */
    busy: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val state = device.state
    val playing = state?.track

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 图标垫圆底，和「在线设备」那张列表同一套视觉，用户一眼知道是同一批设备。
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.size(38.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = iconFor(device.kind),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        Spacer(Modifier.width(14.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = device.name,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.padding(top = 2.dp))
            Text(
                text = when {
                    busy -> "投送中…"
                    playing == null -> "空闲"
                    state.playing -> "${playing.title} · 正在播放"
                    else -> "${playing.title} · 已暂停"
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (busy) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (busy) {
            Spacer(Modifier.width(10.dp))
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp,
            )
        }
    }
}

/**
 * 投送结果 → 一句人话。
 *
 * 只有 `NoResponse` 需要说「已恢复本机播放」：那是唯一一条先暂停了本机、
 * 又因为没等到确认而回滚的路径（`castTrackTo` 里 `pause()` 在 `Delivered`
 * 分支内）。`Offline` / `Failed` 根本没停过本机，多写一句反而误导。
 */
private fun castMessage(name: String, result: AckResult): String = when (result) {
    AckResult.Delivered -> "已投到「$name」播放"
    AckResult.Offline -> "「$name」已经离线"
    AckResult.NoResponse -> "「$name」没有响应，已恢复本机播放"
    AckResult.Failed -> "投送失败"
}
