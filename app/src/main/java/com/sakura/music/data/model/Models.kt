package com.sakura.music.data.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonElement
import kotlin.math.roundToInt

/* ------------------------------ 枚举 ------------------------------ */

/**
 * 平台标识。
 *
 * 用字符串自定义序列化而不是 [SerialName] 枚举：上游将来多出一个平台时，
 * 反序列化不会整条响应炸掉，只会退化成 [UNKNOWN]。
 */
@Serializable(with = PlatformSerializer::class)
enum class Platform(val id: String, val label: String) {
    NETEASE("netease", "网易云"),
    QQ("qq", "QQ 音乐"),
    UNKNOWN("unknown", "未知平台");

    val isKnown: Boolean get() = this != UNKNOWN

    companion object {
        /** 真实存在的平台（不含 [UNKNOWN]），顺序固定，用于合并与设置项遍历。 */
        val known: List<Platform> = entries.filter { it.isKnown }

        fun fromId(id: String?): Platform =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: UNKNOWN
    }
}

object PlatformSerializer : KSerializer<Platform> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("Platform", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): Platform = Platform.fromId(decoder.decodeString())

    override fun serialize(encoder: Encoder, value: Platform) = encoder.encodeString(value.id)
}

/**
 * 音质档位，共 7 档。
 *
 * 两家各只有其中几档：`hires`（Hi-Res）**只有网易云有**，QQ 音乐的最高档直接是母带；
 * 后三档（高清臻音 / 超清母带 / 沉浸环绕声）两边都有，但**都需要对应等级的会员**。
 * 等级不够时网关不报错，而是降级「按能给的给」，实际拿到的档位见 [PlayResolveResult.actualQuality]。
 *
 * 请求用枚举，响应里的档位用字符串（网关可能降级到本枚举之外的档位）。
 */
@Serializable(with = QualitySerializer::class)
enum class Quality(val id: String, val label: String) {
    STANDARD("standard", "标准"),
    HIGH("high", "极高"),
    LOSSLESS("lossless", "无损"),
    HIRES("hires", "Hi-Res"),
    SPATIAL("spatial", "高清臻音"),
    MASTER("master", "超清母带"),
    SURROUND("surround", "沉浸环绕声");

    companion object {
        val Default = HIGH

        /** 发请求时用：认不出就回落到 [Default]，请求必须带一个合法档位。 */
        fun fromId(id: String?): Quality = fromIdOrNull(id) ?: Default

        /** 解析响应里带回来的档位：认不出返回 null——不能凭空造出一个档位。 */
        fun fromIdOrNull(id: String?): Quality? =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) }
    }
}

object QualitySerializer : KSerializer<Quality> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("Quality", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): Quality = Quality.fromId(decoder.decodeString())

    override fun serialize(encoder: Encoder, value: Quality) = encoder.encodeString(value.id)
}

/**
 * QQ 音乐客户端 20.x 的音质面板叫法。面板写「臻品母带 4.0」，紧凑处只写「臻品母带」，
 * 所以和 [qualityLabel] 成对出现；网易云沿用 [Quality.label] 那套通用叫法。
 */
private fun qqQualityMenu(quality: Quality): String = when (quality) {
    Quality.STANDARD -> "标准品质"
    Quality.HIGH -> "HQ 高品质"
    Quality.LOSSLESS -> "SQ 无损品质"
    Quality.SPATIAL -> "臻品音质"
    Quality.MASTER -> "臻品母带 4.0"
    Quality.SURROUND -> "臻品全景声"
    // QQ 没有 Hi-Res 这一档，落到通用叫法即可。
    Quality.HIRES -> quality.label
}

private fun qqQualityShort(quality: Quality): String = when (quality) {
    Quality.STANDARD -> "标准"
    Quality.HIGH -> "HQ"
    Quality.LOSSLESS -> "SQ"
    Quality.SPATIAL -> "臻品音质"
    Quality.MASTER -> "臻品母带"
    Quality.SURROUND -> "臻品全景声"
    Quality.HIRES -> quality.label
}

