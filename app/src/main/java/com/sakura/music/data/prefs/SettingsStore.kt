package com.sakura.music.data.prefs

import androidx.compose.ui.graphics.Color
import com.sakura.music.ui.theme.CustomAccent
import kotlin.math.roundToInt
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.sakura.music.BuildConfig
import com.sakura.music.data.model.Platform
import com.sakura.music.data.model.Quality
import com.sakura.music.ui.theme.AccentTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "sakura_music_settings")

/** 应用级偏好：外观、音质、播放模式、音源偏好，以及「直连不通」的平台记录。 */
class SettingsStore(private val context: Context, private val scope: CoroutineScope) {

    private object Keys {
        /** 音频缓存上限（MB）。 */
        val AudioCacheMb = intPreferencesKey("audio_cache_mb")
        /** 封面缓存上限（MB）。 */
        val CoverCacheMb = intPreferencesKey("cover_cache_mb")
        /** 歌词缓存有效期（天），[FOREVER] 表示永不过期。 */
        val LyricCacheDays = intPreferencesKey("lyric_cache_days")
        /** 歌曲与专辑信息缓存有效期（天），[FOREVER] 表示永不过期。 */
        val MetaCacheDays = intPreferencesKey("meta_cache_days")
        val Accent = stringPreferencesKey("accent")

    /*
     * 自定义配色的两个色值，存成 `#RRGGBB`。
     *
     * 和桌面端 `customAccent` / `customAccent2`（`stores/theme.ts:105-108`）
     * 同一个思路：预设是常量，自定义是运行时值，得单独存。
     */
    val CustomAccent = stringPreferencesKey("custom_accent")
    val CustomAccent2 = stringPreferencesKey("custom_accent2")
        val ThemeMode = stringPreferencesKey("theme_mode")
        /** 详情页头部版式（沉浸式 / 经典）。 */
        val DetailHeader = stringPreferencesKey("detail_header_style")
        /** 全屏播放页样式（MD3 / 经典 / 雾窗）。 */
        val NowPlaying = stringPreferencesKey("now_playing_style")
        val Quality = stringPreferencesKey("quality")
        val PlayMode = stringPreferencesKey("play_mode")
        /** 是否与其他应用同时出声（不抢占音频焦点）。 */
        val MixWithOthers = booleanPreferencesKey("mix_with_others")
        /** 仅在 Wi-Fi 下联网取流；移动网络下只播已缓存的歌。 */
        val WifiOnly = booleanPreferencesKey("wifi_only")
        /** 发现页那条「第三方账号绑定请在网页端完成」的提示：关掉之后不再出现。 */
        val BindingHintDismissed = booleanPreferencesKey("binding_hint_dismissed")
        val PreferredPlatform = stringPreferencesKey("preferred_platform")
        /** 直连被 CDN 拒过的平台：这些平台之后一律走网关中转（只对「智能」有用）。 */
        val ProxyOnlyPlatforms = stringSetPreferencesKey("proxy_only_platforms")

        /**
         * 局域网投放的协议开关。
         *
         * 每个协议一位，没有独立的总闸——全关就是彻底停用，任一开启就只启那一套。
         * 关掉时不只是隐藏界面：SSDP 的组播 socket 不会再发、设备列表会清空，
         * 这样「关」在网络层面是可验证的。
         */
        val LanDlnaEnabled = booleanPreferencesKey("lan_dlna_enabled")
        val LanMiplayEnabled = booleanPreferencesKey("lan_miplay_enabled")

        /**
         * 投送时显示给设备的名字（桌面端叫「设备名」）。
         *
         * 会出现在两处：妙播握手后的 `SET_LOCAL_DEVICE_INFO(0x0058)`，
         * 以及 `SET_MEDIA_INFO` 的 `mSourceName`——电视的投送卡片上显示的就是它。
         *
         * 不设就由 `LanCasting` 退回默认值，不要让投送因为一个名字失败。
         */
        val LanDeviceName = stringPreferencesKey("lan_device_name")

        /** 每个平台的取流方式（`smart` / `direct` / `proxy`），见 [RoutePreference]。 */
        fun routePreference(platform: Platform) =
            stringPreferencesKey("route_preference_${platform.id}")

