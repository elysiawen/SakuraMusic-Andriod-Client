package com.sakura.music.core.lan

/**
 * 音频容器嗅探。
 *
 * **为什么必须有这个文件**：实测两个平台的 CDN 会把无损流标错 —— 网易云返回 FLAC
 * 却写 `Content-Type: audio/mpeg`，QQ 音乐写 `audio/x-ogg`。DLNA 渲染器严格按
 * `protocolInfo` 里的 MIME 选解码器，标成 MP3 就按 MP3 解，解不出来直接停止播放
 * （实测那台 Redmi 电视：`state=STOPPED, duration=00:00:00`，一声不响）。
 *
 * 所以投送路径上**一律不信上游的 Content-Type**，按文件头重写。
 */
data class AudioFormat(val mime: String, val ext: String)

object LanMime {

    val MP3 = AudioFormat("audio/mpeg", "mp3")

    /**
     * 注意 `audio/x-flac` 而不是 `audio/flac`。
     *
     * 实测那台电视的 `GetProtocolInfo` 只列了 `http-get:*:audio/x-flac:*`，
     * 传 `audio/flac` 它会直接拒绝（虽然两者语义相同）。`x-` 前缀是事实标准，
     * 宁可跟设备走。
     */
    val FLAC = AudioFormat("audio/x-flac", "flac")
    val M4A = AudioFormat("audio/mp4", "m4a")
    val OGG = AudioFormat("audio/ogg", "ogg")
    val WAV = AudioFormat("audio/wav", "wav")

    /** 需要读多少字节才够判断。16 字节够看魔数，但 FLAC-over-ID3 要往后找。 */
    const val SNIFF_BYTES = 64

    private fun ascii(head: ByteArray, start: Int, length: Int): String {
        if (start + length > head.size) return ""
        return String(head, start, length, Charsets.ISO_8859_1)
    }

    /**
     * 按文件头判断容器。认不出返回 null —— 调用方应退回「按地址后缀猜」，
     * 而不是瞎猜一个（猜错比不猜更糟：渲染器会用一个错的解码器去解）。
     */
    fun sniff(head: ByteArray): AudioFormat? {
        if (head.size < 4) return null

        if (ascii(head, 0, 4) == "fLaC") return FLAC

        /*
         * 少数 FLAC 前面挂了 ID3 标签。要确认 `fLaC` 后面跟着合法的 metadata block 头，
         * 否则会把 MP3 的 ID3 标签里恰好出现的 "fLaC" 文本误认成无损。
         *
         * **`flacAt + 5 <= size` 不能省**：`head` 只有 SNIFF_BYTES 字节，`fLaC`
         * 落在末尾附近时下标越界，检查形同虚设，MP3 会被标成 FLAC，
         * 设备用 FLAC 解码器去解 MP3，静默停止播放。
         */
        val flacAt = indexOf(head, "fLaC".toByteArray(Charsets.ISO_8859_1))
        if (flacAt > 0 && flacAt + 5 <= head.size && (head[flacAt + 4].toInt() and 0x7f) <= 6) {
            return FLAC
        }

        if (ascii(head, 0, 4) == "OggS") return OGG
        if (ascii(head, 0, 4) == "RIFF" && ascii(head, 8, 4) == "WAVE") return WAV

        // MP4 / M4A：第 4~8 字节是 ftyp。
        if (ascii(head, 4, 4) == "ftyp") return M4A

        // ID3 标签开头的基本都是 MP3（少数是挂了 ID3 的 FLAC，上面已排除）。
        if (ascii(head, 0, 3) == "ID3") return MP3

        // 裸 MPEG 帧同步：0xFF 后三位为 1（0xE0 掩码）。常见 0xFFFB / 0xFFF3 / 0xFFF2。
        if (head.size >= 2) {
            val b0 = head[0].toInt() and 0xff
            val b1 = head[1].toInt() and 0xff
            if (b0 == 0xff && (b1 and 0xe0) == 0xe0) return MP3
        }

        return null
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    /**
     * 按地址后缀猜容器。猜不出返回 null。
     *
     * 只在嗅探失败时兜底用。CDN 地址常常带查询串甚至重定向参数，
     * 所以先剥掉 query 和 fragment 再看扩展名。
     */
    fun guessFromUrl(url: String): AudioFormat? {
        val path = url.substringBefore('#').substringBefore('?').lowercase()
        return when {
            path.endsWith(".flac") -> FLAC
            path.endsWith(".m4a") || path.endsWith(".mp4") -> M4A
            path.endsWith(".aac") -> AudioFormat("audio/aac", "aac")
            path.endsWith(".ogg") || path.endsWith(".opus") -> OGG
            path.endsWith(".wav") -> WAV
            path.endsWith(".mp3") -> MP3
            else -> null
        }
    }

    /**
     * 判断 Sink 列表里是否支持某个 MIME。格式是 `http-get:*:audio/x-flac:*`。
     *
     * 没拿到列表时返回 true：拿不到协议表就别拦着，让它试——拦错比放过去更糟。
     */
    fun sinkSupports(protocols: List<String>, mime: String): Boolean {
        if (protocols.isEmpty()) return true
        val target = mime.lowercase()
        return protocols.any { it.lowercase().contains(":$target:") }
    }
}
