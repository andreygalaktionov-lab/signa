package uz.signa.tsd.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View

/**
 * Поверх предпросмотра (макет 5): затемнение вне окна, белые уголки, красная линия скана, которая ходит сверху вниз
 * (единственное место красного), рамки кодов — зелёные (принят), янтарные (найден, но не принят фильтром: ML Kit не
 * сообщает о нечитаемых кодах, поэтому янтарный — это «прочитан, но не код товара»).
 * Точки кодов приходят в прямом кадре анализа; на экран — через [PreviewMapper.Transform].
 */
class OverlayView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    class Marker(val corners: FloatArray, val ok: Boolean)

    private var markers: List<Marker> = emptyList()
    private var crop: FloatArray? = null
    private val path = Path()
    private val dimPath = Path()
    private val density = resources.displayMetrics.density
    private val startMs = SystemClock.uptimeMillis()

    /** Окно видоискателя в пикселях этого вида. */
    val window = RectF()
    var group = true
        set(v) {
            field = v
            layoutWindow()
        }

    /** Линия скана движется (идёт распознавание). */
    var sweeping = true
        set(v) {
            field = v
            invalidate()
        }

    /** Окно поменялось (размер вида или режим) — экран передаёт его потоку анализа. */
    var onWindowChanged: ((RectF, Int, Int) -> Unit)? = null

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * density }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dim = Paint().apply { style = Paint.Style.FILL; color = 0x9907022E.toInt() }
    private val corner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 4f * density; color = WHITE; strokeCap = Paint.Cap.SQUARE
    }
    private val scanLine = Paint().apply { style = Paint.Style.FILL; color = RED }

    /** crop — видимая область кадра в прямых координатах [l, t, r, b]. */
    fun show(markers: List<Marker>, crop: FloatArray?) {
        this.markers = markers
        this.crop = crop
        invalidate()
    }

    fun clear() = show(emptyList(), crop)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutWindow()
    }

    private fun layoutWindow() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val ww: Float
        val wh: Float
        if (group) {
            ww = minOf(w * 0.9f, h * 0.9f)
            wh = ww
        } else {
            ww = w * 0.75f
            wh = minOf(w * 0.5f, h * 0.6f)
        }
        val l = (w - ww) / 2f
        val t = (h - wh) / 2f
        window.set(l, t, l + ww, t + wh)
        dimPath.reset()
        dimPath.fillType = Path.FillType.EVEN_ODD
        dimPath.addRect(0f, 0f, w, h, Path.Direction.CW)
        dimPath.addRect(window, Path.Direction.CW)
        onWindowChanged?.invoke(window, width, height)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (window.isEmpty) return
        canvas.drawPath(dimPath, dim)
        val c = crop
        if (c != null && markers.isNotEmpty()) {
            val t = PreviewMapper.Transform(c, width.toFloat(), height.toFloat())
            for (m in markers) {
                val p = t.map(m.corners)
                path.reset()
                path.moveTo(p[0], p[1])
                var i = 2
                while (i + 1 < p.size) { path.lineTo(p[i], p[i + 1]); i += 2 }
                path.close()
                val color = if (m.ok) GREEN else AMBER
                fill.color = (color and 0x00FFFFFF) or 0x55000000
                stroke.color = color
                canvas.drawPath(path, fill)
                canvas.drawPath(path, stroke)
            }
        }
        drawCorners(canvas)
        val r = window
        val inset = r.width() * 0.06f
        val half = 1f * density
        // Линия ходит вверх-вниз за 2,4 с; на паузе — посередине.
        val y = if (sweeping) {
            val phase = ((SystemClock.uptimeMillis() - startMs) % SWEEP_MS).toFloat() / SWEEP_MS
            val tri = if (phase < 0.5f) phase * 2f else 2f - phase * 2f
            r.top + inset + (r.height() - 2 * inset) * tri
        } else r.centerY()
        canvas.drawRect(r.left + inset, y - half, r.right - inset, y + half, scanLine)
        if (sweeping && isAttachedToWindow) postInvalidateOnAnimation()
    }

    private fun drawCorners(canvas: Canvas) {
        val len = minOf(28f * density, window.width() / 4f)
        val r = window
        canvas.drawLine(r.left, r.top, r.left + len, r.top, corner)
        canvas.drawLine(r.left, r.top, r.left, r.top + len, corner)
        canvas.drawLine(r.right, r.top, r.right - len, r.top, corner)
        canvas.drawLine(r.right, r.top, r.right, r.top + len, corner)
        canvas.drawLine(r.left, r.bottom, r.left + len, r.bottom, corner)
        canvas.drawLine(r.left, r.bottom, r.left, r.bottom - len, corner)
        canvas.drawLine(r.right, r.bottom, r.right - len, r.bottom, corner)
        canvas.drawLine(r.right, r.bottom, r.right, r.bottom - len, corner)
    }

    companion object {
        private const val SWEEP_MS = 2400L
        const val RED = 0xFFE5242B.toInt()
        const val WHITE = 0xFFFFFFFF.toInt()
        const val GREEN = 0xFF2FBF71.toInt()
        const val AMBER = 0xFFF5A623.toInt()
    }
}