        /** 每个平台借用会员的策略（`auto` / `shared` / `own`），见 [VipShareMode]。 */
        fun vipShareMode(platform: Platform) =
            stringPreferencesKey("vip_share_mode_${platform.id}")

        /** 每个网页端播放页效果各存一份 tuning patch（JSON），空对象就是全用默认值。 */
        fun effectSettings(effectId: String) =
            stringPreferencesKey("now_playing_effect_settings_$effectId")
        val RememberedUsername = stringPreferencesKey("remembered_username")

        /** 搜索记录：换行分隔（关键词里的空白在存之前就被压平了，不会含换行）。 */
        val SearchHistory = stringPreferencesKey("search_history")

        /**
         * 平台开关。存「关掉的」而不是「开着的」：
         * 默认全开，空集就是默认值，不必在升级时补写一遍。
         */
        val DisabledPlatforms = stringSetPreferencesKey("disabled_platforms")

        /** 关掉的能力，记成 `platform:capability`；同样默认全开。 */
        val DisabledCapabilities = stringSetPreferencesKey("disabled_capabilities")
    }

    /**
     * 网关地址单独存在 SharedPreferences 里，没有跟其它偏好一起进 DataStore。
     *
     * 原因是请求链路要同步拿地址（OkHttp 建请求时没有挂起的机会），而 DataStore 是异步的，
     * 首帧到第一次读取之间会有一个拿到默认值的窗口。SharedPreferences 读取是同步的，
     * 地址改完立刻生效，不存在这个窗口。
     */
    private val gatewayPrefs = context.getSharedPreferences(PREFS_GATEWAY, Context.MODE_PRIVATE)

    private val _gatewayUrl = MutableStateFlow(
        gatewayPrefs.getString(KEY_GATEWAY_URL, null)
            ?.let(::normalizeGatewayUrl)
            ?: DEFAULT_GATEWAY_URL
    )

    /** 当前生效的网关地址（已规范化）。 */
    val gatewayUrl: StateFlow<String> = _gatewayUrl.asStateFlow()

    /** 同步读取，供请求链路使用——它们没有挂起的机会。 */
    fun gatewayUrlNow(): String = _gatewayUrl.value

    val audioCacheMb: Flow<Int> = context.settingsDataStore.data
        .map { it[Keys.AudioCacheMb] ?: DEFAULT_AUDIO_CACHE_MB }

    val coverCacheMb: Flow<Int> = context.settingsDataStore.data
        .map { it[Keys.CoverCacheMb] ?: DEFAULT_COVER_CACHE_MB }

    val lyricCacheDays: Flow<Int> = context.settingsDataStore.data
        .map { it[Keys.LyricCacheDays] ?: DEFAULT_LYRIC_CACHE_DAYS }

    val metaCacheDays: Flow<Int> = context.settingsDataStore.data
        .map { it[Keys.MetaCacheDays] ?: DEFAULT_META_CACHE_DAYS }

    val accent: Flow<AccentTheme> = context.settingsDataStore.data
        .map { AccentTheme.fromId(it[Keys.Accent]) }

    /**
     * 自定义配色的两个色值。
     *
     * 解析失败（没存过 / 存了脏值）时回落到桌面端的默认值——深海那一对，
     * 和 `DEFAULT_CUSTOM_ACCENT` 一致。返回 `Pair(主色, 次色)`，
     * 直接喂给 `SakuraTheme(customAccent = ...)`。
     */
    val customAccent: Flow<Pair<Color, Color>> = context.settingsDataStore.data
        .map { prefs ->
            parseHexColor(prefs[Keys.CustomAccent], CustomAccent.DefaultPrimary) to
                parseHexColor(prefs[Keys.CustomAccent2], CustomAccent.DefaultSecondary)
        }

    val themeMode: Flow<ThemeMode> = context.settingsDataStore.data
        .map { ThemeMode.fromId(it[Keys.ThemeMode]) }

    val detailHeaderStyle: Flow<DetailHeaderStyle> = context.settingsDataStore.data
        .map { DetailHeaderStyle.fromId(it[Keys.DetailHeader]) }

