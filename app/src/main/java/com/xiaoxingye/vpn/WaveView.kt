package com.xiaoxingye.vpn

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * Network latency wave chart: last N samples drawn as a smoothed polyline
 * with a gradient fill underneath, grid lines, min/avg/max labels, and
 * red markers (with line breaks) for timeout samples.
 *
 * Samples are milliseconds; negative values mean timeout/failure. The
 * view only renders; sampling lives in MainActivity. All drawing is
 * defensive: bad data renders the hint text instead of crashing.
 */
class WaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var samples: List<Int> = emptyList()
    private var hintText: String = "正在采样…"

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x2AFFFFFF
        strokeWidth = 1f
        style = Paint.Style.STROKE
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF9E7BFF.toInt()
        strokeWidth = 3f
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF9E7BFF.toInt()
        style = Paint.Style.FILL
    }
    private val failPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF44336.toInt()
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFB0B0C0.toInt()
        textSize = 30f
    }
    private val statsPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE8E8F2.toInt()
        textSize = 30f
    }

    /** Replace samples (oldest first) and redraw. Safe to call on UI thread. */
    fun setSamples(newSamples: List<Int>, hint: String) {
        try {
            samples = newSamples.takeLast(MAX_SAMPLES)
            hintText = hint
            invalidate()
        } catch (t: Throwable) {
            // rendering must never crash the app
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        try {
            drawChart(canvas)
        } catch (t: Throwable) {
            // a chart glitch must never crash the app
        }
    }

    private fun drawChart(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val padL = 12f
        val padR = 12f
        val padT = 44f
        val padB = 16f
        val chartW = (w - padL - padR).coerceAtLeast(1f)
        val chartH = (h - padT - padB).coerceAtLeast(1f)
        val baseY = padT + chartH

        val valid = samples.filter { it >= 0 }
        if (valid.isEmpty()) {
            // Grid still shows so the card does not look broken.
            drawGrid(canvas, padL, padT, chartW, chartH)
            val tw = textPaint.measureText(hintText)
            canvas.drawText(hintText, (w - tw) / 2f, padT + chartH / 2f, textPaint)
            return
        }

        val minV = valid.minOrNull() ?: 0
        val maxV = valid.maxOrNull() ?: 0
        val avgV = valid.average()
        // Scale: pad the top a little; floor at 100ms so tiny jitter on a
        // fast node does not look like a mountain range.
        val scaleMax = maxOf(maxV * 1.2f, 100f)
        val scaleMin = 0f

        drawGrid(canvas, padL, padT, chartW, chartH)
        // Y axis labels: top = scale max, bottom = 0.
        canvas.drawText("${scaleMax.toInt()} ms", padL, padT - 14f, textPaint)

        val n = samples.size
        fun xAt(i: Int): Float =
            if (n <= 1) padL + chartW / 2f else padL + chartW * i / (n - 1)
        fun yAt(v: Int): Float {
            val ratio = (v - scaleMin) / (scaleMax - scaleMin)
            return padT + chartH * (1f - ratio.coerceIn(0f, 1f))
        }

        // Gradient fill under the curve, per contiguous valid segment.
        fillPaint.shader = LinearGradient(
            0f, padT, 0f, baseY,
            0x559E7BFF, 0x009E7BFF,
            Shader.TileMode.CLAMP
        )
        var segStart = -1
        fun flushSegment(endExclusive: Int) {
            if (segStart < 0 || endExclusive - segStart < 1) return
            val fill = Path()
            val line = Path()
            for (i in segStart until endExclusive) {
                val x = xAt(i)
                val y = yAt(samples[i])
                if (i == segStart) {
                    fill.moveTo(x, baseY)
                    fill.lineTo(x, y)
                    line.moveTo(x, y)
                } else {
                    val px = xAt(i - 1)
                    val py = yAt(samples[i - 1])
                    val mx = (px + x) / 2f
                    // Quadratic smoothing through midpoints.
                    line.quadTo(px, py, mx, (py + y) / 2f)
                    fill.lineTo(x, y)
                }
                if (i == endExclusive - 1) {
                    line.lineTo(x, y)
                    fill.lineTo(x, baseY)
                    fill.close()
                }
            }
            canvas.drawPath(fill, fillPaint)
            canvas.drawPath(line, linePaint)
        }
        for (i in samples.indices) {
            if (samples[i] >= 0) {
                if (segStart < 0) segStart = i
            } else {
                flushSegment(i)
                segStart = -1
                // Timeout marker: red dot on the baseline.
                canvas.drawCircle(xAt(i), baseY - 4f, 5f, failPaint)
            }
        }
        flushSegment(samples.size)

        // Last valid point dot.
        val lastIdx = samples.indexOfLast { it >= 0 }
        if (lastIdx >= 0) {
            canvas.drawCircle(xAt(lastIdx), yAt(samples[lastIdx]), 5f, dotPaint)
        }

        val stats = "最小 ${minV} ms · 平均 ${avgV.toInt()} ms · 最大 ${maxV} ms"
        val tw = statsPaint.measureText(stats)
        canvas.drawText(stats, (w - tw).coerceAtLeast(padL), 32f, statsPaint)
    }

    private fun drawGrid(canvas: Canvas, x: Float, y: Float, w: Float, h: Float) {
        for (i in 0..3) {
            val gy = y + h * i / 3f
            canvas.drawLine(x, gy, x + w, gy, gridPaint)
        }
    }

    companion object {
        const val MAX_SAMPLES = 60
    }
}
