package com.airlink.cast.util

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.airlink.cast.settings.CastSettings
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * GitHub Releases 可选自动更新管理器：
 * 1. 通过 GitHub REST API 检查 Ruling-lab/Airlink 最新 Release 版本，支持语义化版本号对比
 * 2. 完全非强制：支持独立控制「启动时自动检查更新」与「查到新版本自动下载更新」开关，并支持「忽略此版本」
 * 3. 内置重定向安全的 APK 下载器与 Android 8+ FileProvider 安装引导（自动检测「安装未知应用」权限）
 */
object UpdateManager {

    private const val TAG = "UpdateManager"
    const val GITHUB_OWNER = "Ruling-lab"
    const val GITHUB_REPO = "Airlink"
    const val LATEST_RELEASE_API = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    const val RELEASES_PAGE_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases"

    private const val PREF_NAME = "airlink_update_prefs"
    private const val KEY_IGNORED_TAG = "ignored_release_tag"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hasCheckedThisLaunch = AtomicBoolean(false)
    private val isChecking = AtomicBoolean(false)
    private val isDownloading = AtomicBoolean(false)
    @Volatile private var pendingInstallApkPath: String? = null

    data class ReleaseInfo(
        val tagName: String,
        val title: String,
        val releaseNotes: String,
        val htmlUrl: String,
        val apkName: String?,
        val apkDownloadUrl: String?,
        val apkSizeBytes: Long
    )

    sealed class CheckResult {
        data class UpdateAvailable(val currentVersion: String, val release: ReleaseInfo) : CheckResult()
        data class UpToDate(val currentVersion: String, val latestTag: String?) : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    fun getCurrentVersionName(context: Context): String {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            info.versionName?.takeIf { it.isNotBlank() } ?: "1.8.0"
        } catch (_: Exception) {
            "1.8.0"
        }
    }

