package com.landrop.utils

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

enum class InterfaceType {
    ETHERNET, // 🔌 有线网卡 / 网线直连
    HOTSPOT,  // 📡 手机个人热点
    WIFI,     // 📶 Wi-Fi 无线网络
    USB,      // 🔗 USB 网络共享 / 直连
    OTHER     // 🌐 局域网络
}

data class NetworkInterfaceInfo(
    val name: String,
    val displayName: String,
    val ip: String,
    val type: InterfaceType,
    val prefixLength: Int = 24,
    val network: Network? = null
) {
    val isEthernet: Boolean get() = type == InterfaceType.ETHERNET
    val isHotspot: Boolean get() = type == InterfaceType.HOTSPOT
    val isUsb: Boolean get() = type == InterfaceType.USB
    val isDirectWired: Boolean get() = type == InterfaceType.ETHERNET || type == InterfaceType.USB
}

data class TcpProbeResult(
    val host: String,
    val port: Int,
    val reachable: Boolean,
    val routeMode: String,
    val localIp: String?,
    val elapsedMs: Long,
    val detail: String
)

object NetworkUtils {

    private const val ACTION_TETHER_STATE_CHANGED = "android.net.conn.TETHER_STATE_CHANGED"

    private data class TrackedNetwork(
        val network: Network,
        val interfaceName: String,
        val isEthernet: Boolean,
        val ipv4Addresses: List<Pair<String, Int>>
    )

    private val trackedNetworks = ConcurrentHashMap<Network, TrackedNetwork>()
    private val monitoringStarted = AtomicBoolean(false)
    private val _networkChanges = MutableStateFlow(0L)
    val networkChanges: StateFlow<Long> = _networkChanges.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    var onNetworkChangedListener: (() -> Unit)? = null

    /**
     * 启动网络状态与有线直连监听（幂等）。
     * - 通过 ConnectivityManager 显式申请 TRANSPORT_ETHERNET（不要求外网能力），确保无网关有线直连保持活跃且可拿到 Network 句柄；
     * - 监听网络与共享状态变化，驱动 UI、房间地址和 UDP 发现热更新。
     */
    fun startMonitoring(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (!monitoringStarted.compareAndSet(false, true)) {
            refreshTrackedNetworks(ctx)
            return
        }

        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            refreshTrackedNetworks(ctx)

            val allRequest = NetworkRequest.Builder()
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                .build()
            runCatching {
                cm.registerNetworkCallback(allRequest, createNetworkCallback(cm))
            }

            // 显式请求无外网有线网络，避免系统将直连有线网卡回收或拒绝为 App 路由
            val ethernetRequest = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                .build()
            runCatching {
                cm.requestNetwork(ethernetRequest, createNetworkCallback(cm))
            }
        }

