package com.sakura.music.core.lan.miplay

import android.content.Context
import android.util.Log
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.sakura.music.core.lan.LanCastResult
import com.sakura.music.core.lan.LanDevice
import com.sakura.music.core.lan.LanPlayback
import com.sakura.music.core.lan.LanProtocol
import com.sakura.music.core.lan.LanResolved
import com.sakura.music.core.lan.LanRoute
import com.sakura.music.core.lan.LanTarget
import com.sakura.music.core.lan.LanTrackInput
import com.sakura.music.core.lan.LanVolume
import com.sakura.music.core.player.PlaybackRoute
import com.sakura.music.core.player.PlayRequest
import com.sakura.music.data.model.Platform
import com.sakura.music.data.model.Quality
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 一台小米妙播设备（小米电视 / 音箱 / 平板）。
 *
 * ## 和 DLNA、Cast 的根本区别：这个协议没有「把地址交给设备」这一步
 *
 * DLNA 和 Cast 都是「设备自己去拉流」——我们给一个 URL，设备连 CDN 取音频，
 * 手机不参与传输，服务器上行带宽为零。
 *
 * **妙播不是。** 它是一条 WFD（Wi-Fi Display）镜像通道：设备反向连到手机，
 * 手机把音频编码成 AAC、打成 MPEG-TS、再用 RTP 推进去。音频从 CDN 到手机、
 * 再从手机到设备，**手机的 Wi-Fi 要承担整条上行**。
 *
 * 这不是实现取巧，是协议本身如此——参考实现（CozyTing、MiPlayForWindows、
 * sound-share）全部是这个模型。所以 [LanResolved] 里的 `route` 对妙播
 * 没有意义：无论直连还是代理，音频都要先到手机。
 *
 * 代价：
 * - 一首歌的音频会完整下载到手机缓存目录（无损 30~100 MB）；
 * - 编码占 CPU（一首 5 分钟的歌约 3~6 秒）；
 * - 投送期间手机的 Wi-Fi 不能休眠。
 *
 * 收益：能投到只支持妙播的老设备（那台电视的 DLNA 是坏的，Cast 也没开）。
 */
