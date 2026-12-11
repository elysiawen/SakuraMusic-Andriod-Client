package com.sakura.music.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.SliderDefaults
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.sakura.music.ui.theme.CustomAccent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.SettingsBrightness
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sakura.music.AppContainer
import com.sakura.music.BuildConfig
import com.sakura.music.data.cache.CacheKind
import com.sakura.music.data.cache.CacheManager
import com.sakura.music.data.cache.CacheUsage
import com.sakura.music.data.model.Platform
import com.sakura.music.data.model.Quality
import com.sakura.music.data.prefs.DetailHeaderStyle
import com.sakura.music.data.prefs.NowPlayingStyle
import com.sakura.music.data.prefs.PlatformCapability
import com.sakura.music.data.prefs.PlayMode
import com.sakura.music.data.prefs.RoutePreference
import com.sakura.music.data.prefs.SettingsStore
import com.sakura.music.data.prefs.ThemeMode
import com.sakura.music.ui.appContainer
import com.sakura.music.ui.components.ChoiceSheet
import com.sakura.music.ui.components.ConfirmDialog
import com.sakura.music.ui.components.GatewayDialog
import com.sakura.music.ui.components.LabelValueRow
import com.sakura.music.ui.components.ListBottomPadding
import com.sakura.music.ui.components.SakuraCard
import com.sakura.music.ui.components.SakuraTopBar
import com.sakura.music.ui.components.SectionHeader
import com.sakura.music.ui.components.SettingRow
import com.sakura.music.ui.components.SwitchRow
import com.sakura.music.ui.navigation.SakuraNavigator
import com.sakura.music.ui.rememberAppViewModel
import com.sakura.music.ui.theme.AccentTheme
import com.sakura.music.ui.theme.lightAccent
import com.sakura.music.ui.util.formatBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private enum class SheetKind {
    Quality, PlayMode, Platform, LyricTtl, MetaTtl, RouteNetease, RouteQq, HeaderStyle,
    NowPlayingStyle,
}

/**
 * 设置：外观（强调色 / 深浅色）、平台（总开关 + 能力开关）、播放、网络与关于。
 *
 * 平台排在播放之前：它决定了播放区里那些跨平台选项还有没有意义 ——
 * 只剩一个平台时，「优先音源」整行隐藏，连接方式也只留这一个平台的一行。
 *
 * 网关地址默认取构建配置（`gradle.properties` 的 `sakura.gateway.url`），
 * 但可以在这里直接改，改完立刻生效、不用重新打包。
 */
