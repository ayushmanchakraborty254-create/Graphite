package com.graphite.app.core.updater

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.graphite.app.BuildConfig
import com.graphite.app.core.theme.GraphiteOrange
import com.graphite.app.core.theme.GraphiteSurfaceVariant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val versionName: String,
    val commitSha: String,
    val releaseNotes: String,
    val downloadUrl: String,
    val publishedAt: String,
    val isNewer: Boolean,
    val apkSize: Long = 0L,
    val versionCode: Int = 0
)

sealed class UpdateState {
    object Idle : UpdateState()
    object Checking : UpdateState()
    data class Available(val info: UpdateInfo) : UpdateState()
    data class Downloading(
        val progressPercent: Int,
        val bytesDownloaded: Long = 0L,
        val totalBytes: Long = 0L,
        val speedKbps: Long = 0L
    ) : UpdateState()
    data class ReadyToInstall(val apkFile: File) : UpdateState()
    data class Error(val message: String) : UpdateState()
}

class AppUpdateManager(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()
) {
    // Fast client dedicated for metadata/version queries with aggressive short timeouts
    private val checkHttpClient: OkHttpClient = httpClient.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()
    companion object {
        const val NOTIFICATION_CHANNEL_ID = "graphite_app_updates"
        const val NOTIFICATION_ID = 8842
        const val ACTION_SHOW_UPDATE = "com.graphite.app.ACTION_SHOW_UPDATE"
        const val EXTRA_UPDATE_SHA = "EXTRA_UPDATE_SHA"
    }

    var lastDownloadUrl: String? = null
        private set

    private val _updateState = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val updateState: StateFlow<UpdateState> = _updateState.asStateFlow()

    private val _latestAvailableUpdate = MutableStateFlow<UpdateInfo?>(null)
    val latestAvailableUpdate: StateFlow<UpdateInfo?> = _latestAvailableUpdate.asStateFlow()

    private val githubRepo = "ayushmanchakraborty254-create/Graphite"
    // Direct GitHub Releases latest download URL for version.json (always matches latest published release)
    private val releaseVersionUrl = "https://github.com/$githubRepo/releases/latest/download/version.json"
    private val releaseVersionAltUrl = "https://github.com/$githubRepo/releases/download/latest/version.json"
    // GitHub API for latest release
    private val apiLatestUrl = "https://api.github.com/repos/$githubRepo/releases/latest"
    private val apiUrl = "https://api.github.com/repos/$githubRepo/releases"
    private val rawVersionUrl = "https://raw.githubusercontent.com/$githubRepo/main/version.json"

    private var downloadJob: kotlinx.coroutines.Job? = null

    var pendingInstallApkFile: File? = null

    fun checkPendingInstall(context: Context) {
        val apk = pendingInstallApkFile ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (context.packageManager.canRequestPackageInstalls()) {
                pendingInstallApkFile = null
                installApk(context, apk)
            }
        } else {
            pendingInstallApkFile = null
            installApk(context, apk)
        }
    }

    fun getUpdateDirectory(context: Context): File {
        return context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.filesDir, "updates")
    }

    /**
     * Immediately surfaces the update modal dialog for an already detected update without waiting
     * for another network check, or triggers a fresh check if not yet known.
     */
    fun openUpdate(context: Context, info: UpdateInfo? = null) {
        val target = info ?: _latestAvailableUpdate.value
        if (target != null) {
            _updateState.value = UpdateState.Available(target)
        } else {
            checkForUpdates(context, isManualCheck = true)
        }
    }

    private fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (notificationManager?.getNotificationChannel(NOTIFICATION_CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    "Graphite Updates",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Notifications for newly published Graphite updates and download progress"
                    enableVibration(true)
                    setShowBadge(true)
                }
                notificationManager?.createNotificationChannel(channel)
            }
        }
    }

    fun showUpdateAvailableNotification(context: Context, info: UpdateInfo) {
        try {
            ensureNotificationChannel(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(
                        context,
                        android.Manifest.permission.POST_NOTIFICATIONS
                    ) != android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    return
                }
            }

            val intent = Intent(context, com.graphite.app.MainActivity::class.java).apply {
                action = ACTION_SHOW_UPDATE
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_UPDATE_SHA, info.commitSha)
            }
            val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE else PendingIntent.FLAG_UPDATE_CURRENT
            val pendingIntent = PendingIntent.getActivity(context, 0, intent, flag)

            val shortSha = if (info.commitSha.length >= 7) info.commitSha.take(7) else info.commitSha
            val notes = info.releaseNotes.takeIf { it.isNotBlank() } ?: "New performance enhancements and bug fixes."

            val builder = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("🚀 Graphite Update Available ($shortSha)")
                .setContentText(notes)
                .setStyle(NotificationCompat.BigTextStyle().bigText("$notes\n\nTap to download and install."))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .addAction(android.R.drawable.stat_sys_download, "Update Now", pendingIntent)

            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, builder.build())
        } catch (_: Exception) {}
    }

    fun showDownloadProgressNotification(context: Context, progress: Int, speedKbps: Long) {
        try {
            ensureNotificationChannel(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(
                        context,
                        android.Manifest.permission.POST_NOTIFICATIONS
                    ) != android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    return
                }
            }

            val speedText = if (speedKbps > 0) " (${speedKbps} KB/s)" else ""
            val builder = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Downloading Graphite Update")
                .setContentText("$progress%$speedText")
                .setProgress(100, progress, progress == 0)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)

            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, builder.build())
        } catch (_: Exception) {}
    }

    fun showReadyToInstallNotification(context: Context, apkFile: File) {
        try {
            ensureNotificationChannel(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(
                        context,
                        android.Manifest.permission.POST_NOTIFICATIONS
                    ) != android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    return
                }
            }

            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
            }
            val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE else PendingIntent.FLAG_UPDATE_CURRENT
            val pendingIntent = PendingIntent.getActivity(context, 1, installIntent, flag)

            val builder = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Graphite Update Ready to Install")
                .setContentText("Download complete. Tap to install the latest build.")
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pendingIntent)
                .addAction(android.R.drawable.stat_sys_download_done, "Install Now", pendingIntent)

            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, builder.build())
        } catch (_: Exception) {}
    }

    fun clearNotification(context: Context) {
        try {
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        } catch (_: Exception) {}
    }

    private fun parseVersionJson(body: String): UpdateInfo? {
        if (body.isBlank()) return null
        return try {
            val json = JSONObject(body)
            val releaseSha = json.optString("commitSha", "").trim()
            val vCode = json.optInt("versionCode", 0)
            val vName = json.optString("versionName", "1.0.0")
            val dlUrl = json.optString(
                "downloadUrl",
                "https://github.com/$githubRepo/releases/download/latest/Graphite-v1.0.0.apk"
            )
            val notes = json.optString("commitMessage", "Latest updates and enhancements.")
            val buildDate = json.optString("buildDate", "")
            if (releaseSha.isBlank() && vCode == 0) null
            else UpdateInfo(
                versionName = if (releaseSha.isNotBlank()) "Graphite Auto-Build ($releaseSha)" else "Graphite v$vName",
                commitSha = releaseSha,
                releaseNotes = notes,
                downloadUrl = dlUrl,
                publishedAt = buildDate,
                isNewer = false,
                versionCode = vCode
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Checks for newly published APK builds using a multi-layer strategy:
     * 1. Direct GitHub Releases latest download URL for version.json (always matches latest published release)
     * 2. Direct GitHub Releases latest download URL alternative
     * 3. Full GitHub Releases API for latest release
     * 4. Full GitHub Releases list API fallback
     * 5. Raw git CDN metadata fallback
     */
    fun checkForUpdates(
        context: Context? = null,
        isManualCheck: Boolean = false,
        onComplete: (Boolean) -> Unit = {}
    ) {
        val currentState = _updateState.value
        // NEVER interrupt an active download or a build ready to install
        if (currentState is UpdateState.Downloading || currentState is UpdateState.ReadyToInstall) {
            onComplete(false)
            return
        }
        if (!isManualCheck && (currentState is UpdateState.Checking || currentState is UpdateState.Available || currentState is UpdateState.Error)) {
            onComplete(false)
            return
        }

        // Clean up old temporary update files on check
        if (context != null) {
            try {
                val updateDir = getUpdateDirectory(context)
                if (updateDir.exists()) {
                    updateDir.listFiles()?.forEach { file ->
                        if (System.currentTimeMillis() - file.lastModified() > 3_600_000L || file.name.endsWith(".tmp")) {
                            file.delete()
                        }
                    }
                }
                val oldCacheDir = File(context.cacheDir, "updates")
                if (oldCacheDir.exists()) {
                    oldCacheDir.deleteRecursively()
                }
            } catch (_: Exception) {}
        }

        if (isManualCheck) {
            _updateState.value = UpdateState.Checking
        }
        CoroutineScope(Dispatchers.IO).launch {
            try {
                var updateInfo: UpdateInfo? = null
                val timestamp = System.currentTimeMillis()

                // Strategy 1: Fetch version.json directly from GitHub Releases (only exists after APK is published)
                for (targetUrl in listOf(releaseVersionUrl, releaseVersionAltUrl)) {
                    try {
                        val releaseUrlWithParam = "$targetUrl?_nocache=$timestamp"
                        val req = Request.Builder()
                            .url(releaseUrlWithParam)
                            .addHeader("User-Agent", "Graphite-Android-App/1.0.0")
                            .addHeader("Cache-Control", "no-cache, no-store, must-revalidate")
                            .addHeader("Pragma", "no-cache")
                            .build()
                        checkHttpClient.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val body = resp.body?.string() ?: ""
                                updateInfo = parseVersionJson(body)
                            }
                        }
                        if (updateInfo != null) break
                    } catch (_: Exception) {}
                }

                // Strategy 2: Query GitHub Releases API for latest release (live browser_download_url & exact size)
                if (updateInfo == null) {
                    try {
                        val apiReq = Request.Builder()
                            .url("$apiLatestUrl?_nocache=$timestamp")
                            .addHeader("Accept", "application/vnd.github.v3+json")
                            .addHeader("User-Agent", "Graphite-Android-App/1.0.0")
                            .addHeader("Cache-Control", "no-cache, no-store, must-revalidate")
                            .build()
                        checkHttpClient.newCall(apiReq).execute().use { apiResp ->
                            if (apiResp.isSuccessful) {
                                val body = apiResp.body?.string() ?: ""
                                if (body.isNotBlank()) {
                                    val latest = JSONObject(body)
                                    val tagName = latest.optString("tag_name", "latest")
                                    val releaseName = latest.optString("name", "New Graphite Build")
                                    val notes = latest.optString("body", "Bug fixes and improvements.")
                                    val publishedAt = latest.optString("published_at", "")

                                    var apkUrl = "https://github.com/$githubRepo/releases/latest/download/Graphite-v1.0.0.apk"
                                    var apkSize = 0L
                                    val assets = latest.optJSONArray("assets")
                                    if (assets != null) {
                                        for (i in 0 until assets.length()) {
                                            val asset = assets.getJSONObject(i)
                                            val name = asset.optString("name", "")
                                            if (name.endsWith(".apk", ignoreCase = true)) {
                                                apkUrl = asset.optString("browser_download_url", apkUrl)
                                                apkSize = asset.optLong("size", 0L)
                                                break
                                            }
                                        }
                                    }

                                    val shaRegex = Regex("\\(([a-f0-9]{7,10})\\)", RegexOption.IGNORE_CASE)
                                    val commitRegex = Regex("Commit:\\s*`?([a-f0-9]{7,10})`?", RegexOption.IGNORE_CASE)
                                    val releaseSha = shaRegex.find(releaseName)?.groupValues?.get(1)
                                        ?: commitRegex.find(notes)?.groupValues?.get(1)
                                        ?: shaRegex.find(notes)?.groupValues?.get(1)
                                        ?: tagName

                                    updateInfo = UpdateInfo(
                                        versionName = releaseName,
                                        commitSha = releaseSha,
                                        releaseNotes = notes,
                                        downloadUrl = apkUrl,
                                        publishedAt = publishedAt,
                                        isNewer = false,
                                        apkSize = apkSize
                                    )
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }

                // Strategy 3: Fall back to all releases API
                if (updateInfo == null) {
                    try {
                        val apiReq = Request.Builder()
                            .url("$apiUrl?_nocache=$timestamp")
                            .addHeader("Accept", "application/vnd.github.v3+json")
                            .addHeader("User-Agent", "Graphite-Android-App/1.0.0")
                            .addHeader("Cache-Control", "no-cache, no-store, must-revalidate")
                            .build()
                        checkHttpClient.newCall(apiReq).execute().use { apiResp ->
                            if (apiResp.isSuccessful) {
                                val body = apiResp.body?.string() ?: ""
                                val releases = JSONArray(body)
                                if (releases.length() > 0) {
                                    val latest = releases.getJSONObject(0)
                                    val tagName = latest.optString("tag_name", "latest")
                                    val releaseName = latest.optString("name", "New Graphite Build")
                                    val notes = latest.optString("body", "Bug fixes and improvements.")
                                    val publishedAt = latest.optString("published_at", "")

                                    var apkUrl = "https://github.com/$githubRepo/releases/latest/download/Graphite-v1.0.0.apk"
                                    var apkSize = 0L
                                    val assets = latest.optJSONArray("assets")
                                    if (assets != null) {
                                        for (i in 0 until assets.length()) {
                                            val asset = assets.getJSONObject(i)
                                            val name = asset.optString("name", "")
                                            if (name.endsWith(".apk", ignoreCase = true)) {
                                                apkUrl = asset.optString("browser_download_url", apkUrl)
                                                apkSize = asset.optLong("size", 0L)
                                                break
                                            }
                                        }
                                    }

                                    val shaRegex = Regex("\\(([a-f0-9]{7,10})\\)", RegexOption.IGNORE_CASE)
                                    val commitRegex = Regex("Commit:\\s*`?([a-f0-9]{7,10})`?", RegexOption.IGNORE_CASE)
                                    val releaseSha = shaRegex.find(releaseName)?.groupValues?.get(1)
                                        ?: commitRegex.find(notes)?.groupValues?.get(1)
                                        ?: shaRegex.find(notes)?.groupValues?.get(1)
                                        ?: tagName

                                    updateInfo = UpdateInfo(
                                        versionName = releaseName,
                                        commitSha = releaseSha,
                                        releaseNotes = notes,
                                        downloadUrl = apkUrl,
                                        publishedAt = publishedAt,
                                        isNewer = false,
                                        apkSize = apkSize
                                    )
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }

                // Strategy 4: Fallback to raw version.json from main
                if (updateInfo == null) {
                    try {
                        val rawUrlWithParam = "$rawVersionUrl?_nocache=$timestamp"
                        val req = Request.Builder()
                            .url(rawUrlWithParam)
                            .addHeader("User-Agent", "Graphite-Android-App/1.0.0")
                            .addHeader("Cache-Control", "no-cache, no-store, must-revalidate")
                            .addHeader("Pragma", "no-cache")
                            .build()
                        checkHttpClient.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val body = resp.body?.string() ?: ""
                                updateInfo = parseVersionJson(body)
                            }
                        }
                    } catch (_: Exception) {}
                }

                val resolvedInfo = updateInfo ?: run {
                    _updateState.value = UpdateState.Idle
                    withContext(Dispatchers.Main) { onComplete(false) }
                    return@launch
                }

                val releaseSha = resolvedInfo.commitSha.trim()
                val localSha = BuildConfig.GIT_COMMIT_SHA.trim()
                val localVersionCode = BuildConfig.VERSION_CODE
                val isDevBuild = localSha.isBlank() || localSha.equals("dev", ignoreCase = true)

                val prefs = context?.getSharedPreferences("graphite_updater", Context.MODE_PRIVATE)
                val lastInstalledSha = prefs?.getString("last_installed_sha", "")?.trim() ?: ""
                val lastInstalledVersionCode = prefs?.getInt("last_installed_version_code", 0) ?: 0
                val snoozedUntil = if (releaseSha.isNotBlank()) prefs?.getLong("snoozed_until_$releaseSha", 0L) ?: 0L else 0L

                var isNewer = false
                if (snoozedUntil > System.currentTimeMillis()) {
                    isNewer = false
                } else if (resolvedInfo.versionCode > 0 && localVersionCode > 0) {
                    // VERSION CODE IS THE STRICT DEFINITIVE AUTHORITY
                    // If remote versionCode is <= localVersionCode, it is NEVER newer
                    if (resolvedInfo.versionCode > localVersionCode) {
                        isNewer = lastInstalledVersionCode < resolvedInfo.versionCode
                    } else {
                        isNewer = false
                    }
                } else if (isDevBuild && releaseSha.isNotBlank() && !releaseSha.equals("latest", ignoreCase = true) && !releaseSha.equals("HEAD", ignoreCase = true)) {
                    isNewer = !releaseSha.equals(lastInstalledSha, ignoreCase = true)
                } else if (releaseSha.isNotBlank() && !releaseSha.equals("latest", ignoreCase = true) && !releaseSha.equals("HEAD", ignoreCase = true)) {
                    val isSameCommit = releaseSha.equals(localSha, ignoreCase = true) ||
                            (releaseSha.length >= 7 && localSha.length >= 7 &&
                                    (releaseSha.startsWith(localSha, ignoreCase = true) || localSha.startsWith(releaseSha, ignoreCase = true)))
                    val isAlreadyInstalled = lastInstalledSha.isNotBlank() &&
                            (releaseSha.equals(lastInstalledSha, ignoreCase = true) ||
                                    (releaseSha.length >= 7 && lastInstalledSha.length >= 7 &&
                                            releaseSha.startsWith(lastInstalledSha, ignoreCase = true)))
                    isNewer = !isSameCommit && !isAlreadyInstalled
                } else if (resolvedInfo.publishedAt.isNotBlank() && BuildConfig.BUILD_TIME_MILLIS > 0L) {
                    try {
                        val patterns = listOf(
                            "yyyy-MM-dd'T'HH:mm:ss'Z'",
                            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
                            "yyyy-MM-dd HH:mm z",
                            "yyyy-MM-dd HH:mm 'UTC'",
                            "yyyy-MM-dd HH:mm"
                        )
                        var remoteTime = 0L
                        for (p in patterns) {
                            try {
                                val sdf = SimpleDateFormat(p, Locale.US).apply {
                                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                                }
                                val parsed = sdf.parse(resolvedInfo.publishedAt.trim())
                                if (parsed != null) {
                                    remoteTime = parsed.time
                                    break
                                }
                            } catch (_: Exception) {}
                        }
                        if (remoteTime > BuildConfig.BUILD_TIME_MILLIS + 120_000L) {
                            isNewer = true
                        }
                    } catch (_: Exception) {}
                }

                if (isNewer) {
                    // Verify that the APK download asset is actually live (not 404 mid-CI upload)
                    val verifiedUrl = resolveReachableApkUrl(resolvedInfo.downloadUrl)
                    if (verifiedUrl == null) {
                        _updateState.value = UpdateState.Idle
                        withContext(Dispatchers.Main) { onComplete(false) }
                        return@launch
                    }

                    val finalInfo = resolvedInfo.copy(isNewer = true, downloadUrl = verifiedUrl)
                    _latestAvailableUpdate.value = finalInfo

                    if (context != null) {
                        showUpdateAvailableNotification(context, finalInfo)
                    }

                    _updateState.value = UpdateState.Available(finalInfo)
                    withContext(Dispatchers.Main) { onComplete(true) }
                } else {
                    _latestAvailableUpdate.value = null
                    _updateState.value = UpdateState.Idle
                    withContext(Dispatchers.Main) { onComplete(false) }
                }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                _updateState.value = UpdateState.Idle
                withContext(Dispatchers.Main) { onComplete(false) }
            }
        }
    }

    private fun resolveReachableApkUrl(candidateUrl: String): String? {
        val urlsToTry = linkedSetOf(
            candidateUrl,
            "https://github.com/$githubRepo/releases/latest/download/Graphite-v1.0.0.apk",
            "https://github.com/$githubRepo/releases/download/latest/Graphite-v1.0.0.apk"
        )
        for (url in urlsToTry) {
            try {
                val probeReq = Request.Builder()
                    .url(url)
                    .get()
                    .addHeader("Range", "bytes=0-0")
                    .addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36")
                    .build()
                checkHttpClient.newCall(probeReq).execute().use { resp ->
                    if (resp.isSuccessful || resp.code == 206) {
                        return url
                    }
                }
            } catch (_: Throwable) {}
        }
        return null
    }

    /**
     * Downloads the APK with chunked, resumable streaming into dedicated app downloads directory,
     * verifies package archive integrity, and launches installation.
     */
    fun downloadAndInstall(context: Context, downloadUrl: String) {
        lastDownloadUrl = downloadUrl
        downloadJob?.cancel()
        downloadJob = null

        val knownTotalBytes = _latestAvailableUpdate.value?.apkSize?.takeIf { it > 0L } ?: 69_000_000L
        _updateState.value = UpdateState.Downloading(0, 0L, knownTotalBytes, 0L)

        downloadJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                val updateDir = getUpdateDirectory(context).apply { mkdirs() }
                val targetInfo = _latestAvailableUpdate.value
                val tag = when {
                    !targetInfo?.commitSha.isNullOrBlank() && !targetInfo?.commitSha.equals("HEAD", true) -> targetInfo.commitSha.take(8)
                    (targetInfo?.versionCode ?: 0) > 0 -> "vcode-${targetInfo?.versionCode}"
                    else -> "latest"
                }

                val finalApkFile = File(updateDir, "Graphite-update-$tag.apk")
                val stagingFile = File(updateDir, "Graphite-update-$tag.tmp")

                // Fast-path: Check if this exact release was already downloaded and has valid package integrity
                if (finalApkFile.exists() && finalApkFile.length() > 20_000_000L) {
                    val existingArchive = context.packageManager.getPackageArchiveInfo(finalApkFile.absolutePath, 0)
                    if (existingArchive != null) {
                        _updateState.value = UpdateState.ReadyToInstall(finalApkFile)
                        showReadyToInstallNotification(context, finalApkFile)
                        withContext(Dispatchers.Main) {
                            installApk(context, finalApkFile)
                        }
                        return@launch
                    } else {
                        finalApkFile.delete()
                    }
                }

                // Clean up any stale files from other versions
                updateDir.listFiles()?.forEach { f ->
                    if (f != finalApkFile && f != stagingFile) {
                        try { f.delete() } catch (_: Exception) {}
                    }
                }

                var attempts = 0
                var success = false
                var lastException: Exception? = null
                var totalBytesRead = 0L
                var totalExpectedBytes = knownTotalBytes
                var activeDownloadUrl = downloadUrl

                while (attempts < 4 && !success && isActive) {
                    attempts++
                    try {
                        val existingLength = if (stagingFile.exists()) stagingFile.length() else 0L
                        val requestBuilder = Request.Builder()
                            .url(activeDownloadUrl)
                            .addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36")
                            .addHeader("Accept", "*/*")

                        val shouldResume = existingLength > 0L && existingLength < totalExpectedBytes
                        if (shouldResume) {
                            requestBuilder.addHeader("Range", "bytes=$existingLength-")
                        } else if (stagingFile.exists()) {
                            stagingFile.delete()
                        }

                        httpClient.newCall(requestBuilder.build()).execute().use { response ->
                            val isPartial = response.code == 206
                            val isOk = response.code == 200

                            if (!isPartial && !isOk) {
                                if (response.code == 416) {
                                    stagingFile.delete()
                                    throw IOException("Range mismatch, restarting clean download")
                                }
                                if (response.code == 404) {
                                    // Asset might be transiently replacing during CI release upload; refresh URL via API and retry
                                    val resolvedFallback = resolveReachableApkUrl(activeDownloadUrl)
                                    if (resolvedFallback != null) {
                                        activeDownloadUrl = resolvedFallback
                                    }
                                    throw IOException("HTTP 404 - Update package is publishing, retrying...")
                                }
                                throw IOException("HTTP ${response.code} ${response.message}")
                            }

                            val body = response.body ?: throw IOException("Empty response body")
                            val append = isPartial && existingLength > 0L
                            if (!append && stagingFile.exists()) {
                                stagingFile.delete()
                            }

                            val startBytes = if (append) existingLength else 0L
                            totalBytesRead = startBytes

                            val bodyLen = body.contentLength()
                            totalExpectedBytes = if (isPartial) {
                                val contentRange = response.header("Content-Range")
                                val totalFromRange = contentRange?.substringAfterLast('/')?.toLongOrNull()
                                totalFromRange ?: if (bodyLen > 0L) startBytes + bodyLen else knownTotalBytes
                            } else {
                                if (bodyLen > 0L) bodyLen else knownTotalBytes
                            }

                            body.byteStream().use { inputStream ->
                                FileOutputStream(stagingFile, append).use { outputStream ->
                                    val buffer = ByteArray(65536)
                                    var bytesRead: Int
                                    var lastUpdateTime = System.currentTimeMillis()
                                    var bytesSinceLastUpdate = 0L
                                    var smoothedSpeedKbps = 0L

                                    while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                                        if (!isActive) break
                                        outputStream.write(buffer, 0, bytesRead)
                                        totalBytesRead += bytesRead
                                        bytesSinceLastUpdate += bytesRead

                                        val now = System.currentTimeMillis()
                                        val elapsed = now - lastUpdateTime
                                        if (elapsed >= 250L || (totalExpectedBytes > 0L && totalBytesRead >= totalExpectedBytes)) {
                                            val instantSpeed = if (elapsed > 0L) (bytesSinceLastUpdate * 1000L) / (elapsed * 1024L) else 0L
                                            smoothedSpeedKbps = if (smoothedSpeedKbps == 0L) instantSpeed else ((smoothedSpeedKbps * 3 + instantSpeed) / 4)
                                            lastUpdateTime = now
                                            bytesSinceLastUpdate = 0L

                                            val progress = if (totalExpectedBytes > 0L) {
                                                ((totalBytesRead * 100L) / totalExpectedBytes).toInt().coerceIn(0, 100)
                                            } else 0

                                            _updateState.value = UpdateState.Downloading(
                                                progressPercent = progress,
                                                bytesDownloaded = totalBytesRead,
                                                totalBytes = totalExpectedBytes,
                                                speedKbps = smoothedSpeedKbps
                                            )
                                            showDownloadProgressNotification(context, progress, smoothedSpeedKbps)
                                        }
                                    }
                                    outputStream.flush()
                                }
                            }
                        }

                        if (!isActive) return@launch

                        // Verification: check downloaded size and valid Android package archive before promoting
                        if (stagingFile.exists() && stagingFile.length() > 20_000_000L) {
                            val archiveInfo = context.packageManager.getPackageArchiveInfo(stagingFile.absolutePath, 0)
                            if (archiveInfo != null) {
                                if (finalApkFile.exists()) finalApkFile.delete()
                                if (stagingFile.renameTo(finalApkFile)) {
                                    success = true
                                } else {
                                    stagingFile.copyTo(finalApkFile, overwrite = true)
                                    stagingFile.delete()
                                    success = true
                                }
                            } else {
                                stagingFile.delete()
                                throw IOException("Package verification failed on downloaded archive")
                            }
                        } else if (attempts < 4 && isActive) {
                            stagingFile.delete()
                            delay(2500L * attempts)
                        }
                    } catch (e: Exception) {
                        lastException = e
                        if (!isActive) return@launch
                        stagingFile.delete()
                        if (attempts < 4) {
                            delay(2500L * attempts)
                        }
                    }
                }

                if (!success) {
                    val errMsg = lastException?.message ?: "Incomplete download ($totalBytesRead of $totalExpectedBytes bytes)"
                    _updateState.value = UpdateState.Error("Download failed: $errMsg")
                    return@launch
                }

                _updateState.value = UpdateState.ReadyToInstall(finalApkFile)
                showReadyToInstallNotification(context, finalApkFile)
                withContext(Dispatchers.Main) {
                    installApk(context, finalApkFile)
                }
            } catch (e: Exception) {
                if (e !is kotlinx.coroutines.CancellationException) {
                    _updateState.value = UpdateState.Error("Download failed: ${e.message ?: "Network error"}")
                }
            }
        }
    }

    fun cancelDownload(context: Context? = null, sha: String? = null) {
        downloadJob?.cancel()
        downloadJob = null
        if (context != null) {
            clearNotification(context)
            try {
                val updateDir = getUpdateDirectory(context)
                if (updateDir.exists()) {
                    updateDir.listFiles()?.forEach {
                        if (it.name.endsWith(".tmp")) it.delete()
                    }
                }
            } catch (_: Exception) {}
        }
        dismissUpdate(context, sha)
    }

    fun dismissUpdate(context: Context? = null, sha: String? = null) {
        val targetSha = sha
            ?: (_updateState.value as? UpdateState.Available)?.info?.commitSha
            ?: _latestAvailableUpdate.value?.commitSha
        if (context != null && !targetSha.isNullOrBlank()) {
            context.getSharedPreferences("graphite_updater", Context.MODE_PRIVATE)
                .edit()
                .putLong("snoozed_until_${targetSha}", System.currentTimeMillis() + 60 * 60 * 1000L) // snooze 1 hour
                .apply()
        }
        _updateState.value = UpdateState.Idle
    }

    fun installApk(context: Context, apkFile: File) {
        try {
            clearNotification(context)
            if (!apkFile.exists() || apkFile.length() < 20_000_000L) {
                _updateState.value = UpdateState.Error("APK file not found or corrupted.")
                return
            }

            // Verify integrity
            val archiveInfo = context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
            if (archiveInfo == null) {
                apkFile.delete()
                _updateState.value = UpdateState.Error("APK package is corrupted or invalid. Please re-download.")
                return
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (!context.packageManager.canRequestPackageInstalls()) {
                    pendingInstallApkFile = apkFile
                    Toast.makeText(
                        context,
                        "Please allow Graphite to install unknown apps, then return here to install",
                        Toast.LENGTH_LONG
                    ).show()
                    val permissionIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                        data = Uri.parse("package:${context.packageName}")
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    context.startActivity(permissionIntent)
                    return
                }
            }

            val contentUri: Uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )

            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                clipData = ClipData.newRawUri("Graphite Update", contentUri)
            }

            // Grant read permissions to all matched installer activities
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.queryIntentActivities(
                    installIntent,
                    android.content.pm.PackageManager.ResolveInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.queryIntentActivities(installIntent, 0)
            }

            for (resolveInfo in resolved) {
                try {
                    context.grantUriPermission(
                        resolveInfo.activityInfo.packageName,
                        contentUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {}
            }

            // Explicitly grant permissions to system package installers across OEMs
            listOf(
                "com.google.android.packageinstaller",
                "com.android.packageinstaller",
                "com.samsung.android.packageinstaller",
                "com.miui.packageinstaller",
                "com.coloros.packageinstaller",
                "com.oppo.market",
                "com.vivo.appstore"
            ).forEach { pkg ->
                try {
                    context.grantUriPermission(pkg, contentUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {}
            }

            // Record a short installer snooze cooldown rather than marking installed prematurely
            // (If install succeeds, the new BuildConfig.VERSION_CODE / GIT_COMMIT_SHA will match; if user cancels, they aren't stuck)
            val targetSha = _latestAvailableUpdate.value?.commitSha
            if (!targetSha.isNullOrBlank()) {
                context.getSharedPreferences("graphite_updater", Context.MODE_PRIVATE)
                    .edit()
                    .putLong("snoozed_until_$targetSha", System.currentTimeMillis() + 10 * 60 * 1000L)
                    .apply()
            }

            context.startActivity(installIntent)
        } catch (e: Exception) {
            _updateState.value = UpdateState.Error("Could not launch package installer: ${e.message}")
        }
    }
}

/**
 * Clean In-App Auto-Update Notification Dialog.
 */
@Composable
fun AppUpdateModalDialog(
    updateManager: AppUpdateManager,
    context: Context
) {
    val updateState by updateManager.updateState.collectAsState()

    when (val state = updateState) {
        is UpdateState.Available -> {
            AlertDialog(
                onDismissRequest = { updateManager.dismissUpdate(context, state.info.commitSha) },
                icon = {
                    Icon(
                        imageVector = Icons.Default.SystemUpdate,
                        contentDescription = "Update Available",
                        tint = GraphiteOrange,
                        modifier = Modifier.size(36.dp)
                    )
                },
                title = {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "🚀 New Update Available!",
                            color = Color.White,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = { updateManager.dismissUpdate(context, state.info.commitSha) },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Close",
                                tint = Color.LightGray
                            )
                        }
                    }
                },
                text = {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = state.info.versionName,
                            color = GraphiteOrange,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                        Text(
                            text = "A new build of Graphite is available. Update now to receive the latest features, performance improvements, and fixes.",
                            color = Color(0xFFCCCCCC),
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(bottom = 12.dp)
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            updateManager.downloadAndInstall(context, state.info.downloadUrl)
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = GraphiteOrange),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Update Now", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(state.info.downloadUrl)).apply {
                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                }
                                context.startActivity(intent)
                                updateManager.dismissUpdate(context, state.info.commitSha)
                            }
                        ) {
                            Text("Open in Browser", color = Color(0xFF64B5F6))
                        }
                        TextButton(onClick = { updateManager.dismissUpdate(context, state.info.commitSha) }) {
                            Text("Later", color = Color.Gray)
                        }
                    }
                },
                containerColor = GraphiteSurfaceVariant,
                shape = RoundedCornerShape(16.dp)
            )
        }
        is UpdateState.Downloading -> {
            AlertDialog(
                onDismissRequest = { /* Do not abort download on accidental tap outside */ },
                title = {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Downloading Update...",
                            color = Color.White,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold
                        )
                        IconButton(
                            onClick = { updateManager.cancelDownload(context) },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Cancel Download",
                                tint = Color.LightGray
                            )
                        }
                    }
                },
                text = {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        if (state.totalBytes > 0L) {
                            val fraction = (state.bytesDownloaded.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f)
                            LinearProgressIndicator(
                                progress = { fraction },
                                modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                                color = GraphiteOrange,
                                trackColor = Color(0xFF333333)
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                                color = GraphiteOrange,
                                trackColor = Color(0xFF333333)
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val currMb = state.bytesDownloaded / 1048576f
                            val totalMb = if (state.totalBytes > 0) state.totalBytes / 1048576f else 0f
                            Text(
                                text = if (totalMb > 0f) String.format(Locale.US, "%.1f / %.1f MB", currMb, totalMb) else String.format(Locale.US, "%.1f MB", currMb),
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            val speedText = if (state.speedKbps >= 1024) {
                                String.format(Locale.US, "%.1f MB/s", state.speedKbps / 1024f)
                            } else {
                                "${state.speedKbps} KB/s"
                            }
                            Text(
                                text = if (state.speedKbps > 0) speedText else "Downloading...",
                                color = GraphiteOrange,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                },
                confirmButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val dlUrl = updateManager.lastDownloadUrl
                        if (!dlUrl.isNullOrBlank()) {
                            TextButton(
                                onClick = {
                                    updateManager.cancelDownload(context)
                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(dlUrl)).apply {
                                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                    }
                                    context.startActivity(intent)
                                }
                            ) {
                                Text("Open in Browser", color = Color(0xFF64B5F6), fontSize = 12.sp)
                            }
                        }
                        TextButton(onClick = { updateManager.cancelDownload(context) }) {
                            Text("Cancel", color = Color(0xFFFF5252), fontSize = 12.sp)
                        }
                    }
                },
                containerColor = GraphiteSurfaceVariant,
                shape = RoundedCornerShape(16.dp)
            )
        }
        is UpdateState.ReadyToInstall -> {
            AlertDialog(
                onDismissRequest = { updateManager.dismissUpdate(context) },
                title = {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Update Ready to Install",
                            color = Color.White,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold
                        )
                        IconButton(
                            onClick = { updateManager.dismissUpdate(context) },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Close",
                                tint = Color.LightGray
                            )
                        }
                    }
                },
                text = {
                    Text(
                        text = "Download complete and verified. Tap Install to apply the update.",
                        color = Color.LightGray,
                        fontSize = 13.sp
                    )
                },
                confirmButton = {
                    Button(
                        onClick = { updateManager.installApk(context, state.apkFile) },
                        colors = ButtonDefaults.buttonColors(containerColor = GraphiteOrange),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Install", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { updateManager.dismissUpdate(context) }) {
                        Text("Later", color = Color.Gray)
                    }
                },
                containerColor = GraphiteSurfaceVariant,
                shape = RoundedCornerShape(16.dp)
            )
        }
        is UpdateState.Error -> {
            AlertDialog(
                onDismissRequest = { updateManager.dismissUpdate(context) },
                title = { Text("Update Error", color = Color.White) },
                text = { Text(state.message, color = Color.LightGray) },
                confirmButton = {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        updateManager.lastDownloadUrl?.let { retryUrl ->
                            TextButton(
                                onClick = {
                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(retryUrl)).apply {
                                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                    }
                                    context.startActivity(intent)
                                    updateManager.dismissUpdate(context)
                                }
                            ) {
                                Text("Open in Browser", color = Color(0xFF64B5F6), fontSize = 12.sp)
                            }
                            Spacer(modifier = Modifier.width(4.dp))
                            Button(
                                onClick = { updateManager.downloadAndInstall(context, retryUrl) },
                                colors = ButtonDefaults.buttonColors(containerColor = GraphiteOrange),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text("Retry", fontSize = 12.sp)
                            }
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        TextButton(onClick = { updateManager.dismissUpdate(context) }) {
                            Text("Dismiss", color = Color.Gray, fontSize = 12.sp)
                        }
                    }
                },
                containerColor = GraphiteSurfaceVariant,
                shape = RoundedCornerShape(16.dp)
            )
        }
        else -> {}
    }
}
