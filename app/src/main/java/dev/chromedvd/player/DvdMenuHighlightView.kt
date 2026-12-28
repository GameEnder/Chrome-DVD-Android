package dev.chromedvd.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/** Simple visible focus marker for the currently selected libdvdnav menu button. */
class DvdMenuHighlightView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var area: IntArray? = null

    fun showArea(value: IntArray?) {
        area = value?.takeIf { it.size >= 5 && it[4] > 0 && it[2] > it[0] && it[3] > it[1] }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bounds = area ?: return
        val referenceHeight = if (bounds[3] > 480) 576f else 480f
        val xScale = width / 720f
        val yScale = height / referenceHeight
        val rect = RectF(bounds[0] * xScale, bounds[1] * yScale,
            bounds[2] * xScale, bounds[3] * yScale)
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(70, 255, 210, 0)
        canvas.drawRoundRect(rect, 4f, 4f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f
        paint.color = Color.rgb(255, 220, 0)
        canvas.drawRoundRect(rect, 4f, 4f, paint)
    }
}