    /**
     * 全屏页样式的常驻缓存：播放页每次展开都会重新进组合，普通 Flow 的 initialValue
     * 会先画一帧默认样式再淡切过去，看起来就是「闪一下经典页」。这里在 App 级 scope
     * 里一直收着 DataStore，切样式时也立刻改值，UI 首帧就能拿到真实样式。
     */
    private val _nowPlayingStyle = MutableStateFlow(NowPlayingStyle.Default)
    val nowPlayingStyle: StateFlow<NowPlayingStyle> = _nowPlayingStyle.asStateFlow()

    init {
        scope.launch {
            context.settingsDataStore.data
                .map { NowPlayingStyle.fromId(it[Keys.NowPlaying]) }
                .collect { _nowPlayingStyle.value = it }
        }
    }

    /** 效果设置面板存的「改过的字段」；空 JSON 表示全用该效果的默认 tuning。 */
    fun effectSettings(effectId: String): Flow<String> = context.settingsDataStore.data
        .map { it[Keys.effectSettings(effectId)] ?: "{}" }

    val quality: Flow<Quality> = context.settingsDataStore.data
        .map { Quality.fromId(it[Keys.Quality]) }

    val playMode: Flow<PlayMode> = context.settingsDataStore.data
        .map { PlayMode.fromId(it[Keys.PlayMode]) }

    /**
     * 和其他应用一起播放。
     *
     * 默认关闭：正常播放时应当抢占音频焦点，别的应用出声就暂停，这是用户对播放器的预期。
     * 打开之后就各放各的（导航播报、视频配音之类需要混在一起的场景）。
     */
    val mixWithOthers: Flow<Boolean> = context.settingsDataStore.data
        .map { it[Keys.MixWithOthers] ?: false }

    /**
     * 仅 Wi-Fi：移动网络下不联网取音频，只播已经缓存（或下载）下来的歌。
     *
     * 默认关闭：这是「省流量」的取舍，开不开由用户决定。
     */
    val wifiOnly: Flow<Boolean> = context.settingsDataStore.data
        .map { it[Keys.WifiOnly] ?: false }

    /** 用户手动指定的音源平台；为空表示按歌曲自带的优先级。 */
    val preferredPlatform: Flow<Platform?> = context.settingsDataStore.data
        .map { it[Keys.PreferredPlatform]?.let(Platform::fromId)?.takeIf { p -> p.isKnown } }

    /**
     * 发现页那条「第三方账号绑定请在网页端完成」的提示被关掉没有。
     *
     * 只记在本机：它说的是「这台设备的界面别再提示」，没有理由跨设备同步。
     * 关掉是永久的——那句话解释的东西不会变（手机端就是绑不了），看明白一次就够。
     */
    val bindingHintDismissed: Flow<Boolean> = context.settingsDataStore.data
        .map { it[Keys.BindingHintDismissed] ?: false }

    suspend fun dismissBindingHint() = edit { it[Keys.BindingHintDismissed] = true }

    val proxyOnlyPlatforms: Flow<Set<Platform>> = context.settingsDataStore.data
        .map { prefs -> (prefs[Keys.ProxyOnlyPlatforms] ?: emptySet()).map(Platform::fromId).toSet() }

    /** 某个平台的取流方式；没设过就是「智能」。 */
    fun routePreference(platform: Platform): Flow<RoutePreference> = context.settingsDataStore.data
        .map { RoutePreference.fromId(it[Keys.routePreference(platform)]) }

    /**
     * 各平台借用会员的策略；没设过的平台就是 [VipShareMode.Default]。
     *
     * 一次收齐整张表：播放器解析地址时要同步查，界面也要按平台画下拉框，
     * 分成两个流各自收集只会让两边更容易对不上。
     */
    val vipShareModes: Flow<Map<Platform, VipShareMode>> = context.settingsDataStore.data
        .map { prefs ->
            Platform.known.associateWith { platform ->
                VipShareMode.fromId(prefs[Keys.vipShareMode(platform)])
            }
        }

    val rememberedUsername: Flow<String> = context.settingsDataStore.data
        .map { it[Keys.RememberedUsername].orEmpty() }

