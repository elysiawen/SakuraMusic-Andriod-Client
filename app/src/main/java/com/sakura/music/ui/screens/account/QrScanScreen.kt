package com.sakura.music.ui.screens.account

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.sakura.music.data.model.QrDevice
import com.sakura.music.ui.appContainer
import com.sakura.music.ui.components.SakuraTopBar
import com.sakura.music.ui.navigation.SakuraNavigator
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 扫一扫登录。
 *
 * 手机端在这里只做两件事：扫描网页 / 桌面端展示的二维码，然后把「是否授权」交给用户确认。
 * 二维码的创建、轮询和最终换取会话都在创建方完成，手机端不发起扫码登录。
 */
@Composable
fun QrScanScreen(navigator: SakuraNavigator) {
    val context = LocalContext.current
    val container = appContainer()
    val scope = rememberCoroutineScope()

    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted = it }

    // 用户去系统设置里开完相机权限回来时，页面还停在「需要授权」上，这里补一次检查。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                granted =
                    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var token by remember { mutableStateOf("") }
    var device by remember { mutableStateOf<QrDevice?>(null) }
    var submitting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val found = remember { AtomicBoolean(false) }

    val handleQr: (String) -> Unit = { raw ->
        val parsed = parseQrToken(raw)
        when {
            parsed == null -> {
                error = "没有识别到 Sakura Music 登录二维码"
                found.set(false)
            }
            device == null -> {
                scope.launch {
                    submitting = true
                    error = ""
                    runCatching { container.api.scanQrLogin(parsed) }
                        .onSuccess {
                            token = parsed
                            device = it.device
                            found.set(true)
                        }
                        .onFailure {
                            error = it.message ?: "二维码已失效，请在网页 / 桌面端刷新后重试"
                            /*
                             * 同一张失效二维码会在每一帧被识别出来。立即放开 found
                             * 会让相机连续打接口，这里延迟一拍再允许重扫。
                             */
                            scope.launch {
                                delay(1500)
                                if (device == null) found.set(false)
                            }
                        }
                    submitting = false
                }
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            SakuraTopBar(
                title = "扫一扫登录",
                subtitle = "扫描网页或桌面端的二维码",
                onBack = navigator::back,
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                device != null -> ConfirmPanel(
                    device = device,
                    submitting = submitting,
                    error = error,
                    onCancel = {
                        Toast.makeText(context, "已拒绝登录", Toast.LENGTH_SHORT).show()
                        device = null
                        token = ""
                        error = ""
                        found.set(false)
                    },
                    onConfirm = {
                        scope.launch {
                            submitting = true
                            error = ""
                            runCatching { container.api.confirmQrLogin(token) }
                                // 确认成功直接关掉扫码页，不再多一屏「已确认登录」。
                                .onSuccess {
                                    Toast.makeText(context, "已成功登录", Toast.LENGTH_SHORT).show()
                                    navigator.back()
                                }
                                .onFailure {
                                    error = it.message ?: "确认失败，请重新扫描二维码"
                                }
                            submitting = false
                        }
                    },
                )
                !granted -> PermissionPanel(
                    onRequest = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                )
                else -> CameraPanel(handleQr = handleQr, found = found, error = error)
            }
        }
    }

    // 首次进入直接弹系统权限框；用户拒绝后仍可点按钮再次申请。
    LaunchedEffect(Unit) {
        if (!granted) permissionLauncher.launch(Manifest.permission.CAMERA)
    }
}

