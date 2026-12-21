package uz.signa.spike.report

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import uz.signa.spike.BuildConfig
import uz.signa.spike.R
import uz.signa.spike.scan.Presets
import uz.signa.spike.update.UpdateUrls
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.Executors
import javax.net.ssl.SSLException

/**
 * Сервер отчётов: адрес в настройках (SharedPreferences), отправка на одном фоновом потоке «signa-report»
 * (запросы идут по очереди — падения из очереди и ручные отправки не мешают друг другу), ответ — на главный поток.
 */
object ReportServer {
    private const val TAG = "signa-report"
    private const val PREFS = "spike"
    private const val KEY_URL = "report_url"
    private const val KEY_DOWNLOAD = "download_base"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val REPLY_MAX = 4096

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "signa-report").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())

    fun url(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_URL, null)?.let { ReportUrl.normalize(it) }

    fun setUrl(ctx: Context, url: String?) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            if (url == null) remove(KEY_URL) else putString(KEY_URL, url)
        }.apply()
    }

    /** Адрес раздачи обновлений (из QR «SIGNA-DEV|…») или null. */
    fun downloadBase(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DOWNLOAD, null)?.let { UpdateUrls.normalizeBase(it) }

    fun setDownloadBase(ctx: Context, base: String?) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            if (base == null) remove(KEY_DOWNLOAD) else putString(KEY_DOWNLOAD, base)
        }.apply()
    }

    @SuppressLint("HardwareIds") // ANDROID_ID — только чтобы отличить два одинаковых ТСД в папке отчётов
    fun deviceId(ctx: Context): String {
        val id = try { Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) } catch (e: Exception) { null }
        return ReportHeaders.deviceId(Build.MODEL, id)
    }

    fun facts(ctx: Context): DeviceFacts {
        val dm = ctx.resources.displayMetrics
        return DeviceFacts(
            manufacturer = Build.MANUFACTURER.orEmpty(), brand = Build.BRAND.orEmpty(), model = Build.MODEL.orEmpty(),
            release = Build.VERSION.RELEASE.orEmpty(), sdk = Build.VERSION.SDK_INT,
            appVersion = BuildConfig.VERSION_NAME, appCode = BuildConfig.VERSION_CODE, debug = BuildConfig.DEBUG,
            preset = Presets.byMaker(Build.MANUFACTURER, Build.BRAND, Build.MODEL)?.id,
            widthPx = dm.widthPixels, heightPx = dm.heightPixels, dpi = dm.densityDpi, density = dm.density,
            deviceId = deviceId(ctx),
        )
    }

    /** Шапка с устройством + текст. */
    fun withHeader(ctx: Context, kind: String, text: String): String =
        ReportHeader.block(facts(ctx), kind, System.currentTimeMillis()) + "\n" + text

    /**
     * Отправить в фоне. [body] вызывается на фоновом потоке (журнал logcat собирается там же); строки из ресурсов и
     * Metrics читать до вызова, на главном потоке. [done] — на главном потоке.
     */
    fun sendAsync(ctx: Context, kind: String, body: () -> String, done: (SendResult) -> Unit) {
        val app = ctx.applicationContext
        executor.execute {
            val r = try {
                val url = url(app)
                if (url == null) SendResult.NotConfigured else send(app, url, kind, body())
            } catch (t: Throwable) {
                Log.e(TAG, "send", t)
                SendResult.Network(NetReason.OTHER, "${t.javaClass.simpleName}: ${t.message}")
            }
            main.post { done(r) }
        }
    }

    /** Фоновой поток очереди — для своих задач (очередь падений). */
    internal fun execute(task: () -> Unit) = executor.execute {
        try { task() } catch (t: Throwable) { Log.e(TAG, "task", t) }
    }

    /** Блокирующая отправка — только с фонового потока. */
    fun send(ctx: Context, url: String, kind: String, text: String): SendResult {
        if (!online(ctx)) return SendResult.Network(NetReason.NO_NETWORK, "no active network")
        val enc = ReportBody.encode(text)
        if (enc.bytes.size > ReportBody.MAX_BYTES) return SendResult.TooLarge(enc.bytes.size)
        val headers = ReportHeaders.build(deviceId(ctx), kind, BuildConfig.VERSION_NAME, enc.gzip)
        var c: HttpURLConnection? = null
        return try {
            c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "POST"
                doOutput = true
                useCaches = false
                instanceFollowRedirects = false
                setFixedLengthStreamingMode(enc.bytes.size)
                for ((k, v) in headers) setRequestProperty(k, v)
            }
            c.outputStream.use { it.write(enc.bytes) }
            val code = c.responseCode
            val stream = if (code >= 400) c.errorStream else c.inputStream
            val reply = stream?.use { s ->
                val buf = ByteArray(REPLY_MAX)
                var n = 0
                while (n < buf.size) {
                    val r = s.read(buf, n, buf.size - n)
                    if (r < 0) break
                    n += r
                }
                String(buf, 0, n, Charsets.UTF_8)
            } ?: ""
            Log.i(TAG, "kind=$kind bytes=${enc.bytes.size} gzip=${enc.gzip} → $code")
            ReportReply.parse(code, reply)
        } catch (e: UnknownHostException) {
            SendResult.Network(NetReason.UNKNOWN_HOST, e.message.orEmpty())
        } catch (e: SocketTimeoutException) {
            SendResult.Network(NetReason.TIMEOUT, e.message.orEmpty())
        } catch (e: ConnectException) {
            SendResult.Network(NetReason.REFUSED, e.message.orEmpty())
        } catch (e: NoRouteToHostException) {
            SendResult.Network(NetReason.REFUSED, e.message.orEmpty())
        } catch (e: SSLException) {
            SendResult.Network(NetReason.TLS, e.message.orEmpty())
        } catch (e: IOException) {
            SendResult.Network(NetReason.OTHER, "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            c?.disconnect()
        }
    }

    private fun online(ctx: Context): Boolean = try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.activeNetwork != null
    } catch (e: Exception) {
        true // нет сведений — пусть решит сам запрос
    }

    /** Итог для человека (язык приложения). */
    fun describe(ctx: Context, r: SendResult): String = when (r) {
        is SendResult.Ok -> ctx.getString(R.string.rep_sent, r.file)
        is SendResult.NotConfigured -> ctx.getString(R.string.rep_not_configured)
        is SendResult.TooLarge -> ctx.getString(R.string.rep_too_large, r.bytes / 1024)
        is SendResult.Http -> when (r.code) {
            404 -> ctx.getString(R.string.rep_err_404)
            401, 403 -> ctx.getString(R.string.rep_err_token, r.code)
            413 -> ctx.getString(R.string.rep_err_413)
            else -> ctx.getString(R.string.rep_err_http, r.code, r.body.take(80))
        }
        is SendResult.Network -> ctx.getString(
            when (r.reason) {
                NetReason.NO_NETWORK -> R.string.rep_err_no_network
                NetReason.UNKNOWN_HOST -> R.string.rep_err_host
                NetReason.REFUSED -> R.string.rep_err_refused
                NetReason.TIMEOUT -> R.string.rep_err_timeout
                NetReason.TLS -> R.string.rep_err_tls
                NetReason.OTHER -> R.string.rep_err_other
            },
        ) + if (r.detail.isNotBlank()) "\n${r.detail.take(160)}" else ""
    }
}

