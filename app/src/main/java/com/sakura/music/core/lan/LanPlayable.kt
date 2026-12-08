package com.sakura.music.core.lan

import com.sakura.music.data.model.Platform
import com.sakura.music.data.model.PlayResolveResult
import com.sakura.music.data.model.Quality
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 投送编排：从网关拿地址，把 **CDN 直链**交给渲染器。
 *
 * 为什么不用网关代理：生产服务器带宽很小，而音频经代理走一遍等于把每首歌都从服务器
 * 上行一次。实测两个平台的 CDN **都不校验 Referer、也不绑定请求 IP**，所以把
 * `direct.url` 原样交给渲染器即可——服务器只发几百字节 JSON，音频由渲染器自己去
 * CDN 拉，服务器上行音频流量为零。
 *
 * 代价与前提：
 * - 渲染器必须能直接访问公网 CDN（能上网的电视 / 音箱都行）；
 * - CDN 地址有时效（实测 5 分钟内有效），所以**每次投送都重新 resolve**，不缓存。
 */
class LanPlayable(
    /**
     * 解析入口。由容器注入 `SakuraApi::resolvePlay` 的包装——这样本类不直接依赖
     * 网关地址与 Cookie 策略，测试时也能换成假数据。
     */
    private val resolve: suspend (
        platform: Platform,
        id: String,
        quality: Quality,
        vip: Boolean?,
    ) -> PlayResolveResult,
    /**
     * 音频 client：**不带会话 Cookie**。嗅探请求会打到平台 CDN 上，
     * 把 Sakura 的登录态带过去是不合适的。
     */
    private val client: OkHttpClient,
    /** 网关地址，用来把 `PlayResolveResult.url` 的相对路径拼成绝对地址。 */
    private val baseUrl: () -> String,
) {

    /**
     * 解析出一首曲子真正可播放的地址。
     *
     * 两个协议共用：先问网关要地址，优先用 CDN 直连（服务器零带宽），再嗅探真实容器。
     * 协议之间的区别只在「怎么把地址交给设备」。
     */
    suspend fun resolve(track: LanTrackInput, quality: Quality): Result<LanResolved> {
        val platform = Platform.fromId(track.platform)
        if (!platform.isKnown) return Result.failure(IllegalStateException("认不出的平台：${track.platform}"))

        val response = try {
            resolve(platform, track.id, quality, track.vip)
        } catch (error: Exception) {
            return Result.failure(IllegalStateException("解析失败：${error.message}", error))
        }

        val directUrl = response.direct?.url?.takeIf { it.isNotBlank() }
        val proxyUrl = response.url.takeIf { it.isNotBlank() }?.let(::absolute)

        /*
         * 选路：直连优先（服务器零带宽），拿不到直连才退回代理。
         *
         * 「只能直连」的地址（借别人会员解析出来的绝对 CDN 直链）没有代理那条退路：
         * 网关代理认不了它，退回去就是一次不带防盗链头的裸请求，必然被挡。
         */
        val (url, route, headers) = when {
            directUrl != null -> Triple(directUrl, LanRoute.Direct, response.direct?.headers.orEmpty())
            proxyUrl != null -> Triple(proxyUrl, LanRoute.Proxy, emptyMap())
            else -> return Result.failure(IllegalStateException("上游没有返回可用播放地址"))
        }

        // 嗅探真实容器。直连时带上游要求的头（有些 CDN 对嗅探请求也挑剔）。
        val sniffed = if (route == LanRoute.Direct) sniff(url, headers) else null
        /*
         * 嗅探失败时**按地址后缀猜，最后才退回 mp3**。
         *
         * 一律当 MP3 的后果比「不猜」更糟：`mimeSupported` 会因此判定「支持」，
         * 用户看不到任何提示，只是没声音。触发嗅探失败的场景不少：CDN 忽略 Range
         * 后回非 200、代理 302 到需要 cookie 的地址、超时。
         */
        val format = sniffed ?: LanMime.guessFromUrl(url) ?: LanMime.MP3

        return Result.success(
            LanResolved(url = url, route = route, mime = format.mime, headers = headers),
        )
    }

    /** 把网关返回的相对路径拼成绝对地址（代理兜底时用）。 */
    private fun absolute(path: String): String {
        if (path.startsWith("http://") || path.startsWith("https://")) return path
        val base = baseUrl().trim().trimEnd('/')
        return base + if (path.startsWith("/")) path else "/$path"
    }

    /**
     * 读文件头判断真实容器。
     *
     * 这一步不能省：实测网易云的无损流 CDN 回 `Content-Type: audio/mpeg` 但内容是 FLAC，
     * 直接信它就等于告诉渲染器「这是 MP3」——渲染器按 MP3 解，解不出来就静默停止。
     */
    private suspend fun sniff(url: String, headers: Map<String, String>): AudioFormat? =
        withContext(Dispatchers.IO) {
            try {
                val builder = Request.Builder()
                    .url(url)
                    // 只要前 64 字节。
                    .header("Range", "bytes=0-${LanMime.SNIFF_BYTES - 1}")
                headers.forEach { (key, value) -> builder.header(key, value) }

                val scoped = client.newBuilder()
                    .callTimeout(SNIFF_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .build()

                scoped.newCall(builder.build()).execute().use { response ->
                    if (!response.isSuccessful && response.code != 206) return@withContext null
                    /*
                     * **只读前 SNIFF_BYTES 字节。**
                     *
                     * 不能直接 `bytes()`：CDN 或网关代理忽略 `Range` 时会回 200 全量内容，
                     * `bytes()` 就把整首歌读进内存了——无损 FLAC 50~100 MB，而每次投送
                     * 都会走一次。后果是内存尖峰 + 完整下载一遍音频，「直连零带宽」的
                     * 设计前提被破坏。
                     */
                    val stream = response.body?.byteStream() ?: return@withContext null
                    val head = ByteArray(LanMime.SNIFF_BYTES)
                    var total = 0
                    while (total < head.size) {
                        val read = stream.read(head, total, head.size - total)
                        if (read <= 0) break
                        total += read
                    }
                    if (total == 0) return@withContext null
                    LanMime.sniff(head.copyOf(total))
                }
            } catch (_: Exception) {
                null
            }
        }

    private companion object {
        /** 嗅探只读 64 字节，10 秒足够；再久就是 CDN 那边不通了。 */
        const val SNIFF_TIMEOUT_MS = 10_000L
    }
}
