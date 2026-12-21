package uz.signa.spike.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import uz.signa.spike.R
import uz.signa.spike.report.ReportKind
import uz.signa.spike.report.ReportServer
import uz.signa.spike.scan.Gs
import uz.signa.spike.scan.ParsedScan
import uz.signa.spike.scan.Presets
import uz.signa.spike.scan.WedgeCode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Диагностика сканера: живой журнал всего, что пришло — рассылки (действие, категории, все extras с типами,
 * byte[] в hex), нажатия клавиш, собранные «клавиатурой» коды, текст в поле ввода (режим «Фокус»).
 * Журнал сохраняется в файл (папка приложения на внешнем хранилище) и отправляется текстом через «Поделиться».
 */
class DiagnosticsActivity : ScanActivity() {
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var feedback: Feedback
    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_diagnostics)
        findViewById<View>(R.id.root).padForSystemBars()
        feedback = Feedback(this)
        logView = findViewById(R.id.log)
        scroll = findViewById(R.id.scroll)
        findViewById<TextView>(R.id.device).text = DeviceInfo.describe(this)
        if (DiagLog.isEmpty()) {
            DiagLog.add(DeviceInfo.describe(this))
            DiagLog.add(getString(R.string.diag_hint))
        }
        logView.text = DiagLog.text()

        val field = findViewById<EditText>(R.id.field)
        field.showSoftInputOnFocus = false
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!s.isNullOrEmpty()) log("FIELD text=\"${Gs.visible(s.toString())}\" len=${s.length}")
            }
        })

        findViewById<View>(R.id.save).setOnClickListener { save() }
        findViewById<View>(R.id.share).setOnClickListener {
            ReportIo.share(this, getString(R.string.diag_title), DiagLog.text())
        }
        findViewById<View>(R.id.clear).setOnClickListener {
            DiagLog.clear()
            DiagLog.add(DeviceInfo.describe(this))
            logView.text = DiagLog.text()
            field.text.clear()
        }
        findViewById<View>(R.id.send).setOnClickListener { v ->
            val text = ReportServer.withHeader(this, ReportKind.DIAG, DiagLog.text())
            ReportSend.send(this, v, null, ReportKind.DIAG) { text }
        }
        findViewById<View>(R.id.idata).setOnClickListener {
            sendIdataBroadcastMode()
            log("SENT iData ${uz.signa.spike.scan.IdataIntents.OUTPUT}=1, ${uz.signa.spike.scan.IdataIntents.ENABLE}=true")
            Toast.makeText(this, R.string.idata_sent, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        feedback.release()
        super.onDestroy()
    }

    private fun save() {
        val f = ReportIo.save(this, "scan-diag", DiagLog.text())
        Toast.makeText(
            this,
            if (f != null) getString(R.string.saved_format, f.absolutePath) else getString(R.string.save_failed),
            Toast.LENGTH_LONG,
        ).show()
    }

    private fun log(line: String) {
        val entry = "[${time.format(Date())}] $line"
        DiagLog.add(entry)
        logView.append(entry)
        logView.append("\n")
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    override fun onScan(code: String, source: String, t0Nanos: Long) {
        log("SCAN accepted code=\"${Gs.visible(code)}\" len=${code.length} via $source")
        feedback.ok()
    }

    override fun onDuplicate(code: String, source: String) {
        log("DUPLICATE (<300 ms) ignored code=\"${Gs.visible(code)}\" via $source")
    }

    override fun onRawIntent(intent: Intent, extras: Map<String, Any?>, parsed: ParsedScan?) {
        val b = StringBuilder("INTENT action=${intent.action}")
        intent.categories?.let { b.append(" categories=").append(it.joinToString(",")) }
        intent.`package`?.let { b.append(" package=").append(it) }
        b.append(" flags=0x").append(Integer.toHexString(intent.flags))
        if (extras.isEmpty()) b.append("\n  (no extras)")
        for ((k, v) in extras) b.append("\n  ").append(k).append(" ").append(ExtraFormat.describe(v))
        b.append("\n  → ").append(
            if (parsed == null) "NOT PARSED (no known key)"
            else "preset=${parsed.presetId} key=${parsed.key} code=\"${Gs.visible(parsed.raw)}\""
        )
        log(b.toString())
    }

    override fun onRawKey(e: KeyEvent) {
        val action = when (e.action) {
            KeyEvent.ACTION_DOWN -> "DOWN"
            KeyEvent.ACTION_UP -> "UP"
            else -> "MULTIPLE"
        }
        val uc = e.unicodeChar
        val ch = if (uc >= 0x20) "'${uc.toChar()}'" else "0x" + Integer.toHexString(uc)
        val dev = e.device
        @Suppress("DEPRECATION")
        val chars = if (e.action == KeyEvent.ACTION_MULTIPLE && e.characters != null) " chars=\"${Gs.visible(e.characters)}\"" else ""
        log(
            "KEY $action ${KeyEvent.keyCodeToString(e.keyCode)}(${e.keyCode}) scan=${e.scanCode} char=$ch$chars " +
                "meta=0x${Integer.toHexString(e.metaState)} rep=${e.repeatCount} dev=${e.deviceId}" +
                (dev?.let { " \"${it.name}\" src=0x${Integer.toHexString(e.source)}${if (it.isVirtual) " virtual" else ""}" } ?: "") +
                (if (dev?.supportsSource(InputDevice.SOURCE_KEYBOARD) == true) " kbd" else "")
        )
    }

    override fun onWedgeCode(c: WedgeCode, code: String) {
        log("WEDGE end=${c.end} fast=${c.fast} ctrlGs=${c.ctrlGs} raw=\"${Gs.visible(c.raw)}\" → \"${Gs.visible(code)}\"")
    }
}

/** Журнал диагностики — живёт, пока жив процесс (переживает повторное открытие экрана). */
object DiagLog {
    private const val MAX_CHARS = 400_000
    private val sb = StringBuilder()

    fun add(line: String) {
        sb.append(line).append('\n')
        if (sb.length > MAX_CHARS) sb.delete(0, sb.length - MAX_CHARS)
    }

    fun text(): String = sb.toString()
    fun isEmpty() = sb.isEmpty()
    fun clear() = sb.setLength(0)
}

/** Значение extra для журнала: тип и значение; byte[] — hex и ASCII. */
object ExtraFormat {
    fun describe(v: Any?): String = when (v) {
        null -> "(null)"
        is String -> "(String) = \"${Gs.visible(v)}\" len=${v.length}"
        is CharSequence -> "(${v.javaClass.simpleName}) = \"${Gs.visible(v.toString())}\""
        is ByteArray -> "(byte[${v.size}]) = ${hex(v)} | ascii \"${ascii(v)}\""
        is Array<*> -> "(${v.javaClass.componentType?.simpleName}[${v.size}]) = [" + v.joinToString(", ") { describe(it) } + "]"
        is Collection<*> -> "(${v.javaClass.simpleName} size=${v.size}) = [" + v.joinToString(", ") { describe(it) } + "]"
        is IntArray -> "(int[${v.size}]) = ${v.joinToString(",")}"
        else -> "(${v.javaClass.simpleName}) = $v"
    }

    private fun hex(b: ByteArray): String {
        val n = minOf(b.size, 512)
        val s = StringBuilder(n * 3)
        for (i in 0 until n) s.append(String.format(Locale.ROOT, "%02X ", b[i].toInt() and 0xFF))
        if (b.size > n) s.append("…")
        return s.toString().trimEnd()
    }

    private fun ascii(b: ByteArray): String = Gs.visible(String(CharArray(minOf(b.size, 512)) { (b[it].toInt() and 0xFF).toChar() }))
}

/** Сведения об устройстве для журнала и отчёта (технические, не переводятся). */
object DeviceInfo {
    fun describe(ctx: android.content.Context): String {
        val dm = ctx.resources.displayMetrics
        val preset = Presets.byMaker(Build.MANUFACTURER, Build.BRAND, Build.MODEL)
        return "${Build.MANUFACTURER} / ${Build.BRAND} / ${Build.MODEL} (device=${Build.DEVICE}, product=${Build.PRODUCT})\n" +
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), build ${Build.DISPLAY}\n" +
            "screen ${dm.widthPixels}x${dm.heightPixels} px, ${dm.densityDpi} dpi, density ${dm.density}\n" +
            "preset by maker: ${preset?.id ?: "-"}; listening ${Presets.actions().size} actions\n" +
            "page size ${pageSize()} B, ${if (android.os.Process.is64Bit()) "64" else "32"}-bit process, ABIs ${Build.SUPPORTED_ABIS.joinToString(",")}"
    }

    /** Размер страницы памяти: 4096 или 16384 (новые устройства с 16 КБ страницами). */
    fun pageSize(): Long = try {
        android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE)
    } catch (e: Exception) { -1 }
}
