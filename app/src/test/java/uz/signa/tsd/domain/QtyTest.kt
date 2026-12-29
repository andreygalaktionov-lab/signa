package uz.signa.tsd.domain

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uz.signa.tsd.codes.BarcodeValidator
import uz.signa.tsd.sync.Parse

/** Мерные товары: 1,5 кг не превращается в 2 ни при вводе, ни в задании, ни в коэффициенте упаковки. */
class QtyTest {
    @Test fun textIsExact() {
        assertEquals("12", Qty.text(12_000))
        assertEquals("1.5", Qty.text(1_500))
        assertEquals("0.005", Qty.text(5))
        assertEquals("-1.25", Qty.text(-1_250))
        assertEquals("1.5 кг", Qty.show(1_500, MeasureUnit("кг")))
        assertEquals("3", Qty.show(3_000, MeasureUnit("шт")))
        assertEquals(10_000_000_000_000L, Qty.times(9_999_999_999L + 1, 1_000_000)) // без переполнения Long
    }

    @Test fun units() {
        for (u in listOf("кг", "КГ.", "kg", "м", "пог. м", "л", "м2")) assertTrue(u, Units.measured(u))
        for (u in listOf("", "шт", "dona", "короб")) assertFalse(u, Units.measured(u))
    }

    @Test fun measuredItemAsksQtyAndPackageDoesNot() {
        val cat = Catalog(listOf(CatalogItem(1, "1", "", "Сахар", false, "", MeasureUnit("кг")), CatalogItem(2, "2", "", "Сок", false, "", MeasureUnit("шт"))),
            mapOf("4601234567893" to 1L, "4780000000014" to 1L, "4780000000021" to 2L), mapOf("4780000000014" to 25 * Qty.ONE))
        assertTrue(cat.needsQty("4601234567893"))
        assertFalse("a 25 kg bag adds 25 at once", cat.needsQty("4780000000014"))
        assertFalse(cat.needsQty("4780000000021"))

        val c = InventoryCounter(emptyList(), cat)
        val d = c.decide(BarcodeValidator.check("4601234567893"), Ids.uuid(), QtyInput.parse("1,5")!!)
        val line = c.commit(d)!!
        assertEquals("1.5 кг", Qty.show(line.fact, line.unit))
        assertEquals(1_500L, c.draft(d, "4601234567893", "keyboard", 0, 0).units)
        assertEquals(26_500L, c.commit(c.decide(BarcodeValidator.check("4780000000014"), Ids.uuid()))!!.fact)
    }

    /** Признак из 1С главнее названия: «упак» может быть мерной, а «м» у штучного товара — нет. */
    @Test fun unitFlagFrom1cBeatsTheName() {
        val items = Parse.fullTask(JSONObject(
            """{"uuid":"t","version":1,"kind":"inventory","number":"1","status":"new","lines":[],"packages":[],"items":[
               {"id":1,"code":"1","name":"Кабель","unit":"бухта","measured":true},{"id":2,"code":"2","name":"Рулетка","unit":"м","measured":false},
               {"id":3,"code":"3","name":"Сахар","unit":"кг"},{"id":4,"code":"4","name":"Соль","unit":"кг","measured":null}]}""")).items
        assertEquals(listOf(true, false, null, null), items.map { it.measured })
        assertEquals(listOf(true, false, true, true), items.map { MeasureUnit.of(it.unit, it.measured).measured })
        assertEquals("1.5 бухта", Qty.show(1_500, MeasureUnit.of("бухта", true)))
    }

    @Test fun taskAndPackageKeepFractions() {
        val t = Parse.fullTask(JSONObject(
            """{"uuid":"t","version":1,"kind":"inventory","number":"1","status":"new","lines":[
               {"id":1,"item":10,"package":null,"plan":"12.5","fact":"1.25"},{"id":2,"item":20,"package":7,"plan":"3","fact":"2"}],
               "items":[{"id":10,"code":"1","name":"Сахар","unit":"кг"}],"packages":[{"id":7,"item":20,"name":"блок","factor":"6.5"}]}"""))
        val l = t.itemLines().associateBy { it.item }
        assertEquals(12_500L, l[10]!!.plan)
        assertEquals(1_250L, l[10]!!.fact)
        assertEquals(19_500L, l[20]!!.plan)
        assertEquals("кг", t.items.single().unit)
    }
}
