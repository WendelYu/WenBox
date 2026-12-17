package com.landrop.utils

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import com.landrop.model.DiscoveredRoom
import com.landrop.server.RoomManager
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

data class PeerDevice(
    val name: String,
    val ip: String,
    val port: Int,
    val platform: String,
    var lastSeen: Long
)

object UdpDiscoveryManager {

    private const val DISCOVERY_PORT = 9528
    private const val MULTICAST_IPV4 = "239.255.255.250"
    private const val ENTRY_TIMEOUT_MS = 15_000L
    private val activeDevices = ConcurrentHashMap<String, PeerDevice>()
    private val activeRooms = ConcurrentHashMap<String, DiscoveredRoom>()

    @Volatile
    private var isReceiverRunning = false

    @Volatile
    private var isBroadcasterRunning = false

    @Volatile
    private var broadcasterPort = 9527

    private val membershipRefreshNeeded = AtomicBoolean(true)
    private var sendThread: Thread? = null
    private var recvThread: Thread? = null
    private var clientProbeThread: Thread? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    var appContext: Context? = null

    var onDevicesChangedListener: ((List<PeerDevice>) -> Unit)? = null
    var onRoomsChangedListener: ((List<DiscoveredRoom>) -> Unit)? = null

    fun startReceiver(context: Context? = null) {
        if (context != null) {
            appContext = context.applicationContext
            NetworkUtils.startMonitoring(context.applicationContext)
        }
        NetworkUtils.onNetworkChangedListener = {
            onNetworkChanged()
        }

        // 持有 Wi-Fi 组播/广播锁，防止系统底层芯片过滤局域网 UDP 广播包
        if (multicastLock == null && appContext != null) {
            try {
                val wm = appContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wm?.createMulticastLock("WenBox::UdpDiscoveryLock")?.apply {
                    setReferenceCounted(true)
                    acquire()
                }
            } catch (_: Exception) {}
        }

        if (isReceiverRunning) return
        isReceiverRunning = true
        membershipRefreshNeeded.set(true)

        // 客户端模式持续探测线程：非房主模式下每 2.5 秒主动发送搜索探测，秒级发现新开房间
        clientProbeThread = thread(name = "UDP-ClientProbe") {
            while (isReceiverRunning) {
                val room = RoomManager.currentRoom
                if (room == null || !room.isActive) {
                    sendSearchProbe()
                }
                try {
                    Thread.sleep(2500)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }

        recvThread = thread(name = "UDP-Recv") {
            var socket: MulticastSocket? = null
            try {
                socket = MulticastSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 1000
                    bind(InetSocketAddress(DISCOVERY_PORT))
                }
                val mcastGroup = InetSocketAddress(InetAddress.getByName(MULTICAST_IPV4), DISCOVERY_PORT)
                val joinedInterfaces = HashSet<String>()
                var lastRefreshAt = 0L

                val buffer = ByteArray(2048)

                while (isReceiverRunning) {
                    val nowMs = System.currentTimeMillis()
                    if (membershipRefreshNeeded.getAndSet(false) || nowMs - lastRefreshAt >= 1500L) {
                        refreshMulticastMemberships(socket, mcastGroup, joinedInterfaces)
                        lastRefreshAt = nowMs
                    }

                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: Exception) {
                        if (!isReceiverRunning) break
                        continue
                    }

                    try {
                        handleIncomingPacket(socket, packet)
                    } catch (_: Exception) {
                        // 单包解析/回复异常不影响后续接收循环
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { socket?.close() }
                isReceiverRunning = false
            }
        }
    }

    private fun handleIncomingPacket(recvSocket: MulticastSocket, packet: DatagramPacket) {
        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
        val json = try {
            JSONObject(text)
        } catch (_: Exception) {
            return
        }

        val action = json.optString("action")
        val rawSenderIp = packet.address.hostAddress ?: return
        val senderIp = rawSenderIp.removePrefix("::ffff:")

        // 1. 房间广播通知
        if (action == "wenbox_room_broadcast") {
            val roomId = json.optString("roomId")
            val roomName = json.optString("roomName", "未命名房间")
            val hostDev = json.optString("hostDevice", "主机")
            val needPassword = json.optBoolean("needPassword", false)
            val hostPort = if (json.has("hostPort")) json.optInt("hostPort", 9527) else json.optInt("port", 9527)
            val memberCount = json.optInt("memberCount", 0)
            val hostIpField = json.optString("hostIp").trim()
            // 物理网络直接到达的 senderIp 最具通信可达性，优先用于房间通信
            val hostIp = if (senderIp.isNotBlank() && !senderIp.startsWith("127.")) {
                senderIp
            } else if (hostIpField.isNotBlank()) {
                hostIpField
            } else {
                senderIp
            }

            val key = "$hostIp:$hostPort"
            val r = DiscoveredRoom(
                roomId = roomId,
                roomName = roomName,
                hostDevice = hostDev,
                ip = hostIp,
                port = hostPort,
                needPassword = needPassword,
                memberCount = memberCount,
                lastSeen = System.currentTimeMillis(),
                ips = listOf(hostIp)
            )
            activeRooms[key] = r
            notifyRoomsChanged()
        }
        // 2. 主动探测请求 (Ping): 按来源子网匹配本机网卡单播应答
        else if (action == "wenbox_search_room") {
            val localInterfaces = NetworkUtils.getAllLocalIpAddresses(appContext)
            if (localInterfaces.any { it.ip == senderIp } || senderIp.startsWith("127.")) {
                return
            }
            val matched = NetworkUtils.findMatchingInterface(senderIp, localInterfaces)
            val room = RoomManager.currentRoom
            val replyPayload = if (room != null && room.isActive) {
                JSONObject().apply {
                    put("action", "wenbox_room_broadcast")
                    put("roomId", room.roomId)
                    put("roomName", room.roomName)
                    put("needPassword", room.needPassword)
                    put("hostDevice", room.hostDevice)
                    put("platform", "Android")
                    put("hostIp", matched?.ip ?: room.hostIp)
                    put("port", room.hostPort)
                    put("hostPort", room.hostPort)
                    put("memberCount", RoomManager.getMembers().size)
                }.toString().toByteArray(Charsets.UTF_8)
            } else {
                JSONObject().apply {
                    put("action", "wenbox_discovery")
                    put("device", "${Build.BRAND} ${Build.MODEL}")
                    put("platform", "Android")
                    put("port", broadcasterPort)
                }.toString().toByteArray(Charsets.UTF_8)
            }
            sendUnicastReply(recvSocket, matched, packet.address, packet.port, replyPayload)
        }
        // 3. 房间解散通知 (对端已下线解散，立即从列表剔除)
        else if (action == "wenbox_room_closed") {
            val closedRoomId = json.optString("roomId")
            var changed = false
            val it = activeRooms.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if ((closedRoomId.isNotBlank() && e.value.roomId == closedRoomId) || e.value.ip == senderIp) {
                    it.remove()
                    changed = true
                }
            }
            if (changed) notifyRoomsChanged()
        }
        // 4. 设备发现通知
        else if (action == "wenbox_discovery") {
            if (senderIp.startsWith("127.") || getLocalIpAddresses().contains(senderIp)) {
                return
            }
            val devName = json.optString("device", "未知设备")
            val platform = json.optString("platform", "Android")
            val port = json.optInt("port", 9527)

            val key = "$senderIp:$port"
            val device = PeerDevice(
                name = devName,
                ip = senderIp,
                port = port,
                platform = platform,
                lastSeen = System.currentTimeMillis()
            )
            activeDevices[key] = device
            notifyDevicesChanged()
        }
    }

    private fun sendUnicastReply(
        fallbackSocket: DatagramSocket,
        matched: NetworkInterfaceInfo?,
        targetAddr: InetAddress,
        targetPort: Int,
        payload: ByteArray
    ) {
        var boundSocket: DatagramSocket? = null
        try {
            val sender = if (matched != null) {
                runCatching {
                    DatagramSocket(null).apply {
                        reuseAddress = true
                        broadcast = true
                        NetworkUtils.bindDatagramSocketToInterface(this, matched)
                    }
                }.getOrNull()?.also { boundSocket = it } ?: fallbackSocket
            } else {
                fallbackSocket
            }
            runCatching {
                sender.send(DatagramPacket(payload, payload.size, targetAddr, targetPort))
            }
            // 同时向对端 9528 端口单播回包，防止 Windows/对端临时探测端口已关闭
            if (targetPort != DISCOVERY_PORT) {
                runCatching {
                    sender.send(DatagramPacket(payload, payload.size, targetAddr, DISCOVERY_PORT))
                }
            }
        } finally {
            runCatching { boundSocket?.close() }
        }
    }

    private fun refreshMulticastMemberships(
        socket: MulticastSocket,
        group: InetSocketAddress,
        joined: MutableSet<String>
    ) {
        val currentMap = LinkedHashMap<String, NetworkInterface>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val netIf = interfaces.nextElement()
                if (netIf.isLoopback || !netIf.isUp) continue
                if (NetworkUtils.shouldIgnoreInterface(netIf.name)) continue
                val hasIpv4 = netIf.inetAddresses.asSequence().any { addr ->
                    addr is Inet4Address && !addr.isLoopbackAddress &&
                        NetworkUtils.isUsableIpv4(addr.hostAddress.orEmpty())
                }
                if (hasIpv4) {
                    currentMap[netIf.name] = netIf
                }
            }
        } catch (_: Exception) {}

