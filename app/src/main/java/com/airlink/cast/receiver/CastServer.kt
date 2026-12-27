package com.airlink.cast.receiver

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.airlink.cast.protocol.CastProtocol
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class CastServer(
    private val port: Int,
    private val ultraLowLatency: Boolean,
    private val videoDelayMs: Int = 0,
    private val listener: Listener
) {

    private class DelayedPacket(
        val packet: CastProtocol.FramePacket,
        val releaseAtMs: Long
    )

    interface Listener {
        fun onWaiting(port: Int)
        fun onClientConnected(clientIp: String, width: Int, height: Int, fps: Int)
        fun onVideoSizeChanged(width: Int, height: Int, fromResize: Boolean)
        fun onStatsUpdate(renderedFps: Int, bitrateMbps: Double, latencyMs: Int)
        fun onClientDisconnected(reason: String)
        fun onError(message: String)
    }

    private val running = AtomicBoolean(false)
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var activeClient: Socket? = null
    @Volatile private var controlOutput: DataOutputStream? = null
    @Volatile private var outputSurface: Surface? = null
    private var serverThread: Thread? = null
    private val controlExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AirLink-CtrlTx").apply { priority = Thread.MAX_PRIORITY }
    }

    fun setSurface(surface: Surface?) {
        outputSurface = surface
    }

    fun sendControlEvent(event: CastProtocol.ControlEvent) {
        val out = controlOutput ?: return
        controlExecutor.execute {
            try {
                CastProtocol.writeControlEvent(out, event)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to send control event: ${e.message}")
            }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        serverThread = Thread({ runServerLoop() }, "AirLink-Server").apply { start() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        controlOutput = null
        try { activeClient?.close() } catch (_: Exception) {}
        try { serverSocket?.close() } catch (_: Exception) {}
        serverThread?.interrupt()
        serverThread = null
        controlExecutor.shutdownNow()
    }

    fun disconnectCurrentClient() {
        try { activeClient?.close() } catch (_: Exception) {}
    }

    private fun runServerLoop() {
        try {
            val ss = ServerSocket().apply {
                reuseAddress = true
                if (ultraLowLatency) receiveBufferSize = 65536
                bind(InetSocketAddress(port))
            }
            serverSocket = ss
            listener.onWaiting(port)

            while (running.get()) {
                val client = try {
                    ss.accept()
                } catch (e: Exception) {
                    if (running.get()) listener.onError("监听异常: ${e.message}")
                    break
                }
                activeClient = client
                handleClient(client)
                activeClient = null
                controlOutput = null
                if (running.get()) listener.onWaiting(port)
            }
        } catch (e: Exception) {
            if (running.get()) listener.onError("启动接收服务失败: ${e.message}")
        } finally {
            try { serverSocket?.close() } catch (_: Exception) {}
            serverSocket = null
        }
    }

    private fun handleClient(socket: Socket) {
        var decoder: MediaCodec? = null
        var renderActive = AtomicBoolean(false)
        var renderThread: Thread? = null
        var feederThread: Thread? = null
        val delayQueue = LinkedBlockingQueue<DelayedPacket>(60)
        val effectiveDelayMs = videoDelayMs.coerceIn(0, 300)
        val clientIp = socket.inetAddress?.hostAddress ?: "未知设备"

        fun feedPacketToDecoder(codec: MediaCodec, packet: CastProtocol.FramePacket) {
            var inputIndex = codec.dequeueInputBuffer(10_000)
            while (inputIndex < 0 && running.get() && !socket.isClosed) {
                inputIndex = codec.dequeueInputBuffer(5_000)
            }
            if (inputIndex >= 0) {
                val inputBuffer = codec.getInputBuffer(inputIndex)
                inputBuffer?.clear()
                inputBuffer?.put(packet.data)
                val flags = when (packet.type) {
                    CastProtocol.TYPE_CONFIG -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                    CastProtocol.TYPE_KEYFRAME -> MediaCodec.BUFFER_FLAG_KEY_FRAME
                    else -> 0
                }
                codec.queueInputBuffer(inputIndex, 0, packet.data.size, packet.ptsUs, flags)
            }
        }

        fun stopDecoderAndRender() {
            renderActive.set(false)
            delayQueue.clear()
            try { feederThread?.interrupt(); feederThread?.join(300) } catch (_: Exception) {}
            feederThread = null
            try { renderThread?.join(300) } catch (_: Exception) {}
            renderThread = null
            try { decoder?.stop(); decoder?.release() } catch (_: Exception) {}
            decoder = null
        }

        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 15_000
            if (ultraLowLatency) {
                socket.receiveBufferSize = 65536
                try { socket.trafficClass = 0x10 } catch (_: Exception) {}
            }

            controlOutput = DataOutputStream(socket.getOutputStream())
            val input = DataInputStream(socket.getInputStream())
            val handshake = CastProtocol.readHandshake(input)

            var surface = outputSurface
            var waitCount = 0
            while ((surface == null || !surface.isValid) && waitCount < 40 && running.get()) {
                Thread.sleep(50)
                surface = outputSurface
                waitCount++
            }
            if (surface == null || !surface.isValid) throw IllegalStateException("画面渲染画布尚未就绪")

            listener.onClientConnected(clientIp, handshake.width, handshake.height, handshake.fps)
            val receivedBytes = AtomicLong(0L)
            val lastLatencyMs = java.util.concurrent.atomic.AtomicInteger(-1)

            fun startDecoderAndRender(w: Int, h: Int, fps: Int): MediaCodec {
                val surf = outputSurface
                if (surf == null || !surf.isValid) throw IllegalStateException("渲染画布不可用")
                val codec = createDecoder(w, h, fps, surf)
                decoder = codec
                val flag = AtomicBoolean(true)
                renderActive = flag
                renderThread = Thread({
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
                    val bufferInfo = MediaCodec.BufferInfo()
                    var renderedFrames = 0
                    var lastStatMs = System.currentTimeMillis()

                    while (flag.get() && running.get()) {
                        try {
                            val outIndex = codec.dequeueOutputBuffer(bufferInfo, 5_000)
                            when {
                                outIndex >= 0 -> {
                                    codec.releaseOutputBuffer(outIndex, true)
                                    renderedFrames++
                                }
                                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                    val fmt = codec.outputFormat
                                    val actualW = if (fmt.containsKey("crop-right") && fmt.containsKey("crop-left")) {
                                        fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1
                                    } else fmt.getInteger(MediaFormat.KEY_WIDTH)
                                    val actualH = if (fmt.containsKey("crop-bottom") && fmt.containsKey("crop-top")) {
                                        fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1
                                    } else fmt.getInteger(MediaFormat.KEY_HEIGHT)
                                    if (actualW > 0 && actualH > 0) {
                                        listener.onVideoSizeChanged(actualW, actualH, false)
                                    }
                                }
                            }
                            val now = System.currentTimeMillis()
                            val elapsed = now - lastStatMs
                            if (elapsed >= 1000L) {
                                val curFps = (renderedFrames * 1000L / elapsed).toInt()
                                val bytes = receivedBytes.getAndSet(0L)
                                val mbps = (bytes * 8.0) / (elapsed * 1000.0)
                                listener.onStatsUpdate(curFps, mbps, lastLatencyMs.get())
                                sendControlEvent(CastProtocol.ControlEvent.Ping(System.currentTimeMillis()))
                                renderedFrames = 0
                                lastStatMs = now
                            }
                        } catch (e: Exception) {
                            if (flag.get() && running.get()) Log.w(TAG, "Render loop exit: ${e.message}")
                            break
                        }
                    }
                }, "AirLink-Render").apply { start() }
                if (effectiveDelayMs > 0) {
                    delayQueue.clear()
                    feederThread = Thread({
                        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
                        while (flag.get() && running.get() && !socket.isClosed) {
                            try {
                                val item = delayQueue.poll(10L, TimeUnit.MILLISECONDS) ?: continue
                                val waitMs = item.releaseAtMs - SystemClock.elapsedRealtime()
                                if (waitMs > 0L) {
                                    Thread.sleep(waitMs.coerceAtMost(500L))
                                }
                                if (!flag.get() || !running.get() || socket.isClosed) break
                                feedPacketToDecoder(codec, item.packet)
                            } catch (_: InterruptedException) {
                                break
                            } catch (e: Exception) {
                                if (flag.get() && running.get()) Log.w(TAG, "Video delay feeder exit: ${e.message}")
                                break
                            }
                        }
                    }, "AirLink-VideoDelayFeeder").apply { start() }
                }
                return codec
            }

            var codec = startDecoderAndRender(handshake.width, handshake.height, handshake.fps)
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

            while (running.get() && !socket.isClosed) {
                val packet = CastProtocol.readPacket(input)
                if (packet.type == CastProtocol.TYPE_HEARTBEAT) continue
                if (packet.type == CastProtocol.TYPE_PONG) {
                    val rtt = (System.currentTimeMillis() - packet.ptsUs).toInt().coerceIn(1, 9999)
                    lastLatencyMs.set(rtt)
                    continue
                }

                // 发送端动态横竖屏切换：无缝重建解码器并通知接收端自动旋转！
                if (packet.type == CastProtocol.TYPE_RESIZE) {
                    val newSize = CastProtocol.decodeResizePayload(packet.data) ?: continue
                    stopDecoderAndRender()
                    listener.onVideoSizeChanged(newSize.first, newSize.second, true)
                    codec = startDecoderAndRender(newSize.first, newSize.second, handshake.fps)
                    continue
                }

                if (packet.data.isEmpty()) continue
                receivedBytes.addAndGet(packet.data.size.toLong())

                if (effectiveDelayMs > 0) {
                    val releaseAt = if (packet.type == CastProtocol.TYPE_CONFIG) {
                        0L
                    } else {
                        SystemClock.elapsedRealtime() + effectiveDelayMs
                    }
                    if (!delayQueue.offer(DelayedPacket(packet, releaseAt))) {
                        delayQueue.poll()
                        delayQueue.offer(DelayedPacket(packet, releaseAt))
                    }
                } else {
                    feedPacketToDecoder(codec, packet)
                }
            }
            listener.onClientDisconnected("发送端已停止投屏")
        } catch (_: EOFException) {
            listener.onClientDisconnected("发送端已断开连接")
        } catch (e: Exception) {
            Log.w(TAG, "Client session ended: ${e.message}")
            listener.onClientDisconnected("连接已中断：${e.message ?: "网络断开"}")
        } finally {
            controlOutput = null
            stopDecoderAndRender()
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun createDecoder(width: Int, height: Int, fps: Int, surface: Surface): MediaCodec {
        if (ultraLowLatency) {
            try {
                val lowLatencyFormat = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, width, height
                ).apply {
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, width * height)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                    setInteger(MediaFormat.KEY_LATENCY, 0)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                }
                return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                    configure(lowLatencyFormat, surface, null, 0)
                    start()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Low-latency decoder fallback: ${e.message}")
            }
        }

        val fallbackFormat = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC, width, height
        ).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, width * height)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
        }
        return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(fallbackFormat, surface, null, 0)
            start()
        }
    }

    companion object {
        private const val TAG = "CastServer"
    }
}
