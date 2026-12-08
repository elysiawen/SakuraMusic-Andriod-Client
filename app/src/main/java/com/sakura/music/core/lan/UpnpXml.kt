package com.sakura.music.core.lan

/**
 * DLNA / UPnP 用到的 XML 处理。
 *
 * 注意这是两件不同的事，别混用：
 * 1. **转义 / 反转义** —— 拼 SOAP 请求、解析 SOAP 响应时用，只处理实体，不碰结构；
 * 2. **取值** —— 从响应里抠标签内容。UPnP 响应结构极浅（Envelope > Body > Action >
 *    平铺参数），用正则比引 DOM 解析器划算，也不会因为命名空间前缀不同而崩——
 *    设备之间的前缀（`u:` / `m:` / 无前缀）根本不统一。
 */
object UpnpXml {

    /** XML 文本转义。单引号必须处理：属性值可能用单引号包裹。 */
    fun escape(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    /**
     * 反转义。`&amp;` 必须最后处理，否则 `&amp;lt;` 会被二次还原成 `<`。
     *
     * 数字实体要做范围检查：`String.fromCodePoint(1114112)` 抛异常，而异常会从
     * `pickTag` 一路冒到调用方——设备描述解析失败会让整台设备从列表消失，
     * 状态读取失败会让轮询累加到阈值把设备摘掉。一个畸形实体不该有这种后果。
     */
    fun unescape(value: String): String {
        var out = value
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")

        out = NUMERIC_DEC.replace(out) { match ->
            codePointOrEmpty(match.groupValues[1], 10)
        }
        out = NUMERIC_HEX.replace(out) { match ->
            codePointOrEmpty(match.groupValues[1], 16)
        }
        return out.replace("&amp;", "&")
    }

    private fun codePointOrEmpty(raw: String, radix: Int): String {
        val cp = raw.toIntOrNull(radix) ?: return ""
        if (cp < 0 || cp > 0x10ffff) return ""
        return String(Character.toChars(cp))
    }

    private val NUMERIC_DEC = Regex("&#(\\d+);")
    private val NUMERIC_HEX = Regex("&#x([0-9a-fA-F]+);")

    /**
     * 取第一个同名标签的内容（忽略命名空间前缀）。
     *
     * 传本地名即可：`pickTag(xml, "CurrentVolume")` 同时命中 `<u:CurrentVolume>`
     * 与 `<CurrentVolume>`。
     */
    fun pickTag(xml: String, tag: String): String? {
        val match = tagPattern(tag).find(xml) ?: return null
        return unescape(match.groupValues[3])
    }

    /** 同 pickTag，但去空白；空串与「没有这个标签」都归成 null。 */
    fun pickTagTrimmed(xml: String, tag: String): String? =
        pickTag(xml, tag)?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * 取某个标签的全部出现（用于 device description 里的多个 `<service>`）。
     * 返回原始内部 XML，交给调用方再逐个取字段。
     */
    fun pickTagAll(xml: String, tag: String): List<String> {
        val out = mutableListOf<String>()
        val pattern = Regex(
            "<([\\w.-]+:)?$tag(\\s[^>]*)?>([\\s\\S]*?)</([\\w.-]+:)?$tag>",
            RegexOption.IGNORE_CASE,
        )
        for (match in pattern.findAll(xml)) {
            out.add(match.groupValues[3])
        }
        return out
    }

    /**
     * 判断 SOAP 响应是不是 UPnP Fault，并取出错误码。
     *
     * 设备报错时返回 **HTTP 500 + 一个 `s:Fault` 信封**，真正的原因在 `errorCode` 里
     * （714 = 非法 InstanceID、701 = 过渡中不可用、402 = 参数错误……）。
     * 只看 HTTP 状态码会把这些全混成「服务端错误」，排查时毫无信息。
     */
    fun parseFault(xml: String): UpnpFault? {
        if (!Regex("<([\\w.-]+:)?Fault(\\s[^>]*)?>", RegexOption.IGNORE_CASE).containsMatchIn(xml)) {
            return null
        }
        val code = pickTagTrimmed(xml, "errorCode")?.toIntOrNull() ?: 0
        val description = pickTagTrimmed(xml, "errorDescription").orEmpty()
        return UpnpFault(code, description)
    }

    private fun tagPattern(tag: String) = Regex(
        "<([\\w.-]+:)?$tag(\\s[^>]*)?>([\\s\\S]*?)</([\\w.-]+:)?$tag>",
        RegexOption.IGNORE_CASE,
    )
}

/** UPnP Fault：`code` 是 `errorCode`，0 表示信封里有 Fault 但没给码。 */
data class UpnpFault(val code: Int, val description: String)
