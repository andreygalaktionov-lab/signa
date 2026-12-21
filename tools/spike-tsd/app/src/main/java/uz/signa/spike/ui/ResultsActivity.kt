package uz.signa.spike.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import uz.signa.spike.BuildConfig
import uz.signa.spike.R
import uz.signa.spike.metrics.Histogram
import uz.signa.spike.metrics.Metrics
import uz.signa.spike.report.Logcat
import uz.signa.spike.report.ReportKind
import uz.signa.spike.report.ReportServer
import uz.signa.spike.report.SendResult
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Результаты замеров: текст отчёта, сохранить в файл, поделиться, отправить на сервер, сбросить. */
class ResultsActivity : AppCompatActivity() {
    private lateinit var report: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_results)
        findViewById<View>(R.id.root).padForSystemBars()
        report = findViewById(R.id.report)
        findViewById<View>(R.id.save).setOnClickListener {
            val f = ReportIo.save(this, "spike-report", Report.build(this))
            Toast.makeText(
                this,
                if (f != null) getString(R.string.saved_format, f.absolutePath) else getString(R.string.save_failed),
                Toast.LENGTH_LONG,
            ).show()
        }
        findViewById<View>(R.id.share).setOnClickListener {
            ReportIo.share(this, getString(R.string.results_title), Report.build(this))
        }
        val status = findViewById<TextView>(R.id.send_status)
        findViewById<View>(R.id.send).setOnClickListener { v ->
            // Отчёт собирается здесь (главный поток: Metrics и строки ресурсов), шапка с устройством — тоже.
            val text = ReportServer.withHeader(this, ReportKind.RESULTS, Report.build(this))
            ReportSend.send(this, v, status, ReportKind.RESULTS) { text }
        }
        findViewById<View>(R.id.send_log).setOnClickListener { v ->
            val head = ReportServer.withHeader(this, ReportKind.LOG, "")
            ReportSend.send(this, v, status, ReportKind.LOG) { head + Logcat.dump() }
        }
        findViewById<View>(R.id.reset).setOnClickListener {
            Metrics.resetScans()
            report.text = Report.build(this)
        }
    }

    override fun onResume() {
        super.onResume()
        report.text = Report.build(this)
    }
}

