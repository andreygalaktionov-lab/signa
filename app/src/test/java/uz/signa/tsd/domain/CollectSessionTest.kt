package uz.signa.tsd.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uz.signa.tsd.codes.BarcodeValidator
import uz.signa.tsd.codes.Symbology

class CollectSessionTest {
    private val catalog = Catalog(
        listOf(CatalogItem(1, "00-1", "ART-1", "Молоко 1 л", true, "4780000000014")),
        mapOf("4780000000014" to 1L),
    )

    private fun scan(s: CollectSession, raw: String, sym: Symbology = Symbology.Unknown): CollectDecision {
        val d = s.decide(BarcodeValidator.check(raw, sym), Ids.uuid())
        s.commit(d)
        return d
    }

    @Test fun knownCodeGoesToItemUnknownToNoItemList() {
        val s = CollectSession(catalog)
        assertTrue(scan(s, "4780000000014") is CollectDecision.Known)
        assertTrue(scan(s, "4601234567893") is CollectDecision.Unbound)
        scan(s, "4601234567893")
        assertEquals(2, s.codes)
        assertEquals(1, s.withItemCount)
        assertEquals(1, s.unboundCount)
        assertEquals(2 * Qty.ONE, s.unbound.single().count) // сколько раз отсканирован
        assertNull(s.unbound.single().itemId)
    }

    @Test fun markingCodeBindsGtinNotWholeCode() {
        val s = CollectSession(catalog)
        val raw = "0104601234567893" + "21" + "ABCDEFGHIJKLM" + '\u001D' + "93dGVz"
        val d = scan(s, raw, Symbology.DataMatrix)
        assertTrue(d is CollectDecision.Unbound)
        assertEquals("4601234567893", s.unbound.single().value)
        assertEquals("marking", s.unbound.single().type)
        // EAN-13 той же пачки — та же запись.
        scan(s, "4601234567893")
        assertEquals(1, s.codes)
        assertEquals(2 * Qty.ONE, s.unbound.single().count)
    }

    @Test fun rejectedCodesAreNotCollected() {
        val s = CollectSession(catalog)
        val qr = scan(s, "https://bahor.uz", Symbology.Qr)
        assertTrue(qr is CollectDecision.Rejected)
        assertEquals(BarcodeValidator.Reasons.QR, qr.check.reason)
        assertTrue(scan(s, "https://bahor.uz/promo") is CollectDecision.Rejected)
        assertTrue(scan(s, "4780000000018") is CollectDecision.Rejected) // контрольная цифра
        assertEquals(0, s.codes)
        assertFalse(s.draft(qr, "https://bahor.uz", "camera", 0, 0).syncable)
    }

    @Test fun restoredEntriesContinueCounting() {
        val s = CollectSession(catalog, listOf(CollectEntry("4601234567893", "ean13", null, null, 3 * Qty.ONE)))
        scan(s, "4601234567893")
        assertEquals(4 * Qty.ONE, s.unbound.single().count)
    }

    @Test fun quantityAfterScanAndUndo() {
        val s = CollectSession(catalog)
        val d = s.decide(BarcodeValidator.check("4601234567893"), Ids.uuid(), 24 * Qty.ONE)
        assertEquals(24 * Qty.ONE, s.draft(d, "4601234567893", "keyboard", 0, 0).units)
        s.commit(d)
        val one = scan(s, "4601234567893")
        assertEquals(25 * Qty.ONE, s.unbound.single().count)
        assertEquals(one, s.peekUndo())
        s.commitUndo(one)
        assertEquals(24 * Qty.ONE, s.unbound.single().count)
        assertEquals(d.uuid, s.undoDraft(s.peekUndo()!!, Ids.uuid(), 0, 0).undoOf)
        s.commitUndo(d)
        assertEquals(0, s.codes) // кода больше нет — строка убрана
        assertNull(s.peekUndo())
        // Код маркировки — одна пачка, введённое количество не действует.
        val km = s.decide(BarcodeValidator.check("0104601234567893" + "21" + "ABCDEFGHIJKLM" + '\u001D' + "93dGVz", Symbology.DataMatrix), Ids.uuid(), 24 * Qty.ONE)
        assertEquals(1 * Qty.ONE, km.units)
    }
}
