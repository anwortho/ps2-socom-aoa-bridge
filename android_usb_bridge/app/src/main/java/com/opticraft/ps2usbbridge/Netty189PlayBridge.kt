package com.opticraft.ps2usbbridge

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Lightweight 1.2.5 (protocol 29, pre-Netty) <-> 1.8.9 (protocol 47, Netty) bridge.
 * Built with Android stdlib only (no extra dependencies) to run smoothly on 1 GB RAM devices
 * such as Orange Neva Sparkle and Redmi 13C.
 *
 * MVP scope: offline-mode login, SetCompression, KeepAlive, Chat, Position/Look,
 * Spawn, Health, Respawn, Chunks (+Add nibbles), Block Change, Multi Block Change,
 * Digging, Block Placement, Held Slot, Animation, Entity Action, Use Entity, Tab List.
 */
class Netty189PlayBridge(
    private val socketId: Int,
    private val host: String,
    private val port: Int,
    private val sendToPs2: (ByteArray) -> Unit,
    private val onClosed: () -> Unit
) {
    private val running = AtomicBoolean(false)
    private var serverSock: Socket? = null
    private var serverIn: DataInputStream? = null
    private var serverOut: DataOutputStream? = null
    private val serverWriteLock = Any()

    private val c2sBuf = ByteArrayOutputStream(2048)
    private val c2sLock = Any()
    private val lastLookMs = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    private val lastHeadMs = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    private val uuidToName = java.util.concurrent.ConcurrentHashMap<String, String>()

    @Volatile private var compressionThreshold = -1
    @Volatile private var state = 0 // 0=expect 0x02 hs, 1=expect 0x01 login, 2=play
    @Volatile private var username = "Player"
    @Volatile private var eid = 1
    @Volatile private var dimension = 0
    @Volatile private var px = 0.0
    @Volatile private var py = 0.0
    @Volatile private var pz = 0.0
    @Volatile private var pyaw = 0f
    @Volatile private var ppitch = 0f

    fun start(initialBytes: ByteArray): Boolean {
        if (running.getAndSet(true)) return true
        return try {
            val s = Socket()
            s.tcpNoDelay = true
            s.keepAlive = true
            s.soTimeout = UsbBridgeService.readTimeoutMs.get()
            s.connect(InetSocketAddress(host, port), UsbBridgeService.connectTimeoutMs.get())
            serverSock = s
            serverIn = DataInputStream(s.getInputStream())
            serverOut = DataOutputStream(s.getOutputStream())
            feedFromPs2(initialBytes)
            true
        } catch (e: Exception) {
            sendKick("Bridge error: ${e.message ?: "connect failed"}")
            close()
            false
        }
    }

    fun feedFromPs2(bytes: ByteArray) {
        if (!running.get() || bytes.isEmpty()) return
        synchronized(c2sLock) {
            c2sBuf.write(bytes)
            parseClientBuffer()
        }
    }

    private fun parseClientBuffer() {
        while (running.get()) {
            val raw = c2sBuf.toByteArray()
            if (raw.isEmpty()) return
            val inp = DataInputStream(ByteArrayInputStream(raw))
            try {
                val pid = inp.readUnsignedByte()
                when (state) {
                    0 -> {
                        if (pid != 0x02) {
                            sendKick("Expected 1.2.5 handshake (0x02)")
                            close()
                            return
                        }
                        val hsData = readStr125(inp)
                        val name = hsData.substringBefore(';').trim()
                        username = if (name.isNotEmpty()) name else "Player"
                        state = 1
                        // Reply 1.2.5 Handshake response with "-" (offline mode)
                        sendToPs2(encode125StringPacket(0x02, "-"))
                    }
                    1 -> {
                        if (pid != 0x01) {
                            sendKick("Expected 1.2.5 login (0x01)")
                            close()
                            return
                        }
                        val proto = inp.readInt()
                        val user = readStr125(inp)
                        readStr125(inp) // map seed/level
                        inp.readInt()
                        inp.readInt()
                        inp.readByte()
                        inp.readByte()
                        inp.readByte()
                        if (proto != 29) {
                            sendKick("Client protocol $proto is not 1.2.5")
                            close()
                            return
                        }
                        if (user.isNotEmpty()) username = user
                        if (!doServerLogin189()) return
                        state = 2
                        Thread({ readServerLoop() }, "netty189-s2c-$socketId").apply {
                            isDaemon = true
                            start()
                        }
                    }
                    2 -> handleClientPlayPacket(pid, inp)
                }
                val consumed = raw.size - inp.available()
                c2sBuf.reset()
                if (consumed < raw.size) {
                    c2sBuf.write(raw, consumed, raw.size - consumed)
                }
            } catch (_: EOFException) {
                // Wait for more bytes in next USB frame
                return
            } catch (e: Exception) {
                sendKick("Client parse error: ${e.message ?: "invalid"}")
                close()
                return
            }
        }
    }

    private fun doServerLogin189(): Boolean {
        return try {
            val out = serverOut ?: return false
            val inp = serverIn ?: return false

            // 1.8.9 Handshake (nextState = 2 -> login)
            val hs = ByteArrayOutputStream()
            writeVarInt(hs, 0x00)
            writeVarInt(hs, 47)
            writeStr189(hs, host)
            hs.write((port ushr 8) and 0xFF)
            hs.write(port and 0xFF)
            writeVarInt(hs, 2)
            sendServerPacket(out, hs.toByteArray())

            // Login Start (id=0x00, username)
            val ls = ByteArrayOutputStream()
            writeVarInt(ls, 0x00)
            writeStr189(ls, username)
            sendServerPacket(out, ls.toByteArray())

            // Wait for Login Success (0x02), SetCompression (0x03), Encryption (0x01), or Disconnect (0x00)
            while (running.get()) {
                val pkt = readServerPacket(inp)
                val pr = DataInputStream(ByteArrayInputStream(pkt))
                when (val id = readVarInt(pr)) {
                    0x00 -> {
                        sendKick(chatToText(readStr189(pr)))
                        close()
                        return false
                    }
                    0x01 -> {
                        sendKick("Online-mode server not supported; enable Cracked")
                        close()
                        return false
                    }
                    0x03 -> {
                        compressionThreshold = readVarInt(pr)
                    }
                    0x02 -> {
                        readStr189(pr) // uuid string
                        val name = readStr189(pr)
                        if (name.isNotEmpty()) username = name
                        return true
                    }
                    else -> {
                        sendKick("Unexpected login packet 0x${id.toString(16)}")
                        close()
                        return false
                    }
                }
            }
            false
        } catch (e: Exception) {
            sendKick("Login error: ${e.message ?: "failed"}")
            close()
            false
        }
    }

    private fun handleClientPlayPacket(pid: Int, inp: DataInputStream) {
        when (pid) {
            0x00 -> { // KeepAlive
                val id = inp.readInt()
                send189(0x00) { writeVarInt(it, id) }
            }
            0x03 -> { // Chat
                val msg = readStr125(inp)
                send189(0x01) { writeStr189(it, msg) }
            }
            0x07 -> { // Use Entity
                inp.readInt() // user eid
                val target = inp.readInt()
                val left = inp.readBoolean()
                if (target > 0) {
                    UsbBridgeService.translatedPackets.incrementAndGet()
                    UsbBridgeService.addLog(if (left) "ضرب كائن #$target" else "تفاعل مع كائن #$target")
                    send189(0x02) {
                        writeVarInt(it, target)
                        writeVarInt(it, if (left) 1 else 0)
                    }
                }
            }
            0x0A -> { // Flying
                val g = inp.readBoolean()
                send189(0x03) { it.write(if (g) 1 else 0) }
            }
            0x0B -> { // Position
                val x = inp.readDouble(); val y = inp.readDouble()
                inp.readDouble() // stance
                val z = inp.readDouble(); val g = inp.readBoolean()
                px = x; py = y; pz = z
                send189(0x04) {
                    writeDouble(it, x); writeDouble(it, y); writeDouble(it, z)
                    it.write(if (g) 1 else 0)
                }
            }
            0x0C -> { // Look
                val yaw = inp.readFloat(); val pitch = inp.readFloat()
                val g = inp.readBoolean()
                pyaw = yaw; ppitch = pitch
                send189(0x05) {
                    writeFloat(it, yaw); writeFloat(it, pitch)
                    it.write(if (g) 1 else 0)
                }
            }
            0x0D -> { // Position + Look
                val x = inp.readDouble(); val y = inp.readDouble()
                inp.readDouble() // stance
                val z = inp.readDouble()
                val yaw = inp.readFloat(); val pitch = inp.readFloat()
                val g = inp.readBoolean()
                px = x; py = y; pz = z; pyaw = yaw; ppitch = pitch
                send189(0x06) {
                    writeDouble(it, x); writeDouble(it, y); writeDouble(it, z)
                    writeFloat(it, yaw); writeFloat(it, pitch)
                    it.write(if (g) 1 else 0)
                }
            }
            0x0E -> { // Digging
                val st = inp.readUnsignedByte()
                val x = inp.readInt(); val y = inp.readUnsignedByte(); val z = inp.readInt()
                val face = inp.readByte().toInt()
                send189(0x07) {
                    writeVarInt(it, st)
                    writeLong(it, encodePos189(x, y, z))
                    it.write(face and 0xFF)
                }
            }
            0x0F -> { // Block Placement
                val x = inp.readInt(); val y = inp.readUnsignedByte(); val z = inp.readInt()
                val dir = inp.readByte().toInt()
                val itemId = inp.readShort().toInt()
                var count = 0
                var damage = 0
                var nbtLen = -1
                if (itemId >= 0) {
                    count = inp.readUnsignedByte()
                    damage = inp.readShort().toInt()
                    if (isNbtItem125(itemId)) {
                        nbtLen = inp.readShort().toInt()
                        if (nbtLen > 0) inp.skipBytes(nbtLen)
                    }
                }
                send189(0x08) {
                    writeLong(it, encodePos189(x, y, z))
                    it.write(dir and 0xFF)
                    if (itemId < 0) {
                        writeShort(it, -1)
                    } else {
                        writeShort(it, itemId)
                        it.write(count and 0xFF)
                        writeShort(it, damage)
                        it.write(0) // empty NBT tag_end for MVP
                    }
                    it.write(8); it.write(8); it.write(8)
                }
            }
            0x10 -> { // Held Slot
                val slot = inp.readShort().toInt()
                send189(0x09) { writeShort(it, slot) }
            }
            0x12 -> { // Animation
                inp.readInt(); inp.readByte()
                send189(0x0A) { }
            }
            0x13 -> { // Entity Action
                inp.readInt()
                val act = inp.readUnsignedByte()
                val mapped = when (act) {
                    1 -> 0; 2 -> 1; 3 -> 2; 4 -> 3; 5 -> 4
                    else -> -1
                }
                if (mapped >= 0) {
                    send189(0x0B) {
                        writeVarInt(it, eid)
                        writeVarInt(it, mapped)
                        writeVarInt(it, 0)
                    }
                }
            }
            0xCD -> { // Respawn Request
                inp.readByte()
                send189(0x16) { writeVarInt(it, 0) }
            }
            0x05 -> { // Player Equipment (rare C2S)
                inp.readInt(); inp.readShort(); inp.readShort(); inp.readShort()
            }
            0x09 -> { // Respawn legacy
                inp.readByte(); inp.readByte(); inp.readByte(); inp.readShort(); readStr125(inp)
                send189(0x16) { writeVarInt(it, 0) }
            }
            0x1C -> { // Entity Velocity
                inp.readInt(); inp.readShort(); inp.readShort(); inp.readShort()
            }
            0x65 -> { // Close Window
                inp.readByte()
            }
            0x66 -> { // Click Window (consume safely so inventory clicks never End of stream)
                inp.readByte(); inp.readShort(); inp.readByte(); inp.readShort(); inp.readBoolean()
                skipSlot125(inp)
            }
            0x6A -> { // Confirm Transaction
                inp.readByte(); inp.readShort(); inp.readBoolean()
            }
            0x6B -> { // Creative Inventory Action
                inp.readShort(); skipSlot125(inp)
            }
            0x82 -> { // Update Sign
                inp.readInt(); inp.readShort(); inp.readInt()
                repeat(4) { readStr125(inp) }
            }
            0xCA -> { // Player Abilities
                inp.readBoolean(); inp.readBoolean(); inp.readBoolean(); inp.readBoolean()
            }
            0xFA -> { // Plugin Message
                readStr125(inp)
                val len = inp.readShort().toInt()
                if (len > 0) inp.skipBytes(len)
            }
            0xFF -> { // Quit
                close()
            }
            else -> {
                // Safely ignore instead of killing the socket with End of stream
            }
        }
    }

    private fun readServerLoop() {
        val inp = serverIn ?: return
        try {
            while (running.get()) {
                val pkt = readServerPacket(inp)
                val pr = DataInputStream(ByteArrayInputStream(pkt))
                val pid = readVarInt(pr)
                handleServerPlayPacket(pid, pr)
            }
        } catch (e: Exception) {
            if (running.get()) sendKick("Disconnected: ${e.message ?: "closed"}")
        } finally {
            close()
        }
    }

    private fun handleServerPlayPacket(pid: Int, r: DataInputStream) {
        when (pid) {
            0x00 -> { // KeepAlive
                val id = readVarInt(r)
                val out = ByteArrayOutputStream(5)
                val d = DataOutputStream(out)
                d.writeByte(0x00); d.writeInt(id)
                sendToPs2(out.toByteArray())
            }
            0x01 -> { // Join Game -> 1.2.5 Login
                eid = r.readInt()
                val gamemode = r.readUnsignedByte() and 0x07
                dimension = r.readByte().toInt()
                val difficulty = r.readUnsignedByte()
                val maxPlayers = r.readUnsignedByte()
                val level = sanitize125(readStr189(r), 16).ifEmpty { "default" }

                val out = ByteArrayOutputStream()
                val d = DataOutputStream(out)
                d.writeByte(0x01)
                d.writeInt(eid)
                writeStr125(d, "")
                writeStr125(d, level)
                d.writeInt(gamemode)
                d.writeInt(dimension)
                d.writeByte(difficulty)
                d.writeByte(0)
                d.writeByte(maxPlayers)
                sendToPs2(out.toByteArray())
            }
            0x02 -> { // Chat
                val rawChat = chatToText(readStr189(r))
                val text = sanitize125(rawChat, 100)
                if (text.isNotEmpty()) {
                    sendToPs2(encode125StringPacket(0x03, text))
                }
            }
            0x03 -> { // Time (1.8+ sends negative timeOfDay when doDaylightCycle=false)
                r.readLong() // world age
                val rawTime = r.readLong()
                val safeTime = if (rawTime < 0L) -rawTime else rawTime
                val out = ByteArrayOutputStream(9)
                val d = DataOutputStream(out)
                d.writeByte(0x04); d.writeLong(safeTime)
                sendToPs2(out.toByteArray())
            }
            0x05 -> { // Spawn Position
                val pos = decodePos189(r.readLong())
                val out = ByteArrayOutputStream(13)
                val d = DataOutputStream(out)
                d.writeByte(0x06); d.writeInt(pos[0]); d.writeInt(pos[1]); d.writeInt(pos[2])
                sendToPs2(out.toByteArray())
            }
            0x06 -> { // Update Health
                val hp = r.readFloat().toInt().coerceIn(0, 20)
                val food = readVarInt(r).coerceIn(0, 20)
                val sat = r.readFloat()
                val out = ByteArrayOutputStream(9)
                val d = DataOutputStream(out)
                d.writeByte(0x08); d.writeShort(hp); d.writeShort(food); d.writeFloat(sat)
                sendToPs2(out.toByteArray())
            }
            0x07 -> { // Respawn
                dimension = r.readInt()
                val difficulty = r.readUnsignedByte()
                val mode = r.readUnsignedByte() and 0x07
                val level = sanitize125(readStr189(r), 16).ifEmpty { "default" }
                val out = ByteArrayOutputStream()
                val d = DataOutputStream(out)
                d.writeByte(0x09)
                d.writeInt(dimension)
                d.writeByte(difficulty)
                d.writeByte(mode)
                d.writeShort(256)
                writeStr125(d, level)
                sendToPs2(out.toByteArray())
            }
            0x08 -> { // Player Position + Look
                var x = r.readDouble(); var y = r.readDouble(); var z = r.readDouble()
                var yaw = r.readFloat(); var pitch = r.readFloat()
                val flags = r.readUnsignedByte()
                if ((flags and 0x01) != 0) x += px
                if ((flags and 0x02) != 0) y += py
                if ((flags and 0x04) != 0) z += pz
                if ((flags and 0x08) != 0) yaw += pyaw
                if ((flags and 0x10) != 0) pitch += ppitch
                px = x; py = y; pz = z; pyaw = yaw; ppitch = pitch
                val out = ByteArrayOutputStream(42)
                val d = DataOutputStream(out)
                d.writeByte(0x0D)
                d.writeDouble(x); d.writeDouble(y + 1.62); d.writeDouble(y); d.writeDouble(z)
                d.writeFloat(yaw); d.writeFloat(pitch); d.writeBoolean(false)
                sendToPs2(out.toByteArray())
            }
            0x0B -> { // Animation
                val animEid = readVarInt(r)
                val anim = r.readUnsignedByte()
                if (animEid > 0 && anim in 1..5) {
                    val out = ByteArrayOutputStream(6)
                    val d = DataOutputStream(out)
                    d.writeByte(0x12); d.writeInt(animEid); d.writeByte(anim)
                    sendToPs2(out.toByteArray())
                }
            }
            0x0C -> { // Spawn Player -> 1.2.5 Named Entity Spawn (0x14)
                if (true) {
                    val peid = readVarInt(r)
                    val uuid = readUuidHex(r)
                    val x = r.readInt(); val y = r.readInt(); val z = r.readInt()
                    val yaw = r.readByte(); val pitch = r.readByte()
                    val held = r.readShort().toInt()
                    val name = sanitize125(uuidToName[uuid] ?: "Player$peid", 16).ifEmpty { "Player" }
                    val out = ByteArrayOutputStream()
                    val d = DataOutputStream(out)
                    d.writeByte(0x14)
                    d.writeInt(peid)
                    writeStr125(d, name)
                    d.writeInt(x); d.writeInt(y); d.writeInt(z)
                    d.writeByte(yaw.toInt()); d.writeByte(pitch.toInt())
                    d.writeShort(if (held > 0) mapItem189To125(held, 0)[0] else 0)
                    sendToPs2(out.toByteArray())
                    UsbBridgeService.translatedPackets.incrementAndGet()
                    UsbBridgeService.addLog("لاعب/NPC: $name")
                }
            }
            0x0F -> { // Spawn Mob -> 1.2.5 Mob Spawn (0x18)
                if (UsbBridgeService.translateEntities.get() && !UsbBridgeService.lowRamMode.get()) {
                    val meid = readVarInt(r)
                    val rawType = r.readUnsignedByte()
                    val mtype = mapMob189To125(rawType)
                    val x = r.readInt(); val y = r.readInt(); val z = r.readInt()
                    val yaw = r.readByte(); val pitch = r.readByte(); val headYaw = r.readByte()
                    if (mtype >= 0) {
                        val out = ByteArrayOutputStream(22)
                        val d = DataOutputStream(out)
                        d.writeByte(0x18)
                        d.writeInt(meid)
                        d.writeByte(mtype)
                        d.writeInt(x); d.writeInt(y); d.writeInt(z)
                        d.writeByte(yaw.toInt()); d.writeByte(pitch.toInt()); d.writeByte(headYaw.toInt())
                        d.writeByte(0x7F) // end-of-metadata sentinel
                        sendToPs2(out.toByteArray())
                        UsbBridgeService.translatedPackets.incrementAndGet()
                    }
                }
            }
            0x13 -> { // Destroy Entities -> 1.2.5 Destroy Entity (0x1D)
                if (UsbBridgeService.translateEntities.get()) {
                    val count = readVarInt(r)
                    for (i in 0 until minOf(count, 64)) {
                        val deid = readVarInt(r)
                        val out = ByteArrayOutputStream(5)
                        val d = DataOutputStream(out)
                        d.writeByte(0x1D); d.writeInt(deid)
                        sendToPs2(out.toByteArray())
                    }
                    UsbBridgeService.translatedPackets.incrementAndGet()
                }
            }
            0x15 -> { // Entity Relative Move -> 0x1F (throttled for PS2 responsiveness)
                if (UsbBridgeService.translateEntities.get() && ((entityMoveSkip++ and 1) == 0)) {
                    val eeid = readVarInt(r)
                    val dx = r.readByte(); val dy = r.readByte(); val dz = r.readByte()
                    val out = ByteArrayOutputStream(8)
                    val d = DataOutputStream(out)
                    d.writeByte(0x1F); d.writeInt(eeid)
                    d.writeByte(dx.toInt()); d.writeByte(dy.toInt()); d.writeByte(dz.toInt())
                    sendToPs2(out.toByteArray())
                }
            }
            0x16 -> { // Entity Look -> 1.2.5 0x20 (throttled per entity for smooth NPC rotation)
                if (UsbBridgeService.translateEntities.get()) {
                    val eeid = readVarInt(r)
                    val yaw = r.readByte(); val pitch = r.readByte()
                    val now = System.currentTimeMillis()
                    val prev = lastLookMs[eeid] ?: 0L
                    if (now - prev >= 150L) {
                        lastLookMs[eeid] = now
                        val out = ByteArrayOutputStream(7)
                        val d = DataOutputStream(out)
                        d.writeByte(0x20); d.writeInt(eeid)
                        d.writeByte(yaw.toInt()); d.writeByte(pitch.toInt())
                        sendToPs2(out.toByteArray())
                    }
                }
            }
            0x17 -> { // Entity Look & Rel Move -> 0x21
                if (UsbBridgeService.translateEntities.get()) {
                    val eeid = readVarInt(r)
                    val dx = r.readByte(); val dy = r.readByte(); val dz = r.readByte()
                    val yaw = r.readByte(); val pitch = r.readByte()
                    val out = ByteArrayOutputStream(10)
                    val d = DataOutputStream(out)
                    d.writeByte(0x21); d.writeInt(eeid)
                    d.writeByte(dx.toInt()); d.writeByte(dy.toInt()); d.writeByte(dz.toInt())
                    d.writeByte(yaw.toInt()); d.writeByte(pitch.toInt())
                    sendToPs2(out.toByteArray())
                }
            }
            0x18 -> { // Entity Teleport -> 0x22
                if (UsbBridgeService.translateEntities.get()) {
                    val eeid = readVarInt(r)
                    val x = r.readInt(); val y = r.readInt(); val z = r.readInt()
                    val yaw = r.readByte(); val pitch = r.readByte()
                    val out = ByteArrayOutputStream(19)
                    val d = DataOutputStream(out)
                    d.writeByte(0x22); d.writeInt(eeid)
                    d.writeInt(x); d.writeInt(y); d.writeInt(z)
                    d.writeByte(yaw.toInt()); d.writeByte(pitch.toInt())
                    sendToPs2(out.toByteArray())
                }
            }
            0x19 -> { // Entity Head Look -> 1.2.5 0x23 (throttled per entity for NPC head turning)
                if (UsbBridgeService.translateEntities.get()) {
                    val eeid = readVarInt(r)
                    val headYaw = r.readByte()
                    val now = System.currentTimeMillis()
                    val prev = lastHeadMs[eeid] ?: 0L
                    if (now - prev >= 150L) {
                        lastHeadMs[eeid] = now
                        val out = ByteArrayOutputStream(6)
                        val d = DataOutputStream(out)
                        d.writeByte(0x23); d.writeInt(eeid); d.writeByte(headYaw.toInt())
                        sendToPs2(out.toByteArray())
                    }
                }
            }
            0x1A -> { // Entity Status (hurt/death flash) -> 0x26
                if (UsbBridgeService.translateEntities.get()) {
                    val seid = r.readInt()
                    val st = r.readByte().toInt()
                    if (st in 2..3) {
                        val out = ByteArrayOutputStream(6)
                        val d = DataOutputStream(out)
                        d.writeByte(0x26); d.writeInt(seid); d.writeByte(st)
                        sendToPs2(out.toByteArray())
                    }
                }
            }
            0x21 -> handleChunk189(r)
            0x22 -> { // Multi Block Change
                val cx = r.readInt(); val cz = r.readInt()
                val count = readVarInt(r)
                val records = ByteArrayOutputStream(count * 4)
                for (i in 0 until count) {
                    val hpos = r.readUnsignedShort()
                    val stateId = readVarInt(r)
                    val lx = (hpos ushr 12) and 0xF
                    val lz = (hpos ushr 8) and 0xF
                    val ly = hpos and 0xFF
                    val mapped = mapBlock189To125(stateId ushr 4, stateId and 0xF)
                    val packed = (lx shl 28) or (lz shl 24) or (ly shl 16) or mapped
                    records.write((packed ushr 24) and 0xFF)
                    records.write((packed ushr 16) and 0xFF)
                    records.write((packed ushr 8) and 0xFF)
                    records.write(packed and 0xFF)
                }
                val recBytes = records.toByteArray()
                val out = ByteArrayOutputStream(15 + recBytes.size)
                val d = DataOutputStream(out)
                d.writeByte(0x34); d.writeInt(cx); d.writeInt(cz)
                d.writeShort(count); d.writeInt(recBytes.size); d.write(recBytes)
                sendToPs2(out.toByteArray())
            }
            0x23 -> { // Single Block Change
                val pos = decodePos189(r.readLong())
                val stateId = readVarInt(r)
                val mapped = mapBlock189To125(stateId ushr 4, stateId and 0xF)
                val bid = mapped ushr 4
                val meta = mapped and 0xF
                val out = ByteArrayOutputStream(12)
                val d = DataOutputStream(out)
                d.writeByte(0x35)
                d.writeInt(pos[0]); d.writeByte(pos[1] and 0xFF); d.writeInt(pos[2])
                d.writeByte(bid); d.writeByte(meta)
                sendToPs2(out.toByteArray())
            }
            0x0D -> { // Collect Item -> 1.2.5 0x16
                val collected = readVarInt(r)
                val collector = readVarInt(r)
                val out = ByteArrayOutputStream(9)
                val d = DataOutputStream(out)
                d.writeByte(0x16); d.writeInt(collected); d.writeInt(collector)
                sendToPs2(out.toByteArray())
                UsbBridgeService.translatedPackets.incrementAndGet()
            }
            0x0E -> { // Spawn Object (dropped items, boats, arrows, etc.) -> 1.2.5 0x17
                if (UsbBridgeService.translateEntities.get()) {
                    val oeid = readVarInt(r)
                    val otype = r.readUnsignedByte()
                    val x = r.readInt(); val y = r.readInt(); val z = r.readInt()
                    r.readByte(); r.readByte() // pitch, yaw
                    val objData = r.readInt()
                    val out = ByteArrayOutputStream(24)
                    val d = DataOutputStream(out)
                    d.writeByte(0x17)
                    d.writeInt(oeid)
                    d.writeByte(otype)
                    d.writeInt(x); d.writeInt(y); d.writeInt(z)
                    d.writeInt(objData)
                    if (objData > 0) {
                        d.writeShort(r.readShort().toInt())
                        d.writeShort(r.readShort().toInt())
                        d.writeShort(r.readShort().toInt())
                    }
                    sendToPs2(out.toByteArray())
                    UsbBridgeService.translatedPackets.incrementAndGet()
                }
            }
            0x2F -> { // Set Slot -> 1.2.5 0x67
                val winId = r.readByte().toInt()
                val slotIdx = r.readShort().toInt()
                val itemBytes = convertSlot189To125(r)
                val out = ByteArrayOutputStream(4 + itemBytes.size)
                val d = DataOutputStream(out)
                d.writeByte(0x67); d.writeByte(winId); d.writeShort(slotIdx); d.write(itemBytes)
                sendToPs2(out.toByteArray())
                UsbBridgeService.translatedPackets.incrementAndGet()
            }
            0x30 -> { // Window Items -> 1.2.5 0x68
                val winId = r.readUnsignedByte()
                val count = r.readShort().toInt()
                val out = ByteArrayOutputStream(4 + count * 6)
                val d = DataOutputStream(out)
                d.writeByte(0x68); d.writeByte(winId); d.writeShort(count)
                for (i in 0 until count) {
                    d.write(convertSlot189To125(r))
                }
                sendToPs2(out.toByteArray())
                UsbBridgeService.translatedPackets.incrementAndGet()
            }
            0x04 -> { // Entity Equipment -> 1.2.5 0x05
                if (UsbBridgeService.translateEntities.get()) {
                    val eeid = readVarInt(r)
                    val slot = r.readShort().toInt()
                    val itemBytes = convertSlot189To125(r)
                    if (slot in 0..4 && itemBytes.size >= 2) {
                        val out = ByteArrayOutputStream(8 + itemBytes.size)
                        val d = DataOutputStream(out)
                        d.writeByte(0x05)
                        d.writeInt(eeid)
                        d.writeShort(slot)
                        // 1.2.5 0x05 writes itemId (short) + damage (short) only
                        val ir = DataInputStream(ByteArrayInputStream(itemBytes))
                        val iid = ir.readShort().toInt()
                        if (iid < 0) {
                            d.writeShort(-1); d.writeShort(0)
                        } else {
                            ir.readUnsignedByte() // count
                            val dmg = ir.readShort().toInt()
                            d.writeShort(iid); d.writeShort(dmg)
                        }
                        sendToPs2(out.toByteArray())
                    }
                }
            }
            0x28 -> { // Effect (sound/particle) -> 1.2.5 0x3D
                val effId = r.readInt()
                val pos = decodePos189(r.readLong())
                val data = r.readInt()
                r.readBoolean() // disableRelativeVolume
                val out = ByteArrayOutputStream(18)
                val d = DataOutputStream(out)
                d.writeByte(0x3D)
                d.writeInt(effId)
                d.writeInt(pos[0])
                d.writeByte(pos[1] and 0xFF)
                d.writeInt(pos[2])
                d.writeInt(data)
                sendToPs2(out.toByteArray())
                UsbBridgeService.translatedPackets.incrementAndGet()
            }
            0x38 -> handlePlayerList189(r)
            0x40 -> { // Disconnect
                sendKick(chatToText(readStr189(r)))
                close()
            }
            else -> { /* Unmapped packets (Phase 2: entities/inventories/effects) safely skipped */ }
        }
    }

    private fun handleChunk189(r: DataInputStream) {
        val cx = r.readInt(); val cz = r.readInt()
        val groundUp = r.readBoolean()
        val bitmask = r.readUnsignedShort()
        val size = readVarInt(r)
        val data = ByteArray(size)
        r.readFully(data)

        if (bitmask == 0) {
            val out = ByteArrayOutputStream(10)
            val d = DataOutputStream(out)
            d.writeByte(0x32); d.writeInt(cx); d.writeInt(cz); d.writeBoolean(false)
            sendToPs2(out.toByteArray())
            return
        }

        val sectionDataLen = if (groundUp && size >= 256) size - 256 else size
        val biomeOff = sectionDataLen

        val activeSections = ArrayList<Int>()
        for (sec in 0 until 16) {
            if (((bitmask ushr sec) and 1) != 0) activeSections.add(sec)
        }
        val secCount = activeSections.size
        val expectedWithSky = secCount * (8192 + 2048 + 2048)
        val expectedNoSky = secCount * (8192 + 2048)
        val hasSky = when (sectionDataLen) {
            expectedWithSky -> true
            expectedNoSky -> false
            else -> (dimension == 0)
        }

        val idsList = ArrayList<ByteArray>(secCount)
        val metasList = ArrayList<ByteArray>(secCount)
        val lightsList = ArrayList<ByteArray>(secCount)
        val skiesList = ArrayList<ByteArray>(secCount)
        val addList = ArrayList<ByteArray>()
        var actualMask = 0
        var addMask = 0

        // Minecraft 1.8.9 (proto 47) is PLANAR across all present sections:
        // [ALL 8192B LE u16 block arrays] [ALL 2048B blockLight arrays] [ALL 2048B skyLight arrays] [256B biomes]
        val blocksBase = 0
        val lightsBase = blocksBase + secCount * 8192
        val skiesBase = lightsBase + secCount * 2048

        if (lightsBase > sectionDataLen) {
            UsbBridgeService.addLog("تشانك ناقص ($cx,$cz): len=$sectionDataLen mask=$bitmask")
            return
        }

        for ((idx, sec) in activeSections.withIndex()) {
            val blockOff = blocksBase + idx * 8192
            val lightOff = lightsBase + idx * 2048
            val skyOff = skiesBase + idx * 2048
            if (blockOff + 8192 > sectionDataLen) break
            actualMask = actualMask or (1 shl sec)

            val ids = ByteArray(4096)
            val highNib = IntArray(4096)
            val metaBuf = ByteArray(2048)
            var hasHigh = false
            var p = blockOff

            for (i in 0 until 4096) {
                val lo = data[p].toInt() and 0xFF
                val hi = data[p + 1].toInt() and 0xFF
                p += 2
                val v = (hi shl 8) or lo
                val mapped = mapBlock189To125(v ushr 4, v and 0xF)
                val id = mapped ushr 4
                val meta = mapped and 0xF
                ids[i] = (id and 0xFF).toByte()
                if ((i and 1) == 0) {
                    metaBuf[i ushr 1] = meta.toByte()
                } else {
                    metaBuf[i ushr 1] = (metaBuf[i ushr 1].toInt() or (meta shl 4)).toByte()
                }
            }

            val lightBuf = if (lightOff + 2048 <= sectionDataLen) {
                data.copyOfRange(lightOff, lightOff + 2048)
            } else {
                ByteArray(2048) { 0xFF.toByte() }
            }
            val skyBuf = if (hasSky && skyOff + 2048 <= sectionDataLen) {
                data.copyOfRange(skyOff, skyOff + 2048)
            } else {
                ByteArray(2048) { 0xFF.toByte() }
            }

            idsList.add(ids)
            metasList.add(metaBuf)
            lightsList.add(lightBuf)
            skiesList.add(skyBuf)
            if (hasHigh) {
                addMask = addMask or (1 shl sec)
                val add = ByteArray(2048)
                for (i in 0 until 4096) {
                    val nib = highNib[i]
                    if ((i and 1) == 0) add[i ushr 1] = nib.toByte()
                    else add[i ushr 1] = (add[i ushr 1].toInt() or (nib shl 4)).toByte()
                }
                addList.add(add)
            }
        }

        if (actualMask == 0) return

        // Exact Minecraft 1.2.5 (0x33) PLANAR order: ALL IDs, ALL METAs, ALL LIGHTs, ALL SKYs, ALL ADDs, BIOME
        val rawOut = ByteArrayOutputStream(sectionDataLen + 256)
        for (b in idsList) rawOut.write(b)
        for (b in metasList) rawOut.write(b)
        for (b in lightsList) rawOut.write(b)
        for (b in skiesList) rawOut.write(b)
        for (b in addList) rawOut.write(b)
        if (groundUp && size >= 256) rawOut.write(data, biomeOff, 256)

        val compressed = zlibCompress(rawOut.toByteArray())

        // 0x32 Pre-chunk load
        val pre = ByteArrayOutputStream(10)
        val pd = DataOutputStream(pre)
        pd.writeByte(0x32); pd.writeInt(cx); pd.writeInt(cz); pd.writeBoolean(true)
        sendToPs2(pre.toByteArray())

        // 0x33 Map chunk
        val mc = ByteArrayOutputStream(22 + compressed.size)
        val md = DataOutputStream(mc)
        md.writeByte(0x33)
        md.writeInt(cx); md.writeInt(cz)
        md.writeBoolean(groundUp)
        md.writeShort(actualMask)
        md.writeShort(addMask)
        md.writeInt(compressed.size)
        md.writeInt(0)
        md.write(compressed)
        sendToPs2(mc.toByteArray())
        UsbBridgeService.translatedPackets.incrementAndGet()
    }

    private fun handlePlayerList189(r: DataInputStream) {
        val action = readVarInt(r)
        val count = readVarInt(r)
        for (i in 0 until count) {
            val uuid = readUuidHex(r)
            when (action) {
                0 -> {
                    val name = readStr189(r)
                    uuidToName[uuid] = name
                    val nProps = readVarInt(r)
                    for (p in 0 until nProps) {
                        readStr189(r); readStr189(r)
                        if (r.readBoolean()) readStr189(r)
                    }
                    readVarInt(r); readVarInt(r)
                    if (r.readBoolean()) readStr189(r)
                    val out = ByteArrayOutputStream()
                    val d = DataOutputStream(out)
                    d.writeByte(0xC9); writeStr125(d, sanitize125(name, 16).ifEmpty { "Player" }); d.writeBoolean(true); d.writeShort(0)
                    sendToPs2(out.toByteArray())
                }
                1, 2 -> readVarInt(r)
                3 -> if (r.readBoolean()) readStr189(r)
                4 -> {
                    val name = uuidToName.remove(uuid) ?: "?"
                    val out = ByteArrayOutputStream()
                    val d = DataOutputStream(out)
                    d.writeByte(0xC9); writeStr125(d, sanitize125(name, 16).ifEmpty { "Player" }); d.writeBoolean(false); d.writeShort(0)
                    sendToPs2(out.toByteArray())
                }
            }
        }
    }

    private fun readUuidHex(inp: DataInputStream): String {
        val b = ByteArray(16)
        inp.readFully(b)
        val sb = StringBuilder(32)
        for (x in b) {
            val v = x.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }

    private fun isValidItem125(id: Int): Boolean =
        (id in 1..124) || (id in 256..385) || (id in 2256..2266)

    private fun isNbtItem125(id: Int): Boolean =
        (id in 256..259) || id == 261 || (id in 267..279) || (id in 283..286) ||
        (id in 290..294) || (id in 298..317) || id == 346 || id == 359

    private fun mapItem189To125(id: Int, damage: Int): IntArray {
        // Already valid 1.2.5 block/item/disc
        if (isValidItem125(id)) return intArrayOf(id, damage)
        // Modern block held in inventory/hand -> reuse mapBlock189To125!
        if (id in 1..255) {
            val mapped = mapBlock189To125(id, damage and 0xF)
            val mid = mapped ushr 4
            val mm = mapped and 0xF
            return intArrayOf(if (mid > 0) mid else 1, mm)
        }
        // Modern 1.8.9 items/tools -> closest valid 1.2.5 item so NOTHING vanishes in inventory/GUI!
        return when (id) {
            386 -> intArrayOf(340, 0) // Book and Quill -> Book
            387 -> intArrayOf(340, 0) // Written Book -> Book
            388 -> intArrayOf(264, 0) // Emerald -> Diamond
            389 -> intArrayOf(321, 0) // Item Frame -> Painting
            390 -> intArrayOf(336, 0) // Flower Pot -> Brick
            391 -> intArrayOf(260, 0) // Carrot -> Apple
            392 -> intArrayOf(297, 0) // Potato -> Bread
            393 -> intArrayOf(364, 0) // Baked Potato -> Steak
            394 -> intArrayOf(367, 0) // Poisonous Potato -> Rotten Flesh
            395 -> intArrayOf(358, 0) // Empty Map -> Map
            396 -> intArrayOf(322, 0) // Golden Carrot -> Golden Apple
            397 -> intArrayOf(352, 0) // Skull -> Bone
            398 -> intArrayOf(346, 0) // Carrot on a Stick -> Fishing Rod
            399 -> intArrayOf(381, 0) // Nether Star -> Eye of Ender
            400 -> intArrayOf(354, 0) // Pumpkin Pie -> Cake
            401 -> intArrayOf(374, 0) // Firework Rocket -> Glass Bottle
            402 -> intArrayOf(377, 0) // Firework Star -> Blaze Powder
            403 -> intArrayOf(340, 0) // Enchanted Book -> Book
            404 -> intArrayOf(356, 0) // Comparator -> Repeater
            405 -> intArrayOf(336, 0) // Nether Brick -> Brick
            406 -> intArrayOf(353, 0) // Nether Quartz -> Sugar
            407 -> intArrayOf(328, 0) // TNT Minecart -> Minecart
            408 -> intArrayOf(328, 0) // Hopper Minecart -> Minecart
            409 -> intArrayOf(351, 6) // Prismarine Shard -> Cyan Dye
            410 -> intArrayOf(348, 0) // Prismarine Crystals -> Glowstone Dust
            411 -> intArrayOf(365, 0) // Raw Rabbit -> Raw Chicken
            412 -> intArrayOf(366, 0) // Cooked Rabbit -> Cooked Chicken
            413 -> intArrayOf(282, 0) // Rabbit Stew -> Mushroom Stew
            414 -> intArrayOf(352, 0) // Rabbit's Foot -> Bone
            415 -> intArrayOf(334, 0) // Rabbit Hide -> Leather
            416 -> intArrayOf(280, 0) // Armor Stand -> Stick
            417 -> intArrayOf(307, 0) // Iron Horse Armor -> Iron Chestplate
            418 -> intArrayOf(315, 0) // Gold Horse Armor -> Gold Chestplate
            419 -> intArrayOf(311, 0) // Diamond Horse Armor -> Diamond Chestplate
            420 -> intArrayOf(287, 0) // Lead -> String
            421 -> intArrayOf(339, 0) // Name Tag -> Paper
            422 -> intArrayOf(328, 0) // Command Minecart -> Minecart
            423 -> intArrayOf(319, 0) // Raw Mutton -> Raw Porkchop
            424 -> intArrayOf(320, 0) // Cooked Mutton -> Cooked Porkchop
            425 -> intArrayOf(323, 0) // Banner -> Sign
            427, 428, 429, 430, 431 -> intArrayOf(324, 0) // Wood Doors -> Oak Door
            2267 -> intArrayOf(2266, 0) // Disc wait -> Disc 11
            else -> intArrayOf(339, 0) // Fallback Paper (keeps clickable server GUI buttons visible!)
        }
    }

    private fun convertSlot189To125(inp: DataInputStream): ByteArray {
        val out = ByteArrayOutputStream(8)
        val d = DataOutputStream(out)
        val itemId = inp.readShort().toInt()
        if (itemId < 0) {
            d.writeShort(-1)
            return out.toByteArray()
        }
        val count = inp.readUnsignedByte()
        val damage = inp.readShort().toInt()
        val nextTag = inp.read()
        if (nextTag > 0) {
            skipNbtPayload(inp, nextTag)
        }
        val mapped = mapItem189To125(itemId, damage)
        val outId = mapped[0]
        val outDmg = mapped[1]
        if (!isValidItem125(outId)) {
            d.writeShort(-1)
            return out.toByteArray()
        }
        d.writeShort(outId)
        d.writeByte(count)
        d.writeShort(outDmg)
        if (isNbtItem125(outId)) {
            d.writeShort(-1) // ONLY damageable/enchantable items carry an NBT short in 1.2.5
        }
        return out.toByteArray()
    }

    private fun skipNbtPayload(inp: DataInputStream, tagType: Int) {
        val nameLen = inp.readUnsignedShort()
        if (nameLen > 0) inp.skipBytes(nameLen)
        skipNbtValue(inp, tagType)
    }

    private fun skipNbtValue(inp: DataInputStream, tagType: Int) {
        when (tagType) {
            1 -> inp.skipBytes(1)
            2 -> inp.skipBytes(2)
            3 -> inp.skipBytes(4)
            4 -> inp.skipBytes(8)
            5 -> inp.skipBytes(4)
            6 -> inp.skipBytes(8)
            7 -> { val l = inp.readInt(); if (l > 0) inp.skipBytes(l) }
            8 -> { val l = inp.readUnsignedShort(); if (l > 0) inp.skipBytes(l) }
            9 -> {
                val sub = inp.readUnsignedByte()
                val l = inp.readInt()
                for (i in 0 until l) skipNbtValue(inp, sub)
            }
            10 -> {
                while (true) {
                    val t = inp.readUnsignedByte()
                    if (t == 0) break
                    val nl = inp.readUnsignedShort()
                    if (nl > 0) inp.skipBytes(nl)
                    skipNbtValue(inp, t)
                }
            }
            11 -> { val l = inp.readInt(); if (l > 0) inp.skipBytes(l * 4) }
        }
    }

    private fun skipSlot125(inp: DataInputStream) {
        val itemId = inp.readShort().toInt()
        if (itemId >= 0) {
            inp.readUnsignedByte() // count
            inp.readShort() // damage
            if (isNbtItem125(itemId)) {
                val nbtLen = inp.readShort().toInt()
                if (nbtLen > 0) inp.skipBytes(nbtLen)
            }
        }
    }

    private fun sendKick(reason: String) {
        UsbBridgeService.addLog("طرد/فصل: ${reason.take(40)}")
        sendToPs2(encode125StringPacket(0xFF, sanitize125(reason, 90)))
    }

    private fun send189(id: Int, body: (ByteArrayOutputStream) -> Unit) {
        val out = serverOut ?: return
        val buf = ByteArrayOutputStream()
        writeVarInt(buf, id)
        body(buf)
        synchronized(serverWriteLock) {
            try { sendServerPacket(out, buf.toByteArray()) } catch (_: IOException) { close() }
        }
    }

    private fun sendServerPacket(out: DataOutputStream, payload: ByteArray) {
        val thresh = compressionThreshold
        if (thresh < 0) {
            val lenBuf = ByteArrayOutputStream(5)
            writeVarInt(lenBuf, payload.size)
            out.write(lenBuf.toByteArray())
            out.write(payload)
        } else if (payload.size < thresh) {
            val body = ByteArrayOutputStream(payload.size + 1)
            writeVarInt(body, 0)
            body.write(payload)
            val b = body.toByteArray()
            val lenBuf = ByteArrayOutputStream(5)
            writeVarInt(lenBuf, b.size)
            out.write(lenBuf.toByteArray())
            out.write(b)
        } else {
            val comp = zlibCompress(payload)
            val body = ByteArrayOutputStream(comp.size + 5)
            writeVarInt(body, payload.size)
            body.write(comp)
            val b = body.toByteArray()
            val lenBuf = ByteArrayOutputStream(5)
            writeVarInt(lenBuf, b.size)
            out.write(lenBuf.toByteArray())
            out.write(b)
        }
        out.flush()
    }

    private fun readServerPacket(inp: DataInputStream): ByteArray {
        val pktLen = readVarInt(inp)
        if (pktLen < 0 || pktLen > 2 * 1024 * 1024) throw IOException("Bad 1.8.9 packet length $pktLen")
        val raw = ByteArray(pktLen)
        inp.readFully(raw)
        if (compressionThreshold < 0) return raw
        val pr = DataInputStream(ByteArrayInputStream(raw))
        val uncompLen = readVarInt(pr)
        val rest = ByteArray(pr.available())
        pr.readFully(rest)
        if (uncompLen == 0) return rest
        return zlibDecompress(rest, uncompLen)
    }

    fun close() {
        if (!running.getAndSet(false)) return
        try { serverSock?.close() } catch (_: IOException) {}
        serverSock = null
        serverIn = null
        serverOut = null
        onClosed()
    }

    private fun zlibCompress(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
        deflater.setInput(input)
        deflater.finish()
        val out = ByteArrayOutputStream(input.size)
        val buf = ByteArray(2048)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) out.write(buf, 0, n)
        }
        deflater.end()
        return out.toByteArray()
    }

    private fun zlibDecompress(input: ByteArray, expectedLen: Int): ByteArray {
        val inflater = Inflater()
        inflater.setInput(input)
        val out = ByteArray(expectedLen)
        var off = 0
        while (!inflater.finished() && off < expectedLen) {
            val n = inflater.inflate(out, off, expectedLen - off)
            if (n == 0) break
            off += n
        }
        inflater.end()
        return out
    }

    private fun encodePos189(x: Int, y: Int, z: Int): Long =
        ((x.toLong() and 0x3FFFFFFL) shl 38) or
            ((y.toLong() and 0xFFFL) shl 26) or
            (z.toLong() and 0x3FFFFFFL)

    private fun decodePos189(v: Long): IntArray {
        var x = ((v ushr 38) and 0x3FFFFFFL).toInt()
        var y = ((v ushr 26) and 0xFFFL).toInt()
        var z = (v and 0x3FFFFFFL).toInt()
        if (x >= (1 shl 25)) x -= (1 shl 26)
        if (y >= (1 shl 11)) y -= (1 shl 12)
        if (z >= (1 shl 25)) z -= (1 shl 26)
        return intArrayOf(x, y, z)
    }

        private var entityMoveSkip = 0

    private fun mapBlock189To125(id: Int, meta: Int): Int {
        // Return packed (mappedId shl 4) or mappedMeta using only valid 1.2.5 IDs (0..124)
        var mid = id
        var mm = meta and 0xF
        when (id) {
            95 -> { mid = 20; mm = 0 }        // Stained Glass -> Glass
            125 -> { mid = 5; mm = meta and 3 } // Double Wood Slab -> Planks
            126 -> { mid = 44; mm = 2 }       // Wood Slab -> Stone/Wood Slab
            127 -> { mid = 18; mm = 0 }       // Cocoa -> Leaves
            128 -> { mid = 24; mm = 0 }       // Sandstone Stairs -> Sandstone
            129 -> { mid = 56; mm = 0 }       // Emerald Ore -> Diamond Ore
            130 -> { mid = 54; mm = 0 }       // Ender Chest -> Chest
            131 -> { mid = 69; mm = 0 }       // Tripwire Hook -> Lever
            132 -> { mid = 0; mm = 0 }        // Tripwire -> Air
            133 -> { mid = 57; mm = 0 }       // Emerald Block -> Diamond Block
            134, 135, 136 -> { mid = 53; mm = meta and 3 } // Wood Stairs -> Oak Stairs
            137 -> { mid = 42; mm = 0 }       // Command Block -> Iron Block
            138 -> { mid = 89; mm = 0 }       // Beacon -> Glowstone
            139 -> { mid = 85; mm = 0 }       // Cobble Wall -> Fence
            140 -> { mid = 38; mm = 0 }       // Flower Pot -> Rose
            141 -> { mid = 59; mm = meta and 7 } // Carrots -> Wheat
            142 -> { mid = 59; mm = meta and 7 } // Potatoes -> Wheat
            143 -> { mid = 77; mm = meta }    // Wood Button -> Stone Button
            144 -> { mid = 0; mm = 0 }        // Skull -> Air
            145 -> { mid = 42; mm = 0 }       // Anvil -> Iron Block
            146 -> { mid = 54; mm = 0 }       // Trapped Chest -> Chest
            147, 148 -> { mid = 70; mm = 0 }  // Weighted Plate -> Pressure Plate
            149, 150 -> { mid = 93; mm = 0 }  // Comparator -> Repeater
            151 -> { mid = 44; mm = 0 }       // Daylight Sensor -> Slab
            152 -> { mid = 42; mm = 0 }       // Redstone Block -> Iron Block
            153 -> { mid = 87; mm = 0 }       // Quartz Ore -> Netherrack
            154 -> { mid = 61; mm = 0 }       // Hopper -> Furnace
            155 -> { mid = 42; mm = 0 }       // Quartz Block -> Iron Block
            156 -> { mid = 44; mm = 0 }       // Quartz Stairs -> Slab
            157 -> { mid = 27; mm = 0 }       // Activator Rail -> Powered Rail
            158 -> { mid = 23; mm = 0 }       // Dropper -> Dispenser
            159 -> { mid = 35; mm = meta }    // Stained Clay -> Wool (keeps color!)
            160 -> { mid = 102; mm = 0 }      // Stained Glass Pane -> Glass Pane
            161 -> { mid = 18; mm = meta and 3 } // Leaves2 -> Leaves
            162 -> { mid = 17; mm = meta and 3 } // Log2 -> Log
            163, 164 -> { mid = 53; mm = meta and 3 } // Acacia/Dark Oak Stairs -> Oak Stairs
            165 -> { mid = 35; mm = 5 }       // Slime Block -> Lime Wool
            166 -> { mid = 0; mm = 0 }        // Barrier -> Air
            167 -> { mid = 96; mm = meta }    // Iron Trapdoor -> Trapdoor
            168 -> { mid = 98; mm = 0 }       // Prismarine -> Stone Brick
            169 -> { mid = 89; mm = 0 }       // Sea Lantern -> Glowstone
            170 -> { mid = 35; mm = 4 }       // Hay Block -> Yellow Wool
            171 -> { mid = 0; mm = 0 }        // Carpet -> Air (avoids solid block glitch)
            172 -> { mid = 82; mm = 0 }       // Hardened Clay -> Clay
            173 -> { mid = 49; mm = 0 }       // Coal Block -> Obsidian
            174 -> { mid = 79; mm = 0 }       // Packed Ice -> Ice
            175 -> { mid = 31; mm = 1 }       // Double Plant -> Tall Grass
            176, 177 -> { mid = 63; mm = 0 }  // Banner -> Sign Post
            178 -> { mid = 44; mm = 0 }       // Inv Daylight Sensor -> Slab
            179, 180 -> { mid = 24; mm = 0 }  // Red Sandstone -> Sandstone
            181 -> { mid = 43; mm = 1 }       // Double Red Sandstone Slab
            182 -> { mid = 44; mm = 1 }       // Red Sandstone Slab
            183, 184, 185, 186, 187 -> { mid = 107; mm = meta } // Fence Gates
            188, 189, 190, 191, 192 -> { mid = 85; mm = 0 }     // Fences
            193, 194, 195, 196, 197 -> { mid = 64; mm = meta }  // Wood Doors
            else -> if (id > 124) { mid = 1; mm = 0 }           // Fallback -> Stone
        }
        return (mid shl 4) or mm
    }

    private fun mapMob189To125(mtype: Int): Int {
        return when (mtype) {
            30 -> -1     // Armor Stand (not a mob in 1.2.5 — skip to avoid lobby clutter)
            64 -> 58     // Wither -> Enderman
            65 -> -1     // Bat -> skip
            66 -> 120    // Witch -> Villager
            67 -> 60     // Endermite -> Silverfish
            68 -> 94     // Guardian -> Squid
            100 -> 92    // Horse -> Cow
            101 -> 90    // Rabbit -> Pig
            else -> if (mtype in 50..120) mtype else -1
        }
    }

    private fun sanitize125(raw: String, maxLen: Int): String {
        val sb = StringBuilder(minOf(raw.length, maxLen))
        for (ch in raw) {
            // Keep printable Basic Multilingual Plane chars (avoid surrogate pairs / emojis / control chars)
            if (ch.code in 0x20..0xD7FF && ch != '\n' && ch != '\r') {
                sb.append(ch)
                if (sb.length >= maxLen) break
            } else if (ch == '§') {
                sb.append(ch)
                if (sb.length >= maxLen) break
            }
        }
        return sb.toString()
    }

    private fun encode125StringPacket(pid: Int, s: String): ByteArray {
        val safe = sanitize125(s, if (pid == 0x03) 100 else 90)
        val u = safe.toByteArray(StandardCharsets.UTF_16BE)
        val out = ByteArrayOutputStream(3 + u.size)
        out.write(pid)
        out.write((safe.length ushr 8) and 0xFF)
        out.write(safe.length and 0xFF)
        out.write(u)
        return out.toByteArray()
    }

    private fun writeStr125(d: DataOutputStream, s: String) {
        val safe = sanitize125(s, 16)
        d.writeShort(safe.length)
        d.write(safe.toByteArray(StandardCharsets.UTF_16BE))
    }

    private fun readStr125(inp: DataInputStream): String {
        val n = inp.readShort().toInt()
        if (n < 0 || n > 1024) throw IOException("Bad 1.2.5 string len $n")
        val b = ByteArray(n * 2)
        inp.readFully(b)
        return String(b, StandardCharsets.UTF_16BE)
    }

    private fun writeStr189(out: ByteArrayOutputStream, s: String) {
        val b = s.toByteArray(StandardCharsets.UTF_8)
        writeVarInt(out, b.size)
        out.write(b)
    }

    private fun readStr189(inp: DataInputStream): String {
        val n = readVarInt(inp)
        if (n < 0 || n > 32767) throw IOException("Bad 1.8.9 string len $n")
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
            if (read < 0) throw EOFException()
            result = result or ((read and 0x7F) shl (7 * numRead))
            numRead++
            if (numRead > 5) throw IOException("VarInt too big")
            if ((read and 0x80) == 0) break
        }
        return result
    }

    private fun writeShort(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 8) and 0xFF); out.write(v and 0xFF)
    }

    private fun writeFloat(out: ByteArrayOutputStream, v: Float) {
        val bits = java.lang.Float.floatToIntBits(v)
        out.write((bits ushr 24) and 0xFF); out.write((bits ushr 16) and 0xFF)
        out.write((bits ushr 8) and 0xFF); out.write(bits and 0xFF)
    }

    private fun writeDouble(out: ByteArrayOutputStream, v: Double) {
        writeLong(out, java.lang.Double.doubleToLongBits(v))
    }

    private fun writeLong(out: ByteArrayOutputStream, v: Long) {
        for (s in 56 downTo 0 step 8) out.write(((v ushr s) and 0xFFL).toInt())
    }

    private fun chatToText(jsonStr: String): String {
        return try {
            extractChat(JSONObject(jsonStr))
        } catch (_: Exception) {
            jsonStr
        }
    }

    private fun extractChat(node: Any?): String = when (node) {
        is String -> node
        is JSONObject -> {
            val sb = StringBuilder(node.optString("text", ""))
            val extra = node.optJSONArray("extra")
            if (extra != null) {
                for (i in 0 until extra.length()) sb.append(extractChat(extra.opt(i)))
            }
            sb.toString()
        }
        else -> ""
    }
}
