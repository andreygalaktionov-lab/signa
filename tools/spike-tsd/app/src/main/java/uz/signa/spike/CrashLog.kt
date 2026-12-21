package uz.signa.spike

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Диагностика падений: Java-стек пишется в файл до смерти процесса (свой обработчик поверх системного), при
 * следующем запуске читается причина прошлого выхода (ApplicationExitInfo, API 30+) с трассой — для красной
 * плашки на стартовом экране и для отчёта.
 */
object CrashLog {
    private const val FILE = "last-crash.txt"
    private const val TRACE_MAX = 16_000

    /** Итог прошлого запуска: banner — одна строка для плашки, details — для отчёта. null — прошлый выход штатный. */
    class Previous(val banner: String, val details: String)

    fun install(ctx: Context) {
        val dir = ctx.filesDir
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                File(dir, FILE).writeText(
                    "time=${stamp(System.currentTimeMillis())} thread=${t.name}\n" + Log.getStackTraceString(e)
                )
            } catch (_: Throwable) {
            }
            prev?.uncaughtException(t, e)
        }
    }

    /** Читать один раз за процесс, не на главном потоке (IPC и файл). Файл Java-стека после чтения удаляется. */
    fun readPrevious(ctx: Context): Previous? {
        val f = File(ctx.filesDir, FILE)
        val javaTrace = try { if (f.exists()) f.readText().also { f.delete() } else null } catch (e: Exception) { null }
        if (Build.VERSION.SDK_INT >= 30) {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = try { am.getHistoricalProcessExitReasons(ctx.packageName, 0, 1).firstOrNull() } catch (e: Exception) { null }
            if (info != null) {
                val bad = info.reason == ApplicationExitInfo.REASON_CRASH ||
                    info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || info.reason == ApplicationExitInfo.REASON_ANR
                if (bad) {
                    val name = reasonName(info.reason)
                    val b = StringBuilder()
                    b.append("$name at ${stamp(info.timestamp)}, status=${info.status}, importance=${info.importance}, ")
                        .append("pss=${info.pss / 1024}MB rss=${info.rss / 1024}MB\n")
                    b.append("description: ${info.description}\n")
                    if (info.reason == ApplicationExitInfo.REASON_CRASH && javaTrace != null) b.append(javaTrace).append('\n')
                    if (info.reason != ApplicationExitInfo.REASON_CRASH) traceOf(info)?.let { b.append(it).append('\n') }
                    return Previous("$name: ${info.description ?: "-"}", b.toString())
                }
                return null
            }
        }
        if (javaTrace != null) return Previous("CRASH: " + javaTrace.lineSequence().drop(1).firstOrNull().orEmpty(), javaTrace)
        return null
    }

    /** ANR — текст трассы; падение в нативном коде — tombstone (protobuf): из него печатные строки (функции, библиотеки). */
    @RequiresApi(30)
    private fun traceOf(info: ApplicationExitInfo): String? = try {
        info.traceInputStream?.use { s ->
            val bytes = s.readBytes()
            if (info.reason == ApplicationExitInfo.REASON_ANR) String(bytes).take(TRACE_MAX)
            else printable(bytes).take(TRACE_MAX)
        }
    } catch (e: Exception) {
        "trace unavailable: $e"
    }

    /** Печатные ASCII-участки длиной от 5 знаков, по строке на участок. */
    internal fun printable(bytes: ByteArray): String {
        val out = StringBuilder()
        val run = StringBuilder()
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            if (c in 0x20..0x7E) run.append(c.toChar())
            else {
                if (run.length >= 5) out.append(run).append('\n')
                run.setLength(0)
            }
        }
        if (run.length >= 5) out.append(run).append('\n')
        return out.toString()
    }

    @RequiresApi(30)
    private fun reasonName(r: Int) = when (r) {
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        else -> "REASON_$r"
    }

    private fun stamp(ms: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(ms))
}
