package uz.signa.tsd.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import uz.signa.tsd.sync.Conn

/** Поиск службы после смены адреса и подключение по коду без QR (ADR-0010). */
class ServiceFinderTest {
    @Test
    fun mobileNetworkIsNeverScanned() {
        assertTrue(listOf("rmnet_data0", "ccmni1", "v4-rmnet_data0").all(ServiceFinder::isMobile))
        assertTrue(listOf("wlan0", "eth0", "ap0").none(ServiceFinder::isMobile))
    }

    @Test
    fun externalAddressGoesAfterTheWarehouseOnes() {
        val lan = listOf("192.168.1.5:7443")
        assertEquals(lan + "84.54.70.10:7443", Conn.withExternal(lan, "84.54.70.10:7443"))
        assertEquals(lan, Conn.withExternal(lan, null))
        val last = listOf("84.54.70.10:7443") + lan // последним ответил внешний — с него и начинаем
        assertEquals(last, Conn.withExternal(last, "84.54.70.10:7443"))
    }

    @Test
    fun findsOnlyOwnServiceByFingerprint() {
        FakeService(null) { 200 to "{}" }.use { svc ->
            val port = svc.host.substringAfter(':').toInt()
            val where = listOf("127.0.0.2", "127.0.0.1")
            assertEquals(listOf(ServiceFinder.Found(svc.host, FakeService.FP)), ServiceFinder.find(port, FakeService.FP, where))
            assertTrue("foreign service", ServiceFinder.find(port, "1".repeat(64), where).isEmpty())
            assertEquals(FakeService.FP, ServiceFinder.find(port, null, where).single().fingerprint)
            assertEquals("nothing but the certificate is exchanged", 0, svc.requests.size)
        }
    }

    @Test
    fun subnetIsNearestFirstAndBounded() {
        val a = ServiceFinder.subnet("192.168.1.10", 24)
        assertEquals(253, a.size)
        assertEquals(setOf("192.168.1.9", "192.168.1.11"), a.take(2).toSet())
        assertTrue("192.168.1.0" !in a && "192.168.1.255" !in a && "192.168.1.10" !in a)
        assertEquals("a huge network is reduced to its /24", 253, ServiceFinder.subnet("10.1.2.3", 8).size)
        assertEquals(1021, ServiceFinder.subnet("10.1.2.3", 22).size)
        assertTrue(ServiceFinder.subnet("fe80::1", 64).isEmpty())
    }

    @Test
    fun codeIsNormalizedAndProofMatchesService() {
        assertEquals("7K2MX94TQA", PairingCode.normalize(" 7k2mx-94tqa "))
        assertEquals("0112345678", PairingCode.normalize("OIL2345678"))
        assertNull(PairingCode.normalize("7K2MX"))
        assertNull(PairingCode.normalize("7K2MX-94TQU"))
        assertEquals("71754677cd54b6843a1cef95021eccd9f5b44f7e4b79c3d1681418272eb2f306", PairingCode.deviceProof("7K2MX94TQA", "a".repeat(64), "AAAA"))
    }

    @Test
    fun codeIsNeverSentAndFakeServiceIsRejected() {
        val key = SoftwareKey.generate()
        val pub = java.util.Base64.getEncoder().encodeToString(key.publicKeySpki)
        var proof = "0".repeat(64)
        FakeService(null) { 200 to "{\"device_uuid\":\"d-1\",\"name\":\"T\",\"proof\":\"$proof\"}" }.use { svc ->
            fun api() = ApiClient(listOf(svc.host), FakeService.FP, null, key, { 1 })
            try {
                api().pairByProof("7K2MX94TQA", "m", "9", "1")
                fail("connected to a service that does not know the code")
            } catch (_: OfflineException) {}
            proof = PairingCode.serviceProof("7K2MX94TQA", FakeService.FP, pub)
            assertEquals("d-1", api().pairByProof("7K2MX94TQA", "m", "9", "1").getString("device_uuid"))
            assertTrue(svc.requests.none { "7K2MX94TQA" in it.body })
        }
    }
}
