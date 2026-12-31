package com.opticraft.ps2usbbridge

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets

/**
 * Lightweight 1.8.9 (Netty, protocol 47) server list ping.
 * Converts the JSON status response into a 1.2.5 (pre-Netty) 0xFF kick packet
 * formatted as: "MOTD§online§max" (UTF-16BE).
 */
object Netty189Ping {

    fun ping(host: String, port: Int, timeoutMs: Int = 10000): ByteArray? {
        var sock: Socket? = null
        return try {
            sock = Socket()
            sock.tcpNoDelay = true
            sock.soTimeout = timeoutMs
            sock.connect(InetSocketAddress(host, port), timeoutMs)

            val out = DataOutputStream(sock.getOutputStream())
            val inp = DataInputStream(sock.getInputStream())

            // Handshake (id=0x00, proto=47, host, port, nextState=1 status)
            val hs = ByteArrayOutputStream()
            writeVarInt(hs, 0x00)
            writeVarInt(hs, 47)
            writeString(hs, host)
            hs.write((port ushr 8) and 0xFF)
            hs.write(port and 0xFF)
            writeVarInt(hs, 1)
            sendPacket(out, hs.toByteArray())

            // Status Request (id=0x00)
            sendPacket(out, byteArrayOf(0x00))

            // Status Response (id=0x00, json)
            val pktLen = readVarInt(inp)
            if (pktLen <= 0 || pktLen > 262144) return null
            val pid = readVarInt(inp)
            if (pid != 0x00) return null
            val jsonStr = readString(inp)

            val obj = JSONObject(jsonStr)
            val motd = extractText(obj.opt("description"))
                .replace('\n', ' ')
                .replace('§', ' ')
                .trim()
                .ifEmpty { "Minecraft 1.8.9 Server" }
                .take(80)

            val players = obj.optJSONObject("players")
            val online = players?.optInt("online", 0) ?: 0
            val max = players?.optInt("max", 20) ?: 20

            encode125Kick("$motd\u00A7$online\u00A7$max")
        } catch (_: Exception) {
            null
        } finally {
            try { sock?.close() } catch (_: IOException) {}
        }
    }

    private fun extractText(node: Any?): String {
        return when (node) {
            null -> ""
            is String -> node
            is JSONObject -> {
                val sb = StringBuilder()
                sb.append(node.optString("text", ""))
                val extra = node.optJSONArray("extra")
                if (extra != null) {
                    for (i in 0 until extra.length()) {
                        sb.append(extractText(extra.opt(i)))
                    }
                }
                sb.toString()
            }
            is JSONArray -> {
                val sb = StringBuilder()
                for (i in 0 until node.length()) {
                    sb.append(extractText(node.opt(i)))
                }
                sb.toString()
            }
            else -> node.toString()
        }
    }

    private fun encode125Kick(text: String): ByteArray {
        val utf16 = text.toByteArray(StandardCharsets.UTF_16BE)
        val out = ByteArrayOutputStream(3 + utf16.size)
        out.write(0xFF)
        out.write((text.length ushr 8) and 0xFF)
        out.write(text.length and 0xFF)
        out.write(utf16)
        return out.toByteArray()
    }

    private fun sendPacket(out: DataOutputStream, payload: ByteArray) {
        val lenBuf = ByteArrayOutputStream(5)
        writeVarInt(lenBuf, payload.size)
        out.write(lenBuf.toByteArray())
        out.write(payload)
        out.flush()
    }

    private fun writeString(out: ByteArrayOutputStream, s: String) {
        val b = s.toByteArray(StandardCharsets.UTF_8)
        writeVarInt(out, b.size)
        out.write(b)
    }

    private fun readString(inp: DataInputStream): String {
        val n = readVarInt(inp)
        if (n < 0 || n > 262144) throw IOException("Bad string len")
        val b = ByteArray(n)
        inp.readFully(b)
        return String(b, StandardCharsets.UTF_8)
    }

    private fun writeVarInt(out: ByteArrayOutputStream, value: Int) {
        var v = value
        while (true) {
            if ((v and 0x7F.inv()) == 0) { out.write(v); return }
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
    }

    private fun readVarInt(inp: DataInputStream): Int {
        var numRead = 0
        var result = 0
        while (true) {
            val read = inp.read()
            if (read < 0) throw IOException("EOF")
            result = result or ((read and 0x7F) shl (7 * numRead))
            numRead++
            if (numRead > 5) throw IOException("VarInt too big")
            if ((read and 0x80) == 0) break
        }
        return result
    }
}
