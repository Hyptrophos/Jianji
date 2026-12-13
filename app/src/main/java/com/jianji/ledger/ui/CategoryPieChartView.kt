package com.jianji.ledger.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

data class PieSlice(
    val label: String,
    val amountCents: Long,
    val colorInt: Int
)

class CategoryPieChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }

    private val centerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1D2433")
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#667085")
        textAlign = Paint.Align.CENTER
    }

    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#EAF0FF")
    }

    private val arcRect = RectF()
    private var slices: List<PieSlice> = emptyList()
    private var totalText: String = "¥0.00"

    fun setData(items: List<PieSlice>, totalFormatted: String) {
        slices = items
        totalText = totalFormatted
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = minOf(width, height).toFloat()
        if (size <= 0f) return

        val stroke = size * 0.16f
        val radius = (size - stroke) * 0.44f
        val cx = width / 2f
        val cy = height / 2f
        arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)

        arcPaint.strokeWidth = stroke
        emptyPaint.strokeWidth = stroke

        val total = slices.sumOf { it.amountCents }
        if (total <= 0L) {
            canvas.drawArc(arcRect, 0f, 360f, false, emptyPaint)
        } else {
            var startAngle = -90f
            for (slice in slices) {
                val sweep = (slice.amountCents.toFloat() / total.toFloat()) * 360f
                arcPaint.color = slice.colorInt
                canvas.drawArc(arcRect, startAngle, sweep, false, arcPaint)
                startAngle += sweep
            }
        }

        subTextPaint.textSize = size * 0.068f
        centerTextPaint.textSize = size * 0.095f
        canvas.drawText("总支出", cx, cy - size * 0.03f, subTextPaint)
        canvas.drawText(totalText, cx, cy + size * 0.08f, centerTextPaint)
    }
}
