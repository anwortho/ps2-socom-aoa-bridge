package com.opticraft.ps2usbbridge

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Pure-Kotlin minimal TCP NAT state machine for MiniSlirpEngine.
 * Required for PS2 DNAS authentication (TCP 443) and HTTP patch downloads (TCP 80).
 *
 * Thread-safe per session; segments downstream payloads to MSS <= 1360 bytes so full
 * Ethernet II + IPv4 + TCP frames fit cleanly inside usb_aoa.irx AOA_MAX_XFER_SIZE (1536 B).
 */
class MiniSlirpTcp(
    private val sendIpv4Frame: (srcIp: ByteArray, dstIp: ByteArray, proto: Int, l4: ByteArray) -> Unit,
    private val clientIp: ByteArray,
    private val log: (String) -> Unit = {},
    @Volatile var redirectDnsIp: String = "67.222.156.250"
) {
    private val pool = Executors.newCachedThreadPool()
    private val sessions = ConcurrentHashMap<String, TcpSession>()

    private data class TcpSession(
        val key: String,
        val srcPort: Int,
        val dstPort: Int,
        val remoteIp: ByteArray,
        val socket: Socket,
        var mySeq: Long,
        var peerAck: Long,
        @Volatile var closed: Boolean = false
    )

    companion object {
        private const val FLAG_FIN = 0x01
        private const val FLAG_SYN = 0x02
        private const val FLAG_RST = 0x04
        private const val FLAG_PSH = 0x08
        private const val FLAG_ACK = 0x10
        private const val MAX_TCP_SEGMENT = 1360
    }

    fun handleTcp(frame: ByteArray, off: Int, end: Int, dstIp: ByteArray) {
        if (end - off < 20) return
        val srcPort = readU16(frame, off)
        val dstPort = readU16(frame, off + 2)
        val seq = readU32(frame, off + 4)
        val dataOff = ((frame[off + 12].toInt() ushr 4) and 0x0F) * 4
        if (dataOff < 20 || off + dataOff > end) return
        val flags = frame[off + 13].toInt() and 0xFF
        val payload = frame.copyOfRange(off + dataOff, end)
        val key = "${ipKey(dstIp)}:$srcPort->$dstPort"

        if ((flags and FLAG_RST) != 0) {
            closeSession(key, sendRst = false)
            return
        }

        if ((flags and FLAG_SYN) != 0 && (flags and FLAG_ACK) == 0) {
            openSession(key, srcPort, dstPort, dstIp, seq)
            return
        }

        val session = sessions[key] ?: return

        if (payload.isNotEmpty()) {
            var accept = false
            synchronized(session) {
                if (seq == session.peerAck) {
                    session.peerAck = (seq + payload.size) and 0xFFFFFFFFL
                    accept = true
                }
                sendTcpSegmentLocked(session, FLAG_ACK, ByteArray(0))
            }
            if (accept) {
                pool.execute {
                    runCatching {
                        session.socket.getOutputStream().write(payload)
                        session.socket.getOutputStream().flush()
                    }.onFailure {
                        closeSession(key, sendRst = true)
                    }
                }
            }
        }

        if ((flags and FLAG_FIN) != 0) {
            synchronized(session) {
                session.peerAck = (session.peerAck + 1) and 0xFFFFFFFFL
                sendTcpSegmentLocked(session, FLAG_FIN or FLAG_ACK, ByteArray(0))
            }
            closeSession(key, sendRst = false)
        }
    }

    private fun openSession(key: String, srcPort: Int, dstPort: Int, dstIp: ByteArray, clientIsn: Long) {
        closeSession(key, sendRst = false)
        val peerAck = (clientIsn + 1) and 0xFFFFFFFFL
        pool.execute {
            try {
                val targetAddr = InetAddress.getByAddress(dstIp)
                val sock = Socket()
                sock.connect(InetSocketAddress(targetAddr, dstPort), 12000)
                sock.tcpNoDelay = true
                sock.soTimeout = 0

                val session = TcpSession(
                    key = key,
                    srcPort = srcPort,
                    dstPort = dstPort,
                    remoteIp = dstIp.copyOf(),
                    socket = sock,
                    mySeq = 0x1000L,
                    peerAck = peerAck
                )
                sessions[key] = session
                synchronized(session) {
                    sendTcpSegmentLocked(session, FLAG_SYN or FLAG_ACK, ByteArray(0))
                    session.mySeq = (session.mySeq + 1) and 0xFFFFFFFFL
                }
                log("SLiRP TCP open $key")

                val buf = ByteArray(MAX_TCP_SEGMENT)
                val input = sock.getInputStream()
                while (!session.closed) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    val chunk = buf.copyOf(n)
                    val stillOpen = synchronized(session) {
                        if (session.closed) {
                            false
                        } else {
                            sendTcpSegmentLocked(session, FLAG_PSH or FLAG_ACK, chunk)
                            session.mySeq = (session.mySeq + n) and 0xFFFFFFFFL
                            true
                        }
                    }
                    if (!stillOpen) break
                }
                synchronized(session) {
                    if (!session.closed) {
                        sendTcpSegmentLocked(session, FLAG_FIN or FLAG_ACK, ByteArray(0))
                        session.mySeq = (session.mySeq + 1) and 0xFFFFFFFFL
                    }
                }
            } catch (e: Exception) {
                log("SLiRP TCP connect failed $key: ${e.message}")
                sendRawRst(dstIp, srcPort, dstPort, 0L, peerAck)
            } finally {
                closeSession(key, sendRst = false)
            }
        }
    }

    private fun sendRawRst(remoteIp: ByteArray, srcPort: Int, dstPort: Int, seq: Long, ack: Long) {
        val seg = ByteArray(20)
        writeU16(seg, 0, dstPort)
        writeU16(seg, 2, srcPort)
        writeU32(seg, 4, seq)
        writeU32(seg, 8, ack)
        seg[12] = 0x50.toByte()
        seg[13] = (FLAG_RST or FLAG_ACK).toByte()
        writeU16(seg, 14, 0)
        val csum = tcpChecksum(remoteIp, clientIp, seg)
        writeU16(seg, 16, csum)
        runCatching { sendIpv4Frame(remoteIp, clientIp, 6, seg) }
    }

    private fun sendTcpSegmentLocked(session: TcpSession, flags: Int, payload: ByteArray) {
        val seg = ByteArray(20 + payload.size)
        writeU16(seg, 0, session.dstPort)
        writeU16(seg, 2, session.srcPort)
        writeU32(seg, 4, session.mySeq)
        writeU32(seg, 8, session.peerAck)
        seg[12] = 0x50.toByte()
        seg[13] = flags.toByte()
        writeU16(seg, 14, 16384)
        if (payload.isNotEmpty()) System.arraycopy(payload, 0, seg, 20, payload.size)
        val csum = tcpChecksum(session.remoteIp, clientIp, seg)
        writeU16(seg, 16, csum)
        sendIpv4Frame(session.remoteIp, clientIp, 6, seg)
    }

    private fun closeSession(key: String, sendRst: Boolean) {
        val s = sessions.remove(key) ?: return
        synchronized(s) {
            if (sendRst && !s.closed) {
                runCatching { sendTcpSegmentLocked(s, FLAG_RST or FLAG_ACK, ByteArray(0)) }
            }
            s.closed = true
        }
        runCatching { s.socket.close() }
    }

    fun closeAll() {
        sessions.keys.toList().forEach { closeSession(it, sendRst = false) }
    }

    private fun tcpChecksum(srcIp: ByteArray, dstIp: ByteArray, tcpSeg: ByteArray): Int {
        var sum = 0
        sum += readU16(srcIp, 0) + readU16(srcIp, 2)
        sum += readU16(dstIp, 0) + readU16(dstIp, 2)
        sum += 6
        sum += tcpSeg.size
        var i = 0
        while (i < tcpSeg.size - 1) {
            sum += readU16(tcpSeg, i)
            i += 2
        }
        if ((tcpSeg.size and 1) == 1) sum += (tcpSeg[tcpSeg.size - 1].toInt() and 0xFF) shl 8
        while ((sum ushr 16) != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
        return sum.inv() and 0xFFFF
    }

    private fun ipKey(ip: ByteArray): String =
        "${ip[0].toInt() and 0xFF}.${ip[1].toInt() and 0xFF}.${ip[2].toInt() and 0xFF}.${ip[3].toInt() and 0xFF}"

    private fun readU16(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    private fun readU32(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFF) shl 24) or
        ((b[o + 1].toLong() and 0xFF) shl 16) or
        ((b[o + 2].toLong() and 0xFF) shl 8) or
        (b[o + 3].toLong() and 0xFF)

    private fun writeU16(b: ByteArray, o: Int, v: Int) {
        b[o] = ((v ushr 8) and 0xFF).toByte()
        b[o + 1] = (v and 0xFF).toByte()
    }

    private fun writeU32(b: ByteArray, o: Int, v: Long) {
        b[o] = ((v ushr 24) and 0xFF).toByte()
        b[o + 1] = ((v ushr 16) and 0xFF).toByte()
        b[o + 2] = ((v ushr 8) and 0xFF).toByte()
        b[o + 3] = (v and 0xFF).toByte()
    }
}
