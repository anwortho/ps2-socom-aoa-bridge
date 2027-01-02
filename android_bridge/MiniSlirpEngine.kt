package com.opticraft.ps2usbbridge

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * MiniSlirpEngine v2.2 — Pure Kotlin user-space Ethernet II / NAT engine (no NDK/root).
 * Handles ARP + DHCP + ICMP + UDP NAT (with DNS redirect & source-IP spoofing) + TCP NAT.
 */
class MiniSlirpEngine(
    private val sendEthFrame: (ByteArray) -> Unit,
    private val log: (String) -> Unit = {},
    redirectDnsIp: String = "67.222.156.250"
) {
    private val gwMac = byteArrayOf(0x52, 0x54, 0x00, 0x12, 0x35, 0x02)
    private val gwIp = byteArrayOf(10, 0, 2, 2)
    private val clientIp = byteArrayOf(10, 0, 2, 15)
    @Volatile private var clientMac = byteArrayOf(0x00, 0x13, 0x15, 0x00, 0x00, 0x01)

    private val pool = Executors.newCachedThreadPool()

    private data class UdpNatEntry(
        val socket: DatagramSocket,
        @Volatile var spoofSrcIp: ByteArray,
        @Volatile var spoofSrcPort: Int,
        @Volatile var isDnsRedirect: Boolean
    )

    private val udpNat = ConcurrentHashMap<Int, UdpNatEntry>()

    val rxFrames = AtomicLong(0)
    val txFrames = AtomicLong(0)
    val dnsRedirects = AtomicLong(0)

    @Volatile
    var redirectDnsIp: String = redirectDnsIp
        set(value) {
            field = value
            tcp.redirectDnsIp = value
        }

    val tcp = MiniSlirpTcp(
        sendIpv4Frame = { srcIp, dstIp, proto, l4 ->
            emitFrame(buildIpv4Frame(srcIp, dstIp, proto, l4))
        },
        clientIp = clientIp,
        log = log,
        redirectDnsIp = redirectDnsIp
    )

    private val legacyKeywords = listOf(
        "scea.com", "playstation.com", "gamespy.com", "openspy.net",
        "socom", "killzone", "sony.com", "easports.com"
    )

    private val redirectedSuffixes = listOf(
        "dnas.playstation.org",
        "pdonline.scea.com",
        "online.scee.com",
        "ps2.online.scea.com",
        "scea.com",
        "scee.com"
    )

    private fun emitFrame(eth: ByteArray) {
        txFrames.incrementAndGet()
        sendEthFrame(eth)
    }

    fun onEthernetFrameFromPs2(frame: ByteArray) {
        if (frame.size < 14) return
        rxFrames.incrementAndGet()
        clientMac = frame.copyOfRange(6, 12)
        val etherType = ((frame[12].toInt() and 0xFF) shl 8) or (frame[13].toInt() and 0xFF)
        when (etherType) {
            0x0806 -> handleArp(frame)
            0x0800 -> handleIpv4(frame)
        }
    }

    private fun handleArp(frame: ByteArray) {
        if (frame.size < 42) return
        val op = ((frame[20].toInt() and 0xFF) shl 8) or (frame[21].toInt() and 0xFF)
        if (op != 1) return
        val targetIp = frame.copyOfRange(38, 42)
        val reply = ByteArray(42)
        System.arraycopy(frame, 6, reply, 0, 6)
        System.arraycopy(gwMac, 0, reply, 6, 6)
        reply[12] = 0x08; reply[13] = 0x06
        reply[14] = 0x00; reply[15] = 0x01
        reply[16] = 0x08; reply[17] = 0x00
        reply[18] = 6; reply[19] = 4
        reply[20] = 0x00; reply[21] = 0x02
        System.arraycopy(gwMac, 0, reply, 22, 6)
        System.arraycopy(targetIp, 0, reply, 28, 4)
        System.arraycopy(frame, 22, reply, 32, 6)
        System.arraycopy(frame, 28, reply, 38, 4)
        emitFrame(reply)
    }

    private fun handleIpv4(frame: ByteArray) {
        if (frame.size < 34) return
        val ihl = (frame[14].toInt() and 0x0F) * 4
        if (ihl < 20 || frame.size < 14 + ihl) return
        val proto = frame[23].toInt() and 0xFF
        val srcIp = frame.copyOfRange(26, 30)
        val dstIp = frame.copyOfRange(30, 34)
        val ipPayloadOff = 14 + ihl
        val totalLen = ((frame[16].toInt() and 0xFF) shl 8) or (frame[17].toInt() and 0xFF)
        val ipEnd = minOf(frame.size, 14 + totalLen)
        if (ipEnd <= ipPayloadOff) return

        when (proto) {
            1 -> handleIcmp(frame, ipPayloadOff, ipEnd, srcIp, dstIp)
            6 -> tcp.handleTcp(frame, ipPayloadOff, ipEnd, dstIp)
            17 -> handleUdp(frame, ipPayloadOff, ipEnd, dstIp)
        }
    }

    private fun handleIcmp(frame: ByteArray, off: Int, end: Int, srcIp: ByteArray, dstIp: ByteArray) {
        if (end - off < 8 || frame[off].toInt() != 8) return
        val icmp = frame.copyOfRange(off, end)
        icmp[0] = 0; icmp[1] = 0
        icmp[2] = 0; icmp[3] = 0
        val csum = ipChecksum(icmp, 0, icmp.size)
        icmp[2] = (csum ushr 8).toByte()
        icmp[3] = (csum and 0xFF).toByte()
        emitFrame(buildIpv4Frame(dstIp, srcIp, 1, icmp))
    }

    private fun handleUdp(frame: ByteArray, off: Int, end: Int, dstIp: ByteArray) {
        if (end - off < 8) return
        val srcPort = ((frame[off].toInt() and 0xFF) shl 8) or (frame[off + 1].toInt() and 0xFF)
        val dstPort = ((frame[off + 2].toInt() and 0xFF) shl 8) or (frame[off + 3].toInt() and 0xFF)
        val payload = frame.copyOfRange(off + 8, end)

        if (srcPort == 68 && dstPort == 67 && payload.size >= 240) {
            handleDhcp(payload)
            return
        }

        var redirected = false
        val effectiveDstIp = if (dstPort == 53) {
            val qname = parseDnsQname(payload)
            val isLegacyPs2 = qname != null && (
                shouldRedirect(qname) ||
                legacyKeywords.any { qname.contains(it) }
            )
            if (isLegacyPs2) {
                redirected = true
                dnsRedirects.incrementAndGet()
                log("SLiRP DNS Revival: $qname -> $redirectDnsIp")
                InetAddress.getByName(redirectDnsIp)
            } else if (qname != null) {
                redirected = true
                log("SLiRP DNS General: $qname -> 8.8.8.8")
                InetAddress.getByName("8.8.8.8")
            } else {
                InetAddress.getByAddress(dstIp)
            }
        } else {
            InetAddress.getByAddress(dstIp)
        }

        val entry = udpNat.computeIfAbsent(srcPort) {
            val s = DatagramSocket()
            val e = UdpNatEntry(
                socket = s,
                spoofSrcIp = dstIp.copyOf(),
                spoofSrcPort = dstPort,
                isDnsRedirect = redirected
            )
            pool.execute {
                val buf = ByteArray(1472)
                try {
                    while (!s.isClosed) {
                        val pkt = DatagramPacket(buf, buf.size)
                        s.receive(pkt)
                        val data = pkt.data.copyOfRange(pkt.offset, pkt.offset + pkt.length)
                        // Spoof original destination IP/port on redirected DNS replies so PS2 accepts them
                        val replyIp = if (e.isDnsRedirect) e.spoofSrcIp else pkt.address.address
                        val replyPort = if (e.isDnsRedirect) e.spoofSrcPort else pkt.port
                        val udp = buildUdpSegment(replyPort, srcPort, data)
                        emitFrame(buildIpv4Frame(replyIp, clientIp, 17, udp))
                    }
                } catch (_: Exception) {
                } finally {
                    udpNat.remove(srcPort)
                }
            }
            e
        }

        // Keep spoof target updated for reused ephemeral source ports
        entry.spoofSrcIp = dstIp.copyOf()
        entry.spoofSrcPort = dstPort
        entry.isDnsRedirect = redirected

        pool.execute {
            runCatching { entry.socket.send(DatagramPacket(payload, payload.size, effectiveDstIp, dstPort)) }
        }
    }

    private fun handleDhcp(req: ByteArray) {
        val msgType = findDhcpOption(req, 53)?.firstOrNull()?.toInt() ?: return
        val replyType = when (msgType) {
            1 -> 2 // OFFER
            3 -> 5 // ACK
            else -> return
        }
        val resp = ByteArray(300)
        resp[0] = 2; resp[1] = 1; resp[2] = 6
        System.arraycopy(req, 4, resp, 4, 4)
        System.arraycopy(clientIp, 0, resp, 16, 4)
        System.arraycopy(gwIp, 0, resp, 20, 4)
        System.arraycopy(req, 28, resp, 28, 16)
        resp[236] = 99; resp[237] = 130.toByte(); resp[238] = 83; resp[239] = 99
        var p = 240
        resp[p++] = 53; resp[p++] = 1; resp[p++] = replyType.toByte()
        resp[p++] = 54; resp[p++] = 4; System.arraycopy(gwIp, 0, resp, p, 4); p += 4
        resp[p++] = 1;  resp[p++] = 4; resp[p++] = 255.toByte(); resp[p++] = 255.toByte(); resp[p++] = 255.toByte(); resp[p++] = 0
        resp[p++] = 3;  resp[p++] = 4; System.arraycopy(gwIp, 0, resp, p, 4); p += 4
        val dnsBytes = InetAddress.getByName(redirectDnsIp).address
        resp[p++] = 6;  resp[p++] = 4; System.arraycopy(dnsBytes, 0, resp, p, 4); p += 4
        resp[p++] = 51; resp[p++] = 4; resp[p++] = 0; resp[p++] = 0; resp[p++] = 0x0E; resp[p++] = 0x10
        resp[p] = 255.toByte()

        val udp = buildUdpSegment(67, 68, resp)
        val bcastIp = byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 255.toByte())
        emitFrame(buildIpv4Frame(gwIp, bcastIp, 17, udp))
        log("SLiRP DHCP ${if (replyType == 2) "OFFER" else "ACK"} -> 10.0.2.15 (DNS $redirectDnsIp)")
    }

    private fun buildUdpSegment(srcPort: Int, dstPort: Int, payload: ByteArray): ByteArray {
        val len = 8 + payload.size
        val seg = ByteArray(len)
        seg[0] = (srcPort ushr 8).toByte(); seg[1] = (srcPort and 0xFF).toByte()
        seg[2] = (dstPort ushr 8).toByte(); seg[3] = (dstPort and 0xFF).toByte()
        seg[4] = (len ushr 8).toByte();     seg[5] = (len and 0xFF).toByte()
        System.arraycopy(payload, 0, seg, 8, payload.size)
        return seg
    }

    private fun buildIpv4Frame(srcIp: ByteArray, dstIp: ByteArray, proto: Int, l4: ByteArray): ByteArray {
        val totalIpLen = 20 + l4.size
        val frame = ByteArray(14 + totalIpLen)
        val mac = clientMac
        System.arraycopy(mac, 0, frame, 0, 6)
        System.arraycopy(gwMac, 0, frame, 6, 6)
        frame[12] = 0x08; frame[13] = 0x00
        frame[14] = 0x45; frame[15] = 0
        frame[16] = (totalIpLen ushr 8).toByte()
        frame[17] = (totalIpLen and 0xFF).toByte()
        frame[20] = 0x40; frame[21] = 0
        frame[22] = 64
        frame[23] = proto.toByte()
        System.arraycopy(srcIp, 0, frame, 26, 4)
        System.arraycopy(dstIp, 0, frame, 30, 4)
        val csum = ipChecksum(frame, 14, 20)
        frame[24] = (csum ushr 8).toByte()
        frame[25] = (csum and 0xFF).toByte()
        System.arraycopy(l4, 0, frame, 34, l4.size)
        return frame
    }

    private fun ipChecksum(buf: ByteArray, off: Int, len: Int): Int {
        var sum = 0
        var i = off
        while (i < off + len - 1) {
            sum += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
            i += 2
        }
        if ((len and 1) == 1) sum += (buf[off + len - 1].toInt() and 0xFF) shl 8
        while ((sum ushr 16) != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
        return sum.inv() and 0xFFFF
    }

    private fun findDhcpOption(pkt: ByteArray, code: Int): ByteArray? {
        var i = 240
        while (i < pkt.size) {
            val opt = pkt[i++].toInt() and 0xFF
            if (opt == 255) return null
            if (opt == 0) continue
            if (i >= pkt.size) return null
            val len = pkt[i++].toInt() and 0xFF
            if (i + len > pkt.size) return null
            if (opt == code) return pkt.copyOfRange(i, i + len)
            i += len
        }
        return null
    }

    private fun parseDnsQname(data: ByteArray): String? {
        if (data.size < 13) return null
        var i = 12
        val sb = StringBuilder()
        while (i < data.size) {
            val len = data[i++].toInt() and 0xFF
            if (len == 0) break
            if ((len and 0xC0) != 0 || i + len > data.size) return null
            if (sb.isNotEmpty()) sb.append('.')
            sb.append(String(data, i, len, Charsets.US_ASCII))
            i += len
        }
        return sb.toString().lowercase()
    }

    private fun shouldRedirect(qname: String): Boolean =
        redirectedSuffixes.any { qname == it || qname.endsWith(".$it") }

    fun closeAll() {
        udpNat.values.forEach { runCatching { it.socket.close() } }
        udpNat.clear()
        tcp.closeAll()
    }
}