    /** 搜索记录，最近搜过的在最前。 */
    val searchHistory: Flow<List<String>> = context.settingsDataStore.data
        .map { decodeHistory(it[Keys.SearchHistory]) }

    /**
     * 平台开关（总开关 + 能力开关）。
     *
     * 冷启动先用本地这份渲染，`PlatformPrefsRepository` 随后会用云端那份覆盖它。
     */
    val platformPrefs: Flow<PlatformPrefs> = context.settingsDataStore.data
        .map { prefs ->
            val disabledPlatforms = (prefs[Keys.DisabledPlatforms] ?: emptySet())
                .map(Platform::fromId)
                .toSet()
            val disabledCapabilities = prefs[Keys.DisabledCapabilities] ?: emptySet()
            PlatformPrefs(
                enabled = Platform.known.associateWith { it !in disabledPlatforms },
                capabilities = Platform.known.associateWith { platform ->
                    PlatformCapability.entries.associateWith { capability ->
                        "${platform.id}:${capability.id}" !in disabledCapabilities
                    }
                },
            )
        }

    suspend fun setAudioCacheMb(value: Int) = edit { it[Keys.AudioCacheMb] = value }

    suspend fun setCoverCacheMb(value: Int) = edit { it[Keys.CoverCacheMb] = value }

    suspend fun setLyricCacheDays(value: Int) = edit { it[Keys.LyricCacheDays] = value }

    suspend fun setMetaCacheDays(value: Int) = edit { it[Keys.MetaCacheDays] = value }

    /*
     * 存桌面端的 `id`（`deep` / `sakura` / ...）而不是枚举名。
     *
     * 枚举名是 `Deep` / `Sakura` 这种大驼峰，和桌面端 `PALETTES` 里的
     * `deep` / `sakura` 对不上——存 id 才能两边对着看。`AccentTheme.fromId`
     * 两种写法都认，所以老存档（存的是枚举名）照样读得回来。
     */
    suspend fun setAccent(value: AccentTheme) = edit { it[Keys.Accent] = value.id }

    /**
     * 改自定义配色的色值。
     *
     * 顺手切到「自定义」那套——用户既然在调色，就是要用它。对齐桌面端
     * `setCustomAccent()`（`stores/theme.ts:197-201`）的行为。
     */
    suspend fun setCustomAccent(primary: Color, secondary: Color) = edit { prefs ->
        prefs[Keys.CustomAccent] = primary.toHexString()
        prefs[Keys.CustomAccent2] = secondary.toHexString()
        prefs[Keys.Accent] = AccentTheme.Custom.id
    }

    suspend fun setThemeMode(value: ThemeMode) = edit { it[Keys.ThemeMode] = value.name }

    suspend fun setDetailHeaderStyle(value: DetailHeaderStyle) = edit {
        it[Keys.DetailHeader] = value.id
    }

    suspend fun setNowPlayingStyle(value: NowPlayingStyle) {
        _nowPlayingStyle.value = value
        edit { it[Keys.NowPlaying] = value.id }
    }

    /** 整块覆盖该效果的设置 patch；面板里滑块松手、开关切换时才落盘。 */
    suspend fun setEffectSettings(effectId: String, raw: String) = edit {
        it[Keys.effectSettings(effectId)] = raw
    }

    suspend fun setQuality(value: Quality) = edit { it[Keys.Quality] = value.id }

    suspend fun setPlayMode(value: PlayMode) = edit { it[Keys.PlayMode] = value.name }

    suspend fun setMixWithOthers(value: Boolean) = edit { it[Keys.MixWithOthers] = value }

    suspend fun setWifiOnly(value: Boolean) = edit { it[Keys.WifiOnly] = value }

    /* ------------------------------ 局域网投放 ------------------------------ */

    /**
     * DLNA 开关。
     *
     * 默认关闭：这是「把声音交给局域网里另一台设备」的能力，用户没主动打开之前
     * 不该有任何组播流量发出去。
     */
    val lanDlnaEnabled: Flow<Boolean> = context.settingsDataStore.data
        .map { it[Keys.LanDlnaEnabled] ?: false }

