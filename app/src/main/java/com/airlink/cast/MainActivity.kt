package com.airlink.cast

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.airlink.cast.databinding.ActivityMainBinding
import com.airlink.cast.receiver.ReceiverActivity
import com.airlink.cast.sender.SenderActivity
import com.airlink.cast.settings.CastSettings
import com.airlink.cast.settings.SettingsActivity
import com.airlink.cast.util.InsetsHelper
import com.airlink.cast.util.NetworkUtils
import com.airlink.cast.util.UpdateManager

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        InsetsHelper.applySystemBarPadding(binding.rootFrame)

        val openReceiver = { startActivity(Intent(this, ReceiverActivity::class.java)) }
        val openSender = { startActivity(Intent(this, SenderActivity::class.java)) }
        val openSettings = { startActivity(Intent(this, SettingsActivity::class.java)) }

        binding.cardReceiver.setOnClickListener { openReceiver() }
        binding.cardSender.setOnClickListener { openSender() }
        binding.btnSettings.setOnClickListener { openSettings() }
        binding.btnRefreshIp.setOnClickListener { refreshNetworkAndConfig() }

        binding.navHome.setOnClickListener { refreshNetworkAndConfig() }
        binding.navReceiver.setOnClickListener { openReceiver() }
        binding.navSender.setOnClickListener { openSender() }
        binding.navSettings.setOnClickListener { openSettings() }

        binding.tvAppVersion.text = "应用版本 · v${UpdateManager.getCurrentVersionName(this)}"
        binding.btnQuickCheckUpdate.setOnClickListener {
            UpdateManager.checkManually(this)
        }
        UpdateManager.checkOnStartupIfEnabled(this)
    }

    override fun onResume() {
        super.onResume()
        refreshNetworkAndConfig()
        UpdateManager.resumePendingInstallIfAllowed(this)
    }

    private fun refreshNetworkAndConfig() {
        val cfg = CastSettings.load(this)
        val extras = buildList {
            if (cfg.enableAudio) add("音频开")
            if (cfg.enableReverseControl) add("反控开")
            if (cfg.ultraLowLatency) add("超低延迟")
        }.joinToString(" · ")
        val suffix = if (extras.isNotEmpty()) " · $extras" else ""
        binding.tvConfigSummary.text =
            "${CastSettings.formatResolutionLabel(cfg.maxLongEdge)} · ${cfg.fps}FPS · ${cfg.bitrateMbps}Mbps$suffix"

        val addresses = NetworkUtils.getLocalIpv4Addresses()
        if (addresses.isEmpty()) {
            binding.tvNetworkInfo.text = "未检测到局域网或热点 IP，请先连接同一 Wi-Fi 或开启热点"
        } else {
            binding.tvNetworkInfo.text = addresses.joinToString("") {
                "${it.label}  ·  ${it.ipAddress}:${cfg.port}"
            }
        }
    }
}
