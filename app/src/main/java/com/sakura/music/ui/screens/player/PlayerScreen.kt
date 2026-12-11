package com.sakura.music.ui.screens.player

import androidx.compose.ui.platform.LocalConfiguration
import com.sakura.music.ui.screens.player.nowplaying.styles.ClassicNowPlaying
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sakura.music.core.player.LrcParser
import com.sakura.music.data.model.Platform
import com.sakura.music.data.model.Quality
import com.sakura.music.data.model.formatQualitySize
import com.sakura.music.data.model.qualityLabel
import com.sakura.music.data.model.qualityMenuLabel
import com.sakura.music.data.model.qualitySpec
import com.sakura.music.data.prefs.NowPlayingStyle
import com.sakura.music.data.prefs.PlayMode
import com.sakura.music.data.remote.friendlyMessage
import com.sakura.music.ui.appContainer
import com.sakura.music.ui.components.AddToPlaylistSheet
import com.sakura.music.ui.components.CastTargetSheet
import com.sakura.music.ui.components.ChoiceSheet
import com.sakura.music.ui.components.DeviceSheet
import com.sakura.music.ui.components.OutputSheet
import com.sakura.music.ui.components.OutputTab
import com.sakura.music.ui.components.LanSheet
import com.sakura.music.ui.components.PlaybackErrorCard
import com.sakura.music.ui.components.QueueSheet
import com.sakura.music.ui.components.SnackbarMessages
import com.sakura.music.ui.components.TogetherSheet
import com.sakura.music.ui.components.TrackActionsSheet
import com.sakura.music.ui.navigation.SakuraNavigator
import com.sakura.music.ui.screens.player.nowplaying.NowPlayingActions
import com.sakura.music.ui.screens.player.nowplaying.NowPlayingUiState
import com.sakura.music.ui.screens.player.nowplaying.OutputTarget
import com.sakura.music.ui.screens.player.nowplaying.common.NowPlayingSystemBars
import com.sakura.music.ui.screens.player.nowplaying.common.subtitleWithLinks
import com.sakura.music.ui.screens.player.nowplaying.styles.Md3NowPlaying
import com.sakura.music.ui.screens.player.nowplaying.styles.WebEffectNowPlaying
import com.sakura.music.ui.util.formatTogetherDuration
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** 缓冲超过这个时长才亮转圈：一次很快的 seek 不该让图标闪一下。 */
private const val BUFFER_GRACE_MS = 350L

/** 往下拖过这个距离就收起。 */
private val COLLAPSE_DRAG_THRESHOLD = 120.dp

/** 松手时的甩动速度超过这个也收起（轻快一甩，不用拖满）。 */
private val COLLAPSE_FLING_VELOCITY = 1250.dp

/**
 * 全屏播放器宿主。
 *
 * 状态收集、房间分流、弹层与收起手势都留在这里；页面视觉按 [NowPlayingStyle]
 * 分发给具体样式（MD3 / 经典 / 雾窗）。样式只读 [NowPlayingUiState]、
 * 只调 [NowPlayingActions]，不再各自去碰播放器或房间。
 */
