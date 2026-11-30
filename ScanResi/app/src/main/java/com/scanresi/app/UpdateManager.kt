package com.scanresi.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Pengelola pembaruan OTA via GitHub Releases dengan:
 * 1. Unduhan paralel 4 koneksi (Multi-Chunk HTTP Range) untuk menembus limit kecepatan per koneksi.
 * 2. Auto-retry per chunk dengan resume dari byte terakhir saat koneksi putus/timeout.
 * 3. Mode Minimize (background downloading) agar operator tetap bisa scan resi tanpa terblokir dialog.
 * 4. Pemeriksaan kecocokan tanda tangan APK (keystore) sebelum instalasi.
 */
class UpdateManager(private val activity: AppCompatActivity) {

    companion object {
        // Alamat repositori GitHub publik proyek ScanResi: "owner/repo"
        const val REPO = "erikerik146-crypto/scanresi"
        private const val LATEST_RELEASE_API =
            "https://api.github.com/repos/$REPO/releases/latest"

        // Konfigurasi Multi-Chunk Downloader & Auto-Retry
        private const val PARALLEL_CONNECTIONS = 4
        private const val BUFFER_SIZE = 64 * 1024 // 64 KB
        private const val MIN_SIZE_FOR_PARALLEL = 512 * 1024L // 512 KB
        private const val MAX_CHUNK_RETRIES = 4
        private const val CONNECT_TIMEOUT_MS = 12_000
        private const val READ_TIMEOUT_MS = 15_000

        private const val CHANNEL_ID = "scanresi_ota_update"
        private const val NOTIF_ID = 2201
    }

    private enum class State {
        IDLE,
        CHECKING,
        DOWNLOADING,
        READY_TO_INSTALL
    }

    private data class ReleaseInfo(
        val version: String,
        val notes: String,
        val apkUrl: String,
        val assetSize: Long
    )