        val iterator = joined.iterator()
        while (iterator.hasNext()) {
            val name = iterator.next()
            if (!currentMap.containsKey(name)) {
                runCatching {
                    NetworkInterface.getByName(name)?.let { socket.leaveGroup(group, it) }
                }
                iterator.remove()
            }
        }

        for ((name, netIf) in currentMap) {
            if (!joined.contains(name)) {
                val ok = runCatching { socket.joinGroup(group, netIf) }.isSuccess
                if (ok) {
                    joined.add(name)
                }
            }
        }

        if (joined.isEmpty()) {
            @Suppress("DEPRECATION")
            runCatching { socket.joinGroup(group.address) }
        }
    }

    fun startBroadcaster(myPort: Int = 9527) {
        broadcasterPort = myPort
        if (isBroadcasterRunning) return
        isBroadcasterRunning = true

        sendThread = thread(name = "UDP-Send") {
            val deviceName = "${Build.BRAND} ${Build.MODEL}"
            while (isBroadcasterRunning) {
                try {
                    broadcastHeartbeatOnce(myPort, deviceName)
                    pruneExpiredEntries()
                    Thread.sleep(2500)
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                    try {
                        Thread.sleep(1000)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
            isBroadcasterRunning = false
        }
    }

    private fun broadcastHeartbeatOnce(myPort: Int, deviceName: String) {
        val localInterfaces = NetworkUtils.getAllLocalIpAddresses(appContext)
        val devMsg = JSONObject().apply {
            put("action", "wenbox_discovery")
            put("device", deviceName)
            put("platform", "Android")
            put("port", myPort)
        }.toString().toByteArray(Charsets.UTF_8)

        sendAcrossInterfaces(localInterfaces) { devMsg }

        // 如果当前开启了房间（房主模式），逐网卡广播对应网卡的 hostIp
        val room = RoomManager.currentRoom
        if (room != null && room.isActive) {
            val memberCount = RoomManager.getMembers().size
            sendAcrossInterfaces(localInterfaces) { iface ->
                JSONObject().apply {
                    put("action", "wenbox_room_broadcast")
                    put("roomId", room.roomId)
                    put("roomName", room.roomName)
                    put("needPassword", room.needPassword)
                    put("hostDevice", room.hostDevice)
                    put("platform", "Android")
                    put("hostIp", iface?.ip ?: room.hostIp)
                    put("port", room.hostPort)
                    put("hostPort", room.hostPort)
                    put("memberCount", memberCount)
                }.toString().toByteArray(Charsets.UTF_8)
            }

            // 额外向已知在线节点按匹配子网网卡单播发包
            for (dev in activeDevices.values) {
                if (dev.ip.isNotBlank() && !dev.ip.startsWith("127.")) {
                    val matched = NetworkUtils.findMatchingInterface(dev.ip, localInterfaces)
                    val roomMsg = JSONObject().apply {
                        put("action", "wenbox_room_broadcast")
                        put("roomId", room.roomId)
                        put("roomName", room.roomName)
                        put("needPassword", room.needPassword)
                        put("hostDevice", room.hostDevice)
                        put("platform", "Android")
                        put("hostIp", matched?.ip ?: room.hostIp)
                        put("port", room.hostPort)
                        put("hostPort", room.hostPort)
                        put("memberCount", memberCount)
                    }.toString().toByteArray(Charsets.UTF_8)
                    sendUnicastToPeer(matched, dev.ip, roomMsg)
                }
            }
        }
    }

    private fun pruneExpiredEntries() {
        val now = System.currentTimeMillis()
        var changedRooms = false
        val roomIt = activeRooms.entries.iterator()
        while (roomIt.hasNext()) {
            val entry = roomIt.next()
            if (now - entry.value.lastSeen > ENTRY_TIMEOUT_MS) {
                roomIt.remove()
                changedRooms = true
            }
        }
        if (changedRooms) notifyRoomsChanged()

        var changedDevs = false
        val devIt = activeDevices.entries.iterator()
        while (devIt.hasNext()) {
            val entry = devIt.next()
            if (now - entry.value.lastSeen > ENTRY_TIMEOUT_MS) {
                devIt.remove()
                changedDevs = true
            }
        }
        if (changedDevs) notifyDevicesChanged()
    }

    /**
     * 逐网卡独立绑定发送子网广播、受限广播和组播，解决 Android 多网卡（Wi-Fi + 有线直连/共享）下
     * 未绑定 socket 全部走默认路由导致有线网卡收不到包的问题。
     */
    private fun sendAcrossInterfaces(
        localInterfaces: List<NetworkInterfaceInfo>,
        payloadForInterface: (NetworkInterfaceInfo?) -> ByteArray
    ) {
        val limitedBcast = runCatching { InetAddress.getByName("255.255.255.255") }.getOrNull()
        val mcastAddr = runCatching { InetAddress.getByName(MULTICAST_IPV4) }.getOrNull()

        for (iface in localInterfaces) {
            val payload = payloadForInterface(iface)
            val subnetBcast = NetworkUtils.computeBroadcastAddress(iface.ip, iface.prefixLength)
                ?.let { runCatching { InetAddress.getByName(it) }.getOrNull() }

            // 1. 绑定本机网卡 IP（及 Network 句柄）发子网广播与 255.255.255.255
            var dgram: DatagramSocket? = null
            try {
                dgram = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    NetworkUtils.bindDatagramSocketToInterface(this, iface)
                }
                if (subnetBcast != null) {
                    runCatching { dgram.send(DatagramPacket(payload, payload.size, subnetBcast, DISCOVERY_PORT)) }
                }
                if (limitedBcast != null) {
                    runCatching { dgram.send(DatagramPacket(payload, payload.size, limitedBcast, DISCOVERY_PORT)) }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { dgram?.close() }
            }

            // 2. 显式指定出口网卡发送组播 239.255.255.250
            if (mcastAddr != null) {
                var mcastSocket: MulticastSocket? = null
                try {
                    val netIf = NetworkInterface.getByName(iface.name)
                    if (netIf != null) {
                        mcastSocket = MulticastSocket(null).apply {
                            reuseAddress = true
                            broadcast = true
                            timeToLive = 1
                            NetworkUtils.bindDatagramSocketToInterface(this, iface)
                            networkInterface = netIf
                        }
                        runCatching {
                            mcastSocket.send(DatagramPacket(payload, payload.size, mcastAddr, DISCOVERY_PORT))
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    runCatching { mcastSocket?.close() }
                }
            }
        }

        // 兜底：默认路由补发一次（兼容特殊接口）
        var fallback: DatagramSocket? = null
        try {
            fallback = DatagramSocket().apply { broadcast = true }
            val payload = payloadForInterface(localInterfaces.firstOrNull())
            if (limitedBcast != null) {
                runCatching { fallback.send(DatagramPacket(payload, payload.size, limitedBcast, DISCOVERY_PORT)) }
            }
            if (mcastAddr != null) {
                runCatching { fallback.send(DatagramPacket(payload, payload.size, mcastAddr, DISCOVERY_PORT)) }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { fallback?.close() }
        }
    }

    private fun sendUnicastToPeer(matched: NetworkInterfaceInfo?, peerIp: String, payload: ByteArray) {
        var socket: DatagramSocket? = null
        try {
            val addr = InetAddress.getByName(peerIp)
            socket = if (matched != null) {
                runCatching {
                    DatagramSocket(null).apply {
                        reuseAddress = true
                        NetworkUtils.bindDatagramSocketToInterface(this, matched)
                    }
                }.getOrNull() ?: DatagramSocket()
            } else {
                DatagramSocket()
            }
            socket.send(DatagramPacket(payload, payload.size, addr, DISCOVERY_PORT))
        } catch (_: Exception) {
        } finally {
            runCatching { socket?.close() }
        }
    }

    /**
     * 网络变化（插拔拓展坞、开启以太网共享、切换 Wi-Fi）时立即刷新组播成员并触发一次发现/广播。
     */
    fun onNetworkChanged() {
        membershipRefreshNeeded.set(true)
        if (!isReceiverRunning && !isBroadcasterRunning) return
        thread(name = "UDP-NetChangeBurst") {
            try {
                val room = RoomManager.currentRoom
                if (room != null && room.isActive && isBroadcasterRunning) {
                    broadcastHeartbeatOnce(broadcasterPort, "${Build.BRAND} ${Build.MODEL}")
                }
                if (isReceiverRunning) {
                    sendSearchProbeSync()
                }
            } catch (_: Exception) {}
        }
    }

    fun start(myPort: Int = 9527) {
        startReceiver()
        startBroadcaster(myPort)
    }

    fun stopBroadcaster() {
        isBroadcasterRunning = false
        sendThread?.interrupt()
        sendThread = null
    }

    fun stop() {
        isReceiverRunning = false
        isBroadcasterRunning = false
        sendThread?.interrupt()
        recvThread?.interrupt()
        clientProbeThread?.interrupt()
        sendThread = null
        recvThread = null
        clientProbeThread = null
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) {}
        multicastLock = null
        activeDevices.clear()
        activeRooms.clear()
        notifyDevicesChanged()
        notifyRoomsChanged()
    }

    fun broadcastRoomClosed(roomId: String) {
        thread(name = "UDP-RoomClosed") {
            try {
                val msg = JSONObject().apply {
                    put("action", "wenbox_room_closed")
                    put("roomId", roomId)
                }.toString().toByteArray(Charsets.UTF_8)
                val localInterfaces = NetworkUtils.getAllLocalIpAddresses(appContext)
                sendAcrossInterfaces(localInterfaces) { msg }
            } catch (_: Exception) {}
        }
        // 同步从本机缓存中清理
        val it = activeRooms.entries.iterator()
        var changed = false
        while (it.hasNext()) {
            val e = it.next()
            if (e.value.roomId == roomId) {
                it.remove()
                changed = true
            }
        }
        if (changed) notifyRoomsChanged()
    }

    private fun getLocalIpAddresses(): Set<String> {
        val ips = mutableSetOf("127.0.0.1", "localhost")
        NetworkUtils.getAllLocalIpAddresses(appContext).forEach { ips.add(it.ip) }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val netIf = interfaces.nextElement()
                val addrs = netIf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        addr.hostAddress?.let { if (it.isNotBlank()) ips.add(it) }
                    }
                }
            }
        } catch (_: Exception) {}
        return ips
    }

    fun sendSearchProbe() {
        thread(name = "UDP-Probe") {
            sendSearchProbeSync()
        }
    }

    private fun sendSearchProbeSync() {
        try {
            val msg = JSONObject().apply {
                put("action", "wenbox_search_room")
            }.toString().toByteArray(Charsets.UTF_8)
            val localInterfaces = NetworkUtils.getAllLocalIpAddresses(appContext)
            sendAcrossInterfaces(localInterfaces) { msg }
            // 向已知在线节点也单播发送探测
            for (dev in activeDevices.values) {
                if (dev.ip.isNotBlank() && !dev.ip.startsWith("127.")) {
                    val matched = NetworkUtils.findMatchingInterface(dev.ip, localInterfaces)
                    sendUnicastToPeer(matched, dev.ip, msg)
                }
            }
        } catch (_: Exception) {}
    }

    fun registerDevice(name: String, ip: String, port: Int, platform: String = "Windows") {
        val key = "$ip:$port"
        val device = PeerDevice(
            name = name,
            ip = ip,
            port = port,
            platform = platform,
            lastSeen = System.currentTimeMillis()
        )
        activeDevices[key] = device
        notifyDevicesChanged()
    }

    fun getDevices(): List<PeerDevice> = activeDevices.values.toList()

    fun getRooms(): List<DiscoveredRoom> {
        val now = System.currentTimeMillis()
        val localInterfaces = NetworkUtils.getAllLocalIpAddresses(appContext)
        val localIps = getLocalIpAddresses()
        val curRoomId = RoomManager.currentRoom?.roomId
        val it = activeRooms.entries.iterator()
        var changed = false
        while (it.hasNext()) {
            val entry = it.next()
            if (now - entry.value.lastSeen > ENTRY_TIMEOUT_MS) {
                it.remove()
                changed = true
            }
        }
        if (changed) notifyRoomsChanged()

        val filtered = activeRooms.values.filter { room ->
            // 过滤掉本机创建的房间或同机 IP，避免解散后或在同一台机上发现自己
            (curRoomId == null || room.roomId != curRoomId) && !localIps.contains(room.ip)
        }
        return mergeDiscoveredRooms(filtered, localInterfaces)
    }

    /**
     * 合并多网卡发现到的同一个房间，并按本机子网可达性排序（同子网有线/USB 优先），
     * 同时保留所有候选 IP 供入房连接失败时自动回退。
     */
    fun mergeDiscoveredRooms(
        rooms: List<DiscoveredRoom>,
        localInterfaces: List<NetworkInterfaceInfo>
    ): List<DiscoveredRoom> {
        val grouped = LinkedHashMap<String, Pair<DiscoveredRoom, LinkedHashSet<String>>>()
        for (room in rooms) {
            val key = if (room.roomId.isNotBlank()) {
                "id:${room.roomId}:${room.port}"
            } else {
                "host:${room.hostDevice}:${room.roomName}:${room.port}"
            }
            val existing = grouped[key]
            if (existing == null) {
                val ips = LinkedHashSet<String>()
                room.candidateIps().forEach { ips.add(it) }
                grouped[key] = Pair(room, ips)
            } else {
                val (prev, ips) = existing
                room.candidateIps().forEach { ips.add(it) }
                val latest = if (room.lastSeen >= prev.lastSeen) room else prev
                grouped[key] = Pair(
                    prev.copy(
                        roomName = latest.roomName,
                        hostDevice = latest.hostDevice,
                        needPassword = latest.needPassword,
                        memberCount = maxOf(prev.memberCount, room.memberCount),
                        lastSeen = maxOf(prev.lastSeen, room.lastSeen)
                    ),
                    ips
                )
            }
        }
        return grouped.values.map { (room, ipSet) ->
            val sortedIps = ipSet.sortedWith(
                compareByDescending<String> { NetworkUtils.scorePeerIp(it, localInterfaces) }
            )
            val bestIp = sortedIps.firstOrNull() ?: room.ip
            room.copy(ip = bestIp, ips = if (sortedIps.isEmpty()) listOf(bestIp) else sortedIps)
        }.sortedByDescending { it.lastSeen }
    }

    private fun notifyDevicesChanged() {
        onDevicesChangedListener?.invoke(getDevices())
    }

    private fun notifyRoomsChanged() {
        onRoomsChangedListener?.invoke(getRooms())
    }
}