/**
 * Журнал своего процесса: logcat -d по своему pid, хвост ~3000 строк. Только с фонового потока.
 * Журнал прошлого (упавшего) процесса сюда не попадает — для падений есть отчёт crash.
 */
object Logcat {
    const val MAX_LINES = 3000

    fun dump(): String = try {
        val p = ProcessBuilder("logcat", "-d", "-v", "threadtime", "--pid=${android.os.Process.myPid()}")
            .redirectErrorStream(true).start()
        val lines = p.inputStream.bufferedReader().useLines { LogTail.tail(it, MAX_LINES) }
        p.waitFor()
        "logcat pid=${android.os.Process.myPid()} lines=${lines.size} (max $MAX_LINES)\n" + lines.joinToString("\n") + "\n"
    } catch (e: Exception) {
        "logcat failed: $e\n"
    }
}

/**
 * Очередь отчётов о падениях: при следующем запуске отчёт кладётся в файл (filesDir/crash-outbox), отправляется
 * в фоне, если сервер настроен. Отправленный помечается (.txt → .sent, хранятся последние 10); не отправленный
 * ждёт следующего запуска или настройки сервера. Экран не ждёт.
 */
object CrashOutbox {
    private const val DIR = "crash-outbox"
    private const val KEEP_PENDING = 20
    private const val KEEP_SENT = 10

    private fun dir(ctx: Context) = File(ctx.filesDir, DIR).apply { mkdirs() }

    /** С фонового потока: шапка устройства фиксируется в момент обнаружения падения. */
    fun enqueue(ctx: Context, details: String) {
        try {
            val now = System.currentTimeMillis()
            File(dir(ctx), "crash-$now.txt").writeText(ReportServer.withHeader(ctx, ReportKind.CRASH, details))
            prune(ctx, ".txt", KEEP_PENDING)
        } catch (e: Exception) {
            Log.e("signa-report", "enqueue crash", e)
        }
    }

    fun pendingCount(ctx: Context): Int = dir(ctx).listFiles { f -> f.name.endsWith(".txt") }?.size ?: 0

    /** Отправить накопленное (в очереди «signa-report»). */
    fun flushAsync(ctx: Context) {
        val app = ctx.applicationContext
        ReportServer.execute { flush(app) }
    }

    private fun flush(ctx: Context) {
        val url = ReportServer.url(ctx) ?: return
        val files = dir(ctx).listFiles { f -> f.name.endsWith(".txt") }?.sortedBy { it.name } ?: return
        for (f in files) {
            val r = ReportServer.send(ctx, url, ReportKind.CRASH, f.readText())
            Log.i("signa-report", "crash ${f.name} → $r")
            if (r !is SendResult.Ok) return // сеть/сервер недоступны — следующая попытка при следующем запуске
            f.renameTo(File(f.parentFile, f.name.removeSuffix(".txt") + ".sent"))
        }
        prune(ctx, ".sent", KEEP_SENT)
    }

    private fun prune(ctx: Context, ext: String, keep: Int) {
        val fs = dir(ctx).listFiles { f -> f.name.endsWith(ext) }?.sortedBy { it.name } ?: return
        for (f in fs.dropLast(keep)) f.delete()
    }
}
