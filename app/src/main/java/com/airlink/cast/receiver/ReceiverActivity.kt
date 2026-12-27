package com.airlink.cast.receiver

import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.airlink.cast.databinding.ActivityReceiverBinding
import com.airlink.cast.protocol.CastProtocol
import com.airlink.cast.settings.CastConfig
import com.airlink.cast.settings.CastSettings
import com.airlink.cast.util.InsetsHelper
import com.airlink.cast.util.NetworkUtils
import com.airlink.cast.util.QrCodeUtils
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 接收端页面（v1.6）：
 * 1. 自动跟随发送端横竖屏旋转（无小窗黑边）
 * 2. 类似苹果 AssistiveTouch 的可拖拽半透明「悬浮灵动球」，零遮挡画面，点击展开毛玻璃控制菜单
 * 3. 反控接管锁：开启反控后，接收端全屏触控与系统侧滑返回均直接映射至发送端，直到在灵动球中点击「解冻本机」
 */
class ReceiverActivity : AppCompatActivity(), TextureView.SurfaceTextureListener, CastServer.Listener {

    private lateinit var binding: ActivityReceiverBinding
    private lateinit var castServer: CastServer
    private var audioReceiver: AudioReceiver? = null
    private lateinit var castConfig: CastConfig

    private var availableIps: List<NetworkUtils.InterfaceIp> = emptyList()
    private var selectedIpIndex: Int = 0

    private var renderSurface: Surface? = null
    private var videoWidth: Int = 0
    private var videoHeight: Int = 0
    private var manualRotationDeg: Int = 0
    private var fillScreenMode: Boolean = false
    private var isConnected: Boolean = false

    // 反控接管锁：为 true 时，接收端所有屏幕触控与侧滑返回均映射至发送端
    private var isTakeoverLocked: Boolean = true

    private val currentMatrix = Matrix()
    private val inverseMatrix = Matrix()

    // 实时流式反向触控状态
    private var downNormX: Float = 0f
    private var downNormY: Float = 0f
    private var lastMoveSendMs: Long = 0L
    private var lastSentNormX: Float = 0f
    private var lastSentNormY: Float = 0f

    // 悬浮灵动球拖拽状态
    private var ballDownRawX: Float = 0f
    private var ballDownRawY: Float = 0f
    private var ballStartX: Float = 0f
    private var ballStartY: Float = 0f
    private var ballMoved: Boolean = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityReceiverBinding.inflate(layoutInflater)
        setContentView(binding.root)

        InsetsHelper.applySystemBarPadding(binding.waitingPanel)

        castConfig = CastSettings.load(this)
        fillScreenMode = castConfig.fillScreen
        isTakeoverLocked = castConfig.enableReverseControl

