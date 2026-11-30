package com.scanresi.app

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Cek, unduh, dan pasang update dari GitHub Releases.
 * Aplikasi membaca rilis terbaru (tag, mis. v1.9) dan mengunduh file .apk di dalamnya.
 * Android tetap meminta pengguna menekan "Pasang" (tidak bisa dipasang diam-diam).
 */
class UpdateManager(private val act: AppCompatActivity) {

    companion object {
        /**
         * ISI dengan alamat repo GitHub Anda: "namaakun/namarepo".
         * Repo harus PUBLIK supaya bisa diunduh tanpa login.
         */
        const val REPO = "erikerik146-crypto/scanresi"
    }

    private class Release(val tag: String, val notes: String, val apkUrl: String, val size: Long)

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var checking = false

    /** manual = true: tampilkan hasil walaupun tidak ada update atau gagal. */
    fun check(manual: Boolean) {
        if (REPO.startsWith("OWNER/")) {
            if (manual) toast("Alamat repo GitHub belum diisi (UpdateManager.kt, baris REPO)")
            return
        }
        if (checking) return
        checking = true
        Thread {
            try {
                val rel = fetchLatest()
                main.post {
                    checking = false
                    onResult(rel, manual)
                }
            } catch (e: Exception) {
                main.post {
                    checking = false
                    if (manual) toast("Gagal cek update: ${e.message}")
                }
            }
        }.start()
    }