/** Текст отчёта: подписи — из ресурсов (язык приложения), значения — технические. */
object Report {
    fun build(ctx: Context): String {
        val b = StringBuilder()
        fun section(title: Int) = b.append("\n== ").append(ctx.getString(title)).append(" ==\n")
        val none = ctx.getString(R.string.r_none)

        b.append("Signa spike TSD — ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())).append('\n')
        section(R.string.r_device)
        b.append(DeviceInfo.describe(ctx)).append('\n')

        section(R.string.r_build)
        b.append("${BuildConfig.VERSION_NAME} ${if (BuildConfig.DEBUG) "DEBUG" else "release"}; ")
            .append("AGP ${BuildConfig.AGP}, Kotlin ${BuildConfig.KOTLIN}, Compose BOM ${BuildConfig.COMPOSE_BOM}, ")
            .append("CameraX ${BuildConfig.CAMERAX}, ML Kit ${BuildConfig.MLKIT_VERSION}, zxing-cpp ${BuildConfig.ZXING_VERSION}\n")
        if (BuildConfig.DEBUG) b.append(ctx.getString(R.string.debug_warning)).append('\n')
        b.append(ctx.getString(R.string.r_db)).append(": ").append(Metrics.dbInfo ?: none).append('\n')

        Metrics.previousExit?.let {
            section(R.string.r_prev_exit)
            b.append(it)
        }

        section(R.string.r_cold_start)
        b.append(Metrics.coldStartMs?.let { "$it ms" } ?: none)
        Metrics.coldStartRequestedMs?.let { b.append(" (requested→frame: $it ms)") }
        b.append('\n')

        section(R.string.r_screen_open)
        if (Metrics.screenOpenMs.isEmpty()) b.append(none).append('\n')
        for ((ui, list) in Metrics.screenOpenMs) b.append("$ui: ${list.joinToString(", ")} ms\n")

        section(R.string.r_memory)
        if (Metrics.memory.isEmpty()) b.append(none).append('\n')
        for ((ui, m) in Metrics.memory) {
            b.append("$ui: PSS ${m.totalPssKb / 1024} MB; Java heap used ${m.javaHeapUsedKb / 1024} MB; ")
                .append("PSS java-heap ${m.javaHeapPssKb ?: "?"} KB, native-heap ${m.nativeHeapPssKb ?: "?"} KB\n")
        }

        section(R.string.r_latency)
        b.append(ctx.getString(R.string.r_budget)).append('\n')
        hist(b, Metrics.latency, none)

        section(R.string.r_persist)
        hist(b, Metrics.persist, none)

        section(R.string.r_counts)
        b.append("unknown=${Metrics.unknown} duplicates=${Metrics.duplicates} markDuplicates=${Metrics.markDuplicates} persistErrors=${Metrics.persistErrors}\n")

        section(R.string.r_camera)
        if (Metrics.camInfo.isEmpty() && Metrics.camSessions.isEmpty()) b.append(none).append('\n')
        for ((k, v) in Metrics.camInfo) b.append(k).append(": ").append(v).append('\n')
        for ((i, s) in Metrics.camSessions.withIndex()) b.append('#').append(i + 1).append(' ').append(s.describe()).append('\n')
        return b.toString()
    }

    private fun hist(b: StringBuilder, map: Map<String, Histogram>, none: String) {
        val rows = map.mapNotNull { (k, h) -> h.summary()?.let { k to it } }
        if (rows.isEmpty()) b.append(none).append('\n')
        for ((k, s) in rows) {
            b.append(String.format(Locale.ROOT, "%-26s n=%-5d p50=%6s p95=%6s max=%7s ms\n", k, s.count, s.ms(s.p50), s.ms(s.p95), s.ms(s.max)))
        }
    }
}

/** Сохранение текста в папку приложения на внешнем хранилище и отправка через «Поделиться». */
object ReportIo {
    /** Текст в EXTRA_TEXT ограничен (Binder ~1 МБ): отправляется хвост. */
    private const val SHARE_MAX_CHARS = 200_000

    fun save(ctx: Context, prefix: String, text: String): File? = try {
        val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        val name = "$prefix-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())}.txt"
        File(dir, name).apply { writeText(text) }
    } catch (e: Exception) {
        Log.e("signa", "save failed", e)
        null
    }

    fun share(ctx: Context, subject: String, text: String) {
        val body = if (text.length > SHARE_MAX_CHARS) text.takeLast(SHARE_MAX_CHARS) else text
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, subject)
            .putExtra(Intent.EXTRA_TEXT, body)
        ctx.startActivity(Intent.createChooser(send, ctx.getString(R.string.share_title)))
    }
}

/** Отправка с экрана: кнопка выключена на время запроса, итог — в строку статуса (или всплывающим сообщением). */
object ReportSend {
    fun send(activity: AppCompatActivity, button: View, status: TextView?, kind: String, body: () -> String) {
        if (ReportServer.url(activity) == null) {
            Toast.makeText(activity, R.string.rep_not_configured, Toast.LENGTH_LONG).show()
            activity.startActivity(Intent(activity, ReportServerActivity::class.java))
            return
        }
        button.isEnabled = false
        status?.visibility = View.VISIBLE
        status?.text = activity.getString(R.string.rep_sending)
        ReportServer.sendAsync(activity, kind, body) { r ->
            button.isEnabled = true
            val msg = ReportServer.describe(activity, r)
            if (status != null) {
                status.text = msg
                status.setTextColor(if (r is SendResult.Ok) 0xFF0D47A1.toInt() else 0xFFB71C1C.toInt())
            }
            if (!activity.isDestroyed) Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
        }
    }
}