/** 音质面板里的完整档位名，按**当前曲目所属平台**取。 */
fun qualityMenuLabel(quality: Quality, platform: Platform?): String =
    if (platform == Platform.QQ) qqQualityMenu(quality) else quality.label

/** 芯片、提示语这类紧凑处用短名，免得被「SQ 无损品质」撑开。 */
fun qualityLabel(quality: Quality, platform: Platform?): String =
    if (platform == Platform.QQ) qqQualityShort(quality) else quality.label

/** 各档的规格说明，与网页端音质面板那一栏同口径。 */
fun qualitySpec(quality: Quality): String = when (quality) {
    Quality.STANDARD -> "128kbps"
    Quality.HIGH -> "最高 320kbps"
    Quality.LOSSLESS -> "无损 FLAC"
    Quality.HIRES -> "Hi-Res"
    Quality.SPATIAL -> "96kHz/24bit"
    Quality.MASTER -> "母带级 192kHz/24bit"
    Quality.SURROUND -> "最高 5.1 声道"
}

/**
 * 音质面板里显示的文件大小。
 *
 * 网关给的是字节数；缺省 / 0 都表示「不知道」，不能显示成「0.0M」。
 * 按网页端 `toFixed(1)M` 的口径换算成一位小数的 MB，手动取整以免 Locale 把小数点写成逗号。
 */
fun formatQualitySize(bytes: Long): String? {
    if (bytes <= 0L) return null
    val tenths = (bytes / 1_048_576f * 10f).roundToInt().coerceAtLeast(1)
    return "${tenths / 10}.${tenths % 10}M"
}

/** 搜索页的类型页签。 */
@Serializable
enum class SearchType(val id: String, val label: String) {
    @SerialName("song")
    SONG("song", "单曲"),

    @SerialName("artist")
    ARTIST("artist", "歌手"),

    @SerialName("album")
    ALBUM("album", "专辑"),

    @SerialName("playlist")
    PLAYLIST("playlist", "歌单");

    companion object {
        fun fromId(id: String?): SearchType =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: SONG
    }
}

/** 发现页分区里装载的是歌曲还是歌单/榜单。 */
@Serializable
enum class DiscoverKind {
    @SerialName("tracks")
    TRACKS,

    @SerialName("playlists")
    PLAYLISTS,

    @SerialName("toplists")
    TOPLISTS;

    companion object {
        fun fromId(id: String?): DiscoverKind =
            entries.firstOrNull { it.name.equals(id?.trim(), ignoreCase = true) } ?: TRACKS
    }
}

/* ------------------------------ 歌曲 ------------------------------ */

@Serializable
data class ArtistRef(
    val name: String = "",
    /** 平台内歌手 ID，用于跳转歌手页。 */
    val id: String? = null,
    /** `id` 所属平台；两个平台的 ID 体系不同，必须按它拼接。 */
    val platform: Platform? = null,
)

@Serializable
data class TrackSource(
    val platform: Platform = Platform.UNKNOWN,
    /** 网易云为数字 ID，QQ 音乐为歌曲 mid。 */
    val id: String = "",
    val mid: String? = null,
    /** QQ 音乐数字 ID（部分写操作需要）。 */
    val numericId: String? = null,
)

@Serializable
data class AlbumRef(
    val name: String = "",
    val cover: String? = null,
    val id: String? = null,
    val platform: Platform? = null,
)

/**
 * 跨平台合并后的歌曲。
 *
 * [key] 是活动期间的唯一标识：列表去重、播放队列判等、收藏红心状态全靠它。
 */
