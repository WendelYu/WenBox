package com.landrop.utils

import com.landrop.model.DiscoveredRoom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

import java.net.InetAddress
import java.net.ServerSocket

class NetworkUtilsTest {

    @Test
    fun ignoresCellularClatVpnAndDummyInterfaces() {
        val ignored = listOf(
            "lo", "dummy0", "rmnet0", "rmnet_data0", "v4-rmnet_data0",
            "rev_rmnet0", "clat4", "ccmni0", "pdp0", "seth_lte0",
            "epdg0", "ims0", "tun0", "tap0", "sit0", "docker0"
        )
        ignored.forEach { name ->
            assertTrue("Expected $name to be ignored", NetworkUtils.shouldIgnoreInterface(name))
        }

        val kept = listOf("eth0", "enx00e04c6801", "tether_eth0", "usb0", "rndis0", "ncm0", "wlan0", "ap0", "swlan0")
        kept.forEach { name ->
            assertFalse("Expected $name to be kept", NetworkUtils.shouldIgnoreInterface(name))
        }
    }

    @Test
    fun classifiesAndPrioritizesEthernetAndUsbAheadOfWifi() {
        val wifiMeta = NetworkUtils.parseInterfaceMeta("wlan0", "192.168.1.25")
        val hotspotMeta = NetworkUtils.parseInterfaceMeta("ap0", "192.168.43.1")
        val usbMeta = NetworkUtils.parseInterfaceMeta("usb0", "192.168.42.129")
        val ethMeta = NetworkUtils.parseInterfaceMeta("eth0", "192.168.181.1")
        val transportEthMeta = NetworkUtils.parseInterfaceMeta("usb1", "169.254.10.2", isEthernetTransport = true)

        assertEquals(InterfaceType.WIFI, wifiMeta.second)
        assertEquals(InterfaceType.HOTSPOT, hotspotMeta.second)
        assertEquals(InterfaceType.USB, usbMeta.second)
        assertEquals(InterfaceType.ETHERNET, ethMeta.second)
        assertEquals(InterfaceType.ETHERNET, transportEthMeta.second)

        val sorted = NetworkUtils.sortInterfaces(
            listOf(
                NetworkInterfaceInfo("wlan0", wifiMeta.first, "192.168.1.25", wifiMeta.second, 24),
                NetworkInterfaceInfo("ap0", hotspotMeta.first, "192.168.43.1", hotspotMeta.second, 24),
                NetworkInterfaceInfo("usb0", usbMeta.first, "192.168.42.129", usbMeta.second, 24),
                NetworkInterfaceInfo("eth0", ethMeta.first, "192.168.181.1", ethMeta.second, 24)
            )
        )
        assertEquals(listOf("eth0", "usb0", "ap0", "wlan0"), sorted.map { it.name })
    }

    @Test
    fun computesLinkLocalAndSubnetBroadcastsCorrectly() {
        assertEquals(16, NetworkUtils.effectivePrefixLength("169.254.18.3", 24))
        assertEquals("169.254.255.255", NetworkUtils.computeBroadcastAddress("169.254.18.3", 24))
        assertEquals("192.168.42.255", NetworkUtils.computeBroadcastAddress("192.168.42.129", 24))
        assertEquals("10.20.255.255", NetworkUtils.computeBroadcastAddress("10.20.1.2", 16))
    }

    @Test
    fun matchesTargetPeerToSameSubnetAndPrefersWiredInterface() {
        val ethTether = NetworkInterfaceInfo("eth0", "eth", "192.168.181.129", InterfaceType.ETHERNET, 24)
        val ethLinkLocal = NetworkInterfaceInfo("eth1", "eth1", "169.254.18.3", InterfaceType.ETHERNET, 16)
        val wifi = NetworkInterfaceInfo("wlan0", "wifi", "192.168.1.10", InterfaceType.WIFI, 24)
        val interfaces = listOf(wifi, ethTether, ethLinkLocal)

        val matchedTether = NetworkUtils.findMatchingInterface("192.168.181.50", interfaces)
        assertNotNull(matchedTether)
        assertEquals("eth0", matchedTether?.name)

        val matchedLinkLocal = NetworkUtils.findMatchingInterface("169.254.207.8", interfaces)
        assertNotNull(matchedLinkLocal)
        assertEquals("eth1", matchedLinkLocal?.name)

        assertNull(NetworkUtils.findMatchingInterface("10.99.0.1", interfaces))
    }

