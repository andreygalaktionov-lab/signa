package uz.signa.tsd.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uz.signa.tsd.codes.BarcodeValidator
import uz.signa.tsd.scan.Gs

/** Этап 4b: настройки операции, права на правку, сводка расхождений, правка строки и запрет товара не из задания. */
class PolicyTest {
    private val items = listOf(
        CatalogItem(1, "00-1", "ART-1", "Молоко 1 л", false, "4780000000014"),
        CatalogItem(2, "00-2", "ART-2", "Кефир 900 мл", false, "4780000000021"),
        CatalogItem(3, "00-3", "ART-3", "Сметана 400 г", false, "4780000000038"),
    )
    private val catalog = Catalog(items, mapOf("4780000000014" to 1L, "4780000000021" to 2L, "4780000000038" to 3L))
    private fun lines() = listOf(
        InvLine(1, "Молоко 1 л", "ART-1", "4780000000014", 1, plan = 3 * Qty.ONE, fact = 0 * Qty.ONE, foreign = false, extLineId = 11),
        InvLine(2, "Кефир 900 мл", "ART-2", "4780000000021", 2, plan = 2 * Qty.ONE, fact = 0 * Qty.ONE, foreign = false, extLineId = 12, editable = false),
    )

    private fun scan(c: InventoryCounter, raw: String): Pair<InvDecision, InvLine?> {
        val n = Gs.normalize(raw)
        val d = c.decide(BarcodeValidator.check(n.text, gs1Flag = n.gs1), Ids.uuid())
        return d to c.commit(d)
    }

    @Test fun policyDefaultsAndParsingFromSync() {
        // Как в службе: инвентаризация — правка всем, недобор разрешён, товар не из задания — с предупреждением.
        assertEquals(OpPolicy("all", "allow", "warn"), OpPolicy.of(null, null, null))
        assertEquals(OpPolicy("all", "forbid", "forbid"), OpPolicy.of("\"all\"", "\"forbid\"", "\"forbid\""))
        // Незнакомое значение, не строка JSON или вариант «с подтверждением старшего», которого больше нет, — по умолчанию.
        assertEquals(OpPolicy("all", "allow", "warn"), OpPolicy.of("\"everyone\"", "\"senior\"", "true"))
        // «Старший» из прежних версий панели — тоже по умолчанию: такой роли больше нет (ADR-0009).
        assertEquals("all", OpPolicy.of("\"senior\"", null, null).manualQty)
        assertEquals("forbid", OpPolicy.of("\"forbid\"", null, null).manualQty)
        assertEquals("op:inventory/manual_qty", OpPolicy.metaKey("inventory", "manual_qty"))
    }

    @Test fun setQtyPermissionBySetting() {
        assertTrue(OpPolicy().canSetQty)
        assertTrue(OpPolicy(manualQty = "all").canSetQty)
        assertFalse(OpPolicy(manualQty = "forbid").canSetQty)
    }

    @Test fun qtyInputIsDigitsOnly() {
        assertEquals(0 * Qty.ONE, QtyInput.parse("0"))
        assertEquals(15 * Qty.ONE, QtyInput.parse(" 15 "))
        assertEquals(9_999_999 * Qty.ONE, QtyInput.parse("9999999"))
        assertNull(QtyInput.parse(""))
        assertNull(QtyInput.parse("-1"))
        assertEquals(1500L, QtyInput.parse("1.5"))
        assertEquals(1250L, QtyInput.parse("1,25"))
        assertEquals(5L, QtyInput.parse("0.005"))
        assertNull("pieces are whole", QtyInput.parse("1.5", fraction = false))
        for (bad in listOf("1.2345", ".5", "1.", "1.2.3", "1,2,3")) assertNull(bad, QtyInput.parse(bad))
        assertNull(QtyInput.parse("12a"))
        assertNull(QtyInput.parse("4780000000014")) // штрихкод, введённый сканером-клавиатурой в поле
    }

    @Test fun summarySourceDependsOnConnectionAndPlan() {
        assertEquals(SummarySource.LOCAL, FinishFlow.source(paired = false, online = false, showPlan = false))
        assertEquals(SummarySource.SERVICE, FinishFlow.source(paired = true, online = true, showPlan = false))
        assertEquals(SummarySource.SERVICE, FinishFlow.source(paired = true, online = true, showPlan = true))
        assertEquals(SummarySource.LOCAL, FinishFlow.source(paired = true, online = false, showPlan = true))
        // Слепой пересчёт без связи: плана на ТСД нет — сводку не показать, завершить нельзя.
        assertEquals(SummarySource.NEED_CONNECTION, FinishFlow.source(paired = true, online = false, showPlan = false))
    }

