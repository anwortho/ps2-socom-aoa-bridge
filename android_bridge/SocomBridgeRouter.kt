package com.opticraft.ps2usbbridge

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * SocomBridgeRouter v2.1 — Universal PS2 AOA USB router.
 * Supports both:
 *   1. Socket mode (CMD_CONNECT_TCP / CMD_CONNECT_UDP / CMD_DATA)
 *   2. Raw Ethernet mode (CMD_RAW_ETH -> MiniSlirpEngine + DNS redirect)
 */
class SocomBridgeRouter(
    private val sendToUsb: (cmd: Byte, socketId: Int, payload: ByteArray) -> Unit,
    private val log: (String) -> Unit = {},
    @Volatile var redirectDnsIp: String = "67.222.156.250"
) {
    private val pool = Executors.newCachedThreadPool()
    private val tcpSockets = ConcurrentHashMap<Int, Socket>()
    private val udpSockets = ConcurrentHashMap<Int, DatagramSocket>()
    private val udpTargets = ConcurrentHashMap<Int, InetSocketAddress>()

    val slirp = MiniSlirpEngine(
        sendEthFrame = { eth ->
            sendToUsb(BridgeProtocol.CMD_RAW_ETH, BridgeProtocol.SOCKET_BROADCAST, eth)
        },
        log = log,
        redirectDnsIp = redirectDnsIp
    )

    private val redirectedSuffixes = listOf(
        "dnas.playstation.org",
        "pdonline.scea.com",
        "online.scee.com",
        "ps2.online.scea.com"
    )

    fun resolveHostForSocom(host: String): String {
        val lower = host.lowercase().trimEnd('.')
        return if (redirectedSuffixes.any { lower == it || lower.endsWith(".$it") }) {
            log("DNS Redirect: $host -> $redirectDnsIp")
            redirectDnsIp
        } else {
            host
        }
    }

    fun handleFrame(frame: BridgeProtocol.Frame) {
        when (frame.cmd) {
            BridgeProtocol.CMD_PING -> sendToUsb(BridgeProtocol.CMD_PONG, frame.socketId, frame.payload)
            BridgeProtocol.CMD_SET_DNS -> {
                val ip = String(frame.payload, Charsets.US_ASCII).trim()
                if (ip.isNotEmpty()) {
                    redirectDnsIp = ip
                    slirp.redirectDnsIp = ip
                    log("Redirect DNS updated to: $ip")
                }
            }
            BridgeProtocol.CMD_CONNECT_TCP -> handleConnectTcp(frame)
            BridgeProtocol.CMD_CONNECT_UDP -> handleConnectUdp(frame)
            BridgeProtocol.CMD_DATA -> handleData(frame)
            BridgeProtocol.CMD_CLOSE -> closeSocket(frame.socketId)
            BridgeProtocol.CMD_RAW_ETH -> slirp.onEthernetFrameFromPs2(frame.payload)
            BridgeProtocol.CMD_DNS_QUERY -> handleDnsQuery(frame)
        }
    }

    private fun handleConnectTcp(frame: BridgeProtocol.Frame) {
        val req = BridgeProtocol.decodeConnectPayload(frame.payload)
        if (req == null) {
            sendToUsb(BridgeProtocol.CMD_CONNECT_ERR, frame.socketId, ByteArray(0))
            return
        }
        closeSocket(frame.socketId)
        pool.execute {
            try {
                val targetHost = resolveHostForSocom(req.host)
                val sock = Socket()
                sock.connect(InetSocketAddress(targetHost, req.port), 15000)
                sock.soTimeout = 0
                sock.tcpNoDelay = true
                tcpSockets[frame.socketId] = sock
                sendToUsb(BridgeProtocol.CMD_CONNECT_OK, frame.socketId, ByteArray(0))
                log("TCP #${frame.socketId} connected -> $targetHost:${req.port}")

                val buf = ByteArray(1024)
                val input = sock.getInputStream()
                while (tcpSockets[frame.socketId] === sock) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    sendToUsb(BridgeProtocol.CMD_DATA, frame.socketId, buf.copyOf(n))
                }
            } catch (e: Exception) {
                log("TCP #${frame.socketId} error: ${e.message}")
                sendToUsb(BridgeProtocol.CMD_CONNECT_ERR, frame.socketId, ByteArray(0))
            } finally {
                closeSocket(frame.socketId)
            }
        }
    }

    private fun handleConnectUdp(frame: BridgeProtocol.Frame) {
        val req = BridgeProtocol.decodeConnectPayload(frame.payload)
        if (req == null) {
            sendToUsb(BridgeProtocol.CMD_CONNECT_ERR, frame.socketId, ByteArray(0))
            return
        }
        closeSocket(frame.socketId)
        pool.execute {
            try {
                val targetHost = resolveHostForSocom(req.host)
                val addr = InetAddress.getByName(targetHost)
                val sock = DatagramSocket()
                udpSockets[frame.socketId] = sock
                udpTargets[frame.socketId] = InetSocketAddress(addr, req.port)
                sendToUsb(BridgeProtocol.CMD_CONNECT_OK, frame.socketId, ByteArray(0))
                log("UDP #${frame.socketId} ready -> $targetHost:${req.port}")

                val buf = ByteArray(1400)
                while (udpSockets[frame.socketId] === sock) {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    sendToUsb(
                        BridgeProtocol.CMD_DATA,
                        frame.socketId,
                        pkt.data.copyOfRange(pkt.offset, pkt.offset + pkt.length)
                    )
                }
            } catch (e: Exception) {
                log("UDP #${frame.socketId} error: ${e.message}")
                sendToUsb(BridgeProtocol.CMD_CONNECT_ERR, frame.socketId, ByteArray(0))
            } finally {
                closeSocket(frame.socketId)
            }
        }
    }

    private fun handleData(frame: BridgeProtocol.Frame) {
        val tcp = tcpSockets[frame.socketId]
        if (tcp != null) {
            pool.execute {
                runCatching {
                    tcp.getOutputStream().write(frame.payload)
                    tcp.getOutputStream().flush()
                }.onFailure { closeSocket(frame.socketId) }
            }
            return
        }
        val udp = udpSockets[frame.socketId]
        val target = udpTargets[frame.socketId]
        if (udp != null && target != null) {
            pool.execute {
                runCatching { udp.send(DatagramPacket(frame.payload, frame.payload.size, target)) }
            }
        }
    }

    private fun handleDnsQuery(frame: BridgeProtocol.Frame) {
        pool.execute {
            try {
                DatagramSocket().use { sock ->
                    sock.soTimeout = 4000
                    val target = InetAddress.getByName(redirectDnsIp)
                    sock.send(DatagramPacket(frame.payload, frame.payload.size, target, 53))
                    val buf = ByteArray(512)
                    val resp = DatagramPacket(buf, buf.size)
                    sock.receive(resp)
                    sendToUsb(
                        BridgeProtocol.CMD_DNS_RESP,
                        frame.socketId,
                        resp.data.copyOfRange(resp.offset, resp.offset + resp.length)
                    )
                }
            } catch (e: Exception) {
                log("DNS proxy error: ${e.message}")
            }
        }
    }

    fun closeSocket(socketId: Int) {
        tcpSockets.remove(socketId)?.let { runCatching { it.close() } }
        udpSockets.remove(socketId)?.let { runCatching { it.close() } }
        udpTargets.remove(socketId)
    }

    fun closeAll() {
        tcpSockets.keys.toList().forEach { closeSocket(it) }
        udpSockets.keys.toList().forEach { closeSocket(it) }
        slirp.closeAll()
    }
}