    private fun fetchLatest(): Release? {
        val conn = URL("https://api.github.com/repos/$REPO/releases/latest")
            .openConnection() as HttpURLConnection
        conn.connectTimeout = 10000
        conn.readTimeout = 10000
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "ScanResi")
        try {
            when (conn.responseCode) {
                404 -> return null  // belum ada rilis (atau repo privat)
                !in 200..299 -> throw Exception("HTTP ${conn.responseCode}")
            }
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val assets = json.optJSONArray("assets")
            var url: String? = null
            var size = 0L
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (a.optString("name").endsWith(".apk", ignoreCase = true)) {
                        url = a.getString("browser_download_url")
                        size = a.optLong("size", 0L)
                        break
                    }
                }
            }
            if (url == null) throw Exception("rilis ini tidak berisi file .apk")
            return Release(json.optString("tag_name"), json.optString("body"), url, size)
        } finally {
            conn.disconnect()
        }
    }

    private fun currentVersion(): String = try {
        act.packageManager.getPackageInfo(act.packageName, 0).versionName ?: "0"
    } catch (e: Exception) {
        "0"
    }

    private fun parse(v: String): List<Int> =
        v.trim().trimStart('v', 'V').split('.', '-')
            .mapNotNull { it.takeWhile { c -> c.isDigit() }.toIntOrNull() }

    private fun isNewer(remote: String, local: String): Boolean {
        val r = parse(remote)
        val l = parse(local)
        for (i in 0 until maxOf(r.size, l.size)) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    private fun onResult(rel: Release?, manual: Boolean) {
        if (act.isFinishing || act.isDestroyed) return
        val cur = currentVersion()
        if (rel == null) {
            if (manual) toast("Belum ada rilis di GitHub (pastikan repo publik)")
            return
        }
        if (!isNewer(rel.tag, cur)) {
            if (manual) toast("Sudah versi terbaru ($cur)")
            return
        }
        val notes = rel.notes.trim().take(400)
        AlertDialog.Builder(act)
            .setTitle("Update tersedia")
            .setMessage(
                "Versi ${rel.tag} tersedia (terpasang: $cur)." +
                    (if (notes.isNotEmpty()) "\n\n$notes" else "")
            )
            .setPositiveButton("Update") { _, _ -> startUpdate(rel) }
            .setNegativeButton("Nanti", null)
            .show()
    }

    private fun startUpdate(rel: Release) {
        // Android 8+: izin "pasang aplikasi dari sumber ini" harus dinyalakan sekali
        if (Build.VERSION.SDK_INT >= 26 && !act.packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(act)
                .setTitle("Izin diperlukan")
                .setMessage(
                    "Nyalakan \"Izinkan dari sumber ini\" untuk Scan Resi, " +
                        "lalu kembali dan tekan tombol update lagi."
                )
                .setPositiveButton("Buka pengaturan") { _, _ ->
                    act.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${act.packageName}")
                        )
                    )
                }
                .setNegativeButton("Batal", null)
                .show()
            return
        }
        download(rel)
    }

    private fun download(rel: Release) {
        val tv = TextView(act).apply {
            text = "Mengunduh… 0%"
            setPadding(60, 40, 60, 20)
        }
        val cancelled = AtomicBoolean(false)
        val dlg = AlertDialog.Builder(act)
            .setTitle("Mengunduh update")
            .setView(tv)
            .setCancelable(false)
            .setNegativeButton("Batal") { _, _ -> cancelled.set(true) }
            .create()
        dlg.show()

        Thread {
            val dir = File(act.cacheDir, "updates").apply { mkdirs() }
            val file = File(dir, "ScanResi.apk")
            try {
                val conn = URL(rel.apkUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                conn.setRequestProperty("User-Agent", "ScanResi")
                if (conn.responseCode !in 200..299) throw Exception("HTTP ${conn.responseCode}")
                val total = conn.contentLengthLong.takeIf { it > 0 } ?: rel.size
                var done = 0L
                var lastUi = 0L
                conn.inputStream.use { input ->
                    file.outputStream().use { out ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            if (cancelled.get()) throw Exception("dibatalkan")
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastUi > 250) {
                                lastUi = now
                                val d = done
                                main.post {
                                    tv.text = if (total > 0) "Mengunduh… ${d * 100 / total}%"
                                    else "Mengunduh… ${d / 1024} KB"
                                }
                            }
                        }
                    }
                }
                if (total > 0 && done != total) throw Exception("unduhan tidak lengkap")
                main.post {
                    dlg.dismiss()
                    checkAndInstall(file)
                }
            } catch (e: Exception) {
                file.delete()
                main.post {
                    dlg.dismiss()
                    if (!cancelled.get()) toast("Gagal mengunduh: ${e.message}")
                }
            }
        }.start()
    }

    /** Bandingkan tanda tangan APK baru dengan aplikasi terpasang. null = tidak bisa dipastikan. */
    @Suppress("DEPRECATION")
    private fun sameSignature(file: File): Boolean? {
        return try {
            val pm = act.packageManager
            if (Build.VERSION.SDK_INT >= 28) {
                val flag = PackageManager.GET_SIGNING_CERTIFICATES
                val installed = pm.getPackageInfo(act.packageName, flag).signingInfo ?: return null
                val archive = pm.getPackageArchiveInfo(file.path, flag)?.signingInfo ?: return null
                val a = installed.apkContentsSigners.map { it.toCharsString() }.toSet()
                val b = archive.apkContentsSigners.map { it.toCharsString() }.toSet()
                a == b
            } else {
                val flag = PackageManager.GET_SIGNATURES
                val a = pm.getPackageInfo(act.packageName, flag).signatures
                    .map { it.toCharsString() }.toSet()
                val b = pm.getPackageArchiveInfo(file.path, flag)?.signatures
                    ?.map { it.toCharsString() }?.toSet() ?: return null
                a == b
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun checkAndInstall(file: File) {
        if (sameSignature(file) == false) {
            showSignatureMismatch()
            return
        }
        install(file)
    }

    /** Aplikasi terpasang ditandatangani kunci lain: jelaskan dan bantu langkah satu kali ini. */
    private fun showSignatureMismatch() {
        if (act.isFinishing || act.isDestroyed) return
        AlertDialog.Builder(act)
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
                act.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/$REPO/releases/latest"))
                )
            }
            .setNeutralButton("Copot aplikasi") { _, _ ->
                act.startActivity(
                    Intent(Intent.ACTION_DELETE, Uri.parse("package:${act.packageName}"))
                )
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun install(file: File) {
        try {
            val uri = FileProvider.getUriForFile(act, act.packageName + ".fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            act.startActivity(intent)
        } catch (e: Exception) {
            toast("Tidak bisa membuka pemasang: ${e.message}")
        }
    }

    private fun toast(msg: String) = Toast.makeText(act, msg, Toast.LENGTH_LONG).show()
}
