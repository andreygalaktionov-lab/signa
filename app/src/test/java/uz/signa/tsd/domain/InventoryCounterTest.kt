package uz.signa.tsd.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uz.signa.tsd.codes.BarcodeValidator
import uz.signa.tsd.scan.Gs

class InventoryCounterTest {
    private val gs = Gs.GS
    private val items = listOf(
        CatalogItem(1, "00-1", "ART-1", "Молоко 1 л", true, "4780000000014"),
        CatalogItem(2, "00-2", "ART-2", "Кефир 900 мл", false, "4780000000021"),
        CatalogItem(3, "00-3", "ART-3", "Сметана 400 г", false, "4780000000038"),
    )
    private val catalog = Catalog(items, mapOf("4780000000014" to 1L, "SG00000001" to 1L, "4780000000021" to 2L, "4780000000038" to 3L))
    private val lines = listOf(
        InvLine(1, "Молоко 1 л", "ART-1", "4780000000014", 1, plan = 3 * Qty.ONE, fact = 0 * Qty.ONE, foreign = false, extLineId = 11),
        InvLine(2, "Кефир 900 мл", "ART-2", "4780000000021", 2, plan = 2 * Qty.ONE, fact = 0 * Qty.ONE, foreign = false, extLineId = 12),
    )

    private fun marking(serial: String) = "0104780000000014" + "21" + serial + gs + "91EE07" + gs + "92" + "Z".repeat(44)

    private fun scan(c: InventoryCounter, raw: String): Pair<InvDecision, InvLine?> {
        val n = Gs.normalize(raw)
        val d = c.decide(BarcodeValidator.check(n.text, gs1Flag = n.gs1), Ids.uuid())
        return d to c.commit(d)
    }

    @Test fun eanCode128AndMarkingCountTheSameLine() {
        val c = InventoryCounter(lines, catalog)
        scan(c, "4780000000014")
        scan(c, "SG00000001")
        val (d, line) = scan(c, marking("AAAAAAAAAAAAA"))
        assertTrue(d is InvDecision.Count)
        assertEquals(3 * Qty.ONE, line!!.fact)
        assertTrue(line.done)
        assertEquals(1, c.positionsCounted)
        assertEquals(3 * Qty.ONE, c.pieces)
    }

    /** Один код у нескольких товаров: спрашиваем, считаем выбранный со своим коэффициентом упаковки. */
    @Test fun sharedBarcodeCountsTheChosenItem() {
        val code = "4780000000021"
        val shared = Catalog(items, mapOf(code to 3L, "4780000000014" to 1L), emptyMap(),
            mapOf(code to listOf(BarcodeOwner(3), BarcodeOwner(2, 12 * Qty.ONE)), "4780000000014" to listOf(BarcodeOwner(1), BarcodeOwner(3))))
        val c = InventoryCounter(lines, shared)
        val check = BarcodeValidator.check(code)
        assertEquals("task items first", listOf(2L, 3L), c.choices(check).map { it.id })
        val line = c.commit(c.decide(check, Ids.uuid(), chosen = c.choices(check).first()))!!
        assertEquals(2L to 12 * Qty.ONE, line.itemId to line.fact)
        assertEquals(1 * Qty.ONE, c.commit(c.decide(check, Ids.uuid(), chosen = shared.item(3)))!!.fact)
        assertEquals(listOf(3L, 2L), shared.search(code).map { it.id })

        // Повтор кода маркировки — без вопроса; второй товар удалён из справочника — выбирать не из чего.
        val n = Gs.normalize(marking("CCCCCCCCCCCCC"))
        val mark = BarcodeValidator.check(n.text, gs1Flag = n.gs1)
        assertEquals(2, c.choices(mark).size)
        c.commit(c.decide(mark, Ids.uuid(), chosen = shared.item(1)))
        assertTrue(c.choices(mark).isEmpty())
        assertTrue(c.decide(mark, Ids.uuid()) is InvDecision.DuplicateMark)
        assertTrue(Catalog(items.take(1), mapOf(code to 1L), emptyMap(), mapOf(code to listOf(BarcodeOwner(1), BarcodeOwner(2)))).choices(code).isEmpty())
    }

