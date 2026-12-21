package uz.signa.spike.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

/**
 * Рамки кодов поверх предпросмотра: зелёные — учтённые, голубые — новые в этом кадре, красные — найдены, но не
 * прочитаны (zxing-cpp). Точки приходят в прямом кадре анализа; на экран — через [PreviewMapper.Transform].
 */
class OverlayView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    class Marker(val corners: FloatArray, val kind: Int)

    private var markers: List<Marker> = emptyList()
    private var crop: FloatArray? = null
    private var focusX = -1f
    private var focusY = -1f
    private var focusUntil = 0L
    private val path = Path()
    private val density = resources.displayMetrics.density

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * density }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val focus = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2f * density; color = Color.WHITE
    }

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

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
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

    companion object {
        const val KIND_COUNTED = 0
        const val KIND_NEW = 1
        const val KIND_UNREAD = 2
    }
}
