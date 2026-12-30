package com.airlink.cast.settings

import android.os.Bundle
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.airlink.cast.R
import com.airlink.cast.databinding.ActivitySettingsBinding
import com.airlink.cast.protocol.CastProtocol
import com.airlink.cast.util.InsetsHelper
import com.airlink.cast.util.KeepAliveHelper
import com.airlink.cast.util.UpdateManager

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private var selectedBitrateMbps: Int = 4
    private var selectedBallAlpha: Int = 45
    private var selectedSwipeSensitivity: Int = 75
    private var selectedAudioSyncDelayMs: Int = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        InsetsHelper.applySystemBarPadding(binding.rootContainer)

        binding.btnBack.setOnClickListener { finish() }

        binding.seekBitrate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                selectedBitrateMbps = (progress + 1).coerceIn(1, 16)
                updateBitrateText()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekBallAlpha.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                selectedBallAlpha = (progress + 15).coerceIn(15, 100)
                binding.tvBallAlphaValue.text = "悬浮灵动球不透明度：${selectedBallAlpha}%"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekSwipeSensitivity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                selectedSwipeSensitivity = (progress + 40).coerceIn(40, 150)
                binding.tvSwipeSensitivityValue.text = "反控滑动距离比例：${selectedSwipeSensitivity}%（${String.format(java.util.Locale.US, "%.2fx", selectedSwipeSensitivity / 100f)}）"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekAudioSyncDelay.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                selectedAudioSyncDelayMs = (progress * 10).coerceIn(0, 300)
                updateAudioSyncDelayText()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.btnFixBattery.setOnClickListener { KeepAliveHelper.openBatteryOptimizationSettings(this) }
        binding.btnFixNotification.setOnClickListener { KeepAliveHelper.openNotificationSettings(this) }
        binding.btnFixOemAutoStart.setOnClickListener { KeepAliveHelper.openOemAutoStartSettings(this) }
        binding.btnOpenAccessibility.setOnClickListener { KeepAliveHelper.openAccessibilitySettings(this) }
        binding.btnToggleOemDone.setOnClickListener {
            val current = KeepAliveHelper.checkStatus(this).oemConfirmed
            KeepAliveHelper.setOemConfirmed(this, !current)
            refreshKeepAliveCard()
        }

        binding.switchAutoDownloadUpdate.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked && !binding.switchAutoCheckUpdate.isChecked) {
                binding.switchAutoCheckUpdate.isChecked = true
            }
        }
        binding.switchAutoCheckUpdate.setOnCheckedChangeListener { _, isChecked ->
            if (!isChecked && binding.switchAutoDownloadUpdate.isChecked) {
                binding.switchAutoDownloadUpdate.isChecked = false
            }
        }

        val currentVer = UpdateManager.getCurrentVersionName(this)
        binding.tvCurrentVersionBadge.text = "当前 v$currentVer"
        binding.tvUpdateStatus.text = "更新源：GitHub Releases (${UpdateManager.GITHUB_OWNER}/${UpdateManager.GITHUB_REPO})"
        binding.btnCheckUpdate.setOnClickListener {
            UpdateManager.checkManually(this) { status ->
                binding.tvUpdateStatus.text = status
            }
        }
        binding.btnOpenReleases.setOnClickListener {
            UpdateManager.openReleasesPage(this)
        }

        binding.btnSaveSettings.setOnClickListener { saveAndExit() }
        binding.btnResetDefaults.setOnClickListener {
            val defaults = CastSettings.reset(this)
            bindConfig(defaults)
            Toast.makeText(this, "已恢复低延迟默认配置", Toast.LENGTH_SHORT).show()
        }

        bindConfig(CastSettings.load(this))
    }

    override fun onResume() {
        super.onResume()
        refreshKeepAliveCard()
        UpdateManager.resumePendingInstallIfAllowed(this)
    }

    private fun refreshKeepAliveCard() {
        val status = KeepAliveHelper.checkStatus(this)
        val okColor = ContextCompat.getColor(this, R.color.status_ok)
        val warnColor = ContextCompat.getColor(this, R.color.status_warn)

        binding.tvKeepAliveBadge.text = if (status.allReady) "已就绪 (3/3)" else "建议开启 (${status.passedCount}/3)"
        binding.tvKeepAliveBadge.setTextColor(if (status.allReady) okColor else warnColor)
        binding.tvKeepAliveBadge.setBackgroundResource(
            if (status.allReady) R.drawable.bg_pill_ok else R.drawable.bg_pill_warn
        )

        binding.tvBatteryState.text = if (status.ignoringBatteryOpt) "已忽略电池优化" else "未忽略 · 切后台易被系统冻结"
        binding.tvBatteryState.setTextColor(if (status.ignoringBatteryOpt) okColor else warnColor)
        binding.btnFixBattery.text = if (status.ignoringBatteryOpt) "已开启" else "去关闭优化"

        binding.tvNotificationState.text = if (status.notificationsEnabled) "已开启前台常驻通知" else "未开启 · 前台服务易被降级"
        binding.tvNotificationState.setTextColor(if (status.notificationsEnabled) okColor else warnColor)
        binding.btnFixNotification.text = if (status.notificationsEnabled) "已开启" else "去开启"

        binding.tvOemTitle.text = status.brandLabel
        binding.tvOemGuide.text = status.oemGuideText
        binding.btnToggleOemDone.text = if (status.oemConfirmed) "已确认完成 ✓" else "标记我已设置"

        val accOn = KeepAliveHelper.isAccessibilityEnabled(this)
        binding.tvAccessibilityState.text = if (accOn) "无障碍服务已开启（手机端反控就绪）" else "发送端使用反控时需开启无障碍服务"
        binding.tvAccessibilityState.setTextColor(if (accOn) okColor else warnColor)
        binding.btnOpenAccessibility.text = if (accOn) "已开启" else "开启无障碍"
    }

    private fun bindConfig(config: CastConfig) {
        when (config.maxLongEdge) {
            1280 -> binding.rbRes720.isChecked = true
            1600 -> binding.rbRes900.isChecked = true
            1920 -> binding.rbRes1080.isChecked = true
            0 -> binding.rbResNative.isChecked = true
            else -> binding.rbRes720.isChecked = true
        }

        if (config.fps >= 60) binding.rbFps60.isChecked = true else binding.rbFps30.isChecked = true

        selectedBitrateMbps = config.bitrateMbps.coerceIn(1, 16)
        binding.seekBitrate.progress = selectedBitrateMbps - 1
        updateBitrateText()

        selectedBallAlpha = config.floatingBallAlpha.coerceIn(15, 100)
        binding.seekBallAlpha.progress = selectedBallAlpha - 15
        binding.tvBallAlphaValue.text = "悬浮灵动球不透明度：${selectedBallAlpha}%"

        selectedSwipeSensitivity = config.swipeSensitivity.coerceIn(40, 150)
        binding.seekSwipeSensitivity.progress = selectedSwipeSensitivity - 40
        binding.tvSwipeSensitivityValue.text = "反控滑动距离比例：${selectedSwipeSensitivity}%（${String.format(java.util.Locale.US, "%.2fx", selectedSwipeSensitivity / 100f)}）"

        selectedAudioSyncDelayMs = (config.audioSyncDelayMs.coerceIn(0, 300) / 10) * 10
        binding.seekAudioSyncDelay.progress = selectedAudioSyncDelayMs / 10
        updateAudioSyncDelayText()

        when (config.iFrameIntervalSec) {
            1 -> binding.rbIFrame1.isChecked = true
            2 -> binding.rbIFrame2.isChecked = true
            else -> binding.rbIFrame3.isChecked = true
        }

        binding.switchAudio.isChecked = config.enableAudio
        binding.switchReverseControl.isChecked = config.enableReverseControl
        binding.switchAutoOrient.isChecked = config.autoFollowOrientation
        binding.switchLowLatency.isChecked = config.ultraLowLatency
        binding.switchFillScreen.isChecked = config.fillScreen
        binding.switchShowStats.isChecked = config.showStatsOverlay
        binding.switchStatFps.isChecked = config.showFpsStat
        binding.switchStatLatency.isChecked = config.showLatencyStat
        binding.switchStatBitrate.isChecked = config.showBitrateStat
        binding.switchStatResolution.isChecked = config.showResolutionStat
        binding.etDefaultPort.setText(config.port.toString())
        binding.switchAutoCheckUpdate.isChecked = config.autoCheckUpdate
        binding.switchAutoDownloadUpdate.isChecked = config.autoDownloadUpdate
    }

    private fun updateAudioSyncDelayText() {
        val label = if (selectedAudioSyncDelayMs == 0) "0 ms（关闭，极限低延迟）" else "${selectedAudioSyncDelayMs} ms"
        binding.tvAudioSyncDelayValue.text = "音画同步补偿（视频微延时）：$label"
    }

    private fun updateBitrateText() {
        val hint = when {
            selectedBitrateMbps <= 3 -> "超低延迟 · 适合 2.4GHz 热点"
            selectedBitrateMbps <= 6 -> "均衡推荐 · 适合 5GHz 热点"
            else -> "高画质 · 建议 5GHz 强信号"
        }
        binding.tvBitrateValue.text = "${selectedBitrateMbps} Mbps · $hint"
    }

    private fun saveAndExit() {
        val port = binding.etDefaultPort.text?.toString()?.trim()?.toIntOrNull()
            ?: CastProtocol.DEFAULT_PORT
        if (port !in 1024..65534) {
            Toast.makeText(this, "端口号需在 1024 ~ 65534 之间", Toast.LENGTH_SHORT).show()
            return
        }

        val maxLongEdge = when {
            binding.rbRes720.isChecked -> 1280
            binding.rbRes900.isChecked -> 1600
            binding.rbRes1080.isChecked -> 1920
            else -> 0
        }
        val fps = if (binding.rbFps60.isChecked) 60 else 30
        val iFrameSec = when {
            binding.rbIFrame1.isChecked -> 1
            binding.rbIFrame2.isChecked -> 2
            else -> 3
        }

        CastSettings.save(
            this,
            CastConfig(
                maxLongEdge = maxLongEdge,
                fps = fps,
                bitrateMbps = selectedBitrateMbps,
                iFrameIntervalSec = iFrameSec,
                ultraLowLatency = binding.switchLowLatency.isChecked,
                enableAudio = binding.switchAudio.isChecked,
                enableReverseControl = binding.switchReverseControl.isChecked,
                autoFollowOrientation = binding.switchAutoOrient.isChecked,
                floatingBallAlpha = selectedBallAlpha,
                port = port,
                fillScreen = binding.switchFillScreen.isChecked,
                showStatsOverlay = binding.switchShowStats.isChecked,
                showFpsStat = binding.switchStatFps.isChecked,
                showLatencyStat = binding.switchStatLatency.isChecked,
                showBitrateStat = binding.switchStatBitrate.isChecked,
                showResolutionStat = binding.switchStatResolution.isChecked,
                swipeSensitivity = selectedSwipeSensitivity,
                audioSyncDelayMs = selectedAudioSyncDelayMs,
                autoCheckUpdate = binding.switchAutoCheckUpdate.isChecked,
                autoDownloadUpdate = binding.switchAutoDownloadUpdate.isChecked
            )
        )
        Toast.makeText(this, "参数已保存，下次连接立即生效", Toast.LENGTH_SHORT).show()
        finish()
    }
}