@Serializable
data class UnifiedTrack(
    val key: String = "",
    val title: String = "",
    val artists: List<ArtistRef> = emptyList(),
    val album: AlbumRef = AlbumRef(),
    val durationMs: Long = 0L,
    /** 各平台来源，顺序即合并时的优先级，`sources[0]` 为主来源。 */
    val sources: List<TrackSource> = emptyList(),
    /** 是否付费 / 会员专享。 */
    val vip: Boolean? = null,
    /**
     * 这首歌**实际上架**的档位（不是 [Quality] 里的全量枚举）。
     * 缺省 = 不知道，此时界面按全量档位展示；有值时应当只列这里出现的档位，别把没有的列出来打灰。
     */
    val qualities: List<String>? = null,
    /** 各档的文件大小（字节），键同 [qualities]；缺省 = 不知道（不要当成 0 字节显示）。 */
    val qualitySizes: Map<String, Long>? = null,
    /**
     * [qualities] 是否**完整**。QQ 曲目一拿到就完整；网易云的搜索与歌单只带基础档，
     * 高级档要单曲详情才知道——此时为 `false`，可在播放时补一次单曲详情。
     */
    val qualitiesComplete: Boolean? = null,
    /** 只有播放历史里会带上。 */
    val playedAt: String? = null,
) {
    val artistText: String
        get() = artists.mapNotNull { it.name.trim().ifEmpty { null } }.joinToString(" / ")

    val primarySource: TrackSource? get() = sources.firstOrNull()

    fun sourceOf(platform: Platform): TrackSource? =
        sources.firstOrNull { it.platform == platform }

    /** 这首实际上架的档位（已解析成枚举、忽略认不出的值）；不知道时为 null。 */
    val availableQualities: List<Quality>?
        get() = qualities?.mapNotNull(Quality::fromIdOrNull)?.distinct()?.takeIf { it.isNotEmpty() }

    /**
     * [availableQualities] 能不能直接当作「全部可选项」。
     *
     * 只有清单完整时才敢拿它筛选项：不完整时（网易云的搜索与歌单）照着筛会把用户其实
     * 拥有的高阶档藏起来，那比多列几个更糟。
     */
    val qualitiesAuthoritative: Boolean
        get() = qualitiesComplete == true && availableQualities != null
}

/* ------------------------------ 歌单 / 榜单 ------------------------------ */

@Serializable
data class PlaylistSummary(
    val platform: Platform = Platform.UNKNOWN,
    val id: String = "",
    val title: String = "",
    val cover: String? = null,
    val description: String? = null,
    val trackCount: Int? = null,
)

@Serializable
data class CollectionDetail(
    val platform: Platform = Platform.UNKNOWN,
    val id: String = "",
    val title: String = "",
    val cover: String? = null,
    val description: String? = null,
    val trackCount: Int? = null,
    val items: List<UnifiedTrack> = emptyList(),
)

/** 用户自建歌单。 */
@Serializable
data class Playlist(
    val id: String = "",
    val name: String = "",
    val description: String = "",
    /** 取歌单里最近加入那首歌的封面，可能为空。 */
    val cover: String? = null,
    val trackCount: Int = 0,
    val createdAt: String = "",
    val updatedAt: String = "",
)

/* ------------------------------ 歌手 / 专辑 ------------------------------ */

/** 某个歌手 / 专辑在单个平台上的坐标，用于渲染可跳转的平台徽标。 */
@Serializable
data class MediaSource(
    val platform: Platform = Platform.UNKNOWN,
    val id: String = "",
)

/** 单平台歌手条目：歌手详情页返回的模型。 */
@Serializable
data class PlatformArtist(
    val platform: Platform = Platform.UNKNOWN,
    val id: String = "",
    val name: String = "",
    val avatar: String? = null,
    val subtitle: String? = null,
    val songCount: Int? = null,
    val albumCount: Int? = null,
)

/** 单平台专辑条目：专辑详情页返回的模型。 */
@Serializable
data class PlatformAlbum(
    val platform: Platform = Platform.UNKNOWN,
    val id: String = "",
    val name: String = "",
    val cover: String? = null,
    val artists: List<ArtistRef> = emptyList(),
    val releaseDate: String? = null,
    val trackCount: Int? = null,
)

