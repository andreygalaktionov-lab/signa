package uz.signa.spike.update

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException

/** Почему не вышло — тексты для человека делает приложение. */
data class UpdateError(val kind: Kind, val code: Int = 0, val detail: String = "") {
    enum class Kind {
        NO_NETWORK, UNKNOWN_HOST, REFUSED, TIMEOUT, TLS, NETWORK,
        /** 404: неверный адрес раздачи или токен. */
        NOT_FOUND,
        /** Прочий HTTP-ответ, кроме 200 (в т. ч. перенаправление — по нему не идём). */
        HTTP,
        BAD_JSON, SIZE_MISMATCH, SHA_MISMATCH, STORAGE, CANCELLED, OTHER,
    }
}

sealed interface CheckResult {
    data class Available(val info: UpdateInfo) : CheckResult
    data class UpToDate(val info: UpdateInfo) : CheckResult
    data class Failed(val error: UpdateError) : CheckResult
}

sealed interface DownloadResult {
    data class Ok(val file: File) : DownloadResult
    data class Failed(val error: UpdateError) : DownloadResult
}

/**
 * Проверка и загрузка обновления. Сеть — на своём фоновом потоке «signa-update» (по одному запросу), ответы — на
 * главный поток. Перенаправления не выполняются: раздача отвечает 200 сама.
 */