    /**
     * 小米妙播。
     *
     * 默认关闭，而且**理由比 DLNA 更强**：妙播不是「设备自己去 CDN 拉」，
     * 是手机把整首歌编码成 AAC 推过去。开着它意味着扫描时手机就会连 8899
     * 做 legacy 只读查询，投送时手机要完整下载音频并持续上行。
     */
    val lanMiplayEnabled: Flow<Boolean> = context.settingsDataStore.data
        .map { it[Keys.LanMiplayEnabled] ?: false }

    suspend fun setLanDlnaEnabled(value: Boolean) = edit { it[Keys.LanDlnaEnabled] = value }

    suspend fun setLanMiplayEnabled(value: Boolean) = edit { it[Keys.LanMiplayEnabled] = value }

    /**
     * 投送时显示给设备的名字。
     *
     * 空串 = 用默认值（删掉键，不存一个和默认一样的东西）。
     */
    val lanDeviceName: Flow<String> = context.settingsDataStore.data
        .map { it[Keys.LanDeviceName]?.trim().orEmpty() }

    suspend fun setLanDeviceName(value: String) = edit { prefs ->
        val trimmed = value.trim()
        if (trimmed.isEmpty()) prefs.remove(Keys.LanDeviceName)
        else prefs[Keys.LanDeviceName] = trimmed
    }

    suspend fun setPreferredPlatform(value: Platform?) = edit { prefs ->
        if (value == null || !value.isKnown) prefs.remove(Keys.PreferredPlatform)
        else prefs[Keys.PreferredPlatform] = value.id
    }

    suspend fun rememberProxyOnly(platform: Platform) = edit { prefs ->
        if (!platform.isKnown) return@edit
        val next = (prefs[Keys.ProxyOnlyPlatforms] ?: emptySet()) + platform.id
        prefs[Keys.ProxyOnlyPlatforms] = next
    }

    suspend fun setRoutePreference(platform: Platform, value: RoutePreference) = edit { prefs ->
        if (!platform.isKnown) return@edit
        // 「智能」是默认值：删掉键就是它，不必存一份和默认一样的东西。
        if (value == RoutePreference.Default) prefs.remove(Keys.routePreference(platform))
        else prefs[Keys.routePreference(platform)] = value.id
    }

    suspend fun setVipShareMode(platform: Platform, value: VipShareMode) = edit { prefs ->
        if (!platform.isKnown) return@edit
        // 「自动」是默认值：删掉键就是它。
        if (value == VipShareMode.Default) prefs.remove(Keys.vipShareMode(platform))
        else prefs[Keys.vipShareMode(platform)] = value.id
    }

    /**
     * 忘掉某个平台「直连不通」的记录。
     *
     * 这个判断会被持久化，而触发它的原因常常是一次性的（当时网络不通、上游临时改策略），
     * 所以直连一旦真的成功就得把它抹掉，否则一次失败会把平台永久钉在网关中转上。
     * 出口是「直连」（用户锁直连验证通过就自动清），不再需要单独的重置按钮。
     */
    suspend fun forgetProxyOnly(platform: Platform) = edit { prefs ->
        if (!platform.isKnown) return@edit
        val current = prefs[Keys.ProxyOnlyPlatforms] ?: return@edit
        val next = current - platform.id
        if (next.isEmpty()) prefs.remove(Keys.ProxyOnlyPlatforms)
        else prefs[Keys.ProxyOnlyPlatforms] = next
    }

    suspend fun setRememberedUsername(value: String) = edit {
        if (value.isBlank()) it.remove(Keys.RememberedUsername) else it[Keys.RememberedUsername] = value
    }

    /**
     * 记一条搜索记录。
     *
     * 去重（搜过的词会被提到最前，而不是留下第二条），并截断到 [MAX_SEARCH_HISTORY] 条。
     * 关键词先做空白压平：它同时是存储时的分隔符依据，也免得记录里出现一堆奇怪的空格。
     */
    suspend fun rememberSearch(keyword: String) = edit { prefs ->
        val normalized = normalizeKeyword(keyword)
        if (normalized.isEmpty()) return@edit
        val next = (listOf(normalized) + decodeHistory(prefs[Keys.SearchHistory]).filterNot {
            it.equals(normalized, ignoreCase = true)
        }).take(MAX_SEARCH_HISTORY)
        prefs[Keys.SearchHistory] = next.joinToString(HISTORY_SEPARATOR)
    }

