package com.ethconfig.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.util.Log
import com.ethconfig.app.shell.ShellManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manages network configuration. Supports adding secondary IPs to avoid system DHCP reset.
 */
class EthernetHelper(private val context: Context) {

    enum class InterfaceType { ETHERNET, WIFI, OTHER }

    companion object {
        private const val TAG = "EthernetHelper"
        val COMMON_GATEWAYS = listOf(
            "192.168.1.1", "192.168.0.1", "192.168.2.1",
            "10.0.0.1", "172.16.0.1", "192.168.10.1", "192.168.100.1"
        )
        val COMMON_PORTS = listOf(80, 443, 8080, 8443, 22, 5000, 8123)

        /** nmap top-100 TCP ports (approximate frequency order). */
        val TOP_100_PORTS = listOf(
            1, 3, 4, 6, 7, 9, 13, 17, 19, 20, 21, 22, 23, 24, 25, 26, 30, 32, 33, 37,
            42, 43, 49, 53, 70, 79, 80, 81, 82, 83, 84, 85, 88, 89, 90, 99, 100, 106, 109, 110,
            111, 113, 119, 125, 135, 139, 143, 144, 146, 161, 163, 179, 199, 211, 212, 222, 254, 255, 256, 259,
            264, 280, 301, 306, 311, 340, 366, 389, 406, 407, 416, 417, 425, 427, 443, 444, 445, 458, 464, 465,
            481, 497, 500, 512, 513, 514, 515, 524, 541, 543, 544, 545, 548, 554, 555, 563, 587, 593, 616, 617
        )

        fun resolvePorts(mode: ScanMode, customPorts: List<Int> = COMMON_PORTS): List<Int> = when (mode) {
            ScanMode.QUICK -> COMMON_PORTS
            ScanMode.TOP_100 -> TOP_100_PORTS
            ScanMode.ALL -> (1..65535).toList()
            ScanMode.CUSTOM -> customPorts
        }
    }

    private val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    fun getInterfaceType(name: String): InterfaceType {
        return when {
            name.startsWith("eth") || name.startsWith("usb") -> InterfaceType.ETHERNET
            name.startsWith("wlan") -> InterfaceType.WIFI
            else -> InterfaceType.OTHER
        }
    }

    fun getAllInterfaces(): List<InterfaceInfo> {
        return try {
            NetworkInterface.getNetworkInterfaces().toList().mapNotNull { ni ->
                val type = getInterfaceType(ni.name)
                // This app only configures wired ethernet interfaces. Wi-Fi
                // (wlan0) is managed by the Android Wi-Fi framework and cannot
                // be configured through `ip` commands, so exclude it here.
                if (type != InterfaceType.ETHERNET) return@mapNotNull null
                val addresses = ni.inetAddresses.toList().filter { it is java.net.Inet4Address }.map { it.hostAddress }.filterNotNull()
                val ipv6 = ni.inetAddresses.toList().filterIsInstance<java.net.Inet6Address>().mapNotNull { formatIpv6(it, ni.name) }
                if (addresses.isEmpty() && ipv6.isEmpty() && !ni.isUp) return@mapNotNull null
                InterfaceInfo(ni.name, ni.displayName, ni.isUp, addresses, ipv6, type)
            }.sortedBy { !it.isUp } // put active (UP) interfaces first
        } catch (e: Exception) { emptyList() }
    }

    private fun formatIpv6(addr: java.net.Inet6Address, iface: String): String? {
        if (addr.isLoopbackAddress) return null
        val host = addr.hostAddress?.substringBefore('%') ?: return null
        val lower = host.lowercase()
        return when {
            addr.isLinkLocalAddress -> "$host%$iface (link-local)"
            lower.startsWith("fc") || lower.startsWith("fd") -> "$host (ULA)"
            else -> "$host (global)"
        }
    }

