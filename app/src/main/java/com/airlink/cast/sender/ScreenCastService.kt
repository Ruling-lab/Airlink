package com.airlink.cast.sender

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.airlink.cast.R
import com.airlink.cast.protocol.CastProtocol
import com.airlink.cast.settings.CastConfig
import com.airlink.cast.settings.CastSettings
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCastService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var socket: Socket? = null
    private var audioSocket: DatagramSocket? = null
    private var audioRecord: AudioRecord? = null
    private var streamingThread: Thread? = null
    private var controlThread: Thread? = null
    private var audioThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val isStreaming = AtomicBoolean(false)

    // 动态横竖屏切换检测
    private var displayManager: DisplayManager? = null
    private var activeConfig: CastConfig = CastConfig()
    @Volatile private var currentEncWidth: Int = 0
    @Volatile private var currentEncHeight: Int = 0
    @Volatile private var pendingWidth: Int = 0
    @Volatile private var pendingHeight: Int = 0
    @Volatile private var pendingDpi: Int = 320
    private val pendingResize = AtomicBoolean(false)
    private val pendingPongTimeMs = java.util.concurrent.atomic.AtomicLong(0L)

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || !isStreaming.get()) return
            val (w, h, dpi) = computeCaptureSize(activeConfig.maxLongEdge)
            if (w != currentEncWidth || h != currentEncHeight) {
                pendingWidth = w
                pendingHeight = h
                pendingDpi = dpi
                pendingResize.set(true)
            }
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopCasting("系统已停止屏幕共享")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCasting("已手动停止投屏")
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val cfg = CastSettings.load(this)
                activeConfig = cfg
                val targetIp = intent.getStringExtra(EXTRA_IP).orEmpty()
                val targetPort = intent.getIntExtra(EXTRA_PORT, cfg.port)
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (targetIp.isBlank() || resultData == null || resultCode != Activity.RESULT_OK) {
                    notifyStatus(false, "投屏启动参数无效")
                    stopSelf()
                    return START_NOT_STICKY
                }

                val canCaptureAudio = cfg.enableAudio &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

                startAsForeground(targetIp, targetPort, canCaptureAudio)
                startCasting(targetIp, targetPort, cfg, canCaptureAudio, resultCode, resultData)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    private fun acquireKeepAliveLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AirLink::CastWakeLock").apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {}

        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "AirLink::CastWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseKeepAliveLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
        wifiLock = null
    }

    private fun startAsForeground(ip: String, port: Int, withAudio: Boolean) {
        val channelId = "airlink_mirror_channel"
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(channelId, "AirLink 轻映服务", NotificationManager.IMPORTANCE_LOW)
            )
        }

        val stopPending = PendingIntent.getService(
            this, 1,
            Intent(this, ScreenCastService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openPending = PendingIntent.getActivity(
            this, 2,
            Intent(this, SenderActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("正在投屏")
            .setContentText("目标地址：$ip:$port")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openPending)
            .addAction(0, "停止投屏", stopPending)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val types = if (withAudio) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(NOTIFICATION_ID, notification, types)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startCasting(
        ip: String,
        port: Int,
        cfg: CastConfig,
        withAudio: Boolean,
        resultCode: Int,
        resultData: Intent
    ) {
        if (!isStreaming.compareAndSet(false, true)) return
        acquireKeepAliveLocks()

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            stopCasting("无法获取系统录屏权限")
            return
        }
        mediaProjection = projection
        projection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

        displayManager = (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).also {
            it.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        }

        val (encWidth, encHeight, densityDpi) = computeCaptureSize(cfg.maxLongEdge)
        currentEncWidth = encWidth
        currentEncHeight = encHeight
        val fps = cfg.fps
        val bitrateBps = cfg.bitrateMbps * 1_000_000

        streamingThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            try {
                notifyStatus(true, "正在连接 $ip:$port ...")
                val sock = Socket().apply {
                    tcpNoDelay = true
                    if (cfg.ultraLowLatency) {
                        sendBufferSize = 65536
                        try { trafficClass = 0x10 } catch (_: Exception) {}
                    }
                    connect(InetSocketAddress(ip, port), 5_000)
                }
                socket = sock
                val output = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 8192))

                CastProtocol.writeHandshake(output, CastProtocol.Handshake(encWidth, encHeight, fps))

                if (cfg.enableReverseControl) startControlReader(sock)
                if (withAudio) startAudioStreamer(ip, port + 1, projection)

                var codec = createEncoder(encWidth, encHeight, fps, bitrateBps, cfg)
                encoder = codec
                var surface = codec.createInputSurface()
                inputSurface = surface
                codec.start()

                virtualDisplay = projection.createVirtualDisplay(
                    "AirLink-Display", encWidth, encHeight, densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surface, null, null
                )

                notifyStatus(true, "已连接 $ip:$port (${encWidth}×${encHeight} · ${fps}FPS)")

                val bufferInfo = MediaCodec.BufferInfo()
                var lastPacketTimeMs = System.currentTimeMillis()
                var reusableBuf = ByteArray(131072)

                while (isStreaming.get() && !sock.isClosed) {
                    val pongTs = pendingPongTimeMs.getAndSet(0L)
                    if (pongTs > 0L) {
                        CastProtocol.writePacket(output, CastProtocol.TYPE_PONG, pongTs, ByteArray(0), 0)
                    }
                    // 发送端横竖屏切换：无缝动态调整编码器与 VirtualDisplay 分辨率，彻底消除黑边小窗
                    if (pendingResize.compareAndSet(true, false)) {
                        val nw = pendingWidth
                        val nh = pendingHeight
                        val ndpi = pendingDpi
                        if (nw != currentEncWidth || nh != currentEncHeight) {
                            try { codec.stop(); codec.release() } catch (_: Exception) {}
                            try { surface.release() } catch (_: Exception) {}

                            currentEncWidth = nw
                            currentEncHeight = nh

                            val resizePayload = CastProtocol.encodeResizePayload(nw, nh)
                            CastProtocol.writePacket(output, CastProtocol.TYPE_RESIZE, 0L, resizePayload)

                            codec = createEncoder(nw, nh, fps, bitrateBps, cfg)
                            encoder = codec
                            surface = codec.createInputSurface()
                            inputSurface = surface
                            codec.start()

                            virtualDisplay?.resize(nw, nh, ndpi)
                            virtualDisplay?.surface = surface
                            notifyStatus(true, "已连接 $ip:$port (${nw}×${nh} · ${fps}FPS)")
                            lastPacketTimeMs = System.currentTimeMillis()
                            continue
                        }
                    }

                    val outIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                    when {
                        outIndex >= 0 -> {
                            val encoded = codec.getOutputBuffer(outIndex)
                            val size = bufferInfo.size
                            if (encoded != null && size > 0) {
                                if (reusableBuf.size < size) reusableBuf = ByteArray(size)
                                encoded.position(bufferInfo.offset)
                                encoded.limit(bufferInfo.offset + size)
                                encoded.get(reusableBuf, 0, size)

                                val packetType = when {
                                    (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 -> CastProtocol.TYPE_CONFIG
                                    (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 -> CastProtocol.TYPE_KEYFRAME
                                    else -> CastProtocol.TYPE_FRAME
                                }
                                CastProtocol.writePacket(output, packetType, bufferInfo.presentationTimeUs, reusableBuf, size)
                                lastPacketTimeMs = System.currentTimeMillis()
                            }
                            codec.releaseOutputBuffer(outIndex, false)
                        }
                        outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            val now = System.currentTimeMillis()
                            if (now - lastPacketTimeMs >= 3_000) {
                                CastProtocol.writePacket(output, CastProtocol.TYPE_HEARTBEAT, 0L, ByteArray(0), 0)
                                lastPacketTimeMs = now
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Streaming failed", e)
                if (isStreaming.get()) {
                    notifyStatus(false, "连接已断开：${e.message ?: "请检查网络或后台保活设置"}")
                }
            } finally {
                cleanup()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, "AirLink-Sender").apply { start() }
    }

    private fun startControlReader(sock: Socket) {
        controlThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            try {
                val input = DataInputStream(sock.getInputStream())
                while (isStreaming.get() && !sock.isClosed) {
                    val event = CastProtocol.readControlEvent(input) ?: continue
                    when (event) {
                        is CastProtocol.ControlEvent.Tap ->
                            RemoteControlAccessibilityService.performTap(event.xNorm, event.yNorm, event.durationMs)
                        is CastProtocol.ControlEvent.Swipe ->
                            RemoteControlAccessibilityService.performSwipe(event.x1, event.y1, event.x2, event.y2, event.durationMs)
                        is CastProtocol.ControlEvent.TouchDown ->
                            RemoteControlAccessibilityService.performTouchDown(event.xNorm, event.yNorm)
                        is CastProtocol.ControlEvent.TouchMove ->
                            RemoteControlAccessibilityService.performTouchMove(event.xNorm, event.yNorm)
                        is CastProtocol.ControlEvent.TouchUp ->
                            RemoteControlAccessibilityService.performTouchUp(event.xNorm, event.yNorm)
                        CastProtocol.ControlEvent.Back -> RemoteControlAccessibilityService.performBack()
                        CastProtocol.ControlEvent.Home -> RemoteControlAccessibilityService.performHome()
                        CastProtocol.ControlEvent.Recents -> RemoteControlAccessibilityService.performRecents()
                        is CastProtocol.ControlEvent.Ping -> {
                            // 直接通过独立的输出锁回传 PONG（此处由流线程发送或直接写入）
                            pendingPongTimeMs.set(event.sentTimeMs)
                        }
                    }
                }
            } catch (_: Exception) {}
        }, "AirLink-CtrlRx").apply { start() }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioStreamer(ip: String, audioPort: Int, projection: MediaProjection) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        audioThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                val targetAddr = InetAddress.getByName(ip)
                val sock = DatagramSocket().apply {
                    sendBufferSize = 8 * 1024
                    try { trafficClass = 0x10 } catch (_: Exception) {}
                }
                audioSocket = sock

                val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                val minBuf = AudioRecord.getMinBufferSize(
                    CastProtocol.AUDIO_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(CastProtocol.AUDIO_CHUNK_BYTES * 2)

                val recorder = AudioRecord.Builder()
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(CastProtocol.AUDIO_SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setAudioPlaybackCaptureConfig(captureConfig)
                    .build()
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    recorder.release()
                    Log.w(TAG, "AudioRecord failed to initialize")
                    return@Thread
                }
                audioRecord = recorder
                recorder.startRecording()

                val sessionId = (System.nanoTime() xor System.currentTimeMillis()).toInt().let { if (it == 0) 1 else it }
                var seq = 0
                val headerSize = CastProtocol.AUDIO_UDP_HEADER_BYTES
                val chunkBytes = CastProtocol.AUDIO_CHUNK_BYTES
                val packetBuf = ByteArray(headerSize + chunkBytes)
                val headerView = ByteBuffer.wrap(packetBuf, 0, headerSize)
                val datagram = DatagramPacket(packetBuf, packetBuf.size, targetAddr, audioPort)

                while (isStreaming.get() && !sock.isClosed) {
                    val read = recorder.read(packetBuf, headerSize, chunkBytes, AudioRecord.READ_BLOCKING)
                    if (read > 0) {
                        headerView.clear()
                        headerView.putInt(sessionId)
                        headerView.putInt(seq++)
                        datagram.length = headerSize + read
                        sock.send(datagram)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Audio streaming ended: ${e.message}")
            } finally {
                try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
                audioRecord = null
                try { audioSocket?.close() } catch (_: Exception) {}
                audioSocket = null
            }
        }, "AirLink-AudioTx").apply { start() }
    }

    private fun computeCaptureSize(maxLongEdge: Int): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)

        val rawW = metrics.widthPixels.coerceAtLeast(320)
        val rawH = metrics.heightPixels.coerceAtLeast(320)
        val longEdge = maxOf(rawW, rawH)
        val scale = if (maxLongEdge > 0 && longEdge > maxLongEdge) {
            maxLongEdge.toFloat() / longEdge.toFloat()
        } else 1f

        val w = ((rawW * scale).toInt() / 16) * 16
        val h = ((rawH * scale).toInt() / 16) * 16
        return Triple(w.coerceAtLeast(320), h.coerceAtLeast(320), metrics.densityDpi)
    }

    private fun createEncoder(width: Int, height: Int, fps: Int, bitrateBps: Int, cfg: CastConfig): MediaCodec {
        if (cfg.ultraLowLatency) {
            try {
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, cfg.iFrameIntervalSec)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                    setInteger(MediaFormat.KEY_LATENCY, 0)
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                    setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                    configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Low-latency encoder fallback: ${e.message}")
            }
        }

        val fallback = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, cfg.iFrameIntervalSec)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(fallback, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
    }

    private fun stopCasting(reason: String) {
        isStreaming.set(false)
        notifyStatus(false, reason)
        cleanup()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanup() {
        isStreaming.set(false)
        try { displayManager?.unregisterDisplayListener(displayListener) } catch (_: Exception) {}
        displayManager = null
        releaseKeepAliveLocks()
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        try { audioSocket?.close() } catch (_: Exception) {}
        audioSocket = null
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { encoder?.stop(); encoder?.release() } catch (_: Exception) {}
        encoder = null
        try { inputSurface?.release() } catch (_: Exception) {}
        inputSurface = null
        try { mediaProjection?.unregisterCallback(projectionCallback); mediaProjection?.stop() } catch (_: Exception) {}
        mediaProjection = null
    }

    private fun notifyStatus(active: Boolean, message: String) {
        currentStatusRunning = active
        currentStatusMessage = message
        sendBroadcast(Intent(ACTION_STATUS_CHANGED).apply {
            setPackage(packageName)
            putExtra(EXTRA_RUNNING, active)
            putExtra(EXTRA_STATUS_MESSAGE, message)
        })
    }

    companion object {
        private const val TAG = "ScreenCastService"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.airlink.cast.action.START_CAST"
        const val ACTION_STOP = "com.airlink.cast.action.STOP_CAST"
        const val ACTION_STATUS_CHANGED = "com.airlink.cast.action.STATUS_CHANGED"
        const val EXTRA_IP = "extra_ip"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_RUNNING = "extra_running"
        const val EXTRA_STATUS_MESSAGE = "extra_status_message"

        @Volatile var currentStatusRunning: Boolean = false
            private set
        @Volatile var currentStatusMessage: String = "未连接"
            private set
    }
}
