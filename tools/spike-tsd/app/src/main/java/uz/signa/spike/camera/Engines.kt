package uz.signa.spike.camera

import android.graphics.Rect
import androidx.camera.core.ImageProxy
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import uz.signa.spike.BuildConfig
import uz.signa.spike.scan.Gs
import uz.signa.spike.ui.DeviceInfo
import zxingcpp.BarcodeReader
import java.io.Closeable

/**
 * Код из кадра. corners — 4 угла [x0, y0, … x3, y3] в прямом кадре (повёрнутом на rotationDegrees, весь кадр);
 * text — после [Gs.normalize]; gs1 — движок сам сообщил, что это GS1 (FNC1 первым символом).
 */
class Hit(val text: String, val format: String, val corners: FloatArray?, val gs1: Boolean) {
    val isDataMatrix: Boolean get() = format == FORMAT_DM

    fun centerX(): Float = corners?.let { (it[0] + it[2] + it[4] + it[6]) / 4f } ?: 0f
    fun centerY(): Float = corners?.let { (it[1] + it[3] + it[5] + it[7]) / 4f } ?: 0f
}

/** Итог кадра: прочитанные коды и рамки найденных, но не прочитанных (только zxing-cpp). */
class Decoded(val hits: List<Hit>, val unread: List<FloatArray>)

const val FORMAT_DM = "DATA_MATRIX"

/**
 * Движок распознавания. Вызывается только с потока анализа (один поток), блокирующе: кадр держится до конца
 * распознавания, CameraX тем временем выбрасывает лишние кадры (STRATEGY_KEEP_ONLY_LATEST).
 * Распознаётся только окно [roi] (координаты буфера, края чётные); [roiUpright] — то же окно в прямом кадре
 * (на него сдвигаются координаты результата).
 */
interface DecodeEngine : Closeable {
    val id: String
    val label: String
    fun decode(image: ImageProxy, roi: Rect, roiUpright: FloatArray, group: Boolean, tryHarder: Boolean): Decoded
}

/** Текст DataMatrix: если в строке GS потерян, а в байтах он есть — берём байты (ISO-8859-1, как у сканеров). */
internal fun pickText(text: String?, bytes: ByteArray?): String {
    val t = text.orEmpty()
    if (t.indexOf(Gs.GS) < 0 && bytes != null && bytes.any { it.toInt() == 0x1D }) {
        return String(bytes, Charsets.ISO_8859_1)
    }
    return t
}

private fun shift(c: FloatArray, dx: Float, dy: Float): FloatArray {
    for (i in c.indices) c[i] += if (i % 2 == 0) dx else dy
    return c
}

/**
 * Google ML Kit Barcode Scanning, модель внутри APK (com.google.mlkit:barcode-scanning) — работает без Google Play
 * Services. Окно кадра копируется в NV21 (только яркость, цвет — серый 128): ML Kit не умеет обрезку media Image.
 */
class MlKitEngine : DecodeEngine {
    override val id = ID
    override val label = "ML Kit ${BuildConfig.MLKIT_VERSION}"

    private val group: BarcodeScanner = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_DATA_MATRIX).build()
    )
    private val single: BarcodeScanner by lazy {
        BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder().setBarcodeFormats(
                Barcode.FORMAT_DATA_MATRIX, Barcode.FORMAT_EAN_13, Barcode.FORMAT_EAN_8, Barcode.FORMAT_CODE_128, Barcode.FORMAT_QR_CODE,
            ).build()
        )
    }
    private var nv21 = ByteArray(0)

    override fun decode(image: ImageProxy, roi: Rect, roiUpright: FloatArray, group: Boolean, tryHarder: Boolean): Decoded {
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
        val list = Tasks.await((if (group) this.group else single).process(input))
        val hits = ArrayList<Hit>(list.size)
        for (b in list) {
            val fmt = formatName(b.format)
            val raw = if (b.format == Barcode.FORMAT_DATA_MATRIX) pickText(b.rawValue, b.rawBytes) else b.rawValue.orEmpty()
            if (raw.isEmpty()) continue
            val corners = b.cornerPoints?.takeIf { it.size == 4 }?.let { p ->
                shift(floatArrayOf(p[0].x.toFloat(), p[0].y.toFloat(), p[1].x.toFloat(), p[1].y.toFloat(),
                    p[2].x.toFloat(), p[2].y.toFloat(), p[3].x.toFloat(), p[3].y.toFloat()), roiUpright[0], roiUpright[1])
            }
            // ML Kit признак GS1 не отдаёт — судим по содержимому.
            hits += Hit(Gs.normalize(raw), fmt, corners, false)
        }
        return Decoded(hits, emptyList())
    }

    override fun close() {
        group.close()
        single.close()
    }

    private fun formatName(f: Int) = when (f) {
        Barcode.FORMAT_DATA_MATRIX -> FORMAT_DM
        Barcode.FORMAT_EAN_13 -> "EAN_13"
        Barcode.FORMAT_EAN_8 -> "EAN_8"
        Barcode.FORMAT_CODE_128 -> "CODE_128"
        Barcode.FORMAT_QR_CODE -> "QR_CODE"
        else -> "F$f"
    }

    companion object {
        const val ID = "mlkit"

        /**
         * Проверка ELF (0.3.0): arm64-библиотека ML Kit выровнена на 16 КБ, armeabi-v7a — на 4 КБ. Устройства с
         * 16 КБ страницами 64-битные, так что это теоретический случай: 32-битный процесс на 16 КБ странице.
         */
        fun unsupportedOnThisDevice(): Boolean = DeviceInfo.pageSize() > 4096 && !android.os.Process.is64Bit()
    }
}