    @Test fun repeatedMarkingCodeIsRejectedNotCounted() {
        val c = InventoryCounter(lines, catalog)
        assertTrue(scan(c, marking("AAAAAAAAAAAAA")).first is InvDecision.Count)
        val (d, line) = scan(c, marking("AAAAAAAAAAAAA"))
        assertTrue(d is InvDecision.DuplicateMark)
        assertNull(line)
        assertEquals(1 * Qty.ONE, c.line(1)!!.fact)
        // Другая пачка того же товара — считается.
        assertTrue(scan(c, marking("BBBBBBBBBBBBB")).first is InvDecision.Count)
        assertEquals(2 * Qty.ONE, c.line(1)!!.fact)
    }

    @Test fun sameMarkingFromDifferentScannersIsOneKey() {
        val c = InventoryCounter(lines, catalog)
        scan(c, marking("AAAAAAAAAAAAA"))
        // ML Kit — ведущий GS; AIM-префикс сканера — тот же код маркировки.
        assertTrue(scan(c, "$gs" + marking("AAAAAAAAAAAAA")).first is InvDecision.DuplicateMark)
        assertTrue(scan(c, "]d2" + marking("AAAAAAAAAAAAA")).first is InvDecision.DuplicateMark)
        // Сканер потерял GS — восстановлен по шаблону, ключ (GTIN + серийный) тот же.
        val lost = marking("AAAAAAAAAAAAA").replace(gs.toString(), "")
        assertTrue(scan(c, lost).first is InvDecision.DuplicateMark)
        assertEquals(1 * Qty.ONE, c.line(1)!!.fact)
    }

    @Test fun markReservedAtDecideSoFastRepeatIsCaughtBeforeCommit() {
        val c = InventoryCounter(lines, catalog)
        val check = BarcodeValidator.check(marking("AAAAAAAAAAAAA"))
        val d1 = c.decide(check, Ids.uuid())
        val d2 = c.decide(check, Ids.uuid()) // запись первого ещё не закончилась
        assertTrue(d1 is InvDecision.Count)
        assertTrue(d2 is InvDecision.DuplicateMark)
    }

    @Test fun rollbackReleasesMarkSoScanCanBeRepeated() {
        val c = InventoryCounter(lines, catalog)
        val check = BarcodeValidator.check(marking("AAAAAAAAAAAAA"))
        val d1 = c.decide(check, Ids.uuid())
        c.rollback(d1) // запись в базу не удалась
        assertEquals(0 * Qty.ONE, c.line(1)!!.fact)
        assertTrue(c.decide(check, Ids.uuid()) is InvDecision.Count)
    }

    @Test fun undoRevertsFactAndReleasesMark() {
        val c = InventoryCounter(lines, catalog)
        scan(c, "4780000000021")
        scan(c, marking("AAAAAAAAAAAAA"))
        val u = c.peekUndo()!!
        assertEquals(1L, u.itemId)
        assertNotNull(u.markKey)
        val draft = c.undoDraft(u, Ids.uuid(), 0, 0)
        assertEquals(EventKind.UNDO, draft.kind)
        assertEquals(u.scanUuid, draft.undoOf)
        assertEquals(-1 * Qty.ONE, draft.lineDelta)
        assertEquals(0 * Qty.ONE, c.commitUndo(u)!!.fact)
        // Код маркировки снова можно сканировать.
        assertTrue(scan(c, marking("AAAAAAAAAAAAA")).first is InvDecision.Count)
        // Отмена идёт с конца: дальше — повторный скан маркировки, затем кефир.
        c.commitUndo(c.peekUndo()!!)
        val k = c.peekUndo()!!
        assertEquals(2L, k.itemId)
        c.commitUndo(k)
        assertNull(c.peekUndo())
        assertEquals(0 * Qty.ONE, c.pieces)
    }

    @Test fun undoStackRestoredFromDb() {
        val restored = listOf(Undoable("u1", 2, 1 * Qty.ONE, null))
        val c = InventoryCounter(lines.map { if (it.itemId == 2L) it.copy(fact = 1 * Qty.ONE) else it }, catalog, emptyList(), restored)
        assertEquals("u1", c.peekUndo()!!.scanUuid)
        assertEquals(0 * Qty.ONE, c.commitUndo(c.peekUndo()!!)!!.fact)
    }

