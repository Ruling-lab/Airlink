package com.airlink.cast.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer

object CastProtocol {
    const val DEFAULT_PORT = 58888
    const val MAGIC = 0x59434153
    const val VERSION: Byte = 1

    const val TYPE_CONFIG: Byte = 0x01
    const val TYPE_KEYFRAME: Byte = 0x02
    const val TYPE_FRAME: Byte = 0x03
    const val TYPE_HEARTBEAT: Byte = 0x04
    const val TYPE_RESIZE: Byte = 0x05 // 动态分辨率/横竖屏切换通知（8字节：width, height）
    const val TYPE_PONG: Byte = 0x06   // 延迟探测回包（8字节：原样回传时间戳）

    const val CTRL_TAP: Byte = 0x10
    const val CTRL_SWIPE: Byte = 0x11
    const val CTRL_BACK: Byte = 0x12
    const val CTRL_HOME: Byte = 0x13
    const val CTRL_RECENTS: Byte = 0x14
    const val CTRL_PING: Byte = 0x15
    const val CTRL_TOUCH_DOWN: Byte = 0x16
    const val CTRL_TOUCH_MOVE: Byte = 0x17
    const val CTRL_TOUCH_UP: Byte = 0x18

    const val AUDIO_SAMPLE_RATE = 48000
    const val AUDIO_CHUNK_BYTES = 960       // 48kHz * 16bit Mono * 10ms = 960 字节
    const val AUDIO_UDP_HEADER_BYTES = 8    // [sessionId: 4B][seq: 4B]
    const val MAX_PACKET_SIZE = 8 * 1024 * 1024
    private const val QR_SCHEME = "airlink://"

    data class Handshake(val width: Int, val height: Int, val fps: Int)
    data class FramePacket(val type: Byte, val ptsUs: Long, val data: ByteArray)
    data class ConnectionEndpoint(val ip: String, val port: Int = DEFAULT_PORT)

    sealed class ControlEvent {
        data class Tap(val xNorm: Float, val yNorm: Float, val durationMs: Int) : ControlEvent()
        data class Swipe(
            val x1: Float, val y1: Float,
            val x2: Float, val y2: Float,
            val durationMs: Int
        ) : ControlEvent()
        object Back : ControlEvent()
        object Home : ControlEvent()
        object Recents : ControlEvent()
        data class Ping(val sentTimeMs: Long) : ControlEvent()
        data class TouchDown(val xNorm: Float, val yNorm: Float) : ControlEvent()
        data class TouchMove(val xNorm: Float, val yNorm: Float) : ControlEvent()
        data class TouchUp(val xNorm: Float, val yNorm: Float) : ControlEvent()
    }

    fun encodeResizePayload(width: Int, height: Int): ByteArray {
        return ByteBuffer.allocate(8).putInt(width).putInt(height).array()
    }

    fun decodeResizePayload(data: ByteArray): Pair<Int, Int>? {
        if (data.size < 8) return null
        val buf = ByteBuffer.wrap(data)
        val w = buf.int
        val h = buf.int
        if (w !in 160..4096 || h !in 160..4096) return null
        return w to h
    }

    fun buildQrPayload(ip: String, port: Int = DEFAULT_PORT): String = "$QR_SCHEME$ip:$port"

    fun parseQrPayload(raw: String): ConnectionEndpoint? {
        val cleaned = raw.trim().removePrefix(QR_SCHEME)
        if (cleaned.isEmpty()) return null
        val parts = cleaned.split(":")
        val ip = parts[0].trim()
        if (!isValidIpv4(ip)) return null
        val port = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: DEFAULT_PORT
        if (port !in 1024..65534) return null
        return ConnectionEndpoint(ip, port)
    }

    fun isValidIpv4(ip: String): Boolean {
        val segments = ip.split(".")
        if (segments.size != 4) return false
        return segments.all { seg ->
            val value = seg.toIntOrNull() ?: return false
            value in 0..255
        }
    }

    @Throws(IOException::class)
    fun writeHandshake(out: DataOutputStream, handshake: Handshake) {
        out.writeInt(MAGIC)
        out.writeByte(VERSION.toInt())
        out.writeInt(handshake.width)
        out.writeInt(handshake.height)
        out.writeInt(handshake.fps)
        out.flush()
    }

