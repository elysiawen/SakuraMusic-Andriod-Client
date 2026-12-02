package com.sakura.music.core.player

import com.sakura.music.data.model.DirectStream
import com.sakura.music.data.model.Platform
import com.sakura.music.data.model.PlayResolveResult
import com.sakura.music.data.prefs.RoutePreference
import com.sakura.music.data.prefs.SettingsStore
import com.sakura.music.data.prefs.VipShareMode
import com.sakura.music.data.remote.SakuraApi
import com.sakura.music.data.room.SharedSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * 播放地址的解析与缓存。
 *
 * `play/resolve` 同时给两条路：网关代理（`url`）与平台 CDN 直连（`direct`）。
 * **直连优先**，服务器带宽为零；直连被防盗链拒绝时回退到代理，并把该平台记下来，
 * 之后直接跳过直连——可用性优先，带宽次之。
 *
 * 解析结果缓存几分钟：拖进度条会让 ExoPlayer 反复 open，没有缓存就会反复打上游；
 * 但缓存不能超过令牌有效期（10 分钟），否则会拿到一个已经过期的地址。
 */
class PlaybackResolver(
    private val api: SakuraApi,
    private val settings: SettingsStore,
    private val baseUrlProvider: () -> String,
    private val scope: CoroutineScope,
) {

    private class Entry(val result: PlayResolveResult, val createdAt: Long)

    private val cache = ConcurrentHashMap<String, Entry>()
    private val proxyOnly = AtomicReference<Set<Platform>>(emptySet())

    /** 用户给每个平台锁的取流方式；没设过就是「智能」。 */
    private val preferences = AtomicReference<Map<Platform, RoutePreference>>(emptyMap())

    /** 各平台借用会员的策略；解析地址时要同步查，所以和取流方式一样缓存一份。 */
    private val shareModes = AtomicReference<Map<Platform, VipShareMode>>(emptyMap())

    /** 锁定「直连」时连续失败了几首（平台 → 首数）。 */
    private val directFailures = ConcurrentHashMap<Platform, Int>()

    /** 上一次失败的曲目键。ExoPlayer 会为同一首歌重试多次，那些不该各算一次。 */
    private val lastFailedKey = ConcurrentHashMap<Platform, String>()

    private val _directIssues = MutableSharedFlow<Platform>(extraBufferCapacity = 1)

    /** 锁了直连却怎么都连不上：界面据此提醒用户去设置里换一种连接方式。 */
    val directIssues: SharedFlow<Platform> = _directIssues.asSharedFlow()

    init {
        scope.launch {
            settings.proxyOnlyPlatforms.collect { proxyOnly.set(it) }
        }
        // 每个平台一条流：改完设置，下一条播放就用新方式。
        Platform.entries.filter { it.isKnown }.forEach { platform ->
            scope.launch {
                settings.routePreference(platform).collect { value ->
                    setPreference(platform, value)
                    // 换了连接方式就重新计数：之前那几次失败属于旧设定，不该算在新设定头上。
                    directFailures.remove(platform)
                    lastFailedKey.remove(platform)
                }
            }
        }
        // 借用会员的策略跟着偏好走：设置页改完，下一次解析就生效。
        scope.launch {
            settings.vipShareModes.collect { modes ->
                val changed = shareModes.get() != modes
                shareModes.set(modes)
                // 策略变了就丢掉旧地址：刚才借来的 / 尚未借来的结果都不该再按新策略继续用。
                if (changed) cache.clear()
            }
        }
    }

    @Synchronized
    private fun setPreference(platform: Platform, value: RoutePreference) {
        preferences.set(preferences.get() + (platform to value))
    }

    fun preferenceOf(platform: Platform): RoutePreference =
        preferences.get()[platform] ?: RoutePreference.Default

    /** 这个平台当前选的是「自动 / 优先 TA 的 / 仅自己」。 */
    fun shareModeOf(platform: Platform): VipShareMode =
        shareModes.get()[platform] ?: VipShareMode.Default

    fun isProxyOnly(platform: Platform): Boolean = proxyOnly.get().contains(platform)

    /**
     * 这一首要不要先试直连。
     *
     * 「中转」直接跳过；「智能」看这个平台以前有没有被拒过；「直连」永远试。
     */
    fun mayUseDirect(platform: Platform): Boolean = when (preferenceOf(platform)) {
        RoutePreference.Direct -> true
        RoutePreference.Proxy -> false
        RoutePreference.Smart -> !isProxyOnly(platform)
    }

    /**
     * 直连没打开。
     *
     * 「智能」下要分两种失败：
     * - **4xx**（防盗链明确拒绝）是确定性的，重试多少次都一样 → 记下来，这个平台以后走中转；
     * - **连不上 / 超时 / 5xx** 多半只是这一次不走运 → **不记账**，这一首照样换中转先放出来，
     *   但下次播放仍会试直连。这样一次网络抖动不会把平台永久钉在中转上。
     *
     * 「直连」下路是用户自己锁死的，系统不替他改道，只能攒够几首提醒他去设置里换——
     * 提示而不是自动切换，为的是不让「锁定」这个承诺落空。
     *
     * [key] 是曲目键：ExoPlayer 自己会为同一首歌重试几次，每次都重新 open 一遍数据源，
     * 照单全收的话**一首歌**就能把提醒撞出来。所以同一首只算一次。
     */
    fun noteDirectFailure(platform: Platform, key: String, statusCode: Int) {
        when (preferenceOf(platform)) {
            RoutePreference.Smart -> if (isRefusal(statusCode)) markProxyOnly(platform)

            RoutePreference.Proxy -> Unit

            RoutePreference.Direct -> {
                if (lastFailedKey.put(platform, key) == key) return
                val count = (directFailures[platform] ?: 0) + 1
                directFailures[platform] = count
                // 只提醒一次：还失败说明用户没去改，反复弹就成了骚扰。
                if (count == DIRECT_FAILURE_HINT) _directIssues.tryEmit(platform)
            }
        }
    }

    /** 4xx 是「这个请求被明确拒绝了」，换个时间再试也是同样的结果。 */
    private fun isRefusal(statusCode: Int): Boolean = statusCode in 400..499

    /**
     * 直连成功了。
     *
     * 除了清掉连续失败计数，还要**忘掉**这个平台「直连不通」的旧记录——
     * 不这么做的话，用户把连接方式锁成「直连」验证通过、再切回「智能」时，
     * 智能仍然照着老印象跳过直连，而设置里已经没有手动清除的入口了。
     */
    fun noteDirectSuccess(platform: Platform) {
        directFailures.remove(platform)
        lastFailedKey.remove(platform)
        forgetProxyOnly(platform)
    }

    /** 直连被 CDN 拒了：记进偏好，这个平台以后不再折腾直连。 */
    fun markProxyOnly(platform: Platform) {
        if (!platform.isKnown || proxyOnly.get().contains(platform)) return
        proxyOnly.set(proxyOnly.get() + platform)
        // 写偏好是挂起操作，而这里是从加载线程的同步路径上被调用的。
        scope.launch { settings.rememberProxyOnly(platform) }
    }

    private fun forgetProxyOnly(platform: Platform) {
        if (!platform.isKnown || !proxyOnly.get().contains(platform)) return
        proxyOnly.set(proxyOnly.get() - platform)
        // 和记住的时候一样：失败/成功都发生在加载线程的同步路径上，落盘只能丢给协程。
        scope.launch { settings.forgetProxyOnly(platform) }
    }

    /**
     * 这条结果是不是**只能直连**。
     *
     * 借对方会员解析出来的地址是个绝对 CDN 直链，必须带着提供方那套防盗链头去开；
     * 网关代理那边根本没有它的令牌。网关自己给的 `url` 永远是相对路径，
     * 所以「绝对地址」= 共享地址，两者一眼能分开。
     */
    fun isDirectOnly(url: String): Boolean =
        url.startsWith("http://") || url.startsWith("https://")

    /**
     * 这条结果实际会走直连吗（界面上的路由标记用它，才和真正的取流路径对得上）。
     *
     * 共享地址不受用户的连接方式约束：它没有代理那条退路，只能直连。
     */
    fun willUseDirect(result: PlayResolveResult, platform: Platform): Boolean =
        result.direct != null && (isDirectOnly(result.url) || mayUseDirect(platform))

    /** 拼出网关代理的绝对地址——响应里的 `url` 是相对路径。 */
    fun proxyUrl(result: PlayResolveResult): String {
        val base = baseUrlProvider().trim().trimEnd('/')
        val path = result.url.trim()
        return if (path.startsWith("http://") || path.startsWith("https://")) path else base + path
    }

    /** 直连时客户端要自己附加的请求头（防盗链）。 */
    fun directOf(result: PlayResolveResult): Pair<String, Map<String, String>>? {
        val direct = result.direct ?: return null
        if (direct.url.isBlank()) return null
        return direct.url to direct.headers
    }

    fun cached(request: PlayRequest): PlayResolveResult? {
        val entry = cache[request.cacheKey] ?: return null
        /*
         * 试听结果只留很短一段时间。
         *
         * 一次竞态（共享授权刚到账、房间的当前曲目帧还没来）就可能让自己账号解析出
         * 片段来；如果也按正常 TTL 缓存三分钟，这首歌就会一直停在片段上。短 TTL 让
         * 下一次重试重新问一遍共享地址，而重试由镜像那边盯着（见 `RoomSync.syncToRoom`）。
         */
        val ttl = if (entry.result.trial) TRIAL_CACHE_TTL_MS else CACHE_TTL_MS
        if (System.currentTimeMillis() - entry.createdAt > ttl) {
            cache.remove(request.cacheKey)
            return null
        }
        return entry.result
    }

    fun invalidate(request: PlayRequest) {
        cache.remove(request.cacheKey)
    }

    /** 一起听的会员归属变了：所有缓存作废，下一次起播按新归属重新解析。 */
    fun invalidateAll() {
        cache.clear()
    }

    /**
     * 会员共享的地址来源。
     *
     * 由房间注入：只有「我在借对方的会员」且这首正是房间在播的那首时，才会真的返回地址。
     * 返回 null 就走正常解析（自己的账号）。
     */
    var sharedSourceProvider: (suspend (PlayRequest) -> SharedSource?)? = null

    suspend fun resolve(request: PlayRequest): PlayResolveResult {
        /*
         * 共享优先：对方有会员、我没有，正常解析只会拿到试听或直接失败。
         * 这条地址是服务端用对方的凭据解析好的——这里只是换一个下载地址，
         * 凭据全程不经过客户端。
         */
        val shared = runCatching { sharedSourceProvider?.invoke(request) }.getOrNull()
        val result = if (shared != null && shared.url.isNotBlank()) {
            PlayResolveResult(
                url = shared.url,
                quality = request.quality.id,
                actualQuality = shared.quality.orEmpty(),
                trial = shared.trial,
                direct = DirectStream(url = shared.url, headers = shared.headers),
            )
        } else {
            api.resolvePlay(
                platform = request.platform,
                id = request.id,
                quality = request.quality,
                // 会员标记与借用策略都交给网关判断：客户端只说「这首歌是 VIP 歌」和
                // 「我愿意借用」，取流真正用谁的账号由服务端决定。
                vip = request.vip,
                shareMode = shareModeOf(request.platform).id,
            )
        }
        cache[request.cacheKey] = Entry(result, System.currentTimeMillis())
        return result
    }

    /**
     * 供 [SakuraDataSource] 在 ExoPlayer 的加载线程上调用。
     *
     * 那里是阻塞式接口，没法挂起；加载线程本身就不是主线程，`runBlocking` 是安全的。
     */
    fun resolveBlocking(request: PlayRequest): PlayResolveResult {
        cached(request)?.let { return it }
        return runBlocking {
            try {
                resolve(request)
            } catch (error: Throwable) {
                // ExoPlayer 只认 IOException；业务错误翻成它能理解的形状，
                // 文案留给界面从 PlaybackException 的 cause 里取。
                throw if (error is IOException) error else IOException(error.message, error)
            }
        }
    }

    private companion object {
        /** 令牌有效期 10 分钟，缓存留足余量。 */
        const val CACHE_TTL_MS = 3 * 60 * 1000L

        /** 试听片段不值得长期持有：见 [cached]，给下一次重试留出机会。 */
        const val TRIAL_CACHE_TTL_MS = 10 * 1000L

        /** 锁定直连时连着失败这么多次，就提醒用户去设置里换连接方式。 */
        const val DIRECT_FAILURE_HINT = 3
    }
}
