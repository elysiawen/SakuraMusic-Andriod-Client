package com.sakura.music.ui.components

import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sakura.music.ui.appContainer

/**
 * 「把声音放到别的设备上」——一个面板，两栏。
 *
 * ## 为什么合成一个
 *
 * 原来这是两个独立的 `ModalBottomSheet`（在线设备 / 局域网），切换时
 * 「关掉一个、弹出另一个」。用户实测的反馈很直接：
 *
 *   「为什么你这个就是滑到另一边的时候，要把这个窗口关了再弹出来呢？
 *    不能直接这样划呢？」
 *
 * 确实不能：两个 sheet 是两个窗口，中间必然有一个关闭动画。合成一个之后，
 * 切换只是内容区的 `AnimatedContent` 横向滑过去，窗口本身不动。
 *
 * ## 两栏为什么要分开
 *
 * 语义差得太远：**在线设备**是跑着 Sakura 的客户端（靠网关 SSE，能跟随、
 * 能转队列、能遥控），**局域网设备**是哑渲染器（DLNA / 妙播，只能投送，
 * 能读的只有播放状态和音量）。并排放在同一屏里，用户会以为局域网电视
 * 也能「跟随」。
 *
 * 但入口只有一处——用户想的是「把声音放到别的设备上」，不该先分辨
 * 对面那台跑没跑 Sakura。
 */
@Composable
fun OutputSheet(
    onDismiss: () -> Unit,
    onMessage: (String) -> Unit,
    /** 打开时先看哪一栏。 */
    initialTab: OutputTab = OutputTab.Account,
) {
    val container = appContainer()
    var tab by rememberSaveable { mutableStateOf(initialTab) }

    /*
     * `initialTab` 变了就把 tab 跟过去。
     *
     * `rememberSaveable` 只在首次组合时取初值，之后一直记着自己那份。而这个
     * 面板有两个入口（播放页的投放图标、在线设备页里的「局域网」行），两个
     * 入口希望打开时看到的栏不同——不跟的话第二次从局域网入口进来会停在
     * 「在线设备」栏，得再点一下滑块。
     *
     * 只认 `initialTab` 的变化，用户手动切栏（`onSelect`）不会被它覆盖回来。
     */
    LaunchedEffect(initialTab) { tab = initialTab }

    /*
     * 两栏的计数与「正在放」标记。放在外层而不是各栏内部：
     * 滑块一直可见，切到另一栏时也要能看到「那边有东西在放」——
     * 否则用户会以为投放断了（桌面端 `lanCasting` 那个 `tab-live` 同此作用）。
     */
    val accountDevices by container.connectClient.devices.collectAsStateWithLifecycle()
    val lanDevices by container.lanCasting.devices.collectAsStateWithLifecycle()
    val lanActiveIds by container.lanCasting.activeIds.collectAsStateWithLifecycle()
    val lanCastingIds by container.lanCasting.casting.collectAsStateWithLifecycle()

    /*
     * 局域网两个协议都没开时，滑块整个不出现，只留在线设备一栏。
     *
     * 不这样的话，用户切到「局域网」会看到一片空白，以为页面坏了；
     * 实际是功能没开——两件事的方向完全不同。
     */
    val dlnaEnabled by container.lanCasting.dlnaEnabled.collectAsStateWithLifecycle()
    val miplayEnabled by container.lanCasting.miplayEnabled.collectAsStateWithLifecycle()
    val lanAvailable = dlnaEnabled || miplayEnabled

    // 局域网不可用时强制留在在线设备栏。
    val effectiveTab = if (lanAvailable) tab else OutputTab.Account

    /*
     * 宽屏判定交给 [AdaptiveSheet]：窄屏从底部弹，宽屏从右侧滑出。
     * 这里不再自己判断——两处各判一次的话阈值迟早会漂。
     */
    AdaptiveSheet(onDismiss = onDismiss) {
        SheetBody(
            title = if (effectiveTab == OutputTab.Account) "在线设备" else "投放到设备",
            /*
             * 顶栏右侧的按钮：**刷新在左、关闭在右**（关闭由 `SheetBody` 自己
             * 补在最后）。
             *
             * 刷新按钮只在局域网栏出现——在线设备靠网关 SSE 推，没有「重扫」
             * 这个概念；局域网设备是 SSDP / mDNS 扫出来的，才需要手动刷新。
             *
             * 放在这一层而不是让 `LanSheet` 自己画：`LanSheet` 被套住时
             * `showHeader = false`，它那条标题行整个不画，按钮就没地方落。
             * 曾经在内容区顶部补过一行，结果变成「标题下面又多一条刷新+叉号」，
             * 用户直接看出来了。顶栏只有一条，按钮就该长在它里面。
             */
            trailing = if (effectiveTab == OutputTab.Lan) {
                {
                    val scanning by container.lanCasting.scanning.collectAsStateWithLifecycle()
                    val scope = rememberCoroutineScope()
                    IconButton(
                        onClick = { scope.launch { container.lanCasting.scan() } },
                        enabled = !scanning,
                    ) {
                        if (scanning) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(18.dp),
                            )
                        } else {
                            Icon(Icons.Rounded.Refresh, contentDescription = "重新扫描")
                        }
                    }
                }
            } else {
                null
            },
            tabs = {
                OutputTabSlider(
                    selected = effectiveTab,
                    accountCount = accountDevices.size,
                    lanCount = lanDevices.size,
                    accountLive = accountDevices.any { it.state?.playing == true },
                    // 正在投放也算「活着」：投送刚起来、设备还没回报播放状态时
                    // 也应该显示标记，否则切到另一栏会以为没在投。
                    lanLive = lanActiveIds.isNotEmpty() || lanCastingIds.isNotEmpty(),
                    onSelect = { next -> tab = next },
                    visible = lanAvailable,
                )
            },
        ) {
            /*
             * 横向滑动切换：新一栏从对应方向滑进来，旧一栏往反方向滑出去。
             *
             * 方向按两栏在滑块上的先后决定（账号在左、局域网在右），
             * 这样往右点、内容就从右边来——和滑块拇指的移动方向一致。
             */
            AnimatedContent(
                targetState = effectiveTab,
                transitionSpec = {
                    val forward = targetState == OutputTab.Lan
                    val dir = if (forward) 1 else -1
                    (
                        slideInHorizontally(
                            initialOffsetX = { dir * it / 4 },
                            animationSpec = tween(220, easing = FastOutSlowInEasing),
                        ) + androidx.compose.animation.fadeIn(
                            tween(180),
                        )
                        ) togetherWith (
                        slideOutHorizontally(
                            targetOffsetX = { -dir * it / 4 },
                            animationSpec = tween(220, easing = FastOutSlowInEasing),
                        ) + androidx.compose.animation.fadeOut(tween(120))
                        )
                },
                label = "outputTabContent",
            ) { current ->
                when (current) {
                    OutputTab.Account -> DeviceSheet(
                        onDismiss = onDismiss,
                        onMessage = onMessage,
                        // 滑块和标题已经在外层 `SheetBody` 里了，这里只出内容。
                        onOpenLan = null,
                        wrapInSheet = false,
                    )

                    OutputTab.Lan -> LanSheet(
                        onDismiss = onDismiss,
                        onMessage = onMessage,
                        onOpenAccount = null,
                        wrapInSheet = false,
                    )
                }
            }
        }
    }
}
