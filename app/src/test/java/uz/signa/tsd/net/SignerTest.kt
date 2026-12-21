package uz.signa.tsd.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uz.signa.tsd.data.Pin
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Подпись запроса — тем же алгоритмом, что у службы (DeviceAuth.Canonical / Verify). Векторы общие со службой
 * (service/tests/Signa.Tests/Stage4Tests.cs): подпись службы (.NET) проверяется здесь, подпись Java — там.
 */
class SignerTest {
    // Ключ P-256 только для тестов (сгенерирован службой).
    private val spki = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEmBRdRywEjj/Nuc/GcBdEzo8pw7JYgLfP7L0IcsOEU9uAagxk7yovNxI5Qv/AtyYGYyq9jId0iIjJhTUonvCc7Q=="

    private fun verify(spkiB64: String, canonical: String, sigB64: String): Boolean {
        val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(spkiB64)))
        return Signature.getInstance("SHA256withECDSA").run { initVerify(pub); update(canonical.toByteArray(Charsets.UTF_8)); verify(Base64.getDecoder().decode(sigB64)) }
    }

    @Test
    fun canonicalMatchesService() {
        val c = Signer.canonical("post", "/api/v1/scans?x=%D0%B0", 42, "{\"events\":[]}".toByteArray())
        assertEquals("POST\n/api/v1/scans?x=%D0%B0\n42\n24de1c4a19c43ad41b013f13dcd858c17b0daa7f33a53f19913e5b11366d1c2e", c)
        // У GET тело пустое: sha256 пустой строки.
        assertEquals("GET\n/api/v1/tasks?kind=inventory\n1\ne3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            Signer.canonical("GET", "/api/v1/tasks?kind=inventory", 1, ByteArray(0)))
    }

    @Test
    fun serviceVectorVerifies() {
        val c = Signer.canonical("POST", "/api/v1/scans?x=%D0%B0", 42, "{\"events\":[]}".toByteArray())
        assertTrue(verify(spki, c, "MEUCIFNIIcC6OiRs/4M2ijJmCFZljfwi5lM3mjn5Q5g1NrWEAiEApA49k6dfOtOOeynxLU9P+8B4TEh+txoj32EcTa0LVS0="))
        assertFalse(verify(spki, c.replace("\n42\n", "\n43\n"), "MEUCIFNIIcC6OiRs/4M2ijJmCFZljfwi5lM3mjn5Q5g1NrWEAiEApA49k6dfOtOOeynxLU9P+8B4TEh+txoj32EcTa0LVS0="))
    }

    @Test
    fun javaVectorSentToServiceIsConsistent() {
        // Этот вектор (подпись Java) проверяет служба в Stage4Tests.Signature_vectors_cross_check_with_android.
        val c = Signer.canonical("POST", "/api/v1/tasks/6f1c0d5e-0000-4000-8000-000000000002/finish", 7,
            "{\"uuid\":\"6f1c0d5e-0000-4000-8000-000000000001\"}".toByteArray())
        assertEquals("POST\n/api/v1/tasks/6f1c0d5e-0000-4000-8000-000000000002/finish\n7\n6f18410d399d883e82db76bb8d9ca425064bf63c34144533be3a0363d61d0c1f", c)
        assertTrue(verify(spki, c, "MEUCIQCXjJ/rXWzGKdFHYn22HcKU47w0o6vzt523YdtcVAeOjQIgFBHLj7EbSL4pil8dXr4RyhQEMs29WYhyG6wyov2CcNk="))
    }

    @Test
    fun headersSignWithDeviceKey() {
        val key = SoftwareKey.generate()
        val body = "{\"a\":1}".toByteArray()
        val h = Signer.headers(key, "dev-1", 9, "post", "/api/v1/device/heartbeat", body)
        assertEquals("dev-1", h[Signer.DEVICE])
        assertEquals("9", h[Signer.SEQ])
        val spki = Base64.getEncoder().encodeToString(key.publicKeySpki)
        assertTrue(verify(spki, Signer.canonical("POST", "/api/v1/device/heartbeat", 9, body), h[Signer.SIG]!!))
        // SPKI — 91 байт P-256 (как PublicKey.getEncoded() на Android).
        assertEquals(91, key.publicKeySpki.size)
    }

    @Test
    fun pinHashMatchesService() {
        // Та же строка — в службе (Stage4Tests.Pin_hash_format_matches_tsd, PinHash.Hash с той же солью).
        val salt = ByteArray(16) { (it + 1).toByte() }
        val expected = "pbkdf2\$20000\$AQIDBAUGBwgJCgsMDQ4PEA==\$Lxzb3W3RugthZCLfRdjrGHqveXcdTKUHQLmbZARY/+A="
        assertEquals(expected, Pin.hash("4821", 20_000, salt))
        assertTrue(Pin.verify("4821", expected))
        assertFalse(Pin.verify("4822", expected))
        assertEquals(Pin.badgeHash("SGU00001"), Pin.badgeHash(" SGU00001 "))
    }
}
