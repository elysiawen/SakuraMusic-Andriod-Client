package com.sakura.music.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Speaker
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sakura.music.core.lan.LanDevice
import com.sakura.music.core.lan.LanPlayback
import com.sakura.music.core.lan.LanProtocol
import com.sakura.music.ui.appContainer
import com.sakura.music.ui.util.formatDuration
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 松手后音量滑杆继续按住草稿值的时长。
 *
 * 音量下发是异步的（SOAP / RTP 往返 + 设备生效），这段时间里 `GetVolume`
 * 轮询还会返回旧值。按住草稿能避免「抖一下再弹回来」。详见 `LanDeviceRow`
 * 里 `holdUntil` 的说明。
 *
 * 1500ms 的依据：实测 DLNA 的 `SetVolume` → 下一轮 `GetVolume` 最慢约 800ms
 * （电视 RCS 服务慢的时候），妙播还要多等一个 ACK。
 */
private const val VOLUME_HOLD_MS = 1_500L

/**
 * 局域网投放面板：DLNA / 小米妙播 设备列表 + 投放控制。
 *
 * 与 [DeviceSheet]（同账号设备）并排但**互相独立**：那边是跑着 Sakura 的客户端，
 * 靠网关同步、能跟随、能转移队列；这里是局域网里的哑渲染器，网关根本不知道它们存在，
 * 投过去之后只有「放 / 停 / 进度 / 音量」。
 *
 * 两个协议在这张表里混排：用户只关心「有哪些能投的设备」，不关心它走的是 SSDP 还是 mDNS。
 */
