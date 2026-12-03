package com.sakura.music.data.remote

import com.sakura.music.data.cache.ResponseCache
import com.sakura.music.data.model.AddTrackResponse
import com.sakura.music.data.model.AlbumDetail
import com.sakura.music.data.model.ArtistDetail
import com.sakura.music.data.model.CollectionDetail
import com.sakura.music.data.model.CredentialListResponse
import com.sakura.music.data.model.DiscoverFeed
import com.sakura.music.data.model.DiscoverKind
import com.sakura.music.data.model.DiscoverSection
import com.sakura.music.data.model.FavoriteResponse
import com.sakura.music.data.model.FavoritesResponse
import com.sakura.music.data.model.HealthResponse
import com.sakura.music.data.model.LyricResult
import com.sakura.music.data.model.MeResponse
import com.sakura.music.data.model.OkResponse
import com.sakura.music.data.model.Platform
import com.sakura.music.data.model.PlatformListResponse
import com.sakura.music.data.model.PlayResolveResult
import com.sakura.music.data.model.PlaylistDetailResponse
import com.sakura.music.data.model.PlaylistListResponse
import com.sakura.music.data.model.PlaylistResponse
import com.sakura.music.data.model.PlaylistSummary
import com.sakura.music.data.model.PlaylistSummaryListResponse
import com.sakura.music.data.model.PreferenceEntry
import com.sakura.music.data.model.PreferenceListResponse
import com.sakura.music.data.model.Quality
import com.sakura.music.data.model.QualitySerializer
import com.sakura.music.data.model.QrScanResponse
import com.sakura.music.data.model.RadioBatch
import com.sakura.music.data.model.RemoveTrackResponse
import com.sakura.music.data.model.SearchResult
import com.sakura.music.data.model.SearchType
import com.sakura.music.data.model.TrackDetail
import com.sakura.music.data.model.TrackListResponse
import com.sakura.music.data.model.UnifiedTrack
import com.sakura.music.data.model.UserResponse
import com.sakura.music.data.model.VipShareClaimResponse
import com.sakura.music.data.model.VipShareInviteResponse
import com.sakura.music.data.model.VipShareListResponse
import com.sakura.music.data.room.CreateRoomBody
import com.sakura.music.data.room.DeviceIdBody
import com.sakura.music.data.room.FetchSourceBody
import com.sakura.music.data.room.JoinRoomBody
import com.sakura.music.data.room.RoomCodeResponse
import com.sakura.music.data.room.RoomPreview
import com.sakura.music.data.room.SharedSource
import com.sakura.music.data.room.TogetherOverview
import com.sakura.music.data.room.TogetherPartnerDetail
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

/**
 * 网关的 40 个端点里，Android 端用得到的那些。
 *
 * 扫码绑定那一组接口（`/api/bind` 与写操作的 `/api/credentials`）刻意没有实现：那套流程请走
 * 网页端或桌面端。只读的凭据列表（[serverCredentials]）是实现的——账户中心要展示
 * 「绑定了什么」。[com.sakura.music.data.session.LocalCredentialStore] 仍然会在请求上带上
 * 本机凭据，所以「在别处绑成本机模式」的用户在这里照样能用。
 */
