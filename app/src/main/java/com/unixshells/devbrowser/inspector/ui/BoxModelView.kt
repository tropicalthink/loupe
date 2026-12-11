package com.unixshells.devbrowser.inspector.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.unixshells.devbrowser.inspector.BoxModel
import com.unixshells.devbrowser.ui.Pal
import com.unixshells.devbrowser.ui.dp

/** The familiar nested margin / border / padding / content diagram. */
class BoxModelView(context: Context) : View(context) {
    var box: BoxModel? = null
        set(v) { field = v; invalidate() }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f; color = 0x55FFFFFF }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Pal.MUTED; textSize = dp(9).toFloat() }
    private val num = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Pal.TEXT; textSize = dp(11).toFloat(); textAlign = Paint.Align.CENTER; typeface = Pal.MONO }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, dp(210))
    }

    private fun fmt(v: Double) = if (v == 0.0) "–" else if (v % 1.0 == 0.0) v.toInt().toString() else String.format("%.1f", v)

    override fun onDraw(c: Canvas) {
        val b = box ?: return
        val w = width.toFloat(); val h = height.toFloat()
        val layers = listOf(
            Triple("margin", 0x55F6B26B, b.margin), Triple("border", 0x66FFE599, b.border),
            Triple("padding", 0x5593C47D, b.padding), Triple("", 0x666FA8DC, null))
        val step = dp(30).toFloat(); val stepY = dp(28).toFloat()
        var r = RectF(dp(12).toFloat(), dp(8).toFloat(), w - dp(12), h - dp(8))
        for ((name, color, sides) in layers) {
            fill.color = color
            c.drawRoundRect(r, dp(3).toFloat(), dp(3).toFloat(), fill)
            c.drawRoundRect(r, dp(3).toFloat(), dp(3).toFloat(), stroke)
            if (sides != null) {
                c.drawText(name, r.left + dp(5), r.top + dp(11), label)
                val cy = r.centerY() + dp(4)
                c.drawText(fmt(sides.top), r.centerX(), r.top + stepY * 0.62f, num)
                c.drawText(fmt(sides.bottom), r.centerX(), r.bottom - stepY * 0.3f, num)
                c.drawText(fmt(sides.left), r.left + step / 2, cy, num)
                c.drawText(fmt(sides.right), r.right - step / 2, cy, num)
                r = RectF(r.left + step, r.top + stepY, r.right - step, r.bottom - stepY)
            } else {
                c.drawText("${fmt(b.width)} × ${fmt(b.height)}", r.centerX(), r.centerY() + dp(4), num)
            }
        }
    }
}
