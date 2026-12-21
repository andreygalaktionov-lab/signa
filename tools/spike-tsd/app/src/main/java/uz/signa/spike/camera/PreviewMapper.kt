package uz.signa.spike.camera

/**
 * Координаты кадра анализа → координаты экрана предпросмотра. Без Android-классов (проверяется JVM-тестами).
 *
 * Оба движка отдают точки в «прямом» кадре (уже повёрнутом на rotationDegrees, весь кадр без обрезки).
 * Preview и ImageAnalysis привязаны с общим ViewPort (размер PreviewView), поэтому cropRect кадра анализа — ровно
 * видимая на экране область (в координатах буфера сенсора, до поворота). Её поворачиваем в «прямые» координаты и
 * растягиваем на вид как FILL_CENTER: общий масштаб max(sx, sy), лишнее обрезается по центру.
 */
object PreviewMapper {
    /** Поворот точки буфера (ширина w, высота h) по часовой на rot (0/90/180/270) → прямые координаты. */
    fun rotatePoint(x: Float, y: Float, w: Int, h: Int, rot: Int): FloatArray = when (norm(rot)) {
        90 -> floatArrayOf(h - y, x)
        180 -> floatArrayOf(w - x, h - y)
        270 -> floatArrayOf(y, w - x)
        else -> floatArrayOf(x, y)
    }

    /** Прямоугольник буфера [l, t, r, b] → прямые координаты [l, t, r, b]. */
    fun rotateRect(rect: FloatArray, w: Int, h: Int, rot: Int): FloatArray {
        val a = rotatePoint(rect[0], rect[1], w, h, rot)
        val b = rotatePoint(rect[2], rect[3], w, h, rot)
        return floatArrayOf(minOf(a[0], b[0]), minOf(a[1], b[1]), maxOf(a[0], b[0]), maxOf(a[1], b[1]))
    }

    /** Размер прямого кадра: на 90/270 ширина и высота меняются местами. */
    fun uprightSize(w: Int, h: Int, rot: Int): IntArray = if (norm(rot) % 180 == 90) intArrayOf(h, w) else intArrayOf(w, h)

    private fun norm(rot: Int) = ((rot % 360) + 360) % 360

    /** Отображение видимой области [crop] (прямые координаты) на вид vw×vh по правилу FILL_CENTER. */
    class Transform(crop: FloatArray, vw: Float, vh: Float) {
        private val cl = crop[0]
        private val ct = crop[1]
        val scale: Float
        private val ox: Float
        private val oy: Float

        init {
            val cw = (crop[2] - crop[0]).coerceAtLeast(1f)
            val ch = (crop[3] - crop[1]).coerceAtLeast(1f)
            scale = maxOf(vw / cw, vh / ch)
            ox = (vw - cw * scale) / 2f
            oy = (vh - ch * scale) / 2f
        }

        fun x(px: Float) = (px - cl) * scale + ox
        fun y(py: Float) = (py - ct) * scale + oy

        /** Точки [x0, y0, x1, y1, …] → новые координаты экрана. */
        fun map(points: FloatArray): FloatArray = FloatArray(points.size) { i -> if (i % 2 == 0) x(points[i]) else y(points[i]) }
    }
}
