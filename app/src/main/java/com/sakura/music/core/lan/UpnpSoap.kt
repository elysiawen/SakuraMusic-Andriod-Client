package com.sakura.music.core.lan

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * UPnP SOAP 客户端。
 *
 * UPnP 的控制面就是「HTTP POST + SOAP 信封 + SOAPACTION 头」，没有别的东西。
 * 但设备之间的实现差异极大，所以这里做三件事：
 *
 * 1. **超时**：局域网设备偶尔卡死（尤其电视休眠时），不设超时会把调用挂住；
 * 2. **Fault 解析**：错误藏在 HTTP 500 的信封里，必须挖出 errorCode；
 * 3. **不信 Content-Type**：`text/xml` / `application/xml` / 带 charset 的都有，
 *    一律按文本读。
 */
class UpnpSoap(
    /**
     * 专用 client：**不带会话 Cookie**。
     *
     * SOAP 请求打到局域网里的电视上，把 Sakura 的登录态送过去毫无必要。
     * 超时压得比网关请求短：局域网往返本该是几十毫秒，8 秒已经算设备卡死。
     */
    private val client: OkHttpClient = defaultClient(),
) {

    data class Result(
        val ok: Boolean,
        /** 原始响应体，交给调用方用 `UpnpXml.pickTag` 取值。 */
        val xml: String,
        val status: Int,
        /** UPnP Fault 的 errorCode；非 Fault 时为 null。 */
        val fault: UpnpFault? = null,
        /** 网络层失败（连不上 / 超时）的原因。 */
        val error: String? = null,
    )

    /**
     * 发一个 SOAP 动作。
     *
     * [service] 必须是完整 serviceType（`urn:schemas-upnp-org:service:AVTransport:1`）：
     * SOAPACTION 头的格式是 `"<serviceType>#<action>"`，少一个字设备就回 500。
     */
    suspend fun call(
        controlUrl: String,
        service: String,
        action: String,
        argsXml: String = "",
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): Result = withContext(Dispatchers.IO) {
        val envelope = buildEnvelope(service, action, argsXml)
        val request = try {
            Request.Builder()
                .url(controlUrl)
                .header("Content-Type", "text/xml; charset=\"utf-8\"")
                .header("SOAPACTION", "\"$service#$action\"")
                .post(envelope.toRequestBody(XML_MEDIA_TYPE))
                .build()
        } catch (error: IllegalArgumentException) {
            // URL 拼不出来（手填地址写错）：这是调用方的问题，直接报清楚。
            return@withContext Result(false, "", 0, error = "设备地址不合法：${error.message}")
        }

        val scoped = client.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()

        try {
            scoped.newCall(request).execute().use { response ->
                val body = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
                if (!response.isSuccessful) {
                    val fault = UpnpXml.parseFault(body)
                    return@withContext Result(
                        ok = false,
                        xml = body,
                        status = response.code,
                        fault = fault,
                        // 有 Fault 就不填 error：那是设备在**正常应答**，
                        // 调用方要的是错误码，不是「HTTP 500」。
                        error = if (fault == null) "HTTP ${response.code}" else null,
                    )
                }
                Result(true, body, response.code)
            }
        } catch (error: IOException) {
            /*
             * 走到这里说明**连响应头都没拿到**：设备接受了请求、执行了动作，
             * 然后把连接掐掉。
             *
             * 家里那台电视就是这样：`GetTransportInfo` 这类查询规规矩矩回 XML，
             * 而 `Play` / `Stop` / `SetVolume` 一律掐连接，OkHttp 报
             * `unexpected end of stream on http://192.168.50.218:49152/...`。
             *
             * 这里**不猜**命令到底有没有生效——那要设备状态才能判断。
             * 判定交给调用方：`DlnaTarget` 里对这些「没有返回值」的动作走
             * `callFireAndForget`，`Play` 另外再用 `startedDespiteSilence()`
             * 回查一次状态。
             *
             * 桌面端不报这个错，是因为 `fetch` 在连接被掐时会先交出 `status`，
             * 读体失败被单独 catch 掉（`soap.ts:71-90`）。OkHttp 更严格，
             * 没有响应头就直接抛，所以这一层必须由调用方补上。
             */
            Result(false, "", 0, error = error.message ?: error.javaClass.simpleName)
        }
    }

    private fun buildEnvelope(service: String, action: String, argsXml: String): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" ")
        append("s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">")
        append("<s:Body><u:").append(action).append(" xmlns:u=\"").append(service).append("\">")
        append(argsXml)
        append("</u:").append(action).append("></s:Body></s:Envelope>")
    }

    companion object {
        private const val DEFAULT_TIMEOUT_MS = 8_000L
        private val XML_MEDIA_TYPE = "text/xml; charset=utf-8".toMediaType()

        /** 拼 `<InstanceID>` 参数；绝大多数设备只用 0。 */
        fun instanceArg(instanceId: Int = 0): String = "<InstanceID>$instanceId</InstanceID>"

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }
}

/**
 * 把 SOAP 结果翻成能看懂的异常。
 *
 * 分成两种，因为调用方的处理完全不同：
 * - **UPnP Fault**（有错误码）是设备在正常应答，说明 controlURL 是好的，不该重取描述；
 * - **网络层失败**才可能是设备重启后端口变了，值得重取一次。
 */
class UpnpException(
    message: String,
    /** 非 null 表示设备回了业务错误码。 */
    val fault: UpnpFault? = null,
    /** 非 null 表示网络层状态码（HTTP 4xx/5xx 但没 Fault）。 */
    val status: Int? = null,
) : IOException(message) {

    /** 这次失败值不值得重取设备描述。 */
    val isNetworkLevel: Boolean get() = fault == null && status == null
}