/** 相机预览 + 本地 ZXing 解码；识别到内容后由上层判断是不是登录二维码。 */
@Composable
private fun CameraPanel(
    handleQr: (String) -> Unit,
    found: AtomicBoolean,
    error: String,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentHandle by rememberUpdatedState(handleQr)
    val executor = remember { Executors.newSingleThreadExecutor() }
    val provider = remember { mutableStateOf<ProcessCameraProvider?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            // 先解绑相机再关线程池，否则分析器还会往已关闭的执行器里丢帧。
            provider.value?.unbindAll()
            provider.value = null
            executor.shutdown()
        }
    }

    Box(Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                PreviewView(ctx).also { previewView ->
                    val providerFuture = ProcessCameraProvider.getInstance(ctx)
                    providerFuture.addListener(
                        {
                            // 页面可能在相机就绪前就被用户退出，此时执行器已关闭，不能再绑定。
                            if (executor.isShutdown) return@addListener
                            val cameraProvider = providerFuture.get()
                            provider.value = cameraProvider
                            val preview = Preview.Builder().build().also {
                                it.setSurfaceProvider(previewView.surfaceProvider)
                            }
                            val analysis = ImageAnalysis.Builder()
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build()
                            analysis.setAnalyzer(executor) { image ->
                                val text = decodeQr(image)
                                image.close()
                                if (text != null && found.compareAndSet(false, true)) {
                                    currentHandle(text)
                                }
                            }
                            cameraProvider.unbindAll()
                            cameraProvider.bindToLifecycle(
                                lifecycleOwner,
                                CameraSelector.DEFAULT_BACK_CAMERA,
                                preview,
                                analysis,
                            )
                        },
                        ContextCompat.getMainExecutor(ctx),
                    )
                }
            },
        )

        // 取景框：只作视觉引导，ZXing 解的是整帧。
        Box(
            Modifier
                .align(Alignment.Center)
                .size(240.dp)
                .clip(RoundedCornerShape(24.dp))
                .border(
                    width = 2.dp,
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.9f),
                    shape = RoundedCornerShape(24.dp),
                ),
        )

        Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(24.dp),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
            tonalElevation = 2.dp,
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.QrCodeScanner,
                        contentDescription = null,
                        modifier = Modifier.size(17.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "将二维码放入框内",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(
                    text = error.ifBlank { "手机端只负责扫描，确认后网页 / 桌面端会自动登录" },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (error.isBlank()) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun ConfirmPanel(
    device: QrDevice?,
    submitting: Boolean,
    error: String,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    // 经 BFF / 本机反代过来的 127.0.0.1 没有展示意义，此时第三行改为请求时间。
    val ip = device?.ip?.takeIf { it.isNotBlank() && it != "127.0.0.1" && it != "::1" }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(26.dp))

            Box(
                modifier = Modifier
                    .size(74.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(34.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }

            Text(
                text = "确认网页端登录",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 18.dp),
            )
            Text(
                text = "设备信息",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )

            Surface(
                modifier = Modifier.fillMaxWidth().padding(top = 22.dp),
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 1.dp,
            ) {
                Column {
                    DeviceInfoRow(
                        icon = Icons.Rounded.Devices,
                        tint = Color(0xFF6C5CE7),
                        label = "平台",
                        value = platformName(device),
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 70.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    )
                    DeviceInfoRow(
                        icon = Icons.Rounded.Language,
                        tint = Color(0xFF22A06B),
                        label = "设备",
                        value = device?.name?.ifBlank { "未知设备" } ?: "未知设备",
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 70.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    )
                    if (ip != null) {
                        DeviceInfoRow(
                            icon = Icons.Rounded.Dns,
                            tint = Color(0xFFE08A1E),
                            label = "IP 地址",
                            value = ip,
                        )
                    } else {
                        DeviceInfoRow(
                            icon = Icons.Rounded.Schedule,
                            tint = Color(0xFFE08A1E),
                            label = "请求时间",
                            value = formatRequestTime(device?.createdAt),
                        )
                    }
                }
            }

            if (error.isNotBlank()) {
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 14.dp),
                )
            }
        }

        Spacer(Modifier.height(14.dp))

        Button(
            onClick = onConfirm,
            modifier = Modifier.fillMaxWidth().height(52.dp),
            enabled = !submitting,
            shape = RoundedCornerShape(14.dp),
        ) {
            if (submitting) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text("确认登录", fontWeight = FontWeight.SemiBold)
            }
        }

        Spacer(Modifier.height(10.dp))

        OutlinedButton(
            onClick = onCancel,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            enabled = !submitting,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = MaterialTheme.colorScheme.error,
            ),
        ) {
            Text("拒绝登录", fontWeight = FontWeight.Medium)
        }
    }
}

/** 单行设备信息：左侧浅色圆角图标，上方小标签，下方值。 */
@Composable
private fun DeviceInfoRow(icon: ImageVector, tint: Color, label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(tint.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = tint,
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/** 从 UA 里归纳系统名，拿不到时退回服务端给的展示名。 */
private fun platformName(device: QrDevice?): String {
    val ua = device?.userAgent.orEmpty()
    return when {
        ua.contains("Windows", ignoreCase = true) -> "Windows"
        ua.contains("Mac OS X", ignoreCase = true) ||
            ua.contains("Macintosh", ignoreCase = true) -> "macOS"
        ua.contains("Android", ignoreCase = true) -> "Android"
        ua.contains("iPhone", ignoreCase = true) ||
            ua.contains("iPad", ignoreCase = true) -> "iOS"
        ua.contains("Linux", ignoreCase = true) -> "Linux"
        else -> device?.name?.takeIf { it.isNotBlank() } ?: "未知平台"
    }
}

private fun formatRequestTime(iso: String?): String {
    if (iso.isNullOrBlank()) return "刚刚"
    return runCatching {
        java.time.Instant.parse(iso)
            .atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm"))
    }.getOrDefault("刚刚")
}

@Composable
private fun PermissionPanel(onRequest: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = Icons.Rounded.QrCodeScanner,
            contentDescription = null,
            modifier = Modifier.size(48.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = "需要相机权限才能扫码",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(top = 14.dp),
        )
        Text(
            text = "相机画面只在本机解析二维码，不会上传或保存。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp),
        )
        Button(onClick = onRequest, modifier = Modifier.padding(top = 18.dp)) {
            Text("授权相机")
        }
    }
}

/** 只接受 `sakura-music://qr-login?token=...`，避免把任意二维码当成登录凭证。 */
private fun parseQrToken(raw: String): String? {
    val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return null
    if (uri.scheme != "sakura-music" || uri.host != "qr-login") return null
    val token = uri.getQueryParameter("token")?.trim().orEmpty()
    return token.takeIf { it.length >= 20 }
}

/** 用 ZXing 解一帧 YUV 数据；只认 QR，失败返回 null。 */
private fun decodeQr(image: ImageProxy): String? {
    val plane = image.planes.firstOrNull() ?: return null
    val buffer = plane.buffer
    val width = image.width
    val height = image.height
    if (width <= 0 || height <= 0) return null

    val rowStride = plane.rowStride
    val data = ByteArray(width * height)
    if (rowStride == width) {
        buffer.get(data, 0, minOf(buffer.remaining(), data.size))
    } else {
        val row = ByteArray(rowStride)
        var offset = 0
        for (y in 0 until height) {
            val count = minOf(rowStride, buffer.remaining())
            buffer.get(row, 0, count)
            System.arraycopy(row, 0, data, offset, width)
            offset += width
        }
    }

    val source = PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false)
    val bitmap = BinaryBitmap(HybridBinarizer(source))
    return runCatching {
        MultiFormatReader().apply {
            setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
        }.decode(bitmap).text
    }.getOrNull()
}
