package com.sakura.music.core.lan.miplay

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 小米妙播 8899 控制通道的认证 + SafetyData 加密。
 *
 * 这是**独立于媒体流加密**的命令通道加密层：安全握手完成后，所有业务帧
 * （`SET_LOCAL_DEVICE_INFO`、`SET_MIRROR_KEY`、`OPEN`、`HEARTBEAT`…）
 * 都要走这个信封。
 *
 * 与媒体那三个 key（`SET_MIRROR_KEY` 发的 `authKey`/`streamKey`/`streamIV`）
 * 是两套体系，不要混。
 */
object MiPlayAuth {

    /** 加密帧载荷前缀——电视据此判断 payload 是安全信封还是明文。 */
    val SAFETY_ENVELOPE_PREFIX = byteArrayOf(0x00, 0x07, 0x01, 0xe0.toByte())

    /** 信封里 OPack value 类型 = 30。 */
    const val OPACK_VALUE_TYPE = 30

    /**
     * Safety 握手 offer 能力 JSON（和参考实现严格对齐）。
     *
     * 四个字段分别声明：认证密钥类型、认证算法类型、完整性类型、AES key/IV 类型。
     * 改动任何一个都要同步改设备侧期望，否则 `SAFETY_INFO_ACK` 里的
     * `authAlgorithmTypes` 会和我们算 HMAC 用的算法对不上，互验必然失败。
     */
    const val SAFETY_INFO_OFFER =
        """{"authKeyTypes":"1","authAlgorithmTypes":"7","integrityTypes":"1","aesKeyTypes":"1","aesIvTypes":"3"}"""

    /** Safety 握手用的版本串（不带结尾 NUL，由调用方拼）。 */
    const val SAFETY_NATIVE_VERSION = "3.1.6030516"

    /**
     * Legacy 阶段的协议版本（带结尾 NUL）。
     *
     * **和 Safety 版本是两套不同的字符串，不能混用**：
     * - legacy 明文阶段用 `1.0.1123012\0`（本常量）；
     * - Safety 握手用 `3.1.6030516`。
     *
     * 用 Safety 版本去应答 legacy 的 `0x0036`，设备能容忍（紧接着就走 Safety
     * 协商），但**只读查询只发 legacy 三帧**，设备不会往下走，版本不对就不回
     * `0x001f`——表现就是「发现阶段查不到名字」。
     */
    const val LEGACY_NATIVE_VERSION = "1.0.1123012\u0000"

    /* ---------------- Legacy 认证（数字挑战 + HMAC-SHA1） ---------------- */

    /** Legacy HMAC 种子——两端都硬编码为字符串 `0.0.0.0`。 */
    private const val NATIVE_HMAC_SEED = "0.0.0.0"

    private fun legacyKey(): ByteArray =
        md5Hex(NATIVE_HMAC_SEED.toByteArray(Charsets.US_ASCII)).toByteArray(Charsets.US_ASCII)

    /** `0x0028` 载荷是不是合法的数字挑战（12~17 位纯 ASCII 数字）。 */
    fun isValidLegacyChallenge(payload: ByteArray): Boolean {
        if (payload.size < 12 || payload.size > 17) return false
        return payload.all { val b = it.toInt() and 0xff; b in 0x30..0x39 }
    }