    fun getNetworkStatus(): NetworkStatus {
        // 获取系统默认的活跃网络属性
        val activeNetwork = connectivityManager.activeNetwork
        val activeLinkProps = connectivityManager.getLinkProperties(activeNetwork)

        // 尝试寻找以太网接口（即便它不是系统当前的默认网络）
        val allInterfaces = getAllInterfaces()
        val ethIface = allInterfaces.find { it.type == InterfaceType.ETHERNET }

        // 重新定义 isConnected:
        // 只要以太网接口处于 UP 状态且有 IP 地址，我们就认为“以太网已连接”
        val isConnected = ethIface?.isUp == true

        val ipv6Gateway = activeLinkProps?.routes
            ?.firstOrNull { it.isDefaultRoute && it.gateway is java.net.Inet6Address }
            ?.gateway?.hostAddress
        val ipv6Dns = activeLinkProps?.dnsServers
            ?.mapNotNull { if (it is java.net.Inet6Address) it.hostAddress else null }
            ?: emptyList()

        return NetworkStatus(
            connected = isConnected,
            interfaceName = ethIface?.name ?: activeLinkProps?.interfaceName,
            ipAddress = ethIface?.addresses?.firstOrNull() ?: activeLinkProps?.linkAddresses?.firstOrNull { it.address is java.net.Inet4Address }?.address?.hostAddress,
            gateway = activeLinkProps?.routes?.firstOrNull { it.isDefaultRoute && it.gateway is java.net.Inet4Address }?.gateway?.hostAddress,
            dns = activeLinkProps?.dnsServers?.mapNotNull { if (it is java.net.Inet4Address) it.hostAddress else null } ?: emptyList(),
            linkProperties = activeLinkProps,
            allInterfaces = allInterfaces,
            ipv6Addresses = ethIface?.ipv6Addresses ?: emptyList(),
            ipv6Gateway = ipv6Gateway,
            ipv6Dns = ipv6Dns
        )
    }

    /**
     * Infer the IPv6 address acquisition method from the default route's
     * `proto` field (`ra` = SLAAC, `dhcp` = DHCPv6, `static` = manual).
     */
    suspend fun getIpv6Acquisition(customInterface: String? = null): String? = withContext(Dispatchers.IO) {
        val iface = customInterface ?: getNetworkStatus().interfaceName ?: return@withContext null
        if (!ShellManager.isActiveBackendReady()) return@withContext null
        val res = ShellManager.exec("ip -6 route show dev $iface")
        if (!res.success || res.stdout.isBlank()) return@withContext null
        val defaultLine = res.stdout.lineSequence().firstOrNull { it.contains("default via") }
            ?: return@withContext null
        when {
            Regex("""\bproto\s+ra\b""").containsMatchIn(defaultLine) -> "SLAAC (Router Advertisement)"
            Regex("""\bproto\s+dhcp\b""").containsMatchIn(defaultLine) -> "DHCPv6"
            Regex("""\bproto\s+static\b""").containsMatchIn(defaultLine) -> "Static"
            else -> "Auto"
        }
    }

    /**
     * Set Static IP using specified direct IP commands.
     */
    suspend fun setStaticIp(ip: String, prefixLength: Int = 24, gateway: String, dns: String = gateway, customInterface: String? = null): ConfigResult {
        val iface = customInterface ?: getNetworkStatus().interfaceName ?: return ConfigResult(false, "", "No interface")
        if (getInterfaceType(iface) == InterfaceType.WIFI) return ConfigResult(false, "WIFI_REDIRECT", "Please use System Settings for Wi-Fi")

        val commands = buildString {
            val subnet = ip.substringBeforeLast(".") + ".0"
            // 1. 先尝试删除这个 IP (防止重复设置报错)
            appendLine("ip rule del priority 1000 2>/dev/null")
            appendLine("ip rule del priority 1001 2>/dev/null")
            appendLine("ip addr del $ip/$prefixLength dev $iface 2>/dev/null")
            appendLine("ip route flush table 100 2>/dev/null")

            // 2. 将静态 IP 附加到接口上
            appendLine("ip addr add $ip/$prefixLength dev $iface")
            appendLine("ip rule add to all lookup 100 priority 1000")
            appendLine("ip rule add from $ip lookup 100 priority 1001")

            appendLine("ip route add $subnet/$prefixLength dev $iface table 100")
            appendLine("ip route add default via $gateway dev $iface table 100")

            appendLine("ip route flush cache")
        }

        val result = ShellManager.exec(commands)
        return if (result.success) ConfigResult(true, "", "Static IP Applied / 静态IP设置成功: $ip")
        else ConfigResult(false, "", "Failed / 设置失败: ${result.stderr.ifBlank { "no shell access" }}")
    }