/**
 * zxing-cpp (обёртка io.github.zxing-cpp:android, нативная библиотека). Читает только яркость (плоскость Y), окно —
 * через cropRect кадра (без копирования). Текст — TextMode.PLAIN: FNC1 внутри данных приходит как GS (0x1D),
 * ведущий FNC1 — признаком contentType = GS1. Групповой режим: только DataMatrix, без уменьшения кадра (мелкие
 * коды), returnErrors — рамки нечитаемых.
 */
class ZxingEngine : DecodeEngine {
    override val id = ID
    override val label = "zxing-cpp ${BuildConfig.ZXING_VERSION}"

    private val reader = BarcodeReader()
    private var lastKey = ""

    override fun decode(image: ImageProxy, roi: Rect, roiUpright: FloatArray, group: Boolean, tryHarder: Boolean): Decoded {
        val key = "$group/$tryHarder"
        if (key != lastKey) {
            lastKey = key
            reader.options = BarcodeReader.Options(
                formats = if (group) setOf(BarcodeReader.Format.DATA_MATRIX) else setOf(
                    BarcodeReader.Format.DATA_MATRIX, BarcodeReader.Format.EAN_13, BarcodeReader.Format.EAN_8,
                    BarcodeReader.Format.CODE_128, BarcodeReader.Format.QR_CODE,
                ),
                tryHarder = tryHarder,
                tryRotate = !group, // линейные коды в одиночном режиме — в любой ориентации; DataMatrix и так
                tryInvert = false,
                tryDownscale = !group,
                maxNumberOfSymbols = if (group) 255 else 4,
                returnErrors = group,
                textMode = BarcodeReader.TextMode.PLAIN,
            )
        }
        val visible = Rect(image.cropRect)
        image.setCropRect(roi)
        val results = try { reader.read(image) } finally { image.setCropRect(visible) }
        val dx = roiUpright[0]
        val dy = roiUpright[1]
        val hits = ArrayList<Hit>(results.size)
        var unread: MutableList<FloatArray>? = null
        for (r in results) {
            val p = r.position
            val corners = shift(floatArrayOf(
                p.topLeft.x.toFloat(), p.topLeft.y.toFloat(), p.topRight.x.toFloat(), p.topRight.y.toFloat(),
                p.bottomRight.x.toFloat(), p.bottomRight.y.toFloat(), p.bottomLeft.x.toFloat(), p.bottomLeft.y.toFloat(),
            ), dx, dy)
            val err = r.error
            if (err != null && err.type != BarcodeReader.ErrorType.NONE) {
                if (unread == null) unread = ArrayList()
                unread.add(corners)
                continue
            }
            val fmt = if (r.format == BarcodeReader.Format.DATA_MATRIX) FORMAT_DM else r.format.name
            val raw = if (r.format == BarcodeReader.Format.DATA_MATRIX) pickText(r.text, r.bytes) else r.text.orEmpty()
            if (raw.isEmpty()) continue
            hits += Hit(Gs.normalize(raw), fmt, corners, r.contentType == BarcodeReader.ContentType.GS1)
        }
        return Decoded(hits, unread ?: emptyList())
    }

    override fun close() {}

    companion object {
        const val ID = "zxing"
    }
}
