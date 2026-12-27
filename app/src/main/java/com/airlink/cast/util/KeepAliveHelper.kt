package com.airlink.cast.util

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import com.airlink.cast.sender.RemoteControlAccessibilityService

object KeepAliveHelper {
    private const val PREF_NAME = "airlink_keepalive"
    private const val KEY_OEM_CONFIRMED = "oem_autostart_confirmed"

    data class KeepAliveStatus(
        val ignoringBatteryOpt: Boolean,
        val notificationsEnabled: Boolean,
        val oemConfirmed: Boolean,
        val brandLabel: String,
        val oemGuideText: String
    ) {
        val passedCount: Int
            get() = (if (ignoringBatteryOpt) 1 else 0) +
                (if (notificationsEnabled) 1 else 0) +
                (if (oemConfirmed) 1 else 0)
        val allReady: Boolean get() = ignoringBatteryOpt && notificationsEnabled && oemConfirmed
    }

    fun checkStatus(context: Context): KeepAliveStatus {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val ignoringBattery = pm.isIgnoringBatteryOptimizations(context.packageName)
        val notificationsOn = NotificationManagerCompat.from(context).areNotificationsEnabled()
        val oemConfirmed = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_OEM_CONFIRMED, false)
        val (brandLabel, guideText) = resolveBrandGuide()
        return KeepAliveStatus(ignoringBattery, notificationsOn, oemConfirmed, brandLabel, guideText)
    }

    fun isAccessibilityEnabled(context: Context): Boolean {
        if (RemoteControlAccessibilityService.isRunning) return true
        val expected = "${context.packageName}/${RemoteControlAccessibilityService::class.java.name}"
        val shortExpected = "${context.packageName}/.sender.RemoteControlAccessibilityService"
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return enabled.contains(expected) || enabled.contains(shortExpected)
    }

    fun openAccessibilitySettings(context: Context) {
        try {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (_: Exception) {
            openAppDetails(context)
        }
    }

    fun setOemConfirmed(context: Context, confirmed: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_OEM_CONFIRMED, confirmed).apply()
    }

    @SuppressLint("BatteryLife")
    fun openBatteryOptimizationSettings(context: Context) {
        try {
            context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            return
        } catch (_: Exception) {}
        try {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (_: Exception) {
            openAppDetails(context)
        }
    }

    fun openNotificationSettings(context: Context) {
        try {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (_: Exception) {
            openAppDetails(context)
        }
    }

    fun openOemAutoStartSettings(context: Context) {
        val brand = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase()
        val candidates: List<ComponentName> = when {
            brand.contains("huawei") || brand.contains("honor") -> listOf(
                ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"),
                ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.bootstart.BootStartActivity")
            )
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") -> listOf(
                ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
                ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")
            )
            brand.contains("oppo") || brand.contains("oneplus") || brand.contains("realme") -> listOf(
                ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                ComponentName("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity")
            )
            brand.contains("vivo") || brand.contains("iqoo") -> listOf(
                ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
                ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")
            )
            else -> emptyList()
        }
        for (cn in candidates) {
            try {
                context.startActivity(Intent().apply { component = cn; addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
                return
            } catch (_: Exception) {}
        }
        openAppDetails(context)
    }

    fun openAppDetails(context: Context) {
        try {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (_: Exception) {}
    }

    private fun resolveBrandGuide(): Pair<String, String> {
        val brand = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase()
        return when {
            brand.contains("huawei") || brand.contains("honor") ->
                "华为 / 荣耀后台启动管理" to "关闭「自动管理」，打开允许自启动、关联启动、后台活动，并在最近任务下拉卡片加锁"
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") ->
                "小米 / HyperOS 省电与自启动" to "开启「自启动」，省电策略设为「无限制」，并在多任务长按卡片加锁"
            brand.contains("oppo") || brand.contains("oneplus") || brand.contains("realme") ->
                "OPPO / 一加后台权限" to "开启「允许自启动」与「允许完全后台行为」，并在最近任务菜单锁定应用"
            brand.contains("vivo") || brand.contains("iqoo") ->
                "vivo / OriginOS 后台高耗电" to "允许「后台高耗电」与「自启动」，并在最近任务下拉锁定应用"
            else ->
                "系统后台运行权限" to "在应用信息中允许后台运行与后台联网，并在最近任务中锁定应用"
        }
    }
}