/** 合并后的歌手：同名歌手只占一张卡片，`sources` 里是各平台入口。 */
@Serializable
data class UnifiedArtist(
    val key: String = "",
    val name: String = "",
    val avatar: String? = null,
    val subtitle: String? = null,
    val songCount: Int? = null,
    val albumCount: Int? = null,
    val sources: List<MediaSource> = emptyList(),
)

/** 合并后的专辑：专辑名与首位歌手都相同才算同一张。 */
@Serializable
data class UnifiedAlbum(
    val key: String = "",
    val name: String = "",
    val cover: String? = null,
    val artists: List<ArtistRef> = emptyList(),
    val releaseDate: String? = null,
    val trackCount: Int? = null,
    val sources: List<MediaSource> = emptyList(),
) {
    val artistText: String
        get() = artists.mapNotNull { it.name.trim().ifEmpty { null } }.joinToString(" / ")
}

/* ------------------------------ 搜索 ------------------------------ */

@Serializable
data class PlatformStatus(
    val platform: Platform = Platform.UNKNOWN,
    val ok: Boolean = false,
    /** 合并去重前该平台返回的条数，可能大于最终数组长度。 */
    val count: Int = 0,
    val error: String? = null,
)

@Serializable
data class SearchResult(
    val keyword: String = "",
    val type: SearchType = SearchType.SONG,
    val page: Int = 1,
    val limit: Int = 20,
    /** 仅 type=song 时有效。 */
    val items: List<UnifiedTrack> = emptyList(),
    /** 仅 type=artist 时有效。 */
    val artists: List<UnifiedArtist> = emptyList(),
    /** 仅 type=album 时有效。 */
    val albums: List<UnifiedAlbum> = emptyList(),
    /** 仅 type=playlist 时有效。 */
    val playlists: List<PlaylistSummary> = emptyList(),
    val platforms: List<PlatformStatus> = emptyList(),
)

@Serializable
data class ArtistDetail(
    val artist: PlatformArtist = PlatformArtist(),
    val items: List<UnifiedTrack> = emptyList(),
    val albums: List<UnifiedAlbum> = emptyList(),
)

@Serializable
data class AlbumDetail(
    val album: PlatformAlbum = PlatformAlbum(),
    val items: List<UnifiedTrack> = emptyList(),
)

@Serializable
data class TrackDetail(val track: UnifiedTrack = UnifiedTrack())

/* ------------------------------ 发现页 ------------------------------ */

@Serializable
data class DiscoverSection(
    val key: String = "",
    val title: String = "",
    val subtitle: String? = null,
    val platform: Platform = Platform.UNKNOWN,
    val kind: DiscoverKind = DiscoverKind.TRACKS,
    /**
     * 元素类型由 [kind] 决定（tracks → 歌曲，playlists/toplists → 歌单摘要）。
     * 这里先按原始 JSON 收下，交给调用方按 kind 二次解析。
     */
    val items: List<JsonElement> = emptyList(),
)

@Serializable
data class DiscoverError(
    val platform: Platform = Platform.UNKNOWN,
    val section: String = "",
    val message: String = "",
)

@Serializable
data class DiscoverFeed(
    val sections: List<DiscoverSection> = emptyList(),
    val errors: List<DiscoverError> = emptyList(),
)

/**
 * 电台（私人 FM / 猜你喜欢）续播的一批曲目。
 *
 * `session` 下次请求要原样带回；空批次不代表电台枯竭，仍按冷却重试。
 */
@Serializable
data class RadioBatch(
    val session: String = "",
    val platform: Platform = Platform.UNKNOWN,
    val items: List<UnifiedTrack> = emptyList(),
    val hasMore: Boolean = true,
)

/* ------------------------------ 播放 ------------------------------ */

/** 直连播放所需的地址与请求头（由平台 CDN 的防盗链要求决定）。 */
@Serializable
data class DirectStream(
    val url: String = "",
    val headers: Map<String, String> = emptyMap(),
)

/** 播放地址用的是别人分享的会员时，说明是谁分享的。 */
@Serializable
data class PlaySharedBy(
    val userId: String = "",
    val name: String = "",
)

