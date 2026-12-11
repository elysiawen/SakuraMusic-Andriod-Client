package com.sakura.music.ui.components

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 侧边面板的关闭动作。
 *
 * 由 [AdaptiveSheet] 提供，[SheetBody] 的标题行消费——这样关闭按钮长在标题行
 * 右侧，不会和标题文字抢位置。不在侧边面板里时为 null，不画按钮。
 */
internal val LocalSheetClose = staticCompositionLocalOf<(() -> Unit)?> { null }

/**
 * 当前是否已经有侧边面板开着遮罩。
 *
 * 用它解决「二级面板把左边压得更暗」：一层遮罩是 [SCRIM_ALPHA]，两层叠上去
 * 就是 `1 - (1-a)²`，主界面黑得几乎看不见。用户的原话是
 * 「我再打开一个二级窗口，就左边会被压得更暗，就是我觉得你左边那个就没必要
 * 再压一层了」。
 *
 * 所以**只有第一层画遮罩**，之后叠上来的面板共用那一层。
 *
 * ## 为什么是进程级计数器而不是 CompositionLocal
 *
 * `Dialog` 的内容在**独立的 composition** 里，`CompositionLocalProvider`
 * 提供的值传不进去——子面板读到的永远是默认值，结果每层都画遮罩。
 * 所以用一个进程级的计数器：面板出现时 +1，消失时 -1，只有从 0 变 1 的
 * 那一层负责画遮罩。
 */
private val openSheetCount = java.util.concurrent.atomic.AtomicInteger(0)

/**
 * 遮罩的不透明度。
 *
 * 只由**第一层**面板画（见 [openSheetCount]），且窗口自带的系统 dim 一律关掉，
 * 所以这个值就是用户看到的暗度。0.18 叠在系统 dim（0.6）之上时整体接近 0.67，
 * 主界面黑得发闷——系统 dim 关掉之后 0.12 已经足够提示「后面那层不可点」。
 */
private const val SCRIM_ALPHA = 0.12f

