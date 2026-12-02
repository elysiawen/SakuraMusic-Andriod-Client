package com.sakura.music.ui.screens.account

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sakura.music.data.model.Platform
import com.sakura.music.data.model.ServerCredentialItem
import com.sakura.music.data.model.VipShareClaimResponse
import com.sakura.music.data.model.VipShareGrant
import com.sakura.music.data.model.VipShareInvite
import com.sakura.music.data.model.VipShareInviteResponse
import com.sakura.music.data.model.VipShareListResponse
import com.sakura.music.data.model.VipShareUser
import com.sakura.music.data.prefs.VipShareMode
import com.sakura.music.data.remote.ApiException
import com.sakura.music.data.remote.friendlyMessage
import com.sakura.music.ui.appContainer
import com.sakura.music.ui.components.AccountAvatar
import com.sakura.music.ui.components.ChoiceSheet
import com.sakura.music.ui.components.ContentTopPadding
import com.sakura.music.ui.components.ListBottomPadding
import com.sakura.music.ui.components.PrimaryButton
import com.sakura.music.ui.components.SakuraCard
import com.sakura.music.ui.components.SakuraTopBar
import com.sakura.music.ui.components.SectionHeader
import com.sakura.music.ui.components.SnackbarMessages
import com.sakura.music.ui.navigation.SakuraNavigator
import com.sakura.music.ui.util.formatPlayedAt
import com.sakura.music.ui.util.formatSessionTime
import kotlinx.coroutines.launch

/**
 * 账号级会员共享。
 *
 * 与「一起听」房间内的会员共享是两套：这里供方生成一次性分享码，受方领取后，
 * 播放 VIP 歌曲时由**网关**用供方存在服务器上的凭据换地址，本机拿不到任何 cookie。
 * 任一方停用都会立即失效；普通歌曲永远用自己的账号。
 *
 * 页面只做三件事：生成 / 撤销分享码、领取分享码、管理已生效的分享关系，
 * 以及给「我在借用」的平台选借用策略（自动 / 优先 TA 的 / 仅自己）。
 */
