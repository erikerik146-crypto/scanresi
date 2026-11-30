package com.scanresi.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.abs
import kotlin.math.min

class ScanBoxView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class ScanState {
        IDLE,
        K_READY,
        RESI_READY,
        MATCHED,
        DUPLICATE
    }

    /** Area kotak utama di layar (dipakai MainActivity untuk memotong area baca barcode) */
    val box = RectF()

    private var state = ScanState.IDLE
    private var statusBadgeText = "ARAHKAN KE KODE K & RESI"
    private var pairProgress = 0f

    // Target tracking Kode K (OCR)
    private val targetKRect = RectF()
    private val currentKRect = RectF()
    private var kLabelText: String? = null
    private var lastKSeenAt = 0L

    // Target tracking Resi (Barcode)
    private val targetResiRect = RectF()
    private val currentResiRect = RectF()
    private var resiLabelText: String? = null
    private var lastResiSeenAt = 0L

    private val holdDurationMs = 350L

    // Animasi garis laser menyapu naik-turun
    private var laserPhase = 0f
    private val laserAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1500L
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        interpolator = LinearInterpolator()
        addUpdateListener {
            laserPhase = it.animatedValue as Float
            invalidate()
        }
    }

    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#66000000")
        style = Paint.Style.FILL
    }

    private val guideBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4DFFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }

    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(3.5f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val targetBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.5f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val targetFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val laserPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.5f)
        strokeCap = Paint.Cap.ROUND
    }

    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val progressTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#40FFFFFF")
        style = Paint.Style.FILL
    }

    private val progressFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = sp(11.5f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val tagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = sp(10.5f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.LEFT
    }

    private val cornerPath = Path()
    private val pillRect = RectF()
    private val tagRect = RectF()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!laserAnimator.isStarted) laserAnimator.start()
    }

    override fun onDetachedFromWindow() {
        laserAnimator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val bw = w * 0.78f
        val bh = min(h * 0.34f, dp(195f))
        val l = (w - bw) / 2f
        val t = (h - bh) / 2f + dp(6f)
        box.set(l, t, l + bw, t + bh)
    }

    fun setScanState(newState: ScanState, badge: String, progress: Float = 0f) {
        state = newState
        statusBadgeText = badge
        pairProgress = progress.coerceIn(0f, 1f)
        invalidate()
    }

    fun updateTargets(
        kRect: RectF?,
        kText: String?,
        resiRect: RectF?,
        resiText: String?
    ) {
        val now = SystemClock.elapsedRealtime()
        if (kRect != null && kRect.width() > 4f && kRect.height() > 4f) {
            val padX = dp(8f)
            val padY = dp(5f)
            targetKRect.set(
                (kRect.left - padX).coerceAtLeast(dp(6f)),
                (kRect.top - padY).coerceAtLeast(dp(6f)),
                (kRect.right + padX).coerceAtMost(width - dp(6f)),
                (kRect.bottom + padY).coerceAtMost(height - dp(6f))
            )
            if (currentKRect.isEmpty) currentKRect.set(targetKRect)
            kLabelText = kText
            lastKSeenAt = now
        }

        if (resiRect != null && resiRect.width() > 4f && resiRect.height() > 4f) {
            val padX = dp(10f)
            val padY = dp(6f)
            targetResiRect.set(
                (resiRect.left - padX).coerceAtLeast(dp(6f)),
                (resiRect.top - padY).coerceAtLeast(dp(6f)),
                (resiRect.right + padX).coerceAtMost(width - dp(6f)),
                (resiRect.bottom + padY).coerceAtMost(height - dp(6f))
            )
            if (currentResiRect.isEmpty) currentResiRect.set(targetResiRect)
            resiLabelText = resiText
            lastResiSeenAt = now
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0 || box.isEmpty) return

        val now = SystemClock.elapsedRealtime()
        val kActive = (now - lastKSeenAt) <= holdDurationMs && !targetKRect.isEmpty
        val resiActive = (now - lastResiSeenAt) <= holdDurationMs && !targetResiRect.isEmpty

        if (!kActive) currentKRect.setEmpty()
        if (!resiActive) currentResiRect.setEmpty()

        val stateColor = when (state) {
            ScanState.IDLE -> Color.parseColor("#38BDF8")       // Cyan cerah
            ScanState.K_READY -> Color.parseColor("#F59E0B")    // Kuning amber
            ScanState.RESI_READY -> Color.parseColor("#06B6D4") // Biru cyan
            ScanState.MATCHED -> Color.parseColor("#10B981")    // Hijau emerald
            ScanState.DUPLICATE -> Color.parseColor("#EF4444")  // Merah peringatan
        }

        // 1. Gelapkan area di luar kotak utama
        canvas.save()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            canvas.clipOutRect(box)
        } else {
            @Suppress("DEPRECATION")
            canvas.clipRect(box, Region.Op.DIFFERENCE)
        }
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), maskPaint)
        canvas.restore()

        // 2. Bingkai tipis + 4 siku sudut kotak utama
        canvas.drawRoundRect(box, dp(10f), dp(10f), guideBorderPaint)
        cornerPaint.color = stateColor
        val cornerLen = min(box.width(), box.height()) * 0.16f
        drawCorners(canvas, box, cornerLen, cornerPaint)

        // 3. Garis laser utama menyapu naik-turun
        if (state != ScanState.MATCHED) {
            drawLaserLine(canvas, box, stateColor, laserPhase)
        }

        // 4. Kotak pelacakan dinamis untuk Kode K (Amber)
        var animating = false
        if (kActive) {
            animating = lerpRect(currentKRect, targetKRect, 0.32f) || animating
            val kColor = Color.parseColor("#F59E0B")
            targetFillPaint.color = Color.argb(36, 245, 158, 11)
            canvas.drawRoundRect(currentKRect, dp(6f), dp(6f), targetFillPaint)

            targetBoxPaint.color = kColor
            drawCorners(canvas, currentKRect, min(currentKRect.width(), currentKRect.height()) * 0.25f, targetBoxPaint)
            drawLaserLine(canvas, currentKRect, kColor, laserPhase)

            val label = "K • ${kLabelText ?: ""}"
            drawFloatingTag(canvas, currentKRect, label, kColor, placeAbove = true)
        }

        // 5. Kotak pelacakan dinamis untuk Barcode Resi (Cyan / Emerald)
        if (resiActive) {
            animating = lerpRect(currentResiRect, targetResiRect, 0.32f) || animating
            val rColor = if (state == ScanState.MATCHED) Color.parseColor("#10B981") else Color.parseColor("#06B6D4")
            targetFillPaint.color = Color.argb(38, Color.red(rColor), Color.green(rColor), Color.blue(rColor))
            canvas.drawRoundRect(currentResiRect, dp(6f), dp(6f), targetFillPaint)

            targetBoxPaint.color = rColor
            drawCorners(canvas, currentResiRect, min(currentResiRect.width(), currentResiRect.height()) * 0.22f, targetBoxPaint)
            drawLaserLine(canvas, currentResiRect, rColor, 1f - laserPhase)

            val label = "RESI • ${resiLabelText ?: ""}"
            drawFloatingTag(canvas, currentResiRect, label, rColor, placeAbove = false)
        }

        // 6. Badge status di atas kotak utama + bilah hitung mundur pairing
        val textW = pillTextPaint.measureText(statusBadgeText)
        val pillW = (textW + dp(26f)).coerceAtMost(width - dp(24f))
        val pillH = dp(25f)
        val pillLeft = (box.centerX() - pillW / 2f).coerceIn(dp(12f), width - pillW - dp(12f))
        val pillTop = (box.top - pillH - dp(10f)).coerceAtLeast(dp(10f))

        pillRect.set(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)
        pillPaint.color = Color.argb(230, Color.red(stateColor), Color.green(stateColor), Color.blue(stateColor))
        canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillPaint)

        val textY = pillRect.centerY() - (pillTextPaint.descent() + pillTextPaint.ascent()) / 2f
        canvas.drawText(statusBadgeText, pillRect.centerX(), textY, pillTextPaint)

        // Bilah progres sisa waktu pemasangan K <-> Resi
        if ((state == ScanState.K_READY || state == ScanState.RESI_READY) && pairProgress > 0f) {
            val barW = pillW * 0.72f
            val barH = dp(3f)
            val barL = pillRect.centerX() - barW / 2f
            val barT = pillRect.bottom + dp(4f)
            canvas.drawRoundRect(barL, barT, barL + barW, barT + barH, barH / 2f, barH / 2f, progressTrackPaint)
            progressFillPaint.color = stateColor
            canvas.drawRoundRect(barL, barT, barL + barW * pairProgress, barT + barH, barH / 2f, barH / 2f, progressFillPaint)
        }

        if (animating || kActive || resiActive) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawLaserLine(canvas: Canvas, rect: RectF, color: Int, phase: Float) {
        val inset = dp(8f)
        if (rect.width() <= inset * 2 || rect.height() <= inset * 2) return
        val y = rect.top + inset + (rect.height() - inset * 2) * phase
        laserPaint.shader = LinearGradient(
            rect.left + inset, y,
            rect.right - inset, y,
            intArrayOf(Color.TRANSPARENT, color, Color.TRANSPARENT),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawLine(rect.left + inset, y, rect.right - inset, y, laserPaint)
    }

    private fun drawFloatingTag(
        canvas: Canvas,
        anchor: RectF,
        text: String,
        bgColor: Int,
        placeAbove: Boolean
    ) {
        val padH = dp(7f)
        val tagH = dp(19f)
        val tagW = tagTextPaint.measureText(text) + padH * 2
        val left = anchor.left.coerceIn(dp(8f), (width - tagW - dp(8f)).coerceAtLeast(dp(8f)))
        val top = if (placeAbove) {
            (anchor.top - tagH - dp(3f)).coerceAtLeast(dp(8f))
        } else {
            (anchor.bottom + dp(3f)).coerceAtMost(height - tagH - dp(8f))
        }
        tagRect.set(left, top, left + tagW, top + tagH)
        pillPaint.color = Color.argb(235, Color.red(bgColor), Color.green(bgColor), Color.blue(bgColor))
        canvas.drawRoundRect(tagRect, dp(4f), dp(4f), pillPaint)

        val ty = tagRect.centerY() - (tagTextPaint.descent() + tagTextPaint.ascent()) / 2f
        canvas.drawText(text, tagRect.left + padH, ty, tagTextPaint)
    }

    private fun drawCorners(canvas: Canvas, rect: RectF, len: Float, paint: Paint) {
        cornerPath.reset()
        cornerPath.moveTo(rect.left, rect.top + len)
        cornerPath.lineTo(rect.left, rect.top)
        cornerPath.lineTo(rect.left + len, rect.top)

        cornerPath.moveTo(rect.right - len, rect.top)
        cornerPath.lineTo(rect.right, rect.top)
        cornerPath.lineTo(rect.right, rect.top + len)

        cornerPath.moveTo(rect.right, rect.bottom - len)
        cornerPath.lineTo(rect.right, rect.bottom)
        cornerPath.lineTo(rect.right - len, rect.bottom)

        cornerPath.moveTo(rect.left + len, rect.bottom)
        cornerPath.lineTo(rect.left, rect.bottom)
        cornerPath.lineTo(rect.left, rect.bottom - len)

        canvas.drawPath(cornerPath, paint)
    }

    private fun lerpRect(cur: RectF, target: RectF, factor: Float): Boolean {
        cur.left += (target.left - cur.left) * factor
        cur.top += (target.top - cur.top) * factor
        cur.right += (target.right - cur.right) * factor
        cur.bottom += (target.bottom - cur.bottom) * factor
        return abs(cur.left - target.left) > 0.5f || abs(cur.top - target.top) > 0.5f
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
    private fun sp(v: Float): Float = v * resources.displayMetrics.scaledDensity
}
