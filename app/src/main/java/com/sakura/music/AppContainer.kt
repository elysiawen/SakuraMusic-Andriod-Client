package com.sakura.music

import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import android.content.Context
import android.os.Build
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import com.sakura.music.core.lan.LanCasting
import com.sakura.music.core.lan.LanPlayable
import com.sakura.music.core.player.LyricLine
import com.sakura.music.core.player.ConnectSync
import com.sakura.music.core.player.KeyAwareDataSource
import com.sakura.music.core.player.PlaybackCenter
import com.sakura.music.core.player.PlaybackResolver
import com.sakura.music.core.player.PlaybackRouteTracker
import com.sakura.music.core.player.RoomSync
import com.sakura.music.core.player.SakuraDataSource
import com.sakura.music.core.player.sakuraCacheKeyFactory
import com.sakura.music.data.cache.CacheManager
import com.sakura.music.data.connect.ConnectClient
import com.sakura.music.data.connect.DeviceIdentity
import com.sakura.music.data.downloads.DownloadCenter
import com.sakura.music.data.downloads.DownloadStore
import com.sakura.music.data.model.HealthResponse
import com.sakura.music.data.model.Platform
import com.sakura.music.data.network.NetworkPolicy
import com.sakura.music.data.prefs.PlatformCapability
import com.sakura.music.data.prefs.PlaybackSessionStore
import com.sakura.music.data.prefs.SettingsStore
import com.sakura.music.data.remote.ApiClient
import com.sakura.music.data.remote.SakuraApi
import com.sakura.music.data.repo.AuthRepository
import com.sakura.music.data.repo.LibraryRepository
import com.sakura.music.data.repo.PlatformPrefsRepository
import com.sakura.music.data.room.RoomCodeStore
import com.sakura.music.data.session.SakuraCookieJar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.TimeUnit

/**
 * 手写依赖容器。
 *
 * 依赖图很浅，上注解式 DI 框架只会增加仪式感。全部懒加载，冷启动因此很便宜。
 */
class AppContainer(private val appContext: Context) {

    val applicationContext: Context get() = appContext

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** [start] 会被重复调用（比如 Activity 重建后重新拉起），门闩挡一下。 */
    private val started = AtomicBoolean(false)

    /**
     * 起两个后台观察者：多设备长连接的启停、以及缓存上限的恢复。
     *
     * **必须等容器构造完成后再调用**（目前是 `MusicApp.onCreate`）。
     * 不能在 `init` 块里做：这个协程跑在别的线程上，抢在构造器给字段赋值之前
     * 访问 `by lazy` 属性时，拿到的是**还没赋值的委托字段本身**（null），
     * 一点就是 `NullPointerException`。构造越慢越容易中招，是纯粹的竞态。
     */
    fun start() {
        if (!started.compareAndSet(false, true)) return

        // 多设备长连接跟着登录态走：没登录连上去只会 401，登出后也该立刻断开。
        // 离线（没能确认登录态）时不连——网络本来就不通，连也是白连。
        scope.launch {
            /*
             * 只在「确认登录过」之后才做登出清理。
             *
             * 冷启动首帧是 offline=true（本机留着会话、还没问过服务端），虽然
             * isLoggedIn 为真，但上面要求 !offline 才连长连接；`started` 仍是 false，
             * 所以不会误调 `roomSync.stop()` 把本地记着的房间码清掉——等服务端确认
             * 登录后，自动回房才有机会发生。
             */
            var started = false
            // 登录态会因为改昵称之类的小事再发一次，平台开关没必要跟着重拉。
            var prefsSynced = false
            authRepository.state.collect { auth ->
                if (auth.isLoggedIn && !auth.offline) {
                    // 先把指令与房间事件的订阅者建出来再连：它们都是发给订阅者的，晚一步就可能丢。
                    connectSync
                    roomSync
                    connectClient.start()
                    started = true
                    if (!prefsSynced) {
                        prefsSynced = true
                        // 平台开关存在账号下：登录后把云端那份拉回来（失败就继续用本机快照）。
                        scope.launch { platformPrefs.refreshFromCloud() }
                    }
                } else {
                    if (started) roomSync.stop()
                    started = false
                    prefsSynced = false
                    connectClient.stop()
                }
            }
        }

        /*
         * 电台是后台流：光在首页把卡片藏起来不够，正在播的那条流仍会向已关闭的平台续歌，
         * 刷新后从存档恢复的电台也一样。开关一变（含云端配置拉回来）就地收掉它。
         */
        scope.launch {
            platformPrefs.state.drop(1).collect { playbackCenter.onPlatformPrefsChanged() }
        }

        /*
         * 局域网投放的开关跟着设置走。
         *
         * 打开时只建总控（不发任何网络流量），扫描要等用户打开面板；关掉时会立刻
         * 清空设备列表并停掉轮询——「关」在网络层面是可验证的，不只是隐藏界面。
         */
        scope.launch {
            settings.lanDlnaEnabled.collect { lanCasting.setDlnaEnabled(it) }
        }
        scope.launch {
            settings.lanMiplayEnabled.collect { lanCasting.setMiplayEnabled(it) }
        }
        /*
         * 「设备名」跟着设置走。
         *
         * 它显示在电视的投送卡片上（妙播的 `mSourceName`）。收集到 `LanCasting`
         * 的缓存字段里，是因为建 target 的地方在扫描协程中、拿不到 Flow。
         */
        scope.launch {
            settings.lanDeviceName.collect { lanCasting.deviceName = it }
        }
    }