    /**
     * 算 Legacy 应答：`lowercase_hex(HMAC-SHA1(key, challenge))`，
     * 结果是 40 字节十六进制**文本**（不是 20 字节裸摘要）。
     */
    fun legacyChallengeResponse(challenge: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(legacyKey(), "HmacSHA1"))
        return toHex(mac.doFinal(challenge)).toByteArray(Charsets.US_ASCII)
    }

    /* ---------------- authKey 派生 ---------------- */

    /**
     * 从连接四元组派生 8899 命令通道 authKey（32 个 hex 字符）。
     *
     * ```
     * concat = receiverIp + receiverPort + senderIp + senderPort
     * mapped = 每个 '0'-'9' 换成 'a'-'j'（c - '0' + 'a'）
     * authKey = lowercase_hex(MD5(mapped))
     * ```
     *
     * 这个 key 既用于 Safety 握手的 HMAC，也是之后 AES 信封的 key
     * （[DirectionalCipher] 取它的前 16 个 ASCII 字节当 AES-128 key）。
     *
     * **四元组的顺序和方向必须和设备的认知一致**：receiver 是电视，
     * sender 是本机。写反了握手会静默失败（设备不报错，只是不回 ACK）。
     */
    fun deriveAuthKey(
        receiverIp: String,
        receiverPort: Int,
        senderIp: String,
        senderPort: Int,
    ): String {
        val concat = "$receiverIp$receiverPort$senderIp$senderPort"
        val mapped = buildString(concat.length) {
            for (c in concat) {
                append(if (c in '0'..'9') ('a' + (c - '0')) else c)
            }
        }
        return md5Hex(mapped.toByteArray(Charsets.UTF_8))
    }

    /* ---------------- Integrity CRC-32 ---------------- */

    /**
     * 多项式 `0x04C11DB7` 的表，但**每个表项都做过字节翻转**。
     *
     * 参考实现是 Python：
     * `int.from_bytes(crc.to_bytes(4, "big"), "little")`
     * —— 把 4 字节按大端写出、再按小端读回，等价于翻转字节顺序。
     * 直接照搬标准 CRC-32 表会得到完全不同的值，信封的 integrity
     * 校验必然失败。
     */
    private val INTEGRITY_TABLE: IntArray by lazy {
        val table = IntArray(256)
        for (i in 0 until 256) {
            var crc = i shl 24
            for (j in 0 until 8) {
                crc = if (crc and 0x80000000.toInt() != 0) {
                    (crc shl 1) xor 0x04c11db7
                } else {
                    crc shl 1
                }
            }
            table[i] = ((crc and 0xff) shl 24) or
                ((crc and 0xff00) shl 8) or
                ((crc and 0xff0000) ushr 8) or
                ((crc and 0xff000000.toInt()) ushr 24)
        }
        table
    }

    fun computeIntegrity(data: ByteArray): Int {
        var acc = 0xffffffff.toInt()
        for (b in data) {
            acc = INTEGRITY_TABLE[(acc and 0xff) xor (b.toInt() and 0xff)] xor ((acc ushr 8) and 0xffffff)
        }
        return acc
    }

    /* ---------------- OPack ---------------- */

    /**
     * `0x1400/0x1401/0x1402/0x1403` 的载荷封装：
     * `tagLen:u8 | tag | type:u8 | dataLen:u32BE | data`
     */
    fun opackWrap(tag: String, data: ByteArray): ByteArray {
        val tagBytes = tag.toByteArray(Charsets.US_ASCII)
        val out = ByteArray(1 + tagBytes.size + 1 + 4 + data.size)
        var i = 0
        out[i++] = tagBytes.size.toByte()
        tagBytes.copyInto(out, i)
        i += tagBytes.size
        out[i++] = OPACK_VALUE_TYPE.toByte()
        writeU32(out, i, data.size)
        i += 4
        data.copyInto(out, i)
        return out
    }

    data class OPack(val tag: String, val type: Int, val data: ByteArray) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is OPack) return false
            return tag == other.tag && type == other.type && data.contentEquals(other.data)
        }

        override fun hashCode(): Int = (tag.hashCode() * 31 + type) * 31 + data.contentHashCode()
    }

    fun opackUnwrap(body: ByteArray): OPack {
        val tagLen = body[0].toInt() and 0xff
        val tag = String(body, 1, tagLen, Charsets.UTF_8)
        val type = body[1 + tagLen].toInt() and 0xff
        val dataLen = readU32(body, 2 + tagLen)
        val data = body.copyOfRange(6 + tagLen, 6 + tagLen + dataLen)
        return OPack(tag, type, data)
    }

    /* ---------------- SafetyData AES-128-CBC 信封 ---------------- */

    /**
     * 一个方向的 CBC 链（发、收各一个，IV 互不影响）。
     *
     * 信封结构：`00 07 01 e0 | pad(1B) | integrity(u32BE) | ciphertext`
     *
     * - `pad = 16 - (len % 16)`，明文末尾补 `pad` 个 0（**不是** PKCS#5 的
     *   「补 pad 个 pad 值」——补 0，且 pad 值可以是 16）；
     * - IV 在加密前 = 上一次密文末 16 字节，加密后更新为本密文末 16 字节。
     *
     * 这是自己维护的 CBC 链，不是 JCE 的流式 Cipher：每次 `doFinal` 都要
     * 显式指定 IV，所以必须把 IV 存在字段里手工推进。
     */
    class DirectionalCipher(keyHexOrBytes: ByteArray, ivHexOrBytes: ByteArray? = null) {

        // key 是 32 个 hex 字符的 ASCII，取前 16 字节就是 AES-128 key
        private val key = keyHexOrBytes.copyOfRange(0, 16)
        private var iv = ivHexOrBytes?.copyOfRange(0, 16) ?: key.copyOf()

        fun seal(plaintext: ByteArray): ByteArray {
            val pad = 16 - (plaintext.size and 0x0f)
            val padded = ByteArray(plaintext.size + pad)
            plaintext.copyInto(padded)

            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            val ct = cipher.doFinal(padded)
            // 推进 IV 链
            iv = ct.copyOfRange(ct.size - 16, ct.size)

            val env = ByteArray(SAFETY_ENVELOPE_PREFIX.size + 1 + 4 + ct.size)
            var i = 0
            SAFETY_ENVELOPE_PREFIX.copyInto(env, i)
            i += SAFETY_ENVELOPE_PREFIX.size
            env[i++] = pad.toByte()
            writeU32(env, i, computeIntegrity(ct))
            i += 4
            ct.copyInto(env, i)
            return env
        }

        fun open(body: ByteArray): ByteArray {
            if (body.size < 25) throw MiPlayAuthException("envelope too short: ${body.size}")
            for (i in SAFETY_ENVELOPE_PREFIX.indices) {
                if (body[i] != SAFETY_ENVELOPE_PREFIX[i]) {
                    throw MiPlayAuthException("bad SafetyData envelope prefix")
                }
            }
            val pad = body[4].toInt() and 0xff
            val integrity = readU32(body, 5)
            val ct = body.copyOfRange(9, body.size)
            if (integrity != computeIntegrity(ct)) {
                throw MiPlayAuthException("SafetyData integrity mismatch")
            }
            // 解密用的 IV 是「上一次」的，即当前的 this.iv
            val decipher = Cipher.getInstance("AES/CBC/NoPadding")
            decipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            val plain = decipher.doFinal(ct)
            // 推进 IV 链
            iv = ct.copyOfRange(ct.size - 16, ct.size)

            if (pad == 0 || pad > 16 || pad > plain.size) {
                throw MiPlayAuthException("bad pad: $pad")
            }
            return plain.copyOfRange(0, plain.size - pad)
        }
    }

    fun isSafetyEnvelope(payload: ByteArray): Boolean {
        if (payload.size < SAFETY_ENVELOPE_PREFIX.size) return false
        return SAFETY_ENVELOPE_PREFIX.indices.all { payload[it] == SAFETY_ENVELOPE_PREFIX[it] }
    }

    /* ---------------- HMAC 认证算法选择 ---------------- */

    /**
     * `authAlgorithmType` → HMAC 变体。
     *
     * `1` = MD5、`2` = SHA1、其它（含默认 `4`）= SHA256。
     * 设备在 `SAFETY_INFO_ACK` 里回哪个，就用哪个算——写死 SHA256 在
     * 只支持 SHA1 的老固件上会直接互验失败。
     */
    fun hmacAuth(authKeyHex: String, message: ByteArray, alg: Int): String {
        val algorithm = when (alg) {
            1 -> "HmacMD5"
            2 -> "HmacSHA1"
            else -> "HmacSHA256"
        }
        val mac = Mac.getInstance(algorithm)
        mac.init(SecretKeySpec(authKeyHex.toByteArray(Charsets.US_ASCII), algorithm))
        return toHex(mac.doFinal(message))
    }

    /**
     * 生成 authMsg nonce：`MD5(current_microseconds).hex()`。
     *
     * 用微秒而不是毫秒：设备侧会对「同一个 nonce 重复出现」做拒绝，
     * 毫秒精度在两台设备几乎同时握手时会撞。
     */
    fun newAuthMsg(): String {
        val nowUs = System.currentTimeMillis() * 1000L
        return md5Hex(nowUs.toString().toByteArray(Charsets.US_ASCII))
    }

    /* ---------------- 字节工具 ---------------- */

    fun md5Hex(bytes: ByteArray): String =
        toHex(MessageDigest.getInstance("MD5").digest(bytes))

    fun toHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xff
            chars[i * 2] = digits[v ushr 4]
            chars[i * 2 + 1] = digits[v and 0x0f]
        }
        return String(chars)
    }

    /** 生成 16 字节随机数的 hex（媒体密钥用）。 */
    /**
     * 生成 16 个 ASCII 字节的随机串（媒体通道的 `authKey`/`streamKey`/`streamIV`）。
     *
     * **必须是 16 个字符，不是 16 字节的 hex（32 字符）。**
     *
     * `SET_MIRROR_KEY` 里这三个值会原样进 JSON 字符串，接收端按 ASCII 字节数
     * 校验：实测 SoundFlow 收到 32 字符的 hex 时直接报
     * `RTSP auth key must contain exactly 16 ASCII bytes` 并断开，
     * 表现就是「控制通道握手全过、OPEN 之后设备不回连」。
     *
     * 用 hex 字母表（`0-9a-f`）而不是任意可打印字符：这几个值最终要进
     * RTSP 的 header 和 JSON，全 hex 免去转义，也和小米原厂实现一致。
     */
    fun randomHex16(): String {
        val bytes = ByteArray(16)
        java.security.SecureRandom().nextBytes(bytes)
        val alphabet = "0123456789abcdef"
        return buildString(16) {
            for (b in bytes) append(alphabet[(b.toInt() and 0xff) % 16])
        }
    }

    /**
     * 读 4 字节大端无符号整数，按 `Int` 的位模式返回。
     *
     * **不能用 `if (v > Int.MAX_VALUE) -1 else v.toInt()` 那种写法。**
     * CRC-32 的最高位有一半概率是 1（`0xdfe30529` 就是），那种写法会把它
     * 一律压成 `-1`，于是 `integrity != computeIntegrity(ct)` 恒成立，
     * 每一帧都被判成 `SafetyData integrity mismatch` 丢弃——表现就是
     * 「能搜到设备、点了投放却没反应」。
     *
     * Kotlin 的 `Int` 本来就是 32 位、按位比较即可：`0xdfe30529` 存成负数
     * 完全没关系，只要写回时用 `ushr` 就不会丢位。
     */
    private fun readU32(buf: ByteArray, at: Int): Int =
        ((buf[at].toInt() and 0xff) shl 24) or
            ((buf[at + 1].toInt() and 0xff) shl 16) or
            ((buf[at + 2].toInt() and 0xff) shl 8) or
            (buf[at + 3].toInt() and 0xff)

    private fun writeU32(buf: ByteArray, at: Int, value: Int) {
        buf[at] = ((value ushr 24) and 0xff).toByte()
        buf[at + 1] = ((value ushr 16) and 0xff).toByte()
        buf[at + 2] = ((value ushr 8) and 0xff).toByte()
        buf[at + 3] = (value and 0xff).toByte()
    }
}

/** 认证层失败：握手被拒、信封校验不过、互验不匹配。 */
class MiPlayAuthException(message: String) : Exception(message)