    suspend fun resetIp(customInterface: String? = null): ConfigResult {
        val iface = customInterface ?: getNetworkStatus().interfaceName ?: return ConfigResult(false, "", "No interface")
        if (getInterfaceType(iface) == InterfaceType.WIFI) return ConfigResult(false, "WIFI_REDIRECT", "Please use System Settings for Wi-Fi")
        val commands = buildString {
            // 清除所有手动设置的 IP 和路由
            appendLine("ip rule del priority 1000 2>/dev/null")
            appendLine("ip rule del priority 1001 2>/dev/null")
            appendLine("ip addr flush dev $iface")
            appendLine("ip route flush dev $iface")

            appendLine("ip link set $iface down")
            appendLine("sleep 1")
            appendLine("ip link set $iface up")
        }
        val result = ShellManager.exec(commands)
        return ConfigResult(result.success, "", "DHCP Restored / 已恢复自动获取")
    }

    suspend fun ping(host: String, timeoutMs: Int = 2000): PingResult = withContext(Dispatchers.IO) {
        // Prefer a real ICMP ping through the privilege shell when available.
        // InetAddress.isReachable() on Android does not send ICMP and is unreliable.
        if (ShellManager.isActiveBackendReady()) {
            val seconds = (timeoutMs / 1000).coerceAtLeast(1)
            val shell = ShellManager.exec("ping -c 1 -W $seconds $host")
            if (shell.success) {
                // `time=2.47 ms` is already in milliseconds.
                val ms = Regex("""time[=<]([0-9]+(?:\.[0-9]+)?)""").find(shell.stdout)
                    ?.groupValues?.get(1)?.toDoubleOrNull()
                return@withContext PingResult(true, ms ?: 0.0, null)
            }
            // If ICMP is blocked, fall through to the Java check below.
        }
        try {
            val addr = InetAddress.getAllByName(host).firstOrNull { it is java.net.Inet4Address }
                ?: return@withContext PingResult(false, 0.0, "No IPv4")
            val startTime = System.currentTimeMillis()
            val reachable = addr.isReachable(timeoutMs)
            val elapsed = System.currentTimeMillis() - startTime
            PingResult(reachable, elapsed.toDouble(), if (!reachable) "Timeout" else null)
        } catch (e: Exception) { PingResult(false, 0.0, e.message) }
    }

    /**
     * TCP connect scan of a single host, parallelized across ports.
     */
    suspend fun scanPorts(host: String, ports: List<Int> = COMMON_PORTS): List<ServiceInfo> = withContext(Dispatchers.IO) {
        scanHostPortsParallel(host, ports)
    }

    private fun scanHostPortsParallel(host: String, ports: List<Int>): List<ServiceInfo> {
        val results = ConcurrentLinkedQueue<ServiceInfo>()
        val pool = Executors.newFixedThreadPool(64)
        ports.forEach { port ->
            pool.submit {
                try {
                    Socket().use { s ->
                        s.connect(InetSocketAddress(host, port), 500)
                        results.add(ServiceInfo(port, detectService(s, port)))
                    }
                } catch (e: Exception) { /* closed/filtered */ }
            }
        }
        pool.shutdown()
        pool.awaitTermination(5, TimeUnit.MINUTES)
        return results.sortedBy { it.port }
    }