        val filter = IntentFilter().apply {
            @Suppress("DEPRECATION")
            addAction(ConnectivityManager.CONNECTIVITY_ACTION)
            addAction(ACTION_TETHER_STATE_CHANGED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                refreshTrackedNetworks(ctx)
                notifyNetworkChanged()
            }
        }
        runCatching {
            ContextCompat.registerReceiver(ctx, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }

    private fun createNetworkCallback(cm: ConnectivityManager): ConnectivityManager.NetworkCallback {
        return object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                updateTrackedNetwork(cm, network, null)
                notifyNetworkChanged()
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                updateTrackedNetwork(cm, network, linkProperties)
                notifyNetworkChanged()
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                updateTrackedNetwork(cm, network, null, networkCapabilities)
                notifyNetworkChanged()
            }

            override fun onLost(network: Network) {
                trackedNetworks.remove(network)
                notifyNetworkChanged()
            }
        }
    }

    private fun refreshTrackedNetworks(context: Context) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching {
            @Suppress("DEPRECATION")
            val active = cm.allNetworks
            val activeSet = active.toSet()
            trackedNetworks.keys.retainAll(activeSet)
            active.forEach { updateTrackedNetwork(cm, it, null) }
        }
    }

    private fun updateTrackedNetwork(
        cm: ConnectivityManager,
        network: Network,
        providedProps: LinkProperties?,
        providedCaps: NetworkCapabilities? = null
    ) {
        runCatching {
            val caps = providedCaps ?: cm.getNetworkCapabilities(network)
            val props = providedProps ?: cm.getLinkProperties(network) ?: return
            val ifaceName = props.interfaceName?.trim().orEmpty()
            if (ifaceName.isEmpty() || shouldIgnoreInterface(ifaceName)) {
                trackedNetworks.remove(network)
                return
            }
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true ||
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
            ) {
                trackedNetworks.remove(network)
                return
            }
            val isEthernet = caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
            val addrs = props.linkAddresses.mapNotNull { linkAddr ->
                val addr = linkAddr.address
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val ip = addr.hostAddress ?: return@mapNotNull null
                    if (!isUsableIpv4(ip)) return@mapNotNull null
                    Pair(ip, effectivePrefixLength(ip, linkAddr.prefixLength))
                } else {
                    null
                }
            }
            trackedNetworks[network] = TrackedNetwork(
                network = network,
                interfaceName = ifaceName,
                isEthernet = isEthernet,
                ipv4Addresses = addrs
            )
        }
    }

    fun notifyNetworkChanged() {
        _networkChanges.value = _networkChanges.value + 1L
        onNetworkChangedListener?.invoke()
    }

    /**
     * 获取当前设备所有的可用局域网 IPv4 地址列表（智能识别有线网卡、USB 共享、热点与 Wi-Fi）。
     * 同时合并 ConnectivityManager 与 NetworkInterface 结果，既支持普通有线/Wi-Fi，也支持以太网/USB 网络共享。
     */
    fun getAllLocalIpAddresses(context: Context? = appContext): List<NetworkInterfaceInfo> {
        if (context != null) {
            appContext = context.applicationContext
            if (trackedNetworks.isEmpty()) {
                refreshTrackedNetworks(context.applicationContext)
            }
        }

        val networkByIface = HashMap<String, TrackedNetwork>()
        val networkByIp = HashMap<String, TrackedNetwork>()
        for (tracked in trackedNetworks.values) {
            networkByIface[tracked.interfaceName.lowercase()] = tracked
            for ((ip, _) in tracked.ipv4Addresses) {
                networkByIp[ip] = tracked
            }
        }

        val byIp = LinkedHashMap<String, NetworkInterfaceInfo>()

        // 1. 先枚举系统底层所有已启用的网卡（包含以太网网络共享 / 热点等 local_network 下游接口）
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val intf = interfaces.nextElement()
                if (intf.isLoopback || !intf.isUp) continue
                if (shouldIgnoreInterface(intf.name)) continue

                val tracked = networkByIface[intf.name.lowercase()]
                val ifaceAddrs = runCatching { intf.interfaceAddresses }.getOrNull()
                if (!ifaceAddrs.isNullOrEmpty()) {
                    for (ifAddr in ifaceAddrs) {
                        val addr = ifAddr.address
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (!isUsableIpv4(ip)) continue
                            val matchedNet = networkByIp[ip] ?: tracked
                            val prefix = effectivePrefixLength(ip, ifAddr.networkPrefixLength.toInt())
                            val (displayName, type) = parseInterfaceMeta(
                                name = intf.name,
                                ip = ip,
                                isEthernetTransport = matchedNet?.isEthernet == true
                            )
                            byIp[ip] = NetworkInterfaceInfo(
                                name = intf.name,
                                displayName = displayName,
                                ip = ip,
                                type = type,
                                prefixLength = prefix,
                                network = matchedNet?.network
                            )
                        }
                    }
                } else {
                    val addresses = intf.inetAddresses
                    while (addresses.hasMoreElements()) {
                        val addr = addresses.nextElement()
                        if (!addr.isLoopbackAddress && addr is Inet4Address) {
                            val ip = addr.hostAddress ?: continue
                            if (!isUsableIpv4(ip)) continue
                            val matchedNet = networkByIp[ip] ?: tracked
                            val prefix = effectivePrefixLength(ip, 24)
                            val (displayName, type) = parseInterfaceMeta(
                                name = intf.name,
                                ip = ip,
                                isEthernetTransport = matchedNet?.isEthernet == true
                            )
                            byIp[ip] = NetworkInterfaceInfo(
                                name = intf.name,
                                displayName = displayName,
                                ip = ip,
                                type = type,
                                prefixLength = prefix,
                                network = matchedNet?.network
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // 2. 补充 ConnectivityManager 跟踪到的活跃网络（防止部分机型 getNetworkInterfaces 漏报有线口）
        for (tracked in trackedNetworks.values) {
            if (shouldIgnoreInterface(tracked.interfaceName)) continue
            for ((ip, prefix) in tracked.ipv4Addresses) {
                val existing = byIp[ip]
                val (displayName, type) = parseInterfaceMeta(
                    name = tracked.interfaceName,
                    ip = ip,
                    isEthernetTransport = tracked.isEthernet
                )
                if (existing == null) {
                    byIp[ip] = NetworkInterfaceInfo(
                        name = tracked.interfaceName,
                        displayName = displayName,
                        ip = ip,
                        type = type,
                        prefixLength = prefix,
                        network = tracked.network
                    )
                } else if (existing.network == null || (tracked.isEthernet && !existing.isEthernet)) {
                    byIp[ip] = existing.copy(
                        displayName = if (tracked.isEthernet) displayName else existing.displayName,
                        type = if (tracked.isEthernet) InterfaceType.ETHERNET else existing.type,
                        prefixLength = prefix,
                        network = tracked.network
                    )
                }
            }
        }

        return sortInterfaces(byIp.values)
    }

    private val baseHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .retryOnConnectionFailure(false)
            .build()
    }

    /**
     * 为目标主机选择最佳 SocketFactory：
     * 1. 目标 IP 命中带 ConnectivityManager.Network 句柄的接口（如直连有线/Wi-Fi）→ network.socketFactory；
     * 2. 目标 IP 命中本地共享/热点接口（无 Network 句柄）→ LocalAddressSocketFactory 显式绑定本机源 IP；
     * 3. 其余（如 127.0.0.1 或跨子网）→ 默认 SocketFactory。
     */
    fun resolveSocketFactory(targetHost: String, context: Context? = appContext): SocketFactory {
        val ctx = context ?: appContext
        if (isUsableIpv4(targetHost) && ctx != null) {
            val matched = findMatchingInterface(targetHost, getAllLocalIpAddresses(ctx))
            if (matched?.network != null) {
                return matched.network.socketFactory
            }
            if (matched != null) {
                runCatching {
                    return LocalAddressSocketFactory(InetAddress.getByName(matched.ip))
                }
            }
        }
        return SocketFactory.getDefault()
    }

    /**
     * 创建绑定到目标子网网卡、强制绕过系统 HTTP 代理（Proxy.NO_PROXY）的 OkHttpClient。
     */
    fun newHttpClient(
        targetHost: String,
        connectTimeoutMs: Long = 6000L,
        readTimeoutMs: Long = 6000L,
        writeTimeoutMs: Long = 15000L,
        followRedirects: Boolean = true,
        context: Context? = appContext
    ): OkHttpClient {
        return baseHttpClient.newBuilder()
            .proxy(Proxy.NO_PROXY)
            .socketFactory(resolveSocketFactory(targetHost, context))
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(writeTimeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
            .build()
    }

    /**
     * 打开到指定 URL 的 HTTP 连接：
     * - 若目标 IP 匹配本机有线/局域网对应的 ConnectivityManager Network，显式调用 network.openConnection(url, Proxy.NO_PROXY)，
     *   避免无外网直连流量被系统路由到 Wi-Fi / 蜂窝网络或被代理劫持；
     * - 其余局域网/共享直连场景统一使用 Proxy.NO_PROXY 绕过系统 HTTP 代理。
     */
    fun openConnection(url: URL, context: Context? = appContext): HttpURLConnection {
        val host = url.host.orEmpty()
        if (isUsableIpv4(host) && context != null) {
            val matched = findMatchingInterface(host, getAllLocalIpAddresses(context))
            val boundNetwork = matched?.network
            if (boundNetwork != null) {
                try {
                    return boundNetwork.openConnection(url, Proxy.NO_PROXY) as HttpURLConnection
                } catch (_: Exception) {
                    // 网络句柄刚好失效时回退普通直连
                }
            }
        }
        return url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
    }

    /**
     * 将 UDP socket 绑定到指定本机网卡（若该网卡对应 ConnectivityManager Network 则先绑定 Network）。
     */
    fun bindDatagramSocketToInterface(socket: DatagramSocket, iface: NetworkInterfaceInfo) {
        iface.network?.let { net ->
            runCatching { net.bindSocket(socket) }
        }
        socket.bind(InetSocketAddress(InetAddress.getByName(iface.ip), 0))
    }

    /**
     * 动态查找当前系统是否正在运行真实的热点接口
     */
    fun getDynamicHotspotAddress(context: Context): NetworkInterfaceInfo? {
        val all = getAllLocalIpAddresses(context)
        return all.firstOrNull { it.isHotspot }
    }

    /**
     * 检测本机当前是否处于 VPN 活跃状态（VPN 可能劫持局域网/共享网段的出站 TCP 连接）。
     */
    fun isVpnActive(context: Context? = appContext): Boolean {
        val ctx = context?.applicationContext ?: appContext
        if (ctx != null) {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                val activeVpn = runCatching {
                    val active = cm.activeNetwork
                    active != null && cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                }.getOrDefault(false)
                if (activeVpn) return true

                val anyVpn = runCatching {
                    @Suppress("DEPRECATION")
                    cm.allNetworks.any { net ->
                        cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                    }
                }.getOrDefault(false)
                if (anyVpn) return true
            }
        }
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val intf = interfaces.nextElement()
                if (!intf.isUp || intf.isLoopback) continue
                val n = intf.name.lowercase()
                if (n.startsWith("tun") || n.startsWith("tap") || n.startsWith("ppp") || n.startsWith("wg")) {
                    if (intf.inetAddresses.hasMoreElements()) return@runCatching true
                }
            }
            false
        }.getOrDefault(false)
    }

    /**
     * 解析用户手动输入的房主地址，支持:
     * - 192.168.181.50
     * - 192.168.181.50:9527
     * - http://169.254.18.3:9527/
     */
    fun parseManualHostEndpoint(rawInput: String, defaultPort: Int = 9527): Pair<String, Int>? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null
        val candidateUrl = if (trimmed.contains("://")) trimmed else "http://$trimmed"
        val parsed = runCatching { URL(candidateUrl) }.getOrNull() ?: return null
        val host = parsed.host?.trim().orEmpty()
        if (host.isEmpty()) return null
        val validHost = host.equals("localhost", ignoreCase = true) ||
            host.startsWith("127.") ||
            isUsableIpv4(host)
        if (!validHost) return null
        val port = if (parsed.port > 0) parsed.port else defaultPort
        if (port !in 1..65535) return null
        return Pair(host, port)
    }

    /**
     * 探测目标 IP:Port 的 TCP 连通性，优先走匹配的 ConnectivityManager Network 或绑定本机同子网源 IP。
     */
    fun probeTcpEndpoint(
        host: String,
        port: Int = 9527,
        context: Context? = appContext,
        timeoutMs: Int = 3000
    ): TcpProbeResult {
        val ctx = context ?: appContext
        val localIfaces = getAllLocalIpAddresses(ctx)
        val matched = findMatchingInterface(host, localIfaces)
        val vpnActive = isVpnActive(ctx)
        val start = System.currentTimeMillis()
        var socket: Socket? = null
        var routeMode = "系统默认路由（未匹配到同子网本机网卡）"
        try {
            val s = if (matched?.network != null) {
                routeMode = "Network.socketFactory (${matched.name} / ${matched.ip})"
                matched.network.socketFactory.createSocket()
            } else if (matched != null) {
                routeMode = "绑定源 IP (${matched.name} / ${matched.ip})"
                Socket().apply {
                    bind(InetSocketAddress(InetAddress.getByName(matched.ip), 0))
                }
            } else {
                Socket()
            }
            socket = s
            s.connect(InetSocketAddress(host, port), timeoutMs)
            val elapsed = System.currentTimeMillis() - start
            return TcpProbeResult(
                host = host,
                port = port,
                reachable = true,
                routeMode = routeMode,
                localIp = matched?.ip,
                elapsedMs = elapsed,
                detail = "TCP 连通成功 (${elapsed}ms)，路由：$routeMode"
            )
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - start
            val hint = buildString {
                when (e) {
                    is SocketTimeoutException -> append("连接超时：大概率被 Windows 公用网络防火墙拦截 TCP $port，或对端未启动 WenBox")
                    is java.net.ConnectException -> append("连接被拒绝：路由已到达对端，但对端未监听 $port 端口或被防火墙拒绝")
                    is java.net.NoRouteToHostException -> append("无可达路由：本机网卡与目标不在同一网段")
                    else -> append("连接失败：${e.javaClass.simpleName}: ${e.message ?: "未知原因"}")
                }
                if (matched == null) {
                    append("；提示：本机未找到与 $host 同子网的 IPv4 网卡")
                }
                if (vpnActive) {
                    append("；⚠️ 检测到 VPN 已开启，可能拦截了局域网直连")
                }
            }
            return TcpProbeResult(
                host = host,
                port = port,
                reachable = false,
                routeMode = routeMode,
                localIp = matched?.ip,
                elapsedMs = elapsed,
                detail = "$hint（路由：$routeMode，耗时 ${elapsed}ms）"
            )
        } finally {
            runCatching { socket?.close() }
        }
    }

    /**
     * 采集完整的 Android 直连网络诊断报告，便于现场快速定界 L1/L3/路由/防火墙问题。
     */
    fun collectDiagnosticsReport(
        context: Context,
        serviceRunning: Boolean,
        serverPort: Int,
        hostRoomIp: String?,
        discoveredCount: Int
    ): String {
        val ctx = context.applicationContext
        val sb = StringBuilder()
        val usable = getAllLocalIpAddresses(ctx)
        val vpnActive = isVpnActive(ctx)

        sb.appendLine("=== WenBox 直连网络诊断 ===")
        sb.appendLine("本机服务：${if (serviceRunning) "运行中 (端口 $serverPort)" else "未运行"} | 房主 IP：${hostRoomIp ?: "无"} | 已发现房间：$discoveredCount")
        sb.appendLine("VPN 状态：${if (vpnActive) "⚠️ 已开启（可能劫持局域网/共享直连流量）" else "未检测到"}")

        // 1. ConnectivityManager 默认网络与跟踪到的网络
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            val active = runCatching { cm.activeNetwork }.getOrNull()
            val activeCaps = active?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
            val activeProps = active?.let { runCatching { cm.getLinkProperties(it) }.getOrNull() }
            val transports = buildList {
                if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("ETHERNET")
                if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("WIFI")
                if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("CELLULAR")
                if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("VPN")
            }.ifEmpty { listOf("无") }.joinToString("+")
            sb.appendLine("默认网络：${activeProps?.interfaceName ?: "无"} ($transports)")

            val ethTracked = trackedNetworks.values.filter { it.isEthernet }
            if (ethTracked.isEmpty()) {
                sb.appendLine("有线 Network 句柄：无（说明当前为非直连，或处于以太网共享模式/尚未分到 IPv4）")
            } else {
                ethTracked.forEach { t ->
                    val ips = t.ipv4Addresses.joinToString(", ") { "${it.first}/${it.second}" }.ifEmpty { "无 IPv4" }
                    sb.appendLine("有线 Network 句柄：${t.interfaceName} -> $ips")
                }
            }
        }

        // 2. 可用局域网 IP 列表
        sb.appendLine()
        sb.appendLine("-- WenBox 已识别的可用 IPv4 (${usable.size}) --")
        if (usable.isEmpty()) {
            sb.appendLine("（无可用局域网 IPv4）")
        } else {
            usable.forEachIndexed { idx, info ->
                val tag = if (info.network != null) "已绑定 Network" else "本地接口(共享/静态)"
                sb.appendLine("${idx + 1}. [${info.type}] ${info.name}: ${info.ip}/${info.prefixLength} ($tag)")
            }
        }

        // 3. 底层全部物理/系统接口快照（含仅有 IPv6 fe80:: 的未建链网口）
        sb.appendLine()
        sb.appendLine("-- 系统底层网卡原始快照 --")
        var foundEthIpv6Only = false
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val intf = interfaces.nextElement()
                if (intf.isLoopback) continue
                val v4List = mutableListOf<String>()
                var hasV6LinkLocal = false
                val ifAddrs = runCatching { intf.interfaceAddresses }.getOrNull().orEmpty()
                for (ifAddr in ifAddrs) {
                    val addr = ifAddr.address
                    if (addr is Inet4Address) {
                        v4List.add("${addr.hostAddress}/${ifAddr.networkPrefixLength}")
                    } else if (addr is Inet6Address && addr.isLinkLocalAddress) {
                        hasV6LinkLocal = true
                    }
                }
                val lower = intf.name.lowercase()
                val isWiredLike = lower.startsWith("eth") || lower.startsWith("en") || lower.contains("eth") ||
                    lower.startsWith("usb") || lower.startsWith("rndis") || lower.startsWith("ncm")
                if (intf.isUp && isWiredLike && v4List.isEmpty() && hasV6LinkLocal) {
                    foundEthIpv6Only = true
                }
                if (intf.isUp || isWiredLike) {
                    val state = if (intf.isUp) "UP" else "DOWN"
                    val ignored = if (shouldIgnoreInterface(intf.name)) " [已忽略]" else ""
                    val v4Str = if (v4List.isEmpty()) "无 IPv4" else v4List.joinToString(", ")
                    val v6Str = if (hasV6LinkLocal) " + fe80::(IPv6)" else ""
                    sb.appendLine("• ${intf.name} ($state)$ignored: $v4Str$v6Str")
                }
            }
        } catch (e: Exception) {
            sb.appendLine("枚举底层网卡异常: ${e.message}")
        }

        // 4. 自动诊断建议
        sb.appendLine()
        sb.appendLine("-- 自动诊断结论 --")
        when {
            foundEthIpv6Only -> {
                sb.appendLine("⚠️ 检测到有线网口已 UP 且有 IPv6 (fe80::)，但没有 IPv4 地址！")
                sb.appendLine("原因：标准 Android 网线直连无 DHCP 时不会自动配 169.254.x.x。")
                sb.appendLine("建议：1) 在 Windows 运行最新版 WenBox（自动给直连网口分配 169.254 IP）；或 2) 在手机开启「以太网网络共享 / USB 网络共享」。")
            }
            usable.any { it.isDirectWired } -> {
                val wired = usable.first { it.isDirectWired }
                sb.appendLine("✅ 有线/USB 直连已就绪：http://${wired.ip}:$serverPort")
                if (vpnActive) {
                    sb.appendLine("⚠️ 当前 VPN 处于开启状态，若访问 Windows 失败请先在 VPN 中放行局域网或临时关闭 VPN。")
                }
                sb.appendLine("若电脑浏览器无法打开此地址：检查电脑 ipconfig 确认同网段，并排查手机共享模式防火墙；若手机无法加入电脑：放行 Windows 公用网络防火墙 TCP 9527 / UDP 9528。")
            }
            else -> {
                sb.appendLine("未检测到已分配 IPv4 的有线/USB 网卡。请确认拓展坞支持手机 OTG、网线指示灯亮起，并等待电脑 WenBox 分配地址或开启共享。")
            }
        }
        return sb.toString().trimEnd()
    }

    /**
     * 获取主要的首选 IP（优先返回有线 -> USB 直连 -> 热点 -> Wi-Fi）
     */
    fun getLocalIpAddress(context: Context): String? {
        return getAllLocalIpAddresses(context).firstOrNull()?.ip
    }

    // ---------------- 纯函数工具（不依赖 Android Framework，便于单元测试） ----------------

    fun interfacePriority(type: InterfaceType): Int = when (type) {
        InterfaceType.ETHERNET -> 0
        InterfaceType.USB -> 1
        InterfaceType.HOTSPOT -> 2
        InterfaceType.WIFI -> 3
        InterfaceType.OTHER -> 4
    }

    fun sortInterfaces(interfaces: Collection<NetworkInterfaceInfo>): List<NetworkInterfaceInfo> {
        return interfaces.sortedWith(
            compareBy<NetworkInterfaceInfo> { interfacePriority(it.type) }
                .thenBy { it.name }
                .thenBy { it.ip }
        )
    }

    fun shouldIgnoreInterface(name: String): Boolean {
        val lower = name.trim().lowercase()
        if (lower.isEmpty() || lower == "lo") return true
        val ignoredPrefixes = listOf(
            "dummy", "rmnet", "v4-rmnet", "rev_rmnet", "clat", "ccmni",
            "pdp", "seth_lte", "epdg", "ims",
            "tun", "tap", "ppp", "sit", "ip6tnl", "ip_vti", "xfrm",
            "ifb", "gre", "vti", "veth", "docker", "br-"
        )
        return ignoredPrefixes.any { lower.startsWith(it) }
    }

    fun isUsableIpv4(ip: String): Boolean {
        val parts = parseIpv4Octets(ip) ?: return false
        val a = parts[0]
        if (a == 0 || a == 127) return false
        if (a in 224..255) return false // 组播、保留与受限广播 255.255.255.255
        return true
    }

    fun isLinkLocalIpv4(ip: String): Boolean {
        val parts = parseIpv4Octets(ip) ?: return false
        return parts[0] == 169 && parts[1] == 254
    }

    fun isPrivateIpv4(ip: String): Boolean {
        val parts = parseIpv4Octets(ip) ?: return false
        return parts[0] == 10 ||
            (parts[0] == 172 && parts[1] in 16..31) ||
            (parts[0] == 192 && parts[1] == 168)
    }

    fun effectivePrefixLength(ip: String, prefixLength: Int): Int {
        // RFC 3927: 所有 169.254.x.x 链路本地地址同属 /16
        if (isLinkLocalIpv4(ip)) return 16
        return if (prefixLength in 1..32) prefixLength else 24
    }

    fun computeBroadcastAddress(ip: String, prefixLength: Int): String? {
        val ipInt = ipv4ToInt(ip) ?: return null
        val effective = effectivePrefixLength(ip, prefixLength)
        val mask = prefixToMask(effective)
        val bcast = ipInt or mask.inv()
        return intToIpv4(bcast)
    }

    fun isSameSubnet(ipA: String, ipB: String, prefixLength: Int): Boolean {
        val a = ipv4ToInt(ipA) ?: return false
        val b = ipv4ToInt(ipB) ?: return false
        val effective = effectivePrefixLength(ipA, prefixLength)
        val mask = prefixToMask(effective)
        return mask != 0 && (a and mask) == (b and mask)
    }

    fun findMatchingInterface(
        targetIp: String,
        interfaces: List<NetworkInterfaceInfo>
    ): NetworkInterfaceInfo? {
        if (!isUsableIpv4(targetIp)) return null
        return interfaces
            .filter { iface ->
                val prefix = effectivePrefixLength(iface.ip, iface.prefixLength)
                prefix < 32 && isSameSubnet(iface.ip, targetIp, prefix)
            }
            .sortedWith(
                compareByDescending<NetworkInterfaceInfo> { effectivePrefixLength(it.ip, it.prefixLength) }
                    .thenBy { interfacePriority(it.type) }
                    .thenBy { it.name }
            )
            .firstOrNull()
    }

    fun scorePeerIp(peerIp: String, localInterfaces: List<NetworkInterfaceInfo>): Int {
        if (!isUsableIpv4(peerIp)) return 0
        val matched = findMatchingInterface(peerIp, localInterfaces)
        val linkLocal = isLinkLocalIpv4(peerIp)
        if (matched != null) {
            return when {
                matched.isDirectWired && !linkLocal -> 6
                matched.isDirectWired && linkLocal -> 5
                !linkLocal -> 4
                else -> 3
            }
        }
        return when {
            isPrivateIpv4(peerIp) -> 2
            linkLocal -> 1
            else -> 0
        }
    }

    /**
     * 智能识别网络接口类型与展示名称（支持以太网直连/共享、USB 直连、热点网关与 Wi-Fi）
     */
    fun parseInterfaceMeta(
        name: String,
        ip: String,
        isEthernetTransport: Boolean = false
    ): Pair<String, InterfaceType> {
        val lower = name.lowercase()

        // 1. 优先判断是否是有线以太网（含 USB-C 拓展坞有线网卡及以太网共享接口）
        if (isEthernetTransport || lower.startsWith("eth") || lower.startsWith("en") || lower.contains("eth")) {
            return Pair("🔌 有线网卡 / 网线直连 ($name)", InterfaceType.ETHERNET)
        }

        // 2. 判断是否是 USB 直连 / USB 网络共享
        if (lower.startsWith("rndis") || lower.startsWith("usb") || lower.startsWith("ncm")) {
            return Pair("🔗 USB 网络共享 / 直连 ($name)", InterfaceType.USB)
        }

        // 3. 动态判断是否是手机个人热点 (SoftAP / Tethering)
        val isHotspotName = lower.startsWith("ap") || lower.startsWith("softap") ||
            lower.startsWith("swlan") || lower.startsWith("tether") ||
            lower == "wlan1" || lower == "wlan2"

        val isHotspotGatewayIp = ip.endsWith(".1") && (
            ip.startsWith("192.168.43.") ||
                ip.startsWith("172.20.10.") ||
                ip.startsWith("192.168.")
            )

        if (isHotspotName || isHotspotGatewayIp) {
            return Pair("📡 手机个人热点 (本机网关: $name)", InterfaceType.HOTSPOT)
        }

        // 4. 判断是否是普通 Wi-Fi 客户端
        if (lower.startsWith("wlan")) {
            return Pair("📶 Wi-Fi 无线网络 ($name)", InterfaceType.WIFI)
        }

        return Pair("🌐 局域网络 ($name)", InterfaceType.OTHER)
    }

    private fun parseIpv4Octets(ip: String): IntArray? {
        val parts = ip.trim().split(".")
        if (parts.size != 4) return null
        val result = IntArray(4)
        for (i in 0..3) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            result[i] = v
        }
        return result
    }

    private fun ipv4ToInt(ip: String): Int? {
        val parts = parseIpv4Octets(ip) ?: return null
        return (parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3]
    }

    private fun intToIpv4(value: Int): String {
        return "${(value ushr 24) and 0xFF}.${(value ushr 16) and 0xFF}.${(value ushr 8) and 0xFF}.${value and 0xFF}"
    }

    private fun prefixToMask(prefixLength: Int): Int {
        if (prefixLength <= 0) return 0
        if (prefixLength >= 32) return -1
        return (-1 shl (32 - prefixLength))
    }
}
