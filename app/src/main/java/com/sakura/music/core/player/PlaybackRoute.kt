package com.sakura.music.core.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.LinkedHashMap

/** 这一首歌的字节实际上是从哪儿来的。 */
enum class PlaybackRoute(val label: String, val hint: String) {
    /** 还没读到任何一个字节——刚换歌、或者还在缓冲。界面此时不显示标签。 */
    Unknown("", "还没有数据"),

    /** 读到了本地缓存里的字节，这一遍没联网。 */
    Cached("缓存", "这次播放读的是本地缓存，没有联网"),

    /** 直连平台 CDN，服务器带宽为零。 */
    Direct("CDN", "音频直接从平台 CDN 取流，不经网关"),

    /** CDN 拒了（或压根连不上），字节经网关转发。 */
    Proxy("中转", "直连不可用，音频经网关转发"),
}

/**
 * 记下当前这首实际走的是哪条路。
 *
 * 两处上报，都是真凭实据、不靠猜：
 * - [SakuraDataSource] 真的去连上游时，报直连还是走网关；
 * - 缓存层真的读到了本地字节时（[CacheDataSource] 的回调），报缓存。
 *
 * **上报按曲目分开记**，这不是过度设计：ExoPlayer 会提前把下一首的数据源打开做预加载，
 * 那一次上报发生在「换歌」事件之前。换歌时一律清空的话，自动播到下一首时标签就
 * 永远是空的——预加载探明的路被丢掉了，而真正播放时数据源不会再开一次。
 *
 * 挂在容器上而不是播放中心里：上报发生在播放线程（数据源被打开、缓存被读到的那一刻），
 * 而播放服务与界面各自都能拿到同一个实例。
 */
