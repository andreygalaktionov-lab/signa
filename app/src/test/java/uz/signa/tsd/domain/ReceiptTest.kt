package uz.signa.tsd.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uz.signa.tsd.codes.BarcodeValidator

/** Приёмка на ТСД (ADR-0014): лишнее и товар не из документа принимаются с предупреждением; запреты — по настройке. */
class ReceiptTest {
    private val ean = "4780000000014"
    private val other = "4780000000038"
    private val catalog = Catalog(listOf(CatalogItem(1, "1", "", "Сок", false, ean), CatalogItem(3, "3", "", "Чай", false, other)), mapOf(ean to 1L, other to 3L))
    private val policy = OpPolicy.defaults("receipt")
    private val noOver = policy.copy(over = OpPolicy.FORBID)

    private fun counter(p: OpPolicy) = InventoryCounter(
        listOf(InvLine(1, "Сок", "", ean, 1, 2 * Qty.ONE, 0, foreign = false, extLineId = 11)), catalog,
        foreignAllowed = p.foreignAllowed, overAllowed = p.overAllowed)

    private fun scan(c: InventoryCounter, raw: String, units: Long = Qty.ONE) = c.decide(BarcodeValidator.check(raw), Ids.uuid(), units).also { c.commit(it) }

    @Test fun extraAndForeignAreAcceptedAndDoNotBlockFinishing() {
        val c = counter(policy)
        assertTrue(scan(c, ean, 3 * Qty.ONE) is InvDecision.Count)
        assertTrue(c.extra(c.line(1)!!)) // предупредить: больше документа
        assertFalse((scan(c, other) as InvDecision.Count).inTask)
        assertFalse(c.extra(c.line(3)!!)) // про него предупреждение своё
        val s = DiscSummary.local(c.lines, policy)
        assertEquals(1, s.surplus)
        assertEquals(1, s.foreign)
        assertFalse(s.blocked)
    }

    @Test fun forbiddenExtraDoesNotLimitItemsOutsideTheDocument() {
        val c = counter(noOver)
        assertTrue(scan(c, ean, 3 * Qty.ONE) is InvDecision.Over)
        assertTrue(scan(c, ean, 2 * Qty.ONE) is InvDecision.Count)
        repeat(3) { assertTrue(scan(c, other) is InvDecision.Count) }
        assertFalse(c.overLimit(3, 50 * Qty.ONE))
        assertTrue(c.overLimit(1, 3 * Qty.ONE))
        assertFalse(DiscSummary.local(c.lines, noOver).blocked)
    }

    @Test fun whenBothAreForbiddenForeignGoodsBlockFinishing() {
        val p = noOver.copy(foreign = OpPolicy.FORBID)
        val c = counter(p)
        assertTrue(scan(c, other) is InvDecision.Foreign)
        // Строку убрали из документа, когда часть уже приняли.
        val removed = InvLine(3, "Чай", "", other, 2, 0, Qty.ONE, foreign = true, extLineId = 12)
        assertTrue(DiscSummary.local(listOf(removed), p).overBlocked)
        assertFalse(DiscSummary.local(listOf(removed), noOver).blocked)
    }
}
