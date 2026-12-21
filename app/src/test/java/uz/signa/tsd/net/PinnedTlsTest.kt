package uz.signa.tsd.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicLong

/** Закрепление сертификата: принимается только сертификат с отпечатком из QR, остальное — отказ без обхода. */
class PinnedTlsTest {
    private fun testCert(): X509Certificate {
        val ks = KeyStore.getInstance("PKCS12")
        javaClass.getResourceAsStream("/test-tls.p12")!!.use { ks.load(it, "test".toCharArray()) }
        return ks.getCertificate(ks.aliases().nextElement()) as X509Certificate
    }

    @Test
    fun trustManagerAcceptsOnlyPinnedFingerprint() {
        val cert = testCert()
        PinnedTrustManager(FakeService.FP).checkServerTrusted(arrayOf(cert), "ECDHE_ECDSA")
        PinnedTrustManager(FakeService.FP.uppercase().chunked(2).joinToString(":")).checkServerTrusted(arrayOf(cert), "ECDHE_ECDSA")
        for (bad in listOf("0".repeat(64), FakeService.FP.replaceRange(0, 1, "f"))) {
            try {
                PinnedTrustManager(bad).checkServerTrusted(arrayOf(cert), "ECDHE_ECDSA")
                fail("accepted foreign fingerprint")
            } catch (_: CertificateException) {}
        }
        try {
            PinnedTrustManager(FakeService.FP).checkServerTrusted(emptyArray(), "ECDHE_ECDSA")
            fail("accepted empty chain")
        } catch (_: CertificateException) {}
    }

    @Test
    fun httpsWithPinnedCertificateWorksAndForeignIsOffline() {
        val key = SoftwareKey.generate()
        FakeService(key.publicKeySpki) { 200 to "{\"ok\":true}" }.use { svc ->
            val seq = AtomicLong(0)
            val good = ApiClient(listOf(svc.host), FakeService.FP, "dev", key, { seq.incrementAndGet() })
            assertTrue(good.getObject("/api/v1/ping").getBoolean("ok"))
            assertTrue(svc.requests.single().signatureOk)

            val bad = ApiClient(listOf(svc.host), "1".repeat(64), "dev", key, { seq.incrementAndGet() })
            try {
                bad.getObject("/api/v1/ping")
                fail("connected to a server with a foreign certificate")
            } catch (_: OfflineException) {}
            assertEquals("the request must not reach the server", 1, svc.requests.size)
        }
    }

    @Test
    fun failsOverToNextHostAndRemembersIt() {
        val key = SoftwareKey.generate()
        FakeService(key.publicKeySpki) { 200 to "{}" }.use { svc ->
            val dead = "127.0.0.1:1" // порт закрыт — отказ соединения
            val api = ApiClient(listOf(dead, svc.host), FakeService.FP, "dev", key, { 1 }, connectTimeoutMs = 1000)
            api.getObject("/api/v1/sync?since=0-0")
            assertEquals(svc.host, api.activeHost)
        }
    }
}