    @Test fun localSummaryClassifiesAndBlocksOnlyShortageWhenForbidden() {
        val ls = listOf(
            InvLine(1, "Молоко", "A1", "", 1, plan = 3 * Qty.ONE, fact = 1 * Qty.ONE, foreign = false, extLineId = 11),
            InvLine(2, "Кефир", "A2", "", 2, plan = 2 * Qty.ONE, fact = 5 * Qty.ONE, foreign = false, extLineId = 12),
            InvLine(3, "Сметана", "A3", "", 3, plan = 4 * Qty.ONE, fact = 4 * Qty.ONE, foreign = false, extLineId = 13),
            InvLine(4, "Чай", "A4", "", 4, plan = 0 * Qty.ONE, fact = 2 * Qty.ONE, foreign = true, extLineId = null),
            InvLine(5, "Кофе", "A5", "", 5, plan = 0 * Qty.ONE, fact = 0 * Qty.ONE, foreign = true, extLineId = 15),
        )
        val s = DiscSummary.local(ls, OpPolicy())
        assertEquals(listOf(DiscKind.SHORTAGE, DiscKind.SURPLUS, DiscKind.FOREIGN), s.lines.map { it.kind })
        assertEquals(3, s.total)
        assertEquals(1, s.matched)
        assertEquals(Triple(1, 1, 1), Triple(s.shortage, s.surplus, s.foreign))
        assertFalse(s.blocked)
        assertFalse(s.fromService)
        // Подтверждаются строки службы; строка, добавленная на ТСД (id службы ещё нет), в список не попадает.
        assertEquals(listOf(11L, 12L), s.confirmedLineIds)
        assertTrue(DiscSummary.local(ls, OpPolicy(shortage = "forbid")).blocked)
        assertFalse(DiscSummary.local(ls.filter { it.itemId != 1L }, OpPolicy(shortage = "forbid")).blocked)
        assertTrue(DiscSummary.local(ls.filter { it.itemId == 3L }, OpPolicy()).lines.isEmpty())
    }

    @Test fun foreignItemForbiddenIsNotCountedAndNotSent() {
        val c = InventoryCounter(lines(), catalog, foreignAllowed = false)
        val (d, line) = scan(c, "4780000000038")
        assertTrue(d is InvDecision.Foreign)
        assertNull(line)
        assertNull(c.line(3))
        val draft = c.draft(d, "4780000000038", "test", 0, 0)
        assertFalse(draft.syncable)
        assertEquals(InventoryCounter.REASON_FOREIGN, draft.reason)
        assertEquals(0 * Qty.ONE, draft.lineDelta)
        // Настройку сменили на «с предупреждением» — тот же товар добавляется строкой.
        c.foreignAllowed = true
        val (d2, l2) = scan(c, "4780000000038")
        assertTrue(d2 is InvDecision.Count && !d2.inTask)
        assertTrue(l2!!.foreign)
        // Товар из задания при запрете считается как обычно.
        c.foreignAllowed = false
        assertTrue(scan(c, "4780000000014").first is InvDecision.Count)
    }

    @Test fun setQtyAndResetLineDraftsCarryDeltaAndServiceLine() {
        val c = InventoryCounter(lines(), catalog)
        scan(c, "4780000000014")
        scan(c, "4780000000014")
        val set = c.editDraft(1, 7 * Qty.ONE, "e1", 1000, 1)!!
        assertEquals(EventKind.SET_QTY, set.kind)
        assertEquals(7 * Qty.ONE, set.qty)
        assertEquals(5 * Qty.ONE, set.lineDelta) // 2 → 7
        assertEquals(11L, set.lineId)
        assertTrue(set.syncable)
        assertEquals(7 * Qty.ONE, c.commitEdit(set)!!.fact)
        // Сканы до правки больше не отменяются: на вершине стека — сама правка.
        assertEquals(EventKind.SET_QTY, c.peekUndo()!!.kind)
        assertNull(c.editDraft(1, 7 * Qty.ONE, "e2", 1000, 1)) // то же значение — ничего
        scan(c, "4780000000014")
        val reset = c.editDraft(1, null, "e3", 1000, 1)!!
        assertEquals(EventKind.RESET_LINE, reset.kind)
        assertEquals(-8 * Qty.ONE, reset.lineDelta)
        assertEquals(0 * Qty.ONE, c.commitEdit(reset)!!.fact)
        // Отмена обнуления возвращает факт.
        val u = c.peekUndo()!!
        assertEquals("e3", u.scanUuid)
        assertEquals(8 * Qty.ONE, c.commitUndo(u)!!.fact)
        // Товар в упаковках не правится; строки нет — тоже.
        assertNull(c.editDraft(2, 1 * Qty.ONE, "e4", 0, 0))
        assertNull(c.editDraft(99, 1 * Qty.ONE, "e5", 0, 0))
    }

    @Test fun editOfLineAddedOnTsdGoesByItem() {
        val c = InventoryCounter(lines(), catalog)
        scan(c, "4780000000038") // товар не из задания — строка на ТСД без id службы
        val d = c.editDraft(3, 4 * Qty.ONE, "e1", 0, 0)!!
        assertNull(d.lineId)
        assertEquals(3L, d.itemId)
        assertEquals(3 * Qty.ONE, d.lineDelta)
    }
}
