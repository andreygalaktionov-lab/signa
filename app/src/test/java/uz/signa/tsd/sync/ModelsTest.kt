package uz.signa.tsd.sync

import uz.signa.tsd.domain.Qty
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uz.signa.tsd.domain.DiscKind
import uz.signa.tsd.domain.OpPolicy

/** Этап 4b: разбор сводки расхождений службы и признаков строк задания (правится ли, добавлена ли сканом). */
class ModelsTest {
    @Test
    fun discrepanciesFromService() {
        val j = JSONObject(
            """{"uuid":"t","status":"in_progress","version":3,"shortage":"forbid","foreign":"warn","blocked":"err.shortage_forbidden",
               "total":2,"matched":0,"lines":[
                 {"item":501,"kind":"shortage","plan":"5","fact":"1","lines":[991]},
                 {"item":502,"kind":"surplus","plan":"10","fact":"12.0","lines":[992,993]},
                 {"item":503,"kind":"foreign","fact":"2","lines":[994]},
                 {"item":504,"kind":"something_new","fact":"1","lines":[995]}]}""",
        )
        val s = Parse.discrepancies(j, OpPolicy())
        assertTrue(s.fromService)
        assertTrue(s.blocked)
        assertEquals(listOf(DiscKind.SHORTAGE, DiscKind.SURPLUS, DiscKind.FOREIGN), s.lines.map { it.kind })
        assertEquals(5 * Qty.ONE, s.lines[0].plan)
        assertEquals(12 * Qty.ONE, s.lines[1].fact)
        assertNull(s.lines[2].plan)
        assertEquals(listOf(991L, 992L, 993L, 994L), s.confirmedLineIds)
        assertEquals(2, s.total)

        // Поля blocked нет — блокирует ли, решает настройка «Недобор» из ответа службы.
        val allow = JSONObject("""{"shortage":"allow","total":1,"matched":0,"lines":[{"item":1,"kind":"shortage","plan":"2","fact":"0","lines":[1]}]}""")
        assertFalse(Parse.discrepancies(allow, OpPolicy(shortage = "forbid")).blocked)
        val forbid = JSONObject("""{"shortage":"forbid","total":1,"matched":0,"lines":[{"item":1,"kind":"shortage","plan":"2","fact":"0","lines":[1]}]}""")
        assertTrue(Parse.discrepancies(forbid, OpPolicy()).blocked)
    }

    @Test
    fun itemLinesMarkEditableAndAdded() {
        val j = JSONObject(
            """{"uuid":"t","version":1,"kind":"inventory","number":"ИНВ-1","status":"in_progress","settings":{"show_plan":false,"manual_qty":"all"},
               "lines":[{"id":1,"item":10,"package":null,"fact":"2"},
                        {"id":2,"item":20,"package":null,"fact":"1"},{"id":3,"item":20,"package":7,"fact":"1"},
                        {"id":4,"item":30,"package":7,"fact":"1"},
                        {"id":5,"item":40,"package":null,"fact":"3","added":true}],
               "packages":[{"id":7,"item":20,"name":"короб","factor":"12"}]}""",
        )
        val lines = Parse.fullTask(j).itemLines().associateBy { it.item }
        assertTrue(lines[10]!!.editable)
        assertFalse(lines[10]!!.added)
        assertFalse(lines[20]!!.editable) // строка в штуках + строка коробами
        assertEquals(13 * Qty.ONE, lines[20]!!.fact)
        assertEquals(2L, lines[20]!!.lineId) // строка в штуках
        assertFalse(lines[30]!!.editable) // только строка в упаковках
        assertTrue(lines[40]!!.editable && lines[40]!!.added)
    }
}
