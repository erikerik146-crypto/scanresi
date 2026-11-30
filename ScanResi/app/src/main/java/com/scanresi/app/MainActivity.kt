package com.scanresi.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.Editable
import android.text.TextWatcher
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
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

        // Resi dari tulisan "No. Resi: CM02290246871" di label (cadangan, mis. JNE/Shopee)
        private val RESI_LABEL_REGEX = Regex("(?i)resi\\s*[:.]?\\s*([A-Z0-9]{8,24})")

        // Kode K: huruf K + 0-2 huruf + 5 atau 6 digit, contoh K158724, KE452248, KE45249
        private const val K_DIGITS = 6
        private val K_REGEX =
            Regex("(?<![A-Za-z])K([ACDEFHJKMNPQRTUVWXY]{0,2})\\s?([0-9OoIlLiSsBZ|!]{5,6})(?![0-9])")

        // Berapa kali sebuah nilai harus terbaca sebelum dimasukkan ke textbox
        private const val K_VOTES = 2        // kode K (hasil OCR)
        private const val GENERIC_VOTES = 2  // barcode ekspedisi lain
        private const val WEAK_VOTES = 3     // resi dari OCR (cadangan, lebih ketat)

        // Area baca barcode dibuat sedikit lebih besar dari kotak yang digambar (toleransi)
        private const val CROP_INFLATE = 1.25f

        // FORMAT OUTPUT textbox bawah, satu baris per paket. {K} = kode K, {RESI} = nomor resi.
        private const val OUTPUT_FORMAT = "{K} : {RESI}"

        // K dan resi dipasangkan bila keduanya terbaca dalam rentang waktu ini (ms)
        private const val PAIR_WINDOW_MS = 4000L
    }

    /** Satu frame kamera yang sudah dipotong sesuai tampilan layar dan kotak scanner. */
    private class Frame(
        val vis: Bitmap,      // seluruh area yang terlihat di layar (untuk OCR)
        val crop: Bitmap,     // isi kotak scanner (untuk barcode)
        val boxVis: Rect,     // kotak scanner dalam koordinat vis
        val width: Int,
        val height: Int,
        val scaleToScreen: Float,
        val cropOffsetVis: Point
    )

    private class OcrResult(
        val ks: List<Pair<String, Rect>>,
        val resi: List<Pair<String, Rect>>,
        val labelResi: List<String>
    )

    private lateinit var previewView: PreviewView
    private lateinit var scanBox: ScanBoxView
    private lateinit var tvStatus: TextView
    private lateinit var tvKCount: TextView
    private lateinit var tvVersion: TextView
    private lateinit var etOrphan: EditText
    private lateinit var tabResi: TextView
    private lateinit var tabOrphan: TextView
    private var currentTab = 0          // 0 = K & Resi, 1 = K tanpa resi
    private var showDebug = false       // ketuk teks status untuk menampilkan detail pembacaan
    private lateinit var etKode: EditText
    private lateinit var etResi: EditText
    private lateinit var btnTorch: ImageButton
    private lateinit var zoomViews: List<Pair<TextView, Float>>

    private lateinit var cameraExecutor: ExecutorService
    private var tone: ToneGenerator? = null
    private var camera: Camera? = null
    private var torchOn = false

    private val barcodeScanner by lazy {
        BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS)
                .build()
        )
    }
    private val textRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    // Pembaca barcode cadangan, hanya dipakai dari thread analyzer
    private val zxing = GenericMultipleBarcodeReader(MultiFormatReader())
    private val zxingHints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.CODE_128, BarcodeFormat.CODE_39),
        DecodeHintType.TRY_HARDER to true
    )

    // Sedang memproses satu frame? Frame baru dilewati sampai selesai.
    @Volatile
    private var busy = false

    // State di bawah ini hanya disentuh dari main thread
    private val kVotes = HashMap<String, Int>()
    private val rVotes = HashMap<String, Int>()
    private var lastCommitAt = 0L
    private var lastCommitMsg = ""
    private var lastCommitWarn = false
    private var lastCommitMatched = false
    private var defaultStatusColor = Color.BLACK

    // Kapan sebuah nilai terakhir dimasukkan (untuk membedakan "baru discan" dari "discan ulang")
    private val addedAt = HashMap<String, Long>()
    private var lastWarnAt = 0L

    private val prefs by lazy { getSharedPreferences("scanresi", Context.MODE_PRIVATE) }
    private val updater by lazy { UpdateManager(this) }

    // Nilai yang sudah terbaca tapi belum dipasangkan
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
        // Tampilan aplikasi selalu terang, tidak mengikuti tema gelap Android
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
        scanBox = findViewById(R.id.scanBox)
        tvStatus = findViewById(R.id.tvStatus)
        tvKCount = findViewById(R.id.tvKCount)
        tvVersion = findViewById(R.id.tvVersion)
        etKode = findViewById(R.id.etKode)
        etResi = findViewById(R.id.etResi)
        etOrphan = findViewById(R.id.etOrphan)
        tabResi = findViewById(R.id.tabResi)
        tabOrphan = findViewById(R.id.tabOrphan)
        btnTorch = findViewById(R.id.btnTorch)

        etOrphan.keyListener = null   // daftar ini hanya untuk dibaca / disalin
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
        tvStatus.setOnClickListener { showDebug = !showDebug }

        // Pulihkan hasil scan terakhir, lalu simpan otomatis tiap isi textbox berubah
        defaultStatusColor = tvStatus.currentTextColor
        restoreSaved()
        val saver = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                saveNow()
                updateCount()
            }
        }
        etKode.addTextChangedListener(saver)
        etResi.addTextChangedListener(saver)

        // Cek update otomatis (diam kalau tidak ada); tombol Update = cek manual
        findViewById<View>(R.id.btnUpdate).setOnClickListener { updater.check(manual = true) }
        updater.check(manual = false)

        cameraExecutor = Executors.newSingleThreadExecutor()
        tone = try {
            ToneGenerator(AudioManager.STREAM_MUSIC, 100)
        } catch (e: Exception) {
            null
        }

        findViewById<ImageButton>(R.id.btnCopyK).setOnClickListener { copy("Kode K", etKode) }
        findViewById<ImageButton>(R.id.btnCopyResi).setOnClickListener {
            if (currentTab == 0) copy("Kode K dan Resi", etResi) else copy("K tanpa resi", etOrphan)
        }
        findViewById<ImageButton>(R.id.btnClear).setOnClickListener { confirmClear() }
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

        // Ketuk layar kamera untuk fokus ulang
        previewView.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                camera?.let {
                    val point = previewView.meteringPointFactory.createPoint(e.x, e.y)
                    it.cameraControl.startFocusAndMetering(
                        FocusMeteringAction.Builder(point).build()
                    )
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

    // ---------------------------------------------------------------- kamera: lampu & zoom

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
        val barcodeBoxes = HashMap<String, Rect>()
        var ocr = OcrResult(emptyList(), emptyList(), emptyList())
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
            val vw = previewView.width
            val vh = previewView.height
            val box = scanBox.box
            if (vw == 0 || vh == 0 || box.width() <= 0f) {
                proxy.close()
                return
            }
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
                val job = FrameJob(frame, decodeZxing(frame.crop, widths), widths)

                barcodeScanner.process(InputImage.fromBitmap(frame.crop, 0))
                    .addOnSuccessListener { barcodes ->
                        val all = barcodes.mapNotNull { it.rawValue?.trim() }
                            .filter { it.isNotEmpty() }
                        val nonQr = barcodes.filter { it.format != Barcode.FORMAT_QR_CODE }
                            .mapNotNull { it.rawValue?.trim() }
                            .filter { it.isNotEmpty() }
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

                textRecognizer.process(InputImage.fromBitmap(frame.vis, 0))
                    .addOnSuccessListener { job.ocr = readText(it) }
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
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
        }
        val iw = upright.width
        val ih = upright.height

        val s = max(vw.toFloat() / iw, vh.toFloat() / ih)
        val visW = min(iw, (vw / s).roundToInt()).coerceAtLeast(1)
        val visH = min(ih, (vh / s).roundToInt()).coerceAtLeast(1)
        val visL = (iw - visW) / 2
        val visT = (ih - visH) / 2
        val vis = Bitmap.createBitmap(upright, visL, visT, visW, visH)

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
        return Frame(vis, crop, boxVis, iw, ih, s, Point(l, t))
    }

    private fun decodeZxing(bmp: Bitmap, widths: MutableMap<String, Int>): List<String> {
        return try {
            val w = bmp.width
            val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            val source = RGBLuminanceSource(w, h, pixels)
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

    private fun readText(text: Text): OcrResult {
        val ks = ArrayList<Pair<String, Rect>>()
        val resi = ArrayList<Pair<String, Rect>>()
        val labels = ArrayList<String>()
        for (block in text.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue

                for (m in K_REGEX.findAll(line.text)) {
                    val prefix = m.groupValues[1]
                    val raw = m.groupValues[2]
                    if (raw.count { it.isDigit() } < raw.length - 2) continue
                    ks.add("K" + prefix + fixDigits(raw) to box)
                }
                for (m in RESI_LABEL_REGEX.findAll(line.text)) {
                    val v = m.groupValues[1].uppercase()
                    if (v.count { it.isDigit() } >= GENERIC_MIN_DIGITS) labels.add(v)
                }
                for (m in RESI_OCR_REGEX.findAll(line.text)) {
                    val raw = m.groupValues[2]
                    if (raw.count { it.isDigit() } < 7) continue
                    resi.add(m.groupValues[1] + fixDigits(raw) to box)
                }
            }
        }
        return OcrResult(ks, resi, labels.distinct())
    }

    private fun handleFrame(job: FrameJob) {
        val now = SystemClock.elapsedRealtime()
        val box = job.frame.boxVis
        val s = job.frame.scaleToScreen

        // 1. Deteksi Kode K + koordinat di layar
        val bestKPair = job.ocr.ks.minByOrNull { distance(it.second, box) }
        val k = bestKPair?.first
        if (k != null) {
            val n = (kVotes[k] ?: 0) + 1
            kVotes[k] = n
            if (n >= K_VOTES) addK(k)
        }

        // 2. Deteksi Resi
        val jResi = job.allRaws.mapNotNull { RESI_REGEX.find(it.uppercase())?.value }.distinct()
        val genericAll = if (jResi.isNotEmpty()) emptyList() else job.codeRaws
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
                .distinct()
            for (r in weak) {
                val n = (rVotes[r] ?: 0) + 1
                rVotes[r] = n
                if (n >= WEAK_VOTES) addResi(r)
            }
            shownResi = weak
            viaOcr = true
        }

        // 3. Petakan koordinat kotak pelacakan Kode K & Resi ke overlay kamera
        val kScreenRect = bestKPair?.second?.let { r ->
            RectF(r.left * s, r.top * s, r.right * s, r.bottom * s)
        }

        val trackedResiCode = shownResi.firstOrNull()
            ?: job.barcodeBoxes.maxByOrNull { it.value.width() }?.key
        val rawBarcodeBox = trackedResiCode?.let { code ->
            job.barcodeBoxes[code]
                ?: job.barcodeBoxes.entries.firstOrNull { it.key.contains(code, ignoreCase = true) }?.value
        } ?: job.barcodeBoxes.values.maxByOrNull { it.width() }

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

        // 4. Perbarui indikator status di kotak kamera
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

    private fun saveNow() {
        prefs.edit()
            .putString("k", etKode.text.toString())
            .putString("resi", etResi.text.toString())
            .apply()
    }

    private fun restoreSaved() {
        etKode.setText(prefs.getString("k", ""))
        etResi.setText(prefs.getString("resi", ""))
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
        val cur = et.text.toString().trim().trimEnd(',').trim()
        et.setText(if (cur.isEmpty()) value else cur + sep + value)
        et.setSelection(et.text.length)
    }

    private fun updateCount() {
        val resiText = etResi.text.toString()
        val nr = resiText.split('\n').count { it.isNotBlank() }
        val ks = etKode.text.toString().split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }
        val pairedTokens = resiText.split(Regex("[^A-Za-z0-9]+")).toHashSet()
        val orphans = ks.filter { it !in pairedTokens }
        val orphanText = orphans.joinToString("\n")
        if (etOrphan.text.toString() != orphanText) etOrphan.setText(orphanText)

        tvKCount.text = ks.size.toString()
        tabResi.text = "K & Resi  $nr"
        tabOrphan.text = "K tanpa resi  ${orphans.size}"

        val onResi = currentTab == 0
        etResi.visibility = if (onResi) View.VISIBLE else View.GONE
        etOrphan.visibility = if (onResi) View.GONE else View.VISIBLE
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
            .setMessage("Hapus semua hasil scan?")
            .setPositiveButton("Hapus") { _, _ ->
                etKode.setText("")
                etResi.setText("")
                kVotes.clear()
                rVotes.clear()
                addedAt.clear()
                pendingK = null
                pendingResi = null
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
        cameraExecutor.shutdown()
        barcodeScanner.close()
        textRecognizer.close()
        tone?.release()
    }
}
