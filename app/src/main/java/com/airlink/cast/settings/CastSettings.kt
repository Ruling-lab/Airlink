package com.airlink.cast.settings

import android.content.Context
import com.airlink.cast.protocol.CastProtocol

data class CastConfig(
    val maxLongEdge: Int = 1280,
    val fps: Int = 60,
    val bitrateMbps: Int = 4,
    val iFrameIntervalSec: Int = 1,
    val ultraLowLatency: Boolean = true,
    val enableAudio: Boolean = false,
    val enableReverseControl: Boolean = false,
    val autoFollowOrientation: Boolean = true,
    val floatingBallAlpha: Int = 45,
    val port: Int = CastProtocol.DEFAULT_PORT,
    val fillScreen: Boolean = false,
    val showStatsOverlay: Boolean = true,       // 画面角落实时性能浮窗总开关
    val showFpsStat: Boolean = true,            // 显示帧率 (FPS)
    val showLatencyStat: Boolean = true,        // 显示端到端延迟 (ms)
    val showBitrateStat: Boolean = true,        // 显示传输码率 (Mbps)
    val showResolutionStat: Boolean = false,    // 显示当前分辨率
    val swipeSensitivity: Int = 75,             // 反控滑动距离比例 (40~150%，默认75%防滑过头)
    val audioSyncDelayMs: Int = 0,              // 音画同步视频微延时补偿 (0~300ms，仅开启音频时生效)
    val autoCheckUpdate: Boolean = true,        // 启动时自动检查 GitHub 新版本（非强制，可关闭）
    val autoDownloadUpdate: Boolean = false     // 查到新版本时自动后台下载安装包并唤起安装
)

object CastSettings {
    private const val PREF_NAME = "airlink_settings"

    private const val KEY_MAX_LONG_EDGE = "max_long_edge"
    private const val KEY_FPS = "fps"
    private const val KEY_BITRATE_MBPS = "bitrate_mbps"
    private const val KEY_IFRAME_SEC = "iframe_sec"
    private const val KEY_ULTRA_LOW_LATENCY = "ultra_low_latency"
    private const val KEY_ENABLE_AUDIO = "enable_audio"
    private const val KEY_ENABLE_REVERSE_CONTROL = "enable_reverse_control"
    private const val KEY_AUTO_FOLLOW_ORIENT = "auto_follow_orient"
    private const val KEY_BALL_ALPHA = "floating_ball_alpha"
    private const val KEY_PORT = "port"
    private const val KEY_FILL_SCREEN = "fill_screen"
    private const val KEY_SHOW_STATS = "show_stats"
    private const val KEY_SHOW_FPS = "show_fps"
    private const val KEY_SHOW_LATENCY = "show_latency"
    private const val KEY_SHOW_BITRATE = "show_bitrate"
    private const val KEY_SHOW_RESOLUTION = "show_resolution"
    private const val KEY_SWIPE_SENSITIVITY = "swipe_sensitivity"
    private const val KEY_AUDIO_SYNC_DELAY_MS = "audio_sync_delay_ms"
    private const val KEY_AUTO_CHECK_UPDATE = "auto_check_update"
    private const val KEY_AUTO_DOWNLOAD_UPDATE = "auto_download_update"