class PlaybackRouteTracker(
    /** 已下载歌曲的缓存键：这些歌的数据整份在本地，不用等回调就能断定走缓存。 */
    private val downloadedKeys: () -> Set<String> = { emptySet() },
    /**
     * 查询缓存：给定键与区间，返回缓存里已经有的字节数。
     *
     * 做成回调而不是直接持有缓存：缓存是懒加载的，为了判一个角标把它提前建出来不值得。
     */
    private val cachedBytes: (key: String, position: Long, length: Long) -> Long = { _, _, _ -> 0L },
) {

    private val _route = MutableStateFlow(PlaybackRoute.Unknown)
    val route: StateFlow<PlaybackRoute> = _route.asStateFlow()

    /**
     * 每首歌（键是 `平台:ID:音质`）实际走的路线。
     *
     * 网络与缓存的结论都记在同一张表里，**谁后发生谁算数**：第一遍走 CDN 记下 Direct，
     * 整首存下来之后第二遍读缓存就记成 Cached——后一次才是这一遍的真实情况。
     * 反过来记（只认第一次的网络结论）就会出现「断网也能播，角标却写 CDN」。
     *
     * 只留最近 [MAX_TRACKED] 首：它只在换歌那一瞬间有用，听过的老歌没必要一直记着。
     */
    private val routes = object : LinkedHashMap<String, PlaybackRoute>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PlaybackRoute>): Boolean =
            size > MAX_TRACKED
    }

    /**
     * 哪些曲目的结论是**投送**写下的（不是本机播放器写的）。
     *
     * 两个来源的语义不同，混在一张表里会互相压制：
     *
     * - 本机：`reportNetwork` / `reportCachedRead` 决定「这一遍从哪儿读字节」，
     *   其中 `Direct` / `Proxy` 有「不许被缓存读覆盖」的规则（防角标闪烁）；
     * - 投送：`reportCastRoute` 决定「设备那一端从哪儿取到音频」。
     *
     * 不加区分的话，投送写下的 `Direct` 会让本机的 `reportCachedRead` 一直
     * 提前返回——投放期间切歌、本机重新打开数据源时，本机明明在读缓存，
     * 角标却还是 CDN，而且永远纠正不过来。
     */
    private val castKeys = HashSet<String>()

    @Volatile
    private var currentKey: String? = null

    /**
     * 换歌。
     *
     * 这一首的路可能已经探明过（被预加载过，或者上一遍播过），那就先用着；
     * 没有才回到 [PlaybackRoute.Unknown]——宁可空一下也别显示错的。
     */
    @Synchronized
    fun resetForTrack(key: String?) {
        currentKey = key
        // 「下载过了」是最硬的证据，优先于任何历史结论：这首歌的数据整份在本地，
        // 走缓存是必然的，不该因为上次联网播过就先显示 CDN 再等回调纠正。
        val initial = when {
            key == null -> PlaybackRoute.Unknown
            downloadedKeys().contains(key) -> PlaybackRoute.Cached
            else -> routes[key] ?: PlaybackRoute.Unknown
        }
        emit(initial)
    }

    /**
     * 数据源被打开的那一刻——也就是这一首刚开始出声的时候——先判一次。
     *
     * 判定要在这个时点做，是因为「走缓存」是个否定事实：整首都命中时根本没人去连上游，
     * 等不到任何网络上报。所以这里主动问缓存：这次要从 [position] 读的字节本地有没有？
     * 有就立刻定成缓存；没有的话，[reportNetwork] 会在上游连上后马上给出直连还是中转。
     *
     * 这样一来，每一首歌在最开始就有结论，不用先顶着上一遍的旧结论再等纠正。
     */
    @Synchronized
    fun onSourceOpened(key: String, position: Long) {
        /*
         * 已经确认是网络歌的，别再因为「这个位置刚好在缓存里」改口。
         *
         * 拖动进度条回到听过的段落时就会走到这里：那一段确实在缓存里，
         * 但这首歌整体是联网来的。不改口的话，每拖一次进度条角标就从
         * 「CDN」跳到「缓存」再跳回来——和 `reportCachedRead` 那个闪烁是
         * 同一个根因。判据见 `reportCachedRead` 的说明。
         *
         * **投送写下的结论不参与这个判断**：那条记录说的是设备那一端，
         * 和本机数据源这一次打开毫无关系。见 `castKeys` 的说明。
         */
        val known = routes[key]
        val fromCast = key in castKeys
        if (!fromCast && (known == PlaybackRoute.Direct || known == PlaybackRoute.Proxy)) return
        val hit = runCatching { cachedBytes(key, position, 1) }.getOrDefault(0L) > 0L
        if (!hit) return
        routes[key] = PlaybackRoute.Cached
        castKeys.remove(key)
        // 预加载下一首时这里也会被调用，那种情况下只记账、不动界面。
        if (key == currentKey) emit(PlaybackRoute.Cached)
    }

    /** 数据源真的连了上游：记在这首歌名下，只有它正是当前这首时才改界面。 */
    @Synchronized
    fun reportNetwork(key: String, route: PlaybackRoute) {
        routes[key] = route
        castKeys.remove(key)
        if (key == currentKey) emit(route)
    }

    /**
     * 读到了这首歌在缓存里的字节。
     *
     * [key] 由数据源包装 [KeyAwareDataSource] 提供：回调本身只给字节数，不带上曲目
     * 就分不清「当前这首在读缓存」和「下一首预加载命中了缓存」。
     */
    @Synchronized
    fun reportCachedRead(key: String) {
        /*
         * **已经确定走网络的歌，不再被缓存读覆盖。**
         *
         * 这是「投屏时封面右上角的 CDN 标每走一次进度条就闪一下」的根因。
         *
         * ExoPlayer 播一首歌不是「读一次数据源」，而是随着播放不断要新区段。
         * 每个新区段都按「先问缓存 → 没命中就联网」走一遍，于是回调序列是：
         *
         *   缓存命中（前面放过的部分）→ 角标 Cached
         *   → 缓存未命中、连上 CDN     → 角标 Direct
         *   → 新数据写进缓存、再读命中  → 角标 Cached
         *   → ……
         *
         * 角标就在「缓存」和「CDN」之间反复横跳。播放时每 400ms 轮询一次
         * 状态、投屏时每 2 秒拉一次进度，视觉上就是「每走一次进度条闪一下」。
         *
         * 语义上也该这样判：**「这首歌从哪儿来」是整首的属性，「这一段在不在
         * 缓存里」是分段的属性**。一旦确认这首歌要联网，它就是一首网络歌，
         * 后面读到几段缓存不代表「这首是缓存歌」。
         *
         * 反过来（`reportNetwork` 覆盖 `Cached`）仍然允许：一首已经下载完的歌
         * 不该因为某次预加载碰了网络就改口。那条路径在 `resetForTrack` 里由
         * `downloadedKeys` 提前判掉，`reportNetwork` 里的 `emit` 也只在
         * `key == currentKey` 时生效。
         *
         * **投送写下的结论不参与这个判断**：那条记录说的是设备那一端，
         * 本机这一段读到缓存就是读到缓存，不该被它压住。见 `castKeys` 的说明。
         */
        val known = routes[key]
        val fromCast = key in castKeys
        if (!fromCast && (known == PlaybackRoute.Direct || known == PlaybackRoute.Proxy)) return
        routes[key] = PlaybackRoute.Cached
        castKeys.remove(key)
        if (key == currentKey) emit(PlaybackRoute.Cached)
    }

    /**
     * 预解析给出的「预期」路线。
     *
     * 只是兜底：还没播（比如刚恢复的播放现场）时确实没人开过数据源，但用户打开播放页
     * 就该看到这首会走哪条路——解析结果已经能回答这个问题了。
     * 真连上游或读到缓存时的上报都会盖掉它。
     */
    @Synchronized
    fun reportExpected(key: String, route: PlaybackRoute) {
        if (routes.containsKey(key)) return
        if (key != currentKey) return
        emit(route)
    }

    /**
     * 局域网投送时，**设备那一端实际从哪儿取到了音频**。
     *
     * ## 为什么需要这个入口
     *
     * 上面三个上报都来自本机播放器（`SakuraDataSource` / `CacheDataSource`）。
     * 但投送走的是另一条完全独立的路径：
     *
     * - **妙播**：手机自己把整首**下载**到 `cacheDir/miplay` 再编码推流，
     *   根本不经过 ExoPlayer 的 `CacheDataSource`；
     * - **DLNA**：把 URL 交给电视，电视自己去取，手机一个字节都不碰。
     *
     * 于是投送期间 `PlaybackRouteTracker` 收不到任何上报，角标就**冻在投放开始
     * 前的那一刻**——实测用户看到的是「投放中一直显示 CDN，退出投放后立刻变缓存」。
     * 那个 CDN 是投放前本机播放留下的结论，和投放这件事毫无关系。
     *
     * ## 判据是实测的，不是猜的
     *
     * 妙播的 `download()` 命中缓存时会打日志「音频命中缓存 N KB，跳过下载」，
     * 实测整首命中（12683 KB = 整首大小）。那种情况下**这一次投送没有联网**，
     * 角标就该是「缓存」。
     *
     * @param key 曲目键（`平台:ID:音质`），必须和播放器用的是同一个，
     *   否则 `key == currentKey` 判不上，界面不会更新。
     * @param route 这次投送实际的取流路线。
     */
    @Synchronized
    fun reportCastRoute(key: String, route: PlaybackRoute) {
        routes[key] = route
        castKeys.add(key)
        if (key == currentKey) emit(route)
    }

    /**
     * 投送结束时清掉投送写下的结论，让本机播放器重新判。
     *
     * ## 为什么必须清
     *
     * [reportCachedRead] 和 [onSourceOpened] 看到 `Direct` 会**直接返回**
     * （防角标在缓存和 CDN 之间闪烁）。所以 `reportCastRoute` 留下的
     * `Direct` 会一直压着：收回投放后本机明明在读缓存，角标还是 CDN。
     * 用户实测到的正是「退出投放之后才变成缓存」。
     *
     * ## 为什么清全部，而不是只清当前这首
     *
     * 投送记录和本机播放记录写在**同一张表**里，而且投送期间可能切过歌
     * （`startTrackWatch` 会让本机跟着换曲），此时「当前这首」已经不是
     * 投放开始时那首了。逐首清会漏。
     *
     * 全清是安全的：清掉只意味着「下次播到这首歌时重新判一次」，
     * 而重判的依据是真实的缓存命中情况，不会得出错误结论。
     *
     * ## 清完只回 [PlaybackRoute.Unknown]，**不自己猜**
     *
     * 早先这里试过「立刻用缓存探测给个结论」，判据是
     * `cachedBytes(key, 0, Long.MAX_VALUE) > 0`。这是错的：
     * `getCachedBytes` 返回的是**已缓存的字节数**，不是「整首都在」——
     * 只缓存了开头十几秒的歌同样大于 0，于是收回投放后角标会显示
     * 「缓存」，而实际一播就要联网。
     *
     * 真正知道「这一遍从哪儿读」的只有数据源本身。[PlaybackRouteTracker]
     * 的 `onSourceOpened` 会在数据源重新打开的那一刻给出准确结论，
     * 这里回 Unknown 让它去判——界面上最多空几百毫秒，不会显示错的。
     */
    @Synchronized
    fun forgetCastRoutes() {
        routes.clear()
        castKeys.clear()
        emit(PlaybackRoute.Unknown)
    }

    /**
     * 缓存读取的回调每读一块就来一次，值没变就别发——
     * 否则同一首歌每次读盘都要把整棵播放页重组一遍。
     */
    private fun emit(route: PlaybackRoute) {
        if (_route.value != route) {
            _route.tryEmit(route)
        }
    }

    private companion object {
        const val MAX_TRACKED = 64
    }
}