class MiPlayTarget(
    override val device: LanDevice,
    private val context: Context,
    /** 下载音频用。**不带会话 Cookie**——请求打到平台 CDN 上。 */
    private val client: OkHttpClient,
    /** 本机在 Wi-Fi 上的 IPv4 地址。设备要靠它反向连回来，不能猜。 */
    private val localIp: String,
    private val sourceName: String,
    /**
     * 这一次投送**实际**从哪儿取到了音频，回传给封面角标。
     *
     * 三种状态，就这样：
     * - 本地文件（妙播缓存 / 播放器缓存整首都在）→ [PlaybackRoute.Cached]
     * - 联网直连 → [PlaybackRoute.Direct]
     * - 联网经网关 → [PlaybackRoute.Proxy]
     *
     * 为什么投送要自己报：妙播是手机下载整首再编码推流，走的是自己的文件缓存，
     * 不经过 ExoPlayer 的 `CacheDataSource`，`PlaybackRouteTracker` 收不到任何
     * 回调，角标会冻在投放开始前那一刻——实测「投放中一直 CDN，退出后变缓存」。
     */
    private val onRoute: (key: String, route: PlaybackRoute) -> Unit = { _, _ -> },
    /**
     * 从**播放器缓存**读整首音频的工厂；null 表示缓存被关掉了。
     *
     * 妙播要的是一个能随机访问的完整文件，播放器的 `SimpleCache` 给不了
     * （分片 + 索引），所以这里的用法是「读出来、写成裸文件」，而不是直接
     * 把 `DataSpec` 交给 `MediaExtractor`。
     *
     * 由容器注入 `playbackDataSourceFactory`：它已经串好了
     * `CacheDataSource → SakuraDataSource`（缓存未命中自动回源）、
     * 缓存键 `平台:ID:音质`、以及角标上报。妙播复用同一套，
     * 就不必再关心取流细节。
     */
    private val cacheReader: DataSource.Factory? = null,
    /**
     * 这首歌在播放器缓存里是不是**整首**都有。
     *
     * 判「这次投送到底联没联网」唯一可靠的办法。`CacheDataSource` 对调用方
     * 透明：整首命中就读本地，缺的部分自己回源补齐再交出来——两种情况下
     * 读到的字节流完全一样，事后无法区分。
     *
     * 所以必须在读之前问。null 表示拿不到缓存信息，一律按「会联网」算——
     * 宁可标 CDN，也不能把刚下的歌标成缓存。
     */
    private val isFullyCached: ((cacheKey: String) -> Boolean)? = null,
    /** 投送用的音质；拼 `sakura://` URI 时要和本机播放一致，缓存键才对得上。 */
    private val qualityOf: () -> Quality = { Quality.Default },
) : LanTarget {

    /**
     * 曲目在**播放器缓存**里的键：`平台:ID:音质`。
     *
     * 和 `LanTrackInput.key`（`平台:ID`，两段）不是一回事——那个是投送去重用的，
     * 这个是 `sakuraCacheKeyFactory` 从 URI 解出来的缓存键（三段）。
     *
     * 上报角标必须用**这个**：`PlaybackRouteTracker` 的 `currentKey` 就是它，
     * 用错的话 `key == currentKey` 永远为假，界面不会更新——实测就是这样
     * 卡在 CDN 不动的。
     */
    private fun cacheKeyOf(input: LanTrackInput): String =
        PlayRequest(
            platform = Platform.fromId(input.platform),
            id = input.id,
            quality = qualityOf(),
        ).cacheKey

    /**
     * 联网取流时，角标该显示「CDN」还是「中转」。
     *
     * 由解析结果决定：`Direct` = 直连平台 CDN，`Proxy` = CDN 不可用、经网关转发。
     * 两者都是网络，区别只在走没走我们的服务器——用户想知道的是「费不费我的带宽」。
     */
    private fun networkRoute(source: LanResolved): PlaybackRoute =
        if (source.route == LanRoute.Direct) PlaybackRoute.Direct else PlaybackRoute.Proxy

    /** 会话异常结束（设备退出 / 断网）时的通知，交给上层摘设备。 */
    @Volatile
    var onEnded: ((String) -> Unit)? = null

    /**
     * 会话。
     *
     * `@Volatile`：由 `load()` 的协程写入，`status()` / `readVolume()` /
     * `pause()` 从轮询协程和 UI 协程读。不加的话可能读到 null 或半构造的实例。
     */
    @Volatile
    private var session: MiPlaySession? = null

    @Volatile
    private var sessionScope: CoroutineScope? = null

    @Volatile
    private var encoderJob: Job? = null

    /** 当前这首的缓存文件，切歌时删掉。 */
    @Volatile
    private var cachedFile: File? = null

    /** 最近一次 load 的曲目，`status()` 里用来填标题。 */
    @Volatile
    private var current: LanTrackInput? = null

    /**
     * 最近一次解析出的可播放地址，`seek()` 重新投送时要用。
     *
     * `load()` 收到的 `source` 只在那一刻有效（CDN 直链有时效），但它通常
     * 比一首歌长得多，拖动进度条时直接复用比重新解析快得多。真过期了
     * `download()` 会命中本地缓存文件，不会失败。
     */
    @Volatile
    private var lastSource: LanResolved? = null

    /**
     * 只保护「建 / 拆会话」这一段，**不覆盖整首歌的下载和编码**。
     *
     * 覆盖全程的话，`load()` 期间任何 `status()` 调用（轮询每 1.5 秒一次）
     * 都会被堵在锁上，而下载 + 握手要几秒——上层等不到 `status()` 就把它算成
     * 一次轮询失败，连续 5 次（7.5 秒）后直接把这台设备摘掉，用户看到的是
     * 「刚投上就掉了」。
     */
    private val lock = Mutex()

    /**
     * 下一次 [load] 是不是热 seek。
     *
     * [seek] 在调 `load` 之前置真，`load` 里读完就复位。用它决定推流的
     * `runway`：热 seek 时电视缓冲是满的，降到 2 帧免得白等 300ms；
     * 正常投送 / 切歌走冷路径，给满 runway 预热。
     *
     * `@Volatile`：写方是 UI 线程，读方是 `load` 所在的 IO 协程。
     */
    @Volatile
    private var hotSeekNextLoad = false

    @Volatile
    private var closed = false

    @Volatile
    private var playback: LanPlayback? = null

    /* ============================================================
     * LanTarget
     * ============================================================ */

    override suspend fun load(
        input: LanTrackInput,
        source: LanResolved,
        startSeconds: Double,
    ): LanCastResult {
        /*
         * 允许复用同一个 Target 实例重新投送。
         *
         * `release()` 会把 `closed` 置真，而 `LanCasting` 退出投放后**不会**
         * 把 target 从表里删掉（下次扫描时它还是同一台设备）。所以用户
         * 「退出投放 → 再投同一台」走的是同一个实例——不在这里复位的话
         * 第二次投送会立刻失败并报「会话已关闭」，看起来像设备坏了。
         */
        closed = false

        /*
         * 1. 先把音频完整下载到缓存。**在锁外做。**
         *
         * 不能边下边编：`MediaExtractor` 需要一个可随机访问的文件（要读 moov、
         * 要找 sample 表），流式输入它不接受。而 CDN 的直链时效只有几分钟，
         * 分两次请求反而更慢。
         *
         * 下载要几秒到几十秒（无损 30~100 MB），放在锁里的话 `status()` 会被
         * 全程堵住，上层把它算成轮询失败，5 次后直接摘掉这台设备。
         */
        val downloadStartedAt = System.currentTimeMillis()
        val file = try {
            download(input, source)
        } catch (error: Exception) {
            /*
             * 一定要打**异常类型**，不能只打 `message`。
             *
             * 实测投放失败时日志是「下载失败: null」——`message` 为 null 的异常
             * 有整整一族（`SSLException`、`UnknownHostException` 的部分子类、
             * Kotlin 的 `NullPointerException`），只打 message 等于什么都没说，
             * 排查时完全看不出是网络、TLS、还是空指针。
             */
            Log.w(TAG, "${device.name} 下载失败: ${error.javaClass.simpleName}: ${error.message}", error)
            return LanCastResult(
                ok = false,
                route = source.route,
                mime = source.mime,
                mimeSupported = true,
                error = error.message ?: "下载音频失败（${error.javaClass.simpleName}）",
            )
        }
        Log.d(
            TAG,
            "${device.name} 下载阶段耗时 ${System.currentTimeMillis() - downloadStartedAt} ms" +
                "（${file.length() / 1024} KB）",
        )

        /*
         * 整段都放到 IO 线程。
         *
         * `sess.start()` 里会 `Socket().connect()`、`ServerSocket.accept()`、
         * 以及读 `0x0028` 挑战帧——全是阻塞调用。`load()` 是 Compose 从
         * `AndroidUiDispatcher`（主线程）调进来的，不切线程就直接
         * `NetworkOnMainThreadException`（`message` 为 null，日志里只能看到
         * 「下载失败: null」）。
         *
         * `withLock` 放在 `withContext` 里面，顺序不能反：反过来锁会在
         * 主线程上被持有，而锁内的阻塞 IO 会把主线程钉住更久。
         *
         * **`withLock` 换成 `withTimeoutOrNull` + `tryLock`**：见下面那段说明。
         */
        return withContext(Dispatchers.IO) {
            /*
             * 等锁最多 [LOAD_LOCK_TIMEOUT_MS]。
             *
             * 原来是无条件 `lock.withLock {}`：只要有一个 `load()` 卡在
             * 里面（握手、下载、编码启动任一环节），后面所有投送请求都会
             * **永久挂起**——用户看到的是「点了投放没反应，也不报错」，
             * 只能杀进程。
             *
             * `withTimeoutOrNull` 不能直接包 `withLock`：超时会把**持锁方**
             * 一起取消掉（协程取消会穿透到锁内），于是正在进行的投送被误杀。
             * 所以用 `tryLock` 轮询等，超时自己放手，不动持锁方。
             */
            val acquired = withTimeoutOrNull(LOAD_LOCK_TIMEOUT_MS) {
                while (!lock.tryLock()) delay(20)
                true
            } ?: false
            if (!acquired) {
                Log.w(TAG, "${device.name} 等会话锁超时（${LOAD_LOCK_TIMEOUT_MS}ms），放弃本次投送")
                return@withContext LanCastResult(
                    ok = false,
                    route = source.route,
                    mime = source.mime,
                    mimeSupported = true,
                    error = "设备忙，请稍后重试",
                )
            }
            try {
                /*
                 * **下载期间用户可能已经退出投放了。**
                 *
                 * `download()` 在锁外，慢的时候要几秒到十几秒（无损几十 MB）。
                 * 这期间用户完全可能按「退出投放」，`release()` 会把 `closed`
                 * 置真、把会话收掉。
                 *
                 * 不检查的话：下载完成后这里会**重新建一个会话**——用户明明
                 * 已经退出了，电视却又开始播放，而且这个会话没有任何 UI 引用，
                 * 想关都关不掉，只能杀进程。
                 *
                 * 发现 `closed` 就放弃，并且把刚下好的文件留着（下次投这首
                 * 直接命中缓存，不浪费这次带宽）。
                 */
                if (closed) {
                    Log.d(TAG, "${device.name} 下载期间已退出投放，放弃本次投送")
                    return@withContext LanCastResult(
                        ok = false,
                        route = source.route,
                        mime = source.mime,
                        mimeSupported = true,
                        error = "已取消",
                    )
                }
                /*
                 * 封面和歌词在**收旧会话之前**取好。
                 *
                 * 两个理由：
                 * 1. 它们和会话无关，只是两次网络请求，早取就能早推；
                 * 2. 取失败不能影响投送——封面挂了顶多电视上没图，不该让
                 *    整首歌投不出去。所以两个都 `runCatching` 兜住。
                 *
                 * 封面必须在这里同步等（`setMediaInfo` 紧接着就要用），
                 * 但它是一个几 KB 的图片，和音频下载（几十 MB）不在一个量级。
                 */
                val coverBase64 = runCatching { fetchCoverBase64(input.cover) }
                    .getOrElse {
                        Log.d(TAG, "${device.name} 封面取不到（${it.javaClass.simpleName}），只推文字元数据")
                        ""
                    }
                val lyricsBase64 = runCatching { buildLyricsBase64(input) }
                    .getOrElse {
                        Log.d(TAG, "${device.name} 歌词序列化失败（${it.javaClass.simpleName}）")
                        null
                    }

                /*
                 * **会话还活着就只换曲，不要拆掉重连。**
                 *
                 * 这是「切歌要退出再进入」的根因。原来的实现每次都
                 * `stopAndWaitReleased()` + `sess.start()`：拆 socket、断 8899、
                 * 重新握手、等设备回连、重新 OPEN。
                 *
                 * 设备那边看到的是「投放结束 → 新投放开始」，所以电视上会先
                 * 退出播放态再进入——用户说的「先退出这个状态，然后再进入」。
                 * 而桌面端和别家的实现是**会话常驻**，切歌只是
                 * `SET_MEDIA_INFO` + 重置时间轴，设备上的播放卡片一直挂着，
                 * 衔接是连续的。
                 *
                 * 所以：会话健康（STREAMING 且 socket 还在）就复用，只有真的
                 * 断了才重建。判断条件用 `phase == STREAMING`——ERROR/STOPPED
                 * 都意味着这条会话已经不能用了。
                 */
                /*
                 * 封面 / 歌词也走网络，可能几百毫秒。取完之后再确认一次
                 * 「用户还在不在投放」——这期间按退出投放同样会留下一个
                 * 没人管的会话。
                 */
                if (closed) {
                    Log.d(TAG, "${device.name} 取元数据期间已退出投放，放弃本次投送")
                    return@withContext LanCastResult(
                        ok = false,
                        route = source.route,
                        mime = source.mime,
                        mimeSupported = true,
                        error = "已取消",
                    )
                }

                val reuse = session?.takeIf { it.isAlive }

                if (reuse != null) {
                    Log.d(TAG, "${device.name} 复用现有会话换曲（不重连）")
                    /*
                     * 换曲只需要四步，顺序和桌面端一致：
                     * 1. 停掉上一首的编码任务（它还在往队列里推旧曲的 AU）；
                     * 2. 重置时间轴（清已送帧数 + 新的起点）；
                     * 3. 换元数据（歌名/封面/歌词/时长）；
                     * 4. 起新的编码任务。
                     *
                     * **不能调 `stop()`**：那会发 CLOSE、关 socket，等于把会话
                     * 拆了——正是我们要避免的。
                     */
                    /*
                     * **`cancelAndJoin`，不是 `cancel`。**
                     *
                     * `Job.cancel()` 只是「标记为取消」，不等待任务真正退出。
                     * 旧编码任务此刻很可能正挂在 `sess.pushAu()` 里（队列满时
                     * 的背压），取消信号要等它从挂起点恢复才生效——而恢复之后
                     * 它还会把手里那个 AU 推出去。
                     *
                     * 于是新歌的队列里混进旧歌的音频：用户听到「切歌后先响一下
                     * 上一首」。更糟的是 `switchToTrack` 的清队列可能发生在
                     * 旧任务推完之后，那几帧就留在队列里被当新歌播出去。
                     *
                     * `cancelAndJoin` 等它真正结束，保证清队列时队列是静止的。
                     * 这个等待很短（最多一个 AU 的推送时间，约 21ms）。
                     */
                    encoderJob?.cancelAndJoin()
                    encoderJob = null
                    /*
                     * 复用路径也要清理上一首的缓存文件。
                     *
                     * `stopInternal(keep = file)` 会做这件事，但复用路径不走
                     * 它（那会把会话拆掉）。不清理的话，切歌越频繁缓存目录里
                     * 攒的旧文件越多——虽然 `download()` 里有 10 分钟 TTL 兜底，
                     * 但频繁切歌时那 10 分钟里能攒十几首，无损一首几十 MB。
                     *
                     * 这里手动做和 `stopInternal` 一样的事，只是不碰会话。
                     */
                    cachedFile?.takeIf { it != file }?.let { old ->
                        runCatching { old.delete() }
                    }
                    current = input
                    cachedFile = file
                    lastSource = source

                    /*
                     * `switchToTrack` 而不是 `setDuration` + `seekToStart`：
                     * 前者还会**清空推流队列**里上一首残留的 AU。
                     *
                     * 不清的话，新歌的元数据已经推出去（电视上歌名换了），
                     * 但先响出来的是上一首的尾巴——听着像「切歌后先放一下刚才那首」。
                     */
                    reuse.switchToTrack(
                        durationMs = input.durationMs,
                        startMs = (startSeconds * 1000).toLong().coerceAtLeast(0),
                    )
                    reuse.setMediaInfo(
                        title = input.title,
                        artist = input.artist,
                        album = input.album,
                        durationMs = input.durationMs,
                        coverBase64 = coverBase64,
                        lyricsBase64 = lyricsBase64,
                    )
                    Log.d(
                        TAG,
                        "${device.name} 元数据：${input.artist} - ${input.title}" +
                            " | 封面 ${if (coverBase64.isEmpty()) "无" else "${coverBase64.length} 字符"}" +
                            " | 歌词 ${if (lyricsBase64 == null) "无" else "${lyricsBase64.length} 字符"}" +
                            " | 时长 ${input.durationMs} ms",
                    )

                    val reuseScope = sessionScope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO)
                    encoderJob = reuseScope.launch(Dispatchers.IO) {
                        encodeAndPush(reuse, file, input, startSeconds)
                    }

                    playback = LanPlayback(
                        state = "PLAYING",
                        hasMedia = true,
                        title = input.title,
                        artist = input.artist,
                        album = input.album,
                        positionSeconds = startSeconds,
                        durationSeconds = input.durationMs / 1000.0,
                    )
                    return@withContext LanCastResult(
                        ok = true,
                        route = source.route,
                        mime = source.mime,
                        mimeSupported = true,
                    )
                }

                // 换一首就先把上一次的会话收干净：妙播的控制通道是独占的，
                // 设备同一时间只接受一个 8899 连接。
                //
                // `keep = file` 是关键：重投同一首歌时 `download()` 命中的是同一个
                // 缓存路径，不传的话刚拿到的文件会被这一步删掉。
                //
                // 用 `stopAndWaitReleased` 而不是 `stopInternal`：切歌时必须等
                // 设备把旧的 8899 连接放开，否则新连接会和残留状态撞在一起，
                // 设备报 `SafetyAuth is missing authMsg` 直接断开。
                stopAndWaitReleased(keep = file)
                current = input
                cachedFile = file
                // 记下来：`seek()` 重新投送时直接复用，不用再解析一次地址。
                lastSource = source
            try {
                /*
                 * 2. 建会话并走完握手。
                 *
                 * 会话自带一个 scope：编码任务和推流任务都挂在上面，`stop()` 时
                 * 一起取消。用 Target 自己的 scope 而不是上层传入的，是因为一次
                 * 投送的生命周期比一次调用长得多。
                 */
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                sessionScope = scope
                val sess = MiPlaySession(device.address, localIp, sourceName, scope)
                session = sess

                val handshakeStartedAt = System.currentTimeMillis()
                sess.start()
                Log.d(
                    TAG,
                    "${device.name} 握手耗时 ${System.currentTimeMillis() - handshakeStartedAt} ms",
                )

                /*
                 * 3. 从媒体起点开始推，但**时间轴基准要设成续播位置**。
                 *
                 * 妙播的 WFD 通道没有「seek 到某处」的能力，续播靠丢掉前面的
                 * AU 实现（见 `encodeAndPush`）。可时间轴不能跟着归零：
                 * 第 90 秒投送时设备会以为这是第 0 秒，进度条从头发车、
                 * 播完判定也按错误的时长算（一首 4 分钟的歌在第 90 秒投送，
                 * 会被当成「只剩 90 秒」而提前切歌）。
                 *
                 * `seekToStart(startMs)` 同时做两件事：清已送帧数、把
                 * `basePositionUs` 设成起始位置。PTS 从 `basePositionUs` 起算，
                 * 和 TIME_OFFSET 一起构成完整的时间轴。
                 */
                sess.setDuration(input.durationMs)
                /*
                 * `hot` 由 `seek()` 传进来的标记决定：
                 *
                 * - **热 seek**（拖进度条）：链路一直在 streaming、电视缓冲满，
                 *   `runway` 降到 2，不白等 300ms；
                 * - **冷启动**（首次投送 / 切歌）：电视刚握手或新曲目队列空，
                 *   必须给满 runway 预热，否则一开始没数据可播。
                 */
                val hot = hotSeekNextLoad
                hotSeekNextLoad = false
                sess.seekToStart((startSeconds * 1000).toLong().coerceAtLeast(0), hot = hot)

                // 4. 元数据：必须在 PLAY 之后推，此时设备的播放卡片才建立好。
                sess.setMediaInfo(
                    title = input.title,
                    artist = input.artist,
                    album = input.album,
                    durationMs = input.durationMs,
                    coverBase64 = coverBase64,
                    lyricsBase64 = lyricsBase64,
                )
                /*
                 * 打一行元数据摘要。
                 *
                 * 封面和歌词是**静默失败**的：推一个空串设备就当没有，界面上
                 * 只是不显示，不会有任何错误。没有这行日志，出问题时无法区分
                 * 「上游没给封面」「下载失败」「序列化后为空」。
                 */
                Log.d(
                    TAG,
                    "${device.name} 元数据：${input.artist} - ${input.title}" +
                        " | 封面 ${if (coverBase64.isEmpty()) "无" else "${coverBase64.length} 字符"}" +
                        " | 歌词 ${if (lyricsBase64 == null) "无" else "${lyricsBase64.length} 字符"}" +
                        " | 时长 ${input.durationMs} ms",
                )

                // 5. 编码 + 推流（后台）
                encoderJob = scope.launch(Dispatchers.IO) {
                    encodeAndPush(sess, file, input, startSeconds)
                }

                playback = LanPlayback(
                    state = "PLAYING",
                    hasMedia = true,
                    title = input.title,
                    artist = input.artist,
                    album = input.album,
                    positionSeconds = startSeconds,
                    durationSeconds = input.durationMs / 1000.0,
                )

                LanCastResult(ok = true, route = source.route, mime = source.mime, mimeSupported = true)
                } catch (error: Exception) {
                    /*
                     * 同样要打类型：这里也可能是 `NetworkOnMainThreadException`
                     * 这类 `message` 为 null 的异常，只打 message 等于没打。
                     */
                    Log.w(TAG, "${device.name} 投送失败: ${error.javaClass.simpleName}: ${error.message}", error)
                    stopInternal()
                    LanCastResult(
                        ok = false,
                        route = source.route,
                        mime = source.mime,
                        mimeSupported = true,
                        error = error.message ?: error.javaClass.simpleName,
                    )
                }
            } finally {
                /*
                 * 手动 unlock：见上面 `tryLock` 那段说明——不能用 `withLock`，
                 * 否则超时会把持锁方一起取消。
                 */
                lock.unlock()
            }
        }
    }

    /**
     * 预取一首歌的音频到缓存，**不碰会话**。
     *
     * ## 为什么这个比任何微观优化都有效
     *
     * 妙播的起播延迟几乎全在「整首下载」上：一首无损 30~100 MB，家庭 Wi-Fi
     * 下要 3~15 秒。而这一步是**硬性**的——`MediaExtractor` 需要可随机访问的
     * 文件，不能边下边编。所以编码、握手、推流怎么优化都救不了这段等待。
     *
     * 唯一有效的办法是**在用户还没切过去的时候就把文件下好**。用户在听
     * 第 N 首时，后台把第 N+1 首拉到缓存；切歌时 `download()` 直接命中缓存，
     * 起播延迟从「下载 + 编码」变成「编码」，实测能从 8 秒降到 1 秒左右。
     *
     * ## 为什么不用 `load()`
     *
     * `load()` 会建会话、走握手、开始推流——那是「真的投送」。预取只要文件。
     * 用 `load()` 预取会抢走正在播放那台的 8899 连接（独占），把当前会话踢掉。
     *
     * ## 失败完全静默
     *
     * 预取是「顺手帮忙」，失败不该打扰用户：网络断了、CDN 拒绝、磁盘满了，
     * 都只是这次没预取成功，切歌时照常下载。所以这里只打日志、不抛异常。
     *
     * @return 是否真的把文件备好了（缓存命中也算成功）。
     */
    suspend fun prefetch(input: LanTrackInput, source: LanResolved): Boolean {
        return withContext(Dispatchers.IO) {
            /*
             * **预取不上报角标**（`report = false`）。
             *
             * 预取是「顺手把下一首也拉下来」，和用户正在听/正在投的这一首
             * 不是同一首歌；就算碰巧是同一首（重复投送），它的取流结果也不该
             * 盖掉正式投送那一次的结论——实测就是这样出错的：
             *
             *   正式投送 → 缓存只有一部分、回源补齐 → 报 CDN（对的）
             *   紧接着预取 → 缓存已经补齐了 → 报缓存（把 CDN 盖掉了）
             *
             * 用户看到的就是「明明是刚联网下的，角标却写缓存」。
             */
            runCatching { download(input, source, report = false) }
                .onSuccess {
                    Log.d(TAG, "${device.name} 预取完成：${input.title}（${it.length() / 1024} KB）")
                }
                .onFailure {
                    Log.d(TAG, "${device.name} 预取跳过：${input.title}（${it.javaClass.simpleName}）")
                }
                .isSuccess
        }
    }

    /**
     * 下载音频到缓存目录。
     *
     * 文件名用曲目 key 的哈希：同一首歌重投时能命中上一次的缓存，
     * 而不同歌不会互相覆盖。
     *
     * **必须 `withContext(Dispatchers.IO)`。** `suspend` 不等于「不在主线程」——
     * 它只保证可挂起，不保证在哪条线程上恢复。`load()` 是从 Compose 的
     * `AndroidUiDispatcher`（主线程）调进来的，而 `OkHttp.execute()` 是同步阻塞调用，
     * 于是抛 `NetworkOnMainThreadException`。
     *
     * 这个异常的 `message` 是 **null**，所以原来的日志只打出「下载失败: null」，
     * 完全看不出原因——投放失败但界面只说「下载音频失败」，排查时毫无线索。
     */
    /**
     * 妙播**自己**的文件缓存目录。
     *
     * 为什么不直接用播放器那份：妙播要的是「一个能随机访问的完整音频文件」，
     * 而播放器的缓存是 Media3 `SimpleCache`（分片 + 索引数据库），
     * `MediaExtractor.setDataSource(path)` 读不了。
     *
     * 所以分两层：
     * 1. 优先从播放器缓存**拷**一份裸文件过来（[copyFromPlayerCache]）——
     *    本机播过的歌投送时零流量；
     * 2. 缓存里没有才真的联网下载。
     */
    private suspend fun download(
        input: LanTrackInput,
        source: LanResolved,
        /** 是否把取流结果上报给角标。预取传 false（见 [prefetch]）。 */
        report: Boolean = true,
    ): File =
        withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "miplay").apply { mkdirs() }
            /*
             * 清缓存时**跳过正在用的那个文件**。
             *
             * `cachedFile` 正被编码器读着（`MediaExtractor` 持有它的 fd）。
             * 在 Linux 上删掉一个已打开的文件不会立刻报错——inode 还在，
             * 读取继续成功——但下次 `download()` 会发现文件不见了要重下，
             * 而这一次的编码已经用的是「一个已经没有目录项的文件」，
             * 出问题时完全无法解释。
             *
             * 这里只删「过期且不是当前文件」的。
             */
            val inUse = cachedFile?.absolutePath
            dir.listFiles()?.forEach { f ->
                if (f.absolutePath == inUse) return@forEach
                if (System.currentTimeMillis() - f.lastModified() > CACHE_TTL_MS) f.delete()
            }

            val suffix = source.mime.substringAfter('/', "mp3")
            /*
             * 文件名必须**带上音质**。
             *
             * 原来只用 `input.key.hashCode()`（`平台:ID`），换音质之后会命中
             * 旧档位的文件：用户把设置从「极高」改成「无损」，投送出去的还是
             * 极高那一份，而且因为命中缓存，日志看起来一切正常，很难发现。
             *
             * `cacheKeyOf` 是 `平台:ID:音质`，和播放器缓存同一个键，天然区分档位。
             *
             * 用 `hashCode` 而不是原字符串做文件名：`平台:ID` 里可能带 `/`、`?`
             * 这类在部分文件系统上非法的字符。碰撞概率可以接受——真撞上了
             * 也只是这一首没命中缓存、重下一遍，不会放错歌（下面还有时长/大小校验）。
             */
            val file = File(dir, "${cacheKeyOf(input).hashCode().toUInt().toString(16)}.$suffix")

            // 命中妙播自己的文件缓存：本地文件，直接编码，不联网。
            if (file.length() > 0) {
                Log.d(TAG, "${device.name} 音频命中缓存 ${file.length() / 1024} KB，跳过下载")
                if (report) onRoute(cacheKeyOf(input), PlaybackRoute.Cached)
                return@withContext file
            }

            /*
             * 妙播自己的缓存没有，看**播放器的缓存**里有没有——本机刚播过这首。
             *
             * 两套缓存原来是完全隔离的：本机播一遍（下载了整首），再投送同一首
             * 还要从头下一遍，用户白等十几秒、白费一次流量。这里把它接上。
             *
             * 整首都在 → 缓存（不联网）；只有一部分 → 读的过程会回源补齐，
             * 按网络算。判断在 [copyFromPlayerCache] 里做。
             */
            if (copyFromPlayerCache(input, source, file, report)) {
                Log.d(TAG, "${device.name} 从播放器缓存取到 ${file.length() / 1024} KB")
                return@withContext file
            }

            val startedAt = System.currentTimeMillis()
            val builder = Request.Builder().url(source.url).get()
            source.headers.forEach { (k, v) -> builder.header(k, v) }

            /*
             * **先写临时文件，下完再原子改名。**
             *
             * 直接写 `file` 有两个问题：
             *
             * 1. **中断留半截**：网络断在 60% 时目标文件已经非空，下次
             *    `file.length() > 0` 判定命中缓存，直接拿一个截断的音频去
             *    `MediaExtractor`——报错位置和真实原因（下载失败）完全对不上。
             * 2. **并发写坏**：预取（`prefetch`）和正式投送（`load`）可能同时
             *    下载同一首歌，两个 `outputStream` 写同一路径，字节交错，
             *    结果是两个都不完整的垃圾。
             *
             * 临时文件名带随机后缀，避免两个并发下载互相踩临时文件；
             * `renameTo` 在同目录内是原子的，读的一方要么看到旧文件、
             * 要么看到完整的新文件，不会看到中间态。
             */
            val tmp = File(dir, "${file.name}.${System.nanoTime()}.part")
            try {
                client.newCall(builder.build()).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw MiPlayException("下载音频失败：HTTP ${response.code}")
                    }
                    val body = response.body ?: throw MiPlayException("下载音频失败：响应为空")
                    tmp.outputStream().use { out -> body.byteStream().copyTo(out) }
                }
                if (tmp.length() == 0L) throw MiPlayException("下载音频失败：文件为空")
                /*
                 * 改名失败通常意味着另一个并发下载已经先完成了（目标已存在
                 * 且我们覆盖不掉）。那种情况直接用已有的那个——它也是完整的。
                 */
                if (!tmp.renameTo(file)) {
                    Log.d(TAG, "${device.name} 改名失败（可能有并发下载先完成了），复用已有文件")
                    tmp.delete()
                    if (file.length() == 0L) throw MiPlayException("下载音频失败：目标文件不可用")
                }
            } catch (error: Exception) {
                // 半截的临时文件必须清掉，否则会在缓存目录里越攒越多。
                tmp.delete()
                throw error
            }
            /*
             * 下载耗时是**起播延迟的大头**。
             *
             * 妙播必须先有完整文件才能起编码器（`MediaExtractor` 要随机访问），
             * 所以这首曲子真正出声要等「下载 + 编码启动」。打这行日志是为了
             * 下次用户说「加载好慢」时能一眼看出是网络慢还是编码慢，不用猜。
             */
            Log.d(
                TAG,
                "${device.name} 音频下载 ${file.length() / 1024} KB 用了 " +
                    "${System.currentTimeMillis() - startedAt} ms",
            )
            /*
             * 真的联网下了一遍——角标是「CDN」。
             *
             * `source.route` 可能是中转（网关），那也属于「不是本地缓存」，
             * 但对用户来说「字节来自网络」这件事是一样的，统一报 Direct。
             * 真要区分直连和中转，`LanResolved.route` 在投送开始时就能判出来，
             * 不必等下载完成——这里只负责把「有没有联网」这个事实落定。
             */
            if (report) onRoute(cacheKeyOf(input), networkRoute(source))
            file
        }

    /**
     * 从播放器缓存里取整首音频，写成妙播要的裸文件。
     *
     * ## 为什么要拷一份，不能直接读
     *
     * `MediaExtractor.setDataSource` 要一个**能随机访问的文件**（它要 seek 到
     * 关键帧、读 moov 等索引结构）。播放器的缓存是 Media3 `SimpleCache`：
     * 内容按块存在多个 span 文件里，靠 `CachedContentIndex` 数据库串起来，
     * 没有一个对应的实体文件路径。所以只能「读出来、落成文件」。
     *
     * ## 为什么必须**先问缓存**，不能「读完再看」
     *
     * `CacheDataSource` 对调用方是透明的：命中缓存读的是本地 span，
     * 没命中就**自己回源**把字节写进缓存再交出来——两种情况读起来一模一样。
     * 所以「读到了字节」证明不了「没联网」。
     *
     * 早期版本就是错在这里：拷完一律报「缓存」，于是**没听过的歌**也显示
     * 缓存（实际是刚下的）。用户看到的是「角标先闪一下 CDN，然后变成缓存」。
     *
     * 现在改成**投送前先量一遍缓存里已有多少字节**：
     * - 整首都在 → 真的没联网，报 [PlaybackRoute.Cached]；
     * - 只有一部分或没有 → 读的过程会联网补齐，报 [PlaybackRoute.Direct]。
     *
     * @return true = 已经拿到完整文件；false = 没取到，调用方照常联网下载。
     */
    private suspend fun copyFromPlayerCache(
        input: LanTrackInput,
        source: LanResolved,
        target: File,
        /** 是否上报角标；预取传 false。 */
        report: Boolean,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val factory = cacheReader ?: return@withContext false
            /*
             * URI 必须和本机播放时用的一模一样，否则缓存键对不上
             * （键是 `平台:ID:音质`，由 `sakuraCacheKeyFactory` 从 URI 里解）。
             * 音质也要一致——不同音质是不同的缓存条目。
             */
            val request = PlayRequest(
                platform = Platform.fromId(input.platform),
                id = input.id,
                quality = qualityOf(),
            )
            /*
             * 投送前先问：这首歌在播放器缓存里是不是**整首**都有。
             *
             * 这是唯一能区分「这次真的没联网」和「读的过程中联网补齐了」的办法
             * ——`CacheDataSource` 对调用方透明，两种情况的读取行为完全一样。
             *
             * 判据由容器注入（`isFullyCached`），它拿 `SimpleCache` 的
             * span 信息算「从 0 开始连续覆盖了多少字节」，和整首长度比。
             */
            val fullyCached = isFullyCached?.invoke(request.cacheKey) == true
            val spec = DataSpec(request.uri())
            val tmp = File(target.parentFile, "${target.name}.${System.nanoTime()}.part")
            var dataSource: DataSource? = null
            try {
                dataSource = factory.createDataSource()
                val length = dataSource.open(spec)
                /*
                 * 长度未知（分块传输）也照读：读不到 EOF 为止。
                 * 拿长度只是为了提前判一个显然不可能的情况。
                 */
                if (length == 0L) return@withContext false
                var total = 0L
                tmp.outputStream().use { out ->
                    val buffer = ByteArray(COPY_BUFFER_SIZE)
                    while (true) {
                        val read = dataSource.read(buffer, 0, buffer.size)
                        if (read == C.RESULT_END_OF_INPUT) break
                        if (read <= 0) continue
                        out.write(buffer, 0, read)
                        total += read
                    }
                }
                /*
                 * **只判「读到了东西」，不拿 `length` 做等值比较。**
                 *
                 * `open()` 返回的是**本次 DataSpec 声明的可读长度**，不是
                 * 「整首有多长」：分块传输时它是 `C.LENGTH_UNSET`，某些
                 * CDN 只声明一段范围。用 `total != length` 判会误杀
                 * 完整的数据——那会让每次都白拷一遍再回退到联网下载，
                 * 白白多等一次下载的时间。
                 *
                 * 真正要防的是「读到的比缓存里应有的少」，那个由
                 * 调用方拿 `file.length()` 和编码器能否解析来兜底。
                 */
                if (total <= 0L) {
                    Log.d(TAG, "播放器缓存没读到字节，改走下载")
                    tmp.delete()
                    return@withContext false
                }
                /*
                 * 读到的比声明的少，说明回源中途断了。
                 * 这是真·不完整，不能拿去编码。
                 */
                if (length > 0L && total < length) {
                    Log.d(TAG, "播放器缓存取到 $total/$length 字节，不完整，改走下载")
                    tmp.delete()
                    return@withContext false
                }
                if (!tmp.renameTo(target)) {
                    tmp.delete()
                    return@withContext false
                }
                /*
                 * 拷完了。**整首都在缓存里**才是「缓存」，否则这次读取过程中
                 * 已经联网补齐了，按网络算（直连还是中转由解析结果决定）。
                 */
                if (fullyCached) {
                    if (report) onRoute(cacheKeyOf(input), PlaybackRoute.Cached)
                } else {
                    Log.d(TAG, "${device.name} 缓存只有一部分，读取时已回源补齐，按网络计")
                    if (report) onRoute(cacheKeyOf(input), networkRoute(source))
                }
                true
            } catch (error: Exception) {
                // 缓存没命中且回源也失败（比如离线）：交给联网下载去报真正的错。
                Log.d(TAG, "从播放器缓存取流失败：${error.message}")
                tmp.delete()
                false
            } finally {
                runCatching { dataSource?.close() }
            }
        }

    /* ============================================================
     * 封面 / 歌词
     * ============================================================ */
    /**
     * 取封面并转成 base64（不带 data URL 前缀）。
     *
     * ## 为什么是 base64 而不是 URL
     *
     * `SET_MEDIA_INFO` 里有两个封面字段：`mCoverUrl` 和 `mArt`。
     *
     * - `mCoverUrl` 我们**发空串**——它是给设备自己去下载用的，而 CDN 直链
     *   通常带时效和防盗链，电视那边既没有 Cookie 也可能不在同一网络策略下，
     *   十有八九拉不到，界面上就是一个灰块；
     * - `mArt` 是**内联的 base64**，设备直接拿内存里的字节解码，不依赖网络。
     *
     * 所以走 `mArt`。
     *
     * ## 前缀必须剥掉
     *
     * 上游给的封面可能是 data URL（`data:image/jpeg;base64,/9j/4AAQ...`）。
     * 设备拿到带前缀的串会当成坏数据，封面不显示。桌面端的 `stripDataUrl`
     * 就是干这件事的——这里做同样的处理。
     *
     * @return base64 字符串；没有封面或取失败时返回空串（不是 null，
     *   调用方直接塞进 JSON，空串等价于「没有」）。
     */
    private fun fetchCoverBase64(coverUrl: String?): String {
        val raw = coverUrl?.trim().orEmpty()
        if (raw.isEmpty()) return ""

        // 已经是 base64 / data URL：不用再下载
        if (raw.startsWith("data:", ignoreCase = true)) return stripDataUrl(raw)
        if (!raw.startsWith("http://") && !raw.startsWith("https://")) {
            // 既不是 URL 也不是 data URL：可能是上游直接给了裸 base64
            return raw
        }

        val request = Request.Builder().url(raw).get().build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                Log.d(TAG, "${device.name} 封面 HTTP ${response.code}：$raw")
                return ""
            }
            val body = response.body ?: return ""
            val bytes = body.bytes()
            if (bytes.isEmpty()) return ""
            /*
             * 大小上限：`SET_MEDIA_INFO` 是一帧，协议头里的 payloadLen 是 u32，
             * 理论上能到 4MB，但设备的解析器不一定吃得下大图。封面 1MB 以内
             * 足够（1080p 的 JPEG 通常 100~300KB），超过就放弃——一张图不值得
             * 让元数据帧失败、进而拖累整个投送。
             */
            if (bytes.size > MAX_COVER_BYTES) {
                Log.d(TAG, "${device.name} 封面太大（${bytes.size} 字节），跳过")
                return ""
            }
            return android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        }
    }

    /**
     * 剥掉 `data:image/xxx;base64,` 前缀。
     *
     * 和桌面端 `stripDataUrl` 同一逻辑：找 `base64,` 并取它之后的部分。
     * 不按 `,` 直接切是因为 MIME 里也可能带参数（`data:image/svg+xml;charset=utf-8,`
     * 这种没有 base64 的就不是我们要的），而 `base64,` 是唯一可靠的分隔点。
     */
    private fun stripDataUrl(value: String): String {
        val index = value.indexOf("base64,")
        return if (index >= 0) value.substring(index + 7) else value
    }

    /**
     * 把歌词行序列化成 base64(UTF-8 LRC)。
     *
     * 设备只认 `[mm:ss.xx]文本` 这种标准 LRC，自己按时间滚动。逐字歌词
     * （YRC/QRC）和 JSON 它都不认，所以要把已经解析好的 [LyricLine] 反向
     * 序列化回去。
     *
     * 没有歌词时返回 null（**不是空串**）：`sendMediaInfo` 里对 null 的处理是
     * 「不发 `mLrc` 这个 key」，而发空串会让设备预留出歌词区却不填内容，
     * 界面上是一块空白。
     */
    private fun buildLyricsBase64(input: LanTrackInput): String? {
        if (input.lyric.isEmpty()) return null
        val lrc = com.sakura.music.core.player.LrcParser.toLrc(input.lyric)
        if (lrc.isBlank()) return null
        return android.util.Base64.encodeToString(
            lrc.toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP,
        )
    }

    /**
     * 编码并推流。
     *
     * `startSeconds` 的处理：妙播没有「从第 N 秒开始」的命令，WFD 通道只能从
     * 媒体起点推。所以续播靠**丢掉前 N 秒对应的 AU** 实现——按 AU 时长算出
     * 要丢多少个，直接跳过。这比「推完再 seek」快得多，也不会有前奏漏出来。
     *
     * 顺序上有个坑：AU 时长依赖采样率，而采样率要等解码器吐第一帧才知道。
     * 所以跳过数**必须在 `onFormat` 里算**——那是第一个 AU 产出之前唯一能拿到
     * 采样率的时机。放在 `onAu` 里算的话前几个 AU 已经推出去了。
     */
    private suspend fun encodeAndPush(
        sess: MiPlaySession,
        file: File,
        input: LanTrackInput,
        startSeconds: Double,
    ) {
        try {
            var skipAus = 0
            var encoded = 0
            /*
             * 记下起编码的时刻，第一帧产出时算出「编码启动耗时」。
             *
             * 这是用户按下投放之后，**除下载之外的第二个等待段**：解码器要
             * 打开文件、读 moov、找第一帧、初始化编码器。实测几百毫秒到两秒。
             */
            val encodeStartedAt = System.currentTimeMillis()
            var firstAuLogged = false

            val result = MiPlayEncoder().encode(
                file = file,
                /*
                 * 让解封装器直接跳到起点，而不是「解码全部再丢前面」。
                 *
                 * 这是起播延迟的真正大头：原来 seek 到 2 分 33 秒要把前 153 秒
                 * 完整解码+编码一遍（实测 16~23 秒），期间设备收不到任何音频。
                 * 用 `seekTo` 之后只剩关键帧对齐的误差，由 `skipAus` 补丢。
                 */
                startUs = (startSeconds * 1_000_000).toLong().coerceAtLeast(0),
                onFormat = { sampleRate, channelCount, actualStartUs ->
                    sess.setSampleRate(sampleRate, channelCount)
                    /*
                     * `skipAus` 是**关键帧对齐的补偿量**。
                     *
                     * `seekTo` 跳到目标之前最近的关键帧，实际起点会比
                     * `startSeconds` 早 0~2 秒。这段多出来的音频要丢掉，
                     * 否则声音从比用户要求更早的位置开始。
                     *
                     * 只丢几十帧（关键帧间隔 / 每帧 21ms），开销可以忽略——
                     * 和原来「丢 7000 帧」完全不是一回事。
                     */
                    val targetUs = (startSeconds * 1_000_000).toLong().coerceAtLeast(0)
                    val auUs = 1_000_000.0 * 1024 / sampleRate
                    skipAus = (((targetUs - actualStartUs) / auUs).toInt()).coerceAtLeast(0)
                    Log.d(
                        TAG,
                        "${device.name} 编码启动 ${System.currentTimeMillis() - encodeStartedAt} ms" +
                            "（${sampleRate}Hz ${channelCount}ch，" +
                            "目标 ${startSeconds.toInt()}s，实际 ${actualStartUs / 1000}ms，" +
                            "补丢 $skipAus 帧）",
                    )
                },
                onAu = { au ->
                    if (!firstAuLogged) {
                        firstAuLogged = true
                        Log.d(
                            TAG,
                            "${device.name} 首帧推送 ${System.currentTimeMillis() - encodeStartedAt} ms" +
                                "（${au.size} 字节）",
                        )
                    }
                    if (skipAus > 0) {
                        skipAus--
                    } else {
                        sess.pushAu(au)
                    }
                    encoded++
                },
            )

            sess.markSourceEnded()
            Log.d(
                TAG,
                "${device.name} 编码结束：${result.auCount} AU @ ${result.sampleRate}Hz，" +
                    "实际推送 ${encoded} 帧（跳过 ${(startSeconds * 1000).toInt()}ms 前奏）",
            )
        } catch (error: Exception) {
            /*
             * 编码失败必须通知上层。
             *
             * `closed` 为真说明是**我们自己**在收尾（用户退出投放 / 切歌），
             * 这时不该报错——上层已经在做下一件事了，再塞一条「编码失败」
             * 会让界面闪一下错误提示。
             *
             * 但 `closed == false` 时一定要通知：编码器抛错（文件损坏、
             * 不支持的编码）而推流循环还在等 AU，会话处于半死状态，
             * 上层不知道就只能一直干等，看起来像「卡住了」。
             */
            /*
             * 取消（切歌 / 退出投放）不是失败，**不能报给上层**。
             *
             * 切歌时 `stopInternal()` 会 cancel 编码协程，`MediaCodec` 里的
             * 阻塞调用立刻抛 `StandaloneCoroutine was cancelled`。原来这里
             * 只看 `closed`，而 `closed` 是「整个 Target 已释放」的标记——
             * 切歌时它还是 false，于是被当成真的编码失败：
             *
             * 1. 日志打出「编码失败: StandaloneCoroutine was cancelled」；
             * 2. 调 `onEnded` → `dropRenderer` → **把设备从投放列表里摘掉**。
             *
             * 用户看到的正是「投上去没问题，一切歌就退出」。
             *
             * `CancellationException` 是协程取消的正常信号，必须原样吞掉。
             */
            if (error is kotlinx.coroutines.CancellationException) {
                Log.d(TAG, "${device.name} 编码协程被取消（切歌或退出投放），属正常")
                return
            }
            if (!closed) {
                Log.w(TAG, "${device.name} 编码失败: ${error.javaClass.simpleName}: ${error.message}")
                onEnded?.invoke(error.message ?: "编码失败")
            }
        }
    }

    /*
     * 播放控制三个方法都要切到 IO 线程。
     *
     * `resume()` / `pause()` 内部都发一帧到 8899（`CMD_RESUME` / `CMD_PAUSE`），
     * 是阻塞 socket 写。UI 从 `rememberCoroutineScope()`（主线程）直接调就会抛
     * `NetworkOnMainThreadException`——用户点暂停，电视毫无反应，日志里只有一行
     * 「写帧失败」。和 `setVolume` 是同一个根因。
     */
    override suspend fun play() {
        withContext(Dispatchers.IO) { session?.resume() }
        playback = playback?.copy(state = "PLAYING")
    }

    override suspend fun pause() {
        withContext(Dispatchers.IO) { session?.pause() }
        playback = playback?.copy(state = "PAUSED_PLAYBACK")
    }

    override suspend fun stop() {
        withContext(Dispatchers.IO) { stopInternal() }
        playback = playback?.copy(state = "STOPPED", hasMedia = false)
    }

    /**
     * 拖动进度条。
     *
     * ## 妙播没有 seek 命令，但「重投」等价于 seek
     *
     * WFD 通道只有一条单向 RTP 音频流，`SET_POSITION(0x0056)` 只是「上报
     * 进度给设备显示」，**不会让设备跳转**。
     *
     * 但 [load] 本来就支持从任意位置起投（`startSeconds`）——续播功能用的
     * 就是它：解码时跳过前 N 秒对应的 AU，只推后面的。所以拖动进度条的
     * 实现就是**用新的起点重新投一次**。
     *
     * ## 代价，以及为什么可以接受
     *
     * - 要重新走一遍握手（约 0.3 秒）和编码启动（约 0.5 秒）；
     * - 音频文件通常已经在缓存里（`download()` 命中），不会重新下载；
     * - 总共 1 秒左右静音，然后从目标位置继续放。
     *
     * 这比「拖不动」好得多：用户拖了进度条，等一秒后音乐从那里继续，
     * 是符合直觉的；而空操作会让人以为播放器坏了。
     *
     * ## 频繁拖动怎么办
     *
     * 滑杆的 `onValueChangeFinished` 只在手指抬起时触发一次，所以不会
     * 拖一下就重投一次。但如果用户连续快拖几次，会有多次重投排队——
     * [load] 内部的 `lock` 保证它们串行执行，最后一次生效。
     */
    override suspend fun seek(seconds: Double) {
        val input = current ?: return
        val source = lastSource ?: return
        val target = seconds.coerceIn(0.0, maxOf(0.0, input.durationMs / 1000.0))
        Log.d(TAG, "${device.name} seek → ${target.toInt()}s（重新投送）")
        /*
         * 标记这次 `load` 是**热 seek**（拖动进度条）。
         *
         * `load()` 是接口方法（`LanTarget`），不能加参数，所以用成员字段传递。
         * 热 seek 时链路一直在 streaming、电视缓冲是满的，`runway` 会降到 2
         * ——不降的话每拖一次进度条都要白等 300ms 预热。
         *
         * 在 `finally` 里复位，避免污染下一次真正的投送。
         */
        hotSeekNextLoad = true
        try {
            runCatching { load(input, source, target) }
                .onFailure { Log.w(TAG, "${device.name} seek 重新投送失败: ${it.javaClass.simpleName}: ${it.message}") }
        } finally {
            hotSeekNextLoad = false
        }
    }

    override suspend fun status(): LanPlayback? {
        val sess = session ?: return playback
        if (sess.phase == MiPlaySession.Phase.ERROR) {
            throw java.io.IOException(sess.error ?: "妙播会话已断开")
        }
        if (sess.phase == MiPlaySession.Phase.STOPPED) {
            throw java.io.IOException("妙播会话已结束")
        }

        val current = current ?: return playback
        val position = sess.positionMs() / 1000.0
        val duration = if (sess.durationSeconds() > 0) {
            sess.durationSeconds()
        } else {
            current.durationMs / 1000.0
        }

        val state = when {
            sess.finished -> "STOPPED"
            sess.paused -> "PAUSED_PLAYBACK"
            else -> "PLAYING"
        }
        return LanPlayback(
            state = state,
            hasMedia = true,
            title = current.title,
            artist = current.artist,
            album = current.album,
            positionSeconds = position,
            durationSeconds = duration,
        ).also { playback = it }
    }

    /**
     * 读音量。
     *
     * 妙播**没有独立的静音状态**——`SET_VOLUME` 只有音量值，「静音」就是把音量
     * 设成 0。所以 `mute` 只能按「音量为 0」推断，这和真实设备的行为一致
     * （用户用遥控器调到 0，我们看到的也是 0）。
     */
    override suspend fun readVolume(): LanVolume {
        val sess = session ?: return LanVolume.Unknown
        val v = sess.volume ?: return LanVolume.Unknown
        return LanVolume(volume = v, mute = v == 0)
    }

    /**
     * 设音量。
     *
     * **必须切到 IO 线程。**
     *
     * 整条链路（`MiPlayTarget.setVolume` → `MiPlaySession.setVolume` →
     * `MiPlayControl.setVolume` → `writeFrame` → `OutputStream.write`）都是
     * 同步阻塞的 socket 写。而 UI 侧用的是 `rememberCoroutineScope()`，
     * 它跑在 Compose 的**主线程** dispatcher 上——直接调就会抛
     * `NetworkOnMainThreadException`。
     *
     * 实测症状（2026-12）：点「取消静音」时日志是
     *
     *     SET_VOLUME 50
     *     写帧失败（0xc）: NetworkOnMainThreadException: null
     *
     * 也就是**音量根本没发出去**。这比「调不动」更隐蔽——滑杆跟着动了，
     * 设备毫无反应。
     */
    override suspend fun setVolume(percent: Int) {
        val sess = session ?: return
        // 「静音前的音量」由 `MiPlaySession` 维护（它才知道设备当前真实值），
        // 这里不再存第二份——两份状态迟早会不一致。
        withContext(Dispatchers.IO) {
            sess.setVolume(percent.coerceIn(0, 100))
        }
    }

    override suspend fun setMuted(mute: Boolean) {
        val sess = session ?: return
        withContext(Dispatchers.IO) { sess.setMuted(mute) }
    }

    override suspend fun release() {
        closed = true
        stopInternal()
    }

    /**
     * 收掉会话和编码任务。
     *
     * 顺序有讲究：先停编码（它会继续 `pushAu`），再停会话（它会关 socket），
     * 最后删缓存文件。反过来的话编码任务会往一个已经关闭的队列里推，
     * 虽然不会抛，但白跑一遍完整解码。
     *
     * @param keep 不要删的缓存文件。
     *
     * **切歌 / 重投同一首时必须传。** 缓存文件名是按曲目 key 的哈希算的，
     * 同一首歌第二次投送时 `download()` 直接命中缓存返回**同一个路径**；
     * 此时无脑 `cachedFile?.delete()` 会把刚拿到的文件当场删掉，接下来
     * 编码器打开文件失败——表现是「第二遍投同一首歌，连上了但一点声音都没有，
     * 日志里是 FileNotFoundException」。
     */
    private fun stopInternal(keep: File? = null) {
        /*
         * 先置 `closed`，再 cancel 编码协程。
         *
         * 顺序不能反：cancel 会让编码协程立刻抛 `CancellationException`，
         * 那个 catch 块会读 `closed` 决定要不要报错。先 cancel 后置位的话，
         * 中间有一个极短的窗口 `closed` 还是 false，误报仍然可能发生。
         *
         * 注意 `load()` 开头会把 `closed` 复位成 false（允许复用同一个
         * Target 重新投送），所以这里置真不会影响下一次投送。
         */
        closed = true
        runCatching { encoderJob?.cancel() }
        encoderJob = null
        runCatching { session?.stop() }
        session = null
        runCatching { sessionScope?.cancel() }
        sessionScope = null
        val old = cachedFile
        if (old != null && old != keep) runCatching { old.delete() }
        cachedFile = null
    }

    /**
     * 收掉上一次的会话，并**等到设备真正放开 8899 端口**。
     *
     * ## 为什么必须等
     *
     * 妙播控制通道同一时间只接受一个连接。`stopInternal()` 里的
     * `session.stop()` 是把 CLOSE 帧扔到一个独立 scope 里异步发的
     * （不能等，否则 UI 会卡），然后立刻 `cleanup()` 关掉本地 socket。
     *
     * 于是切歌时会出现这个竞态：
     *
     * 1. 我们关掉旧 socket，CLOSE 帧可能还没发出去、或发出了但设备还没处理；
     * 2. 紧接着 `connect()` 建新连接；
     * 3. 设备侧旧的握手状态还没清干净，新连接到达时它把两段状态混在一起，
     *    报 `SafetyAuth is missing authMsg` 并断开。
     *
     * 桌面端没有这个问题，因为它的 `stop()` 是 `await` 的（Node 的
     * `socket.end()` 之后事件循环还会跑完 CLOSE 的写操作），而安卓这里
     * 是 fire-and-forget。
     *
     * 实测：切歌必现「投上去没问题，一切歌就退出」。
     *
     * 等待时间取 250ms：CLOSE 是一帧几十字节，局域网内一个 RTT 通常
     * < 10ms，250ms 足够让设备处理完并释放端口，又短到用户察觉不到。
     */
    private suspend fun stopAndWaitReleased(keep: File? = null) {
        stopInternal(keep = keep)
        kotlinx.coroutines.delay(HANDSHAKE_SETTLE_MS)
    }

    companion object {
        private const val TAG = "MiPlayTarget"

        /** 缓存文件保留 10 分钟。超过就是上次投送残留的，删掉腾空间。 */
        private const val CACHE_TTL_MS = 10 * 60 * 1000L

        /**
         * 从播放器缓存拷文件时的读缓冲。
         *
         * 64 KB 是 OkHttp / 文件系统的常见块大小，再大对拷贝速度没有帮助，
         * 反而占内存——投送可能同时在几台设备上跑。
         */
        private const val COPY_BUFFER_SIZE = 64 * 1024

        /**
         * 等会话锁的上限。
         *
         * 投送本身可能很慢（无损几十 MB 要下十几秒），所以不能设太短；
         * 但也不能无限等——一次卡死会让后面所有投送永久挂起，
         * 用户看到的是「点了投放没反应，也不报错」。
         *
         * 45 秒：覆盖一次最坏情况的无损下载 + 握手 + 编码启动，还留了余量。
         */
        private const val LOAD_LOCK_TIMEOUT_MS = 45_000L

        /**
         * 收掉旧会话后等设备释放 8899 端口的时长。
         *
         * 太短（<100ms）设备还没处理完 CLOSE，新连接会撞上残留的握手状态；
         * 太长会让切歌明显卡顿。250ms 在实测里足够，用户察觉不到。
         */
        private const val HANDSHAKE_SETTLE_MS = 250L

        /**
         * 封面上限 1 MB。
         *
         * `SET_MEDIA_INFO` 是一帧，base64 之后体积会再涨 33%。1MB 原图 →
         * 约 1.33MB 的 JSON 字符串，仍然在协议 4MB 的 payload 上限内，
         * 但对电视的解析器来说已经很大了。1080p 的 JPEG 封面通常 100~300KB，
         * 这个上限只用来挡住异常的大图。
         */
        private const val MAX_COVER_BYTES = 1024 * 1024

        /** 从发现结果造一台妙播设备。 */
        fun deviceOf(found: MiPlayDiscovery.Found): LanDevice = LanDevice(
            // 身份用 IP：mDNS 实例名带随机后缀，换一次广播就变。
            id = found.host,
            name = found.name,
            model = found.model,
            manufacturer = "Xiaomi",
            address = found.host,
            protocol = LanProtocol.MIPLAY,
            // location 存 `host:8899`，手填接入和重建会话都要它。
            location = "${found.host}:${MiPlayDiscovery.CONTROL_PORT}",
        )
    }
}
