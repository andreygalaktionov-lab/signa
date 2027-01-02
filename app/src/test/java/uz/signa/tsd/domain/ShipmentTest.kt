package uz.signa.tsd.domain

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uz.signa.tsd.codes.BarcodeValidator
import uz.signa.tsd.scan.Gs
import uz.signa.tsd.sync.Parse

/** Отгрузка на ТСД (ADR-0013): больше заказа не берём, чужой товар не берём, недобор — после подтверждения. */
class ShipmentTest {
    private val gs = Gs.GS
    private val ean = "4780000000014"
    private val box = "4780000000021"
    private val other = "4780000000038"
    private val items = listOf(
        CatalogItem(1, "1", "", "Сок", true, ean),
        CatalogItem(3, "3", "", "Чай", false, other),
    )
    private val catalog = Catalog(items, mapOf(ean to 1L, box to 1L, other to 3L), mapOf(box to 12 * Qty.ONE))
    private val policy = OpPolicy.defaults("shipment")

    private fun counter(plan: Long, fact: Long = 0, p: OpPolicy = policy) = InventoryCounter(
        listOf(InvLine(1, "Сок", "", ean, 1, plan * Qty.ONE, fact * Qty.ONE, foreign = false, extLineId = 11)), catalog,
        foreignAllowed = p.foreignAllowed, overAllowed = p.overAllowed)

    private fun check(raw: String) = Gs.normalize(raw).let { BarcodeValidator.check(it.text, gs1Flag = it.gs1) }
    private fun scan(c: InventoryCounter, raw: String, units: Long = Qty.ONE) = c.decide(check(raw), Ids.uuid(), units).also { c.commit(it) }
    private fun mark(serial: String) = "01047800000000142" + "1" + serial + gs + "91EE07" + gs + "92" + "Z".repeat(44)

    @Test fun boxCountsItsPiecesAndIsRefusedWholeWhenItDoesNotFit() {
        val c = counter(24)
        assertEquals(12 * Qty.ONE, (scan(c, box) as InvDecision.Count).qty)
        scan(c, ean)
        val over = scan(c, box) as InvDecision.Over
        assertEquals(11 * Qty.ONE, over.left)
        assertEquals(12 * Qty.ONE, over.qty)
        assertEquals(13 * Qty.ONE, c.line(1)!!.fact)
        val draft = c.draft(over, box, "t", 0, 0)
        assertFalse(draft.syncable)
        assertEquals(0L, draft.lineDelta)
        assertTrue(scan(c, ean, 11 * Qty.ONE) is InvDecision.Count)
        assertTrue(c.line(1)!!.done)
        assertTrue(scan(c, ean) is InvDecision.Over)
    }

    @Test fun fastScansDecidedBeforeSavingDoNotExceedThePlanTogether() {
        val c = counter(2)
        val d = List(4) { c.decide(check(ean), Ids.uuid()) } // пачка камеры: решения раньше записи
        assertEquals(listOf(true, true, false, false), d.map { it is InvDecision.Count })
        c.rollback(d[0]) // запись не удалась — место освободилось
        c.commit(d[1])
        assertTrue(scan(c, ean) is InvDecision.Count)
        assertTrue(scan(c, ean) is InvDecision.Over)
        assertEquals(2 * Qty.ONE, c.line(1)!!.fact)
    }

    @Test fun refusedMarkingCodeCanBeUsedLater() {
        val c = counter(1, fact = 1)
        assertTrue(scan(c, mark("AAAAAAAAAAAAA")) is InvDecision.Over)
        c.commitEdit(c.editDraft(1, null, Ids.uuid(), 0, 0)!!)
        assertTrue(scan(c, mark("AAAAAAAAAAAAA")) is InvDecision.Count)
        assertTrue(scan(c, mark("AAAAAAAAAAAAA")) is InvDecision.DuplicateMark)
    }

    @Test fun otherItemIsRefusedAndEditsRespectThePlan() {
        val c = counter(5)
        assertTrue(scan(c, other) is InvDecision.Foreign)
        assertTrue(c.overLimit(1, 6 * Qty.ONE))
        assertFalse(c.overLimit(1, 5 * Qty.ONE))
        // План уменьшили в 1С: собрано 9 при плане 5 — убрать часть можно, прибавить нельзя.
        val reduced = counter(5, fact = 9)
        assertFalse(reduced.overLimit(1, 7 * Qty.ONE))
        assertTrue(reduced.overLimit(1, 10 * Qty.ONE))
        assertEquals(0L, (scan(reduced, ean) as InvDecision.Over).left)
    }

    @Test fun overAllowedBySettingAndPolicyIsReadFromSync() {
        val p = OpPolicy.of(null, null, null, "\"warn\"", "\"on\"", policy)
        assertTrue(p.overAllowed && p.askComment && !p.foreignAllowed)
        assertFalse(policy.overAllowed || policy.askComment)
        assertEquals("allow", policy.shortage)
        val c = counter(1, fact = 1, p = p)
        assertTrue(scan(c, ean) is InvDecision.Count)
        assertTrue(c.line(1)!!.over)
        // Инвентаризация не изменилась.
        assertEquals(OpPolicy("all", "allow", "warn", "warn", "off"), OpPolicy.defaults("inventory"))
    }

    @Test fun summaryBlocksExtraButNotShortage() {
        fun s(fact: Long, foreign: Boolean = false) = DiscSummary.local(
            listOf(InvLine(1, "Сок", "", ean, 1, if (foreign) 0 else 5 * Qty.ONE, fact * Qty.ONE, foreign, 11)), policy)
        assertFalse(s(3).blocked)
        assertEquals(1, s(3).shortage)
        assertTrue(s(6).blocked && s(6).overBlocked)
        assertTrue(s(1, foreign = true).overBlocked)
        assertFalse(s(5).blocked)
    }

    @Test fun lineRemovedFromTheOrderStaysVisibleWhileItHasPickedItems() {
        val j = JSONObject("""{"uuid":"u","kind":"shipment","counterparty":"ООО Клиент","settings":{"show_plan":true},
            "lines":[{"id":1,"item":1,"plan":"5","fact":"2","removed":true},{"id":2,"item":3,"plan":"4","fact":"0","removed":true}]}""")
        val t = Parse.fullTask(j)
        assertEquals("ООО Клиент", t.counterparty)
        val l = t.itemLines().single()
        assertTrue(l.added)
        assertEquals(0L, l.plan)
        assertEquals(2 * Qty.ONE, l.fact)
        assertTrue(Parse.discrepancies(JSONObject("""{"blocked":"err.over_finish","lines":[]}"""), policy).overBlocked)
        assertNull(Parse.fullTask(JSONObject("""{"uuid":"u"}""")).counterparty)
    }
}