    fun load(context: Context): CastConfig {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return CastConfig(
            maxLongEdge = prefs.getInt(KEY_MAX_LONG_EDGE, 1280),
            fps = prefs.getInt(KEY_FPS, 60),
            bitrateMbps = prefs.getInt(KEY_BITRATE_MBPS, 4).coerceIn(1, 16),
            iFrameIntervalSec = prefs.getInt(KEY_IFRAME_SEC, 1).coerceIn(1, 5),
            ultraLowLatency = prefs.getBoolean(KEY_ULTRA_LOW_LATENCY, true),
            enableAudio = prefs.getBoolean(KEY_ENABLE_AUDIO, false),
            enableReverseControl = prefs.getBoolean(KEY_ENABLE_REVERSE_CONTROL, false),
            autoFollowOrientation = prefs.getBoolean(KEY_AUTO_FOLLOW_ORIENT, true),
            floatingBallAlpha = prefs.getInt(KEY_BALL_ALPHA, 45).coerceIn(15, 100),
            port = prefs.getInt(KEY_PORT, CastProtocol.DEFAULT_PORT).coerceIn(1024, 65534),
            fillScreen = prefs.getBoolean(KEY_FILL_SCREEN, false),
            showStatsOverlay = prefs.getBoolean(KEY_SHOW_STATS, true),
            showFpsStat = prefs.getBoolean(KEY_SHOW_FPS, true),
            showLatencyStat = prefs.getBoolean(KEY_SHOW_LATENCY, true),
            showBitrateStat = prefs.getBoolean(KEY_SHOW_BITRATE, true),
            showResolutionStat = prefs.getBoolean(KEY_SHOW_RESOLUTION, false),
            swipeSensitivity = prefs.getInt(KEY_SWIPE_SENSITIVITY, 75).coerceIn(40, 150),
            audioSyncDelayMs = prefs.getInt(KEY_AUDIO_SYNC_DELAY_MS, 0).coerceIn(0, 300),
            autoCheckUpdate = prefs.getBoolean(KEY_AUTO_CHECK_UPDATE, true),
            autoDownloadUpdate = prefs.getBoolean(KEY_AUTO_DOWNLOAD_UPDATE, false)
        )
    }

    fun save(context: Context, config: CastConfig) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putInt(KEY_MAX_LONG_EDGE, config.maxLongEdge)
            .putInt(KEY_FPS, config.fps)
            .putInt(KEY_BITRATE_MBPS, config.bitrateMbps.coerceIn(1, 16))
            .putInt(KEY_IFRAME_SEC, config.iFrameIntervalSec.coerceIn(1, 5))
            .putBoolean(KEY_ULTRA_LOW_LATENCY, config.ultraLowLatency)
            .putBoolean(KEY_ENABLE_AUDIO, config.enableAudio)
            .putBoolean(KEY_ENABLE_REVERSE_CONTROL, config.enableReverseControl)
            .putBoolean(KEY_AUTO_FOLLOW_ORIENT, config.autoFollowOrientation)
            .putInt(KEY_BALL_ALPHA, config.floatingBallAlpha.coerceIn(15, 100))
            .putInt(KEY_PORT, config.port.coerceIn(1024, 65534))
            .putBoolean(KEY_FILL_SCREEN, config.fillScreen)
            .putBoolean(KEY_SHOW_STATS, config.showStatsOverlay)
            .putBoolean(KEY_SHOW_FPS, config.showFpsStat)
            .putBoolean(KEY_SHOW_LATENCY, config.showLatencyStat)
            .putBoolean(KEY_SHOW_BITRATE, config.showBitrateStat)
            .putBoolean(KEY_SHOW_RESOLUTION, config.showResolutionStat)
            .putInt(KEY_SWIPE_SENSITIVITY, config.swipeSensitivity.coerceIn(40, 150))
            .putInt(KEY_AUDIO_SYNC_DELAY_MS, config.audioSyncDelayMs.coerceIn(0, 300))
            .putBoolean(KEY_AUTO_CHECK_UPDATE, config.autoCheckUpdate)
            .putBoolean(KEY_AUTO_DOWNLOAD_UPDATE, config.autoDownloadUpdate)
            .apply()
    }

    fun reset(context: Context): CastConfig {
        val defaults = CastConfig()
        save(context, defaults)
        return defaults
    }

    fun formatResolutionLabel(maxLongEdge: Int): String = when (maxLongEdge) {
        1280 -> "720P 极速"
        1600 -> "900P 均衡"
        1920 -> "1080P 高清"
        0 -> "原画"
        else -> "${maxLongEdge}px"
    }
}