@Composable
fun PlayerScreen(onCollapse: () -> Unit, navigator: SakuraNavigator) {
    val container = appContainer()
    val state by container.playbackCenter.state.collectAsStateWithLifecycle()
    // 角标直接订阅路由流：上报发生在播放线程，走播放状态那条路容易漏掉更新。
    val route by container.playbackRoute.route.collectAsStateWithLifecycle()
    val playMode by container.playbackCenter.playMode.collectAsStateWithLifecycle()
    val following by container.connectSync.following.collectAsStateWithLifecycle()
    val favorites by container.libraryRepository.favoriteKeys.collectAsStateWithLifecycle()
    val quality by container.settings.quality.collectAsStateWithLifecycle(initialValue = Quality.Default)
    // nowPlayingStyle 是常驻 StateFlow，首帧直接拿缓存值，不会先画一帧经典页。
    val style by container.settings.nowPlayingStyle.collectAsStateWithLifecycle()

    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    var showQueue by remember { mutableStateOf(false) }
    var showQuality by remember { mutableStateOf(false) }
    var showActions by remember { mutableStateOf(false) }
    var showAddToPlaylist by remember { mutableStateOf(false) }
    var showCastTargets by remember { mutableStateOf(false) }
    var showDevices by remember { mutableStateOf(false) }
    var showLan by remember { mutableStateOf(false) }
    var showTogether by remember { mutableStateOf(false) }

    // 打开音质面板时按需补一次单曲详情：旧存档 / 播放历史里的曲目常常没带 qualitySizes，
    // 面板第一次打开就该把各档体积补齐（已有体积时是空操作）。
    LaunchedEffect(showQuality) {
        if (showQuality) container.playbackCenter.refreshQualityMeta()
    }

    // 拖动进度时歌词跟着走（但不打扰播放器）；松手后回到真实进度。
    var scrubPosition by remember { mutableStateOf<Long?>(null) }

    /*
     * 投屏时「已经下发、但设备还没跟上」的目标位置。
     *
     * 和 `scrubPosition` 分开是因为后者在**拖动过程中**一直在变（每移动一个
     * 像素就调一次 `scrub`）。如果直接拿它当 `LaunchedEffect` 的 key，等待
     * 逻辑会被不停地重启，永远等不到设备追上。
     *
     * 这个只在**松手**那一刻赋值，是「承诺给用户的最终位置」。
     */
    var castSeekTarget by remember { mutableStateOf<Long?>(null) }

    /*
     * 房间接管期间，传输控制与进度**一律走房间**。
     *
     * 直接动本地播放器是没用的：镜像循环每 200 毫秒就会把它拽回房间状态，
     * 表现成「点了暂停，一秒后又自己播起来」。只有把意图提交给房间、等它广播回来，
     * 两台设备才会一起动。
     */
    val roomCode by container.roomSync.code.collectAsStateWithLifecycle()
    val room by container.roomSync.room.collectAsStateWithLifecycle()
    val spectating by container.roomSync.spectating.collectAsStateWithLifecycle()

    /** 账号在房间里（可能放音在另一台设备上）。 */
    val inRoom = roomCode != null

    /** 房间的播放**就在本机**；旁观时本机照席位发指令只会撞「你不在这个房间里」。 */
    val seatHere = inRoom && !spectating

    /*
     * 一起听读数的每秒节拍：暂停时播放状态等值、状态流不发射，读数会僵住。
     * 所以在房间里单独起一个每秒的节拍。
     */
    var togetherTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(inRoom) {
        if (!inRoom) return@LaunchedEffect
        while (true) {
            delay(1_000)
            togetherTick++
        }
    }
    val togetherSeatName = container.roomSync.seatDeviceName()
    val togetherBadgeText = remember(
        togetherTick,
        room?.togetherSeconds,
        room?.togetherCounting,
        spectating,
        togetherSeatName,
    ) {
        if (!spectating) {
            formatTogetherDuration(container.roomSync.togetherLiveSeconds())
        } else {
            togetherSeatName?.let { "一起听在「$it」上播放" } ?: "一起听在另一台设备上播放"
        }
    }

    /*
     * 局域网投放的状态。
     *
     * 投放期间本机是被我们暂停掉的，所以传输控制、进度、播放态一律指向**那台设备**：
     * 照本机显示的话，用户看到的是「进度条不动、按播放没反应」，会以为投送失败了。
     */
    val castingIds by container.lanCasting.activeIds.collectAsStateWithLifecycle()
    val castingAggregate by container.lanCasting.aggregate.collectAsStateWithLifecycle()
    val castingDevices by container.lanCasting.devices.collectAsStateWithLifecycle()
    val casting = castingIds.isNotEmpty()

    /*
     * 正在跟随本机的设备（对齐桌面端 `useOutputHub.ts:101`）。
     *
     * 胶囊要显示「有谁在跟我」：用户关掉手机声音时得知道另一台也会跟着停。
     */
    val followerTargets by container.connectSync.followers.collectAsStateWithLifecycle()

    /**
     * 投放目标的描述，文案照桌面端 `useOutputHub.ts:335` 的 `summary`。
     *
     * 桌面端只有两种说法：
     * - 一台：`投送到 {名字}`
     * - 多台：`{N} 台设备投送中`
     *
     * 安卓端原来写「正在投放到「名字」」，比桌面端长一截，还多了层引号——
     * 胶囊本来就窄，这些字全是从「名字能不能显示完整」里挤出来的。
     *
     * 名字拿不到时（设备列表还没刷新到这台）退回数量说法，不要显示空字符串：
     * 胶囊会变成一个只有图标的空壳，用户看不出在投给谁。
     */
    /**
     * 投送目标明细，用于下拉逐台断开（对齐桌面端 `castTargets`）。
     *
     * 顺序按 `castingIds` 来——那是投放顺序，第一台是主设备。
     */
    val castTargets = remember(castingIds, castingDevices) {
        castingIds.map { id ->
            OutputTarget(
                id = id,
                label = castingDevices.firstOrNull { it.id == id }?.name ?: "局域网设备",
            )
        }
    }

    val castingText = remember(castingIds, castingDevices) {
        if (castingIds.isEmpty()) {
            null
        } else {
            val names = castingIds.mapNotNull { id -> castingDevices.firstOrNull { it.id == id }?.name }
            when {
                names.isEmpty() -> "${castingIds.size} 台设备投送中"
                names.size == 1 -> "投送到 ${names.first()}"
                else -> "${names.size} 台设备投送中"
            }
        }
    }

    fun seekTo(positionMs: Long) {
        when {
            // 投放优先于房间：两者不会同时成立（房间席位要求本机在放），
            // 但真撞上时用户点的是屏幕上的进度条，那一条属于正在出声的那台设备。
            casting -> {
                /*
                 * **投屏时拖完进度条不要立刻把 `scrubPosition` 清掉。**
                 *
                 * 妙播的 seek 是「重新投送」：`MiPlayTarget.seek()` 内部会走
                 * `load()`，重新下载（命中缓存时省掉）+ 重新编码 + 重锚推流。
                 * 实测从松手到设备真的从新位置出声要 **1~4 秒**。
                 *
                 * 原来的写法是松手立刻 `scrubPosition = null`，进度条于是
                 * 退回 `castingPositionMs`——也就是设备**还没跟上来**的旧位置，
                 * 视觉上是「拖到 2:30，松手弹回 0:50，过几秒又跳到 2:30」。
                 * 用户的原话是「会延迟跳过去，不跟手」。
                 *
                 * 现在把目标位置留住，等设备上报的进度追上来再交还控制权
                 * （见下面的 `LaunchedEffect`）。
                 */
                scrubPosition = positionMs
                castSeekTarget = positionMs
                scope.launch { container.lanCasting.seek(positionMs / 1000.0) }
            }
            seatHere -> container.roomSync.seek(positionMs / 1000.0)
            else -> container.playbackCenter.seekTo(positionMs)
        }
    }

    fun toggleTransport() {
        when {
            casting -> scope.launch { container.lanCasting.toggle() }
            seatHere -> container.roomSync.toggle()
            else -> container.playbackCenter.toggle()
        }
    }

    fun previousTrack() {
        if (seatHere) container.roomSync.prev() else container.playbackCenter.previous()
    }

    fun nextTrack() {
        if (seatHere) container.roomSync.next() else container.playbackCenter.next()
    }

    // 错误卡片退场时 content 里已经读不到错误了，留一份最后的内容给它放完动画。
    var lastError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state.error) {
        state.error?.let { lastError = it }
    }

    val showBuffering = rememberShowBuffering(state.isBuffering)

    // 看歌词的页面上屏幕不该自己暗下去。
    val view = LocalView.current
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    val track = state.current
    if (track == null) {
        EmptyPlayer(onBack = onCollapse)
        return
    }

    /* ── 下拉收起 ─────────────────────────────────────────────────
     * 拖动时整页内容跟着往下走；松手时要么超过阈值直接收起，要么弹回原位。
     * 手势本身交给具体样式贴在它认为安全的那块区域（封面 / 顶栏空白处），
     * 因为新样式里歌词和流体画布都在抢竖向滚动。
     * ────────────────────────────────────────────────────────────*/
    val collapseOffset = remember { Animatable(0f) }
    val velocityTracker = remember { VelocityTracker() }
    val density = LocalDensity.current
    val collapseThresholdPx = with(density) { COLLAPSE_DRAG_THRESHOLD.toPx() }
    val collapseFlingPx = with(density) { COLLAPSE_FLING_VELOCITY.toPx() }

    fun onCollapseDrag(amount: Float) {
        scope.launch {
            collapseOffset.snapTo((collapseOffset.value + amount).coerceAtLeast(0f))
        }
    }

    fun onCollapseEnd() {
        val velocity = velocityTracker.calculateVelocity().y
        if (collapseOffset.value > collapseThresholdPx || velocity > collapseFlingPx) {
            onCollapse()
        } else {
            scope.launch {
                collapseOffset.animateTo(0f, tween(220, easing = FastOutSlowInEasing))
            }
        }
    }

    val collapseGesture = Modifier.pointerInput(Unit) {
        detectVerticalDragGestures(
            onDragStart = { velocityTracker.resetTracking() },
            onVerticalDrag = { change, dragAmount ->
                change.consume()
                velocityTracker.addPosition(change.uptimeMillis, change.position)
                onCollapseDrag(dragAmount)
            },
            onDragEnd = ::onCollapseEnd,
            onDragCancel = ::onCollapseEnd,
        )
    }

    /*
     * 页面上的「当前进度」。
     *
     * 投放期间本机是被我们暂停掉的，位置停在下发投放的那一刻；照它画的话进度条会
     * 冻在那里，用户以为投送失败了。所以投放时改取设备上报的进度。
     */
    val castingPositionMs = ((castingAggregate?.positionSeconds ?: 0.0) * 1000).toLong()
    val effectivePositionMs = if (casting) castingPositionMs else state.positionMs
    val shownPosition = scrubPosition ?: effectivePositionMs
    /*
     * 投屏拖完进度条后，等设备真的跟上来了再把控制权交还。
     *
     * 妙播的 seek 是「重新投送」，松手到出声要 1~4 秒。这期间一直显示用户
     * 拖到的那个位置，进度条才不「弹回去再跳过来」。
     *
     * 判据是「设备上报的进度已经接近目标」——差 1.5 秒以内就算追上
     * （轮询 2 秒一次，加上起播抖动，这个容差足够）。
     *
     * **key 只放 `castSeekTarget`**（松手那一刻的目标位置），不要放
     * `scrubPosition`（拖动中每像素都变）或 `castingPositionMs`（每轮轮询
     * 都变）——把它们放进 key 会让这个 effect 不停重启，下面的等待永远走
     * 不到，设备 seek 失败时进度条就永久冻住了。
     *
     * 超时同样必要：设备真的 seek 不成功时，宁可让进度条跳回真实位置，
     * 也不能一直骗用户「正在跳过去」。6 秒覆盖实测最慢的 4 秒。
     */
    LaunchedEffect(castSeekTarget) {
        val target = castSeekTarget ?: return@LaunchedEffect
        if (!casting) {
            castSeekTarget = null
            return@LaunchedEffect
        }
        val deadline = System.currentTimeMillis() + 6_000
        while (System.currentTimeMillis() < deadline) {
            /*
             * 每 200ms 读一次最新的聚合进度（而不是把 `castingPositionMs`
             * 放进 key）：既能及时交还，又不会重启这个 effect。
             */
            val now = ((castingAggregate?.positionSeconds ?: 0.0) * 1000).toLong()
            if (kotlin.math.abs(now - target) < 1_500L) break
            kotlinx.coroutines.delay(200)
        }
        scrubPosition = null
        castSeekTarget = null
    }
    val syncedLyrics = LrcParser.isSynced(state.lyric)
    val currentLyricIndex = if (state.lyric.isEmpty()) {
        -1
    } else {
        state.lyric.indexOfLast { it.timeMs in 1..shownPosition }
    }
    val isFavorite = favorites.contains(track.key)
    val subtitle = subtitleWithLinks(
        track = track,
        linkColor = MaterialTheme.colorScheme.primary,
        onOpenArtist = { platform, id, name -> navigator.openArtist(platform, id, name) },
        onOpenAlbum = { platform, id, name -> navigator.openAlbum(platform, id, name) },
    )

    val uiState = NowPlayingUiState(
        track = track,
        subtitle = subtitle,
        // 投放期间进度与播放态取设备的：本机已经被暂停，照本机画就是错的。
        positionMs = effectivePositionMs,
        shownPositionMs = shownPosition,
        scrubbing = scrubPosition != null,
        durationMs = if (casting) {
            (castingAggregate?.durationSeconds ?: 0.0).let { if (it > 0) (it * 1000).toLong() else state.durationMs }
        } else {
            state.durationMs
        },
        isPlaying = if (casting) castingAggregate?.playing == true else state.isPlaying,
        isBuffering = if (casting) {
            castingAggregate?.state == "TRANSITIONING"
        } else {
            state.isBuffering
        },
        showBuffering = showBuffering,
        trial = state.trial,
        lyrics = state.lyric,
        lyricLoading = state.lyricLoading,
        lyricWordByWord = state.lyricWordByWord,
        lyricSynced = syncedLyrics,
        lyricIndex = currentLyricIndex,
        playMode = playMode,
        route = route,
        canSkip = state.queue.size > 1,
        volume = state.volume,
        sourcePlatform = state.activePlatform,
        hasMultipleSources = track.sources.size > 1,
        inRoom = inRoom,
        roomTogetherText = togetherBadgeText,
        me = container.roomSync.myAccountMember(),
        partner = container.roomSync.otherMember(),
        followingName = following?.name,
        radioLabel = state.radio?.let { "${it.platform.label}电台" },
        isFavorite = isFavorite,
        style = style,
        casting = casting,
        castingText = castingText,
        followers = followerTargets.map { OutputTarget(it.deviceId, it.name) },
        castTargets = castTargets,
    )

    val actions = NowPlayingActions(
        collapse = onCollapse,
        seek = {
            seekTo(it)
            /*
             * 本机 / 房间的 seek 是即时的，松手就能交还控制权；
             * 投屏要等设备跟上来（`seekTo` 里已经留住了 scrub 位置，
             * 由 `LaunchedEffect` 在进度追上后清掉）。
             */
            if (!casting) scrubPosition = null
        },
        scrub = { scrubPosition = it },
        toggle = ::toggleTransport,
        previous = ::previousTrack,
        next = ::nextTrack,
        cyclePlayMode = {
            if (seatHere) {
                container.roomSync.setMode(playMode.next())
            } else {
                container.playbackCenter.cyclePlayMode()
            }
        },
        setVolume = { container.playbackCenter.setVolume(it) },
        openQueue = { showQueue = true },
        openActions = { showActions = true },
        openTogether = {
            // 电台只挡「不在房间时」的入口：旁观设备仍要能打开面板查看房间状态。
            if (state.radio != null && !inRoom) {
                message = "正在听私人电台，请先退出电台再使用「一起听」"
            } else {
                showTogether = true
            }
        },
        openDevices = { showDevices = true },
        openArtist = { platform, id, name -> navigator.openArtist(platform, id, name) },
        openAlbum = { platform, id, name -> navigator.openAlbum(platform, id, name) },
        stopFollow = { container.connectSync.stopFollow() },
        stopRadio = { container.playbackCenter.stopRadio() },
        stopCasting = {
            scope.launch {
                container.lanCasting.release()
                message = "已停止投放"
            }
        },
        /*
         * 断开指定的那一台（对齐桌面端 `detachCast(id)`）。
         *
         * `release(null)` 是全部断开，`release(id)` 只断那一台——多台一起投时
         * 用户可能只想关掉电视、让音箱继续。
         */
        detachCasting = { id ->
            scope.launch {
                if (id == null) {
                    container.lanCasting.release()
                    message = "已停止全部投放"
                } else {
                    container.lanCasting.release(id)
                    val name = castTargets.firstOrNull { it.id == id }?.label
                    message = if (name != null) "已断开「$name」" else "已断开该设备"
                }
            }
        },
        /*
         * 请某台设备停止跟随本机（对齐桌面端 `stopFollower(id)`）。
         *
         * 协议里没有「踢掉跟随者」的专用指令，走的是给对方发 `unfollow`——
         * 和 `ConnectSync` 防循环时用的是同一条路径（见 `castTrack` 那段）。
         */
        stopFollower = { id ->
            scope.launch {
                container.connectSync.requestUnfollow(id)
                val name = followerTargets.firstOrNull { it.deviceId == id }?.name
                message = if (name != null) "已让「$name」停止跟随" else "已停止跟随"
            }
        },
        setStyle = { picked -> scope.launch { container.settings.setNowPlayingStyle(picked) } },
        toggleFavorite = {
            scope.launch {
                runCatching { container.libraryRepository.toggleFavorite(track) }
                    .onSuccess { favorite -> message = if (favorite) "已收藏" else "已取消收藏" }
                    .onFailure { error -> message = error.friendlyMessage() }
            }
        },
    )

    // 雾窗是固定深色画布，系统栏图标不能跟着应用的浅色主题走。
    NowPlayingSystemBars(style)

    Box(
        modifier = Modifier
            .fillMaxSize()
            /*
             * 位移加在**最外层**（连同底色一起）：只挪内容的话，上面空出来的那一条露出的
             * 还是这层不透明的底色，底下那页透不出来。
             */
            .offset { IntOffset(0, collapseOffset.value.roundToInt()) }
            .background(MaterialTheme.colorScheme.background),
    ) {
        /*
         * 命中测试会把落在**空白处**的点击一路透到下面那层（就会点到账号页或列表里的歌）。
         * 在内容底下垫一层只吃点击的挡板：按钮、封面拖动先命中，剩下的空白由它吃掉。
         */
        Box(
            modifier = Modifier
                .matchParentSize()
                .pointerInput(Unit) { detectTapGestures { } },
        )

        AnimatedContent(
            targetState = style,
            transitionSpec = {
                fadeIn(tween(280, easing = FastOutSlowInEasing)) togetherWith
                    fadeOut(tween(280, easing = FastOutSlowInEasing))
            },
            label = "nowPlayingStyle",
        ) { activeStyle ->
            when (activeStyle) {
                NowPlayingStyle.Md3 -> Md3NowPlaying(
                    state = uiState,
                    actions = actions,
                    collapseGesture = collapseGesture,
                    modifier = Modifier.fillMaxSize(),
                )


                /*
                 * 经典：横竖屏都用，但布局不同。
                 *
                 * 横屏是桌面端的原样复刻（左封面 + 右歌词 + 底部控制）；
                 * 竖屏在同一套视觉语言下改成单列（上封面 + 中歌词 + 下控制）——
                 * 具体分叉在 `ClassicNowPlaying` 内部按宽高比判断。
                 *
                 * 早先这里是「竖屏回落另一套样式」，那是错的：用户选了这个样式，
                 * 竖屏却看到另一套视觉，等于样式没生效。
                 */
                NowPlayingStyle.Classic -> ClassicNowPlaying(
                    state = uiState,
                    actions = actions,
                    collapseGesture = collapseGesture,
                    modifier = Modifier.fillMaxSize(),
                )

                NowPlayingStyle.Nebbia,
                NowPlayingStyle.Lumiere,
                NowPlayingStyle.Machi -> WebEffectNowPlaying(
                    effectId = activeStyle.id,
                    state = uiState,
                    actions = actions,
                    collapseGesture = collapseGesture,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        /*
         * 会员共享标识：这一首的取流地址是别人分享的会员换出来的。
         * 换歌时 PlaybackCenter 已清空 sharedBy，所以这里不用自己判断曲目是否变了。
         */
        state.sharedBy?.let { shared ->
            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 58.dp, start = 24.dp, end = 24.dp),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f),
            ) {
                Text(
                    text = "共享 · 这首用的是 ${shared.name} 分享的会员权益",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }

        SnackbarHost(
            hostState = snackbar,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 8.dp, start = 16.dp, end = 16.dp),
        )

        PlaybackErrorCard(
            visible = state.error != null,
            message = lastError.orEmpty(),
            onDismiss = container.playbackCenter::clearError,
            onRetry = {
                container.playbackCenter.clearError()
                container.playbackCenter.playAt(state.index)
            },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                // 让开顶栏（收起箭头、更多）：卡片浮在它下面，不挡这两处操作。
                .padding(start = 16.dp, end = 16.dp, top = 56.dp),
        )
    }

    SnackbarMessages(
        hostState = snackbar,
        message = message,
        onConsumed = { message = null },
    )

    if (showQueue) {
        QueueSheet(
            tracks = state.queue,
            currentIndex = state.index,
            onPlayAt = { index ->
                if (seatHere) {
                    container.roomSync.playAt(index)
                } else {
                    container.playbackCenter.playAt(index)
                }
            },
            onRemoveAt = { index ->
                if (seatHere) {
                    container.roomSync.removeAt(index)
                } else {
                    container.playbackCenter.removeAt(index)
                }
            },
            // 共享队列没有「清空」：那等于把对方正在听的歌也一起抹掉。
            onClear = if (seatHere) null else container.playbackCenter::clearQueue,
            onDismiss = { showQueue = false },
        )
    }

    /*
     * **一级菜单必须排在这里（所有二级面板之前）。**
     *
     * 曲目菜单现在不会在打开二级面板时关闭（见 `TrackActionsSheet` 里那段说明），
     * 而 Compose 的 Dialog 是按挂载顺序叠的——后挂载的在上层。把它写在
     * `ChoiceSheet` / `CastTargetSheet` / `AddToPlaylistSheet` 后面，二级面板
     * 就会被菜单盖住。
     */
    if (showActions) {
        TrackActionsSheet(
            track = track,
            isFavorite = isFavorite,
            activePlatform = state.activePlatform ?: Platform.UNKNOWN,
            onDismiss = { showActions = false },
            qualityLabel = qualityLabel(state.actualQuality ?: quality, state.activePlatform),
            onPickQuality = { showQuality = true },
            onToggleFavorite = {
                scope.launch {
                    runCatching { container.libraryRepository.toggleFavorite(track) }
                        .onSuccess { favorite -> message = if (favorite) "已收藏" else "已取消收藏" }
                        .onFailure { error -> message = error.friendlyMessage() }
                }
            },
            onAddToPlaylist = { showAddToPlaylist = true },
            onSwitchPlatform = { platform ->
                container.playbackCenter.switchPlatform(platform)
                message = "已切换到 ${platform.label}"
            },
            // 投送到设备：只交这一首，本机队列不动（详见 `CastTargetSheet`）。
            onCastToDevice = { showCastTargets = true },
        )
    }

    if (showQuality) {
        ChoiceSheet(
            title = "音质",
            options = state.qualityOptions ?: Quality.entries,
            selected = quality,
            optionLabel = { qualityMenuLabel(it, state.activePlatform) },
            optionSubtitle = { option ->
                val size = state.qualitySizes?.get(option.id)?.let(::formatQualitySize)
                val specLine = listOfNotNull(size, qualitySpec(option)).joinToString(" · ")
                val statusLine = listOfNotNull(
                    "当前设置".takeIf { option == quality },
                    "正在播放".takeIf { option == state.actualQuality },
                ).joinToString(" · ").ifEmpty { null }
                listOfNotNull(specLine, statusLine).joinToString("\n").ifEmpty { null }
            },
            onSelect = { scope.launch { container.settings.setQuality(it) } },
            onDismiss = { showQuality = false },
        )
    }

    if (showCastTargets) {
        CastTargetSheet(
            track = track,
            onDismiss = { showCastTargets = false },
            onMessage = { message = it },
        )
    }

    if (showAddToPlaylist) {
        AddToPlaylistSheet(
            track = track,
            onMessage = { message = it },
            onDismiss = { showAddToPlaylist = false },
        )
    }

    /*
     * 「把声音放到别的设备上」：一个面板、两栏（在线设备 / 局域网）。
     *
     * 原来这里是两个独立的 `ModalBottomSheet`，切换时「关掉一个再弹一个」，
     * 用户看到窗口闪一下。合成 [OutputSheet] 之后切换只是内容区横向滑过去，
     * 窗口本身不动。
     */
    if (showDevices || showLan) {
        OutputSheet(
            onDismiss = {
                showDevices = false
                showLan = false
            },
            onMessage = { message = it },
            initialTab = if (showLan) OutputTab.Lan else OutputTab.Account,
        )
    }

    if (showTogether) {
        TogetherSheet(
            onDismiss = { showTogether = false },
            onMessage = { message = it },
        )
    }
}

/** 缓冲宽限期：进缓冲后等一会儿再亮转圈。 */
@Composable
private fun rememberShowBuffering(isBuffering: Boolean): Boolean {
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(isBuffering) {
        if (isBuffering) {
            delay(BUFFER_GRACE_MS)
            show = true
        } else {
            show = false
        }
    }
    return show
}

@Composable
private fun EmptyPlayer(onBack: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.MusicNote,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(46.dp),
        )
        Spacer(Modifier.height(14.dp))
        Text(text = "还没有正在播放的歌曲", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text(
            text = "去发现或搜索里点一首歌吧。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        OutlinedButton(onClick = onBack) { Text("返回") }
    }
}
