package com.scanresi.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Bingkai kotak scanner di atas kamera. Barcode resi hanya dicari di dalam kotak ini.
 * View ini tidak menangkap sentuhan, jadi ketuk-untuk-fokus tetap jalan.
 */
class ScanBoxView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** Kotak scan dalam koordinat view. Dibaca dari thread lain, jadi selalu diganti utuh. */
    @Volatile
    var box: RectF = RectF()
        private set

    private val d = resources.displayMetrics.density

    private val dimPaint = Paint().apply { color = 0x66000000 }

    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF00E676.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 4f * d
        strokeCap = Paint.Cap.ROUND
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFF1744.toInt()
        strokeWidth = 2f * d
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13f * d
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val bw = w * 0.88f
        val bh = minOf(h * 0.30f, bw * 0.34f)
        val l = (w - bw) / 2f
        val t = (h - bh) / 2f
        box = RectF(l, t, l + bw, t + bh)
    }

    override fun onDraw(canvas: Canvas) {
        val b = box
        if (b.width() <= 0f) return
        val w = width.toFloat()
        val h = height.toFloat()

        // Gelapkan area di luar kotak
        canvas.drawRect(0f, 0f, w, b.top, dimPaint)
        canvas.drawRect(0f, b.bottom, w, h, dimPaint)
        canvas.drawRect(0f, b.top, b.left, b.bottom, dimPaint)
        canvas.drawRect(b.right, b.top, w, b.bottom, dimPaint)

        // Empat pojok kotak
        val c = 28f * d
        corner(canvas, b.left, b.top, c, c)
        corner(canvas, b.right, b.top, -c, c)
        corner(canvas, b.left, b.bottom, c, -c)
        corner(canvas, b.right, b.bottom, -c, -c)

        // Garis tengah dan label
        canvas.drawLine(b.left + 12f * d, b.centerY(), b.right - 12f * d, b.centerY(), linePaint)
        canvas.drawText("SCAN BARCODE RESI", b.centerX(), b.top - 10f * d, textPaint)
    }

    private fun corner(canvas: Canvas, x: Float, y: Float, dx: Float, dy: Float) {
        canvas.drawLine(x, y, x + dx, y, cornerPaint)
        canvas.drawLine(x, y, x, y + dy, cornerPaint)
    }
}