@Composable
fun VipShareScreen(navigator: SakuraNavigator) {
    val container = appContainer()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val snackbar = remember { SnackbarHostState() }

    var message by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var shares by remember { mutableStateOf(VipShareListResponse()) }
    var credentials by remember { mutableStateOf<List<ServerCredentialItem>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var claimCode by remember { mutableStateOf("") }
    // 生成响应里的 code 明文只出现一次，按平台留在本页面上，直到用户离开。
    var freshInvites by remember { mutableStateOf<Map<Platform, VipShareInviteResponse>>(emptyMap()) }
    var modeSheetFor by remember { mutableStateOf<Platform?>(null) }

    // 「仅本机」凭据只有这台设备有，网关拿不到，不能用来生成分享码。
    val localBound = remember {
        Platform.known.filter { container.localCredentials.cookieOf(it) != null }.toSet()
    }
    val modes by container.settings.vipShareModes
        .collectAsStateWithLifecycle(initialValue = emptyMap())

    fun reload() {
        attempt++
    }

    LaunchedEffect(attempt) {
        loading = true
        loadError = null
        val credentialsResult = runCatching { container.api.serverCredentials() }
        val sharesResult = runCatching { container.api.vipShares() }
        loading = false
        credentialsResult.onSuccess { credentials = it.items }
        sharesResult.onSuccess { loaded ->
            shares = loaded
            // 已生成但被领取 / 过期的码不属于「待领取」了，明文卡片要跟着消失，
            // 否则刷新后还在展示一条已经无效、复制出去也没用的分享码。
            val valid = loaded.invites.map { it.id }.toSet()
            freshInvites = freshInvites.filterValues { it.invite.id in valid }
        }
        (credentialsResult.exceptionOrNull() ?: sharesResult.exceptionOrNull())?.let {
            loadError = it.friendlyMessage()
        }
    }

    fun copyText(text: String, label: String) {
        if (text.isBlank()) return
        clipboard.setText(AnnotatedString(text))
        message = "$label 已复制"
    }

    fun inviteLink(code: String): String =
        "${container.api.gatewayBaseUrl()}/account#vip-share=$code"

    /** 普通动作：成功就重新拉一次列表，失败把网关文案直接给用户看。 */
    fun perform(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            runCatching { block() }
                .onSuccess {
                    // 分享关系变了，之前缓存下来的取流地址（可能借的是旧权限）要作废。
                    container.playbackResolver.invalidateAll()
                    reload()
                }
                .onFailure { message = vipShareError(it) }
            busy = false
        }
    }

    fun generate(platform: Platform) {
        perform {
            val created = container.api.createVipShareInvite(platform)
            freshInvites = freshInvites + (platform to created)
        }
    }

    fun revokeInvite(invite: VipShareInvite) {
        perform {
            container.api.deleteVipShareInvite(invite.id)
            // 撤销后那条明文码也不能再展示，否则用户会复制一条已经无效的码。
            freshInvites = freshInvites.filterValues { it.invite.id != invite.id }
        }
    }

    fun stopGrant(grant: VipShareGrant) {
        perform { container.api.deleteVipShare(grant.id) }
    }

    fun claim() {
        val code = claimCode.trim().uppercase()
        if (code.isEmpty() || busy) return
        busy = true
        scope.launch {
            runCatching { container.api.claimVipShare(code) }
                .onSuccess { result: VipShareClaimResponse ->
                    claimCode = ""
                    message = "已领取 ${result.share.user.displayName} 分享的" +
                        "${result.share.platform.label}会员"
                    container.playbackResolver.invalidateAll()
                    reload()
                }
                .onFailure { message = vipShareError(it) }
            busy = false
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            SakuraTopBar(
                title = "会员共享",
                subtitle = "只共享取流权限，cookie 不出网关",
                onBack = navigator::back,
                actions = {
                    IconButton(onClick = ::reload) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "刷新")
                    }
                },
            )
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding()),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = ListBottomPadding),
            ) {
                item(key = "top-gap") { Spacer(Modifier.height(ContentTopPadding)) }

                item(key = "intro") {
                    SakuraCard(modifier = Modifier.padding(horizontal = 16.dp)) {
                        Text(
                            text = "生成分享码发给好友，对方领取后可以用你的会员播放 VIP 歌曲，" +
                                "直到任一方停用。只共享取流权限，cookie 不会离开网关；" +
                                "对方播放会记在你的账号上。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (loading) {
                    item(key = "loading") {
                        Text(
                            text = "正在读取会员共享…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 22.dp, vertical = 14.dp),
                        )
                    }
                }

                loadError?.let { error ->
                    item(key = "load-error") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 22.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = error,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = ::reload) { Text("重试") }
                        }
                    }
                }

                item(key = "share-header") {
                    Spacer(Modifier.height(22.dp))
                    SectionHeader("分享我的会员", modifier = Modifier.padding(start = 22.dp))
                }

                item(key = "share-platforms") {
                    SakuraCard(modifier = Modifier.padding(horizontal = 16.dp)) {
                        Platform.known.forEachIndexed { index, platform ->
                            if (index > 0) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            }
                            SharePlatformRow(
                                platform = platform,
                                server = credentials.firstOrNull { it.platform == platform },
                                localOnly = platform in localBound,
                                fresh = freshInvites[platform],
                                pendingInvites = shares.invites.count { it.platform == platform },
                                busy = busy,
                                onGenerate = { generate(platform) },
                                onCopyCode = { code -> copyText(code, "分享码") },
                                onCopyLink = { code -> copyText(inviteLink(code), "邀请链接") },
                            )
                        }
                    }
                }

                item(key = "claim-header") {
                    Spacer(Modifier.height(22.dp))
                    SectionHeader("领取分享码", modifier = Modifier.padding(start = 22.dp))
                }

                item(key = "claim") {
                    SakuraCard(modifier = Modifier.padding(horizontal = 16.dp)) {
                        Text(
                            text = "输入对方发来的分享码，领取后就能借用 TA 的会员。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(
                            value = claimCode,
                            onValueChange = { input ->
                                // 分享码是 10 位大写字母数字，粘贴进来的空格 / 小写顺手归一。
                                claimCode = input.filter { it.isAsciiLetterOrDigit() }
                                    .uppercase()
                                    .take(SHARE_CODE_LENGTH)
                            },
                            label = { Text("分享码") },
                            singleLine = true,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(12.dp))
                        PrimaryButton(
                            text = "领取",
                            onClick = ::claim,
                            enabled = claimCode.isNotBlank(),
                            loading = busy,
                        )
                    }
                }

                if (shares.invites.isNotEmpty()) {
                    item(key = "invites-header") {
                        Spacer(Modifier.height(22.dp))
                        SectionHeader("已生成、待领取", modifier = Modifier.padding(start = 22.dp))
                    }
                    item(key = "invites") {
                        SakuraCard(modifier = Modifier.padding(horizontal = 16.dp)) {
                            shares.invites.forEachIndexed { index, invite ->
                                if (index > 0) {
                                    HorizontalDivider(
                                        color = MaterialTheme.colorScheme.outlineVariant,
                                    )
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "${invite.platform.label}分享码",
                                            style = MaterialTheme.typography.bodyLarge,
                                        )
                                        Text(
                                            text = "有效期至 ${formatSessionTime(invite.expiresAt)}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    TextButton(
                                        onClick = { revokeInvite(invite) },
                                        enabled = !busy,
                                    ) {
                                        Text(
                                            text = "撤销",
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (shares.outgoing.isNotEmpty()) {
                    item(key = "outgoing-header") {
                        Spacer(Modifier.height(22.dp))
                        SectionHeader("我分享给", modifier = Modifier.padding(start = 22.dp))
                    }
                    item(key = "outgoing") {
                        SakuraCard(modifier = Modifier.padding(horizontal = 16.dp)) {
                            shares.outgoing.forEachIndexed { index, grant ->
                                if (index > 0) {
                                    HorizontalDivider(
                                        color = MaterialTheme.colorScheme.outlineVariant,
                                    )
                                }
                                GrantRow(
                                    grant = grant,
                                    title = "${grant.user.displayName} 正在借用",
                                    busy = busy,
                                    onStop = { stopGrant(grant) },
                                )
                            }
                        }
                    }
                }

                if (shares.incoming.isNotEmpty()) {
                    item(key = "incoming-header") {
                        Spacer(Modifier.height(22.dp))
                        SectionHeader("我正在借用", modifier = Modifier.padding(start = 22.dp))
                    }
                    item(key = "incoming") {
                        SakuraCard(modifier = Modifier.padding(horizontal = 16.dp)) {
                            shares.incoming.forEachIndexed { index, grant ->
                                if (index > 0) {
                                    HorizontalDivider(
                                        color = MaterialTheme.colorScheme.outlineVariant,
                                    )
                                }
                                Column(modifier = Modifier.padding(vertical = 10.dp)) {
                                    GrantRow(
                                        grant = grant,
                                        title = "${grant.user.displayName} 分享给你",
                                        busy = busy,
                                        onStop = { stopGrant(grant) },
                                    )
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 48.dp, top = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "使用方式",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Spacer(Modifier.weight(1f))
                                        TextButton(onClick = { modeSheetFor = grant.platform }) {
                                            Text(
                                                text = (modes[grant.platform]
                                                    ?: VipShareMode.Default).label,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                item(key = "bottom-gap") { Spacer(Modifier.height(24.dp)) }
            }

            SnackbarMessages(
                hostState = snackbar,
                message = message,
                onConsumed = { message = null },
            )
        }
    }

    // 借用策略按平台选：与设置页的连接方式面板同一套弹层。
    modeSheetFor?.let { platform ->
        ChoiceSheet(
            title = "${platform.label} · 使用方式",
            options = VipShareMode.entries,
            selected = modes[platform] ?: VipShareMode.Default,
            optionLabel = { it.label },
            optionSubtitle = { it.hint },
            onSelect = { mode ->
                scope.launch { container.settings.setVipShareMode(platform, mode) }
            },
            onDismiss = { modeSheetFor = null },
        )
    }
}

/** 一个平台一行：能不能生成、生成后的明文码、以及还有几个待领取。 */
@Composable
private fun SharePlatformRow(
    platform: Platform,
    server: ServerCredentialItem?,
    localOnly: Boolean,
    fresh: VipShareInviteResponse?,
    pendingInvites: Int,
    busy: Boolean,
    onGenerate: () -> Unit,
    onCopyCode: (String) -> Unit,
    onCopyLink: (String) -> Unit,
) {
    Column(modifier = Modifier.padding(vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = platform.label, style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = platformShareHint(platform, server, localOnly),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(10.dp))
            TextButton(
                onClick = onGenerate,
                enabled = !busy && serverUsable(server),
            ) { Text("生成分享码") }
        }

        if (fresh != null && fresh.code.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Text(
                        text = fresh.code,
                        style = MaterialTheme.typography.titleMedium,
                        letterSpacing = 2.sp,
                    )
                    Text(
                        text = "有效期至 ${formatSessionTime(fresh.invite.expiresAt)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row {
                        TextButton(onClick = { onCopyCode(fresh.code) }) {
                            Text("复制分享码")
                        }
                        TextButton(onClick = { onCopyLink(fresh.code) }) {
                            Text("复制邀请链接")
                        }
                    }
                }
            }
        } else if (pendingInvites > 0) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = "还有 $pendingInvites 个分享码待领取，可在下方撤销",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 一条已生效的分享关系：对方是谁、哪个平台、什么时候开始的。 */
@Composable
private fun GrantRow(
    grant: VipShareGrant,
    title: String,
    busy: Boolean,
    onStop: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AccountAvatar(
            avatar = grant.user.avatar,
            fallbackInitial = grant.user.initial,
            modifier = Modifier
                .size(38.dp)
                .clip(MaterialTheme.shapes.small),
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = buildString {
                    append(grant.platform.label)
                    formatPlayedAt(grant.createdAt)?.let { append(" · $it") }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(8.dp))
        TextButton(onClick = onStop, enabled = !busy) {
            Text(text = "停用", color = MaterialTheme.colorScheme.error)
        }
    }
}

/** 头像兜底用的首字：昵称 → 用户名 → 问号。 */
private val VipShareUser.initial: String
    get() = displayName.trim().take(1).uppercase().ifEmpty { "?" }

/** 只保留 ASCII 字母数字：分享码用不到别的字符，中文输入法带进来的候选不该留在框里。 */
private fun Char.isAsciiLetterOrDigit(): Boolean =
    this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

/** 凭据可用（保存在服务器且没有失效）才允许生成分享码。 */
private fun serverUsable(server: ServerCredentialItem?): Boolean =
    server != null && server.status != "invalid"

private fun platformShareHint(
    platform: Platform,
    server: ServerCredentialItem?,
    localOnly: Boolean,
): String = when {
    server == null && localOnly -> "凭据仅保存在本机，需在网页端改为保存到服务器后才能分享"
    server == null -> "未绑定${platform.label}账号，无法分享"
    server.status == "invalid" -> "服务器凭据已失效，请重新绑定"
    else -> "使用服务器保存的凭据生成；分享码只能被领取一次"
}

/** 网关的业务错误码 → 能直接展示的中文（其余交给通用翻译）。 */
private fun vipShareError(error: Throwable): String =
    when ((error as? ApiException)?.code) {
        "credential_not_on_server" ->
            "该平台的凭据只保存在本机，需在网页端改为保存到服务器后才能生成分享码"

        "vip_share_exists" -> "你已经在借用该平台的会员，请先停用现有的借用"
        "vip_share_self" -> "不能领取自己生成的分享码"
        "vip_share_invite_expired" -> "分享码已过期，请让对方重新生成"
        "vip_share_invite_claimed" -> "分享码已经被领取过了"
        "vip_share_invite_invalid" -> "分享码无效，请核对后重试"
        else -> error.friendlyMessage()
    }

/** 分享码长度：10 位大写字母数字（服务端剔掉了易混字符）。 */
private const val SHARE_CODE_LENGTH = 10
