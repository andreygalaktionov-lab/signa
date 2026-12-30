package uz.signa.tsd.net

import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * Поиск службы в своей сети: роутер выдал компьютеру новый адрес, и адреса из QR больше не отвечают. ТСД обходит адреса
 * своей подсети на порту службы и смотрит на сертификат. Служба узнаётся по закреплённому отпечатку, поэтому чужой
 * компьютер за неё себя не выдаст, а широковещательные пакеты и правила брандмауэра для них не нужны.
 */
object ServiceFinder {
    const val DEFAULT_PORT = 7443
    private const val THREADS = 32
    private const val CONNECT_MS = 500
    private const val TLS_MS = 3_000
    /** Самая широкая подсеть, которую обходим целиком (/22 — 1022 адреса, до ~16 с); шире — только своя /24. */
    private const val MIN_PREFIX = 22

    data class Found(val host: String, val fingerprint: String)

    /** Службы с отпечатком [fingerprint]; null — все, кто отвечает по TLS (ручное подключение: подлинность докажет код). */
    fun find(port: Int, fingerprint: String?, addresses: List<String> = localAddresses()): List<Found> {
        val pool = Executors.newFixedThreadPool(THREADS) { r -> Thread(r, "signa-find").apply { isDaemon = true } }
        val out = Collections.synchronizedList(ArrayList<Found>())
        try {
            for (a in addresses) pool.execute {
                if (fingerprint != null && out.isNotEmpty()) return@execute
                val fp = fingerprintOf(a, port) ?: return@execute
                if (fingerprint == null || fp == fingerprint) out += Found("$a:$port", fp)
            }
            pool.shutdown()
            pool.awaitTermination(60, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
        return synchronized(out) { out.toList() }
    }

    /** Отпечаток сертификата на адресе; null — никто не ответил или это не TLS. */
    private fun fingerprintOf(address: String, port: Int): String? = runCatching {
        Socket().use { raw ->
            raw.connect(InetSocketAddress(address, port), CONNECT_MS)
            raw.soTimeout = TLS_MS
            val seen = Recorder()
            val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(seen), null) }
            (ctx.socketFactory.createSocket(raw, address, port, true) as SSLSocket).use { it.startHandshake() }
            seen.fingerprint
        }
    }.getOrNull()

    /** Только запоминает отпечаток: по этому соединению ничего не передаётся, обмен идёт отдельно через PinnedTls. */
    private class Recorder : X509TrustManager {
        @Volatile var fingerprint: String? = null
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: throw CertificateException("no server certificate")
            fingerprint = Signer.hex(Signer.sha256(leaf.encoded))
        }
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            throw CertificateException("client certificates are not used")
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private fun localAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isPointToPoint && !isMobile(it.name) }
            .flatMap { it.interfaceAddresses }
            .filter { it.address is Inet4Address && it.address.isSiteLocalAddress }
            .flatMap { subnet(it.address.hostAddress.orEmpty(), it.networkPrefixLength.toInt()) }
            .distinct()
    }.getOrDefault(emptyList())

    /** Мобильный интернет: соседние адреса там чужие, искать среди них службу нельзя. */
    fun isMobile(name: String): Boolean = MOBILE.any { name.startsWith(it) }
    private val MOBILE = listOf("rmnet", "r_rmnet", "ccmni", "pdp", "ppp", "wwan", "v4-")

    /** Адреса подсети, ближайшие к своему — первыми: роутер обычно выдаёт адреса подряд. */
    fun subnet(own: String, prefix: Int): List<String> {
        val parts = own.split('.').mapNotNull { it.toIntOrNull()?.takeIf { v -> v in 0..255 } }
        if (parts.size != 4) return emptyList()
        val ip = parts.fold(0L) { acc, v -> acc * 256 + v }
        val p = if (prefix in MIN_PREFIX..30) prefix else 24
        val size = 1L shl (32 - p)
        val net = ip / size * size
        return (net + 1 until net + size - 1).filter { it != ip }.sortedBy { kotlin.math.abs(it - ip) }
            .map { "${it shr 24 and 255}.${it shr 16 and 255}.${it shr 8 and 255}.${it and 255}" }
    }
}