@Serializable
data class PlayResolveResult(
    /** 网关代理地址（相对路径），字节经服务器转发。 */
    val url: String = "",
    /** **请求**的档位，原样回显。 */
    val quality: String = "",
    /**
     * **实际拿到**的档位，降级时与 [quality] 不同。
     *
     * 网易云拿不到某一档时不报错，而是「按能给的给」（请求沉浸环绕声可能实际给高清臻音），
     * 所以 UI 上显示「当前音质」**必须用它**，照 [quality] 显示会把「正在听无损」说成「沉浸环绕声」。
     */
    val actualQuality: String = "",
    /** 只能听到试听片段（受版权或会员限制）。 */
    val trial: Boolean = false,
    /** 直连地址：客户端自己向 CDN 取流，服务器不占音频带宽。 */
    val direct: DirectStream? = null,
    /** 有值表示这条地址用的是别人分享的会员。 */
    val sharedBy: PlaySharedBy? = null,
) {
    /** 实际拿到的档位；网关没给或认不出时为 null（那就别显示「当前音质」）。 */
    val effectiveQuality: Quality? get() = Quality.fromIdOrNull(actualQuality)
}

@Serializable
data class LyricResult(
    val lrc: String = "",
    val trans: String = "",
    val roma: String = "",
    /** 网易云 YRC 逐字歌词原文；上游没给时缺省。 */
    val yrc: String? = null,
    /** QQ 音乐 QRC 逐字歌词原文（可能裹在 XML 的属性里）；上游没给时缺省。 */
    val qrc: String? = null,
)

/* ------------------------------ 账户 ------------------------------ */

@Serializable
data class PublicUser(
    val id: String = "",
    val username: String = "",
    val nickname: String = "",
    val avatar: String? = null,
    val role: String = "user",
    val createdAt: String = "",
) {
    val isAdmin: Boolean get() = role.equals("admin", ignoreCase = true)

    /** 没设置头像时用昵称首字当兜底。 */
    val initial: String
        get() = nickname.trim().ifEmpty { username }.take(1).uppercase()
}

@Serializable
data class UserStats(
    val playlists: Int = 0,
    val favorites: Int = 0,
    val history: Int = 0,
)

@Serializable
data class MeResponse(
    val user: PublicUser? = null,
    val stats: UserStats? = null,
)

@Serializable
data class AccountProfile(
    val nickname: String = "",
    val avatar: String? = null,
    val userId: String? = null,
    val vip: Boolean? = null,
    /**
     * 会员档位**标识**（ASCII、不本地化，取值是「点亮的是哪个上游字段」）：
     * QQ 音乐 `vip`（绿钻）/ `svip`（豪华绿钻）/ `huge_vip`（超级会员，字段名与产品名是反的）。
     * **网易云一律为空**：上游给不出可靠档位（见 `gateway/src/upstream/netease.ts`）。
     *
     * 接口只给标识、不给展示文案，中文在客户端映射（见
     * [com.sakura.music.ui.util.formatVipLabel]）：网易云不看这个字段、统一显示 `VIP`，
     * QQ 侧缺省（旧数据或档位查询失败）时显示通用的「会员」。
     */
    val vipLabel: String? = null,
    /** 凭据是哪种登录拿到的（`qq` / `wx`），界面上标在昵称旁。 */
    val login: String? = null,
)

/** 服务端加密保存的一条第三方凭据（「仅本机」模式的不在其中）。 */
@Serializable
data class ServerCredentialItem(
    val platform: Platform = Platform.UNKNOWN,
    val platformLabel: String = "",
    val mode: String = "server",
    val profile: AccountProfile = AccountProfile(),
    /** `active` = 可用；`invalid` = 上游不认了，要重新扫码。 */
    val status: String = "",
    val lastError: String? = null,
    val updatedAt: String = "",
)

@Serializable
data class CredentialListResponse(val items: List<ServerCredentialItem> = emptyList())

/* ------------------------------ 账号级会员共享 ------------------------------ */

