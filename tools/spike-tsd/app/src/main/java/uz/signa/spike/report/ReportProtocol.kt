package uz.signa.spike.report

import uz.signa.spike.update.UpdateUrls
import java.io.ByteArrayOutputStream
import java.net.URI
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPOutputStream

/*
 * Отправка отчётов на сервер разработчика (только пробник; продукт — HTTPS с закреплённым сертификатом, ADR-0005).
 * Протокол: POST <reportUrl>, тело — текст UTF-8 (больше 64 КБ — gzip), заголовки X-Signa-Device / X-Signa-Kind /
 * X-Signa-App, лимит тела 5 МБ, ответ 200 «ok <имя файла>». Здесь — чистая логика без Android (модульные тесты).
 */

/** Адрес сервера отчётов: из QR «SIGNA-REPORT|<url>», из вставки вручную; проверка и показ с маской. */
object ReportUrl {
    const val QR_TAG = "SIGNA-REPORT"

    /**
     * Текст QR → адрес или null (не наш QR или плохой адрес). Разделитель «|» или GS: путь сканера
     * (Gs.normalize) заменяет «|» на GS. Префикс AIM (]Q1 и т. п.) и пробелы по краям отрезаются.
     */
    fun fromQr(text: String): String? {
        var t = text.trim()
        if (t.length >= 3 && t[0] == ']' && t[1].isLetter() && t[2].isDigit()) t = t.substring(3)
        if (!t.startsWith(QR_TAG) || t.length <= QR_TAG.length) return null
        val sep = t[QR_TAG.length]
        if (sep != '|' && sep != '\u001D') return null
        return normalize(t.substring(QR_TAG.length + 1))
    }

    /** Ввод вручную: текст QR целиком или просто адрес. */
    fun fromInput(text: String): String? = fromQr(text) ?: normalize(text)

    /** Адрес годится: http(s), есть хост, путь кончается на /up, без query/fragment/userinfo, только печатный ASCII. */
    fun normalize(url: String): String? {
        val u = url.trim()
        if (u.isEmpty() || u.any { it.code !in 0x21..0x7E }) return null
        val uri = try { URI(u) } catch (e: Exception) { return null }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrEmpty() || uri.rawUserInfo != null) return null
        if (uri.rawQuery != null || uri.rawFragment != null) return null
        val path = uri.rawPath ?: return null
        if (!path.endsWith("/up")) return null
        return u
    }

    /** Хост (с портом), если адрес разбирается. */
    fun host(url: String): String? = try {
        val uri = URI(url)
        uri.host?.let { if (uri.port > 0) "$it:${uri.port}" else it }
    } catch (e: Exception) { null }

    /** Для показа: схема, хост и путь, сегмент токена (перед /up) замаскирован — «ab…yz». */
    fun masked(url: String): String {
        val uri = try { URI(url) } catch (e: Exception) { return "***" }
        val segs = (uri.rawPath ?: "").split('/').toMutableList()
        val i = segs.size - 2
        if (i >= 1) segs[i] = maskToken(segs[i])
        return "${uri.scheme?.lowercase()}://${host(url) ?: "?"}${segs.joinToString("/")}"
    }

    internal fun maskToken(t: String): String = if (t.length >= 8) t.take(2) + "…" + t.takeLast(2) else "***"
}

/**
 * QR «Сервер разработки» (0.5.0): «SIGNA-DEV|<адрес отчётов …/up>|<адрес раздачи …/>» — оба адреса; прежний
 * «SIGNA-REPORT|<адрес>» — только отчёты ([downloadBase] = null). Разделители «|» или GS (путь сканера заменяет
 * «|» на GS и схлопывает повторные GS).
 */
data class DevServerConfig(val reportUrl: String?, val downloadBase: String?) {
    companion object {
        const val QR_TAG = "SIGNA-DEV"
        /** Признак нашего QR в тексте поля (оба формата). */
        const val QR_MARK = "SIGNA-"

        fun fromQr(text: String): DevServerConfig? {
            ReportUrl.fromQr(text)?.let { return DevServerConfig(it, null) }
            var t = text.trim()
            if (t.length >= 3 && t[0] == ']' && t[1].isLetter() && t[2].isDigit()) t = t.substring(3)
            if (!t.startsWith(QR_TAG) || t.length <= QR_TAG.length) return null
            val sep = t[QR_TAG.length]
            if (sep != '|' && sep != '\u001D') return null
            val parts = t.substring(QR_TAG.length + 1).split('|', '\u001D')
            if (parts.size != 2) return null
            val report = ReportUrl.normalize(parts[0]) ?: return null
            val base = UpdateUrls.normalizeBase(parts[1]) ?: return null
            return DevServerConfig(report, base)
        }

        /**
         * Ввод вручную: текст QR (любой формат), адрес отчётов (…/up) — только он, адрес раздачи (…/) — только он
         * (null — «не менять»).
         */
        fun fromInput(text: String): DevServerConfig? {
            fromQr(text)?.let { return it }
            ReportUrl.normalize(text)?.let { return DevServerConfig(it, null) }
            UpdateUrls.normalizeBase(text)?.let { return DevServerConfig(null, it) }
            return null
        }
    }
}

/** Виды отчётов (X-Signa-Kind). */
object ReportKind {
    const val RESULTS = "results"
    const val CRASH = "crash"
    const val DIAG = "diag"
    const val LOG = "log"
    val ALL = setOf(RESULTS, CRASH, DIAG, LOG)
}