    val json: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        coerceInputValues = true
        isLenient = true
    }

    /**
     * 网关地址。
     *
     * 默认值来自构建配置（`gradle.properties` 里的 `sakura.gateway.url`），
     * 但可以在「设置 → 网络」里改；改过之后以本地保存的为准。
     *
     * 做成 getter 而不是字段：请求链路每次都要拿最新值，缓存成字段会在改地址后继续打旧地址。
     */
    val gatewayBaseUrl: String get() = settings.gatewayUrlNow()

    /** 构建时注入的默认地址。「恢复默认」用的就是它。 */
    val defaultGatewayBaseUrl: String get() = SettingsStore.DEFAULT_GATEWAY_URL

    /**
     * 网关地址变了。
     *
     * 会话 Cookie 是按 host 保存的，换一个 host 之后自然带不上去，所以之前登录过的话
     * 要重新问一次登录态：能继续就继续，不能就回到登录页，而不是等用户点某个操作才
     * 发现 401。没登录过就什么都不做——「测试连接」已经探过活了，没必要再打一次
     * `/api/auth/me`，接下来用户点登录自然会用新地址。
     */
    fun onGatewayChanged() {
        scope.launch { authRepository.refreshIfSessionExists() }
    }

    /**
     * 试连某个网关地址并回报结果。
     *
     * 两处刻意为之：
     * - 跑在容器自己的作用域里——改完地址根组件可能立刻切到登录页，界面自己的协程会被取消，
     *   而这条提示必须在屏幕变化之后仍然弹得出来；
     * - 回调切回主线程——调用方要弹 Toast，那东西只能在主线程上用。
     */
    fun probeGateway(baseUrl: String, onResult: (Result<HealthResponse>) -> Unit) {
        scope.launch {
            val result = runCatching { api.health(baseUrl) }
            withContext(Dispatchers.Main) { onResult(result) }
        }
    }

    val cookieJar: SakuraCookieJar by lazy { SakuraCookieJar(appContext, json) }

    val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .cookieJar(cookieJar)
            /*
             * 统一客户端标识：后台会话列表靠它一眼分出客户端与平台。
             * 只改 API client；音频流那个 client 不在这里，避免影响平台 CDN 的校验。
             */
            .addInterceptor { chain ->
                val request = chain.request().newBuilder()
                    .header(
                        "User-Agent",
                        "SakuraMusic/${BuildConfig.VERSION_NAME} (Android; ${Build.VERSION.RELEASE})",
                    )
                    .build()
                chain.proceed(request)
            }
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .build()
    }

    /**
     * 音频流用的 client：**不带**会话 Cookie。
     *
     * 直连请求会打到平台 CDN 上，把 Sakura 的登录态带过去是不合适的；
     * 代理地址靠令牌鉴权，本来也不需要 Cookie。
     */
    val playbackHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .build()
    }

    // ---- 数据 ----------------------------------------------------------------

    val settings: SettingsStore by lazy { SettingsStore(appContext, scope) }

    /**
     * 本地缓存的总管：音频、封面、歌词、歌曲与专辑信息。
     *
     * 放在这里而不是某个页面里，是因为播放服务（写缓存）和设置页（统计、清理）
     * 必须操作同一份缓存，否则设置页报出来的数字会和实际占的不一样。
     */
    /**
     * 已下载歌曲的索引。
     *
     * 比缓存与下载中心都先建：缓存管理器要靠它区分「缓存」和「下载」，
     * 两边都要拿到同一个实例，所以在这里单独提出来。
     */
    val downloadStore: DownloadStore by lazy {
        DownloadStore(File(appContext.filesDir, "downloads"), json)
    }

    val cacheManager: CacheManager by lazy {
        CacheManager(appContext, json, settings, downloadStore).also {
            // 用户改过的上限要在冷启动时恢复：不读一次的话，缓存会一直按默认值跑。
            scope.launch { it.refresh() }
        }
    }

    /** 下载：把整首歌写进音频缓存，并记一笔索引让它不被淘汰。 */
    val downloadCenter: DownloadCenter by lazy {
        DownloadCenter(
            cacheManager = cacheManager,
            upstream = downloadDataSourceFactory,
            store = downloadStore,
            scope = scope,
        )
    }

    /** 缓存设置改完之后调用：新的上限与有效期立刻生效，不用重启。 */
    suspend fun applyCacheSettings() = cacheManager.refresh()

    val apiClient: ApiClient by lazy {
        ApiClient(
            baseUrlProvider = { gatewayBaseUrl },
            client = okHttpClient,
            json = json,
            cookieJar = cookieJar,
            // 会话过期只在一处清理，免得每个调用点各写一遍。
            onSessionExpired = { authRepository.onSessionExpired() },
        )
    }

    val api: SakuraApi by lazy {
        SakuraApi(
            client = apiClient,
            json = json,
            lyricCache = cacheManager.lyricCache,
            metaCache = cacheManager.metaCache,
            // 有效期是用户设定的，每次请求现取，改完设置下一条请求就用新值。
            lyricTtlMillis = { cacheManager.lyricTtlMillis },
            metaTtlMillis = { cacheManager.metaTtlMillis },
        )
    }

    val authRepository: AuthRepository by lazy {
        AuthRepository(
            api = api,
            cookies = cookieJar,
            settings = settings,
            // 会话被踢 / 主动登出 / 改密码后，播放器不会自己停，这里统一暂停。
            // lazy 引用只在真正登出时才求值，不会造成初始化顺序问题。
            onSignedOut = { playbackCenter.pause() },
        )
    }

    val libraryRepository: LibraryRepository by lazy {
        LibraryRepository(api = api, auth = authRepository)
    }

    /** 平台开关：设置页改、搜索/首页读，登录后与云端同步。 */
    val platformPrefs: PlatformPrefsRepository by lazy {
        PlatformPrefsRepository(api = api, settings = settings, auth = authRepository, scope = scope)
    }

    // ---- 播放 ----------------------------------------------------------------

    /** 上次的播放现场：退出应用后再进来要能接着听。 */
    val playbackSessionStore: PlaybackSessionStore by lazy {
        PlaybackSessionStore(appContext, json)
    }

    val playbackResolver: PlaybackResolver by lazy {
        PlaybackResolver(
            api = api,
            settings = settings,
            baseUrlProvider = { gatewayBaseUrl },
            scope = scope,
        )
    }

    /**
     * 这一首歌的字节究竟走的哪条路（直连 / 网关 / 本地缓存）。
     *
     * 播放服务（上报）与播放器页（显示）都要拿同一个实例，所以挂在容器上。
     */
    val playbackRoute: PlaybackRouteTracker by lazy {
        PlaybackRouteTracker(
            downloadedKeys = { downloadStore.cacheKeys() },
            // 只在缓存已经建出来时读它：为了判角标去建一个缓存不值得。
            cachedBytes = { key, position, length ->
                cacheManager.audioCacheOrNull()?.getCachedBytes(key, position, length) ?: 0L
            },
        )
    }

    /**
     * 「仅 Wi-Fi」的执行者：数据源在打开时问它能不能联网。
     *
     * 设置是异步读的，而数据源在播放线程上没有挂起的机会，所以它把开关同步缓存在内存里。
     */
    val networkPolicy: NetworkPolicy by lazy {
        NetworkPolicy(appContext, settings, scope)
    }

    /** 播放取流用：受「仅 Wi-Fi」约束。 */
    val sakuraDataSourceFactory: SakuraDataSource.Factory by lazy {
        SakuraDataSource.Factory(
            resolver = playbackResolver,
            client = playbackHttpClient,
            routeTracker = playbackRoute,
            networkPolicy = networkPolicy,
        )
    }

    /**
     * 下载用：不受「仅 Wi-Fi」约束。
     *
     * 用户主动点下载是明确意图；那条开关防的是「自动播放偷偷跑流量」，
     * 不是「不许我下歌」。
     */
    private val downloadDataSourceFactory: SakuraDataSource.Factory by lazy {
        SakuraDataSource.Factory(
            resolver = playbackResolver,
            client = playbackHttpClient,
            routeTracker = playbackRoute,
        )
    }

    /**
     * 播放器真正用的数据源：在 [sakuraDataSourceFactory] 外面再包一层 [CacheDataSource]。
     *
     * 缓存键是播放项的 URI（`平台 / ID / 音质`）——解析出来的真实地址带令牌、十分钟就过期，
     * 拿它当键的话缓存永远命中不了。同一首歌第二遍就完全读本地，不再碰上游。
     *
     * `FLAG_IGNORE_CACHE_ON_ERROR`：缓存文件本身坏了（写了一半、被别的东西清过）时
     * 直接回源，而不是让播放失败。
     */
    val playbackDataSourceFactory: DataSource.Factory = DataSource.Factory {
        // 每次开流都现问一次：用户把音频缓存拨到「不缓存」之后，下一条播放就不用缓存了，
        // 不必等播放服务重建。
        val cache = cacheManager.audioCacheOrNull()
        if (cache == null) {
            sakuraDataSourceFactory.createDataSource()
        } else {
            // 每个数据源实例各自拿着「自己正在读哪首」：缓存回调不报曲目，
            // 不带上它，下一首预加载命中缓存时会把当前这首误标成缓存。
            val activeKey = AtomicReference<String?>(null)
            val cached = CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(sakuraDataSourceFactory)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                // 缓存键统一成 `平台:ID:音质`（默认是整条 sakura:// URI 拼上参数）。
                // 下载、统计大小、删除都按这个键来，不一致就会出现「下了但查不到」。
                .setCacheKeyFactory(sakuraCacheKeyFactory)
                // 读到本地字节才算「走的缓存」：没这个回调就只能靠「没联网」去猜。
                .setEventListener(object : CacheDataSource.EventListener {
                    override fun onCachedBytesRead(cacheSizeBytes: Long, cachedBytesRead: Long) {
                        activeKey.get()?.let { playbackRoute.reportCachedRead(it) }
                    }

                    /** 为什么这一段没走缓存（比如在写、或者被要求忽略）；界面不关心。 */
                    override fun onCacheIgnored(reason: Int) = Unit
                })
                .createDataSource()
            KeyAwareDataSource(
                inner = cached,
                keyHolder = activeKey,
                onOpened = { key, position -> playbackRoute.onSourceOpened(key, position) },
            )
        }
    }

    /**
     * 歌词缓存。
     *
     * 播放器页每次进入都会重新组合，歌词不缓存就会反复请求；这些数据在一次会话里
     * 基本不变，按 平台:ID 存着即可。
     */
    val lyricCache = ConcurrentHashMap<String, List<LyricLine>>()

    /**
     * 全应用唯一的播放入口。
     *
     * 队列是全局的：列表页点一下就得能播，播放器页与迷你播放条看到的必须是同一份状态，
     * 所以它挂在容器上而不是某个页面的 ViewModel 里。
     */
    /* ------------------------------ 多设备 ------------------------------ */

    /**
     * 本机在多设备列表里的身份（deviceId 持久化，重启后还是同一台）。
     *
     * 名字和局域网投送**共用同一个设置项**（`settings.lanDeviceName`），
     * 对齐桌面端的单一 `config.deviceName`：
     * - 桌面端 `manager.ts:326` 用它当妙播的 `sourceName`；
     * - 桌面端 `devices.ts:1030` 用它当多设备列表里的名字。
     *
     * 安卓端原来这里用机型、局域网那边用另一个设置，同一台设备两处两个名字，
     * 用户改一处另一处不变。
     *
     * 传的是**回调**而不是值：用户改名后不用重建容器，下一次上报就是新名字。
     */
    val deviceIdentity: DeviceIdentity by lazy {
        DeviceIdentity(appContext) { lanCasting.deviceName }
    }

    val connectClient: ConnectClient by lazy {
        ConnectClient(
            api = apiClient,
            baseUrlProvider = { gatewayBaseUrl },
            httpClient = okHttpClient,
            identity = deviceIdentity,
            json = json,
            scope = scope,
        )
    }

    /** 上报与指令执行；连接本身由 [connectClient] 维持。 */
    val connectSync: ConnectSync by lazy {
        ConnectSync(
            client = connectClient,
            playback = playbackCenter,
            settings = settings,
            json = json,
            scope = scope,
            // 占着一起听席位时本机对遥控只读：放的是房间的歌，谁也别来动它。
            // 单向即可——这台自己照样能遥控别的设备（见 `DeviceControlSheet`）。
            roomSeat = { roomSync.seatActive },
            // 设备面板上的「让声音切到这台」：本机是旁观时把席位接过来。
            onTakeSeat = { roomSync.takeSeatHere() },
            /*
             * 投放期间上报给别的设备的进度。
             *
             * 本机播放器投放时是暂停的，`currentPositionMs()` 冻住不动，
             * 不接这个的话「我的设备」页面上那台机器的进度数字永远不变。
             * `aggregate` 是「设备上报 + 墙钟外推」的结果。
             *
             * `by lazy` 保证取的时候 `lanCasting` 已经建好了。
             */
            castingProgress = { if (lanCasting.activeIds.value.isEmpty()) null else lanCasting.aggregate.value },
            /*
             * 投送状态的流，用来**触发**上报（上面那个是「读一次」）。
             *
             * 投放时本机播放器是暂停的，`playback.state` 不变化，ConnectSync
             * 里那条 `playback.state.collect` 永远不会触发——用户点了暂停，
             * 命令送到设备了，但没有任何东西通知它重报一次，别的设备看到的
             * 还是「在放」。接上这条流，投放的播放/暂停一变就报。
             *
             * 没有设备在投时发 null，这样「投送结束」本身也是一次变化，
             * 能让对端把状态收回去。
             */
            castingProgressFlow = {
                lanCasting.activeIds.flatMapLatest { ids ->
                    if (ids.isEmpty()) flowOf(null) else lanCasting.aggregate
                }
            },
        )
    }

    /* ------------------------------ 一起听 ------------------------------ */

    /** 房间码落盘：房间状态靠重连补推就能回来，唯独「我在哪个房间」会随进程一起丢。 */
    val roomCodeStore: RoomCodeStore by lazy { RoomCodeStore(appContext) }

    /**
     * 「一起听」房间语义：创建 / 加入 / 把播放器镜像到房间状态。
     *
     * 与 [connectSync] 是**互斥**的——两者都在驱动同一个播放器，入房会停掉设备跟随。
     * 房间的实时事件不另开连接：`room` 与 `room-playback` 走 [connectClient] 那条 SSE。
     */
    val roomSync: RoomSync by lazy {
        RoomSync(
            client = connectClient,
            api = api,
            playback = playbackCenter,
            following = connectSync,
            store = roomCodeStore,
            // 认「这个席位是不是我们账号的」要用它：设备级的 me 分不出旁观与对面那位。
            currentUserId = { authRepository.state.value.user?.id },
            json = json,
            scope = scope,
        ).also { sync ->
            // 接上播放意图转交口：房间里「点一首歌 / 播放全部」要变成房间操作，
            // 否则本地会先响起来，200 毫秒后又被镜像装回房间那一份。
            playbackCenter.roomBridge = sync
            // 借来的会员地址优先于自己的解析：对方有会员、我没有时，正常解析只会拿到试听。
            playbackResolver.sharedSourceProvider = sync::fetchSharedSource
            // 归属一变（借 / 还 / 对方撤销），之前缓存的地址就不能再用了。
            sync.onEntitlementChanged = { playbackResolver.invalidateAll() }
        }
    }

    val playbackCenter: PlaybackCenter by lazy {
        PlaybackCenter(
            api = api,
            library = libraryRepository,
            resolver = playbackResolver,
            settings = settings,
            json = json,
            lyricCache = lyricCache,
            sessionStore = playbackSessionStore,
            routeTracker = playbackRoute,
            networkPolicy = networkPolicy,
            cacheManager = cacheManager,
            scope = scope,
            // 电台与首页推荐共用一套开关判定：关掉的平台连一次续播请求都不该发出去。
            radioPlatformAllowed = { platform: Platform ->
                platformPrefs.isEnabled(platform, PlatformCapability.DISCOVER)
            },
            // 电台只与「本机占着一起听席位」互斥：旁观设备（同账号另一台在放）照常可用电台。
            roomSeatActive = { roomSync.seatActive },
        )
    }

    /* ------------------------------ 局域网投放 ------------------------------ */

    /**
     * 投送编排：从网关拿地址、把 CDN 直链交给渲染器。
     *
     * 用的是**不带会话 Cookie** 的 client：嗅探请求会打到平台 CDN 上，
     * 把 Sakura 的登录态送给第三方毫无必要。
     */
    val lanPlayable: LanPlayable by lazy {
        LanPlayable(
            resolve = { platform, id, quality, vip ->
                api.resolvePlay(platform = platform, id = id, quality = quality, vip = vip)
            },
            client = lanHttpClient,
            baseUrl = { gatewayBaseUrl },
        )
    }

    /**
     * 局域网设备专用的 HTTP client。
     *
     * 与 `playbackHttpClient` 分开是因为超时要短得多：局域网往返本该是几十毫秒，
     * 8 秒已经算设备卡死。共用一份会让「电视休眠了」这种常见情况每次卡十几秒。
     */
    val lanHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    /**
     * 局域网投放总控。
     *
     * 与 `connectClient`（同账号设备）是两套东西：那边是跑着 Sakura 的客户端，
     * 这边是局域网里的哑渲染器（电视、音箱、妙播设备），网关根本不知道它们存在。
     */
    val lanCasting: LanCasting by lazy {
        LanCasting(
            context = appContext,
            playable = lanPlayable,
            playbackCenter = playbackCenter,
            settings = settings,
            httpClient = lanHttpClient,
            // 投送取流结果回传封面角标，见 `PlaybackRouteTracker.reportCastRoute`。
            routeTracker = playbackRoute,
            /*
             * 妙播优先从播放器缓存取字节。
             *
             * 本机播过的歌整首都在 `SimpleCache` 里，投送时不必再下一遍——
             * 省十几秒等待和一次流量。缓存没命中时这个工厂会自动回源，
             * 行为和本机播放完全一致。
             */
            cacheReader = playbackDataSourceFactory,
            /*
             * 「这首歌整首都在缓存里吗」——妙播投送判「联没联网」的唯一依据。
             *
             * 三种状态，就这么简单：
             * - 整首在本地 → 缓存
             * - 没有 → CDN（直连）或中转（经网关），由解析结果决定
             *
             * 为什么必须在读之前问：`CacheDataSource` 对调用方是透明的，
             * 整首命中读本地、缺的部分自己回源补齐再交出来，两种情况读到的
             * 字节流一模一样，事后分不出来。
             *
             * 判据用 `getCachedLength(key, 0, MAX)`：从 0 开始连续缓存了多少字节。
             * 和 `ContentMetadata.KEY_CONTENT_LENGTH` 记的总长比，覆盖满就是整首在。
             */
            isFullyCached = { cacheKey ->
                val cache = cacheManager.audioCacheOrNull()
                if (cache == null) {
                    false
                } else {
                    runCatching {
                        val total = ContentMetadata.getContentLength(cache.getContentMetadata(cacheKey))
                        // 不知道总长就不敢说「整首都在」：宁可标 CDN，不能把新下的标成缓存。
                        total != C.LENGTH_UNSET.toLong() && total > 0 &&
                            cache.getCachedLength(cacheKey, 0L, Long.MAX_VALUE) >= total
                    }.getOrDefault(false)
                }
            },
            castQuality = { playbackCenter.currentQuality },
            scope = scope,
        )
    }
}
