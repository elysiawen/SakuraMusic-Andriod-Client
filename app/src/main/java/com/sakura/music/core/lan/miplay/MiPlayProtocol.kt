package com.sakura.music.core.lan.miplay

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 小米妙播 8899 控制通道的帧编解码。
 *
 * 帧头 9 字节：`'$'(0x24) | command:u16BE | sequence:u16BE | payloadLen:u32BE | payload`
 *
 * 握手完成后的业务帧，payload 会被 [MiPlayAuth] 包成 SafetyData 信封（前缀
 * `00 07 01 e0`）；本文件只管外层 `$` 帧，加密载荷当作不透明字节透传。
 */
object MiPlayProtocol {

    const val FRAME_MAGIC = 0x24
    const val FRAME_HEADER_LEN = 9

    /**
     * 载荷长度上界。
     *
     * **这不是可选的防御。** 读帧时先按头部里的长度判断「够不够一整帧」，
     * 而一次字节错位就能让读指针落到非帧边界，从错位数据里读出的长度很容易
     * 是 `0xFFFFFFFF` 量级；此后 `9 + len ≈ 4.29e9`，缓冲区永远不够长 →
     * 永久等待，同时缓冲区无界增长直到 OOM。
     *
     * 不需要恶意对端，普通半包加一次错位就够。
     */
    const val MAX_PAYLOAD = 4 * 1024 * 1024

    /* ---------------- 命令号 ---------------- */

    const val CMD_OPEN = 0x0000
    const val CMD_CLOSE = 0x0002
    const val CMD_PAUSE = 0x0004
    const val CMD_PAUSE_ACK = 0x0005
    const val CMD_RESUME = 0x0006
    const val CMD_RESUME_ACK = 0x0007
    const val CMD_SET_VOLUME = 0x000c
    const val CMD_SET_VOLUME_ACK = 0x000d
    const val CMD_GET_VOLUME = 0x000e
    const val CMD_GET_VOLUME_ACK = 0x000f
    const val CMD_SET_MEDIA_INFO = 0x0012
    const val CMD_SET_MEDIA_INFO_ACK = 0x0013
    const val CMD_GET_MEDIA_INFO = 0x0014
    const val CMD_GET_MEDIA_INFO_ACK = 0x0015
    const val CMD_HEARTBEAT = 0x001a
    const val CMD_HEARTBEAT_ACK = 0x001b
    const val CMD_GET_STATE = 0x001c
    const val CMD_GET_STATE_ACK = 0x001d
    const val CMD_GET_DEVICE_INFO = 0x001e
    const val CMD_GET_DEVICE_INFO_ACK = 0x001f
    const val CMD_NOTIFY = 0x0022
    const val CMD_LEGACY_CHALLENGE = 0x0028
    const val CMD_LEGACY_CHALLENGE_ACK = 0x0029
    const val CMD_GET_MIRROR_MODE = 0x0034
    const val CMD_GET_MIRROR_MODE_ACK = 0x0035
    const val CMD_NATIVE_VERSION = 0x0036
    const val CMD_NATIVE_VERSION_ACK = 0x0037
    const val CMD_SET_PLAY_SOURCE = 0x0040
    const val CMD_SET_PLAY_SOURCE_ACK = 0x0041
    const val CMD_SET_POSITION = 0x0056
    const val CMD_SET_POSITION_ACK = 0x0057
    const val CMD_SET_LOCAL_DEVICE_INFO = 0x0058
    const val CMD_SET_LOCAL_DEVICE_INFO_ACK = 0x0059
    const val CMD_SET_MIRROR_KEY = 0x006c

    /* Safety 握手命令号（0x14xx 域） */
    const val CMD_SAFETY_INFO = 0x1400
    const val CMD_SAFETY_INFO_ACK = 0x1401
    const val CMD_SAFETY_AUTH = 0x1402
    const val CMD_SAFETY_AUTH_ACK = 0x1403

    /** 音量上限。协议里音量是 0..100，超出的值设备不接受。 */
    const val VOLUME_CAP = 100