/** Заголовки запроса. Значения — только [A-Za-z0-9._-] (заголовок HTTP — ASCII; имя модели бывает с пробелами). */
object ReportHeaders {
    const val DEVICE = "X-Signa-Device"
    const val KIND = "X-Signa-Kind"
    const val APP = "X-Signa-App"
    private const val DEVICE_MAX = 40

    fun safe(s: String?, max: Int = 64): String =
        s.orEmpty().trim().map { if (it.isLetterOrDigit() && it.code < 0x80 || it == '.' || it == '-' || it == '_') it else '_' }
            .joinToString("").trim('_').take(max).ifEmpty { "unknown" }

    /** Короткий id устройства: модель + последние 6 знаков ANDROID_ID (отличить два одинаковых ТСД). */
    fun deviceId(model: String?, androidId: String?): String {
        val tail = androidId.orEmpty().filter { it.isLetterOrDigit() && it.code < 0x80 }.takeLast(6)
        val m = safe(model, DEVICE_MAX - 7)
        return if (tail.isEmpty()) m else "$m-$tail"
    }

    fun build(device: String, kind: String, app: String, gzip: Boolean): Map<String, String> {
        require(kind in ReportKind.ALL) { "kind $kind" }
        val h = LinkedHashMap<String, String>()
        h["Content-Type"] = "text/plain; charset=utf-8"
        if (gzip) h["Content-Encoding"] = "gzip"
        h[DEVICE] = safe(device, DEVICE_MAX)
        h[KIND] = kind
        h[APP] = safe(app, 32)
        return h
    }
}

/** Тело запроса: UTF-8, больше 64 КБ — gzip. Лимит сервера — 5 МБ на тело как оно уходит. */
object ReportBody {
    const val GZIP_THRESHOLD = 64 * 1024
    const val MAX_BYTES = 5_000_000

    class Encoded(val bytes: ByteArray, val gzip: Boolean)

    fun shouldGzip(size: Int) = size > GZIP_THRESHOLD

    fun encode(text: String): Encoded {
        val raw = text.toByteArray(Charsets.UTF_8)
        return if (shouldGzip(raw.size)) Encoded(gzip(raw), true) else Encoded(raw, false)
    }

    fun gzip(b: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(b.size / 4 + 64)
        GZIPOutputStream(out).use { it.write(b) }
        return out.toByteArray()
    }
}

/** Итог отправки. */
sealed interface SendResult {
    data class Ok(val file: String) : SendResult
    /** Сервер ответил, но не «200 ok …»: неверный адрес, токен, лимит. */
    data class Http(val code: Int, val body: String) : SendResult
    data class Network(val reason: NetReason, val detail: String) : SendResult
    data class TooLarge(val bytes: Int) : SendResult
    data object NotConfigured : SendResult
}

enum class NetReason { NO_NETWORK, UNKNOWN_HOST, REFUSED, TIMEOUT, TLS, OTHER }

object ReportReply {
    /** 200 и «ok <имя>» — принято; всё прочее (в т. ч. 200 со страницей портала Wi-Fi) — ошибка с кодом и началом ответа. */
    fun parse(code: Int, body: String): SendResult {
        val t = body.trim()
        if (code == 200 && (t == "ok" || t.startsWith("ok "))) return SendResult.Ok(t.removePrefix("ok").trim().ifEmpty { "?" })
        return SendResult.Http(code, t.take(200))
    }
}

/** Сведения об устройстве для шапки отчёта (собираются на Android, форматируются здесь). */
data class DeviceFacts(
    val manufacturer: String,
    val brand: String,
    val model: String,
    val release: String,
    val sdk: Int,
    val appVersion: String,
    val appCode: Int,
    val debug: Boolean,
    val preset: String?,
    val widthPx: Int,
    val heightPx: Int,
    val dpi: Int,
    val density: Float,
    val deviceId: String,
)

object ReportHeader {
    fun block(f: DeviceFacts, kind: String, timeMs: Long, tz: TimeZone = TimeZone.getDefault()): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.ROOT).apply { timeZone = tz }
        return buildString {
            append("--- Signa spike report ---\n")
            append("kind: ").append(kind).append('\n')
            append("time: ").append(fmt.format(Date(timeMs))).append('\n')
            append("device: ").append(f.manufacturer).append(" / ").append(f.brand).append(" / ").append(f.model)
                .append(" (id ").append(f.deviceId).append(")\n")
            append("android: ").append(f.release).append(" (API ").append(f.sdk).append(")\n")
            append("app: ").append(f.appVersion).append(" (").append(f.appCode).append(") ")
                .append(if (f.debug) "DEBUG" else "release").append('\n')
            append("scanner preset: ").append(f.preset ?: "-").append('\n')
            append("screen: ").append(f.widthPx).append('x').append(f.heightPx).append(" px, ").append(f.dpi)
                .append(" dpi, density ").append(f.density).append('\n')
            append("---\n")
        }
    }
}

/** Последние [max] строк потока (журнал logcat может быть длинным — в памяти держится только хвост). */
object LogTail {
    fun tail(lines: Sequence<String>, max: Int): List<String> {
        if (max <= 0) return emptyList()
        val q = ArrayDeque<String>(minOf(max, 4096))
        for (l in lines) {
            if (q.size == max) q.removeFirst()
            q.addLast(l)
        }
        return q.toList()
    }
}
