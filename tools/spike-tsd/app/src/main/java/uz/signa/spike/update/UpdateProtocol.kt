package uz.signa.spike.update

import java.io.File
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest

/*
 * Обновление приложения из своей раздачи: <base>version.json + APK рядом. Чистая логика без Android
 * (модульные тесты). Пакет update не зависит от остального приложения — его переносят в продукт как есть.
 *
 * version.json: {"versionCode":5,"versionName":"0.5.0","apk":"signa-20261221-0700.apk","sha256":"<hex>",
 *                "size":14367298,"label":"…"}; label — необязательно, прочие поля игнорируются.
 */

/** Что лежит в раздаче. [apkUrl] — абсолютный адрес APK (base + apk). */
data class UpdateInfo(
    val versionCode: Long,
    val versionName: String,
    val apk: String,
    val sha256: String,
    val size: Long,
    val label: String,
    val apkUrl: String,
)

/** Разбор version.json. Ошибка — [BadVersionJson] с понятной причиной. */
object VersionJson {
    const val MAX_BYTES = 64 * 1024
    const val MAX_APK_BYTES = 500L * 1024 * 1024

    private val APK_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.apk")
    private val HEX64 = Regex("[0-9a-fA-F]{64}")

    fun parse(text: String, base: String): UpdateInfo {
        val root = try { MiniJson.parse(text) } catch (e: IllegalArgumentException) {
            throw BadVersionJson("json: ${e.message}")
        }
        val o = root as? Map<*, *> ?: throw BadVersionJson("not an object")
        val code = long(o, "versionCode")
        if (code <= 0) throw BadVersionJson("versionCode <= 0")
        val name = string(o, "versionName").trim()
        if (name.isEmpty()) throw BadVersionJson("versionName empty")
        val apk = string(o, "apk")
        if (!APK_NAME.matches(apk) || apk.contains("..")) throw BadVersionJson("apk name: $apk")
        val sha = string(o, "sha256")
        if (!HEX64.matches(sha)) throw BadVersionJson("sha256 is not 64 hex")
        val size = long(o, "size")
        if (size <= 0 || size > MAX_APK_BYTES) throw BadVersionJson("size $size")
        val label = (o["label"] as? String)?.trim().orEmpty()
        return UpdateInfo(code, name, apk, sha.lowercase(), size, label, base + apk)
    }

    private fun string(o: Map<*, *>, k: String): String =
        o[k] as? String ?: throw BadVersionJson(if (k in o) "$k is not a string" else "no $k")

    private fun long(o: Map<*, *>, k: String): Long = when (val v = o[k]) {
        is Long -> v
        null -> throw BadVersionJson("no $k")
        else -> throw BadVersionJson("$k is not an integer")
    }
}

class BadVersionJson(msg: String) : Exception(msg)

/** Адрес раздачи: http(s), хост, печатный ASCII, без query/fragment/userinfo, кончается на «/». */
object UpdateUrls {
    const val VERSION_FILE = "version.json"

    fun normalizeBase(url: String): String? {
        val u = url.trim()
        if (u.isEmpty() || u.any { it.code !in 0x21..0x7E }) return null
        val uri = try { URI(u) } catch (e: Exception) { return null }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrEmpty() || uri.rawUserInfo != null) return null
        if (uri.rawQuery != null || uri.rawFragment != null) return null
        val path = uri.rawPath ?: return null
        if (!path.endsWith("/")) return null
        return u
    }

    fun versionUrl(base: String) = base + VERSION_FILE

    /** Для показа: последний сегмент пути (токен) — «ab…yz». */
    fun masked(base: String): String {
        val uri = try { URI(base) } catch (e: Exception) { return "***" }
        val host = uri.host?.let { if (uri.port > 0) "$it:${uri.port}" else it } ?: "?"
        val segs = (uri.rawPath ?: "").split('/').toMutableList()
        val i = segs.size - 2 // путь кончается на «/» — последний элемент пустой
        if (i >= 1) segs[i] = if (segs[i].length >= 8) segs[i].take(2) + "…" + segs[i].takeLast(2) else "***"
        return "${uri.scheme?.lowercase()}://$host${segs.joinToString("/")}"
    }
}

object Versions {
    /** Обновлять только на большую versionCode (старую или ту же не ставим). */
    fun isNewer(remote: Long, installed: Long) = remote > installed

