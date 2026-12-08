package com.sakura.music.core.lan

/**
 * DIDL-Lite 元数据构建。
 *
 * 这是「电视上显示什么」的全部来源：不塞 DIDL 就只有音频在响，屏幕上是一片空白。
 * 实测那台 Redmi 电视在只给 `<dc:title>` 时能放，但没有封面、没有专辑、没有时长。
 *
 * 三个实测得出的关键约束：
 *
 * 1. **`albumArtURI` 用 http，不用 https**：老式 DLNA 设备经常只支持 http；
 * 2. **网易云封面必须加 `?param=300y300`**：原图 232 KB，压完 9.8 KB。
 *    设备对封面体积 / 尺寸常有隐含上限，大图在部分设备上会不显示；
 * 3. **`protocolInfo` 的 MIME 必须与真实容器一致**：传 `audio/x-flac` 而不是
 *    `audio/flac`，后者在实测设备上被直接拒绝。
 */
object Didl {

    /**
     * 处理封面地址。
     *
     * - 网易云（`music.126.net`）：追加 `?param=300y300` 让它返回缩略图；
     * - 统一把 `https://` 降级成 `http://`：老式渲染器只认 http，而两个图床都支持两种协议。
     *
     * **幂等**：调用链上会归一化两次（投送前一次、拼 DIDL 时一次），不做幂等判断
     * 最终地址会变成 `...jpg?param=300y300&param=300y300`，部分路径返回原图或 400。
     */
    fun normalizeCover(url: String?): String? {
        val out = url?.trim().orEmpty()
        if (out.isEmpty()) return null

        var result = out
        if (Regex("music\\.126\\.net", RegexOption.IGNORE_CASE).containsMatchIn(result) &&
            !Regex("[?&]param=", RegexOption.IGNORE_CASE).containsMatchIn(result)
        ) {
            result += (if (result.contains('?')) "&" else "?") + "param=300y300"
        }
        return result.replaceFirst(Regex("^https://", RegexOption.IGNORE_CASE), "http://")
    }

    /** 毫秒转 DLNA 的 `H:MM:SS.000`。注意小时位不补零。 */
    fun formatDuration(durationMs: Long): String {
        val total = maxOf(0L, durationMs / 1000)
        val hours = total / 3600
        val minutes = (total / 60) % 60
        val seconds = total % 60
        return "$hours:${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}.000"
    }

    /** 拼 DIDL-Lite。`res@protocolInfo` 的格式固定为 `http-get:*:<mime>:*`。 */
    fun build(track: LanTrackInput, url: String, mime: String): String {
        val cover = normalizeCover(track.cover)
        val duration = formatDuration(track.durationMs)

        return buildString {
            append("<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" ")
            append("xmlns:dc=\"http://purl.org/dc/elements/1.1/\" ")
            append("xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" ")
            append("xmlns:dlna=\"urn:schemas-dlna-org:metadata-1-0/\">")
            append("<item id=\"").append(UpnpXml.escape(track.key)).append("\" parentID=\"0\" restricted=\"1\">")
            append("<dc:title>").append(UpnpXml.escape(track.title)).append("</dc:title>")
            append("<dc:creator>").append(UpnpXml.escape(track.artist)).append("</dc:creator>")
            append("<upnp:artist>").append(UpnpXml.escape(track.artist)).append("</upnp:artist>")
            append("<upnp:album>").append(UpnpXml.escape(track.album)).append("</upnp:album>")
            if (cover != null) {
                append("<upnp:albumArtURI dlna:profileID=\"JPEG_TN\">")
                append(UpnpXml.escape(cover))
                append("</upnp:albumArtURI>")
            }
            append("<upnp:class>object.item.audioItem.musicTrack</upnp:class>")
            append("<res protocolInfo=\"http-get:*:").append(mime).append(":*\"")
            append(" duration=\"").append(duration).append("\">")
            append(UpnpXml.escape(url))
            append("</res></item></DIDL-Lite>")
        }
    }

    /**
     * 从设备回读的 DIDL 里抠出标题 / 歌手 / 专辑。
     *
     * 转义链要当心：DIDL 里 `It&apos;s` → SOAP 响应体 `It&amp;apos;s`
     * → `pickTag` 的 unescape 做一次 → `It&apos;s` → 这里必须再解一次，
     * 否则界面显示 `It&apos;s`（英文歌名带单引号极常见，一眼就能看到）。
     */
    fun parse(metadata: String): Triple<String, String, String>? {
        val title = UpnpXml.pickTag(metadata, "title") ?: return null
        val artist = UpnpXml.pickTag(metadata, "artist").orEmpty()
        val album = UpnpXml.pickTag(metadata, "album").orEmpty()
        return Triple(UpnpXml.unescape(title), UpnpXml.unescape(artist), UpnpXml.unescape(album))
    }
}