    suspend fun removeSearch(keyword: String) = edit { prefs ->
        val next = decodeHistory(prefs[Keys.SearchHistory]).filterNot {
            it.equals(keyword, ignoreCase = true)
        }
        if (next.isEmpty()) {
            prefs.remove(Keys.SearchHistory)
        } else {
            prefs[Keys.SearchHistory] = next.joinToString(HISTORY_SEPARATOR)
        }
    }

    suspend fun clearSearchHistory() = edit { it.remove(Keys.SearchHistory) }

    /* ------------------------------ 平台开关 ------------------------------ */

    suspend fun setPlatformEnabled(platform: Platform, value: Boolean) = edit { prefs ->
        if (!platform.isKnown) return@edit
        val current = prefs[Keys.DisabledPlatforms] ?: emptySet()
        val next = if (value) current - platform.id else current + platform.id
        if (next.isEmpty()) prefs.remove(Keys.DisabledPlatforms)
        else prefs[Keys.DisabledPlatforms] = next
    }

    suspend fun setCapabilityEnabled(
        platform: Platform,
        capability: PlatformCapability,
        value: Boolean,
    ) = edit { prefs ->
        if (!platform.isKnown) return@edit
        val token = "${platform.id}:${capability.id}"
        val current = prefs[Keys.DisabledCapabilities] ?: emptySet()
        val next = if (value) current - token else current + token
        if (next.isEmpty()) prefs.remove(Keys.DisabledCapabilities)
        else prefs[Keys.DisabledCapabilities] = next
    }

    /** 用云端那份整体覆盖本地（只动平台开关相关的两个键）。 */
    suspend fun applyPlatformPrefs(value: PlatformPrefs) = edit { prefs ->
        val disabledPlatforms = Platform.known
            .filterNot(value::isPlatformEnabled)
            .map { it.id }
            .toSet()
        val disabledCapabilities = Platform.known.flatMap { platform ->
            PlatformCapability.entries
                .filterNot { value.capabilities[platform]?.get(it) ?: true }
                .map { "${platform.id}:${it.id}" }
        }.toSet()

        if (disabledPlatforms.isEmpty()) prefs.remove(Keys.DisabledPlatforms)
        else prefs[Keys.DisabledPlatforms] = disabledPlatforms

        if (disabledCapabilities.isEmpty()) prefs.remove(Keys.DisabledCapabilities)
        else prefs[Keys.DisabledCapabilities] = disabledCapabilities
    }

    /** 保存网关地址；传进来的地址解析不了时回落到默认值（默认值为空，等于清掉地址）。 */
    fun setGatewayUrl(raw: String) {
        val normalized = normalizeGatewayUrl(raw) ?: DEFAULT_GATEWAY_URL
        gatewayPrefs.edit().putString(KEY_GATEWAY_URL, normalized).apply()
        _gatewayUrl.value = normalized
    }

    private suspend fun edit(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        context.settingsDataStore.edit(block)
    }

