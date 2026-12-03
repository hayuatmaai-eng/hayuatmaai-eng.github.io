// FaceTag — gambar kotak & tag nama di atas viewfinder. dibuat oleh hayuatma
package com.hayuatma.facetag

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import kotlin.math.max
import kotlin.math.min

class OverlayView(ctx: Context, attrs: AttributeSet?) : View(ctx, attrs) {
    private class Item(val box: RectF, val label: String, val color: Int)

    @Volatile private var items: List<Item> = emptyList()
    @Volatile private var fw = 1
    @Volatile private var fh = 1
    @Volatile private var mirror = false

    private val dp = resources.displayMetrics.density
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * dp }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = 15 * resources.displayMetrics.scaledDensity
        typeface = Typeface.DEFAULT_BOLD
    }

    fun update(faces: List<Face>, w: Int, h: Int, mirrored: Boolean, showSim: Boolean) {
        items = faces.map { f ->
            val color = when {
                f.small -> Color.rgb(138, 155, 176)
                f.label != null -> Color.rgb(47, 210, 122)
                else -> Color.rgb(255, 176, 32)
            }
            var label = when {
                f.small -> "Terlalu jauh"
                f.label != null -> f.label!!
                else -> "Tidak dikenal"
            }
            if (showSim && !f.small) label += " (%.2f)".format(f.labelSim)
            Item(RectF(f.box), label, color)
        }
        fw = w; fh = h; mirror = mirrored
        postInvalidate()
    }

    fun clear() { items = emptyList(); postInvalidate() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val vw = width.toFloat(); val vh = height.toFloat()
        val s = max(vw / fw, vh / fh)
        val ox = (vw - fw * s) / 2; val oy = (vh - fh * s) / 2
        val pad = 7 * dp; val th = 26 * dp; val r = 8 * dp
        for (it in items) {
            val w = it.box.width() * s; val h = it.box.height() * s
            var x = it.box.left * s + ox
            if (mirror) x = vw - x - w
            val y = it.box.top * s + oy
            boxPaint.color = it.color
            canvas.drawRoundRect(x, y, x + w, y + h, r, r, boxPaint)
            val tw = textPaint.measureText(it.label) + pad * 2
            var ly = y - th - 4 * dp
            if (ly < 48 * dp) ly = y + h + 4 * dp
            val lx = min(max(x, 4 * dp), vw - tw - 4 * dp)
            fillPaint.color = it.color
            canvas.drawRoundRect(lx, ly, lx + tw, ly + th, 6 * dp, 6 * dp, fillPaint)
            val base = ly + th / 2 - (textPaint.descent() + textPaint.ascent()) / 2
            canvas.drawText(it.label, lx + pad, base, textPaint)
        }
    }
}
