package uz.signa.spike.camera

import android.graphics.Rect
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageProxy
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import uz.signa.spike.BuildConfig
import uz.signa.spike.scan.Gs
import zxingcpp.BarcodeReader
import java.io.Closeable

/**
 * Код из кадра. corners — 4 угла [x0, y0, … x3, y3] в прямом кадре (повёрнутом на rotationDegrees, без обрезки);
 * text — после [Gs.normalize]; gs1 — движок сам сообщил, что это GS1 (FNC1 первым символом).
 */
class Hit(val text: String, val format: String, val corners: FloatArray?, val gs1: Boolean) {
    val isDataMatrix: Boolean get() = format == FORMAT_DM
}

/** Итог кадра: прочитанные коды и рамки найденных, но не прочитанных (только zxing-cpp). */
class Decoded(val hits: List<Hit>, val unread: List<FloatArray>)

const val FORMAT_DM = "DATA_MATRIX"

/**
 * Движок распознавания. Вызывается только с потока анализа (один поток), блокирующе: кадр держится до конца
 * распознавания, CameraX тем временем выбрасывает лишние кадры (STRATEGY_KEEP_ONLY_LATEST).
 */
interface DecodeEngine : Closeable {
    val id: String
    val label: String
    fun decode(image: ImageProxy, group: Boolean, tryHarder: Boolean): Decoded
}

/** Текст DataMatrix: если в строке GS потерян, а в байтах он есть — берём байты (ISO-8859-1, как у сканеров). */
internal fun pickText(text: String?, bytes: ByteArray?): String {
    val t = text.orEmpty()
    if (t.indexOf(Gs.GS) < 0 && bytes != null && bytes.any { it.toInt() == 0x1D }) {
        return String(bytes, Charsets.ISO_8859_1)
    }
    return t
}

/**
 * Google ML Kit Barcode Scanning, модель внутри APK (com.google.mlkit:barcode-scanning) — работает без Google Play
 * Services. Принимает кадр целиком (media Image) с поворотом; координаты — в прямом кадре.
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

    @androidx.annotation.OptIn(markerClass = [ExperimentalGetImage::class])
    override fun decode(image: ImageProxy, group: Boolean, tryHarder: Boolean): Decoded {
        val media = image.image ?: return Decoded(emptyList(), emptyList())
        val input = InputImage.fromMediaImage(media, image.imageInfo.rotationDegrees)
        val list = Tasks.await((if (group) this.group else single).process(input))
        val hits = ArrayList<Hit>(list.size)
        for (b in list) {
            val fmt = formatName(b.format)
            val raw = if (b.format == Barcode.FORMAT_DATA_MATRIX) pickText(b.rawValue, b.rawBytes) else b.rawValue.orEmpty()
            if (raw.isEmpty()) continue
            val corners = b.cornerPoints?.takeIf { it.size == 4 }?.let { p ->
                floatArrayOf(p[0].x.toFloat(), p[0].y.toFloat(), p[1].x.toFloat(), p[1].y.toFloat(),
                    p[2].x.toFloat(), p[2].y.toFloat(), p[3].x.toFloat(), p[3].y.toFloat())
            }
            // ML Kit признак GS1 не отдаёт; FNC1 в начале у него не виден — судим по содержимому (тип не GS1).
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
    }
}

/**
 * zxing-cpp (обёртка io.github.zxing-cpp:android, нативная библиотека). Читает только яркость (плоскость Y).
 * Текст — TextMode.PLAIN: FNC1 внутри данных приходит как GS (0x1D), ведущий FNC1 — признаком contentType = GS1.
 * Групповой режим: только DataMatrix, без уменьшения кадра (мелкие коды), returnErrors — рамки нечитаемых.
 */
class ZxingEngine : DecodeEngine {
    override val id = ID
    override val label = "zxing-cpp ${BuildConfig.ZXING_VERSION}"

    private val reader = BarcodeReader()
    private var lastKey = ""

    override fun decode(image: ImageProxy, group: Boolean, tryHarder: Boolean): Decoded {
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
                maxNumberOfSymbols = if (group) 255 else 1,
                returnErrors = group,
                textMode = BarcodeReader.TextMode.PLAIN,
            )
        }
        // Весь кадр, а не видимая область ViewPort: коды у края тоже считаются.
        val visible = Rect(image.cropRect)
        image.setCropRect(Rect(0, 0, image.width, image.height))
        val results = try { reader.read(image) } finally { image.setCropRect(visible) }
        val hits = ArrayList<Hit>(results.size)
        var unread: MutableList<FloatArray>? = null
        for (r in results) {
            val p = r.position
            val corners = floatArrayOf(
                p.topLeft.x.toFloat(), p.topLeft.y.toFloat(), p.topRight.x.toFloat(), p.topRight.y.toFloat(),
                p.bottomRight.x.toFloat(), p.bottomRight.y.toFloat(), p.bottomLeft.x.toFloat(), p.bottomLeft.y.toFloat(),
            )
            if (r.error != null && r.error!!.type != BarcodeReader.ErrorType.NONE) {
                (unread ?: ArrayList<FloatArray>().also { unread = it }).add(corners)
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
