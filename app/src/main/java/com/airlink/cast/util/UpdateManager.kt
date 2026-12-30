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
                    val errMsg = e.message ?: "网络异常"
                    Toast.makeText(activity, "自动下载更新失败：$errMsg", Toast.LENGTH_SHORT).show()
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
                            progressBar.isIndeterminate = true
                            tvProgress.text = String.format(
                                Locale.US,
                                "已下载 %.1f MB...",
                                downloaded / (1024.0 * 1024.0)
                            )
                        }
                    }
                }
                mainHandler.post {
                    if (dialog.isShowing) dialog.dismiss()
                    if (!activity.isFinishing && !activity.isDestroyed && !cancelled.get()) {
                        installOrRequestPermission(activity, apkFile, release)
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    if (dialog.isShowing) dialog.dismiss()
                    if (cancelled.get()) {
                        Toast.makeText(activity, "已取消下载更新", Toast.LENGTH_SHORT).show()
                    } else if (!activity.isFinishing && !activity.isDestroyed) {
                        val errMsg = e.message ?: "网络连接中断"
                        AlertDialog.Builder(activity)
                            .setTitle("下载更新失败")
                            .setMessage("原因：$errMsg\n\n你可以稍后重试，或直接在浏览器中打开 GitHub Releases 下载。")
                            .setPositiveButton("浏览器打开") { _, _ -> openReleasesPage(activity, release.htmlUrl) }
                            .setNegativeButton("关闭", null)
                            .show()
                    }
                }
            } finally {
                isDownloading.set(false)
            }
        }, "AirLink-UpdateDl").start()
    }

    private fun installOrRequestPermission(activity: AppCompatActivity, apkFile: File, release: ReleaseInfo) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallApkPath = apkFile.absolutePath
            AlertDialog.Builder(activity)
                .setTitle("新版本 ${release.tagName} 已就绪")
                .setMessage("安装包已下载完成。请授予 AirLink「安装未知应用」权限，返回后将自动调起系统安装界面。")
                .setCancelable(true)
                .setPositiveButton("去开启权限") { _, _ ->
                    try {
                        activity.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:${activity.packageName}")
                            )
                        )
                    } catch (_: Exception) {
                        KeepAliveHelper.openAppDetails(activity)
                    }
                }
                .setNegativeButton("暂不安装") { _, _ ->
                    pendingInstallApkPath = null
                }
                .show()
            return
        }
        launchApkInstaller(activity, apkFile)
    }

    private fun launchApkInstaller(context: Context, apkFile: File) {
        try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch APK installer", e)
            Toast.makeText(context, "调起系统安装器失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun fetchLatestRelease(context: Context): CheckResult {
        val currentVersion = getCurrentVersionName(context)
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", "AirLink-Android/$currentVersion")
            }

            when (val code = conn.responseCode) {
                HttpURLConnection.HTTP_OK -> {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val json = JSONObject(body)
                    val tagName = json.optString("tag_name", "").trim()
                    if (tagName.isEmpty()) {
                        return CheckResult.Error("GitHub Release 版本信息无效")
                    }
                    if (!isNewerVersion(tagName, currentVersion)) {
                        return CheckResult.UpToDate(currentVersion, tagName)
                    }

                    val assets = json.optJSONArray("assets")
                    var apkName: String? = null
                    var apkUrl: String? = null
                    var apkSize = 0L
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val asset = assets.optJSONObject(i) ?: continue
                            val name = asset.optString("name", "")
                            if (name.endsWith(".apk", ignoreCase = true)) {
                                apkName = name
                                apkUrl = asset.optString("browser_download_url", "").takeIf { it.isNotBlank() }
                                apkSize = asset.optLong("size", 0L)
                                break
                            }
                        }
                    }

                    val release = ReleaseInfo(
                        tagName = tagName,
                        title = json.optString("name", tagName).ifBlank { tagName },
                        releaseNotes = json.optString("body", ""),
                        htmlUrl = json.optString("html_url", RELEASES_PAGE_URL).ifBlank { RELEASES_PAGE_URL },
                        apkName = apkName,
                        apkDownloadUrl = apkUrl,
                        apkSizeBytes = apkSize
                    )
                    CheckResult.UpdateAvailable(currentVersion, release)
                }
                HttpURLConnection.HTTP_NOT_FOUND ->
                    CheckResult.Error("GitHub 仓库暂未发布正式 Release 版本")
                HttpURLConnection.HTTP_FORBIDDEN ->
                    CheckResult.Error("GitHub API 访问受限，请稍后重试或前往网页查看")
                else ->
                    CheckResult.Error("检查更新失败（HTTP $code）")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Check update failed: ${e.message}")
            CheckResult.Error("无法连接 GitHub，请检查当前网络环境")
        } finally {
            conn?.disconnect()
        }
    }

    @Throws(IOException::class)
    private fun downloadApk(
        context: Context,
        downloadUrl: String,
        tagName: String,
        expectedSize: Long,
        cancelled: AtomicBoolean,
        onProgress: ((Long, Long) -> Unit)?
    ): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val safeTag = tagName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val targetFile = File(dir, "AirLink-$safeTag.apk")
        val tmpFile = File(dir, "AirLink-$safeTag.apk.tmp")

        // 若本地已有完整缓存安装包，直接复用
        if (targetFile.exists() && expectedSize > 0L && targetFile.length() == expectedSize) {
            onProgress?.invoke(expectedSize, expectedSize)
            return targetFile
        }

        // 清理历史残留包，控制缓存体积
        dir.listFiles()?.forEach { old ->
            if (old.absolutePath != targetFile.absolutePath) {
                try { old.delete() } catch (_: Exception) {}
            }
        }
        if (tmpFile.exists()) tmpFile.delete()

        val conn = openFollowingRedirects(downloadUrl, getCurrentVersionName(context))
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IOException("服务器返回 HTTP $code")
            }
            val totalBytes = conn.contentLengthLong.let { if (it > 0L) it else expectedSize }
            var downloaded = 0L
            var lastUiNotify = 0L

            BufferedInputStream(conn.inputStream, 16 * 1024).use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        if (cancelled.get()) {
                            throw IOException("下载已取消")
                        }
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastUiNotify >= 100L || (totalBytes > 0L && downloaded >= totalBytes)) {
                            lastUiNotify = now
                            onProgress?.invoke(downloaded, totalBytes)
                        }
                    }
                    output.flush()
                }
            }

            if (downloaded <= 0L) {
                tmpFile.delete()
                throw IOException("下载的安装包为空")
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tmpFile.renameTo(targetFile)) {
                throw IOException("保存更新安装包失败")
            }
            return targetFile
        } catch (e: Exception) {
            try { tmpFile.delete() } catch (_: Exception) {}
            throw e
        } finally {
            conn.disconnect()
        }
    }

    @Throws(IOException::class)
    private fun openFollowingRedirects(startUrl: String, currentVersion: String): HttpURLConnection {
        var currentUrl = startUrl
        repeat(6) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "AirLink-Android/$currentVersion")
                setRequestProperty("Accept", "application/octet-stream, */*")
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 || code == 308
            ) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) throw IOException("下载重定向地址为空")
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                return conn
            }
        }
        throw IOException("下载重定向次数过多")
    }

    /**
     * 语义化版本对比：支持 v1.8.0、1.8.1、v1.9.0-beta.1 等格式。
     * 返回 true 表示 remoteTag 严格高于 localVersion。
     */
    fun isNewerVersion(remoteTag: String, localVersion: String): Boolean {
        val (remoteNums, remotePre) = parseSemVer(remoteTag)
        val (localNums, localPre) = parseSemVer(localVersion)
        val maxLen = maxOf(remoteNums.size, localNums.size)
        for (i in 0 until maxLen) {
            val r = remoteNums.getOrElse(i) { 0 }
            val l = localNums.getOrElse(i) { 0 }
            if (r != l) return r > l
        }
        // 主版本号一致时，正式版（无后缀）高于预发布版（有 -beta/-rc 后缀）
        if (remotePre.isEmpty() && localPre.isNotEmpty()) return true
        return false
    }

    private fun parseSemVer(raw: String): Pair<List<Int>, String> {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V")
        val dashIdx = cleaned.indexOf('-')
        val core = if (dashIdx >= 0) cleaned.substring(0, dashIdx) else cleaned
        val pre = if (dashIdx >= 0) cleaned.substring(dashIdx + 1) else ""
        val nums = core.split('.').map { part ->
            part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
        return nums to pre
    }
}
