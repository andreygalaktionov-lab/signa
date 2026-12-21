package uz.signa.tsd.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingQrTest {
    private val fp = "a".repeat(64)

    @Test
    fun parsesSeveralHosts() {
        val q = PairingQr.parse("signa://pair?v=1&h=192.168.1.10:7443,10.0.0.5:7443&c=ABCDE12345&fp=$fp")!!
        assertEquals(listOf("192.168.1.10:7443", "10.0.0.5:7443"), q.hosts)
        assertEquals("ABCDE12345", q.code)
        assertEquals(fp, q.fingerprint)
    }

    @Test
    fun acceptsOldSingleHostFormEncodedCommaAndUpperFingerprint() {
        val q = PairingQr.parse("  signa://pair?h=srv.local:7443%2Csrv2:7443&c=X&fp=${fp.uppercase()}\n")!!
        assertEquals(listOf("srv.local:7443", "srv2:7443"), q.hosts)
        assertEquals(fp, q.fingerprint)
    }

    @Test
    fun rejectsForeignOrBroken() {
        assertNull(PairingQr.parse("https://example.com"))
        assertNull(PairingQr.parse("4780000005019"))
        assertNull(PairingQr.parse("signa://pair?v=2&h=a:1&c=X&fp=$fp"))
        assertNull(PairingQr.parse("signa://pair?v=1&h=&c=X&fp=$fp"))
        assertNull(PairingQr.parse("signa://pair?v=1&h=a:1&c=&fp=$fp"))
        assertNull(PairingQr.parse("signa://pair?v=1&h=a:1&c=X&fp=1234"))
        assertNull(PairingQr.parse("signa://pair?v=1&h=a b:1&c=X&fp=$fp"))
    }
}
