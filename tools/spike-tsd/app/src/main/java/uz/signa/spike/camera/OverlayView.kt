package uz.signa.spike.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Поверх предпросмотра: видоискатель в стиле Signa (затемнение вне окна, белые уголки, красная линия скана) и рамки
 * кодов — зелёные учтённые, голубые новые в этом кадре, красные найдены, но не прочитаны (zxing-cpp).
 * Точки кодов приходят в прямом кадре анализа; на экран — через [PreviewMapper.Transform].
 * Окно: одиночный режим — поменьше по центру, групповой — 90 % ширины, квадрат. Распознаётся только окно.
 */
class OverlayView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    class Marker(val corners: FloatArray, val kind: Int)

    private var markers: List<Marker> = emptyList()
    private var crop: FloatArray? = null
    private var focusX = -1f
    private var focusY = -1f
    private var focusUntil = 0L
    private val path = Path()
    private val dimPath = Path()
    private val density = resources.displayMetrics.density

    /** Окно видоискателя в пикселях этого вида. */
    val window = RectF()
    var group = true
        set(v) {
            field = v
            layoutWindow()
        }

    /** Окно поменялось (размер вида или режим) — экран передаёт его потоку анализа. */
    var onWindowChanged: ((RectF, Int, Int) -> Unit)? = null

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * density }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val focus = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2f * density; color = WHITE
    }
    private val dim = Paint().apply { style = Paint.Style.FILL; color = (INK and 0x00FFFFFF) or 0x99000000.toInt() }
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

    fun showFocus(x: Float, y: Float) {
        focusX = x; focusY = y
        focusUntil = System.currentTimeMillis() + 1200
        invalidate()
        postDelayed({ invalidate() }, 1300)
    }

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
            ww = minOf(w * 0.9f, h * 0.85f)
            wh = ww
        } else {
            ww = w * 0.7f
            wh = minOf(w * 0.45f, h * 0.5f)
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
        drawViewfinder(canvas)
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
                val color = when (m.kind) {
                    KIND_NEW -> 0xFF00E5FF.toInt()
                    KIND_UNREAD -> 0xFFFF1744.toInt()
                    else -> 0xFF00E676.toInt()
                }
                fill.color = (color and 0x00FFFFFF) or 0x55000000
                stroke.color = color
                if (m.kind != KIND_UNREAD) canvas.drawPath(path, fill)
                canvas.drawPath(path, stroke)
            }
        }
        if (focusX >= 0 && System.currentTimeMillis() < focusUntil) canvas.drawCircle(focusX, focusY, 36f * density, focus)
    }

    private fun drawViewfinder(canvas: Canvas) {
        if (window.isEmpty) return
        canvas.drawPath(dimPath, dim)
        val len = minOf(28f * density, window.width() / 4f)
        val r = window
        // Уголки — как в знаке Signa: квадратные концы.
        canvas.drawLine(r.left, r.top, r.left + len, r.top, corner)
        canvas.drawLine(r.left, r.top, r.left, r.top + len, corner)
        canvas.drawLine(r.right, r.top, r.right - len, r.top, corner)
        canvas.drawLine(r.right, r.top, r.right, r.top + len, corner)
        canvas.drawLine(r.left, r.bottom, r.left + len, r.bottom, corner)
        canvas.drawLine(r.left, r.bottom, r.left, r.bottom - len, corner)
        canvas.drawLine(r.right, r.bottom, r.right - len, r.bottom, corner)
        canvas.drawLine(r.right, r.bottom, r.right, r.bottom - len, corner)
        // Красная линия скана — единственный акцент бренда.
        val inset = r.width() * 0.08f
        val cy = r.centerY()
        val half = 1f * density
        canvas.drawRect(r.left + inset, cy - half, r.right - inset, cy + half, scanLine)
    }

    companion object {
        const val KIND_COUNTED = 0
        const val KIND_NEW = 1
        const val KIND_UNREAD = 2

        /** Фирменные цвета Signa (Design/brand/signa/tokens.css). */
        const val INK = 0xFF12161C.toInt()
        const val RED = 0xFFE5242B.toInt()
        const val WHITE = 0xFFFFFFFF.toInt()
    }
}
