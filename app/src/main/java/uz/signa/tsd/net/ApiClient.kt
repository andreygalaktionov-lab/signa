package uz.signa.tsd.net

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.io.InputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/** Ответ службы с ошибкой контракта: `{ "error": { code, message_key, args } }` (текст рисует ТСД по message_key). */
class ApiError(val http: Int, val code: String, val messageKey: String?, val args: Map<String, String>) : Exception("$http $code") {
    /** Устройство нужно подключить заново (служба его не знает или отключила). */
    val needsPairing: Boolean get() = code == "device_unknown" || code == "device_disabled"

    /** Временная ошибка службы — повторить позже. */
    val retryable: Boolean get() = http >= 500 || http == 429 || http == 408

    companion object {
        fun parse(http: Int, text: String?): ApiError {
            val e = runCatching { JSONObject(text ?: "").optJSONObject("error") }.getOrNull()
                ?: return ApiError(http, if (http >= 500) "internal" else "http_$http", null, emptyMap())
            val args = HashMap<String, String>()
            e.optJSONObject("args")?.let { a -> a.keys().forEach { k -> args[k] = a.opt(k)?.toString().orEmpty() } }
            return ApiError(http, e.optString("code", "internal"), e.optString("message_key").ifEmpty { null }, args)
        }
    }
}

/** Нет связи со службой: ни один адрес не ответил (или ответил не тот сертификат). */
class OfflineException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Номер запроса устройства (X-Signa-Seq): монотонный, переживает перезапуск (на ТСД — резерв блоками в настройках). */
fun interface SeqSource {
    fun next(): Long
}

/**
 * Клиент API ТСД (contracts/tsd-api-v1.md): HTTPS с закреплённым сертификатом, подпись каждого запроса, несколько адресов
 * из QR (рабочий запоминается, при обрыве — следующий). Без зависимостей от Android: тот же код проверяется JVM-тестами
 * против настоящей службы. Вызывать только с сетевого потока, никогда — с пути скана.
 */
class ApiClient(
    hosts: List<String>,
    fingerprint: String,
    @Volatile var deviceUuid: String?,
    private val key: DeviceKey,
    private val seq: SeqSource,
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 30_000,
) {
    private val hosts = hosts.toList()
    private val fingerprint = fingerprint.lowercase().replace(":", "")
    private val tls: SSLSocketFactory = PinnedTls.socketFactory(fingerprint)

    /** Адрес, ответивший последним (с него начинается следующий запрос). */
    @Volatile var activeHost: String = this.hosts.first()
        private set

    /** POST /api/v1/pair — без подписи. */
    fun pair(code: String, model: String, android: String, appVersion: String): JSONObject {
        return pair(JSONObject().put("code", code), model, android, appVersion)
    }

    /** Подключение по коду без QR (ADR-0010): код не передаётся, служба в ответ доказывает, что тоже его знает. */
    fun pairByProof(code: String, model: String, android: String, appVersion: String): JSONObject {
        val pub = java.util.Base64.getEncoder().encodeToString(key.publicKeySpki)
        val r = pair(JSONObject().put("proof", PairingCode.deviceProof(code, fingerprint, pub)), model, android, appVersion)
        if (r.optString("proof") != PairingCode.serviceProof(code, fingerprint, pub)) {
            deviceUuid = null
            throw OfflineException("the service did not prove the code")
        }
        return r
    }

    private fun pair(body: JSONObject, model: String, android: String, appVersion: String): JSONObject {
        body.put("public_key", java.util.Base64.getEncoder().encodeToString(key.publicKeySpki))
            .put("model", model).put("android", android).put("app_version", appVersion)
        val r = send("POST", "/api/v1/pair", body.toString().toByteArray(Charsets.UTF_8), sign = false) as JSONObject
        deviceUuid = r.getString("device_uuid")
        return r
    }

    fun getObject(pathAndQuery: String): JSONObject = send("GET", pathAndQuery, ByteArray(0), true) as JSONObject
    fun getArray(pathAndQuery: String): JSONArray = send("GET", pathAndQuery, ByteArray(0), true) as JSONArray
    fun post(path: String, body: JSONObject): JSONObject = send("POST", path, body.toString().toByteArray(Charsets.UTF_8), true) as JSONObject

    /** Тело уже собрано (повтор той же пачки сканов — те же байты, новый seq). */
    fun postRaw(path: String, body: ByteArray): JSONObject = send("POST", path, body, true) as JSONObject

    private fun send(method: String, pathAndQuery: String, body: ByteArray, sign: Boolean): Any {
        val order = listOf(activeHost) + hosts.filter { it != activeHost }
        var last: IOException? = null
        for (host in order) {
            try {
                val r = once(host, method, pathAndQuery, body, sign)
                activeHost = host
                return r
            } catch (e: IOException) {
                last = e // нет связи с этим адресом или чужой сертификат — следующий адрес
            }
        }
        throw OfflineException(last?.message ?: "offline", last)
    }

    private fun once(host: String, method: String, pathAndQuery: String, body: ByteArray, sign: Boolean): Any {
        val c = URL("https://$host$pathAndQuery").openConnection() as HttpsURLConnection
        run {
            c.sslSocketFactory = tls
            c.hostnameVerifier = PinnedTls.anyHost
            c.connectTimeout = connectTimeoutMs
            c.readTimeout = readTimeoutMs
            c.requestMethod = method
            c.useCaches = false
            c.setRequestProperty("Accept", "application/json")
            if (sign) {
                val dev = deviceUuid ?: throw IllegalStateException("device is not paired")
                // Повтор после обрыва — новый seq с тем же телом (идемпотентность — по uuid в теле).
                for ((k, v) in Signer.headers(key, dev, seq.next(), method, pathAndQuery, body)) c.setRequestProperty(k, v)
            }
            if (method != "GET") {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            val code = c.responseCode
            val text = (if (code >= 400) c.errorStream else c.inputStream)?.use { readText(it) }
            if (code !in 200..299) throw ApiError.parse(code, text)
            val t = text?.trim().orEmpty()
            // Поток прочитан до конца — соединение вернётся в пул keep-alive (disconnect() его бы закрыл).
            return if (t.startsWith("[")) JSONArray(t) else JSONObject(JSONTokener(t.ifEmpty { "{}" }))
        }
    }

    private fun readText(s: InputStream): String = s.readBytes().toString(Charsets.UTF_8)
}