    /** Фоновая проверка не чаще, чем раз в [intervalMs]; часы перевели назад — пора. */
    fun isDue(lastMs: Long, nowMs: Long, intervalMs: Long) = lastMs <= 0 || nowMs < lastMs || nowMs - lastMs >= intervalMs
}

object Sha256 {
    fun hex(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun hex(file: File): String = file.inputStream().use { hex(it) }

    enum class Check { OK, SIZE_MISMATCH, SHA_MISMATCH }

    /** Сначала размер (дёшево), потом хеш. Регистр hex не важен. */
    fun verify(file: File, size: Long, sha256: String): Check = when {
        !file.isFile || file.length() != size -> Check.SIZE_MISMATCH
        !hex(file).equals(sha256.trim(), ignoreCase = true) -> Check.SHA_MISMATCH
        else -> Check.OK
    }
}

/**
 * Минимальный разбор JSON (объекты, массивы, строки с \u-экранированием, числа, true/false/null): org.json в
 * модульных тестах JVM — заглушка Android. Целые числа — Long, дробные — Double.
 */
object MiniJson {
    fun parse(s: String): Any? {
        val p = P(s)
        p.ws()
        val v = p.value(0)
        p.ws()
        if (p.i != s.length) p.fail("trailing data")
        return v
    }

    private class P(val s: String) {
        var i = 0

        fun fail(m: String): Nothing = throw IllegalArgumentException("$m at $i")

        fun ws() { while (i < s.length && s[i] in " \t\r\n﻿") i++ }

        fun value(depth: Int): Any? {
            if (depth > 32) fail("too deep")
            if (i >= s.length) fail("unexpected end")
            return when (val c = s[i]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> word("true", true)
                'f' -> word("false", false)
                'n' -> word("null", null)
                else -> if (c == '-' || c in '0'..'9') num() else fail("unexpected '$c'")
            }
        }

        fun word(w: String, v: Any?): Any? {
            if (!s.startsWith(w, i)) fail("bad literal")
            i += w.length
            return v
        }

        fun obj(depth: Int): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            i++
            ws()
            if (i < s.length && s[i] == '}') { i++; return m }
            while (true) {
                ws()
                if (i >= s.length || s[i] != '"') fail("key expected")
                val k = str()
                ws()
                if (i >= s.length || s[i] != ':') fail("':' expected")
                i++
                ws()
                m[k] = value(depth + 1)
                ws()
                if (i >= s.length) fail("unexpected end")
                when (s[i++]) {
                    ',' -> continue
                    '}' -> return m
                    else -> { i--; fail("',' or '}' expected") }
                }
            }
        }

        fun arr(depth: Int): List<Any?> {
            val l = ArrayList<Any?>()
            i++
            ws()
            if (i < s.length && s[i] == ']') { i++; return l }
            while (true) {
                ws()
                l.add(value(depth + 1))
                ws()
                if (i >= s.length) fail("unexpected end")
                when (s[i++]) {
                    ',' -> continue
                    ']' -> return l
                    else -> { i--; fail("',' or ']' expected") }
                }
            }
        }

        fun str(): String {
            i++ // "
            val b = StringBuilder()
            while (true) {
                if (i >= s.length) fail("unterminated string")
                val c = s[i++]
                when {
                    c == '"' -> return b.toString()
                    c == '\\' -> {
                        if (i >= s.length) fail("bad escape")
                        when (val e = s[i++]) {
                            '"', '\\', '/' -> b.append(e)
                            'b' -> b.append('\b')
                            'f' -> b.append('\u000C')
                            'n' -> b.append('\n')
                            'r' -> b.append('\r')
                            't' -> b.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) fail("bad \\u")
                                val h = s.substring(i, i + 4).toIntOrNull(16) ?: fail("bad \\u")
                                b.append(h.toChar())
                                i += 4
                            }
                            else -> fail("bad escape")
                        }
                    }
                    c.code < 0x20 -> fail("control char in string")
                    else -> b.append(c)
                }
            }
        }

        fun num(): Any {
            val start = i
            if (s[i] == '-') i++
            while (i < s.length && s[i] in '0'..'9') i++
            var frac = false
            if (i < s.length && s[i] == '.') { frac = true; i++; while (i < s.length && s[i] in '0'..'9') i++ }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                frac = true
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                while (i < s.length && s[i] in '0'..'9') i++
            }
            val t = s.substring(start, i)
            if (t == "-" || t.isEmpty()) fail("bad number")
            return if (frac) t.toDoubleOrNull() ?: fail("bad number") else t.toLongOrNull() ?: fail("number too big")
        }
    }
}