@Composable
fun LanSheet(
    onDismiss: () -> Unit,
    onMessage: (String) -> Unit,
    /**
     * 滑块切回「在线设备」那一栏。
     *
     * 传 null 时不显示滑块（比如从别处单独打开这个面板）。
     */
    onOpenAccount: (() -> Unit)? = null,
    /**
     * 外层已经有 `ModalBottomSheet` 时传 false，只渲染内容。
     * 见 [com.sakura.music.ui.components.SheetScaffold] 的 `wrapInSheet`。
     */
    wrapInSheet: Boolean = true,
) {
    val container = appContainer()
    val casting = container.lanCasting
    val scope = rememberCoroutineScope()

    val devices by casting.devices.collectAsStateWithLifecycle()
    val scanning by casting.scanning.collectAsStateWithLifecycle()
    val scanned by casting.scanned.collectAsStateWithLifecycle()
    val error by casting.error.collectAsStateWithLifecycle()
    val activeIds by casting.activeIds.collectAsStateWithLifecycle()
    val lostIds by casting.lostIds.collectAsStateWithLifecycle()
    val nowPlaying by casting.nowPlaying.collectAsStateWithLifecycle()
    val volumes by casting.volumes.collectAsStateWithLifecycle()
    val busy by casting.busy.collectAsStateWithLifecycle()
    val castingIds by casting.casting.collectAsStateWithLifecycle()
    val dlnaEnabled by casting.dlnaEnabled.collectAsStateWithLifecycle()
    val miplayEnabled by casting.miplayEnabled.collectAsStateWithLifecycle()

    var manual by remember { mutableStateOf("") }

    // 进面板扫一次。
    // 关面板时**不**停轮询：投放是「投过去之后手机就不用管了」，一关面板就停轮询
    // 会让电视上的歌放完不再自动切下一首——那才是用户感知到的「坏了」。
    LaunchedEffect(Unit) { casting.ensureScanned() }

    SheetScaffold(
        title = "投放到设备",
        onDismiss = onDismiss,
        wrapInSheet = wrapInSheet,
        // 被外层套住时标题和滑块由外层画，这里只出内容。
        showHeader = wrapInSheet,
        tabs = {
            if (onOpenAccount != null) {
                /*
                 * 在线设备的计数和「正在放」标记要**订阅**，不能直接读 `.value`。
                 *
                 * `.value` 是一次性读取，StateFlow 后续变了不会触发重组，
                 * 滑块的数字就停在打开那一刻（比如另一边刚好开始播放，
                 * 小圆点不会亮）。`collectAsStateWithLifecycle` 才跟得上。
                 */
                val accountDevices by container.connectClient.devices
                    .collectAsStateWithLifecycle()
                val selfId = container.connectClient.deviceId
                OutputTabSlider(
                    selected = OutputTab.Lan,
                    accountCount = accountDevices.count { it.deviceId != selfId } + 1,
                    lanCount = devices.size,
                    accountLive = accountDevices.any { it.state?.playing == true },
                    // 有设备在投放就算「活着」：切回在线设备那栏时也要能看见。
                    lanLive = activeIds.isNotEmpty(),
                    onSelect = { tab ->
                        if (tab == OutputTab.Account) onOpenAccount()
                    },
                )
            }
        },
        trailing = {
            IconButton(
                onClick = { scope.launch { casting.scan() } },
                enabled = !scanning,
            ) {
                if (scanning) {
                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                } else {
                    Icon(Icons.Rounded.Refresh, contentDescription = "重新扫描")
                }
            }
        },
    ) {
        /*
         * 高度策略分两种，别混用：
         *
         * - **独立弹层**（`wrapInSheet = true`，底部弹出）：`heightIn(max = 560.dp)`
         *   把弹层压住，不然设备一多它就顶到屏幕顶上去了。
         * - **被侧边面板套住**（`wrapInSheet = false`）：面板本身高度铺满，
         *   这里要 `weight(1f)` 把标题行以下的剩余空间吃掉，否则内容仍被压在
         *   560dp 里，底部的「停止全部投放」被挤出可见区——用户实测到的那张
         *   截图就是这个：按钮露了半截、下面看不见。
         *
         * `weight` 是 `ColumnScope` 的扩展，只能在 `SheetBody` 的 Column 里用，
         * 所以两种形态写成两个分支而不是一个 `Modifier.then()`。
         *
         * 两种都保留滚动：内容再长也能滚到底。
         */
        val scrollState = rememberScrollState()
        val listModifier = if (wrapInSheet) {
            Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(scrollState)
        } else {
            /*
             * 侧边面板里：铺满 `SheetBody` 留出来的那块高度。
             *
             * 用 `fillMaxSize` 而不是 `weight`——`SheetBody` 已经把这块区域
             * 包在 `Box(weight(1f))` 里了，这里拿到的是有界高度，
             * 再套 `verticalScroll` 就能正常滚到底（包括「停止全部投放」）。
             */
            Modifier.fillMaxSize().verticalScroll(scrollState)
        }
        Column(modifier = listModifier) {
            /*
             * 三个协议都没开时，直接说清楚去哪儿开。
             *
             * 不说的话界面只会显示「没有找到设备」，用户完全不知道是功能没开——
             * 和「局域网里真的没有电视」是两件事，方向完全不同。
             */
            if (!dlnaEnabled && !miplayEnabled) {
                Text(
                    text = "局域网投放还没开启。去「设置 → 播放」里打开 DLNA " +
                        "或小米妙播，打开后这里才能扫到电视和音箱。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                )
                return@Column
            }

            if (error.isNotEmpty()) {
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 10.dp),
                )
            }

            if (devices.isEmpty()) {
                Text(
                    text = when {
                        scanning -> "正在扫描局域网…"
                        scanned -> "没有找到可投放的设备。确认电视 / 音箱和手机在同一个 Wi-Fi 下，" +
                            "或手动填地址接入。"
                        else -> "准备扫描…"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                )
            }

            /*
             * 按协议分组，同类设备排在一起。
             *
             * 原来是 `devices.forEach` 直接按发现顺序排，SSDP（DLNA）和
             * mDNS（妙播）是两条独立的扫描线程，谁先回来谁排前面——同一个
             * 电视的妙播条目和 DLNA 条目经常被别的设备隔开，设备一多就很乱。
             * 用户的原话：「相同的协议的设备最好待在一块儿，穿插的话感觉比较乱」。
             *
             * 组内顺序：正在投放的排最前（那是用户最可能去点的），
             * 其余按名字排，稳定可预期。
             *
             * 只有一组时不画组标题——一个「DLNA」小标题配两三行设备显得啰嗦，
             * 也和桌面端 `DevicesView.vue` 的做法一致（那边 `lanGroups` 同样
             * 只在多组时显示标题）。
             */
            val grouped = devices
                .groupBy { it.protocol }
                .toList()
                .sortedBy { (protocol, _) -> protocol.ordinal }
            val showGroupTitles = grouped.size > 1
            grouped.forEach { (protocol, list) ->
                if (showGroupTitles) {
                    Text(
                        text = protocol.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 14.dp, bottom = 4.dp),
                    )
                }
                list.sortedWith(
                    compareByDescending<LanDevice> { it.id in activeIds }
                        .thenBy { it.name },
                ).forEach { device ->
                    LanDeviceRow(
                        device = device,
                        active = device.id in activeIds,
                        lost = device.id in lostIds,
                        busy = device.id in castingIds,
                        dimmed = castingIds.isNotEmpty() && device.id !in castingIds,
                        nowPlaying = nowPlaying[device.id],
                        volume = volumes[device.id]?.volume,
                        muted = volumes[device.id]?.mute == true,
                        onCast = {
                            scope.launch {
                                casting.castCurrent(device.id)
                                    .onSuccess { onMessage("已投放到「${device.name}」") }
                                    .onFailure { onMessage(it.message ?: "投放失败") }
                            }
                        },
                        onRelease = {
                            scope.launch {
                                casting.release(device.id)
                                onMessage("已退出「${device.name}」")
                            }
                        },
                        onToggle = { scope.launch { casting.toggle() } },
                        onVolume = { percent ->
                            scope.launch { casting.setVolume(device.id, percent) }
                        },
                        onMute = { mute ->
                            scope.launch { casting.setMuted(device.id, mute) }
                        },
                        onRefreshVolume = { scope.launch { casting.readVolume(device.id) } },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }

            /* ---------------- 手动接入 ---------------- */

            Column(modifier = Modifier.padding(horizontal = 24.dp, vertical = 14.dp)) {
                Text(
                    text = "手动接入",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = manual,
                    onValueChange = { manual = it },
                    singleLine = true,
                    label = { Text("设备地址或 IP") },
                    placeholder = { Text("192.168.1.20、http://192.168.1.20:49152/ 或 miplay://192.168.1.20") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    // 跨网段时 SSDP 过不了路由器，手填 IP 仍然可用——这是那种场景的兜底。
                    text = "跨网段时自动发现找不到设备，但手填地址仍可能可用。纯 IP 按 DLNA 处理，" +
                        "带 http:// 的按 DLNA 处理，带 miplay:// 的按小米妙播处理。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                TextButton(
                    onClick = {
                        val text = manual.trim()
                        scope.launch {
                            casting.addByLocation(text)
                                .onSuccess {
                                    manual = ""
                                    onMessage("已接入「${it.name}」")
                                }
                                .onFailure { onMessage(it.message ?: "接入失败") }
                        }
                    },
                    enabled = manual.isNotBlank(),
                ) {
                    Text("接入")
                }
            }

            if (activeIds.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                TextButton(
                    onClick = {
                        scope.launch {
                            casting.release()
                            onMessage("已停止全部投放，声音回到本机")
                        }
                    },
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Text("停止全部投放")
                }
            }
        }
    }
}

/**
 * 一行设备：图标、名字、它在放什么；正在投放的那一台展开出控制条。
 *
 * 音量滑杆做成**拖动**而不是加减按钮：遥控的目标是「让它和我想的一样」，
 * 而音量本来就是连续值。
 */
@Composable
private fun LanDeviceRow(
    device: LanDevice,
    active: Boolean,
    /** 上次投放时掉线了（连续轮询失败被摘掉）。 */
    lost: Boolean,
    /**
     * **这一行**正在连接（点投放后到握手完成之间）。
     *
     * 只有这一行为真时才会转圈。原来的 `busy` 是全局的，投一台的时候
     * 所有行一起转——用户看不出到底在连哪一台。
     */
    busy: Boolean,
    /**
     * 别的设备正在连接，本行应该灰掉（不可点，但不转圈）。
     *
     * 同一时刻只允许一个投送在途：`castTrack` 里 `castingIds.add(id)` 拿不到
     * 就会直接返回「这台设备正在投送中」。所以别的行灰掉是对的，只是不该
     * 跟着转圈。
     */
    dimmed: Boolean,
    nowPlaying: LanPlayback?,
    volume: Int?,
    muted: Boolean,
    onCast: () -> Unit,
    onRelease: () -> Unit,
    onToggle: () -> Unit,
    onVolume: (Int) -> Unit,
    onMute: (Boolean) -> Unit,
    onRefreshVolume: () -> Unit,
) {
    /*
     * 音量滑杆的本地值：拖动时跟手，松手才真的下发。
     *
     * 用 `dragging` 而不是拿 `volume` 当 `remember` 的 key：轮询每两秒会把 `volume`
     * 写回来一次，一旦拿它当 key，用户正在拖的那一下就会被外部值重置——表现是
     * 「拖到一半自己弹回去」。拖动期间完全忽略外部值，松手之后再跟随。
     *
     * `remember(device.id)` 的 key 不能省：`LazyColumn` 会复用行，滑杆的本地
     * 状态如果不绑定设备 id，滚动后就会**串到另一台设备上**——表现是「拖 A
     * 的音量，B 的滑杆动了」。设备列表顺序本来就不稳定，这个 bug 很容易踩到。
     */
    var dragging by remember(device.id) { mutableStateOf(false) }
    var sliderValue by remember(device.id) { mutableStateOf(volume?.toFloat() ?: 0f) }
    /*
     * **松手之后的「按住」时刻**（毫秒时间戳，0 表示没在按住）。
     *
     * 这是「拖完音量条会抖一下再弹回来」的根因修复。
     *
     * 原来只在 `onValueChangeFinished` 里把 `dragging` 置 false 就完事，可
     * 音量下发是**异步**的：`onVolume` 走 `scope.launch` → SOAP / RTP 网络
     * 往返（DLNA 实测几百毫秒，妙播还要等 ACK）。这段时间里设备的
     * `GetVolume` 轮询仍然返回**旧值**，于是：
     *
     *   松手（滑杆停在 30）→ 轮询报回旧值 20 → 滑杆弹回 20
     *   → 设备真正生效 30 → 下一轮轮询才跳回 30
     *
     * 用户看到的就是「抖一下再回来」。
     *
     * 桌面端用 `createSliderDraft(holdMs = 1200)` 解决同一件事：松手后继续
     * 按草稿值显示，直到设备报回的值**追上**草稿（差值在容差内）或超时。
     * 这里照做。
     */
    var holdUntil by remember(device.id) { mutableStateOf(0L) }

    /*
     * 松手后按住草稿，直到设备回报追上或超时。
     *
     * 用 `LaunchedEffect` 而不是在组合里读时钟：组合函数会在任意时刻被重组，
     * 读 `System.currentTimeMillis()` 拿到的值不参与状态追踪，超时那一下
     * 永远不会自己触发重组——滑杆会一直停在草稿值上，直到别的原因引起重组。
     */
    LaunchedEffect(holdUntil) {
        if (holdUntil > 0L) {
            val remaining = holdUntil - System.currentTimeMillis()
            if (remaining > 0) delay(remaining)
            holdUntil = 0L
        }
    }

    val holding = dragging || holdUntil > System.currentTimeMillis()

    /*
     * 静音时滑杆显示 0。
     *
     * 两个协议对「静音时 `volume` 是多少」的答案不同：
     *
     * - **妙播**：静音就是 `SET_VOLUME(0)`（协议没有独立静音命令），
     *   所以 `volume` 真的是 0，`mute` 是按 `volume == 0` 推断的；
     * - **DLNA**：`SetMute(1)` 之后 `GetVolume` 仍返回原值（比如 25），
     *   只有 `CurrentMute` 变成 1。
     *
     * 不加 `muted` 判断的话，DLNA 那台静音期间滑杆会停在 25，
     * 看起来像没静音。所以这里统一按 `mute` 压到 0，不依赖 `volume` 的语义。
     */
    if (!holding) {
        sliderValue = when {
            muted -> 0f
            volume != null -> volume.toFloat()
            else -> sliderValue
        }
    } else if (!dragging && volume != null) {
        /*
         * 按住期间设备回报**追上来了**就立刻放手，不必干等超时。
         *
         * 容差 2：音量是 0–100 的整数刻度，差 1 就算跟上了（和桌面端
         * `createSliderDraft` 的 `tolerance: 1` 同量级，这里放宽一格是因为
         * 部分电视会把 31 报成 30）。
         */
        if (kotlin.math.abs(volume.toFloat() - sliderValue) <= 2f) {
            holdUntil = 0L
            sliderValue = volume.toFloat()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            /*
             * 别的设备在连时整行压暗，表示「现在点不了」。
             *
             * 用 `alpha` 而不是换颜色：这一行里图标、标题、副标题、按钮都要
             * 一起变淡，逐个改颜色既啰嗦又容易漏。0.45 是「明显变淡但仍可读」
             * 的常用值。
             */
            .alpha(if (dimmed) 0.45f else 1f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = !active && !busy && !dimmed) { onCast() }
                .padding(horizontal = 24.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = CircleShape,
                color = if (active) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
                modifier = Modifier.size(38.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = when (device.protocol) {
                            // 妙播是「手机把声音推过去」，和 DLNA 的「设备自己拉」不是一回事，
                            // 用同一个喇叭图标会让人以为它们行为一样。
                            LanProtocol.MIPLAY -> Icons.Rounded.MusicNote
                            LanProtocol.DLNA -> Icons.Rounded.Speaker
                        },
                        contentDescription = null,
                        tint = if (active) {
                            MaterialTheme.colorScheme.onPrimaryContainer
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
                    text = device.name,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitleOf(device, active, lost, nowPlaying),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            when {
                busy -> CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(18.dp),
                )

                active -> IconButton(onClick = onRelease) {
                    Icon(
                        Icons.Rounded.PowerSettingsNew,
                        contentDescription = "退出投放",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }

                else -> Text(
                    text = "投放",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }

        // 只在正在投放的那一台上展开控制条：列表本身不该每行都挂满按钮。
        if (active) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 16.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onToggle) {
                    Icon(
                        imageVector = if (nowPlaying?.playing == true) {
                            Icons.Rounded.Pause
                        } else {
                            Icons.Rounded.PlayArrow
                        },
                        contentDescription = if (nowPlaying?.playing == true) "暂停" else "播放",
                    )
                }

                IconButton(onClick = { onMute(!muted) }) {
                    Icon(
                        imageVector = if (muted) Icons.Rounded.VolumeOff else Icons.Rounded.VolumeUp,
                        contentDescription = if (muted) "取消静音" else "静音",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Slider(
                    value = sliderValue,
                    onValueChange = {
                        dragging = true
                        sliderValue = it
                    },
                    onValueChangeFinished = {
                        dragging = false
                        /*
                         * 松手后**继续按住草稿值**，见上面 `holdUntil` 的说明。
                         *
                         * 1.5 秒的取值：DLNA 的 `SetVolume` + 下一轮 `GetVolume`
                         * 在实测里最慢到 800ms（电视 RCS 服务慢），妙播还要等
                         * ACK。留到 1.5 秒能覆盖；超时之后就算设备还没生效，
                         * 滑杆跟着真实值走也比一直骗着用户强。
                         */
                        holdUntil = System.currentTimeMillis() + VOLUME_HOLD_MS
                        /*
                         * 静音状态下拖到非零音量 = 取消静音。
                         *
                         * 不能在这里再调一次 `onMute(false)`：两个回调都是
                         * `scope.launch` 起的**独立协程**，谁先跑完不确定——
                         * `onMute(false)` 先到时会把音量还原成 `savedVolume`
                         * （比如 5），把用户刚拖的 30 冲掉。
                         *
                         * 所以交给 `LanCasting.setVolume` 一次处理完：
                         * 它看到目标是非零就会顺带解除静音。
                         */
                        onVolume(sliderValue.toInt())
                    },
                    valueRange = 0f..100f,
                    modifier = Modifier.weight(1f),
                )

                /*
                 * 手动刷新音量。
                 *
                 * 设备音量会被遥控器改掉，而部分设备的 RCS 服务**不反映物理遥控器操作**
                 * （`GetVolume` 返回的是最近一次 SOAP 写入的值）。这种设备固件问题没法在
                 * 客户端解决，但至少给用户一个「重新读一次」的出口。
                 */
                IconButton(onClick = onRefreshVolume) {
                    Icon(
                        Icons.Rounded.Refresh,
                        contentDescription = "重新读音量",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

private fun subtitleOf(    device: LanDevice,
    active: Boolean,
    lost: Boolean,
    nowPlaying: LanPlayback?,
): String {
    if (!active) {
        val detail = listOfNotNull(
            device.model.takeIf { it.isNotBlank() },
            device.address.takeIf { it.isNotBlank() },
            device.protocol.label,
        ).joinToString(" · ")
        /*
         * 妙播要额外说明「音频会经手机转发」。
         *
         * DLNA / Cast 是设备自己去 CDN 拉流，手机不承担带宽；妙播是手机把
         * 整首歌编码成 AAC 推过去。用户不知道这点的话，会发现投一首歌要等
         * 几秒（下载 + 编码）、手机发烫、Wi-Fi 占用高，然后以为是 bug。
         */
        val hint = if (device.protocol == LanProtocol.MIPLAY) " · 音频经手机转发" else ""
        // 掉线过的设备要说清楚，否则用户只会看到它「又变回可投放」，
        // 点下去还是掉，反复几次也不知道问题在电视那侧。
        return if (lost) "上次投放时失去响应 · $detail$hint" else "$detail$hint"
    }

    val state = nowPlaying ?: return "正在投放 · 等待设备上报"
    val position = formatDuration((state.positionSeconds * 1000).toLong())
    val duration = formatDuration((state.durationSeconds * 1000).toLong())
    val track = listOfNotNull(
        state.title.takeIf { it.isNotBlank() },
        state.artist.takeIf { it.isNotBlank() },
    ).joinToString(" · ")

    return listOfNotNull(
        track.takeIf { it.isNotBlank() },
        "$position / $duration".takeIf { state.durationSeconds > 0 },
        when (state.state) {
            "PAUSED_PLAYBACK" -> "已暂停"
            "STOPPED" -> "已停止"
            "TRANSITIONING" -> "缓冲中"
            "NO_MEDIA_PRESENT" -> "无媒体"
            else -> null
        },
    ).joinToString(" · ").ifEmpty { "正在投放" }
}