@Composable
fun SettingsScreen(navigator: SakuraNavigator) {
    val container = appContainer()
    val scope = rememberCoroutineScope()

    val accent by container.settings.accent.collectAsStateWithLifecycle(initialValue = AccentTheme.Default)
    /*
     * 自定义配色的两个色值。点「自定义」那格时拿它做取色面板的初值——
     * 用户上次调过的颜色，不该被重置成默认。
     */
    val customAccent by container.settings.customAccent.collectAsStateWithLifecycle(
        initialValue = CustomAccent.DefaultPrimary to CustomAccent.DefaultSecondary,
    )
    val themeMode by container.settings.themeMode
        .collectAsStateWithLifecycle(initialValue = ThemeMode.System)
    val headerStyle by container.settings.detailHeaderStyle
        .collectAsStateWithLifecycle(initialValue = DetailHeaderStyle.Default)
    val nowPlayingStyle by container.settings.nowPlayingStyle.collectAsStateWithLifecycle()
    val quality by container.settings.quality.collectAsStateWithLifecycle(initialValue = Quality.Default)
    val playMode by container.settings.playMode.collectAsStateWithLifecycle(initialValue = PlayMode.All)
    val mixWithOthers by container.settings.mixWithOthers.collectAsStateWithLifecycle(initialValue = false)
    val wifiOnly by container.settings.wifiOnly.collectAsStateWithLifecycle(initialValue = false)
    val lanDlna by container.settings.lanDlnaEnabled.collectAsStateWithLifecycle(initialValue = false)
    val lanMiplay by container.settings.lanMiplayEnabled.collectAsStateWithLifecycle(initialValue = false)
    val preferredPlatform by container.settings.preferredPlatform.collectAsStateWithLifecycle(initialValue = null)
    val neteaseRoute by container.settings.routePreference(Platform.NETEASE)
        .collectAsStateWithLifecycle(initialValue = RoutePreference.Default)
    val qqRoute by container.settings.routePreference(Platform.QQ)
        .collectAsStateWithLifecycle(initialValue = RoutePreference.Default)
    val gatewayUrl by container.settings.gatewayUrl.collectAsStateWithLifecycle()
    val lanDeviceName by container.settings.lanDeviceName.collectAsStateWithLifecycle(initialValue = "")
    val audioCacheMb by container.settings.audioCacheMb
        .collectAsStateWithLifecycle(initialValue = SettingsStore.DEFAULT_AUDIO_CACHE_MB)
    val coverCacheMb by container.settings.coverCacheMb
        .collectAsStateWithLifecycle(initialValue = SettingsStore.DEFAULT_COVER_CACHE_MB)
    val lyricCacheDays by container.settings.lyricCacheDays
        .collectAsStateWithLifecycle(initialValue = SettingsStore.DEFAULT_LYRIC_CACHE_DAYS)
    val metaCacheDays by container.settings.metaCacheDays
        .collectAsStateWithLifecycle(initialValue = SettingsStore.DEFAULT_META_CACHE_DAYS)
    val platformPrefs by container.platformPrefs.state.collectAsStateWithLifecycle()
    /** 总开关还开着的平台。只剩一个时，跨平台的选择项就没有意义了（见下方各处判断）。 */
    val activePlatforms = Platform.known.filter { platformPrefs.isPlatformEnabled(it) }

    val cacheVm = rememberAppViewModel { CacheSettingsViewModel(it.cacheManager) }
    val cacheUsage by cacheVm.usage.collectAsStateWithLifecycle()
    val cacheWorking by cacheVm.working.collectAsStateWithLifecycle()

    var openSheet by remember { mutableStateOf<SheetKind?>(null) }

    /** 自定义配色的取色面板。和 [openSheet] 分开：它是覆盖在设置页上的一层，不是选项列表。 */
    var showCustomAccent by remember { mutableStateOf(false) }
    /** 平台开关的拦截提示（例如不能把最后一个可搜索的平台关掉）。 */
    var platformNotice by remember { mutableStateOf<String?>(null) }
    var showGateway by remember { mutableStateOf(false) }
    var showDeviceName by remember { mutableStateOf(false) }
    var pendingClear by remember { mutableStateOf<CacheKind?>(null) }
    var confirmClearAll by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            SakuraTopBar(
                title = "设置",
                subtitle = "外观、播放、网络与存储",
                onBack = navigator::back,
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding())
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = ListBottomPadding),
        ) {
            Spacer(Modifier.height(8.dp))

            SectionHeader("外观")
            SakuraCard {
                AccentPicker(
                    selected = accent,
                    customAccent = customAccent,
                    onSelect = { scope.launch { container.settings.setAccent(it) } },
                    onPickCustom = { showCustomAccent = true },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Spacer(Modifier.height(14.dp))
                ThemeModePicker(
                    selected = themeMode,
                    onSelect = { scope.launch { container.settings.setThemeMode(it) } },
                )
                // 三个方块自己不带内边距，不留这一下的话分割线会直接贴在它们下沿上。
                Spacer(Modifier.height(14.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingRow(
                    title = "详情页样式",
                    subtitle = headerStyle.hint,
                    onClick = { openSheet = SheetKind.HeaderStyle },
                    trailing = { ValueText(headerStyle.label) },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingRow(
                    title = "播放页样式",
                    subtitle = nowPlayingStyle.hint,
                    onClick = { openSheet = SheetKind.NowPlayingStyle },
                    trailing = { ValueText(nowPlayingStyle.label) },
                )
            }

            Spacer(Modifier.height(22.dp))

            /*
             * 局域网投放单独一段。
             *
             * 默认全关：这是「把声音交给局域网里另一台设备」的能力，用户没主动打开之前
             * 不该有任何组播流量发出去（SSDP 的 M-SEARCH、mDNS 的查询、8009 端口扫描）。
             * 关掉时也不只是隐藏界面——设备列表会清空，网络层面是可验证的「没在发」。
             */
            SectionHeader("局域网投放")
            SakuraCard {
                Text(
                    text = "把声音投到同一网络里的电视、音箱。DLNA 的音频由设备" +
                        "自己去平台 CDN 取，手机只发控制指令，不转发音频。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                /*
                 * 设备名放在这一段**第一位**。
                 *
                 * 用户实测的反馈：这三个设置里设备名是最常改的（换了手机、
                 * 家里有两台设备重名），排在两个协议开关后面要往下找。
                 *
                 * **一处改名，两处生效**——和桌面端对齐（那边只有一个
                 * `config.deviceName`）：
                 * - DLNA 的 `friendlyName`、妙播的 `SET_MEDIA_INFO` 来源名；
                 * - 「一起听」多设备列表里别人看到的你的名字。
                 *
                 * 副标题把「显示在哪儿」写清楚，否则用户不知道改了有什么用——
                 * 这个名字出现在**别的设备**上，不是本机界面里。
                 */
                SettingRow(
                    title = "设备名",
                    subtitle = lanDeviceName.ifBlank {
                        "${com.sakura.music.core.lan.LanCasting.defaultDeviceName()}（默认）"
                    } + " · 投送和一起听都用它",
                    onClick = { showDeviceName = true },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SwitchRow(
                    title = "DLNA",
                    subtitle = "电视、Soundbar、老式音箱。SSDP 组播发现，HTTP SOAP 控制",
                    checked = lanDlna,
                    onCheckedChange = { scope.launch { container.settings.setLanDlnaEnabled(it) } },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SwitchRow(
                    title = "小米妙播",
                    /*
                     * 这条副标题必须把代价说清楚。
                     *
                     * 妙播和上面两个协议的模型完全不同：上面是「设备去 CDN 拉」，
                     * 妙播是「手机把整首歌编码成 AAC 推过去」。用户不提前知道的话，
                     * 投送时那几秒等待、手机发烫、流量消耗都会被当成 bug。
                     */
                    subtitle = "小米电视 / 音箱 / 平板。注意：这个协议要把音频编码后从手机推过去，" +
                        "会占用手机流量和电量，投送开始前有几秒准备时间",
                    checked = lanMiplay,
                    onCheckedChange = { scope.launch { container.settings.setLanMiplayEnabled(it) } },
                )
            }

            Spacer(Modifier.height(22.dp))

            /*
             * 平台放在播放之前：它决定了下面那些播放项有没有意义
             * （只剩一个平台时，「优先音源」与两行连接方式都无从选起）。
             *
             * 局域网投放排在平台**之前**：它是「把声音投到另一台设备」，
             * 和平台内容本身无关，是更高一层的能力。用户实测的反馈也是
             * 更常来改这一段（尤其设备名）。
             */
            SectionHeader("平台")
            SakuraCard {
                // 说明放在最上面：卡片开头不能是一条分割线，那会让它“压在一条空线上”。
                Text(
                    text = "存在 Sakura 账号下，登录后自动同步，与网页端共用同一份。" +
                        "只影响搜索与推荐；收藏、歌单、历史里已有的歌照常播放。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                )
                Platform.known.forEach { platform ->
                    val platformOn = platformPrefs.isPlatformEnabled(platform)
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    SwitchRow(
                        title = "启用${platform.label}",
                        subtitle = if (platformOn) {
                            "关掉后这个平台的搜索、推荐、账号歌单一起停用"
                        } else {
                            "已停用，下面的能力设置会保留"
                        },
                        checked = platformOn,
                        onCheckedChange = { checked ->
                            scope.launch {
                                platformNotice = container.platformPrefs
                                    .setPlatformEnabled(platform, checked)
                            }
                        },
                    )
                    /*
                     * 只展示对这个客户端有意义的能力：
                     * 音乐库是网关自建数据（收藏 / 自建歌单 / 历史），没有「按平台浏览账号歌单」
                     * 的页面，所以 library 这一项在这里不出现；它的值仍随云端同步给网页端。
                     */
                    PlatformCapability.entries
                        .filter { it != PlatformCapability.LIBRARY }
                        .forEach { capability ->
                            SwitchRow(
                                title = capability.label,
                                subtitle = capability.hint,
                                checked = platformPrefs.isEnabled(platform, capability),
                                enabled = platformOn,
                                onCheckedChange = { checked ->
                                    scope.launch {
                                        platformNotice = container.platformPrefs
                                            .setCapabilityEnabled(platform, capability, checked)
                                    }
                                },
                                modifier = Modifier.padding(start = 14.dp),
                            )
                        }
                }
                platformNotice?.let { notice ->
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text(
                        text = notice,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    )
                }
            }

            Spacer(Modifier.height(22.dp))

            SectionHeader("播放")
            SakuraCard {
                SettingRow(
                    title = "音质",
                    subtitle = "拿不到指定档位时网关自动降级，播放页显示实际拿到的档位",
                    onClick = { openSheet = SheetKind.Quality },
                    trailing = {
                        Text(
                            text = quality.label,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingRow(
                    title = "播放模式",
                    subtitle = "顺序 / 列表循环 / 单曲循环 / 随机",
                    onClick = { openSheet = SheetKind.PlayMode },
                    trailing = {
                        Text(
                            text = playMode.label,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                )
                // 只剩一个平台时没有「优先」可讲：整行连同分割线一起不出现。
                if (activePlatforms.size > 1) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    SettingRow(
                        title = "优先音源",
                        subtitle = "同一首歌在两个平台都有时，默认用哪个",
                        onClick = { openSheet = SheetKind.Platform },
                        trailing = {
                            Text(
                                text = preferredPlatform?.label ?: "自动",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SwitchRow(
                    title = "与其他应用一起播放",
                    subtitle = "打开后不再抢占音频焦点，其它应用出声时本应用不暂停",
                    checked = mixWithOthers,
                    onCheckedChange = { scope.launch { container.settings.setMixWithOthers(it) } },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SwitchRow(
                    title = "仅 Wi-Fi 播放",
                    subtitle = "移动网络下只播放已缓存或已下载的歌，不再联网取流",
                    checked = wifiOnly,
                    onCheckedChange = { scope.launch { container.settings.setWifiOnly(it) } },
                )
            }

            Spacer(Modifier.height(22.dp))

            SectionHeader("网络")
            SakuraCard {
                SettingRow(
                    title = "网关地址",
                    subtitle = gatewayUrl.ifBlank { "未设置" },
                    onClick = { showGateway = true },
                    trailing = {
                        Text(
                            text = "修改",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    },
                )
                /*
                 * 两个平台被防盗链卡住的程度不一样，所以分开设：一个省带宽、一个要稳，
                 * 共用一个开关必然有一边要将就。
                 *
                 * 只剩一个平台时只留它那一行：连接方式（直连 / 中转）仍然有用，
                 * 但没必要再摆出另一个已停用平台的设置。
                 */
                val routePlatforms =
                    if (activePlatforms.size > 1) activePlatforms else listOfNotNull(activePlatforms.singleOrNull())
                routePlatforms.forEach { platform ->
                    val route = if (platform == Platform.QQ) qqRoute else neteaseRoute
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    SettingRow(
                        title = "${platform.label}连接方式",
                        subtitle = route.hint,
                        onClick = {
                            openSheet =
                                if (platform == Platform.QQ) SheetKind.RouteQq else SheetKind.RouteNetease
                        },
                        trailing = { ValueText(route.label) },
                    )
                }
            }

            Spacer(Modifier.height(22.dp))

            val totalBytes = cacheUsage.sumOf { it.bytes }
            SectionHeader("存储")
            SakuraCard {
                LabelValueRow(
                    label = "缓存总占用",
                    value = if (cacheUsage.isEmpty()) "计算中…" else formatBytes(totalBytes),
                    // 卡片本身已经留了 16dp，这里再补一层：SettingRow 就是这么多，
                    // 不补的话这一行的左边缘会比下面几行往里缩。
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                )
                cacheUsage.forEach { item ->
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    CacheUsageRow(
                        usage = item,
                        enabled = !cacheWorking,
                        onClear = { pendingClear = item.kind },
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingRow(
                    title = "清理全部缓存",
                    subtitle = if (cacheWorking) "正在清理…" else "音频、封面、歌词与歌曲信息一起清掉",
                    onClick = if (cacheWorking || totalBytes == 0L) null else ({ confirmClearAll = true }),
                    trailing = {
                        Text(
                            text = "清理",
                            style = MaterialTheme.typography.labelLarge,
                            // 跟着强调色走，和这一页其它可点的动作保持一致。
                            color = if (cacheWorking || totalBytes == 0L) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                        )
                    },
                )
            }
            Spacer(Modifier.height(14.dp))

            SakuraCard {
                CacheLimitSlider(
                    title = "音频缓存上限",
                    subtitle = "最左不缓存，最右不限量；中间超出后从最久没听的歌开始淘汰",
                    stops = CacheManager.AUDIO_LIMIT_STOPS,
                    valueMb = audioCacheMb,
                    onCommit = { applyCacheSetting(scope, container) { container.settings.setAudioCacheMb(it) } },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                CacheLimitSlider(
                    title = "封面缓存上限",
                    subtitle = "专辑封面与头像；关掉后每次进列表都要重新加载",
                    stops = CacheManager.COVER_LIMIT_STOPS,
                    valueMb = coverCacheMb,
                    onCommit = { applyCacheSetting(scope, container) { container.settings.setCoverCacheMb(it) } },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingRow(
                    title = "歌词保留时间",
                    subtitle = "到期后重新从网关获取",
                    onClick = { openSheet = SheetKind.LyricTtl },
                    trailing = { ValueText(daysLabel(lyricCacheDays)) },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingRow(
                    title = "歌曲信息保留时间",
                    subtitle = "歌曲详情、专辑与歌手信息同样适用",
                    onClick = { openSheet = SheetKind.MetaTtl },
                    trailing = { ValueText(daysLabel(metaCacheDays)) },
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "播过的歌会边播边存，第二遍直接读本地；歌词与歌曲信息取过一次就留下来，" +
                    "断网时也能看。超出上限的部分按最近最少使用淘汰，过期的会重新拉取。" +
                    "下载的歌不占这里的额度，也不会被清理——要删请到「音乐库 → 本地」。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(22.dp))

            SectionHeader("关于")
            SakuraCard {
                LabelValueRow("应用", "Sakura Music")
                Spacer(Modifier.height(8.dp))
                LabelValueRow("版本", "${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）")
                Spacer(Modifier.height(8.dp))
                LabelValueRow("上游", "网易云音乐 · QQ 音乐")
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "音频经网关转发或直接从平台 CDN 取流，播过的歌会缓存到本地以便重复播放，" +
                        "可在「存储」里查看占用并随时清理。" +
                        "第三方账号的扫码绑定请使用网页端或桌面端。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(Modifier.height(18.dp))
        }
    }

    /*
     * 自定义配色的取色面板。
     *
     * 单独一层，不进 `openSheet` 那个 `when`：那个是「单选列表」的形态
     * （音质、播放页样式…），而这里是两个色值的调节，结构完全不同。
     */
    if (showCustomAccent) {
        CustomAccentSheet(
            initial = customAccent,
            onDismiss = { showCustomAccent = false },
            onSave = { primary, secondary ->
                scope.launch { container.settings.setCustomAccent(primary, secondary) }
                showCustomAccent = false
            },
        )
    }

    when (openSheet) {
        SheetKind.Quality -> ChoiceSheet(
            title = "音质",
            options = Quality.entries,
            selected = quality,
            optionLabel = { it.label },
            optionSubtitle = { option ->
                when (option) {
                    Quality.STANDARD -> "大多数账号都可用"
                    Quality.HIGH -> "默认档位，无明显音质损失"
                    Quality.LOSSLESS -> "需要平台会员"
                    Quality.HIRES -> "需要平台会员，且只有网易云有"
                    Quality.SPATIAL -> "臻品音质（网易云称高清臻音），需要对应等级的会员"
                    Quality.MASTER -> "臻品母带 4.0（网易云称超清母带），需要对应等级的会员"
                    Quality.SURROUND -> "臻品全景声（网易云称沉浸环绕声），需要对应等级的会员"
                }
            },
            onSelect = { scope.launch { container.settings.setQuality(it) } },
            onDismiss = { openSheet = null },
        )

        SheetKind.PlayMode -> ChoiceSheet(
            title = "播放模式",
            options = PlayMode.entries,
            selected = playMode,
            optionLabel = { it.label },
            onSelect = { scope.launch { container.settings.setPlayMode(it) } },
            onDismiss = { openSheet = null },
        )

        SheetKind.Platform -> ChoiceSheet(
            title = "优先音源",
            options = listOf<Platform?>(null, Platform.NETEASE, Platform.QQ),
            selected = preferredPlatform,
            optionLabel = { it?.label ?: "自动" },
            optionSubtitle = { option ->
                if (option == null) "按歌曲自带的来源优先级" else "这首歌在${option.label}有资源时优先用它"
            },
            onSelect = { scope.launch { container.settings.setPreferredPlatform(it) } },
            onDismiss = { openSheet = null },
        )

        SheetKind.HeaderStyle -> ChoiceSheet(
            title = "详情页样式",
            options = DetailHeaderStyle.entries,
            selected = headerStyle,
            optionLabel = { it.label },
            optionSubtitle = { it.hint },
            onSelect = { scope.launch { container.settings.setDetailHeaderStyle(it) } },
            onDismiss = { openSheet = null },
        )

        SheetKind.NowPlayingStyle -> ChoiceSheet(
            title = "播放页样式",
            options = NowPlayingStyle.entries,
            selected = nowPlayingStyle,
            optionLabel = { it.label },
            optionSubtitle = { it.hint },
            onSelect = { scope.launch { container.settings.setNowPlayingStyle(it) } },
            onDismiss = { openSheet = null },
        )

        SheetKind.RouteNetease -> RouteChoiceSheet(
            title = "网易云连接方式",
            selected = neteaseRoute,
            onSelect = { scope.launch { container.settings.setRoutePreference(Platform.NETEASE, it) } },
            onDismiss = { openSheet = null },
        )

        SheetKind.RouteQq -> RouteChoiceSheet(
            title = "QQ 音乐连接方式",
            selected = qqRoute,
            onSelect = { scope.launch { container.settings.setRoutePreference(Platform.QQ, it) } },
            onDismiss = { openSheet = null },
        )

        SheetKind.LyricTtl -> ChoiceSheet(
            title = "歌词保留时间",
            options = CacheManager.LYRIC_TTL_CHOICES,
            selected = lyricCacheDays,
            optionLabel = ::daysLabel,
            optionSubtitle = { days -> if (days < 0) "除非手动清理，否则一直用本地的" else null },
            onSelect = { applyCacheSetting(scope, container) { container.settings.setLyricCacheDays(it) } },
            onDismiss = { openSheet = null },
        )

        SheetKind.MetaTtl -> ChoiceSheet(
            title = "歌曲信息保留时间",
            options = CacheManager.META_TTL_CHOICES,
            selected = metaCacheDays,
            optionLabel = ::daysLabel,
            optionSubtitle = { days -> if (days < 0) "上游改了元数据也不会刷新" else null },
            onSelect = { applyCacheSetting(scope, container) { container.settings.setMetaCacheDays(it) } },
            onDismiss = { openSheet = null },
        )

        null -> Unit
    }

    if (showGateway) {
        GatewayDialog(onDismiss = { showGateway = false })
    }

    if (showDeviceName) {
        DeviceNameDialog(
            current = lanDeviceName,
            onSave = { value ->
                scope.launch { container.settings.setLanDeviceName(value) }
                showDeviceName = false
            },
            onDismiss = { showDeviceName = false },
        )
    }

    pendingClear?.let { kind ->
        ConfirmDialog(
            title = "清理${kind.label}缓存",
            message = "将删除已缓存的${kind.label}（${kind.hint}）。清理后再次使用需要重新联网获取。",
            confirmLabel = "清理",
            destructive = true,
            onConfirm = { cacheVm.clear(kind) },
            onDismiss = { pendingClear = null },
        )
    }

    if (confirmClearAll) {
        ConfirmDialog(
            title = "清理全部缓存",
            message = "音频、封面、歌词与歌曲信息都会被删除。已经缓存的歌下次播放要重新下载。",
            confirmLabel = "全部清理",
            destructive = true,
            onConfirm = { cacheVm.clearAll() },
            onDismiss = { confirmClearAll = false },
        )
    }
}

/**
 * 存下用户的缓存设置并让它立刻生效。
 *
 * 顺序很重要：先写进偏好，再让缓存管理器重读——反过来会拿旧值刷一遍，
 * 用户看到的就是「改了但没生效」。
 */
private fun applyCacheSetting(
    scope: CoroutineScope,
    container: AppContainer,
    save: suspend () -> Unit,
) {
    scope.launch {
        save()
        container.applyCacheSettings()
    }
}

/** 缓存上限的文案：`不缓存` / `512 MB` / `2 GB` / `无限`。 */
private fun sizeLabel(mb: Int): String = when {
    mb == SettingsStore.NO_CACHE_MB -> "不缓存"
    mb == SettingsStore.UNLIMITED_MB -> "无限"
    mb >= 1024 -> "${mb / 1024} GB"
    else -> "$mb MB"
}

/**
 * 缓存上限滑块：只能在 [stops] 这几档上停，最左「不缓存」、最右「无限」。
 *
 * 拖动过程中只动本地下标，松手（[androidx.compose.material3.Slider] 的
 * `onValueChangeFinished`）才写偏好并让缓存生效——一路拖一路重建 ImageLoader 太吵。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CacheLimitSlider(
    title: String,
    subtitle: String,
    stops: List<Int>,
    valueMb: Int,
    onCommit: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var index by remember(valueMb) { mutableIntStateOf(stops.indexOf(valueMb).coerceAtLeast(0)) }

    Column(modifier = modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(12.dp))
            Text(
                text = sizeLabel(stops[index]),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            value = index.toFloat(),
            onValueChange = { index = it.roundToInt() },
            onValueChangeFinished = { onCommit(stops[index]) },
            valueRange = 0f..stops.lastIndex.toFloat(),
            // Slider 的 steps 数的是「首尾之间再切几段」，所以是档位数减 2。
            steps = stops.size - 2,
        )
    }
}

/** 有效期的文案：`7 天` / `永久`。 */
private fun daysLabel(days: Int): String = if (days < 0) "永久" else "$days 天"

/**
 * 连接方式弹层：三个选项的标题和说明都由枚举自己带来，两个平台共用这一点包装。
 * 说明文字不能省——「直连」和「中转」的取舍（省带宽 vs 稳）光看名字看不出来。
 */
@Composable
private fun RouteChoiceSheet(
    title: String,
    selected: RoutePreference,
    onSelect: (RoutePreference) -> Unit,
    onDismiss: () -> Unit,
) {
    ChoiceSheet(
        title = title,
        options = RoutePreference.entries,
        selected = selected,
        optionLabel = { it.label },
        optionSubtitle = { it.hint },
        onSelect = onSelect,
        onDismiss = onDismiss,
    )
}

@Composable
private fun ValueText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** 一类缓存占了多少，右边一个小按钮单独清它。 */
@Composable
private fun CacheUsageRow(
    usage: CacheUsage,
    enabled: Boolean,
    onClear: () -> Unit,
) {
    SettingRow(
        title = usage.kind.label,
        subtitle = usage.kind.hint + if (usage.entries > 0) " · ${usage.entries} 项" else "",
        trailing = {
            Text(
                text = formatBytes(usage.bytes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(4.dp))
            // 40dp 而不是默认的 48dp：右侧留白和上面那张卡片的文字边距看起来才一致。
            IconButton(onClick = onClear, enabled = enabled, modifier = Modifier.size(40.dp)) {
                Icon(
                    imageVector = Icons.Rounded.DeleteSweep,
                    contentDescription = "清理${usage.kind.label}缓存",
                    // 用强调色而不是 error 色：清理是常规操作，不是危险动作，
                    // 而且这一页的其它可点元素都是强调色。
                    tint = if (enabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(20.dp),
                )
            }
        },
    )
}

/**
 * 强调色选择：**一排三个**，五套预设 + 一个自定义。
 *
 * 原来是一排四个。改成三个的理由：桌面端那五套色板 + 自定义一共六格，
 * 一排三个正好两排整齐；一排四个会剩两格，最后一行空一半很别扭。
 * 而且 46dp 的色块配一排四个在窄屏上挤得很紧，三个松快得多。
 *
 * 自定义那格画成「渐变圆环」——两个色值各占半边，一眼看出它是可调的。
 */
@Composable
private fun AccentPicker(
    selected: AccentTheme,
    customAccent: Pair<Color, Color>,
    onSelect: (AccentTheme) -> Unit,
    onPickCustom: () -> Unit,
) {
    Column {
        AccentTheme.picker.chunked(3).forEach { row ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                row.forEach { theme ->
                    AccentOption(
                        theme = theme,
                        selected = theme == selected,
                        customAccent = customAccent,
                        onClick = {
                            if (theme == AccentTheme.Custom) onPickCustom() else onSelect(theme)
                        },
                    )
                }
                // 最后一排不满 3 个时补空位，保持列对齐。
                repeat(3 - row.size) {
                    Spacer(Modifier.width(46.dp))
                }
            }
        }
    }
}

@Composable
private fun AccentOption(
    theme: AccentTheme,
    selected: Boolean,
    customAccent: Pair<Color, Color>,
    onClick: () -> Unit,
) {
    /*
     * 自定义那格用两个色值的对角渐变；预设直接取 accent。
     *
     * `onPrimary` 也要跟着走：自定义时按亮度算（`CustomAccent.contrastOn`），
     * 预设用桌面端手挑的 `--accent-contrast`。用错的话对勾会在浅色块上看不清。
     */
    val primary = if (theme == AccentTheme.Custom) {
        customAccent.first
    } else {
        lightAccent(theme).primary
    }
    val secondary = if (theme == AccentTheme.Custom) {
        customAccent.second
    } else {
        lightAccent(theme).secondary
    }
    val checkTint = if (theme == AccentTheme.Custom) {
        CustomAccent.contrastOn(primary)
    } else {
        lightAccent(theme).onPrimary
    }

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            modifier = Modifier
                .size(46.dp)
                .clip(CircleShape)
                .clickable(onClick = onClick),
            shape = CircleShape,
            color = Color.Transparent,
            border = if (selected) {
                BorderStroke(3.dp, MaterialTheme.colorScheme.onSurface)
            } else {
                null
            },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.linearGradient(listOf(primary, secondary)),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (selected) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = checkTint,
                        modifier = Modifier.size(20.dp),
                    )
                } else if (theme == AccentTheme.Custom) {
                    /*
                     * 没选中时给个铅笔，暗示这格是「自己去调」。
                     * 选中后换成对勾——那一刻用户的注意力在「选上了」。
                     */
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = null,
                        tint = checkTint,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = theme.label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

/** 深浅色三选一，等宽色块。 */
@Composable
private fun ThemeModePicker(
    selected: ThemeMode,
    onSelect: (ThemeMode) -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ThemeMode.entries.forEach { mode ->
            ModeBlock(
                mode = mode,
                selected = mode == selected,
                onClick = { onSelect(mode) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ModeBlock(
    mode: ThemeMode,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val icon: ImageVector = when (mode) {
        ThemeMode.System -> Icons.Rounded.SettingsBrightness
        ThemeMode.Light -> Icons.Rounded.LightMode
        ThemeMode.Dark -> Icons.Rounded.DarkMode
    }

    Surface(
        modifier = modifier
            .height(64.dp)
            .clickable(onClick = onClick),
        shape = MaterialTheme.shapes.medium,
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = mode.label,
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

/**
 * 改「设备名」——**一处改名，两处生效**。
 *
 * 和桌面端的单一 `config.deviceName` 对齐。这个名字会进三处协议字段：
 * - DLNA：`ConnectionManager` / `AVTransport` 的 `friendlyName`；
 * - 妙播：`SET_MEDIA_INFO` 里的 `mSourceName`；
 * - 一起听：`ConnectSync` 上报的设备名（别人在多设备列表里看到的就是它）。
 *
 * **留空就是「用默认值」**，不是「设成空字符串」：`SettingsStore` 那边
 * 空串会直接删掉这个键，读回来又是空，两处都退回机型（`Build.MODEL`）。
 * 所以 placeholder 写的是当前机型的兜底值，用户不会以为清空之后就没名字了。
 */
@Composable
private fun DeviceNameDialog(
    current: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf(current) }
    val fallback = com.sakura.music.core.lan.LanCasting.defaultDeviceName()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("设备名") },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("名字") },
                    placeholder = { Text(fallback) },
                    singleLine = true,
                    shape = MaterialTheme.shapes.medium,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { onSave(text) }),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "投放到电视、音箱时显示的就是这个名字，" +
                        "「一起听」里别人看到的也是它。留空则用默认的 $fallback。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(text) }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}


/**
 * 自定义配色的取色面板。
 *
 * 桌面端用的是 `ColorPickerDialog.vue`（取色环 + 色板 + 十六进制输入），
 * 安卓这边给一套更贴触屏的：一排预设色块快速挑，再加两个滑杆微调。
 *
 * ## 为什么不做取色环
 *
 * 取色环在手指上很难点准（一个 300dp 的环，选一个具体色相要精确到 1~2dp），
 * 而桌面端有鼠标指针。滑杆是触屏上最准的连续量输入方式，所以主色 / 次色
 * 各给三个滑杆（R/G/B），配一排常见色一键到位。
 *
 * ## 两个色值都要能改
 *
 * 桌面端的 `customAccent` / `customAccent2` 是两个独立的颜色——主色是按钮、
 * 高亮，次色是渐变末端、次要强调。只给一个色的话，播放键那条
 * `linear-gradient(accent, accent-2)` 会变成纯色，和桌面端差一截。
 */
@Composable
private fun CustomAccentSheet(
    initial: Pair<Color, Color>,
    onDismiss: () -> Unit,
    onSave: (Color, Color) -> Unit,
) {
    var primary by remember { mutableStateOf(initial.first) }
    var secondary by remember { mutableStateOf(initial.second) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("自定义配色") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                /*
                 * 预览：一条渐变 + 两个色块。
                 *
                 * 直接画最终效果（播放键那条渐变），用户调的时候就知道
                 * 「按下去会是什么样」，不用保存后再回来看。
                 */
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color.Transparent,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                            .background(Brush.linearGradient(listOf(primary, secondary))),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "预览",
                            color = CustomAccent.contrastOn(primary),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))
                AccentColorEditor(
                    label = "主色",
                    color = primary,
                    onChange = { primary = it },
                )
                Spacer(Modifier.height(16.dp))
                AccentColorEditor(
                    label = "次色",
                    color = secondary,
                    onChange = { secondary = it },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(primary, secondary) }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/**
 * 单个色值的编辑器：一排快捷色块 + RGB 三个滑杆。
 *
 * 快捷色取桌面端五套预设的主色——用户想「在樱花的基础上改一点」时，
 * 先点一下樱花拿到起点，再拖滑杆，比从零调快得多。
 */
@Composable
private fun AccentColorEditor(
    label: String,
    color: Color,
    onChange: (Color) -> Unit,
) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.weight(1f),
            )
            // 当前色值：色块 + 十六进制，方便用户对照桌面端填同一个值。
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(color)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = color.toHexString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AccentTheme.entries
                .filter { it != AccentTheme.Custom }
                .forEach { preset ->
                    val presetColor = lightAccent(preset).primary
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(presetColor)
                            .clickable { onChange(presetColor) },
                    )
                }
        }
        Spacer(Modifier.height(10.dp))
        ColorChannelSlider(
            label = "红",
            value = color.red,
            tint = Color(0xFFE5484D),
            onChange = { onChange(color.copy(red = it)) },
        )
        ColorChannelSlider(
            label = "绿",
            value = color.green,
            tint = Color(0xFF30A46C),
            onChange = { onChange(color.copy(green = it)) },
        )
        ColorChannelSlider(
            label = "蓝",
            value = color.blue,
            tint = Color(0xFF3E63DD),
            onChange = { onChange(color.copy(blue = it)) },
        )
    }
}

/** 一个颜色通道的滑杆，0~255。 */
@Composable
private fun ColorChannelSlider(
    label: String,
    value: Float,
    tint: Color,
    onChange: (Float) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(20.dp),
        )
        Slider(
            value = value,
            onValueChange = onChange,
            modifier = Modifier.weight(1f),
            colors = SliderDefaults.colors(
                thumbColor = tint,
                activeTrackColor = tint,
            ),
        )
        Text(
            text = (value * 255f).roundToInt().toString(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(32.dp),
        )
    }
}

/** 把 [Color] 写成 `#RRGGBB`（丢掉 alpha）。 */
private fun Color.toHexString(): String {
    val r = (red * 255f).roundToInt().coerceIn(0, 255)
    val g = (green * 255f).roundToInt().coerceIn(0, 255)
    val b = (blue * 255f).roundToInt().coerceIn(0, 255)
    return "#%02x%02x%02x".format(r, g, b)
}