/** 分享关系里出现的另一个账号（昵称可能为空，展示时退回用户名）。 */
@Serializable
data class VipShareUser(
    val userId: String = "",
    val username: String = "",
    val nickname: String = "",
    val avatar: String? = null,
) {
    val displayName: String get() = nickname.trim().ifEmpty { username }
}

/** 一次性分享码；code 明文只在生成响应里出现一次。 */
@Serializable
data class VipShareInvite(
    val id: String = "",
    val platform: Platform = Platform.UNKNOWN,
    val createdAt: String = "",
    val expiresAt: String = "",
)

/**
 * 一条已经生效的分享关系。
 *
 * `outgoing` 里 [user] 是受方（用我会员的人），`incoming` 里 [user] 是供方（我在借的人）。
 */
@Serializable
data class VipShareGrant(
    val id: String = "",
    val platform: Platform = Platform.UNKNOWN,
    val createdAt: String = "",
    val user: VipShareUser = VipShareUser(),
)

@Serializable
data class VipShareListResponse(
    /** 我生成的、还没被领取的分享码。 */
    val invites: List<VipShareInvite> = emptyList(),
    /** 我把会员分享给了谁。 */
    val outgoing: List<VipShareGrant> = emptyList(),
    /** 我在借谁的会员。 */
    val incoming: List<VipShareGrant> = emptyList(),
)

@Serializable
data class VipShareInviteResponse(
    val invite: VipShareInvite = VipShareInvite(),
    /** 明文分享码，只出现这一次。 */
    val code: String = "",
)

@Serializable
data class VipShareClaimResponse(val share: VipShareGrant = VipShareGrant())

/* ------------------------------ 简单响应 ------------------------------ */

@Serializable
data class UserResponse(val user: PublicUser = PublicUser())

@Serializable
data class OkResponse(val ok: Boolean = false)

/** 扫一扫登录：手机端扫描后，服务端返回这台待登录设备的信息。 */
@Serializable
data class QrDevice(
    val name: String = "",
    val userAgent: String = "",
    val ip: String = "",
    val createdAt: String = "",
)

@Serializable
data class QrScanResponse(val device: QrDevice = QrDevice())

@Serializable
data class PlaylistResponse(val playlist: Playlist = Playlist())

@Serializable
data class PlaylistListResponse(val items: List<Playlist> = emptyList())

@Serializable
data class PlaylistDetailResponse(
    val playlist: Playlist = Playlist(),
    val items: List<UnifiedTrack> = emptyList(),
)

@Serializable
data class TrackListResponse(val items: List<UnifiedTrack> = emptyList())

@Serializable
data class FavoriteResponse(val favorite: Boolean = false)

@Serializable
data class FavoritesResponse(
    val items: List<UnifiedTrack> = emptyList(),
    /** 收藏歌曲的 key 集合，客户端拿它标记红心最省事。 */
    val keys: List<String> = emptyList(),
)

@Serializable
data class AddTrackResponse(val added: Boolean = false, val trackCount: Int = 0)

@Serializable
data class RemoveTrackResponse(val ok: Boolean = false, val trackCount: Int = 0)

@Serializable
data class PlaylistSummaryListResponse(val items: List<PlaylistSummary> = emptyList())

@Serializable
data class PlatformInfo(
    val platform: Platform = Platform.UNKNOWN,
    val label: String = "",
    val acceptsCredentials: Boolean = false,
)

@Serializable
data class PlatformListResponse(val items: List<PlatformInfo> = emptyList())

/** 云端偏好条目：网关不解释 `value` 的语义，原样收下交给业务层解析。 */
@Serializable
data class PreferenceEntry(
    val key: String = "",
    val value: JsonElement? = null,
    val updatedAt: String = "",
)

@Serializable
data class PreferenceListResponse(val items: List<PreferenceEntry> = emptyList())

@Serializable
data class HealthResponse(
    val ok: Boolean = false,
    val time: String = "",
    val upstreams: Map<String, String> = emptyMap(),
)