    private fun isHostAlive(ip: String, ports: List<Int>): Boolean {
        for (port in ports) {
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(ip, port), 200)
                    return true
                }
            } catch (e: Exception) { /* try next port */ }
        }
        return false
    }

    data class NetworkStatus(
        val connected: Boolean,
        val interfaceName: String?,
        val ipAddress: String?,
        val gateway: String?,
        val dns: List<String>,
        val linkProperties: LinkProperties?,
        val allInterfaces: List<InterfaceInfo> = emptyList(),
        val ipv6Addresses: List<String> = emptyList(),
        val ipv6Gateway: String? = null,
        val ipv6Dns: List<String> = emptyList(),
        val ipv6Acquisition: String? = null
    )

    data class InterfaceInfo(
        val name: String,
        val displayName: String,
        val isUp: Boolean,
        val addresses: List<String>,
        val ipv6Addresses: List<String> = emptyList(),
        val type: InterfaceType
    )

    data class ConfigResult(val success: Boolean, val code: String = "", val message: String = "")
    data class PingResult(val reachable: Boolean, val timeMs: Double, val message: String? = null)

    data class ServiceInfo(val port: Int, val type: String)
    data class HostInfo(val ip: String, val rttMs: Long, val hostname: String? = null, val services: List<ServiceInfo> = emptyList())

    enum class ScanMode { QUICK, TOP_100, ALL, CUSTOM }

    /**
     * @param scanMode QUICK = COMMON_PORTS, TOP_100 = nmap top ports,
     *        ALL = 1..65535 (single host only), CUSTOM = user port list
     * @param customPorts user-saved port list (used when scanMode == CUSTOM)
     */
    suspend fun scanSubnet(
        subnet: String,
        onProgress: (Float) -> Unit,
        scanMode: ScanMode = ScanMode.QUICK,
        customPorts: List<Int> = COMMON_PORTS
    ): List<HostInfo> = withContext(Dispatchers.IO) {
        val base = subnet.replace("/24", "").replace("/16", "").trim()
        val parts = base.split(".")
        if (parts.size != 4) return@withContext emptyList()
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}"

        // A full 1-65535 scan per host is impractical for a whole subnet.
        val portList = if (scanMode == ScanMode.ALL) TOP_100_PORTS else resolvePorts(scanMode, customPorts)

        val results = ConcurrentLinkedQueue<HostInfo>()
        val counter = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(32)

        (1..254).forEach { i ->
            pool.submit {
                val ip = "$prefix.$i"
                try {
                    val addr = InetAddress.getByName(ip)
                    val start = System.currentTimeMillis()

                    // Host discovery: ICMP first, then a few common TCP ports.
                    val reachable = addr.isReachable(800) || isHostAlive(ip, COMMON_PORTS)
                    val rtt = System.currentTimeMillis() - start

                    if (reachable) {
                        val services = portList.mapNotNull { port ->
                            try {
                                Socket().use { s ->
                                    s.connect(InetSocketAddress(ip, port), 300)
                                    ServiceInfo(port, detectService(s, port))
                                }
                            } catch (e: Exception) { null }
                        }
                        val hostname = try { addr.canonicalHostName.takeIf { it != ip } } catch (e: Exception) { null }
                        results.add(HostInfo(ip, rtt, hostname, services))
                    }
                } catch (e: Exception) { /* skip */ }
                val done = counter.incrementAndGet()
                onProgress(done / 254f)
            }
        }

        pool.shutdown()
        pool.awaitTermination(120, java.util.concurrent.TimeUnit.SECONDS)

        results.sortedBy { it.ip.split(".").last().toIntOrNull() ?: 0 }
    }

    private fun detectService(socket: Socket, port: Int): String {
        return try {
            socket.soTimeout = 700
            val input = socket.getInputStream()
            // Passive: read the service banner immediately.
            val banner = ByteArray(256)
            val n = try { input.read(banner) } catch (e: Exception) { -1 }
            if (n > 0) {
                classifyBanner(String(banner, 0, n), banner, n, port)?.let { return it }
            }
            // Active: HTTP probe for services that wait for a request.
            try {
                socket.outputStream.write("HEAD / HTTP/1.0\r\nHost: localhost\r\n\r\n".toByteArray())
                socket.outputStream.flush()
                val resp = ByteArray(256)
                val m = input.read(resp)
                if (m > 0) {
                    val t = String(resp, 0, m)
                    if (t.startsWith("HTTP/")) return if (port == 443 || port == 8443) "HTTPS" else "HTTP"
                    classifyBanner(t, resp, m, port)?.let { return it }
                }
            } catch (e: Exception) { }
            "OPEN"
        } catch (e: Exception) { "OPEN" }
    }

    private fun classifyBanner(text: String, bytes: ByteArray, n: Int, port: Int): String? {
        val first = if (n > 0) bytes[0].toInt() and 0xFF else -1
        return when {
            text.startsWith("SSH-") -> "SSH"
            text.startsWith("HTTP/") -> if (port == 443 || port == 8443) "HTTPS" else "HTTP"
            text.startsWith("+OK") -> "POP3"
            text.trimStart().startsWith("* OK") -> "IMAP"
            first == 0x0a && n > 4 -> "MySQL"
            first == 0xFF -> "Telnet"
            text.startsWith("220") -> when {
                text.contains("FTP", true) || text.contains("FileZilla", true) || text.contains("vsftpd", true) -> "FTP"
                text.contains("ESMTP", true) || text.contains("SMTP", true) || text.contains("Postfix", true) || text.contains("Exim", true) -> "SMTP"
                else -> "FTP/SMTP"
            }
            else -> null
        }
    }

    data class IpPreset(val ip: String, val prefixLength: Int, val gateway: String, val dns: String)
}