    @Test
    fun mergesMultiNicDiscoveredRoomsAndPrefersWiredSubnetIp() {
        val localInterfaces = listOf(
            NetworkInterfaceInfo("eth0", "eth", "192.168.181.129", InterfaceType.ETHERNET, 24),
            NetworkInterfaceInfo("wlan0", "wifi", "192.168.1.10", InterfaceType.WIFI, 24)
        )
        val rooms = listOf(
            DiscoveredRoom(
                roomId = "room-win-1",
                roomName = "WinPC的房间",
                hostDevice = "WinPC",
                ip = "192.168.99.20",
                port = 9527,
                needPassword = false,
                memberCount = 1,
                lastSeen = 1000L
            ),
            DiscoveredRoom(
                roomId = "room-win-1",
                roomName = "WinPC的房间",
                hostDevice = "WinPC",
                ip = "192.168.181.50",
                port = 9527,
                needPassword = false,
                memberCount = 2,
                lastSeen = 2000L
            )
        )

        val merged = UdpDiscoveryManager.mergeDiscoveredRooms(rooms, localInterfaces)
        assertEquals(1, merged.size)
        assertEquals("192.168.181.50", merged[0].ip)
        assertEquals(listOf("192.168.181.50", "192.168.99.20"), merged[0].candidateIps())
        assertEquals(2, merged[0].memberCount)
    }

    @Test
    fun rejectsUnusableIpv4Addresses() {
        assertFalse(NetworkUtils.isUsableIpv4("127.0.0.1"))
        assertFalse(NetworkUtils.isUsableIpv4("0.0.0.0"))
        assertFalse(NetworkUtils.isUsableIpv4("224.0.0.1"))
        assertFalse(NetworkUtils.isUsableIpv4("239.255.255.250"))
        assertFalse(NetworkUtils.isUsableIpv4("255.255.255.255"))
        assertFalse(NetworkUtils.isUsableIpv4("not-an-ip"))

        assertTrue(NetworkUtils.isUsableIpv4("192.168.42.129"))
        assertTrue(NetworkUtils.isUsableIpv4("169.254.18.3"))
        assertTrue(NetworkUtils.isUsableIpv4("10.0.0.2"))
    }

    @Test
    fun parsesManualHostEndpointsCleanly() {
        assertEquals(Pair("192.168.181.50", 9527), NetworkUtils.parseManualHostEndpoint("192.168.181.50"))
        assertEquals(Pair("169.254.18.3", 9527), NetworkUtils.parseManualHostEndpoint("http://169.254.18.3:9527/"))
        assertEquals(Pair("10.0.0.8", 8080), NetworkUtils.parseManualHostEndpoint("10.0.0.8:8080"))
        assertEquals(Pair("127.0.0.1", 9527), NetworkUtils.parseManualHostEndpoint("http://127.0.0.1"))
        assertNull(NetworkUtils.parseManualHostEndpoint(""))
        assertNull(NetworkUtils.parseManualHostEndpoint("http://example.com:9527"))
        assertNull(NetworkUtils.parseManualHostEndpoint("255.255.255.255"))
        assertNull(NetworkUtils.parseManualHostEndpoint("192.168.1.1:99999"))
    }

    @Test
    fun probesLocalTcpServerAndReportsReachability() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val ok = NetworkUtils.probeTcpEndpoint("127.0.0.1", server.localPort, context = null, timeoutMs = 1500)
            assertTrue("Expected loopback server to be reachable: ${ok.detail}", ok.reachable)
            assertEquals(server.localPort, ok.port)
        }
        val closed = NetworkUtils.probeTcpEndpoint("127.0.0.1", 1, context = null, timeoutMs = 500)
        assertFalse(closed.reachable)
    }

    @Test
    fun localAddressSocketFactoryBindsSourceAddressAndSupportsEquality() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val f1 = LocalAddressSocketFactory(loopback)
        val f2 = LocalAddressSocketFactory(InetAddress.getByName("127.0.0.1"))
        val f3 = LocalAddressSocketFactory(InetAddress.getByName("127.0.0.2"))
        assertEquals(f1, f2)
        assertEquals(f1.hashCode(), f2.hashCode())
        assertFalse(f1 == f3)

        ServerSocket(0, 1, loopback).use { server ->
            f1.createSocket().use { socket ->
                assertEquals(loopback, socket.localAddress)
                socket.connect(java.net.InetSocketAddress(loopback, server.localPort), 1500)
                assertTrue(socket.isConnected)
                assertEquals(loopback, socket.localAddress)
            }
        }
    }
}