/**
 * 自适应弹层：**窄屏从底部弹出，宽屏从右侧滑出**。
 *
 * ## 为什么宽屏要从右边出
 *
 * 底部弹层在手机上是合理的——屏幕窄、竖向空间紧，从下面顶上来最省。
 * 但平板 / 横屏上完全反过来：屏幕很宽而**高度很矮**（横屏手机常常只有
 * 400dp 高），底部弹层一展开就吃掉大半个屏幕，上面剩一条缝，列表还得
 * 在缝里滚。
 *
 * 宽屏的富余在**横向**，所以侧边面板才对：高度铺满，宽度按需给，主界面
 * 在左边还剩一大片可以看。
 *
 * ## 七个必须做对的细节（都是实测踩出来的）
 *
 * 1. **必须真的从右边滑进来。**
 *    `Dialog` 窗口自带 `windowAnimationStyle`（缩放 + 淡入，从屏幕中心放大）。
 *    我们的 `AnimatedVisibility` 又从右边滑——两套动画叠在一起，看到的既不是
 *    滑入也不是缩放，是两者糊在一块。必须 `setWindowAnimations(0)` 关掉系统的，
 *    只留自己的。用户反馈「进入和退出的动画也不太对」就是这一条。
 *
 * 2. **窗口背景必须透明。**
 *    Dialog 窗口默认带主题的 `windowBackground`，铺满整个窗口。面板只占右边
 *    一块，左边那片该露出主界面，被这层背景一盖就成了灰带。
 *
 * 3. **状态栏必须透明。**
 *    系统状态栏由 SystemUI 画在最上层，Dialog 盖不住它，但它的**底色**由最
 *    顶层窗口决定。默认半透明黑叠在白面板上就是那条灰带（实测取色
 *    `(100,100,100)`，面板 `(255,255,255)`，在 y=23 处硬断开）。
 *
 * 4. **面板背景画到屏幕边缘，内容才让开。**
 *    `Surface` 铺满整高（含状态栏 / 导航栏），内容再套 insets padding。
 *    反过来做（Surface 让开）就会在上下各留一条缝。
 *
 * 5. **关闭也要有动画，遮罩只画一层。**
 *    直接 `onDismiss()` 会让 Dialog 当场消失，滑出动画没机会播；所以关闭走
 *    [closeThen]，先播退出再 dismiss，`dismissOnClickOutside` 因此要关掉。
 *    遮罩只在第一层画，见 [openSheetCount]。
 *
 * 6. **每层窗口都要关掉系统的 dim。**
 *    Dialog 窗口默认带 `FLAG_DIM_BEHIND`（主题 `backgroundDimAmount`，实测
 *    0.6）。它叠在我们自绘的遮罩**下面**，主界面就被压了 0.6 + 0.18 ≈ 两层；
 *    再开一个二级面板（那时它自己也是一个 Dialog 窗口）又压一层 0.6——
 *    用户的原话是「感觉这个压的有点太暗了，打开二级菜单的时候还会再压暗一下」。
 *    所以每一层窗口都 `clearFlags(FLAG_DIM_BEHIND)` + `dimAmount = 0`，
 *    压暗**只由第一层的自绘遮罩负责**，层数再多亮度也不变。
 *
 * 7. **窗口必须铺满整个显示区（含状态栏 / 挖孔安全区）。**
 *    面板贴着右缘却在上方留一条 ~10dp 灰带，是窗口被「状态栏 / 挖孔安全区」
 *    顶下来了：自绘遮罩也从那条线往下才开始画，上面露出未压暗的主界面。
 *    要 `FLAG_LAYOUT_IN_SCREEN`（忽略状态栏这类装饰，铺满整屏）+
 *    `layoutInDisplayCutoutMode = ALWAYS` + `gravity = TOP|START`，
 *    光靠 `MATCH_PARENT` + `FLAG_LAYOUT_NO_LIMITS` 不够。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdaptiveSheet(
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    /*
     * 宽屏 + **横向**才用侧边面板。
     *
     * 只看宽度是不够的：MuMu 这类模拟器窗口是 767×1401，density 偏低时
     * `screenWidthDp` 会算到 600 以上，竖屏就被误判成宽屏、弹层从右边出来——
     * 用户实测到的正是这个（「你竖屏怎么也变成这样了？竖屏还是用原来的样式啊」）。
     *
     * 侧边面板的立足点是「宽屏的富余在横向、竖向空间紧」。竖屏即便物理宽度
     * 够大，竖向空间依然富余，从底部弹上来才是对的。所以两个条件都要满足：
     * 宽度够 **且** 宽大于高。
     */
    val config = LocalConfiguration.current
    val wide = config.screenWidthDp >= ADAPTIVE_SHEET_WIDE_DP &&
        config.screenWidthDp > config.screenHeightDp

    /*
     * 第一层画遮罩，叠上来的第二层不画——否则主界面被压两层，黑得看不见。
     *
     * 用进程级计数器而不是 `CompositionLocal`：`Dialog` 的内容在独立
     * composition 里，`CompositionLocalProvider` 传不进去，子面板读到的
     * 永远是默认值，结果每层都画遮罩（用户实测到的正是这个）。
     *
     * 只有从 0 变 1 的那一层负责画，`DisposableEffect` 保证关掉时归还。
     *
     * **计数必须放在宽/窄分支之前**：窄屏的 `ModalBottomSheet` 也自带遮罩
     * （`scrimColor`），两级底部弹层叠起来同样会「打开二级菜单更暗一下」。
     *
     * ## 为什么计数在 `SideEffect` 里做，而不是 `remember`
     *
     * 有一种层级变化不是「叠加」而是**替换**：曲目菜单（一级）点「投送到设备」时，
     * 调用方会先 `onDismiss()` 把一级从组合里摘掉，再挂载二级。
     *
     * 写在 `remember` 里的话，它发生在**组合阶段**——那时一级只是被标记为
     * 「不再组合」，它的 `onDispose` 要等应用阶段才跑。于是二级读到 2，
     * 判定自己「不是第一层」，一张遮罩都不画，而一级的遮罩已经随它一起走了。
     * 用户看到的就是「呼出二级菜单之后，旁边那个压暗的就没了」。
     *
     * `SideEffect` 在应用阶段、**所有 `onDispose` 都跑完之后**执行，那时计数
     * 已经真实反映「一级没了」（0 → 1），二级自然成为第一层。
     * 真叠加的场景（设备列表 → 设备详情）一级不会 dispose，计数照样是 2，
     * 行为完全不变。
     *
     * 用 `AtomicBoolean` 而不是 `mutableStateOf` 记「登记过没有」：它只是给
     * `SideEffect` 当一次性开关，变成 state 会白白多触发一次重组。
     */
    var isFirstLayer by remember { mutableStateOf(false) }
    val registered = remember { AtomicBoolean(false) }
    SideEffect {
        if (registered.compareAndSet(false, true)) {
            isFirstLayer = openSheetCount.incrementAndGet() == 1
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            /*
             * 没走到 `SideEffect` 就被移除的（首帧就被父级条件摘掉）不该减：
             * 它也没加过。多减一次会让之后所有面板都误判成「非第一层」，
             * 从此谁都不画遮罩。
             */
            if (registered.get()) openSheetCount.decrementAndGet()
        }
    }

    if (!wide) {
        val sheetState = rememberModalBottomSheetState()
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
            /*
             * 遮罩只由第一层画。
             *
             * `ModalBottomSheet` 默认遮罩是 0.32，比侧边面板的 0.18 还重；
             * 不统一的话同一个面板在平板和手机上暗得不一样。二级面板传 0，
             * 亮度完全由第一层决定。
             */
            scrimColor = MaterialTheme.colorScheme.scrim.copy(
                alpha = if (isFirstLayer) SCRIM_ALPHA else 0f,
            ),
            dragHandle = { BottomSheetDefaults.DragHandle() },
        ) {
            content()
        }
        return
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            // 遮罩点击自己处理，好让退出动画播完（见上面第 5 点）。
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        var shown by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()

        /*
         * 用 `SideEffect` 而不是 `LaunchedEffect`：Compose 的 Dialog 会在每次
         * 重组后重新应用窗口参数，只设一次的话下一次重组就被改回去了。
         */
        val view = LocalView.current
        SideEffect {
            val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
            WindowCompat.setDecorFitsSystemWindows(window, false)

            /*
             * 窗口参数一次性写好（7）：铺满整个显示区、从左上角起、关掉系统 dim。
             *
             * 逐条对应文件头那几条实测结论：
             * - `FLAG_LAYOUT_IN_SCREEN`：忽略状态栏 / 挖孔安全区这类装饰，真正铺满。
             *   只给 `MATCH_PARENT` + `FLAG_LAYOUT_NO_LIMITS` 时，窗口会被顶下来
             *   一条（实测约 10dp），面板上缘和自绘遮罩都从那条线才开始。
             * - `layoutInDisplayCutoutMode = ALWAYS`：平板横屏时前置摄像头一侧是
             *   挖孔安全区，同样会把窗口顶下去。
             * - `gravity = TOP|START`：默认 CENTER，窗口尺寸和显示区不完全一致时
             *   会上下各留一半的缝。
             * - 清 `FLAG_DIM_BEHIND` + `dimAmount = 0`：系统 dim（主题里 0.6）叠在
             *   自绘遮罩下面会让主界面黑得发闷，二级面板再开一个窗口又压一层。
             *   压暗只由第一层的自绘遮罩负责（见 [SCRIM_ALPHA]）。
             */
            val lp = window.attributes
            lp.width = WindowManager.LayoutParams.MATCH_PARENT
            lp.height = WindowManager.LayoutParams.MATCH_PARENT
            lp.gravity = Gravity.TOP or Gravity.START
            lp.flags = lp.flags or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND.inv()
            lp.dimAmount = 0f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            window.attributes = lp

            // 1. 关掉 Dialog 自带的缩放淡入，只留我们自己的右侧滑入。
            window.setWindowAnimations(0)

            // 2. 窗口背景透明：面板只占右边，左边要露出主界面。
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

            /*
             * 3. 状态栏透明 + 图标转深色。
             *
             * `FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS` 是必须的——没有这个 flag 时
             * 系统会忽略 `statusBarColor`，一律按主题默认的半透明黑画，
             * 叠在白面板上就是那条灰带（实测取色 `(100,100,100)`）。
             * 有了它，`statusBarColor = TRANSPARENT` 才真正生效，面板的白色
             * 才能透到状态栏那一条。
             */
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            window.statusBarColor = Color.TRANSPARENT
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = true
        }

        // 首帧 shown 为 false，下一帧再置真——一上来就是 true 的话
        // `AnimatedVisibility` 直接处在终态，进入动画不会播。
        LaunchedEffect(Unit) { shown = true }

        /*
         * 关闭防重入。
         *
         * `closeThen()` 有三条触发路径（点遮罩、点 ×、返回键），退出动画的
         * 200ms 里用户完全来得及连点两下。没有这个标记的话 `onDismiss()`
         * 会跑两次，上层把状态置两次——多数情况下只是白做，但 `openSheetCount`
         * 只减一次，计数就此偏移，之后所有面板都会误判成「非第一层」而
         * 不画遮罩。
         */
        var closing by remember { mutableStateOf(false) }

        /** 先播退出动画，再真正关闭。 */
        fun closeThen() {
            if (closing) return
            closing = true
            shown = false
            scope.launch {
                delay(SIDE_SHEET_EXIT_MS)
                onDismiss()
            }
        }

        /*
         * 把关闭动作传给内容区（标题行的 × 按钮用它）。
         */
        CompositionLocalProvider(LocalSheetClose provides { closeThen() }) {
            Box(modifier = Modifier.fillMaxSize()) {
                // 遮罩：只在第一层画。
                if (isFirstLayer) {
                    AnimatedVisibility(
                        visible = shown,
                        enter = fadeIn(tween(SIDE_SHEET_ENTER_MS.toInt())),
                        exit = fadeOut(tween(SIDE_SHEET_EXIT_MS.toInt())),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    MaterialTheme.colorScheme.scrim.copy(alpha = SCRIM_ALPHA),
                                )
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = { closeThen() },
                                ),
                        )
                    }
                }

                // 面板本体
                SidePanel(visible = shown, content = content)
            }
        }
    }
}