        // 拦截接收端系统返回键 / 侧滑返回：反控接管锁定时直接映射为发送端返回上一级！
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.assistiveMenuOverlay.visibility == View.VISIBLE) {
                    binding.assistiveMenuOverlay.visibility = View.GONE
                    return
                }
                if (isConnected && castConfig.enableReverseControl && isTakeoverLocked) {
                    castServer.sendControlEvent(CastProtocol.ControlEvent.Back)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        binding.textureView.surfaceTextureListener = this
        binding.textureView.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val newW = right - left
            val newH = bottom - top
            if (newW != (oldRight - oldLeft) || newH != (oldBottom - oldTop)) {
                applyVideoTransform(newW, newH)
            }
        }

        // 画面触摸事件：反控锁定状态下全部实时映射给发送端
        binding.textureView.setOnTouchListener { _, event ->
            if (!isConnected) return@setOnTouchListener false
            if (binding.assistiveMenuOverlay.visibility == View.VISIBLE) {
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    binding.assistiveMenuOverlay.visibility = View.GONE
                }
                return@setOnTouchListener true
            }
            if (castConfig.enableReverseControl && isTakeoverLocked) {
                handleReverseTouch(event)
                return@setOnTouchListener true
            }
            false
        }

        setupFloatingBall()

        // 点击毛玻璃菜单空白背景关闭菜单
        binding.assistiveMenuOverlay.setOnClickListener {
            binding.assistiveMenuOverlay.visibility = View.GONE
        }
        binding.assistiveMenuCard.setOnClickListener { /* 消费点击，防止穿透关闭 */ }

        binding.btnBack.setOnClickListener { finish() }
        binding.btnSwitchIp.setOnClickListener { switchIpAndRefreshQr() }
        binding.btnRefreshNetwork.setOnClickListener { loadIpsAndRenderQr() }

        // 悬浮灵动球菜单内操作
        binding.btnMenuNavBack.setOnClickListener {
            castServer.sendControlEvent(CastProtocol.ControlEvent.Back)
            binding.assistiveMenuOverlay.visibility = View.GONE
        }
        binding.btnMenuNavHome.setOnClickListener {
            castServer.sendControlEvent(CastProtocol.ControlEvent.Home)
            binding.assistiveMenuOverlay.visibility = View.GONE
        }
        binding.btnMenuNavRecents.setOnClickListener {
            castServer.sendControlEvent(CastProtocol.ControlEvent.Recents)
            binding.assistiveMenuOverlay.visibility = View.GONE
        }
        binding.btnMenuToggleLock.setOnClickListener {
            isTakeoverLocked = !isTakeoverLocked
            updateTakeoverLockUi()
            val tip = if (isTakeoverLocked) {
                "已开启接管：侧滑返回与触控均操作发送端"
            } else {
                "已解冻本机：侧滑返回将作用于当前接收端"
            }
            Toast.makeText(this, tip, Toast.LENGTH_SHORT).show()
            binding.assistiveMenuOverlay.visibility = View.GONE
        }
        binding.btnMenuRotate.setOnClickListener {
            manualRotationDeg = (manualRotationDeg + 90) % 360
            applyVideoTransform()
            Toast.makeText(this, "画面已旋转至 ${manualRotationDeg}°", Toast.LENGTH_SHORT).show()
            binding.assistiveMenuOverlay.visibility = View.GONE
        }
        binding.btnMenuScale.setOnClickListener {
            fillScreenMode = !fillScreenMode
            binding.btnMenuScale.text = if (fillScreenMode) "缩放：铺满" else "缩放：适应"
            applyVideoTransform()
            binding.assistiveMenuOverlay.visibility = View.GONE
        }
        binding.btnMenuDisconnect.setOnClickListener {
            binding.assistiveMenuOverlay.visibility = View.GONE
            castServer.disconnectCurrentClient()
        }

        binding.btnMenuScale.text = if (fillScreenMode) "缩放：铺满" else "缩放：适应"
        updateTakeoverLockUi()
        loadIpsAndRenderQr()

        val effectiveVideoDelayMs = if (castConfig.enableAudio) castConfig.audioSyncDelayMs else 0
        castServer = CastServer(castConfig.port, castConfig.ultraLowLatency, effectiveVideoDelayMs, this)
        castServer.start()

        if (castConfig.enableAudio) {
            audioReceiver = AudioReceiver(castConfig.port + 1).apply { start() }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFloatingBall() {
        val alphaFraction = castConfig.floatingBallAlpha.coerceIn(15, 100) / 100f
        binding.floatingBall.alpha = alphaFraction

        binding.floatingBall.setOnTouchListener { v, event ->
            val parentW = binding.surfaceContainer.width.toFloat()
            val parentH = binding.surfaceContainer.height.toFloat()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    ballDownRawX = event.rawX
                    ballDownRawY = event.rawY
                    ballStartX = v.x
                    ballStartY = v.y
                    ballMoved = false
                    v.animate().alpha(0.95f).scaleX(1.08f).scaleY(1.08f).setDuration(100).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - ballDownRawX
                    val dy = event.rawY - ballDownRawY
                    if (abs(dx) > 10f || abs(dy) > 10f) ballMoved = true
                    if (ballMoved && parentW > 0 && parentH > 0) {
                        v.x = (ballStartX + dx).coerceIn(12f, parentW - v.width - 12f)
                        v.y = (ballStartY + dy).coerceIn(24f, parentH - v.height - 24f)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().alpha(alphaFraction).scaleX(1f).scaleY(1f).setDuration(150).start()
                    if (!ballMoved) {
                        toggleAssistiveMenu()
                    } else if (parentW > 0) {
                        // 松手自动吸附到左/右边缘
                        val targetX = if (v.x + v.width / 2f < parentW / 2f) 16f else parentW - v.width - 16f
                        v.animate().x(targetX).setDuration(180).start()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun toggleAssistiveMenu() {
        val next = if (binding.assistiveMenuOverlay.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        binding.assistiveMenuOverlay.visibility = next
    }

    private fun updateTakeoverLockUi() {
        if (!castConfig.enableReverseControl) {
            binding.menuReverseRow.visibility = View.GONE
            binding.btnMenuToggleLock.visibility = View.GONE
            return
        }
        binding.menuReverseRow.visibility = View.VISIBLE
        binding.btnMenuToggleLock.visibility = View.VISIBLE
        binding.btnMenuToggleLock.text = if (isTakeoverLocked) "解冻本机（当前：全接管）" else "恢复全接管（当前：已解冻）"
    }

    private fun scaleMoveWithSensitivity(rawX: Float, rawY: Float): Pair<Float, Float> {
        val factor = castConfig.swipeSensitivity.coerceIn(40, 150) / 100f
        val sx = (downNormX + (rawX - downNormX) * factor).coerceIn(0f, 1f)
        val sy = (downNormY + (rawY - downNormY) * factor).coerceIn(0f, 1f)
        return sx to sy
    }

    private fun handleReverseTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val pt = mapTouchToNormalizedVideo(event.x, event.y) ?: return
                downNormX = pt.first
                downNormY = pt.second
                lastSentNormX = pt.first
                lastSentNormY = pt.second
                lastMoveSendMs = System.currentTimeMillis()
                castServer.sendControlEvent(CastProtocol.ControlEvent.TouchDown(pt.first, pt.second))
            }
            MotionEvent.ACTION_MOVE -> {
                val now = System.currentTimeMillis()
                if (now - lastMoveSendMs < 14L) return
                val pt = mapTouchToNormalizedVideo(event.x, event.y) ?: return
                val (sx, sy) = scaleMoveWithSensitivity(pt.first, pt.second)
                if (hypot((sx - lastSentNormX).toDouble(), (sy - lastSentNormY).toDouble()) < 0.004) return
                lastMoveSendMs = now
                lastSentNormX = sx
                lastSentNormY = sy
                castServer.sendControlEvent(CastProtocol.ControlEvent.TouchMove(sx, sy))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val pt = mapTouchToNormalizedVideo(event.x, event.y)
                val (sx, sy) = if (pt != null) scaleMoveWithSensitivity(pt.first, pt.second) else (lastSentNormX to lastSentNormY)
                castServer.sendControlEvent(CastProtocol.ControlEvent.TouchUp(sx, sy))
            }
        }
    }

    private fun mapTouchToNormalizedVideo(touchX: Float, touchY: Float): Pair<Float, Float>? {
        val viewW = binding.textureView.width
        val viewH = binding.textureView.height
        if (viewW <= 0 || viewH <= 0) return null
        if (!currentMatrix.invert(inverseMatrix)) return null
        val pts = floatArrayOf(touchX, touchY)
        inverseMatrix.mapPoints(pts)
        return (pts[0] / viewW.toFloat()).coerceIn(0f, 1f) to (pts[1] / viewH.toFloat()).coerceIn(0f, 1f)
    }

    private fun syncOrientationToVideo(w: Int, h: Int) {
        if (!castConfig.autoFollowOrientation || w <= 0 || h <= 0) return
        requestedOrientation = if (w > h) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        binding.textureView.post { applyVideoTransform() }
    }

    override fun onDestroy() {
        audioReceiver?.stop()
        audioReceiver = null
        castServer.stop()
        renderSurface?.release()
        renderSurface = null
        super.onDestroy()
    }

    private fun loadIpsAndRenderQr() {
        availableIps = NetworkUtils.getLocalIpv4Addresses()
        selectedIpIndex = 0
        renderCurrentQr()
    }

    private fun switchIpAndRefreshQr() {
        if (availableIps.size <= 1) {
            Toast.makeText(this, "当前仅检测到一个可用网卡地址", Toast.LENGTH_SHORT).show()
            return
        }
        selectedIpIndex = (selectedIpIndex + 1) % availableIps.size
        renderCurrentQr()
    }

    private fun renderCurrentQr() {
        val current = availableIps.getOrNull(selectedIpIndex)
        if (current == null) {
            binding.ivQrCode.setImageDrawable(null)
            binding.tvIpAddress.text = "未检测到 Wi-Fi 或热点 IP"
            binding.tvNetworkHint.text = "请让双方连接同一 Wi-Fi，或开启热点后点击刷新"
            binding.btnSwitchIp.visibility = View.GONE
            return
        }

        val payload = CastProtocol.buildQrPayload(current.ipAddress, castConfig.port)
        binding.ivQrCode.setImageBitmap(QrCodeUtils.generateQrBitmap(payload, 540))
        binding.tvIpAddress.text = "${current.ipAddress}:${castConfig.port}"
        val modeInfo = buildList {
            add("网卡：${current.label}")
            if (castConfig.enableAudio) add("音频已开")
            if (castConfig.enableReverseControl) add("反控已开")
        }.joinToString(" · ")
        binding.tvNetworkHint.text = modeInfo
        binding.btnSwitchIp.visibility = if (availableIps.size > 1) View.VISIBLE else View.GONE
    }

    private fun applyVideoTransform(
        viewW: Int = binding.textureView.width,
        viewH: Int = binding.textureView.height
    ) {
        if (videoWidth <= 0 || videoHeight <= 0 || viewW <= 0 || viewH <= 0) return

        val cx = viewW / 2f
        val cy = viewH / 2f
        val isRotated90 = (manualRotationDeg % 180 != 0)
        val effectiveW = if (isRotated90) videoHeight.toFloat() else videoWidth.toFloat()
        val effectiveH = if (isRotated90) videoWidth.toFloat() else videoHeight.toFloat()

        val scale = if (fillScreenMode) {
            maxOf(viewW / effectiveW, viewH / effectiveH)
        } else {
            minOf(viewW / effectiveW, viewH / effectiveH)
        }

        val finalW = videoWidth * scale
        val finalH = videoHeight * scale

        currentMatrix.reset()
        currentMatrix.setScale(finalW / viewW.toFloat(), finalH / viewH.toFloat(), cx, cy)
        if (manualRotationDeg != 0) {
            currentMatrix.postRotate(manualRotationDeg.toFloat(), cx, cy)
        }
        binding.textureView.setTransform(currentMatrix)
    }

    private fun setImmersiveMode(enabled: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (enabled) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        renderSurface?.release()
        renderSurface = Surface(surfaceTexture)
        castServer.setSurface(renderSurface)
        applyVideoTransform(width, height)
    }

    override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        applyVideoTransform(width, height)
    }

    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
        castServer.setSurface(null)
        renderSurface?.release()
        renderSurface = null
        return true
    }

    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit

    override fun onWaiting(port: Int) {
        runOnUiThread {
            isConnected = false
            manualRotationDeg = 0
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            binding.waitingPanel.visibility = View.VISIBLE
            binding.floatingBall.visibility = View.GONE
            binding.tvLiveHud.visibility = View.GONE
            binding.assistiveMenuOverlay.visibility = View.GONE
            binding.tvStatusBadge.text = "等待发送端连接 · 端口 $port"
            setImmersiveMode(false)
            loadIpsAndRenderQr()
        }
    }

    override fun onClientConnected(clientIp: String, width: Int, height: Int, fps: Int) {
        runOnUiThread {
            isConnected = true
            videoWidth = width
            videoHeight = height
            manualRotationDeg = 0
            isTakeoverLocked = castConfig.enableReverseControl
            updateTakeoverLockUi()
            binding.waitingPanel.visibility = View.GONE
            binding.floatingBall.visibility = View.VISIBLE
            binding.assistiveMenuOverlay.visibility = View.GONE
            binding.tvMenuConnInfo.text = "$clientIp · ${width}×${height}"
            binding.tvMenuStats.text = "同步中..."
            val hasAnyStat = castConfig.showFpsStat || castConfig.showLatencyStat || castConfig.showBitrateStat || castConfig.showResolutionStat
            binding.tvLiveHud.visibility = if (castConfig.showStatsOverlay && hasAnyStat) View.VISIBLE else View.GONE
            binding.tvLiveHud.text = "同步中..."
            setImmersiveMode(true)
            syncOrientationToVideo(width, height)
            binding.textureView.post { applyVideoTransform() }
        }
    }

    override fun onVideoSizeChanged(width: Int, height: Int, fromResize: Boolean) {
        runOnUiThread {
            if (width != videoWidth || height != videoHeight) {
                videoWidth = width
                videoHeight = height
                if (fromResize) {
                    manualRotationDeg = 0
                    syncOrientationToVideo(width, height)
                }
                binding.tvMenuConnInfo.text = "分辨率已同步 · ${width}×${height}"
                binding.textureView.post { applyVideoTransform() }
            }
        }
    }

    override fun onStatsUpdate(renderedFps: Int, bitrateMbps: Double, latencyMs: Int) {
        runOnUiThread {
            if (!isConnected) return@runOnUiThread
            val parts = buildList {
                if (castConfig.showFpsStat) add("${renderedFps}FPS")
                if (castConfig.showLatencyStat) add(if (latencyMs > 0) "${latencyMs}ms" else "--ms")
                if (castConfig.showBitrateStat) add(String.format(Locale.US, "%.1fM", bitrateMbps))
                if (castConfig.showResolutionStat && videoWidth > 0 && videoHeight > 0) add("${videoWidth}×${videoHeight}")
            }
            val text = if (parts.isEmpty()) "已连接" else parts.joinToString(" · ")
            binding.tvMenuStats.text = text
            if (castConfig.showStatsOverlay && parts.isNotEmpty()) {
                binding.tvLiveHud.visibility = View.VISIBLE
                binding.tvLiveHud.text = text
            } else {
                binding.tvLiveHud.visibility = View.GONE
            }
        }
    }

    override fun onClientDisconnected(reason: String) {
        runOnUiThread {
            isConnected = false
            Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onError(message: String) {
        runOnUiThread { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    }
}