object Updater {
    private const val TAG = "signa-update"
    const val CONNECT_TIMEOUT_MS = 10_000
    const val READ_TIMEOUT_MS = 30_000
    private const val CACHE_DIR = "update"
    private const val PREFS = "signa-update"
    private const val K_LAST = "last_check_ms"
    private const val K_BASE = "last_base"
    private const val K_CODE = "avail_code"
    private const val K_NAME = "avail_name"
    const val BACKGROUND_INTERVAL_MS = 10 * 60_000L

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "signa-update").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())

    @Suppress("DEPRECATION")
    fun installedVersionCode(ctx: Context): Long = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
    } catch (e: PackageManager.NameNotFoundException) { 0L }

    /** Проверить в фоне; [done] — на главном потоке. */
    fun checkAsync(ctx: Context, base: String, done: (CheckResult) -> Unit) {
        val app = ctx.applicationContext
        executor.execute {
            val r = try { check(app, base) } catch (t: Throwable) {
                Log.e(TAG, "check", t)
                CheckResult.Failed(UpdateError(UpdateError.Kind.OTHER, detail = "${t.javaClass.simpleName}: ${t.message}"))
            }
            remember(app, base, r)
            main.post { done(r) }
        }
    }

    /** Блокирующая проверка — только с фонового потока. */
    fun check(ctx: Context, base: String): CheckResult {
        if (!online(ctx)) return CheckResult.Failed(UpdateError(UpdateError.Kind.NO_NETWORK))
        return when (val r = get(UpdateUrls.versionUrl(base)) { s -> readText(s, VersionJson.MAX_BYTES) }) {
            is Fetch.Err -> CheckResult.Failed(r.error)
            is Fetch.Ok -> {
                val info = try { VersionJson.parse(r.value, base) } catch (e: BadVersionJson) {
                    return CheckResult.Failed(UpdateError(UpdateError.Kind.BAD_JSON, detail = e.message.orEmpty()))
                }
                Log.i(TAG, "remote ${info.versionName} (${info.versionCode}), installed ${installedVersionCode(ctx)}")
                if (Versions.isNewer(info.versionCode, installedVersionCode(ctx))) CheckResult.Available(info)
                else CheckResult.UpToDate(info)
            }
        }
    }

    // --- Фоновая проверка при запуске: не чаще раза в 10 минут, итог запоминается (баннер виден и без сети) ---

    /** Последняя известная доступная версия для этой раздачи (новее установленной) или null. */
    fun cachedAvailable(ctx: Context, base: String): Pair<Long, String>? {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.getString(K_BASE, null) != base) return null
        val code = p.getLong(K_CODE, 0)
        val name = p.getString(K_NAME, null) ?: return null
        return if (Versions.isNewer(code, installedVersionCode(ctx))) code to name else null
    }

    /** Проверить в фоне, если пора; [done] вызывается только после проверки (на главном потоке). */
    fun checkInBackgroundIfDue(ctx: Context, base: String, done: (CheckResult) -> Unit): Boolean {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = if (p.getString(K_BASE, null) == base) p.getLong(K_LAST, 0) else 0
        if (!Versions.isDue(last, System.currentTimeMillis(), BACKGROUND_INTERVAL_MS)) return false
        val e = p.edit().putLong(K_LAST, System.currentTimeMillis())
        if (p.getString(K_BASE, null) != base) e.putString(K_BASE, base).remove(K_CODE).remove(K_NAME)
        e.apply()
        checkAsync(ctx, base, done)
        return true
    }

    private fun remember(ctx: Context, base: String, r: CheckResult) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val e = p.edit().putLong(K_LAST, System.currentTimeMillis())
        if (p.getString(K_BASE, null) != base) e.putString(K_BASE, base).remove(K_CODE).remove(K_NAME)
        when (r) {
            is CheckResult.Available -> e.putLong(K_CODE, r.info.versionCode).putString(K_NAME, r.info.versionName)
            is CheckResult.UpToDate -> e.remove(K_CODE).remove(K_NAME)
            is CheckResult.Failed -> {} // сеть пропала — прежнее знание оставляем
        }
        e.apply()
    }

    // --- Загрузка ---

    /** Отмена загрузки: true — прервать. */
    class Cancel { val flag = AtomicBoolean(false); fun cancel() = flag.set(true) }

    /**
     * Скачать APK в cacheDir/update (прежние файлы там удаляются), проверить размер и SHA-256. Несовпадение — файл
     * удаляется, ставить нечего. [progress] (скачано, всего) — на главном потоке, не чаще ~10 раз в секунду.
     */
    fun downloadAsync(
        ctx: Context, info: UpdateInfo, cancel: Cancel,
        progress: (Long, Long) -> Unit, done: (DownloadResult) -> Unit,
    ) {
        val app = ctx.applicationContext
        executor.execute {
            val r = try { download(app, info, cancel) { d, t -> main.post { progress(d, t) } } } catch (t: Throwable) {
                Log.e(TAG, "download", t)
                DownloadResult.Failed(UpdateError(UpdateError.Kind.OTHER, detail = "${t.javaClass.simpleName}: ${t.message}"))
            }
            main.post { done(r) }
        }
    }

    fun cacheDir(ctx: Context) = File(ctx.cacheDir, CACHE_DIR)

    /** Удалить скачанные APK (после установки или при новой загрузке). */
    fun clearCache(ctx: Context) {
        cacheDir(ctx).listFiles()?.forEach { it.delete() }
    }

    private fun download(ctx: Context, info: UpdateInfo, cancel: Cancel, progress: (Long, Long) -> Unit): DownloadResult {
        if (!online(ctx)) return DownloadResult.Failed(UpdateError(UpdateError.Kind.NO_NETWORK))
        val dir = cacheDir(ctx)
        clearCache(ctx)
        if (!dir.isDirectory && !dir.mkdirs()) return DownloadResult.Failed(UpdateError(UpdateError.Kind.STORAGE, detail = dir.path))
        val file = File(dir, info.apk)
        val r = get(info.apkUrl) { s ->
            var n = 0L
            var lastPost = 0L
            file.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    if (cancel.flag.get()) throw CancelledException()
                    val k = s.read(buf)
                    if (k < 0) break
                    n += k
                    if (n > info.size) throw TooBigException() // больше заявленного — дальше не качаем
                    out.write(buf, 0, k)
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastPost >= 100) { lastPost = now; progress(n, info.size) }
                }
                out.fd.sync()
            }
            progress(n, info.size)
            n
        }
        if (r is Fetch.Err) {
            file.delete()
            return DownloadResult.Failed(r.error)
        }
        val check = try { Sha256.verify(file, info.size, info.sha256) } catch (e: IOException) {
            file.delete()
            return DownloadResult.Failed(UpdateError(UpdateError.Kind.STORAGE, detail = e.message.orEmpty()))
        }
        if (check != Sha256.Check.OK) {
            Log.w(TAG, "verify ${info.apk}: $check (len ${file.length()} of ${info.size})")
            file.delete()
            val kind = if (check == Sha256.Check.SIZE_MISMATCH) UpdateError.Kind.SIZE_MISMATCH else UpdateError.Kind.SHA_MISMATCH
            return DownloadResult.Failed(UpdateError(kind))
        }
        Log.i(TAG, "downloaded and verified ${info.apk} ${file.length()} bytes")
        return DownloadResult.Ok(file)
    }

    private class CancelledException : IOException("cancelled")
    private class TooBigException : IOException("body larger than size in version.json")
    private class TooLargeJsonException(max: Int) : IOException("version.json larger than $max bytes")

    // --- HTTP ---

    private sealed interface Fetch<out T> {
        data class Ok<T>(val value: T) : Fetch<T>
        data class Err(val error: UpdateError) : Fetch<Nothing>
    }

    private fun <T> get(url: String, body: (InputStream) -> T): Fetch<T> {
        var c: HttpURLConnection? = null
        return try {
            c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                useCaches = false
                instanceFollowRedirects = false
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("Accept-Encoding", "identity") // размер APK сверяется побайтно
            }
            val code = c.responseCode
            Log.i(TAG, "GET ${url.substringAfterLast('/')} → $code")
            when {
                code == 200 -> Fetch.Ok(c.inputStream.use(body))
                code == 404 -> Fetch.Err(UpdateError(UpdateError.Kind.NOT_FOUND, code))
                else -> Fetch.Err(UpdateError(UpdateError.Kind.HTTP, code, c.getHeaderField("Location").orEmpty()))
            }
        } catch (e: CancelledException) {
            Fetch.Err(UpdateError(UpdateError.Kind.CANCELLED))
        } catch (e: TooLargeJsonException) {
            Fetch.Err(UpdateError(UpdateError.Kind.BAD_JSON, detail = e.message.orEmpty()))
        } catch (e: TooBigException) {
            Fetch.Err(UpdateError(UpdateError.Kind.SIZE_MISMATCH))
        } catch (e: UnknownHostException) {
            Fetch.Err(UpdateError(UpdateError.Kind.UNKNOWN_HOST, detail = e.message.orEmpty()))
        } catch (e: SocketTimeoutException) {
            Fetch.Err(UpdateError(UpdateError.Kind.TIMEOUT, detail = e.message.orEmpty()))
        } catch (e: ConnectException) {
            Fetch.Err(UpdateError(UpdateError.Kind.REFUSED, detail = e.message.orEmpty()))
        } catch (e: NoRouteToHostException) {
            Fetch.Err(UpdateError(UpdateError.Kind.REFUSED, detail = e.message.orEmpty()))
        } catch (e: SSLException) {
            Fetch.Err(UpdateError(UpdateError.Kind.TLS, detail = e.message.orEmpty()))
        } catch (e: IOException) {
            Fetch.Err(UpdateError(UpdateError.Kind.NETWORK, detail = "${e.javaClass.simpleName}: ${e.message}"))
        } finally {
            c?.disconnect()
        }
    }

    private fun readText(s: InputStream, max: Int): String {
        val buf = ByteArray(max + 1)
        var n = 0
        while (n < buf.size) {
            val r = s.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        if (n > max) throw TooLargeJsonException(max)
        return String(buf, 0, n, Charsets.UTF_8)
    }

    private fun online(ctx: Context): Boolean = try {
        (ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).activeNetwork != null
    } catch (e: Exception) {
        true
    }
}