/**
 * 右侧面板：从右边整块滑进来，高度铺满（含系统栏区域）。
 *
 * 宽度取「半屏」与 [SIDE_PANEL_MAX_WIDTH_DP] 中较小的那个：
 * 内容只有「图标 + 标题 + 副标题」，400dp 足够放下最长的歌名。平板横屏
 * 有一千多 dp 宽，纯按比例算会给出 700dp 以上，把左边主界面挤没了——
 * 用户的原话是「这个占右侧太多了，我觉得没有必要占这么多」。
 */
@Composable
private fun BoxScope.SidePanel(
    visible: Boolean,
    content: @Composable () -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        modifier = Modifier.align(Alignment.CenterEnd),
        /*
         * 滑入滑出都按**面板自身宽度**算偏移：`it` 就是这个子项的宽度，
         * 从 `it` 滑到 0 正好是「整块从屏幕右缘推出来」。
         *
         * 进入 280ms、退出 200ms：进入稍慢有从容感，退出要快，
         * 否则用户点完关闭还得盯着它慢慢退。
         */
        enter = slideInHorizontally(
            initialOffsetX = { it },
            animationSpec = tween(SIDE_SHEET_ENTER_MS.toInt(), easing = FastOutSlowInEasing),
        ),
        exit = slideOutHorizontally(
            targetOffsetX = { it },
            animationSpec = tween(SIDE_SHEET_EXIT_MS.toInt(), easing = FastOutSlowInEasing),
        ),
    ) {
        BoxWithConstraints {
            val panelWidth = minOf(maxWidth * 0.5f, SIDE_PANEL_MAX_WIDTH_DP.dp)
            Surface(
                modifier = Modifier
                    .width(panelWidth)
                    .fillMaxHeight()
                    // 只给左侧两个角：右侧贴着屏幕边缘，那边给圆角会露出一条缝。
                    .clip(RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp)),
                color = MaterialTheme.colorScheme.surface,
            ) {
                /*
                 * 背景铺满整块面板（含状态栏 / 导航栏那两条），内容再让开——
                 * 这样面板看起来是「到边的」，而不是悬浮在系统栏之间。
                 *
                 * 这里**不要**再套 `CompositionLocalProvider(LocalSheetClose provides null)`：
                 * 外层第 235 行已经把关闭动作提供了，覆盖成 null 会让标题行的
                 * × 按钮读不到回调、整个按钮不显示。
                 */
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding(),
                ) {
                    content()
                }
            }
        }
    }
}

/** 宽屏判定阈值：和 `SakuraRoot` 切 `NavigationRail` 用的是同一个数。 */
internal const val ADAPTIVE_SHEET_WIDE_DP = 600

/** 侧边面板宽度上限。再宽就只是空白，左边主界面白让出去。 */
private const val SIDE_PANEL_MAX_WIDTH_DP = 400

/** 侧边面板滑入时长。 */
private const val SIDE_SHEET_ENTER_MS = 280L

/** 侧边面板滑出时长。`closeThen` 里等的就是这个时间。 */
private const val SIDE_SHEET_EXIT_MS = 200L
