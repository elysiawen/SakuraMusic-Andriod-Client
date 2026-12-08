package com.sakura.music.core.lan

import android.content.Context
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/**
 * 局域网相关的公共工具。
 *
 * 两个协议各自需要同一份「本机在哪个网段」的信息，放在这里统一，免得两边显示的网段不一致。
 */
object LanNet {

    data class LocalIPv4(val address: String, val iface: String, val netmask: String?)

    /**
     * 取本机所有可用于局域网通信的 IPv4 地址。
     *
     * 用来给用户提示「当前在哪个网段」，也用于判断设备是否同网段（跨网段时组播发现不到，
     * 但手填 IP 仍可能可用）。排除回环：它对局域网投放没有意义，显示出来只会误导。
     */
    fun localIPv4Addresses(): List<LocalIPv4> {
        val out = mutableListOf<LocalIPv4>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return out
        for (iface in Collections.list(interfaces)) {
            val addresses = runCatching { iface.inetAddresses }.getOrNull() ?: continue
            for (address in Collections.list(addresses)) {
                if (address !is Inet4Address) continue
                if (address.isLoopbackAddress || address.isLinkLocalAddress) continue
                out.add(
                    LocalIPv4(
                        address = address.hostAddress.orEmpty(),
                        iface = iface.name,
                        netmask = null,
                    ),
                )
            }
        }
        return out
    }

    /**
     * 本网段（/24）里除自己以外的全部地址。
     *
     * 只取 /24：更大的网段（/16）有六万多个地址，一轮扫完要几十秒，用户会以为界面卡死了；
     * 而家用 / 小办公室场景里设备基本都在同一个 /24。
     */
    fun addressesInLocalSubnets(): List<String> {
        val out = LinkedHashSet<String>()
        for (local in localIPv4Addresses()) {
            val parts = local.address.split('.').mapNotNull { it.toIntOrNull() }
            if (parts.size != 4) continue
            val base = "${parts[0]}.${parts[1]}.${parts[2]}"
            for (host in 1..254) {
                val candidate = "$base.$host"
                if (candidate == local.address) continue
                out.add(candidate)
            }
        }
        return out.toList()
    }

    /**
     * 拿一个组播锁。
     *
     * **Android 上不拿这个锁就收不到任何组播包**：Wi-Fi 芯片为了省电会把组播过滤掉，
     * SSDP 的 `239.255.255.250:1900` 与 mDNS 的 `224.0.0.251:5353` 都在被过滤之列。
     * 表现是「扫描永远返回空列表」，而同一份代码在桌面上完全正常——这是平台差异，
     * 不是实现缺陷。
     *
     * 返回的对象必须 `release()`（用 `use {}`），否则锁会一直挂着、耗电。
     */
    fun acquireMulticastLock(context: Context, tag: String): AutoCloseable? {
        val wifi = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        return runCatching {
            val lock = wifi.createMulticastLock(tag).apply {
                setReferenceCounted(false)
                acquire()
            }
            AutoCloseable { runCatching { lock.release() } }
        }.getOrNull()
    }
}