    companion object {
        /**
         * 构建时注入的默认地址，见 `gradle.properties` 的 `sakura.gateway.url`。
         * 默认是**空的**：不内置内网地址，首次启动由用户在登录页自己填。
         * 应用内保存的地址只是它之上的覆盖值；它为空时「恢复默认」也就没有意义。
         */
        val DEFAULT_GATEWAY_URL: String = BuildConfig.GATEWAY_BASE_URL

        /** 搜索记录留最近这么多条。 */
        const val MAX_SEARCH_HISTORY = 12

        /** 有效期里的「永久」：换算成毫秒后是 Long.MAX_VALUE。 */
        const val FOREVER = -1

        /** 缓存上限里的「不缓存」：滑块最左端。 */
        const val NO_CACHE_MB = 0

        /** 缓存上限里的「无限」：滑块最右端，换算后是 Long.MAX_VALUE。 */
        const val UNLIMITED_MB = -1

        const val DEFAULT_AUDIO_CACHE_MB = 1024
        const val DEFAULT_COVER_CACHE_MB = 128
        const val DEFAULT_LYRIC_CACHE_DAYS = 30
        const val DEFAULT_META_CACHE_DAYS = 7

        /** 天数换算成毫秒；[FOREVER] 映射到 Long.MAX_VALUE。 */
        fun daysToMillis(days: Int): Long =
            if (days < 0) Long.MAX_VALUE else days * 24L * 60 * 60 * 1000

        fun mbToBytes(mb: Int): Long = mb.toLong() * 1024 * 1024

        private const val PREFS_GATEWAY = "sakura_gateway"
        private const val KEY_GATEWAY_URL = "gateway_url"

        /** 搜索记录的存储分隔符：关键词在存之前已压平空白，所以不会含换行。 */
        private const val HISTORY_SEPARATOR = "\n"

        private val WHITESPACE = Regex("\\s+")
    }

    private fun decodeHistory(raw: String?): List<String> =
        raw?.split(HISTORY_SEPARATOR)
            ?.map(::normalizeKeyword)
            ?.filter { it.isNotEmpty() }
            ?.take(MAX_SEARCH_HISTORY)
            ?: emptyList()

    /** 压平空白并去掉首尾空格；搜索关键词本来也不需要多段空白。 */
    private fun normalizeKeyword(keyword: String): String =
        keyword.trim().replace(WHITESPACE, " ").trim()
}

/** 面向界面的播放模式：把底层的「循环开关」与「随机开关」合成一个列表。 */
enum class PlayMode(val label: String) {
    /** 顺序播放，播完即停。 */
    Order("顺序播放"),

    /** 列表循环。 */
    All("列表循环"),

    /** 单曲循环。 */
    One("单曲循环"),

    /** 随机播放。 */
    Shuffle("随机播放");

    /** 播放器顶栏那个按钮的循环顺序：顺序 → 列表循环 → 单曲循环 → 随机 → 顺序。 */
    fun next(): PlayMode = when (this) {
        Order -> All
        All -> One
        One -> Shuffle
        Shuffle -> Order
    }

    companion object {
        /** 认不出的 id 归到 [All]（设置里存的值、用户手改过的存档都可能认不出）。 */
        fun fromId(id: String?): PlayMode = fromIdOrNull(id) ?: All

        /**
         * 认不出就返回 null。
         *
         * 与 [fromId] 的区别是**不替调用方兜底**：协议里过来的模式值认不出时，
         * 调用方要的是「这条别理它」，而不是「当成列表循环」。
         */
        fun fromIdOrNull(id: String?): PlayMode? =
            id?.let { value -> entries.firstOrNull { it.name.equals(value, ignoreCase = true) } }

        /** 协议用的取值：`order` / `all` / `one` / `shuffle`（与 [fromId] 互为逆）。 */
        fun wireOf(mode: PlayMode): String = mode.name.lowercase()
    }
}


/**
 * 把 `#RRGGBB` 解析成 [Color]，失败时回落到 [fallback]。
 *
 * 桌面端用 `/^#[0-9a-f]{6}$/i` 校验（`stores/theme.ts:72-74`），这里同样
 * 只认这一种写法：不带 `#`、带 alpha、三位简写都不收——宁可回落到默认色，
 * 也不要猜用户想表达什么。
 */
private fun parseHexColor(raw: String?, fallback: Color): Color {
    if (raw == null || !Regex("^#[0-9a-fA-F]{6}$").matches(raw)) return fallback
    return Color(raw.removePrefix("#").toLong(16) or 0xFF000000L)
}

/** 把 [Color] 写成 `#RRGGBB`（丢掉 alpha）。和 [parseHexColor] 互为逆。 */
private fun Color.toHexString(): String {
    val r = (red * 255f).roundToInt().coerceIn(0, 255)
    val g = (green * 255f).roundToInt().coerceIn(0, 255)
    val b = (blue * 255f).roundToInt().coerceIn(0, 255)
    return "#%02x%02x%02x".format(r, g, b)
}