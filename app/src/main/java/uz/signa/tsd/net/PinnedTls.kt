package uz.signa.tsd.net

import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * Закрепление сертификата службы (ADR-0005): принимается ТОЛЬКО сертификат, у которого SHA-256 от DER совпадает с
 * отпечатком из QR подключения. Имя и цепочка не проверяются (самоподписанный сертификат службы, адрес — любой из QR).
 */
class PinnedTrustManager(fingerprint: String) : X509TrustManager {
    private val expected = fingerprint.lowercase().replace(":", "")

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("no server certificate")
        val actual = Signer.hex(Signer.sha256(leaf.encoded))
        if (actual != expected) throw CertificateException("certificate fingerprint mismatch: $actual")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        throw CertificateException("client certificates are not used")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

object PinnedTls {
    fun socketFactory(fingerprint: String): SSLSocketFactory =
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(PinnedTrustManager(fingerprint)), null) }.socketFactory

    /** Имя хоста не проверяется: подлинность службы — по отпечатку (PinnedTrustManager). */
    val anyHost = HostnameVerifier { _, _ -> true }
}