    @Test fun countedMarksRestoredFromDbBlockRepeat() {
        val key = CodeInput.markKey(BarcodeValidator.check(marking("AAAAAAAAAAAAA")))!!
        val c = InventoryCounter(lines, catalog, listOf(key))
        assertTrue(scan(c, marking("AAAAAAAAAAAAA")).first is InvDecision.DuplicateMark)
    }

    @Test fun itemNotInTaskAddsForeignLine() {
        val c = InventoryCounter(lines, catalog)
        val (d, line) = scan(c, "4780000000038")
        assertTrue(d is InvDecision.Count && !d.inTask)
        assertTrue(line!!.foreign)
        assertEquals(0 * Qty.ONE, line.plan)
        assertEquals(1 * Qty.ONE, line.fact)
        assertTrue(line.over)
        assertEquals(3, line.lineNo)
        assertEquals(3, c.positionsTotal)
    }

    @Test fun unknownAndRejectedCodesDoNotCount() {
        val c = InventoryCounter(lines, catalog)
        val (d1, _) = scan(c, "4601234567893") // валидный EAN, нет в справочнике
        assertTrue(d1 is InvDecision.NotFound)
        scan(c, "4601234567893")
        assertEquals(1, c.unknownCount) // разные коды, а не сканы
        val (d2, _) = scan(c, "https://bahor.uz/promo")
        assertTrue(d2 is InvDecision.Rejected)
        assertEquals(BarcodeValidator.Reasons.URL, d2.check.reason)
        assertEquals(0 * Qty.ONE, c.pieces)
        // Отклонённый фильтром код — только в журнал устройства, на службу не уходит.
        assertFalse(c.draft(d2, "https://bahor.uz/promo", "test", 0, 0).syncable)
        assertTrue(c.draft(d1, "4601234567893", "test", 0, 0).syncable)
    }

    @Test fun draftCarriesWhatTheServerNeeds() {
        val c = InventoryCounter(lines, catalog)
        val raw = marking("AAAAAAAAAAAAA")
        val d = c.decide(BarcodeValidator.check(raw), "uuid-1")
        val e = c.draft(d, raw, "intent:idata", 1_766_310_902_120, 5)
        assertEquals("uuid-1", e.uuid)
        assertEquals(EventKind.SCAN, e.kind)
        assertEquals("marking", e.codeType)
        assertEquals("4780000000014", e.value)
        assertEquals(1L, e.itemId)
        assertEquals(1 * Qty.ONE, e.qty)
        assertEquals(raw, e.marking)
        assertEquals("AAAAAAAAAAAAA", e.serial)
        assertTrue(e.counted)
        assertEquals("2025-12-21T09:55:02.120Z", Utc.iso(e.deviceTimeUtcMs))
    }

    @Test fun discrepancies() {
        val c = InventoryCounter(lines, catalog)
        repeat(3) { scan(c, "4780000000014") }
        assertEquals(1, c.discrepancies) // кефир 0 из 2
        repeat(2) { scan(c, "4780000000021") }
        assertEquals(0, c.discrepancies)
        scan(c, "4780000000021")
        assertEquals(1, c.discrepancies) // перебор
    }

    @Test fun quantityAfterScanCountsUnitsOfTheBarcode() {
        val cat = Catalog(items, mapOf("4780000000014" to 1L, "4780000000021" to 2L), mapOf("4780000000021" to 12 * Qty.ONE))
        val c = InventoryCounter(lines, cat)
        val d = c.decide(BarcodeValidator.check("4780000000021"), Ids.uuid(), 5 * Qty.ONE)
        val e = c.draft(d, "4780000000021", "keyboard", 0, 0)
        assertEquals(5 * Qty.ONE, e.units) // на службу — 5 коробов
        assertEquals(60 * Qty.ONE, e.lineDelta) // в строке — штуки
        assertEquals(60 * Qty.ONE, c.commit(d)!!.fact)
        assertEquals(0 * Qty.ONE, c.commitUndo(c.peekUndo()!!)!!.fact)
        val km = c.decide(BarcodeValidator.check(marking("CCCCCCCCCCCCC"), gs1Flag = true), Ids.uuid(), 5 * Qty.ONE)
        assertEquals(1 * Qty.ONE, (km as InvDecision.Count).qty) // код маркировки — одна пачка
    }
}