class SakuraApi(
    private val client: ApiClient,
    private val json: Json,
    /** 歌词单独一桶，和「歌曲/专辑信息」分开，设置页才能分别报出各占多少。 */
    private val lyricCache: ResponseCache? = null,
    private val metaCache: ResponseCache? = null,
    /**
     * 有效期由用户在设置里定，所以做成取值函数而不是常量：
     * 每次请求现取一次，改完设置立刻生效。
     */
    private val lyricTtlMillis: () -> Long = { DEFAULT_LYRIC_TTL_MILLIS },
    private val metaTtlMillis: () -> Long = { DEFAULT_META_TTL_MILLIS },
) {

    companion object {
        /**
         * 这两类内容取过一次就不该再取：歌词发出来之后几乎不会变，
         * 歌曲/专辑/歌手信息也只在上游修正元数据时才会动。
         * 缓存不是永久的——留个期限，上游改了内容也终会刷新。
         */
        const val DEFAULT_LYRIC_TTL_MILLIS = 30L * 24 * 60 * 60 * 1000  // 30 天
        const val DEFAULT_META_TTL_MILLIS = 7L * 24 * 60 * 60 * 1000    // 7 天

        /**
         * 房间类型。多人房（`group`）服务端尚未开放，会返回 `room_kind_unsupported`，
         * 所以当前只创建双人房。
         */
        const val ROOM_KIND_DUO = "duo"
    }

    /* ------------------------------ 探活 ------------------------------ */

    /**
     * 探活。
     *
     * [baseUrl] 用于「测试连接」：地址还没保存，先拿用户刚敲的地址试一次。
     */
    suspend fun health(baseUrl: String? = null): HealthResponse =
        client.request(
            method = "GET",
            path = "/api/health",
            deserializer = HealthResponse.serializer(),
            baseUrlOverride = baseUrl,
        )

    suspend fun platforms(): PlatformListResponse =
        client.request("GET", "/api/platforms", PlatformListResponse.serializer())

    /**
     * 服务端加密保存的第三方凭据列表（账户中心展示「绑定了什么」）。
     *
     * 「仅本机」模式的凭据不在其中——那份只在绑定它的那台设备上，别处看不到。
     */
    suspend fun serverCredentials(): CredentialListResponse =
        client.request("GET", "/api/credentials", CredentialListResponse.serializer())

    /* ------------------------------ 云端偏好 ------------------------------ */

    /** 云端偏好列表；只有「平台开关」这一个键会用到。 */
    suspend fun preferences(): PreferenceListResponse =
        client.request("GET", "/api/preferences", PreferenceListResponse.serializer())

    /** 整份覆盖某个偏好键（网关不做字段级合并）。 */
    suspend fun putPreference(key: String, value: JsonElement): PreferenceEntry = client.request(
        method = "PUT",
        path = "/api/preferences/${encode(key)}",
        deserializer = PreferenceEntry.serializer(),
        body = buildJsonObject { put("value", value) },
    )

    /* ------------------------------ 账户 ------------------------------ */

    /** 未登录时返回 200 + `user: null`，不要拿它当鉴权探针。 */
    suspend fun me(): MeResponse =
        client.request("GET", "/api/auth/me", MeResponse.serializer())

    suspend fun login(username: String, password: String): UserResponse =
        client.request(
            method = "POST",
            path = "/api/auth/login",
            deserializer = UserResponse.serializer(),
            body = buildJsonObject {
                put("username", username)
                put("password", password)
            },
        )

    suspend fun register(username: String, password: String, nickname: String?): UserResponse =
        client.request(
            method = "POST",
            path = "/api/auth/register",
            deserializer = UserResponse.serializer(),
            body = buildJsonObject {
                put("username", username)
                put("password", password)
                nickname?.takeIf { it.isNotBlank() }?.let { put("nickname", it) }
            },
        )

    suspend fun logout(): OkResponse =
        client.request("POST", "/api/auth/logout", OkResponse.serializer())

    /**
     * 改资料。
     *
     * `avatar` 需要区分「不改」与「清空」：省略字段表示不改，显式 `null` 表示回到渐变头像，
     * 所以这里手搓 JSON——关闭 explicitNulls 的 Json 帮不上忙。
     */
    suspend fun updateProfile(
        nickname: String? = null,
        avatar: String? = null,
        clearAvatar: Boolean = false,
    ): UserResponse {
        val body = buildJsonObject {
            nickname?.takeIf { it.isNotBlank() }?.let { put("nickname", it) }
            when {
                clearAvatar -> put("avatar", JsonNull)
                avatar != null -> put("avatar", avatar)
            }
        }
        return client.request("PATCH", "/api/auth/profile", UserResponse.serializer(), body = body)
    }

    suspend fun changePassword(oldPassword: String, newPassword: String): OkResponse =
        client.request(
            method = "POST",
            path = "/api/auth/password",
            deserializer = OkResponse.serializer(),
            body = buildJsonObject {
                put("oldPassword", oldPassword)
                put("newPassword", newPassword)
            },
        )

    /**
     * 扫一扫登录。
     *
     * 手机端只负责「扫描 → 上报 → 确认」，二维码的创建与轮询都在网页 / 桌面端；
     * scan 先绑定当前账号并返回待登录设备的信息，用户确认后再调 confirm。
     */
    suspend fun scanQrLogin(token: String): QrScanResponse =
        client.request(
            method = "POST",
            path = "/api/auth/qr/${encode(token)}/scan",
            deserializer = QrScanResponse.serializer(),
        )

    suspend fun confirmQrLogin(token: String): OkResponse =
        client.request(
            method = "POST",
            path = "/api/auth/qr/${encode(token)}/confirm",
            deserializer = OkResponse.serializer(),
        )

    /* ------------------------------ 账号级会员共享 ------------------------------ */

    /** 会员共享总览：待领取的分享码、我分享给谁、我在借谁的。 */
    suspend fun vipShares(): VipShareListResponse =
        client.request("GET", "/api/vip-shares", VipShareListResponse.serializer())

    /**
     * 生成一次性分享码。
     *
     * 只有凭据「保存到服务器」的平台能生成；只在本机的凭据网关拿不到，会返回
     * `credential_not_on_server`。[VipShareInviteResponse.code] 明文只出现这一次。
     */
    suspend fun createVipShareInvite(platform: Platform): VipShareInviteResponse =
        client.request(
            method = "POST",
            path = "/api/vip-shares/invites",
            deserializer = VipShareInviteResponse.serializer(),
            body = buildJsonObject { put("platform", platform.id) },
        )

    /** 撤销一个还没被领取的分享码。 */
    suspend fun deleteVipShareInvite(id: String): OkResponse =
        client.request(
            method = "DELETE",
            path = "/api/vip-shares/invites/${encode(id)}",
            deserializer = OkResponse.serializer(),
        )

    /** 领取别人的分享码，返回生效的分享关系（带供方账号）。 */
    suspend fun claimVipShare(code: String): VipShareClaimResponse =
        client.request(
            method = "POST",
            path = "/api/vip-shares/claim",
            deserializer = VipShareClaimResponse.serializer(),
            body = buildJsonObject { put("code", code) },
        )

    /** 停用一条分享关系（供方撤销分享，或受方不再借用）。 */
    suspend fun deleteVipShare(id: String): OkResponse =
        client.request(
            method = "DELETE",
            path = "/api/vip-shares/${encode(id)}",
            deserializer = OkResponse.serializer(),
        )

    /* ------------------------------ 音乐 ------------------------------ */

    /**
     * 聚合搜索。
     *
     * [platforms] 是用户启用的平台（逗号分隔）；null 表示全部。
     * 网关只向这些平台发请求，被排除的平台也不会出现在 `platforms` 状态里。
     */
    suspend fun search(
        keyword: String,
        type: SearchType = SearchType.SONG,
        page: Int = 1,
        limit: Int = 20,
        platforms: String? = null,
    ): SearchResult = client.request(
        method = "GET",
        path = "/api/search",
        deserializer = SearchResult.serializer(),
        query = mapOf(
            "keyword" to keyword,
            "type" to type.id,
            "page" to page,
            "limit" to limit,
            "platforms" to platforms,
        ),
    )

    suspend fun track(platform: Platform, id: String): TrackDetail = client.request(
        method = "GET",
        path = "/api/track/${platform.id}/${encode(id)}",
        deserializer = TrackDetail.serializer(),
        cache = metaCache,
        cacheTtlMillis = metaTtlMillis(),
    )

    suspend fun lyric(platform: Platform, id: String): LyricResult = client.request(
        method = "GET",
        path = "/api/track/${platform.id}/${encode(id)}/lyric",
        deserializer = LyricResult.serializer(),
        cache = lyricCache,
        cacheTtlMillis = lyricTtlMillis(),
    )

    suspend fun resolvePlay(
        platform: Platform,
        id: String,
        quality: Quality,
        /** 曲目是否会员专享；null 表示不知道，不把这个字段发出去。 */
        vip: Boolean? = null,
        /** 借用会员的策略：`auto` / `shared` / `own`。 */
        shareMode: String? = null,
    ): PlayResolveResult =
        client.request(
            method = "POST",
            path = "/api/play/resolve",
            deserializer = PlayResolveResult.serializer(),
            body = buildJsonObject {
                put("platform", platform.id)
                put("id", id)
                put("quality", json.encodeToJsonElement(QualitySerializer, quality))
                vip?.let { put("vip", it) }
                shareMode?.let { put("shareMode", it) }
            },
        )

    /** 发现页；[platforms] 为空表示全部平台。 */
    suspend fun discoverFeed(platforms: String? = null): DiscoverFeed = client.request(
        method = "GET",
        path = "/api/discover/feed",
        deserializer = DiscoverFeed.serializer(),
        query = mapOf("platforms" to platforms),
    )

    /**
     * 电台续播：`session` 为空表示新开一个电台，`exclude` 是当前队列的 `track.key`。
     *
     * 上游一次只给 3~5 首，网关按会话去重后直接返回这一小批；快听完时再要下一批。
     * 不落缓存：每次都要新歌，缓存住等于永远推同一批。
     */
    suspend fun radio(
        platform: Platform,
        session: String? = null,
        limit: Int = 6,
        exclude: List<String> = emptyList(),
    ): RadioBatch = client.request(
        method = "GET",
        path = "/api/radio/${platform.id}",
        deserializer = RadioBatch.serializer(),
        query = mapOf(
            "session" to session?.takeIf { it.isNotBlank() },
            "limit" to limit,
            "exclude" to exclude.takeLast(60).joinToString(",").takeIf { it.isNotEmpty() },
        ),
    )

    suspend fun toplists(platform: Platform): PlaylistSummaryListResponse = client.request(
        method = "GET",
        path = "/api/toplists",
        deserializer = PlaylistSummaryListResponse.serializer(),
        query = mapOf("platform" to platform.id),
    )

    suspend fun toplist(
        platform: Platform,
        id: String,
        page: Int = 1,
        limit: Int = 100,
    ): CollectionDetail = client.request(
        method = "GET",
        path = "/api/toplist/${platform.id}/${encode(id)}",
        deserializer = CollectionDetail.serializer(),
        query = mapOf("page" to page, "limit" to limit),
    )

    suspend fun collection(
        platform: Platform,
        id: String,
        page: Int = 1,
        limit: Int = 100,
    ): CollectionDetail = client.request(
        method = "GET",
        path = "/api/collection/${platform.id}/${encode(id)}",
        deserializer = CollectionDetail.serializer(),
        query = mapOf("page" to page, "limit" to limit),
    )

    suspend fun artist(platform: Platform, id: String): ArtistDetail = client.request(
        method = "GET",
        path = "/api/artist/${platform.id}/${encode(id)}",
        deserializer = ArtistDetail.serializer(),
        cache = metaCache,
        cacheTtlMillis = metaTtlMillis(),
    )

    suspend fun album(platform: Platform, id: String): AlbumDetail = client.request(
        method = "GET",
        path = "/api/album/${platform.id}/${encode(id)}",
        deserializer = AlbumDetail.serializer(),
        cache = metaCache,
        cacheTtlMillis = metaTtlMillis(),
    )

    /**
     * 发现页分区的 `items` 是异构的，按 `kind` 二次解析。
     * 单条解析失败就跳过，不让一条脏数据毁掉整个分区。
     */
    fun tracksOf(section: DiscoverSection): List<UnifiedTrack> {
        if (section.kind != DiscoverKind.TRACKS) return emptyList()
        return section.items.mapNotNull { element ->
            runCatching { json.decodeFromJsonElement(UnifiedTrack.serializer(), element) }.getOrNull()
        }
    }

    fun playlistsOf(section: DiscoverSection): List<PlaylistSummary> {
        if (section.kind == DiscoverKind.TRACKS) return emptyList()
        return section.items.mapNotNull { element ->
            runCatching { json.decodeFromJsonElement(PlaylistSummary.serializer(), element) }.getOrNull()
        }
    }

    /* ------------------------------ 个人音乐库 ------------------------------ */

    suspend fun playlists(): PlaylistListResponse =
        client.request("GET", "/api/playlists", PlaylistListResponse.serializer())

    suspend fun createPlaylist(name: String, description: String?): PlaylistResponse =
        client.request(
            method = "POST",
            path = "/api/playlists",
            deserializer = PlaylistResponse.serializer(),
            body = buildJsonObject {
                put("name", name)
                description?.takeIf { it.isNotBlank() }?.let { put("description", it) }
            },
        )

    suspend fun playlist(id: String): PlaylistDetailResponse = client.request(
        method = "GET",
        path = "/api/playlists/${encode(id)}",
        deserializer = PlaylistDetailResponse.serializer(),
    )

    suspend fun updatePlaylist(id: String, name: String?, description: String?): OkResponse =
        client.request(
            method = "PATCH",
            path = "/api/playlists/${encode(id)}",
            deserializer = OkResponse.serializer(),
            body = buildJsonObject {
                name?.let { put("name", it) }
                description?.let { put("description", it) }
            },
        )

    suspend fun deletePlaylist(id: String): OkResponse = client.request(
        method = "DELETE",
        path = "/api/playlists/${encode(id)}",
        deserializer = OkResponse.serializer(),
    )

    suspend fun addTrackToPlaylist(id: String, track: UnifiedTrack): AddTrackResponse =
        client.request(
            method = "POST",
            path = "/api/playlists/${encode(id)}/tracks",
            deserializer = AddTrackResponse.serializer(),
            body = buildJsonObject { put("track", trackJson(track)) },
        )

    suspend fun removeTrackFromPlaylist(
        id: String,
        platform: Platform,
        trackId: String,
    ): RemoveTrackResponse = client.request(
        method = "DELETE",
        path = "/api/playlists/${encode(id)}/tracks/${platform.id}/${encode(trackId)}",
        deserializer = RemoveTrackResponse.serializer(),
    )

    suspend fun favorites(): FavoritesResponse =
        client.request("GET", "/api/favorites", FavoritesResponse.serializer())

    suspend fun setFavorite(track: UnifiedTrack, favorite: Boolean): FavoriteResponse =
        client.request(
            method = "POST",
            path = "/api/favorites",
            deserializer = FavoriteResponse.serializer(),
            body = buildJsonObject {
                put("track", trackJson(track))
                put("favorite", favorite)
            },
        )

    suspend fun removeFavorite(platform: Platform, trackId: String): OkResponse = client.request(
        method = "DELETE",
        path = "/api/favorites/${platform.id}/${encode(trackId)}",
        deserializer = OkResponse.serializer(),
    )

    suspend fun history(limit: Int = 100): TrackListResponse = client.request(
        method = "GET",
        path = "/api/history",
        deserializer = TrackListResponse.serializer(),
        query = mapOf("limit" to limit),
    )

    suspend fun recordPlay(track: UnifiedTrack): OkResponse = client.request(
        method = "POST",
        path = "/api/history",
        deserializer = OkResponse.serializer(),
        body = buildJsonObject { put("track", trackJson(track)) },
    )

    suspend fun clearHistory(): OkResponse = client.request(
        method = "DELETE",
        path = "/api/history",
        deserializer = OkResponse.serializer(),
    )

    /* ------------------------------ 一起听（房间） ------------------------------ */

    /** 网关地址：邀请链接要靠它拼（`<网关>/together?code=XXXXXX`）。 */
    fun gatewayBaseUrl(): String = client.baseUrl()

    /**
     * 创建房间。
     *
     * [queue] 是可选的初始歌单——一起听一般就从「你现在正在听的那一队列」开始，
     * 所以调用方通常直接把本机队列当种子递进来。[mode] 同理：带上自己此刻的播放模式，
     * 房间就用它当初始值（不带则按服务端默认的 `order`）。
     */
    suspend fun createRoom(
        deviceId: String,
        name: String?,
        deviceKind: String?,
        queue: List<UnifiedTrack>,
        index: Int,
        kind: String = ROOM_KIND_DUO,
        mode: String? = null,
    ): RoomCodeResponse = client.request(
        method = "POST",
        path = "/api/rooms/create",
        deserializer = RoomCodeResponse.serializer(),
        body = json.encodeToJsonElement(
            CreateRoomBody.serializer(),
            CreateRoomBody(
                deviceId = deviceId,
                name = name,
                deviceKind = deviceKind,
                kind = kind,
                queue = queue,
                index = index,
                mode = mode,
            ),
        ),
    )

    suspend fun joinRoom(
        code: String,
        deviceId: String,
        name: String?,
        deviceKind: String?,
    ): OkResponse = client.request(
        method = "POST",
        path = "/api/rooms/join",
        deserializer = OkResponse.serializer(),
        body = json.encodeToJsonElement(
            JoinRoomBody.serializer(),
            JoinRoomBody(code = code, deviceId = deviceId, name = name, deviceKind = deviceKind),
        ),
    )

    /** 自己退出（房间还有人就继续）。 */
    suspend fun leaveRoom(deviceId: String): OkResponse =
        client.request(
            method = "POST",
            path = "/api/rooms/leave",
            deserializer = OkResponse.serializer(),
            body = deviceIdBody(deviceId),
        )

    /** 解散 / 结束房间（双人房人人可解散）。 */
    suspend fun dissolveRoom(deviceId: String): OkResponse =
        client.request(
            method = "POST",
            path = "/api/rooms/dissolve",
            deserializer = OkResponse.serializer(),
            body = deviceIdBody(deviceId),
        )

    /**
     * 提交一个播放动作（`play` / `pause` / `seek` / `add` / `ended` …）。
     *
     * 服务端是权威：客户端只提交意图，等它广播回来再统一应用，本地不做抢先执行。
     */
    suspend fun roomAction(deviceId: String, action: String, payload: JsonObject?): OkResponse =
        client.request(
            method = "POST",
            path = "/api/rooms/action",
            deserializer = OkResponse.serializer(),
            body = buildJsonObject {
                put("deviceId", deviceId)
                put("action", action)
                // 没有 payload 的动作（play/pause/next…）就不带这个字段。
                payload?.let { put("payload", it) }
            },
        )

    /**
     * 借对方的会员取一条播放地址。
     *
     * 解析在**服务端**完成：它拿权益提供方存在服务器上的凭据换出 CDN 直链，
     * 本机只拿到地址，全程不接触凭据。对方用「仅本机」凭据时服务端拿不到，
     * 会返回 `credential_not_on_server`，调用方据此提示用户改设置。
     */
    suspend fun fetchRoomSource(
        deviceId: String,
        platform: String,
        trackKey: String,
        quality: String,
    ): SharedSource = client.request(
        method = "POST",
        path = "/api/rooms/source",
        deserializer = SharedSource.serializer(),
        body = json.encodeToJsonElement(
            FetchSourceBody.serializer(),
            FetchSourceBody(
                deviceId = deviceId,
                platform = platform,
                trackKey = trackKey,
                quality = quality,
            ),
        ),
    )

    /**
     * 入房前的预览（也用来对账「这个房间还在不在」）。
     *
     * 响应里的 `mine` 是本账号席位所在的设备 id：冷启动靠它判断该不该把席位接回来。
     */
    suspend fun roomPreview(code: String): RoomPreview =
        client.request(
            method = "GET",
            path = "/api/rooms/${encode(code)}",
            deserializer = RoomPreview.serializer(),
        )

    /** 我的一起听总览（账户中心用）。 */
    suspend fun roomOverview(): TogetherOverview =
        client.request("GET", "/api/rooms/overview", TogetherOverview.serializer())

    /** 某位伙伴的详细一起听记录（账户中心的伙伴明细用）。 */
    suspend fun roomPartnerDetail(partnerId: String): TogetherPartnerDetail =
        client.request(
            method = "GET",
            path = "/api/rooms/overview/${encode(partnerId)}",
            deserializer = TogetherPartnerDetail.serializer(),
        )

    /* ------------------------------ 工具 ------------------------------ */

    /** `leave` / `dissolve` 只有设备 id 一个字段。 */
    private fun deviceIdBody(deviceId: String): JsonElement =
        json.encodeToJsonElement(DeviceIdBody.serializer(), DeviceIdBody(deviceId))

    /** 写库时把整首歌原样回传即可；这里只补一个库端会算的 key。 */
    private fun trackJson(track: UnifiedTrack): JsonElement =
        json.encodeToJsonElement(UnifiedTrack.serializer(), track)

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")
}