    /** 一帧。 */
    data class Frame(val command: Int, val sequence: Int, val payload: ByteArray) {
        // ByteArray 在 data class 里默认按引用比较，改成按内容——
        // 否则 `frame == other` 永远为 false，日志与断言都会骗人。
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Frame) return false
            return command == other.command &&
                sequence == other.sequence &&
                payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int =
            (command * 31 + sequence) * 31 + payload.contentHashCode()
    }

    /* ---------------- 帧读写 ---------------- */

    fun encode(frame: Frame): ByteArray {
        val out = ByteArray(FRAME_HEADER_LEN + frame.payload.size)
        out[0] = FRAME_MAGIC.toByte()
        writeU16(out, 1, frame.command)
        writeU16(out, 3, frame.sequence)
        writeU32(out, 5, frame.payload.size)
        frame.payload.copyInto(out, FRAME_HEADER_LEN)
        return out
    }

    /**
     * 从 [buffer] 的 [offset] 处解一帧。
     *
     * 返回 `null` 表示数据还不够（半包），调用方应保留缓冲继续等；
     * 抛 [MiPlayFrameException] 表示数据本身有问题（magic 不对、长度越界），
     * 调用方应丢字节重新同步。
     */
    fun decode(buffer: ByteArray, offset: Int = 0): Decoded? {
        if (buffer.size - offset < FRAME_HEADER_LEN) return null
        if (buffer[offset].toInt() and 0xff != FRAME_MAGIC) {
            throw MiPlayFrameException("bad magic")
        }
        val command = readU16(buffer, offset + 1)
        val sequence = readU16(buffer, offset + 3)
        val len = readU32(buffer, offset + 5)
        if (len < 0 || len > MAX_PAYLOAD) throw MiPlayFrameException("payload too large: $len")
        val total = FRAME_HEADER_LEN + len
        if (buffer.size - offset < total) return null
        val payload = buffer.copyOfRange(offset + FRAME_HEADER_LEN, offset + total)
        return Decoded(Frame(command, sequence, payload), total)
    }

    data class Decoded(val frame: Frame, val consumed: Int)

    /* ---------------- 载荷编码 ---------------- */

    fun textFrame(command: Int, sequence: Int, text: String): Frame =
        Frame(command, sequence, text.toByteArray(Charsets.UTF_8))

    fun emptyFrame(command: Int, sequence: Int): Frame = Frame(command, sequence, ByteArray(0))

    /**
     * `SET_VOLUME` 载荷：裸 4 字节 u32BE（0..100，越界截断）。
     *
     * 注意和 [decodeScalar] 的 5 字节标量**不是一回事**，两者不能混用：
     * 设置是裸 u32，ACK 是 `tag(0x00) + u32`。
     */
    fun encodeVolume(level: Int): ByteArray {
        val out = ByteArray(4)
        writeU32(out, 0, level.coerceIn(0, VOLUME_CAP))
        return out
    }

    /**
     * `GET_VOLUME_ACK` / `GET_STATE_ACK` / `GET_MIRROR_MODE_ACK` 的载荷：
     * 4 字节裸 u32，或 5 字节 `tag(0x00) + u32BE`。
     *
     * 三家参考实现完全一致：
     * - cozyting `frame.rs:63-73` 的 `decode_volume_ack`；
     * - MiPlayForWindows `MiPlayLegacyStatusScalarCodec.cs:6-33`
     *   （"zero tag followed by an unsigned 32-bit big-endian value"）；
     * - sound-share `protocol.rs:3363-3366` 的断言
     *   `encode_get_volume_ack(54) == [0,0,0,0,54]`。
     */
    fun decodeScalar(payload: ByteArray): Int? = when {
        payload.size == 4 -> readU32(payload, 0)
        payload.size == 5 && payload[0].toInt() == 0 -> readU32(payload, 1)
        else -> null
    }

    fun decodeVolumeAck(payload: ByteArray): Int? =
        decodeScalar(payload)?.coerceAtMost(255)

    /* ---------------- NOTIFY ---------------- */

    /** 设备主动推送的一条状态变化。 */
    data class Notify(val label: String, val value: Int?)

    /**
     * `NOTIFY(0x0022)` 载荷：`len:u8 | label | type:u8 | value`。
     *
     * 支持的 type：
     * - `0x03` = 1 字节整数，例 `state=2`、`first-audiopcm=1`；
     * - `0x07` = u32BE，例 `volume=55` → `06 'volume' 07 00 00 00 37`。
     *
     * `0x07` 是音量通知的格式，来自 sound-share 的实测断言
     * （`volume_notification(55) == 06766f6c756d650700000037`）。
     * 只认 `0x03` 的话音量通知会被解成「无值」——表现是「设备音量真的变了，
     * 但我们永远显示旧值」。
     */
    fun decodeNotify(payload: ByteArray): Notify? {
        if (payload.isEmpty()) return null
        val labelLen = payload[0].toInt() and 0xff
        if (labelLen == 0 || payload.size < labelLen + 1) return null
        val label = String(payload, 1, labelLen, Charsets.UTF_8)
        val typeIdx = 1 + labelLen
        if (typeIdx >= payload.size) return Notify(label, null)
        val type = payload[typeIdx].toInt() and 0xff
        val value = when {
            type == 0x03 && payload.size > typeIdx + 1 -> payload[typeIdx + 1].toInt() and 0xff
            type == 0x07 && payload.size >= typeIdx + 5 -> readU32(payload, typeIdx + 1)
            else -> null
        }
        return Notify(label, value)
    }

    /* ---------------- KV TLV（GetDeviceInfo 应答） ---------------- */

    /**
     * 解 `GET_DEVICE_INFO_ACK` 的 KV TLV：
     * `{ keyLen:u8 | key | type:u8 | value }*`
     *
     * type `0x0c` = `len:u16BE + UTF-8`；type `0x03` = 1 字节整数；
     * 遇未知类型立即停止（后面的字段解不出来，硬解只会得到乱码）。
     */
    fun decodeKv(payload: ByteArray): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var i = 0
        // 部分应答前面带 3 字节前缀 `00 | totalLen:u16BE`（totalLen = 整体 - 3）。
        // 跳过它不影响解析：下面本来就是按 TLV 逐段扫。
        if (payload.size >= 3 && payload[0].toInt() == 0) {
            val totalLen = readU16(payload, 1)
            if (totalLen + 3 == payload.size) i = 3
        }

        while (i < payload.size) {
            val keyLen = payload[i].toInt() and 0xff
            if (keyLen == 0 || i + 1 + keyLen + 1 > payload.size) break
            i += 1
            val key = String(payload, i, keyLen, Charsets.UTF_8)
            i += keyLen
            val type = payload[i].toInt() and 0xff
            i += 1
            val value: String
            if (type == 0x03) {
                if (i >= payload.size) break
                value = (payload[i].toInt() and 0xff).toString()
                i += 1
            } else if (type == 0x0c) {
                if (i + 2 > payload.size) break
                val n = readU16(payload, i)
                i += 2
                if (i + n > payload.size) break
                value = String(payload, i, n, Charsets.UTF_8)
                i += n
            } else {
                break
            }
            out[key] = value
        }
        return out
    }

    /* ---------------- 字节工具 ---------------- */

    private fun readU16(buf: ByteArray, at: Int): Int =
        ((buf[at].toInt() and 0xff) shl 8) or (buf[at + 1].toInt() and 0xff)

    /**
     * 读 u32。
     *
     * 用 `Long` 中转而不是直接 `Int`：载荷长度可能是 `0xFFFFFFFF` 量级，
     * 用 Int 读出来是 -1，和「长度 1」在比较时容易混淆。这里返回 Long，
     * 由调用方显式判上界。
     */
    private fun readU32(buf: ByteArray, at: Int): Int {
        val v = ((buf[at].toLong() and 0xff) shl 24) or
            ((buf[at + 1].toLong() and 0xff) shl 16) or
            ((buf[at + 2].toLong() and 0xff) shl 8) or
            (buf[at + 3].toLong() and 0xff)
        // 超过 Int.MAX_VALUE 的一律当成非法长度（MAX_PAYLOAD 只有 4MB）。
        return if (v > Int.MAX_VALUE) -1 else v.toInt()
    }

    private fun writeU16(buf: ByteArray, at: Int, value: Int) {
        buf[at] = ((value ushr 8) and 0xff).toByte()
        buf[at + 1] = (value and 0xff).toByte()
    }

    private fun writeU32(buf: ByteArray, at: Int, value: Int) {
        buf[at] = ((value ushr 24) and 0xff).toByte()
        buf[at + 1] = ((value ushr 16) and 0xff).toByte()
        buf[at + 2] = ((value ushr 8) and 0xff).toByte()
        buf[at + 3] = (value and 0xff).toByte()
    }

    /** u64 大端（心跳载荷、SET_POSITION 用）。 */
    fun encodeU64(value: Long): ByteArray {
        val out = ByteArray(8)
        for (i in 0 until 8) {
            out[i] = ((value ushr ((7 - i) * 8)) and 0xff).toByte()
        }
        return out
    }

    /** 大端字节缓冲（给 CRC / AES 之类的工具用）。 */
    fun wrap(bytes: ByteArray): ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
}

/** 帧层的数据错误：调用方应丢字节重新同步，而不是当成半包继续等。 */
class MiPlayFrameException(message: String) : Exception(message)
