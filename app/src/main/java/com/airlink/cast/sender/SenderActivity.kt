package com.airlink.cast.sender

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.airlink.cast.R
import com.airlink.cast.databinding.ActivitySenderBinding
import com.airlink.cast.protocol.CastProtocol
import com.airlink.cast.settings.CastSettings
import com.airlink.cast.settings.SettingsActivity
import com.airlink.cast.util.InsetsHelper
import com.airlink.cast.util.KeepAliveHelper
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class SenderActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySenderBinding

    private var pendingIp: String = ""
    private var pendingPort: Int = CastProtocol.DEFAULT_PORT

    private val prefs by lazy { getSharedPreferences("airlink_prefs", Context.MODE_PRIVATE) }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val running = intent?.getBooleanExtra(ScreenCastService.EXTRA_RUNNING, false) ?: false
            val message = intent?.getStringExtra(ScreenCastService.EXTRA_STATUS_MESSAGE).orEmpty()
            updateUiState(running, message)
        }
    }

    private val runtimePermissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refreshKeepAliveBanner()
            requestScreenCapture()
        }

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@registerForActivityResult
        val endpoint = CastProtocol.parseQrPayload(contents)
        if (endpoint == null) {
            Toast.makeText(this, "未识别到有效的 AirLink 二维码：$contents", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        binding.etTargetIp.setText(endpoint.ip)
        binding.etTargetPort.setText(endpoint.port.toString())
        beginConnectFlow(endpoint.ip, endpoint.port)
    }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                val serviceIntent = Intent(this, ScreenCastService::class.java).apply {
                    action = ScreenCastService.ACTION_START
                    putExtra(ScreenCastService.EXTRA_IP, pendingIp)
                    putExtra(ScreenCastService.EXTRA_PORT, pendingPort)
                    putExtra(ScreenCastService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(ScreenCastService.EXTRA_RESULT_DATA, result.data)
                }
                ContextCompat.startForegroundService(this, serviceIntent)
            } else {
                Toast.makeText(this, "已取消屏幕共享授权", Toast.LENGTH_SHORT).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivitySenderBinding.inflate(layoutInflater)
        setContentView(binding.root)
        InsetsHelper.applySystemBarPadding(binding.rootContainer)

        binding.btnBack.setOnClickListener { finish() }
        binding.btnOpenSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        binding.btnGuideBattery.setOnClickListener { KeepAliveHelper.openBatteryOptimizationSettings(this) }
        binding.btnGuideNotif.setOnClickListener { KeepAliveHelper.openNotificationSettings(this) }
        binding.btnGuideOem.setOnClickListener { KeepAliveHelper.openOemAutoStartSettings(this) }
        binding.btnMarkOemDone.setOnClickListener {
            val current = KeepAliveHelper.checkStatus(this).oemConfirmed
            KeepAliveHelper.setOemConfirmed(this, !current)
            refreshKeepAliveBanner()
        }

        val cfg = CastSettings.load(this)
        binding.etTargetIp.setText(prefs.getString(KEY_LAST_IP, ""))
        binding.etTargetPort.setText(prefs.getInt(KEY_LAST_PORT, cfg.port).toString())

        binding.btnScanQr.setOnClickListener {
            val options = ScanOptions().apply {
                setCaptureActivity(PortraitCaptureActivity::class.java)
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("请对准接收端屏幕上的 AirLink 二维码")
                setBeepEnabled(false)
                setOrientationLocked(false)
            }
            qrScanLauncher.launch(options)
        }

        binding.btnConnectIp.setOnClickListener {
            val defaultPort = CastSettings.load(this).port
            val ip = binding.etTargetIp.text?.toString()?.trim().orEmpty()
            val port = binding.etTargetPort.text?.toString()?.trim()?.toIntOrNull() ?: defaultPort
            if (!CastProtocol.isValidIpv4(ip)) {
                Toast.makeText(this, "请输入正确的 IPv4 地址（例如 192.168.43.1）", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (port !in 1024..65534) {
                Toast.makeText(this, "端口范围需在 1024 ~ 65534 之间", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            beginConnectFlow(ip, port)
        }

        binding.btnStopCast.setOnClickListener {
            startService(Intent(this, ScreenCastService::class.java).apply {
                action = ScreenCastService.ACTION_STOP
            })
        }
    }

    override fun onResume() {
        super.onResume()
        val cfg = CastSettings.load(this)
        val tags = buildList {
            add(CastSettings.formatResolutionLabel(cfg.maxLongEdge))
            add("${cfg.fps}FPS")
            add("${cfg.bitrateMbps}Mbps")
            if (cfg.enableAudio) add("音频开")
            if (cfg.enableReverseControl) add("反控开")
            if (cfg.ultraLowLatency) add("超低延迟")
        }
        binding.tvCurrentParams.text = tags.joinToString(" · ")
        refreshKeepAliveBanner()
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            statusReceiver,
            IntentFilter(ScreenCastService.ACTION_STATUS_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        updateUiState(ScreenCastService.currentStatusRunning, ScreenCastService.currentStatusMessage)
    }

    override fun onStop() {
        unregisterReceiver(statusReceiver)
        super.onStop()
    }

    private fun refreshKeepAliveBanner() {
        val status = KeepAliveHelper.checkStatus(this)
        val okColor = ContextCompat.getColor(this, R.color.status_ok)
        val warnColor = ContextCompat.getColor(this, R.color.status_warn)

        binding.tvSenderKeepAliveBadge.text = if (status.allReady) "保活已就绪 (3/3)" else "防杀后台未全开 (${status.passedCount}/3)"
        binding.tvSenderKeepAliveBadge.setTextColor(if (status.allReady) okColor else warnColor)
        binding.tvSenderKeepAliveBadge.setBackgroundResource(
            if (status.allReady) R.drawable.bg_pill_ok else R.drawable.bg_pill_warn
        )

        binding.tvGuideBatteryDesc.text = if (status.ignoringBatteryOpt) "已忽略电池优化" else "未设置 · 切后台易断连"
        binding.tvGuideBatteryDesc.setTextColor(if (status.ignoringBatteryOpt) okColor else warnColor)
        binding.btnGuideBattery.text = if (status.ignoringBatteryOpt) "已开启" else "去设置"

        binding.tvGuideNotifDesc.text = if (status.notificationsEnabled) "前台常驻通知已开启" else "未开启 · 后台服务易被杀"
        binding.tvGuideNotifDesc.setTextColor(if (status.notificationsEnabled) okColor else warnColor)
        binding.btnGuideNotif.text = if (status.notificationsEnabled) "已开启" else "去开启"

        binding.tvGuideOemTitle.text = status.brandLabel
        binding.tvGuideOemDesc.text = status.oemGuideText
        binding.btnMarkOemDone.text = if (status.oemConfirmed) "已确认 ✓" else "我已设置"
    }

    private fun beginConnectFlow(ip: String, port: Int) {
        pendingIp = ip
        pendingPort = port
        prefs.edit().putString(KEY_LAST_IP, ip).putInt(KEY_LAST_PORT, port).apply()

        val cfg = CastSettings.load(this)
        if (cfg.enableReverseControl && !KeepAliveHelper.isAccessibilityEnabled(this)) {
            Toast.makeText(this, "提示：你已开启车机反控，请在「设置」中开启无障碍服务以生效", Toast.LENGTH_LONG).show()
        }

        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (cfg.enableAudio &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }

        if (needed.isNotEmpty()) {
            runtimePermissionsLauncher.launch(needed.toTypedArray())
        } else {
            requestScreenCapture()
        }
    }

    private fun requestScreenCapture() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        projectionLauncher.launch(intent)
    }

    private fun updateUiState(running: Boolean, message: String) {
        binding.tvCastStatus.text = "当前状态：$message"
        binding.btnStopCast.isEnabled = running
        binding.btnConnectIp.isEnabled = !running
        binding.btnScanQr.isEnabled = !running
    }

    companion object {
        private const val KEY_LAST_IP = "last_ip"
        private const val KEY_LAST_PORT = "last_port"
    }
}