    private data class ProbeResult(
        val finalUrl: String,
        val totalBytes: Long,
        val supportsRange: Boolean
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val cancelFlag = AtomicBoolean(false)

    @Volatile
    private var state = State.IDLE

    @Volatile
    private var isMinimized = false

    @Volatile
    private var latestPercent = 0

    @Volatile
    private var downloadedBytes = 0L

    @Volatile
    private var totalBytes = 0L

    @Volatile
    private var speedBytesPerSec = 0L

    @Volatile
    private var activeRetryAttempt = 0

    private var targetVersion: String = ""
    private var readyApkFile: File? = null

    // Referensi UI dialog progres
    private var activeDialog: AlertDialog? = null
    private var dlgProgressBar: ProgressBar? = null
    private var dlgPercentText: TextView? = null
    private var dlgSizeText: TextView? = null
    private var dlgSpeedText: TextView? = null
    private var dlgConnStatus: TextView? = null

    /**
     * Memeriksa pembaruan di GitHub Releases.
     * Jika sedang mengunduh di latar belakang (minimize), mengetuk tombol Update akan
     * membuka kembali panel progres tanpa mengulang unduhan.
     */
    fun check(manual: Boolean = false) {
        when (state) {
            State.DOWNLOADING -> {
                isMinimized = false
                showProgressDialog()
                updateTopBarButton()
                return
            }

            State.READY_TO_INSTALL -> {
                val apk = readyApkFile
                if (apk != null && apk.exists()) {
                    promptOrInstallReadyApk(apk, targetVersion, immediate = manual)
                    return
                } else {
                    state = State.IDLE
                    updateTopBarButton()
                }
            }

            State.CHECKING -> {
                if (manual) {
                    Toast.makeText(activity, "Sedang memeriksa pembaruan...", Toast.LENGTH_SHORT).show()
                }
                return
            }

            State.IDLE -> Unit
        }

        state = State.CHECKING
        if (manual) {
            Toast.makeText(activity, "Memeriksa pembaruan...", Toast.LENGTH_SHORT).show()
        }

        Thread {
            try {
                val release = fetchLatestRelease()
                val currentVersion = getCurrentVersionName()

                mainHandler.post {
                    state = State.IDLE
                    if (activity.isFinishing || activity.isDestroyed) return@post

                    if (release == null) {
                        if (manual) {
                            Toast.makeText(
                                activity,
                                "Belum ada rilis publik di GitHub ($REPO)",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        return@post
                    }

                    if (isNewerVersion(release.version, currentVersion)) {
                        showUpdateAvailableDialog(release, currentVersion)
                    } else if (manual) {
                        Toast.makeText(
                            activity,
                            "Aplikasi sudah versi terbaru (v$currentVersion)",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    state = State.IDLE
                    if (manual && !activity.isFinishing && !activity.isDestroyed) {
                        Toast.makeText(
                            activity,
                            "Gagal cek update: ${e.message ?: "Periksa koneksi internet"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }.start()
    }

    fun onDestroy() {
        dismissDialogSafely()
    }

    // ---------------------------------------------------------------- Cek Rilis GitHub

    private fun getCurrentVersionName(): String {
        return try {
            activity.packageManager.getPackageInfo(activity.packageName, 0).versionName ?: "0.0.0"
        } catch (_: Exception) {
            "0.0.0"
        }
    }

    private fun fetchLatestRelease(): ReleaseInfo? {
        val conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "ScanResi-Android")
        }
        try {
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                // 404: belum ada rilis published, repo salah, atau repo masih private
                return null
            }
            if (code !in 200..299) {
                throw IOException("HTTP $code")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val rawTag = json.optString("tag_name", "").trim()
            val version = rawTag.removePrefix("v").removePrefix("V").trim()
            if (version.isEmpty()) return null

            val notes = json.optString("body", "").trim()
            val assets = json.optJSONArray("assets") ?: return null

            var apkUrl = ""
            var assetSize = -1L
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "")
                if (name.endsWith(".apk", ignoreCase = true)) {
                    apkUrl = asset.optString("browser_download_url", "")
                    assetSize = asset.optLong("size", -1L)
                    break
                }
            }
            if (apkUrl.isEmpty()) {
                throw IOException("Rilis $rawTag belum melampirkan file .apk")
            }

            return ReleaseInfo(version, notes, apkUrl, assetSize)
        } finally {
            conn.disconnect()
        }
    }

    private fun isNewerVersion(remote: String, current: String): Boolean {
        val rParts = remote.split('-', '+')[0].split('.').map { it.toIntOrNull() ?: 0 }
        val cParts = current.split('-', '+')[0].split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val c = cParts.getOrElse(i) { 0 }
            if (r > c) return true
            if (r < c) return false
        }
        return false
    }

    private fun showUpdateAvailableDialog(release: ReleaseInfo, currentVersion: String) {
        if (activity.isFinishing || activity.isDestroyed) return

        val sizeInfo = if (release.assetSize > 0) {
            "\nUkuran unduhan: ${formatMb(release.assetSize)}"
        } else {
            ""
        }
        val changelog = if (release.notes.isNotBlank()) {
            "\n\nCatatan pembaruan:\n${release.notes.take(400)}"
        } else {
            ""
        }

        AlertDialog.Builder(activity)
            .setTitle("Pembaruan Tersedia (v${release.version})")
            .setMessage("Versi terpasang: v$currentVersion$sizeInfo$changelog")
            .setPositiveButton("Unduh Sekarang") { _, _ ->
                startParallelDownload(release)
            }
            .setNegativeButton("Nanti", null)
            .show()
    }

    // ---------------------------------------------------------------- Unduhan Paralel 4 Koneksi + Auto-Retry

    private fun startParallelDownload(release: ReleaseInfo) {
        if (state == State.DOWNLOADING) return

        cancelFlag.set(false)
        state = State.DOWNLOADING
        isMinimized = false
        targetVersion = release.version
        latestPercent = 0
        downloadedBytes = 0L
        totalBytes = release.assetSize.coerceAtLeast(0L)
        speedBytesPerSec = 0L
        activeRetryAttempt = 0
        readyApkFile = null

        updateTopBarButton()
        showProgressDialog()
        postSystemNotification(0, 0L, totalBytes, isDone = false)

        Thread {
            val updatesDir = File(activity.cacheDir, "updates").apply { mkdirs() }
            updatesDir.listFiles()?.forEach { old ->
                if (!old.name.contains(release.version)) old.delete()
            }

            val destFile = File(updatesDir, "ScanResi-v${release.version}.apk")
            val tempFile = File(updatesDir, "ScanResi-v${release.version}.apk.part")
            if (tempFile.exists()) tempFile.delete()

            try {
                val probe = probeWithRetry(release.apkUrl)
                val resolvedTotal = if (probe.totalBytes > 0) probe.totalBytes else release.assetSize
                totalBytes = resolvedTotal.coerceAtLeast(0L)

                mainHandler.post { refreshProgressViews() }

                if (probe.supportsRange && resolvedTotal >= MIN_SIZE_FOR_PARALLEL) {
                    downloadMultiChunkWithRetry(
                        initialUrl = release.apkUrl,
                        initialFinalUrl = probe.finalUrl,
                        totalBytes = resolvedTotal,
                        tempFile = tempFile
                    )
                } else {
                    downloadSingleStreamWithRetry(
                        initialUrl = release.apkUrl,
                        expectedTotal = resolvedTotal,
                        tempFile = tempFile
                    )
                }

                if (cancelFlag.get()) {
                    tempFile.delete()
                    onDownloadCancelled()
                    return@Thread
                }

                if (!tempFile.exists() || tempFile.length() < 100_000L) {
                    throw IOException("File unduhan tidak lengkap")
                }
                if (resolvedTotal > 0 && tempFile.length() != resolvedTotal) {
                    throw IOException("Ukuran file tidak sesuai (${tempFile.length()} / $resolvedTotal byte)")
                }

                if (destFile.exists()) destFile.delete()
                if (!tempFile.renameTo(destFile)) {
                    tempFile.copyTo(destFile, overwrite = true)
                    tempFile.delete()
                }

                onDownloadCompleted(destFile, release.version)
            } catch (e: Exception) {
                tempFile.delete()
                if (cancelFlag.get()) {
                    onDownloadCancelled()
                } else {
                    onDownloadFailed(e)
                }
            }
        }.start()
    }

    /** Mengikuti redirect GitHub Releases ke CDN & mengecek dukungan HTTP Range (206) dengan auto-retry */
    private fun probeWithRetry(initialUrl: String): ProbeResult {
        var lastError: Exception? = null
        for (attempt in 1..MAX_CHUNK_RETRIES) {
            if (cancelFlag.get()) throw IOException("Dibatalkan")
            try {
                var currentUrl = initialUrl
                var redirects = 0
                while (redirects < 8) {
                    val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = CONNECT_TIMEOUT_MS
                        readTimeout = READ_TIMEOUT_MS
                        setRequestProperty("Range", "bytes=0-0")
                        setRequestProperty("Accept-Encoding", "identity")
                        setRequestProperty("User-Agent", "ScanResi-Android")
                    }

                    val code = conn.responseCode
                    if (code in 301..308) {
                        val next = conn.getHeaderField("Location")
                        conn.disconnect()
                        if (next.isNullOrBlank()) throw IOException("Redirect kosong")
                        currentUrl = URL(URL(currentUrl), next).toString()
                        redirects++
                        continue
                    }

                    val supportsRange = (code == HttpURLConnection.HTTP_PARTIAL)
                    val contentRange = conn.getHeaderField("Content-Range")
                    val total = if (!contentRange.isNullOrBlank() && contentRange.contains('/')) {
                        contentRange.substringAfter('/').trim().toLongOrNull() ?: -1L
                    } else {
                        conn.contentLengthLong
                    }
                    conn.disconnect()
                    return ProbeResult(currentUrl, total, supportsRange)
                }
                throw IOException("Terlalu banyak redirect")
            } catch (e: Exception) {
                lastError = e
                if (attempt < MAX_CHUNK_RETRIES && !cancelFlag.get()) {
                    activeRetryAttempt = attempt
                    mainHandler.post { refreshProgressViews() }
                    Thread.sleep(800L * attempt)
                }
            }
        }
        throw lastError ?: IOException("Gagal terhubung ke server unduhan")
    }

    private fun downloadMultiChunkWithRetry(
        initialUrl: String,
        initialFinalUrl: String,
        totalBytes: Long,
        tempFile: File
    ) {
        val sharedDownloaded = AtomicLong(0L)
        val retryingThreads = AtomicInteger(0)
        val rafLock = Any()
        val currentCdnUrl = AtomicReference(initialFinalUrl)

        val speedLock = Any()
        var lastSampleTime = SystemClock.elapsedRealtime()
        var lastSampleBytes = 0L
        var lastUiNotify = 0L
        var lastNotifNotify = 0L

        fun reportProgress(force: Boolean = false) {
            val now = SystemClock.elapsedRealtime()
            val cur = sharedDownloaded.get()
            synchronized(speedLock) {
                val dt = now - lastSampleTime
                if (dt >= 250L) {
                    val deltaBytes = (cur - lastSampleBytes).coerceAtLeast(0L)
                    val instantSpeed = (deltaBytes * 1000L) / dt
                    speedBytesPerSec = if (speedBytesPerSec == 0L) {
                        instantSpeed
                    } else {
                        ((speedBytesPerSec * 0.65) + (instantSpeed * 0.35)).toLong()
                    }
                    lastSampleTime = now
                    lastSampleBytes = cur
                }

                if (!force && now - lastUiNotify < 150L && cur < totalBytes) return
                lastUiNotify = now
            }

            downloadedBytes = cur
            latestPercent = if (totalBytes > 0) ((cur * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0

            mainHandler.post {
                refreshProgressViews()
                if (isMinimized) updateTopBarButton()
            }

            if (isMinimized && (force || now - lastNotifNotify >= 900L)) {
                lastNotifNotify = now
                postSystemNotification(latestPercent, cur, totalBytes, isDone = false)
            }
        }

        RandomAccessFile(tempFile, "rw").use { raf ->
            raf.setLength(totalBytes)
            val chunkSize = totalBytes / PARALLEL_CONNECTIONS
            val pool = Executors.newFixedThreadPool(PARALLEL_CONNECTIONS)

            try {
                val tasks = (0 until PARALLEL_CONNECTIONS).map { chunkIndex ->
                    val startByte = chunkIndex * chunkSize
                    val endByte = if (chunkIndex == PARALLEL_CONNECTIONS - 1) {
                        totalBytes - 1L
                    } else {
                        startByte + chunkSize - 1L
                    }

                    Callable {
                        var currentOffset = startByte
                        var attempt = 0
                        var lastChunkError: Exception? = null

                        while (currentOffset <= endByte && !cancelFlag.get()) {
                            attempt++
                            try {
                                val targetUrl = if (attempt > 2) {
                                    probeWithRetry(initialUrl).finalUrl.also { currentCdnUrl.set(it) }
                                } else {
                                    currentCdnUrl.get()
                                }

                                val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                                    connectTimeout = CONNECT_TIMEOUT_MS
                                    readTimeout = READ_TIMEOUT_MS
                                    setRequestProperty("Range", "bytes=$currentOffset-$endByte")
                                    setRequestProperty("Accept-Encoding", "identity")
                                    setRequestProperty("User-Agent", "ScanResi-Android")
                                }

                                try {
                                    val code = conn.responseCode
                                    if (code != HttpURLConnection.HTTP_PARTIAL) {
                                        throw IOException("Chunk $chunkIndex HTTP $code")
                                    }

                                    conn.inputStream.use { input ->
                                        val buf = ByteArray(BUFFER_SIZE)
                                        while (!cancelFlag.get() && currentOffset <= endByte) {
                                            val maxToRead = minOf(
                                                buf.size.toLong(),
                                                endByte - currentOffset + 1L
                                            ).toInt()
                                            val read = input.read(buf, 0, maxToRead)
                                            if (read == -1) break

                                            synchronized(rafLock) {
                                                raf.seek(currentOffset)
                                                raf.write(buf, 0, read)
                                            }
                                            currentOffset += read
                                            sharedDownloaded.addAndGet(read.toLong())
                                            reportProgress(force = false)
                                        }
                                    }

                                    if (currentOffset <= endByte && !cancelFlag.get()) {
                                        throw IOException("Koneksi terputus sebelum chunk $chunkIndex selesai")
                                    }
                                } finally {
                                    conn.disconnect()
                                }
                            } catch (e: Exception) {
                                lastChunkError = e
                                if (cancelFlag.get() || attempt >= MAX_CHUNK_RETRIES) {
                                    throw lastChunkError
                                }
                                activeRetryAttempt = attempt
                                retryingThreads.incrementAndGet()
                                mainHandler.post { refreshProgressViews() }
                                try {
                                    Thread.sleep((700L * attempt).coerceAtMost(3500L))
                                } finally {
                                    if (retryingThreads.decrementAndGet() <= 0) {
                                        activeRetryAttempt = 0
                                        mainHandler.post { refreshProgressViews() }
                                    }
                                }
                            }
                        }
                    }
                }

                pool.invokeAll(tasks).forEach { it.get() }
                reportProgress(force = true)
            } finally {
                pool.shutdownNow()
            }
        }
    }

    private fun downloadSingleStreamWithRetry(
        initialUrl: String,
        expectedTotal: Long,
        tempFile: File
    ) {
        var attempt = 0
        var lastError: Exception? = null
        var currentOffset = 0L

        while (attempt < MAX_CHUNK_RETRIES && !cancelFlag.get()) {
            attempt++
            try {
                val conn = (URL(initialUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    setRequestProperty("Accept-Encoding", "identity")
                    setRequestProperty("User-Agent", "ScanResi-Android")
                    if (currentOffset > 0L) {
                        setRequestProperty("Range", "bytes=$currentOffset-")
                    }
                }

                try {
                    val code = conn.responseCode
                    val resuming = (currentOffset > 0L && code == HttpURLConnection.HTTP_PARTIAL)
                    if (!resuming) {
                        currentOffset = 0L
                        if (tempFile.exists()) tempFile.delete()
                    }
                    if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                        throw IOException("HTTP $code")
                    }

                    val total = if (expectedTotal > 0L) expectedTotal else conn.contentLengthLong.coerceAtLeast(0L)
                    totalBytes = total

                    var lastSampleTime = SystemClock.elapsedRealtime()
                    var lastSampleBytes = currentOffset
                    var lastUiNotify = 0L

                    RandomAccessFile(tempFile, "rw").use { raf ->
                        raf.seek(currentOffset)
                        conn.inputStream.use { input ->
                            val buf = ByteArray(BUFFER_SIZE)
                            while (!cancelFlag.get()) {
                                val read = input.read(buf)
                                if (read == -1) break
                                raf.write(buf, 0, read)
                                currentOffset += read
                                downloadedBytes = currentOffset

                                val now = SystemClock.elapsedRealtime()
                                val dt = now - lastSampleTime
                                if (dt >= 250L) {
                                    val delta = (currentOffset - lastSampleBytes).coerceAtLeast(0L)
                                    speedBytesPerSec = (delta * 1000L) / dt
                                    lastSampleTime = now
                                    lastSampleBytes = currentOffset
                                }
                                if (now - lastUiNotify >= 150L) {
                                    lastUiNotify = now
                                    latestPercent = if (total > 0L) {
                                        ((currentOffset * 100L) / total).toInt().coerceIn(0, 100)
                                    } else {
                                        0
                                    }
                                    mainHandler.post {
                                        refreshProgressViews()
                                        if (isMinimized) updateTopBarButton()
                                    }
                                }
                            }
                        }
                    }
                    return
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                lastError = e
                if (cancelFlag.get() || attempt >= MAX_CHUNK_RETRIES) throw lastError
                activeRetryAttempt = attempt
                mainHandler.post { refreshProgressViews() }
                Thread.sleep(800L * attempt)
                activeRetryAttempt = 0
            }
        }
    }

    private fun onDownloadCompleted(apkFile: File, version: String) {
        mainHandler.post {
            state = State.READY_TO_INSTALL
            readyApkFile = apkFile
            latestPercent = 100
            updateTopBarButton()
            cancelSystemNotification()

            val wasMinimized = isMinimized
            dismissDialogSafely()

            if (activity.isFinishing || activity.isDestroyed) return@post

            if (!wasMinimized) {
                checkAndInstall(apkFile)
            } else {
                promptOrInstallReadyApk(apkFile, version, immediate = false)
            }
        }
    }

    private fun onDownloadCancelled() {
        mainHandler.post {
            state = State.IDLE
            isMinimized = false
            readyApkFile = null
            dismissDialogSafely()
            cancelSystemNotification()
            updateTopBarButton()
            if (!activity.isFinishing && !activity.isDestroyed) {
                Toast.makeText(activity, "Unduhan pembaruan dibatalkan", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun onDownloadFailed(error: Exception) {
        mainHandler.post {
            state = State.IDLE
            isMinimized = false
            readyApkFile = null
            dismissDialogSafely()
            cancelSystemNotification()
            updateTopBarButton()
            if (!activity.isFinishing && !activity.isDestroyed) {
                AlertDialog.Builder(activity)
                    .setTitle("Gagal Mengunduh Pembaruan")
                    .setMessage(
                        "Koneksi terputus setelah $MAX_CHUNK_RETRIES kali percobaan ulang.\n\n" +
                            "Detail: ${error.message ?: "Timeout jaringan"}"
                    )
                    .setPositiveButton("Tutup", null)
                    .show()
            }
        }
    }

    // ---------------------------------------------------------------- Dialog Progres & Minimize UI

    private fun showProgressDialog() {
        if (activity.isFinishing || activity.isDestroyed) return
        if (activeDialog?.isShowing == true) {
            refreshProgressViews()
            return
        }

        val padH = dpInt(22f)
        val padTop = dpInt(18f)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padTop, padH, dpInt(8f))
        }

        val badgeBg = GradientDrawable().apply {
            cornerRadius = dp(6f)
            setColor(Color.parseColor("#FEF3C7"))
        }
        val tvConn = TextView(activity).apply {
            text = "⚡ $PARALLEL_CONNECTIONS koneksi paralel • Auto-retry aktif"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(Color.parseColor("#92400E"))
            setTypeface(typeface, Typeface.BOLD)
            background = badgeBg
            setPadding(dpInt(9f), dpInt(4f), dpInt(9f), dpInt(4f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dpInt(14f)
            }
        }
        root.addView(tvConn)

        val topMetricsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dpInt(6f)
            }
        }

        val tvPercent = TextView(activity).apply {
            text = "0%"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(ContextCompat.getColor(activity, R.color.text))
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val tvSize = TextView(activity).apply {
            text = "Menghubungkan..."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(ContextCompat.getColor(activity, R.color.text_sub))
            typeface = Typeface.MONOSPACE
        }

        topMetricsRow.addView(tvPercent)
        topMetricsRow.addView(tvSize)
        root.addView(topMetricsRow)

        val progressBar = ProgressBar(
            activity,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = latestPercent
            isIndeterminate = (totalBytes <= 0L)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dpInt(10f)
            ).apply {
                bottomMargin = dpInt(8f)
            }
        }
        root.addView(progressBar)

        val tvSpeed = TextView(activity).apply {
            text = "Kecepatan: menghitung..."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(ContextCompat.getColor(activity, R.color.text_sub))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dpInt(4f)
            }
        }
        root.addView(tvSpeed)

        dlgConnStatus = tvConn
        dlgPercentText = tvPercent
        dlgSizeText = tvSize
        dlgProgressBar = progressBar
        dlgSpeedText = tvSpeed

        val dialog = AlertDialog.Builder(activity)
            .setTitle("Mengunduh Update v$targetVersion")
            .setView(root)
            .setPositiveButton("Minimize") { _, _ ->
                minimizeToBackground()
            }
            .setNegativeButton("Batal") { _, _ ->
                cancelFlag.set(true)
            }
            .setOnCancelListener {
                minimizeToBackground()
            }
            .create()

        dialog.setCanceledOnTouchOutside(true)
        activeDialog = dialog
        dialog.show()
        refreshProgressViews()
    }

    private fun minimizeToBackground() {
        if (state != State.DOWNLOADING) return
        isMinimized = true
        dismissDialogSafely()
        updateTopBarButton()
        postSystemNotification(latestPercent, downloadedBytes, totalBytes, isDone = false)
        Toast.makeText(
            activity,
            "Unduhan berjalan di latar belakang. Ketuk tombol Update di atas untuk melihat progres.",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun refreshProgressViews() {
        val pb = dlgProgressBar ?: return
        val tvPct = dlgPercentText ?: return
        val tvSz = dlgSizeText ?: return
        val tvSpd = dlgSpeedText ?: return
        val tvConn = dlgConnStatus ?: return

        val retry = activeRetryAttempt
        if (retry > 0) {
            tvConn.text = "↻ Koneksi terputus, menyambung ulang ($retry/$MAX_CHUNK_RETRIES)..."
            tvConn.setTextColor(Color.parseColor("#B91C1C"))
            (tvConn.background as? GradientDrawable)?.setColor(Color.parseColor("#FEE2E2"))
        } else {
            tvConn.text = "⚡ $PARALLEL_CONNECTIONS koneksi paralel • Auto-retry aktif"
            tvConn.setTextColor(Color.parseColor("#92400E"))
            (tvConn.background as? GradientDrawable)?.setColor(Color.parseColor("#FEF3C7"))
        }

        val cur = downloadedBytes
        val tot = totalBytes
        if (tot > 0L) {
            pb.isIndeterminate = false
            pb.progress = latestPercent
            tvPct.text = "$latestPercent%"
            tvSz.text = "${formatMb(cur)} / ${formatMb(tot)}"
        } else {
            pb.isIndeterminate = true
            tvPct.text = "..."
            tvSz.text = if (cur > 0L) formatMb(cur) else "Menghubungkan..."
        }

        val spd = speedBytesPerSec
        if (spd > 0L) {
            val etaPart = if (tot > cur && tot > 0L) {
                val remainSec = ((tot - cur) / spd).coerceAtLeast(1L)
                "  •  sisa ~${formatEta(remainSec)}"
            } else {
                ""
            }
            tvSpd.text = "Kecepatan: ${formatSpeed(spd)}$etaPart"
        } else {
            tvSpd.text = "Kecepatan: menghitung..."
        }
    }

    private fun updateTopBarButton() {
        val btnUpdate = activity.findViewById<View>(R.id.btnUpdate) ?: return
        val ivIcon = activity.findViewById<ImageView>(R.id.ivUpdateIcon)
        val tvLabel = activity.findViewById<TextView>(R.id.tvUpdateLabel)
            ?: (btnUpdate as? LinearLayout)?.let { parent ->
                (0 until parent.childCount).map { parent.getChildAt(it) }
                    .filterIsInstance<TextView>()
                    .firstOrNull()
            }

        when (state) {
            State.DOWNLOADING -> {
                btnUpdate.setBackgroundResource(R.drawable.bg_chip_alert)
                ivIcon?.visibility = View.GONE
                tvLabel?.apply {
                    text = if (totalBytes > 0L) "⬇ $latestPercent%" else "⬇ Unduh..."
                    setTextColor(ContextCompat.getColor(activity, R.color.accent_dark))
                }
            }

            State.READY_TO_INSTALL -> {
                btnUpdate.setBackgroundResource(R.drawable.bg_chip_on)
                ivIcon?.visibility = View.GONE
                tvLabel?.apply {
                    text = "Pasang v$targetVersion"
                    setTextColor(Color.WHITE)
                }
            }

            else -> {
                btnUpdate.setBackgroundResource(R.drawable.bg_chip_off)
                ivIcon?.visibility = View.VISIBLE
                tvLabel?.apply {
                    text = "Update"
                    setTextColor(ContextCompat.getColor(activity, R.color.text))
                }
            }
        }
    }

    private fun dismissDialogSafely() {
        try {
            if (activeDialog?.isShowing == true) {
                activeDialog?.dismiss()
            }
        } catch (_: Exception) {
        } finally {
            activeDialog = null
            dlgProgressBar = null
            dlgPercentText = null
            dlgSizeText = null
            dlgSpeedText = null
            dlgConnStatus = null
        }
    }

    // ---------------------------------------------------------------- Notifikasi Latar Belakang

    private fun postSystemNotification(percent: Int, curBytes: Long, totBytes: Long, isDone: Boolean) {
        try {
            val nm = activity.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Pembaruan Aplikasi",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }

            val openIntent = Intent(activity, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                activity,
                0,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val contentText = when {
                isDone -> "Unduhan selesai. Ketuk untuk memasang."
                totBytes > 0L -> "$percent%  (${formatMb(curBytes)} / ${formatMb(totBytes)})"
                else -> "Mengunduh pembaruan..."
            }

            val notif = NotificationCompat.Builder(activity, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_update)
                .setContentTitle("Scan Resi v$targetVersion")
                .setContentText(contentText)
                .setOnlyAlertOnce(true)
                .setOngoing(!isDone)
                .setContentIntent(pi)
                .apply {
                    if (!isDone) {
                        setProgress(100, percent, totBytes <= 0L)
                    }
                }
                .build()

            nm.notify(NOTIF_ID, notif)
        } catch (_: Exception) {
        }
    }

    private fun cancelSystemNotification() {
        try {
            val nm = activity.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_ID)
        } catch (_: Exception) {
        }
    }

    // ---------------------------------------------------------------- Pemeriksaan Keystore & Instalasi APK

    private fun promptOrInstallReadyApk(apkFile: File, version: String, immediate: Boolean) {
        if (immediate) {
            checkAndInstall(apkFile)
            return
        }
        AlertDialog.Builder(activity)
            .setTitle("Update v$version Siap Dipasang")
            .setMessage("Unduhan selesai (${formatMb(apkFile.length())}). Pasang pembaruan sekarang?")
            .setPositiveButton("Pasang Sekarang") { _, _ ->
                checkAndInstall(apkFile)
            }
            .setNegativeButton("Nanti", null)
            .show()
    }

    @Suppress("DEPRECATION")
    private fun sameSignature(file: File): Boolean? {
        return try {
            val pm = activity.packageManager
            if (Build.VERSION.SDK_INT >= 28) {
                val flag = PackageManager.GET_SIGNING_CERTIFICATES
                val installed = pm.getPackageInfo(activity.packageName, flag).signingInfo ?: return null
                val archive = pm.getPackageArchiveInfo(file.path, flag)?.signingInfo ?: return null
                val a = installed.apkContentsSigners.map { it.toCharsString() }.toSet()
                val b = archive.apkContentsSigners.map { it.toCharsString() }.toSet()
                a == b
            } else {
                val flag = PackageManager.GET_SIGNATURES
                val a = pm.getPackageInfo(activity.packageName, flag).signatures
                    ?.map { it.toCharsString() }?.toSet() ?: return null
                val b = pm.getPackageArchiveInfo(file.path, flag)?.signatures
                    ?.map { it.toCharsString() }?.toSet() ?: return null
                a == b
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun checkAndInstall(apkFile: File) {
        if (!apkFile.exists()) {
            Toast.makeText(activity, "File APK tidak ditemukan", Toast.LENGTH_SHORT).show()
            state = State.IDLE
            updateTopBarButton()
            return
        }
        if (sameSignature(apkFile) == false) {
            showSignatureMismatch()
            return
        }
        installApk(apkFile)
    }

    private fun showSignatureMismatch() {
        if (activity.isFinishing || activity.isDestroyed) return
        AlertDialog.Builder(activity)
            .setTitle("Perlu dipasang ulang (sekali saja)")
            .setMessage(
                "Aplikasi yang terpasang ditandatangani dengan kunci berbeda, jadi Android tidak " +
                    "mengizinkan menimpanya.\n\n" +
                    "1. Salin dulu daftar K dan resi Anda (ikon salin).\n" +
                    "2. Tekan \"Copot aplikasi\", lalu konfirmasi.\n" +
                    "3. Buka halaman unduh, unduh ScanResi.apk, dan pasang.\n\n" +
                    "Setelah itu, update berikutnya bisa langsung menimpa tanpa mencopot."
            )
            .setPositiveButton("Buka halaman unduh") { _, _ ->
                activity.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/$REPO/releases/latest"))
                )
            }
            .setNeutralButton("Copot aplikasi") { _, _ ->
                activity.startActivity(
                    Intent(Intent.ACTION_DELETE, Uri.parse("package:${activity.packageName}"))
                )
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun installApk(apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            AlertDialog.Builder(activity)
                .setTitle("Izin Instalasi Diperlukan")
                .setMessage("Aktifkan izin \"Izinkan dari sumber ini\" agar Scan Resi dapat memasang pembaruan.")
                .setPositiveButton("Buka Pengaturan") { _, _ ->
                    try {
                        val settingsIntent = Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${activity.packageName}")
                        )
                        activity.startActivity(settingsIntent)
                    } catch (_: Exception) {
                    }
                }
                .setNegativeButton("Batal", null)
                .show()
            return
        }

        try {
            val uri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(
                activity,
                "Gagal membuka pemasang APK: ${e.message}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // ---------------------------------------------------------------- Utilitas Format

    private fun formatMb(bytes: Long): String {
        val mb = bytes.coerceAtLeast(0L) / (1024.0 * 1024.0)
        return String.format(Locale("id", "ID"), "%.1f MB", mb)
    }

    private fun formatSpeed(bytesPerSec: Long): String {
        val kb = bytesPerSec / 1024.0
        return if (kb >= 1024.0) {
            String.format(Locale("id", "ID"), "%.2f MB/s", kb / 1024.0)
        } else {
            String.format(Locale("id", "ID"), "%.0f KB/s", kb)
        }
    }

    private fun formatEta(seconds: Long): String {
        return if (seconds >= 60L) {
            val m = seconds / 60L
            val s = seconds % 60L
            "${m}m ${s}d"
        } else {
            "${seconds} dtk"
        }
    }

    private fun dp(v: Float): Float = v * activity.resources.displayMetrics.density
    private fun dpInt(v: Float): Int = (v * activity.resources.displayMetrics.density).roundToInt()
}
