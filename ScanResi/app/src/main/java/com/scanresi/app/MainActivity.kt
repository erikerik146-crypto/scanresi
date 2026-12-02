package com.scanresi.app

import android.Manifest
import android.animation.LayoutTransition
import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.Editable
import android.text.TextWatcher
import android.util.Size
import android.util.TypedValue
import android.view.DragEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.android.material.chip.ChipGroup
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.GenericMultipleBarcodeReader
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MainActivity : AppCompatActivity() {

    companion object {
        // Nomor resi J&T dari barcode: 2 huruf (JY, JP, JD, ...) + 9-12 digit
        private val RESI_REGEX = Regex("J[A-Z]\\d{9,12}")

        // Barcode ekspedisi lain (SPX, JNE, dll): huruf/angka/strip dengan minimal 8 digit.
        private val GENERIC_REGEX = Regex("[A-Za-z0-9][A-Za-z0-9\\-]{7,31}")
        private const val GENERIC_MIN_DIGITS = 8

        // Nomor resi dari teks OCR (cadangan bila barcode tidak terbaca).
        private val RESI_OCR_REGEX = Regex("(?<![A-Za-z0-9])(J[A-Z])([0-9OoIlLiSsBZ|!]{10})(?![0-9])")

        // Resi dari tulisan "No. Resi: SPXID06672919768B" di label (cadangan, mis. SPX/JNE/Shopee)
        private val RESI_LABEL_REGEX =
            Regex("(?i)(?:no\\.?\\s*)?resi\\s*[:.]?\\s*([A-Z0-9\\-]{8,24})")

        // Nomor pesanan Shopee/marketplace (contoh: "No.Pesanan: 261130N2R6N2G3") agar diabaikan
        private val ORDER_LABEL_REGEX =
            Regex("(?i)(?:no\\.?\\s*pesanan|order\\s*(?:id|no|sn))\\s*[:.]?\\s*([A-Z0-9\\-]{8,24})")

        // Format baku No. Pesanan Shopee: 6 digit tanggal YYMMDD + 8 karakter alfanumerik (mengandung huruf)
        private val SHOPEE_ORDER_REGEX =
            Regex("^(?:2[0-9]|3[0-9])(?:0[1-9]|1[0-2])(?:0[1-9]|[12][0-9]|3[01])[A-Z0-9]{8}$")

        // Kode K:
        // - Tanpa huruf tambahan (K159007): wajib tepat 6 digit angka (mencegah K+5 digit terpotong seperti K15941)
        // - Dengan 1-2 huruf tambahan (KE45263, KE452248): boleh 5 atau 6 digit angka
        private const val K_DIGITS_NO_PREFIX = 6
        private val K_REGEX = Regex(
            "(?<![A-Za-z0-9])K(?:([ACDEFHJKMNPQRTUVWXY]{1,2})\\s?([0-9OoIlLiSsBZ|!]{5,6})|([0-9OoIlLiSsBZ|!]{6}))(?![0-9])"
        )

        // Berapa kali sebuah nilai harus terbaca sebelum dimasukkan ke textbox
        private const val K_VOTES = 2        // kode K (hasil OCR)
        private const val GENERIC_VOTES = 2  // barcode ekspedisi lain
        private const val WEAK_VOTES = 3     // resi dari OCR (cadangan, lebih ketat)

        // Area baca barcode dibuat sedikit lebih besar dari kotak yang digambar (toleransi)
        private const val CROP_INFLATE = 1.25f

        // FORMAT OUTPUT textbox bawah, satu baris per paket. {K} = kode K, {RESI} = nomor resi.
        private const val OUTPUT_FORMAT = "{K} : {RESI}"

        // K dan resi dipasangkan bila keduanya terbaca dalam rentang waktu ini (ms)
        private const val PAIR_WINDOW_MS = 5000L

        // Durasi tampil tombol Urungkan (Undo) sementara setelah hapus via drag-and-drop (ms)
        private const val UNDO_TIMEOUT_MS = 5000L

        // Optimasi performa kamera, fokus otomatis, hemat daya idle, & debounce penyimpanan
        private const val ZXING_FALLBACK_MISS_THRESHOLD = 2
        private const val AUTO_FOCUS_INTERVAL_MS = 2500L
        private const val MANUAL_FOCUS_HOLD_MS = 4000L
        private const val IDLE_THRESHOLD_MS = 4000L
        private const val IDLE_FRAME_INTERVAL_MS = 220L
        private const val SAVE_DEBOUNCE_MS = 300L
    }

    private enum class DragType {
        KODE_K,
        PAIR_LINE
    }

    private class DragItem(
        val type: DragType,
        val value: String,
        val sourceView: View
    )

    private class UndoSnapshot(
        val label: String,
        val kodeText: String,
        val resiText: String,
        val restoredTokens: List<String>
    )

    private class Frame(
        val crop: Bitmap,
        val ocrCrop: Bitmap,
        val boxVis: Rect,
        val width: Int,
        val height: Int,
        val scaleToScreen: Float,
        val cropOffsetVis: Point,
        val ocrOffsetVis: Point
    )

    private class OcrResult(
        val ks: List<Pair<String, Rect>>,
        val resi: List<Pair<String, Rect>>,
        val labelResi: List<String>,
        val orderIds: Set<String>
    )

    private lateinit var previewView: PreviewView
    private lateinit var scanBox: ScanBoxView
    private lateinit var tvStatus: TextView
    private lateinit var tvKCount: TextView
    private lateinit var tvVersion: TextView
    private lateinit var tvDragHint: TextView
    private lateinit var btnToggleEdit: TextView
    private lateinit var trashDropZone: FrameLayout
    private lateinit var trashBg: View
    private lateinit var btnClear: ImageButton

    private lateinit var undoBanner: LinearLayout
    private lateinit var tvUndoMsg: TextView
    private lateinit var btnUndo: TextView
    private lateinit var undoProgress: View
    private val undoHandler = Handler(Looper.getMainLooper())
    private var lastUndoSnapshot: UndoSnapshot? = null
    private var undoProgressAnimator: ObjectAnimator? = null
    private val hideUndoRunnable = Runnable { hideUndoBanner(immediate = false) }

    private lateinit var scrollKodeChips: ScrollView
    private lateinit var chipGroupKode: ChipGroup
    private lateinit var tvEmptyKode: TextView
    private lateinit var etKode: EditText

    private lateinit var scrollResiRows: ScrollView
    private lateinit var listResiRows: LinearLayout
    private lateinit var tvEmptyResi: TextView
    private lateinit var etResi: EditText
    private lateinit var etOrphan: EditText

    private lateinit var tabResi: TextView
    private lateinit var tabOrphan: TextView
    private var currentTab = 0          // 0 = K & Resi, 1 = K tanpa resi
    private var rawTextMode = false     // false = mode kartu/chip drag & drop, true = mode EditText manual
    private var showDebug = false       // ketuk teks status untuk menampilkan detail pembacaan
    private var isSyncingUi = false
    private var isOverTrash = false

    private lateinit var btnTorch: ImageButton
    private lateinit var zoomViews: List<Pair<TextView, Float>>

    private lateinit var cameraExecutor: ExecutorService
    private var tone: ToneGenerator? = null
    private var camera: Camera? = null
    private var torchOn = false

    private val barcodeScanner by lazy {
        BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                .setBarcodeFormats(
                    Barcode.FORMAT_CODE_128,
                    Barcode.FORMAT_CODE_39,
                    Barcode.FORMAT_CODE_93,
                    Barcode.FORMAT_ITF,
                    Barcode.FORMAT_QR_CODE
                )
                .build()
        )
    }
    private val textRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val zxing = GenericMultipleBarcodeReader(MultiFormatReader())
    private val zxingHints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.CODE_128, BarcodeFormat.CODE_39),
        DecodeHintType.TRY_HARDER to true
    )

    @Volatile
    private var mlKitBarcodeMissStreak = 0
    private var zxingPixelBuffer = IntArray(0)

    @Volatile
    private var busy = false

    @Volatile
    private var lastActivityAt = 0L

    @Volatile
    private var lastAnalyzedAt = 0L

    private var lastAutoFocusAt = 0L
    private var lastManualFocusAt = 0L

    private val saveHandler = Handler(Looper.getMainLooper())
    private val saveRunnable = Runnable { saveNow() }

    private val kVotes = HashMap<String, Int>()
    private val rVotes = HashMap<String, Int>()
    private var lastCommitAt = 0L
    private var lastCommitMsg = ""
    private var lastCommitWarn = false
    private var lastCommitMatched = false
    private var defaultStatusColor = Color.BLACK

    private val addedAt = HashMap<String, Long>()
    private var lastWarnAt = 0L

    private val prefs by lazy { getSharedPreferences("scanresi", Context.MODE_PRIVATE) }
    private val updater by lazy { UpdateManager(this) }

    private var pendingK: String? = null
    private var pendingKAt = 0L
    private var pendingResi: String? = null
    private var pendingResiAt = 0L

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
            else tvStatus.text = "Izin kamera ditolak. Aktifkan di Pengaturan > Aplikasi."
        }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
        scanBox = findViewById(R.id.scanBox)
        tvStatus = findViewById(R.id.tvStatus)
        tvKCount = findViewById(R.id.tvKCount)
        tvVersion = findViewById(R.id.tvVersion)
        tvDragHint = findViewById(R.id.tvDragHint)
        btnToggleEdit = findViewById(R.id.btnToggleEdit)
        trashDropZone = findViewById(R.id.trashDropZone)
        trashBg = findViewById(R.id.trashBg)
        btnClear = findViewById(R.id.btnClear)

        undoBanner = findViewById(R.id.undoBanner)
        tvUndoMsg = findViewById(R.id.tvUndoMsg)
        btnUndo = findViewById(R.id.btnUndo)
        undoProgress = findViewById(R.id.undoProgress)

        scrollKodeChips = findViewById(R.id.scrollKodeChips)
        chipGroupKode = findViewById(R.id.chipGroupKode)
        tvEmptyKode = findViewById(R.id.tvEmptyKode)
        etKode = findViewById(R.id.etKode)

        scrollResiRows = findViewById(R.id.scrollResiRows)
        listResiRows = findViewById(R.id.listResiRows)
        tvEmptyResi = findViewById(R.id.tvEmptyResi)
        etResi = findViewById(R.id.etResi)
        etOrphan = findViewById(R.id.etOrphan)

        tabResi = findViewById(R.id.tabResi)
        tabOrphan = findViewById(R.id.tabOrphan)
        btnTorch = findViewById(R.id.btnTorch)

        chipGroupKode.layoutTransition = LayoutTransition()
        setupTrashDropZone()
        setupUndoBanner()

        etOrphan.keyListener = null
        tvVersion.text = try {
            "v" + packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) {
            ""
        }
        tabResi.setOnClickListener {
            currentTab = 0
            updateCount()
        }
        tabOrphan.setOnClickListener {
            currentTab = 1
            updateCount()
        }
        btnToggleEdit.setOnClickListener {
            rawTextMode = !rawTextMode
            updateModeUi()
        }
        tvStatus.setOnClickListener { showDebug = !showDebug }

        defaultStatusColor = tvStatus.currentTextColor
        restoreSaved()
        val nowInit = SystemClock.elapsedRealtime()
        lastActivityAt = nowInit
        lastAutoFocusAt = nowInit

        val saver = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (isSyncingUi) return
                scheduleSave()
                updateCount()
            }
        }
        etKode.addTextChangedListener(saver)
        etResi.addTextChangedListener(saver)

        findViewById<View>(R.id.btnUpdate).setOnClickListener { updater.check(manual = true) }
        updater.check(manual = false)

        cameraExecutor = Executors.newSingleThreadExecutor()
        tone = try {
            ToneGenerator(AudioManager.STREAM_MUSIC, 100)
        } catch (e: Exception) {
            null
        }

        // Salin clipboard tetap menggunakan format asli (Kode K dipisah koma, K & Resi dipisah baris baru)
        findViewById<ImageButton>(R.id.btnCopyK).setOnClickListener { copy("Kode K", etKode) }
        findViewById<ImageButton>(R.id.btnCopyResi).setOnClickListener {
            if (currentTab == 0) copy("Kode K dan Resi", etResi) else copy("K tanpa resi", etOrphan)
        }
        btnClear.setOnClickListener { confirmClear() }
        btnTorch.setOnClickListener { toggleTorch() }

        zoomViews = listOf(
            findViewById<TextView>(R.id.zoom1) to 1f,
            findViewById<TextView>(R.id.zoom2) to 2f,
            findViewById<TextView>(R.id.zoom3) to 3f
        )
        for ((view, ratio) in zoomViews) {
            view.setOnClickListener { setZoom(ratio) }
        }
        refreshZoomUi(1f)
        updateModeUi()

        previewView.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                val nowTap = SystemClock.elapsedRealtime()
                lastManualFocusAt = nowTap
                lastActivityAt = nowTap
                camera?.let {
                    val point = previewView.meteringPointFactory.createPoint(e.x, e.y)
                    val action = FocusMeteringAction.Builder(
                        point,
                        FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                    )
                        .setAutoCancelDuration(3, TimeUnit.SECONDS)
                        .build()
                    it.cameraControl.startFocusAndMetering(action)
                }
                v.performClick()
            }
            true
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // ---------------------------------------------------------------- Banner Urungkan (Undo)

    private fun setupUndoBanner() {
        undoBanner.background = GradientDrawable().apply {
            cornerRadius = dp(12f)
            setColor(Color.parseColor("#1E293B"))
            setStroke(dpInt(1f), Color.parseColor("#334155"))
        }
        btnUndo.setOnClickListener { performUndo() }
    }

    private fun showUndoBanner(message: String, snapshot: UndoSnapshot) {
        lastUndoSnapshot = snapshot
        undoHandler.removeCallbacks(hideUndoRunnable)
        undoProgressAnimator?.cancel()

        tvUndoMsg.text = message
        undoBanner.animate().cancel()

        if (undoBanner.visibility != View.VISIBLE) {
            undoBanner.alpha = 0f
            undoBanner.translationY = dp(24f)
            undoBanner.visibility = View.VISIBLE
            undoBanner.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(220L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } else {
            undoBanner.alpha = 1f
            undoBanner.translationY = 0f
        }

        undoBanner.post {
            undoProgress.pivotX = 0f
            undoProgress.scaleX = 1f
            undoProgressAnimator = ObjectAnimator.ofFloat(undoProgress, "scaleX", 1f, 0f).apply {
                duration = UNDO_TIMEOUT_MS
                interpolator = LinearInterpolator()
                start()
            }
        }

        undoHandler.postDelayed(hideUndoRunnable, UNDO_TIMEOUT_MS)
    }

    private fun hideUndoBanner(immediate: Boolean) {
        undoHandler.removeCallbacks(hideUndoRunnable)
        undoProgressAnimator?.cancel()
        lastUndoSnapshot = null

        if (undoBanner.visibility != View.VISIBLE) return
        if (immediate) {
            undoBanner.visibility = View.GONE
            return
        }
        undoBanner.animate()
            .alpha(0f)
            .translationY(dp(20f))
            .setDuration(180L)
            .withEndAction {
                undoBanner.visibility = View.GONE
            }
            .start()
    }

    private fun performUndo() {
        val snapshot = lastUndoSnapshot ?: return
        val now = SystemClock.elapsedRealtime()

        isSyncingUi = true
        etKode.setText(snapshot.kodeText)
        etResi.setText(snapshot.resiText)
        isSyncingUi = false

        for (token in snapshot.restoredTokens) {
            if (token.isNotEmpty()) {
                addedAt[token] = now
            }
        }

        saveNow()
        updateCount()
        vibrate(35L)
        try {
            tone?.startTone(ToneGenerator.TONE_PROP_ACK, 110)
        } catch (_: Exception) {
        }
        flash("↩ Dikembalikan: ${snapshot.label}", warn = false, matched = true)
        hideUndoBanner(immediate = false)
    }

    // ---------------------------------------------------------------- Drag & Drop ke Sampah

    private fun setupTrashDropZone() {
        val idleBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#FEE2E2"))
            setStroke(dpInt(1.5f), Color.parseColor("#FCA5A5"))
        }
        trashBg.background = idleBg

        val dragListener = View.OnDragListener { _, event ->
            val item = event.localState as? DragItem
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> {
                    isOverTrash = false
                    tvDragHint.text = "Geser ke sampah →"
                    tvDragHint.setTextColor(Color.parseColor("#DC2626"))
                    (trashBg.background as? GradientDrawable)?.apply {
                        setColor(Color.parseColor("#FEE2E2"))
                        setStroke(dpInt(1.5f), Color.parseColor("#FCA5A5"))
                    }
                    trashBg.animate().alpha(1f).scaleX(1.12f).scaleY(1.12f).setDuration(160).start()
                    btnClear.setColorFilter(Color.parseColor("#DC2626"))
                    btnClear.animate().scaleX(1.12f).scaleY(1.12f).setDuration(160).start()
                    true
                }

                DragEvent.ACTION_DRAG_ENTERED -> {
                    isOverTrash = true
                    tvDragHint.text = "Lepas untuk hapus!"
                    vibrate(25L)
                    (trashBg.background as? GradientDrawable)?.apply {
                        setColor(Color.parseColor("#DC2626"))
                        setStroke(dpInt(2f), Color.parseColor("#991B1B"))
                    }
                    btnClear.setColorFilter(Color.WHITE)
                    trashBg.animate()
                        .scaleX(1.38f).scaleY(1.38f)
                        .setInterpolator(OvershootInterpolator(2.2f))
                        .setDuration(160)
                        .start()
                    btnClear.animate()
                        .scaleX(1.32f).scaleY(1.32f)
                        .setInterpolator(OvershootInterpolator(2.2f))
                        .setDuration(160)
                        .start()
                    ObjectAnimator.ofFloat(btnClear, "rotation", 0f, -14f, 14f, -8f, 8f, 0f)
                        .setDuration(300)
                        .start()
                    true
                }

                DragEvent.ACTION_DRAG_EXITED -> {
                    isOverTrash = false
                    tvDragHint.text = "Geser ke sampah →"
                    (trashBg.background as? GradientDrawable)?.apply {
                        setColor(Color.parseColor("#FEE2E2"))
                        setStroke(dpInt(1.5f), Color.parseColor("#FCA5A5"))
                    }
                    btnClear.setColorFilter(Color.parseColor("#DC2626"))
                    trashBg.animate().scaleX(1.12f).scaleY(1.12f).setDuration(140).start()
                    btnClear.animate().scaleX(1.12f).scaleY(1.12f).setDuration(140).start()
                    true
                }

                DragEvent.ACTION_DROP -> {
                    if (item != null) {
                        vibrate(65L)
                        try {
                            tone?.startTone(ToneGenerator.TONE_PROP_PROMPT, 90)
                        } catch (_: Exception) {
                        }
                        // Animasi "menelan" item saat dilepas ke tong sampah
                        trashBg.animate().scaleX(1.5f).scaleY(1.5f).setDuration(110).withEndAction {
                            trashBg.animate().alpha(0f).scaleX(0.8f).scaleY(0.8f).setDuration(160).start()
                        }.start()
                        btnClear.animate().scaleX(0.78f).scaleY(0.78f).setDuration(100).withEndAction {
                            btnClear.animate().scaleX(1.0f).scaleY(1.0f).setDuration(150).start()
                        }.start()

                        deleteSingleItem(item)
                        true
                    } else {
                        false
                    }
                }

                DragEvent.ACTION_DRAG_ENDED -> {
                    isOverTrash = false
                    tvDragHint.text = "Tahan item → sampah"
                    tvDragHint.setTextColor(ContextCompat.getColor(this, R.color.text_sub))
                    btnClear.setColorFilter(Color.parseColor("#DC2626"))
                    btnClear.rotation = 0f
                    if (!event.result) {
                        trashBg.animate().alpha(0f).scaleX(0.8f).scaleY(0.8f).setDuration(160).start()
                        btnClear.animate().scaleX(1.0f).scaleY(1.0f).setDuration(160).start()
                        item?.sourceView?.animate()
                            ?.alpha(1f)
                            ?.scaleX(1f)
                            ?.scaleY(1f)
                            ?.setDuration(180)
                            ?.start()
                    }
                    true
                }

                else -> true
            }
        }

        trashDropZone.setOnDragListener(dragListener)
        btnClear.setOnDragListener(dragListener)
    }

    private fun deleteSingleItem(item: DragItem) {
        val prevKodeText = etKode.text.toString()
        val prevResiText = etResi.text.toString()

        when (item.type) {
            DragType.KODE_K -> {
                val targetK = item.value.trim()
                val removedTokens = ArrayList<String>().apply { add(targetK) }
                val ks = parseKodeList().filterNot { it.equals(targetK, ignoreCase = true) }
                // Hapus juga pasangan di K & Resi jika mengandung Kode K yang salah ini
                val lines = parseResiLines().filterNot { line ->
                    val kPart = line.substringBefore(':').trim()
                    val match = kPart.equals(targetK, ignoreCase = true)
                    if (match) {
                        val rPart = line.substringAfter(':', "").trim()
                        if (rPart.isNotEmpty()) {
                            removedTokens.add(rPart)
                            addedAt.remove(rPart)
                            rVotes.remove(rPart)
                        }
                    }
                    match
                }

                addedAt.remove(targetK)
                kVotes.remove(targetK)
                if (pendingK.equals(targetK, ignoreCase = true)) pendingK = null

                isSyncingUi = true
                etKode.setText(ks.joinToString(", "))
                etResi.setText(lines.joinToString("\n"))
                isSyncingUi = false

                saveNow()
                updateCount()
                flash("🗑 Kode K $targetK dihapus", warn = false, matched = false)
                showUndoBanner(
                    "Dihapus: $targetK",
                    UndoSnapshot(targetK, prevKodeText, prevResiText, removedTokens)
                )
            }

            DragType.PAIR_LINE -> {
                val targetLine = item.value.trim()
                val lines = parseResiLines().filterNot { it == targetLine }
                val kPart = targetLine.substringBefore(':').trim()
                val rPart = targetLine.substringAfter(':', "").trim()
                val removedTokens = listOf(kPart, rPart).filter { it.isNotEmpty() }

                // Hapus juga Kode K terkait agar tidak tertinggal sebagai "K tanpa resi"
                val ks = if (kPart.isNotEmpty()) {
                    parseKodeList().filterNot { it.equals(kPart, ignoreCase = true) }
                } else {
                    parseKodeList()
                }

                if (kPart.isNotEmpty()) {
                    addedAt.remove(kPart)
                    kVotes.remove(kPart)
                    if (pendingK.equals(kPart, ignoreCase = true)) pendingK = null
                }
                if (rPart.isNotEmpty()) {
                    addedAt.remove(rPart)
                    rVotes.remove(rPart)
                    if (pendingResi.equals(rPart, ignoreCase = true)) pendingResi = null
                }

                isSyncingUi = true
                etKode.setText(ks.joinToString(", "))
                etResi.setText(lines.joinToString("\n"))
                isSyncingUi = false

                saveNow()
                updateCount()
                flash("🗑 Dihapus: $targetLine", warn = false, matched = false)
                showUndoBanner(
                    "Dihapus: $targetLine",
                    UndoSnapshot(targetLine, prevKodeText, prevResiText, removedTokens)
                )
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragBehavior(targetView: View, type: DragType, value: String) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val handler = Handler(Looper.getMainLooper())
        var downX = 0f
        var downY = 0f
        var dragTriggered = false

        val startDragRunnable = Runnable {
            dragTriggered = true
            vibrate(30L)
            targetView.animate().alpha(0.32f).scaleX(0.92f).scaleY(0.92f).setDuration(120).start()
            val dragData = ClipData.newPlainText(type.name, value)
            val shadow = ElevatedDragShadowBuilder(targetView)
            val payload = DragItem(type, value, targetView)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                targetView.startDragAndDrop(dragData, shadow, payload, 0)
            } else {
                @Suppress("DEPRECATION")
                targetView.startDrag(dragData, shadow, payload, 0)
            }
        }

        targetView.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    dragTriggered = false
                    handler.postDelayed(startDragRunnable, 210L)
                    false
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!dragTriggered && (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop)) {
                        handler.removeCallbacks(startDragRunnable)
                    }
                    false
                }

                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(startDragRunnable)
                    if (!dragTriggered) {
                        v.performClick()
                    }
                    false
                }

                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(startDragRunnable)
                    false
                }

                else -> false
            }
        }

        targetView.setOnClickListener {
            Toast.makeText(this, "Tahan & geser ke ikon sampah untuk menghapus", Toast.LENGTH_SHORT).show()
        }
    }

    /** Bayangan kartu melayang saat item ditarik ke tombol sampah */
    private class ElevatedDragShadowBuilder(view: View) : View.DragShadowBuilder(view) {
        private val scale = 1.08f
        private val pad = 12

        override fun onProvideShadowMetrics(outShadowSize: Point, outShadowTouchPoint: Point) {
            val w = (view.width * scale).toInt() + pad * 2
            val h = (view.height * scale).toInt() + pad * 2
            outShadowSize.set(w.coerceAtLeast(1), h.coerceAtLeast(1))
            outShadowTouchPoint.set(w / 2, h / 2)
        }

        override fun onDrawShadow(canvas: Canvas) {
            canvas.save()
            canvas.translate(pad.toFloat(), pad.toFloat())
            canvas.scale(scale, scale)
            view.draw(canvas)

            // Bingkai aksen merah tipis menandakan mode hapus
            val border = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 3f
                color = Color.parseColor("#DC2626")
            }
            val r = view.height * 0.25f
            canvas.drawRoundRect(0f, 0f, view.width.toFloat(), view.height.toFloat(), r, r, border)
            canvas.restore()
        }
    }

    private fun updateModeUi() {
        if (rawTextMode) {
            btnToggleEdit.text = "Kartu"
            btnToggleEdit.setBackgroundResource(R.drawable.bg_chip_on)
            btnToggleEdit.setTextColor(Color.WHITE)

            scrollKodeChips.visibility = View.GONE
            tvEmptyKode.visibility = View.GONE
            etKode.visibility = View.VISIBLE
        } else {
            btnToggleEdit.text = "Teks"
            btnToggleEdit.setBackgroundResource(R.drawable.bg_chip_off)
            btnToggleEdit.setTextColor(ContextCompat.getColor(this, R.color.text_sub))

            etKode.visibility = View.GONE
            scrollKodeChips.visibility = View.VISIBLE
        }
        updateCount()
    }

    private fun parseKodeList(): List<String> =
        etKode.text.toString().split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }

    private fun parseResiLines(): List<String> =
        etResi.text.toString().split('\n').map { it.trim() }.filter { it.isNotEmpty() }

    private fun rebuildVisualLists(ks: List<String>, lines: List<String>) {
        // 1. Bangun ulang chip Kode K
        chipGroupKode.removeAllViews()
        for (k in ks) {
            val chipBg = GradientDrawable().apply {
                cornerRadius = dp(8f)
                setColor(Color.parseColor("#FEF3C7"))
                setStroke(dpInt(1f), Color.parseColor("#F59E0B"))
            }
            val chipView = TextView(this).apply {
                text = "⋮⋮ $k"
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(Color.parseColor("#92400E"))
                setTypeface(typeface, Typeface.BOLD)
                background = chipBg
                setPadding(dpInt(9f), dpInt(5f), dpInt(11f), dpInt(5f))
                isClickable = true
                isFocusable = true
            }
            attachDragBehavior(chipView, DragType.KODE_K, k)
            chipGroupKode.addView(chipView)
        }
        tvEmptyKode.visibility = if (!rawTextMode && ks.isEmpty()) View.VISIBLE else View.GONE

        // 2. Bangun ulang baris K & Resi
        listResiRows.removeAllViews()
        for (line in lines) {
            val rowBg = GradientDrawable().apply {
                cornerRadius = dp(8f)
                setColor(Color.parseColor("#F8FAFC"))
                setStroke(dpInt(1f), Color.parseColor("#E2E8F0"))
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rowBg
                setPadding(dpInt(8f), dpInt(6f), dpInt(10f), dpInt(6f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dpInt(5f)
                }
                isClickable = true
                isFocusable = true
            }

            val grip = TextView(this).apply {
                text = "⋮⋮"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, 0, dpInt(6f), 0)
            }
            row.addView(grip)

            if (line.contains(':')) {
                val kPart = line.substringBefore(':').trim()
                val rPart = line.substringAfter(':').trim()

                val kBadgeBg = GradientDrawable().apply {
                    cornerRadius = dp(5f)
                    setColor(Color.parseColor("#E0F2FE"))
                }
                val kBadge = TextView(this).apply {
                    text = kPart
                    typeface = Typeface.MONOSPACE
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setTextColor(Color.parseColor("#0369A1"))
                    setTypeface(typeface, Typeface.BOLD)
                    background = kBadgeBg
                    setPadding(dpInt(7f), dpInt(2f), dpInt(7f), dpInt(2f))
                }

                val sep = TextView(this).apply {
                    text = " : "
                    typeface = Typeface.MONOSPACE
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(Color.parseColor("#64748B"))
                }

                val rText = TextView(this).apply {
                    text = rPart
                    typeface = Typeface.MONOSPACE
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
                    setTypeface(typeface, Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                row.addView(kBadge)
                row.addView(sep)
                row.addView(rText)
            } else {
                val plain = TextView(this).apply {
                    text = line
                    typeface = Typeface.MONOSPACE
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                row.addView(plain)
            }

            attachDragBehavior(row, DragType.PAIR_LINE, line)
            listResiRows.addView(row)
        }

        val showCards = currentTab == 0 && !rawTextMode
        tvEmptyResi.visibility = if (showCards && lines.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
    private fun dpInt(v: Float): Int = (v * resources.displayMetrics.density).roundToInt()

    // ---------------------------------------------------------------- kamera

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val aspect = AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY

            val previewSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(aspect)
                .build()
            val preview = Preview.Builder()
                .setResolutionSelector(previewSelector)
                .build()
                .also { it.setSurfaceProvider(previewView.surfaceProvider) }

            val analysisSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(aspect)
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1920, 1080),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .build()
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(analysisSelector)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(cameraExecutor, LabelAnalyzer())

            provider.unbindAll()
            camera = provider.bindToLifecycle(
                this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis
            )
            torchOn = false
            btnTorch.setImageResource(R.drawable.ic_flash_off)
            refreshZoomUi(1f)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun toggleTorch() {
        val cam = camera ?: return
        if (!cam.cameraInfo.hasFlashUnit()) {
            Toast.makeText(this, "Perangkat ini tidak punya lampu", Toast.LENGTH_SHORT).show()
            return
        }
        torchOn = !torchOn
        cam.cameraControl.enableTorch(torchOn)
        btnTorch.setImageResource(if (torchOn) R.drawable.ic_flash_on else R.drawable.ic_flash_off)
    }

    private fun setZoom(ratio: Float) {
        val cam = camera ?: return
        val zs = cam.cameraInfo.zoomState.value
        val target = if (zs != null) ratio.coerceIn(zs.minZoomRatio, zs.maxZoomRatio) else ratio
        cam.cameraControl.setZoomRatio(target)
        refreshZoomUi(ratio)
    }

    private fun refreshZoomUi(selected: Float) {
        for ((view, ratio) in zoomViews) {
            val on = ratio == selected
            view.setBackgroundResource(if (on) R.drawable.bg_zoom_on else R.drawable.bg_zoom_off)
            view.setTextColor(if (on) Color.BLACK else Color.WHITE)
        }
    }

    // ---------------------------------------------------------------- analisis frame

    private inner class FrameJob(
        val frame: Frame,
        zxingRaws: List<String>,
        val widths: MutableMap<String, Int>
    ) {
        var allRaws: List<String> = zxingRaws
        var codeRaws: List<String> = zxingRaws
        var mlKitFoundBarcode = false
        val barcodeBoxes = HashMap<String, Rect>()
        var ocr = OcrResult(emptyList(), emptyList(), emptyList(), emptySet())
        var error: String? = null
        private var pending = 2

        fun step() {
            pending--
            if (pending == 0) {
                try {
                    handleFrame(this)
                } finally {
                    busy = false
                }
            }
        }
    }

    private inner class LabelAnalyzer : ImageAnalysis.Analyzer {
        override fun analyze(proxy: ImageProxy) {
            if (busy) {
                proxy.close()
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastActivityAt > IDLE_THRESHOLD_MS && now - lastAnalyzedAt < IDLE_FRAME_INTERVAL_MS) {
                proxy.close()
                return
            }
            val vw = previewView.width
            val vh = previewView.height
            val box = scanBox.box
            if (vw == 0 || vh == 0 || box.width() <= 0f) {
                proxy.close()
                return
            }
            lastAnalyzedAt = now
            busy = true

            val frame: Frame? = try {
                buildFrame(proxy, vw, vh, box)
            } catch (e: Exception) {
                null
            } finally {
                proxy.close()
            }
            if (frame == null) {
                busy = false
                runOnUiThread { tvStatus.text = "⚠ gagal memproses gambar kamera" }
                return
            }

            try {
                val widths = HashMap<String, Int>()
                val zxingFallbackRaws = if (mlKitBarcodeMissStreak >= ZXING_FALLBACK_MISS_THRESHOLD) {
                    decodeZxing(frame.crop, widths)
                } else {
                    emptyList()
                }
                val job = FrameJob(frame, zxingFallbackRaws, widths)

                barcodeScanner.process(InputImage.fromBitmap(frame.crop, 0))
                    .addOnSuccessListener { barcodes ->
                        val all = barcodes.mapNotNull { it.rawValue?.trim() }
                            .filter { it.isNotEmpty() }
                        val nonQr = barcodes.filter { it.format != Barcode.FORMAT_QR_CODE }
                            .mapNotNull { it.rawValue?.trim() }
                            .filter { it.isNotEmpty() }
                        if (all.isNotEmpty()) {
                            job.mlKitFoundBarcode = true
                        }
                        for (b in barcodes) {
                            val v = b.rawValue?.trim() ?: continue
                            val bb = b.boundingBox ?: continue
                            val w = bb.width()
                            if (w > (job.widths[v] ?: 0)) {
                                job.widths[v] = w
                                job.barcodeBoxes[v] = bb
                            }
                        }
                        job.allRaws = (job.allRaws + all).distinct()
                        job.codeRaws = (job.codeRaws + nonQr).distinct()
                    }
                    .addOnFailureListener { job.error = "barcode: ${it.message}" }
                    .addOnCompleteListener { job.step() }

                textRecognizer.process(InputImage.fromBitmap(frame.ocrCrop, 0))
                    .addOnSuccessListener { job.ocr = readText(it, frame.ocrOffsetVis) }
                    .addOnFailureListener { job.error = "OCR: ${it.message}" }
                    .addOnCompleteListener { job.step() }
            } catch (e: Exception) {
                busy = false
            }
        }
    }

    private fun buildFrame(proxy: ImageProxy, vw: Int, vh: Int, box: RectF): Frame {
        val raw = proxy.toBitmap()
        val rotation = proxy.imageInfo.rotationDegrees
        val upright = if (rotation == 0) {
            raw
        } else {
            val m = Matrix()
            m.postRotate(rotation.toFloat())
            val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
            if (rotated !== raw) raw.recycle()
            rotated
        }
        val iw = upright.width
        val ih = upright.height

        val s = max(vw.toFloat() / iw, vh.toFloat() / ih)
        val visW = min(iw, (vw / s).roundToInt()).coerceAtLeast(1)
        val visH = min(ih, (vh / s).roundToInt()).coerceAtLeast(1)
        val visL = (iw - visW) / 2
        val visT = (ih - visH) / 2
        val vis = Bitmap.createBitmap(upright, visL, visT, visW, visH)
        if (vis !== upright) upright.recycle()

        val padX = box.width() * (CROP_INFLATE - 1f) / 2f
        val padY = box.height() * (CROP_INFLATE - 1f) / 2f
        val l = ((box.left - padX) / s).toInt().coerceIn(0, visW - 1)
        val t = ((box.top - padY) / s).toInt().coerceIn(0, visH - 1)
        val r = ((box.right + padX) / s).toInt().coerceIn(l + 1, visW)
        val b = ((box.bottom + padY) / s).toInt().coerceIn(t + 1, visH)
        val crop = Bitmap.createBitmap(vis, l, t, r - l, b - t)

        val boxVis = Rect(
            (box.left / s).toInt().coerceIn(0, visW),
            (box.top / s).toInt().coerceIn(0, visH),
            (box.right / s).toInt().coerceIn(0, visW),
            (box.bottom / s).toInt().coerceIn(0, visH)
        )

        // Pangkas zona OCR di sekitar kotak bidik (tetap resolusi penuh 1080p, margin luas untuk Kode K & No. Resi)
        val ocrPadX = (boxVis.width() * 0.35f).toInt()
        val ocrPadTop = (boxVis.height() * 1.15f).toInt()
        val ocrPadBottom = (boxVis.height() * 1.35f).toInt()
        val ol = (boxVis.left - ocrPadX).coerceIn(0, visW - 1)
        val ot = (boxVis.top - ocrPadTop).coerceIn(0, visH - 1)
        val orr = (boxVis.right + ocrPadX).coerceIn(ol + 1, visW)
        val ob = (boxVis.bottom + ocrPadBottom).coerceIn(ot + 1, visH)
        val ocrCrop = Bitmap.createBitmap(vis, ol, ot, orr - ol, ob - ot)

        if (vis !== crop && vis !== ocrCrop) {
            vis.recycle()
        }
        return Frame(crop, ocrCrop, boxVis, iw, ih, s, Point(l, t), Point(ol, ot))
    }

    private fun decodeZxing(bmp: Bitmap, widths: MutableMap<String, Int>): List<String> {
        return try {
            val w = bmp.width
            val h = bmp.height
            val needed = w * h
            if (zxingPixelBuffer.size < needed) {
                zxingPixelBuffer = IntArray(needed)
            }
            bmp.getPixels(zxingPixelBuffer, 0, w, 0, 0, w, h)
            val source = RGBLuminanceSource(w, h, zxingPixelBuffer)
            zxing.decodeMultiple(BinaryBitmap(HybridBinarizer(source)), zxingHints)
                .mapNotNull { res ->
                    val v = res.text?.trim()
                    if (v.isNullOrEmpty()) return@mapNotNull null
                    val xs = res.resultPoints?.map { it.x } ?: emptyList()
                    if (xs.isNotEmpty()) {
                        val bw = (xs.max() - xs.min()).toInt()
                        if (bw > (widths[v] ?: 0)) widths[v] = bw
                    }
                    v
                }
                .distinct()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun fixDigits(s: String): String = s.map {
        when (it) {
            'O', 'o' -> '0'
            'I', 'l', 'L', 'i', '|', '!' -> '1'
            'Z' -> '2'
            'S', 's' -> '5'
            'B' -> '8'
            else -> it
        }
    }.joinToString("")

    private fun isOrderNumber(rawCode: String, detectedOrderIds: Set<String> = emptySet()): Boolean {
        val code = rawCode.trim().uppercase()
        if (code.isEmpty()) return false
        if (code in detectedOrderIds) return true
        // Format No. Pesanan Shopee: YYMMDD + 8 karakter alfanumerik (wajib ada huruf agar tidak bentrok resi angka murni)
        if (SHOPEE_ORDER_REGEX.matches(code) && code.any { it.isLetter() }) return true
        return false
    }

    private fun readText(text: Text, offset: Point): OcrResult {
        val ks = ArrayList<Pair<String, Rect>>()
        val resi = ArrayList<Pair<String, Rect>>()
        val labels = ArrayList<String>()
        val orders = HashSet<String>()

        for (block in text.textBlocks) {
            // Cek juga teks satu blok utuh (antisipasi "No.Pesanan:" atau "No. Resi:" terpisah baris)
            for (m in ORDER_LABEL_REGEX.findAll(block.text)) {
                val v = m.groupValues[1].trim().uppercase()
                if (v.length >= 8) orders.add(v)
            }
            for (m in RESI_LABEL_REGEX.findAll(block.text)) {
                val v = m.groupValues[1].trim().uppercase()
                if (v.count { it.isDigit() } >= GENERIC_MIN_DIGITS && !isOrderNumber(v, orders)) {
                    labels.add(v)
                }
            }

            for (line in block.lines) {
                val rawBox = line.boundingBox ?: continue
                val box = Rect(rawBox).apply { offset(offset.x, offset.y) }

                for (m in ORDER_LABEL_REGEX.findAll(line.text)) {
                    val v = m.groupValues[1].trim().uppercase()
                    if (v.length >= 8) orders.add(v)
                }
                for (m in K_REGEX.findAll(line.text)) {
                    val prefix = m.groupValues[1]
                    val raw = if (prefix.isNotEmpty()) m.groupValues[2] else m.groupValues[3]
                    if (raw.count { it.isDigit() } < raw.length - 2) continue
                    val fixedDigits = fixDigits(raw)
                    val expectedMinLen = if (prefix.isNotEmpty()) 5 else K_DIGITS_NO_PREFIX
                    if (fixedDigits.length in expectedMinLen..6 && fixedDigits.all { it.isDigit() }) {
                        ks.add("K" + prefix + fixedDigits to box)
                    }
                }
                for (m in RESI_LABEL_REGEX.findAll(line.text)) {
                    val v = m.groupValues[1].trim().uppercase()
                    if (v.count { it.isDigit() } >= GENERIC_MIN_DIGITS && !isOrderNumber(v, orders)) {
                        labels.add(v)
                    }
                }
                for (m in RESI_OCR_REGEX.findAll(line.text)) {
                    val raw = m.groupValues[2]
                    if (raw.count { it.isDigit() } < 7) continue
                    val candidate = m.groupValues[1] + fixDigits(raw)
                    if (!isOrderNumber(candidate, orders)) {
                        resi.add(candidate to box)
                    }
                }
            }
        }
        return OcrResult(ks, resi, labels.filterNot { isOrderNumber(it, orders) }.distinct(), orders)
    }

    private fun handleFrame(job: FrameJob) {
        val now = SystemClock.elapsedRealtime()
        val box = job.frame.boxVis
        val s = job.frame.scaleToScreen

        if (job.mlKitFoundBarcode) {
            mlKitBarcodeMissStreak = 0
        } else {
            mlKitBarcodeMissStreak = (mlKitBarcodeMissStreak + 1).coerceAtMost(10)
        }

        val hasSignal = job.allRaws.isNotEmpty() ||
            job.ocr.ks.isNotEmpty() ||
            job.ocr.resi.isNotEmpty() ||
            job.ocr.labelResi.isNotEmpty()
        if (hasSignal) {
            lastActivityAt = now
        } else if (now - lastAutoFocusAt >= AUTO_FOCUS_INTERVAL_MS &&
            now - lastManualFocusAt >= MANUAL_FOCUS_HOLD_MS
        ) {
            lastAutoFocusAt = now
            focusOnScanBoxCenter()
        }

        val bestKPair = job.ocr.ks.minByOrNull { distance(it.second, box) }
        val k = bestKPair?.first
        if (k != null) {
            val n = (kVotes[k] ?: 0) + 1
            kVotes[k] = n
            if (n >= K_VOTES) addK(k)
        }

        val orderIds = job.ocr.orderIds
        val validAllRaws = job.allRaws.filterNot { isOrderNumber(it, orderIds) }
        val validCodeRaws = job.codeRaws.filterNot { isOrderNumber(it, orderIds) }

        val jResi = validAllRaws.mapNotNull { RESI_REGEX.find(it.uppercase())?.value }.distinct()
        val genericAll = if (jResi.isNotEmpty()) emptyList() else validCodeRaws
            .filter { GENERIC_REGEX.matches(it) && it.count { c -> c.isDigit() } >= GENERIC_MIN_DIGITS }
            .distinct()
        val generic = if (genericAll.size <= 1) genericAll else listOf(
            genericAll.firstOrNull { it.uppercase() in job.ocr.labelResi }
                ?: genericAll.maxByOrNull { job.widths[it] ?: 0 }!!
        )

        val shownResi: List<String>
        var viaOcr = false
        if (jResi.isNotEmpty()) {
            shownResi = jResi
            for (r in jResi) addResi(r)
        } else if (generic.isNotEmpty()) {
            shownResi = generic
            for (g in generic) {
                val n = (rVotes[g] ?: 0) + 1
                rVotes[g] = n
                if (n >= GENERIC_VOTES) addResi(g)
            }
        } else {
            val area = Rect(box)
            area.inset(-box.width() / 10, -box.height() / 2)
            val weak = job.ocr.resi
                .filter { Rect.intersects(it.second, area) }
                .map { it.first }
                .plus(job.ocr.labelResi)
                .filterNot { isOrderNumber(it, orderIds) }
                .distinct()
            for (r in weak) {
                val n = (rVotes[r] ?: 0) + 1
                rVotes[r] = n
                if (n >= WEAK_VOTES) addResi(r)
            }
            shownResi = weak
            viaOcr = true
        }

        val kScreenRect = bestKPair?.second?.let { r ->
            RectF(r.left * s, r.top * s, r.right * s, r.bottom * s)
        }

        val validBarcodeBoxes = job.barcodeBoxes.filterKeys { !isOrderNumber(it, orderIds) }
        val trackedResiCode = shownResi.firstOrNull()
            ?: validBarcodeBoxes.maxByOrNull { it.value.width() }?.key
        val rawBarcodeBox = trackedResiCode?.let { code ->
            validBarcodeBoxes[code]
                ?: validBarcodeBoxes.entries.firstOrNull { it.key.contains(code, ignoreCase = true) }?.value
        } ?: validBarcodeBoxes.values.maxByOrNull { it.width() }

        val resiScreenRect = rawBarcodeBox?.let { bb ->
            val ox = job.frame.cropOffsetVis.x
            val oy = job.frame.cropOffsetVis.y
            RectF(
                (ox + bb.left) * s,
                (oy + bb.top) * s,
                (ox + bb.right) * s,
                (oy + bb.bottom) * s
            )
        }
        scanBox.updateTargets(kScreenRect, k, resiScreenRect, trackedResiCode)

        val activePendingK = pendingK?.takeIf { now - pendingKAt < PAIR_WINDOW_MS }
        val activePendingR = pendingResi?.takeIf { now - pendingResiAt < PAIR_WINDOW_MS }

        when {
            now - lastCommitAt < 1200L && lastCommitWarn -> {
                scanBox.setScanState(ScanBoxView.ScanState.DUPLICATE, lastCommitMsg.uppercase())
            }
            now - lastCommitAt < 1200L && lastCommitMatched -> {
                scanBox.setScanState(ScanBoxView.ScanState.MATCHED, lastCommitMsg.uppercase())
            }
            activePendingK != null -> {
                val remain = 1f - (now - pendingKAt).toFloat() / PAIR_WINDOW_MS
                scanBox.setScanState(
                    ScanBoxView.ScanState.K_READY,
                    "K: $activePendingK • SCAN RESI",
                    remain
                )
            }
            activePendingR != null -> {
                val remain = 1f - (now - pendingResiAt).toFloat() / PAIR_WINDOW_MS
                scanBox.setScanState(
                    ScanBoxView.ScanState.RESI_READY,
                    "RESI SIAP • SCAN KODE K",
                    remain
                )
            }
            else -> {
                scanBox.setScanState(ScanBoxView.ScanState.IDLE, "ARAHKAN KE KODE K & RESI")
            }
        }

        val live = "Resi: " + shownResi.joinToString().ifEmpty { "-" } +
            (if (viaOcr && shownResi.isNotEmpty()) " (OCR)" else "") +
            "  |  K: " + (k ?: "-") +
            (if (activePendingK != null) "  (K siap, tunggu resi)"
            else if (activePendingR != null) "  (resi siap, tunggu K)"
            else "")
        val line1 = if (now - lastCommitAt < 1200) lastCommitMsg else live
        val seen = job.allRaws.joinToString().ifEmpty { "-" }.take(60)
        val line2 = "Barcode terbaca: $seen  ·  ${job.frame.width}x${job.frame.height}"
        tvStatus.text = line1 + (if (showDebug) "\n" + line2 else "") +
            (job.error?.let { "\n⚠ $it" } ?: "")
        tvStatus.setTextColor(
            if (now - lastCommitAt < 1200 && lastCommitWarn) Color.RED else defaultStatusColor
        )
    }

    private fun distance(a: Rect, b: Rect): Double {
        val dx = (a.centerX() - b.centerX()).toDouble()
        val dy = (a.centerY() - b.centerY()).toDouble()
        return sqrt(dx * dx + dy * dy)
    }

    // ---------------------------------------------------------------- hasil scan + bunyi + getar

    private fun flash(msg: String, warn: Boolean = false, matched: Boolean = false) {
        lastCommitAt = SystemClock.elapsedRealtime()
        lastCommitMsg = msg
        lastCommitWarn = warn
        lastCommitMatched = matched
    }

    private fun focusOnScanBoxCenter() {
        val cam = camera ?: return
        val box = scanBox.box
        if (box.width() <= 0f || box.height() <= 0f) return
        try {
            val point = previewView.meteringPointFactory.createPoint(box.centerX(), box.centerY())
            val action = FocusMeteringAction.Builder(
                point,
                FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
            )
                .setAutoCancelDuration(3, TimeUnit.SECONDS)
                .build()
            cam.cameraControl.startFocusAndMetering(action)
        } catch (_: Exception) {
        }
    }

    private fun scheduleSave() {
        saveHandler.removeCallbacks(saveRunnable)
        saveHandler.postDelayed(saveRunnable, SAVE_DEBOUNCE_MS)
    }

    private fun saveNow() {
        saveHandler.removeCallbacks(saveRunnable)
        prefs.edit()
            .putString("k", etKode.text.toString())
            .putString("resi", etResi.text.toString())
            .apply()
    }

    private fun restoreSaved() {
        isSyncingUi = true
        etKode.setText(prefs.getString("k", ""))
        etResi.setText(prefs.getString("resi", ""))
        isSyncingUi = false
        updateCount()
    }

    private fun warnDuplicate(value: String, what: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - (addedAt[value] ?: 0L) < 3000L) return
        flash("⚠ $what sudah ada: $value", warn = true, matched = false)
        if (now - lastWarnAt > 2500L) {
            lastWarnAt = now
            try {
                tone?.startTone(ToneGenerator.TONE_PROP_NACK, 300)
            } catch (e: Exception) {
            }
            vibratePattern(longArrayOf(0, 120, 90, 120))
        }
    }

    @Suppress("DEPRECATION")
    private fun vibratePattern(pattern: LongArray) {
        try {
            val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= 31) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager)
                    .defaultVibrator
            } else {
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (!vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                vibrator.vibrate(pattern, -1)
            }
        } catch (e: Exception) {
        }
    }

    private fun addResi(resi: String) {
        if (etResi.text.toString().contains(resi)) {
            warnDuplicate(resi, "Resi")
            return
        }
        pendingResi = resi
        pendingResiAt = SystemClock.elapsedRealtime()
        tryPair()
    }

    private fun addK(k: String) {
        if (etResi.text.toString().contains(k)) {
            warnDuplicate(k, "Kode K")
            return
        }
        if (!etKode.text.toString().contains(k)) {
            addedAt[k] = SystemClock.elapsedRealtime()
            append(etKode, k)
            updateCount()
            flash("✔ K $k", warn = false, matched = false)
            notifyScan(isResi = false)
        }
        pendingK = k
        pendingKAt = SystemClock.elapsedRealtime()
        tryPair()
    }

    private fun tryPair() {
        val now = SystemClock.elapsedRealtime()
        val k = pendingK?.takeIf { now - pendingKAt < PAIR_WINDOW_MS } ?: return
        val r = pendingResi?.takeIf { now - pendingResiAt < PAIR_WINDOW_MS } ?: return
        val line = OUTPUT_FORMAT.replace("{K}", k).replace("{RESI}", r)
        append(etResi, line, "\n")
        addedAt[k] = now
        addedAt[r] = now
        pendingK = null
        pendingResi = null
        updateCount()
        flash("✔ $k : $r", warn = false, matched = true)
        notifyScan(isResi = true)
    }

    private fun notifyScan(isResi: Boolean) {
        try {
            tone?.startTone(
                if (isResi) ToneGenerator.TONE_PROP_BEEP else ToneGenerator.TONE_PROP_PROMPT,
                if (isResi) 200 else 120
            )
        } catch (e: Exception) {
        }
        vibrate(if (isResi) 150L else 70L)
    }

    @Suppress("DEPRECATION")
    private fun vibrate(ms: Long) {
        try {
            val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= 31) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager)
                    .defaultVibrator
            } else {
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (!vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(
                    VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                vibrator.vibrate(ms)
            }
        } catch (e: Exception) {
        }
    }

    private fun append(et: EditText, value: String, sep: String = ", ") {
        isSyncingUi = true
        val cur = et.text.toString().trim().trimEnd(',').trim()
        et.setText(if (cur.isEmpty()) value else cur + sep + value)
        et.setSelection(et.text.length)
        isSyncingUi = false
        saveNow()
    }

    private fun updateCount() {
        val resiText = etResi.text.toString()
        val lines = parseResiLines()
        val nr = lines.size
        val ks = parseKodeList()
        val pairedTokens = resiText.split(Regex("[^A-Za-z0-9]+")).toHashSet()
        val orphans = ks.filter { it !in pairedTokens }
        val orphanText = orphans.joinToString("\n")
        if (etOrphan.text.toString() != orphanText) etOrphan.setText(orphanText)

        tvKCount.text = ks.size.toString()
        tabResi.text = "K & Resi  $nr"
        tabOrphan.text = "K tanpa resi  ${orphans.size}"

        rebuildVisualLists(ks, lines)

        val onResi = currentTab == 0
        if (onResi) {
            etOrphan.visibility = View.GONE
            if (rawTextMode) {
                scrollResiRows.visibility = View.GONE
                tvEmptyResi.visibility = View.GONE
                etResi.visibility = View.VISIBLE
            } else {
                etResi.visibility = View.GONE
                scrollResiRows.visibility = View.VISIBLE
                scrollResiRows.post { scrollResiRows.fullScroll(View.FOCUS_DOWN) }
            }
        } else {
            scrollResiRows.visibility = View.GONE
            tvEmptyResi.visibility = View.GONE
            etResi.visibility = View.GONE
            etOrphan.visibility = View.VISIBLE
        }
        scrollKodeChips.post { scrollKodeChips.fullScroll(View.FOCUS_DOWN) }

        styleChip(tabResi, selected = onResi, alert = false)
        styleChip(tabOrphan, selected = !onResi, alert = orphans.isNotEmpty())
    }

    private fun styleChip(chip: TextView, selected: Boolean, alert: Boolean) {
        when {
            selected -> {
                chip.setBackgroundResource(R.drawable.bg_chip_on)
                chip.setTextColor(Color.WHITE)
            }
            alert -> {
                chip.setBackgroundResource(R.drawable.bg_chip_alert)
                chip.setTextColor(ContextCompat.getColor(this, R.color.accent_dark))
            }
            else -> {
                chip.setBackgroundResource(R.drawable.bg_chip_off)
                chip.setTextColor(ContextCompat.getColor(this, R.color.text_sub))
            }
        }
    }

    private fun copy(label: String, et: EditText) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, et.text.toString()))
        Toast.makeText(this, "$label disalin", Toast.LENGTH_SHORT).show()
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setMessage("Hapus semua hasil scan?\n\nTips: Untuk menghapus 1 item saja, tahan dan geser item ke ikon sampah ini.")
            .setPositiveButton("Hapus Semua") { _, _ ->
                hideUndoBanner(immediate = true)
                isSyncingUi = true
                etKode.setText("")
                etResi.setText("")
                isSyncingUi = false
                kVotes.clear()
                rVotes.clear()
                addedAt.clear()
                pendingK = null
                pendingResi = null
                saveNow()
                updateCount()
                scanBox.updateTargets(null, null, null, null)
                scanBox.setScanState(ScanBoxView.ScanState.IDLE, "ARAHKAN KE KODE K & RESI")
                tvStatus.text = "Siap scan"
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    override fun onPause() {
        super.onPause()
        saveNow()
    }

    override fun onDestroy() {
        super.onDestroy()
        updater.onDestroy()
        saveHandler.removeCallbacks(saveRunnable)
        undoHandler.removeCallbacks(hideUndoRunnable)
        undoProgressAnimator?.cancel()
        cameraExecutor.shutdown()
        barcodeScanner.close()
        textRecognizer.close()
        tone?.release()
    }
}