    @Throws(IOException::class)
    fun readHandshake(input: DataInputStream): Handshake {
        val magic = input.readInt()
        if (magic != MAGIC) throw IOException("无效的协议魔数: 0x${magic.toString(16)}")
        val version = input.readByte()
        if (version != VERSION) throw IOException("不支持的协议版本: $version")
        val width = input.readInt()
        val height = input.readInt()
        val fps = input.readInt()
        if (width !in 160..4096 || height !in 160..4096) throw IOException("异常视频分辨率: ${width}x${height}")
        return Handshake(width, height, fps)
    }

    @Throws(IOException::class)
    fun writePacket(out: DataOutputStream, type: Byte, ptsUs: Long, data: ByteArray, length: Int = data.size) {
        out.writeByte(type.toInt())
        out.writeLong(ptsUs)
        out.writeInt(length)
        if (length > 0) out.write(data, 0, length)
        out.flush()
    }

    @Throws(IOException::class)
    fun readPacket(input: DataInputStream): FramePacket {
        val type = input.readByte()
        val ptsUs = input.readLong()
        val length = input.readInt()
        if (length < 0 || length > MAX_PACKET_SIZE) throw IOException("异常帧长度: $length")
        val data = ByteArray(length)
        if (length > 0) input.readFully(data)
        return FramePacket(type, ptsUs, data)
    }

    @Throws(IOException::class)
    fun writeControlEvent(out: DataOutputStream, event: ControlEvent) {
        when (event) {
            is ControlEvent.Tap -> {
                out.writeByte(CTRL_TAP.toInt())
                out.writeFloat(event.xNorm)
                out.writeFloat(event.yNorm)
                out.writeInt(event.durationMs)
            }
            is ControlEvent.Swipe -> {
                out.writeByte(CTRL_SWIPE.toInt())
                out.writeFloat(event.x1)
                out.writeFloat(event.y1)
                out.writeFloat(event.x2)
                out.writeFloat(event.y2)
                out.writeInt(event.durationMs)
            }
            ControlEvent.Back -> out.writeByte(CTRL_BACK.toInt())
            ControlEvent.Home -> out.writeByte(CTRL_HOME.toInt())
            ControlEvent.Recents -> out.writeByte(CTRL_RECENTS.toInt())
            is ControlEvent.Ping -> {
                out.writeByte(CTRL_PING.toInt())
                out.writeLong(event.sentTimeMs)
            }
            is ControlEvent.TouchDown -> {
                out.writeByte(CTRL_TOUCH_DOWN.toInt())
                out.writeFloat(event.xNorm)
                out.writeFloat(event.yNorm)
            }
            is ControlEvent.TouchMove -> {
                out.writeByte(CTRL_TOUCH_MOVE.toInt())
                out.writeFloat(event.xNorm)
                out.writeFloat(event.yNorm)
            }
            is ControlEvent.TouchUp -> {
                out.writeByte(CTRL_TOUCH_UP.toInt())
                out.writeFloat(event.xNorm)
                out.writeFloat(event.yNorm)
            }
        }
        out.flush()
    }

    @Throws(IOException::class)
    fun readControlEvent(input: DataInputStream): ControlEvent? {
        return when (input.readByte()) {
            CTRL_TAP -> ControlEvent.Tap(input.readFloat(), input.readFloat(), input.readInt())
            CTRL_SWIPE -> ControlEvent.Swipe(
                input.readFloat(), input.readFloat(),
                input.readFloat(), input.readFloat(),
                input.readInt()
            )
            CTRL_BACK -> ControlEvent.Back
            CTRL_HOME -> ControlEvent.Home
            CTRL_RECENTS -> ControlEvent.Recents
            CTRL_PING -> ControlEvent.Ping(input.readLong())
            CTRL_TOUCH_DOWN -> ControlEvent.TouchDown(input.readFloat(), input.readFloat())
            CTRL_TOUCH_MOVE -> ControlEvent.TouchMove(input.readFloat(), input.readFloat())
            CTRL_TOUCH_UP -> ControlEvent.TouchUp(input.readFloat(), input.readFloat())
            else -> null
        }
    }
}
