package com.landrop.utils

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * 将出站 TCP Socket 显式绑定到指定本机网卡 IP（用于以太网共享 / USB 共享 / 热点等无 ConnectivityManager.Network 句柄的场景），
 * 避免多网卡或 VPN 环境下流量走错出口。
 * 实现 equals/hashCode 以配合 OkHttp ConnectionPool 按本机源 IP 隔离连接池。
 */
class LocalAddressSocketFactory(private val bindAddress: InetAddress) : SocketFactory() {

    override fun createSocket(): Socket {
        val socket = Socket()
        socket.bind(InetSocketAddress(bindAddress, 0))
        return socket
    }

    override fun createSocket(host: String, port: Int): Socket {
        val socket = createSocket()
        socket.connect(InetSocketAddress(host, port))
        return socket
    }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket {
        val socket = Socket()
        socket.bind(InetSocketAddress(localHost, localPort))
        socket.connect(InetSocketAddress(host, port))
        return socket
    }

    override fun createSocket(host: InetAddress, port: Int): Socket {
        val socket = createSocket()
        socket.connect(InetSocketAddress(host, port))
        return socket
    }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket {
        val socket = Socket()
        socket.bind(InetSocketAddress(localAddress, localPort))
        socket.connect(InetSocketAddress(address, port))
        return socket
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LocalAddressSocketFactory) return false
        return bindAddress == other.bindAddress
    }

    override fun hashCode(): Int = bindAddress.hashCode()
}
