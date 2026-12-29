package uz.signa.tsd.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uz.signa.tsd.codes.BarcodeValidator
import uz.signa.tsd.codes.CodeKind

class DemoSeedTest {
    @Test fun everyDemoBarcodePassesFilterAndIsCanonical() {
        val codes = DemoSeed.barcodes()
        assertEquals(DemoSeed.ITEMS * 2, codes.size)
        assertEquals(codes.size, codes.map { it.value }.toSet().size)
        for (b in codes) {
            val r = BarcodeValidator.check(b.value)
            assertTrue("${b.value}: ${r.reason}", r.ok)
            assertEquals(b.value, r.value) // хранится в том же виде, что ищет скан
        }
    }

    @Test fun eanMatchesSpikeTestPage() {
        // Те же коды, что рисует tools/spike-tsd/test-barcodes.html (строка 1 и 300).
        assertEquals("4780000000014", DemoSeed.ean13(1))
        assertEquals("SG00000001", DemoSeed.code128(1))
        assertTrue(DemoSeed.ean13(300).startsWith("478000000300"))
    }

    @Test fun markingCodeOfDemoItemResolvesByGtin() {
        val raw = "010" + DemoSeed.ean13(5) + "21" + "ABCDEFGHIJKLM" + '\u001D' + "91EE07" + '\u001D' + "92" + "Z".repeat(44)
        val r = BarcodeValidator.check(raw)
        assertEquals(CodeKind.Marking, r.kind)
        assertEquals(DemoSeed.ean13(5), r.value)
    }

    @Test fun inventoryPlansAreDeterministic() {
        assertEquals(DemoSeed.TASK_LINES, DemoSeed.plans().size)
        assertEquals(DemoSeed.plans(), DemoSeed.plans())
        assertTrue(DemoSeed.plans().all { it / 1000 in 1..24 && it % 1000 == 0L })
    }

    @Test fun pinHashVerifiesAndRejects() {
        val h = Pin.hash("1234", iterations = 1000)
        assertTrue(h.startsWith("pbkdf2\$1000\$"))
        assertTrue(Pin.verify("1234", h))
        assertFalse(Pin.verify("1235", h))
        assertFalse(Pin.verify("1234", "garbage"))
        assertFalse(h == Pin.hash("1234", iterations = 1000)) // соль своя у каждого хеша
    }

    @Test fun demoUsersHaveBadgeAndPin() {
        val u = DemoSeed.users().first()
        assertTrue(Pin.verify(DemoSeed.DEMO_PIN, u.pinHash))
        assertNotNull(u.badgeHash)
        assertEquals(Pin.badgeHash(DemoSeed.DEMO_BADGE), u.badgeHash)
    }
}
