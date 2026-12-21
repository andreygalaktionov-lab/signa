package uz.signa.tsd.camera

import android.graphics.Rect
import androidx.camera.core.ImageProxy
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.io.Closeable

/** Код из кадра. corners — 4 угла [x0, y0, … x3, y3] в прямом кадре (весь кадр); text — как отдал движок. */
class Hit(val text: String, val format: String, val corners: FloatArray?) {
    fun centerX(): Float = corners?.let { (it[0] + it[2] + it[4] + it[6]) / 4f } ?: 0f
    fun centerY(): Float = corners?.let { (it[1] + it[3] + it[5] + it[7]) / 4f } ?: 0f
}

/** Текст DataMatrix: если в строке GS потерян, а в байтах он есть — берём байты (ISO-8859-1, как у сканеров). */
internal fun pickText(text: String?, bytes: ByteArray?): String {
    val t = text.orEmpty()
    if (t.indexOf('\u001D') < 0 && bytes != null && bytes.any { it.toInt() == 0x1D }) return String(bytes, Charsets.ISO_8859_1)
    return t
}

/**
 * Google ML Kit Barcode Scanning 17.3.0, модель внутри APK — работает без Google Play Services (порт MlKitEngine
 * пробника). Распознаётся только окно видоискателя: оно копируется в NV21 (только яркость, цвет — серый 128).
 * Групповой режим — только DataMatrix (коды маркировки), одиночный — ещё EAN/UPC, Code128, ITF и QR (QR нужен, чтобы
 * объяснить отказ «QR со ссылкой»). Вызывается только с потока анализа.
 * ML Kit отдаёт DataMatrix GS1 с ведущим GS — его снимает Gs.normalize.
 */
class MlKitEngine : Closeable {
    private val group: BarcodeScanner = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_DATA_MATRIX).build(),
    )
    private val single: BarcodeScanner by lazy {
        BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder().setBarcodeFormats(
                Barcode.FORMAT_DATA_MATRIX, Barcode.FORMAT_EAN_13, Barcode.FORMAT_EAN_8, Barcode.FORMAT_UPC_A,
                Barcode.FORMAT_UPC_E, Barcode.FORMAT_CODE_128, Barcode.FORMAT_ITF, Barcode.FORMAT_QR_CODE,
            ).build(),
        )
    }
    private var nv21 = ByteArray(0)

    /** roi — окно в координатах буфера (края чётные), roiUpright — то же окно в прямом кадре. */
    fun decode(image: ImageProxy, roi: Rect, roiUpright: FloatArray, groupMode: Boolean): List<Hit> {
        val w = roi.width()
        val h = roi.height()
        val size = w * h * 3 / 2
        if (nv21.size != size) nv21 = ByteArray(size).also { java.util.Arrays.fill(it, w * h, size, 128.toByte()) }
        val plane = image.planes[0]
        val buf = plane.buffer.duplicate()
        val stride = plane.rowStride
        for (r in 0 until h) {
            buf.position((roi.top + r) * stride + roi.left)
            buf.get(nv21, r * w, w)
        }
        val input = InputImage.fromByteArray(nv21, w, h, image.imageInfo.rotationDegrees, InputImage.IMAGE_FORMAT_NV21)
        val list = Tasks.await((if (groupMode) group else single).process(input))
        val hits = ArrayList<Hit>(list.size)
        for (b in list) {
            val raw = if (b.format == Barcode.FORMAT_DATA_MATRIX) pickText(b.rawValue, b.rawBytes) else b.rawValue.orEmpty()
            if (raw.isEmpty()) continue
            val corners = b.cornerPoints?.takeIf { it.size == 4 }?.let { p ->
                floatArrayOf(
                    p[0].x + roiUpright[0], p[0].y + roiUpright[1], p[1].x + roiUpright[0], p[1].y + roiUpright[1],
                    p[2].x + roiUpright[0], p[2].y + roiUpright[1], p[3].x + roiUpright[0], p[3].y + roiUpright[1],
                )
            }
            hits += Hit(raw, formatName(b.format), corners)
        }
        return hits
    }

    override fun close() {
        group.close()
        single.close()
    }

    companion object {
        fun formatName(f: Int) = when (f) {
            Barcode.FORMAT_DATA_MATRIX -> "DATA_MATRIX"
            Barcode.FORMAT_EAN_13 -> "EAN_13"
            Barcode.FORMAT_EAN_8 -> "EAN_8"
            Barcode.FORMAT_UPC_A -> "UPC_A"
            Barcode.FORMAT_UPC_E -> "UPC_E"
            Barcode.FORMAT_CODE_128 -> "CODE_128"
            Barcode.FORMAT_ITF -> "ITF"
            Barcode.FORMAT_QR_CODE -> "QR_CODE"
            else -> "F$f"
        }
    }
}