    fun getIgnoredTag(context: Context): String {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_IGNORED_TAG, "")
            .orEmpty()
    }

    fun setIgnoredTag(context: Context, tag: String) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_IGNORED_TAG, tag).apply()
    }

    fun clearIgnoredTag(context: Context) {
        setIgnoredTag(context, "")
    }

    fun openReleasesPage(context: Context, url: String = RELEASES_PAGE_URL) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (_: Exception) {
            Toast.makeText(context, "未找到可用的浏览器打开：$url", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 主页启动时调用：仅当用户开启「自动检查更新」时静默检查一次。
     * 若同时开启「发现新版本自动下载」，则自动在后台下载 APK 并在完成后唤起安装。
     */
    fun checkOnStartupIfEnabled(activity: AppCompatActivity) {
        val cfg = CastSettings.load(activity)
        if (!cfg.autoCheckUpdate) return
        if (!hasCheckedThisLaunch.compareAndSet(false, true)) return
        if (!isChecking.compareAndSet(false, true)) return

        val appContext = activity.applicationContext
        Thread({
            try {
                val result = fetchLatestRelease(appContext)
                if (result is CheckResult.UpdateAvailable) {
                    val release = result.release
                    if (getIgnoredTag(appContext).equals(release.tagName, ignoreCase = true)) {
                        return@Thread
                    }
                    mainHandler.post {
                        if (activity.isFinishing || activity.isDestroyed) return@post
                        val latestCfg = CastSettings.load(activity)
                        if (latestCfg.autoDownloadUpdate && !release.apkDownloadUrl.isNullOrBlank()) {
                            startSilentAutoDownload(activity, release)
                        } else {
                            showUpdateDialog(activity, result.currentVersion, release, allowIgnore = true)
                        }
                    }
                }
            } finally {
                isChecking.set(false)
            }
        }, "AirLink-UpdateStartup").start()
    }

    /**
     * 用户主动点击「检查更新」时调用：忽略「忽略此版本」标记并给出明确反馈。
     */
    fun checkManually(
        activity: AppCompatActivity,
        onStatusChanged: ((String) -> Unit)? = null
    ) {
        if (!isChecking.compareAndSet(false, true)) {
            Toast.makeText(activity, "正在检查更新中，请稍候...", Toast.LENGTH_SHORT).show()
            return
        }
        onStatusChanged?.invoke("正在连接 GitHub 检查最新版本...")
        val appContext = activity.applicationContext
        Thread({
            try {
                val result = fetchLatestRelease(appContext)
                mainHandler.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    when (result) {
                        is CheckResult.UpdateAvailable -> {
                            onStatusChanged?.invoke("发现新版本 ${result.release.tagName}（当前 v${result.currentVersion}）")
                            showUpdateDialog(activity, result.currentVersion, result.release, allowIgnore = false)
                        }
                        is CheckResult.UpToDate -> {
                            val msg = "当前已是最新版本 (v${result.currentVersion})"
                            onStatusChanged?.invoke(msg)
                            Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                        }
                        is CheckResult.Error -> {
                            onStatusChanged?.invoke(result.message)
                            Toast.makeText(activity, result.message, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            } finally {
                isChecking.set(false)
            }
        }, "AirLink-UpdateManual").start()
    }

    /**
     * 从「安装未知应用」系统设置页返回后自动继续拉起安装界面。
     */
    fun resumePendingInstallIfAllowed(activity: AppCompatActivity) {
        val path = pendingInstallApkPath ?: return
        val file = File(path)
        if (!file.exists()) {
            pendingInstallApkPath = null
            return
        }
        if (activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallApkPath = null
            launchApkInstaller(activity, file)
        }
    }

    private fun showUpdateDialog(
        activity: AppCompatActivity,
        currentVersion: String,
        release: ReleaseInfo,
        allowIgnore: Boolean
    ) {
        val sizeStr = if (release.apkSizeBytes > 0L) {
            String.format(Locale.US, "%.1f MB", release.apkSizeBytes / (1024.0 * 1024.0))
        } else {
            "未知大小"
        }
        val notes = release.releaseNotes.trim().ifEmpty { "包含性能优化与问题修复。" }
        val trimmedNotes = if (notes.length > 500) notes.take(500) + "..." else notes
        val message = buildString {
            append("当前版本：v").append(currentVersion).append('\n')
            append("最新版本：").append(release.tagName)
            if (!release.apkDownloadUrl.isNullOrBlank()) {
                append("（APK ").append(sizeStr).append("）")
            }
            append("\n\n更新说明：\n").append(trimmedNotes)
        }

        val builder = AlertDialog.Builder(activity)
            .setTitle("发现新版本 ${release.tagName}")
            .setMessage(message)
            .setCancelable(true)
            .setNegativeButton("暂不更新", null)

        if (!release.apkDownloadUrl.isNullOrBlank()) {
            builder.setPositiveButton("立即更新") { _, _ ->
                clearIgnoredTag(activity)
                startInteractiveDownload(activity, release)
            }
        } else {
            builder.setPositiveButton("前往 GitHub 下载") { _, _ ->
                openReleasesPage(activity, release.htmlUrl)
            }
        }

        if (allowIgnore) {
            builder.setNeutralButton("忽略此版本") { _, _ ->
                setIgnoredTag(activity, release.tagName)
                Toast.makeText(activity, "已忽略 ${release.tagName}，可在设置中随时手动检查", Toast.LENGTH_SHORT).show()
            }
        } else if (!release.apkDownloadUrl.isNullOrBlank()) {
            builder.setNeutralButton("浏览器查看") { _, _ ->
                openReleasesPage(activity, release.htmlUrl)
            }
        }

        builder.show()
    }

    private fun startSilentAutoDownload(activity: AppCompatActivity, release: ReleaseInfo) {
        val url = release.apkDownloadUrl ?: return
        if (!isDownloading.compareAndSet(false, true)) return

        Toast.makeText(activity, "发现新版本 ${release.tagName}，正在后台自动下载更新...", Toast.LENGTH_SHORT).show()
        val appContext = activity.applicationContext
        Thread({
            try {
                val apkFile = downloadApk(appContext, url, release.tagName, release.apkSizeBytes, AtomicBoolean(false), null)
                mainHandler.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    installOrRequestPermission(activity, apkFile, release)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Auto download failed: ${e.message}")
                mainHandler.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    Toast.makeText(activity, "自动下载更新失败：${e.message ?: "网络异常"}", Toast.LENGTH_SHORT).show()
                }
            } finally {
                isDownloading.set(false)
            }
        }, "AirLink-UpdateAutoDl").start()
    }

    private fun startInteractiveDownload(activity: AppCompatActivity, release: ReleaseInfo) {
        val url = release.apkDownloadUrl ?: return
        if (!isDownloading.compareAndSet(false, true)) {
            Toast.makeText(activity, "已有更新包正在下载中...", Toast.LENGTH_SHORT).show()
            return
        }

        val cancelled = AtomicBoolean(false)
        val density = activity.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * density).toInt(), pad, (8 * density).toInt())
        }
        val tvProgress = TextView(activity).apply {
            text = "正在连接 GitHub 下载安装包..."
            textSize = 14f
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (12 * density).toInt()
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        container.addView(tvProgress)
        container.addView(progressBar)

        val dialog = AlertDialog.Builder(activity)
            .setTitle("正在下载 ${release.tagName}")
            .setView(container)
            .setCancelable(false)
            .setNegativeButton("取消下载") { _, _ ->
                cancelled.set(true)
            }
            .create()
        dialog.show()

        val appContext = activity.applicationContext
        Thread({
            try {
                val apkFile = downloadApk(
                    appContext,
                    url,
                    release.tagName,
                    release.apkSizeBytes,
                    cancelled
                ) { downloaded, total ->
                    mainHandler.post {
                        if (!dialog.isShowing) return@post
                        if (total > 0L) {
                            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            progressBar.isIndeterminate = false
                            progressBar.progress = pct
                            tvProgress.text = String.format(
                                Locale.US,
                                "已下载 %d%%（%.1f / %.1f MB）",
                                pct,
                                downloaded / (1024.0 * 1024.0),
                                total / (1024.0 * 1024.0)
                            )
                        } else {
                            progressBar.is
