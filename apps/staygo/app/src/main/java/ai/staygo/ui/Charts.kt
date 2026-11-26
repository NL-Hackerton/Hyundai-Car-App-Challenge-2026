package ai.staygo.ui

import ai.staygo.R
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.ColorUtils

private fun View.sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
private fun View.dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

/** Rounded progress bar (SOC, arrival SOC) with an optional marker, e.g. the reserve SOC. */
class SocBar @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ContextCompat.getColor(context, R.color.sg_track) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ContextCompat.getColor(context, R.color.sg_stay) }
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ContextCompat.getColor(context, R.color.sg_text) }
    private val rect = RectF()
    var socPercent: Int? = null
        set(v) { field = v; invalidate() }
    var markerPercent: Int? = null
        set(v) { field = v; invalidate() }
    var fillColor: Int
        get() = fill.color
        set(v) { fill.color = v; invalidate() }
    /** Kept for callers of the earlier API: charging -> green, otherwise neutral. */
    var charging: Boolean = false
        set(v) { field = v; fill.color = ContextCompat.getColor(context, if (v) R.color.sg_stay else R.color.sg_text_3); invalidate() }

    override fun onDraw(canvas: Canvas) {
        val r = height / 2f
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, r, r, track)
        socPercent?.let {
            rect.set(0f, 0f, (width * it.coerceIn(0, 100) / 100f).coerceAtLeast(height.toFloat()), height.toFloat())
            canvas.drawRoundRect(rect, r, r, fill)
        }
        markerPercent?.let {
            val x = width * it.coerceIn(0, 100) / 100f
            val w = dp(3f)
            canvas.drawRect(x - w, -dp(6f), x + w, height + dp(6f), marker)
        }
    }
}

/** Charging power sparkline for the session, with the late-phase line (k x Pmax) it is judged against. */
class PowerChart @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val font = ResourcesCompat.getFont(context, R.font.asta_sans)
    private val accent = ContextCompat.getColor(context, R.color.sg_go_text)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent; strokeWidth = dp(4f); style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
    }
    private val area = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ColorUtils.setAlphaComponent(accent, 0x2E); style = Paint.Style.FILL }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    private val late = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.sg_text_3); strokeWidth = dp(2f); style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(dp(8f), dp(6f)), 0f)
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.sg_text_2); textSize = sp(24f); typeface = font; textAlign = Paint.Align.LEFT
    }
    private val empty = Paint(label).apply { textAlign = Paint.Align.CENTER }

    private val points = ArrayList<Pair<Long, Double>>()
    private var pmax: Double? = null
    private var lateRatio = 0.5

    /** Shown while there is no curve yet; empty when the car is not charging. */
    var emptyText: String = ""
        set(v) { if (field != v) { field = v; invalidate() } }
    private val path = Path()
    private val fillPath = Path()

    fun update(samples: List<Pair<Long, Double>>, sessionMax: Double?, ratio: Double) {
        points.clear(); points.addAll(samples); pmax = sessionMax; lateRatio = ratio; invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val pad = dp(8f)
        val top = pad; val bottom = h - pad
        if (points.size < 2) {
            canvas.drawText(emptyText, w / 2, h / 2 + label.textSize / 3, empty)
            return
        }
        val maxY = ((pmax ?: points.maxOf { it.second }) * 1.1).coerceAtLeast(10.0)
        val t0 = points.first().first; val t1 = points.last().first.coerceAtLeast(t0 + 1)
        val right = w - pad
        fun x(t: Long) = pad + (t - t0).toFloat() / (t1 - t0) * (right - pad)
        fun y(v: Double) = (bottom - (v / maxY) * (bottom - top)).toFloat()
        pmax?.let {
            val yl = y(it * lateRatio)
            canvas.drawLine(0f, yl, w, yl, late)
        }
        path.reset(); fillPath.reset()
        points.forEachIndexed { i, (t, v) ->
            val px = x(t); val py = y(v)
            if (i == 0) { path.moveTo(px, py); fillPath.moveTo(px, bottom); fillPath.lineTo(px, py) } else { path.lineTo(px, py); fillPath.lineTo(px, py) }
        }
        fillPath.lineTo(x(points.last().first), bottom); fillPath.close()
        canvas.drawPath(fillPath, area)
        canvas.drawPath(path, line)
        canvas.drawCircle(x(points.last().first), y(points.last().second), dp(7f), dot)
    }
}

/**
 * The navigation route as a line: where the car is, the charging stop if the route has one, the destination,
 * each with the battery level there. No map; the navigation SDK gives places and levels, not geometry.
 */
class RouteStrip @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    /** [value] is the battery level at the point ("78%"), null when it is not known; [warn] marks a level below the reserve. */
    data class Node(val name: String, val value: String?, val warn: Boolean = false)

    private val font = ResourcesCompat.getFont(context, R.font.asta_sans)
    private val text = ContextCompat.getColor(context, R.color.sg_text)
    private val warnColor = ContextCompat.getColor(context, R.color.sg_warn)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.sg_track); strokeWidth = dp(6f); strokeCap = Paint.Cap.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hole = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ContextCompat.getColor(context, R.color.sg_card) }
    private val value = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(40f); typeface = android.graphics.Typeface.create(font, 700, false)
    }
    private val name = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.sg_text_2); textSize = sp(30f); typeface = font
    }

    var nodes: List<Node> = emptyList()
        set(v) { if (field != v) { field = v; contentDescription = v.joinToString(", ") { listOfNotNull(it.name, it.value).joinToString(" ") }; invalidate() } }

    override fun onDraw(canvas: Canvas) {
        if (nodes.size < 2) return
        val r = dp(11f)
        val y = value.textSize + dp(22f)
        val left = r; val right = width - r
        canvas.drawLine(left, y, right, y, line)
        val slot = (width / nodes.size).toFloat()
        nodes.forEachIndexed { i, n ->
            val x = left + (right - left) * i / (nodes.size - 1)
            // First label hangs from the left end, last from the right end, the stop is centered on its dot.
            val align = when (i) { 0 -> Paint.Align.LEFT; nodes.lastIndex -> Paint.Align.RIGHT; else -> Paint.Align.CENTER }
            val tx = when (i) { 0 -> 0f; nodes.lastIndex -> width.toFloat(); else -> x }
            dot.color = if (n.warn) warnColor else text
            canvas.drawCircle(x, y, r, dot)
            if (i != 0) canvas.drawCircle(x, y, r - dp(4f), hole)
            value.textAlign = align; value.color = if (n.warn) warnColor else text
            n.value?.let { canvas.drawText(it, tx, value.textSize, value) }
            name.textAlign = align
            val label = android.text.TextUtils.ellipsize(n.name, android.text.TextPaint(name), slot - dp(16f), android.text.TextUtils.TruncateAt.END).toString()
            canvas.drawText(label, tx, y + r + dp(14f) + name.textSize, name)
        }
    }
}
