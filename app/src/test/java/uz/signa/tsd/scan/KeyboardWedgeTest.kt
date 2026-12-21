package uz.signa.tsd.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardWedgeTest {
    private val out = mutableListOf<WedgeCode>()
    private val keys = mutableListOf<String>()
    private val wedge = KeyboardWedge(onKeys = { keys += it }) { out += it }

    private fun type(s: String, start: Long, stepMs: Long = 5): Long {
        var t = start
        for (c in s) { wedge.key(WedgeKey.Text(c), t); t += stepMs }
        return t
    }

    private fun ticks(from: Long, to: Long) {
        var now = from
        while (now <= to) { wedge.tick(now); now += 50 }
    }

    @Test fun enterEndsFastCode() {
        val t = type("4780000000017", 1000)
        assertTrue(wedge.key(WedgeKey.Enter, t))
        assertEquals(1, out.size)
        assertEquals("4780000000017", out[0].raw)
        assertEquals(WedgeEnd.ENTER, out[0].end)
        assertEquals(t, out[0].lastKeyAt)
        assertTrue(keys.isEmpty())
    }

    @Test fun enterOnEmptyBufferNotConsumed() {
        assertFalse(wedge.key(WedgeKey.Enter, 0))
        assertTrue(out.isEmpty())
    }

    @Test fun tabEnds() {
        val t = type("12345678", 0)
        wedge.key(WedgeKey.Tab, t)
        assertEquals(WedgeEnd.TAB, out.single().end)
    }

    @Test fun ctrlBracketRestoresGs() {
        // «Сканер-клавиатура» не может напечатать 0x1D — шлёт Ctrl+]; слой ввода возвращает GS.
        var t = type("0104600000000000215abc", 0)
        wedge.key(WedgeKey.Gs, t); t += 5
        t = type("93dGVz", t)
        wedge.key(WedgeKey.Enter, t)
        val c = out.single()
        assertEquals("0104600000000000215abc${Gs.GS}93dGVz", c.raw)
        assertTrue(c.ctrlGs)
    }

    @Test fun pauseEndsCodeWithoutSuffix() {
        val last = type("4780000000017", 0) - 5
        wedge.tick(last + 50)
        wedge.tick(last + 100)
        assertTrue(out.isEmpty())
        wedge.tick(last + 150)
        wedge.tick(last + 200)
        val c = out.single()
        assertEquals(WedgeEnd.PAUSE, c.end)
        assertEquals(last, c.lastKeyAt)
    }

    @Test fun lateTickDoesNotCutCode() {
        // Главный поток был занят: первая проверка паузы пришла через 400 мс — тишина не засчитывается.
        val last = type("47800000", 0) - 5
        wedge.tick(last + 50)
        wedge.tick(last + 450)
        assertTrue(out.isEmpty())
        val t = type("00017", last + 5)
        wedge.key(WedgeKey.Enter, t)
        assertEquals("4780000000017", out.single().raw)
    }

    @Test fun shortFastInputGoesToScreenAsKeys() {
        val last = type("123", 0) - 5
        ticks(last + 50, last + 500)
        assertTrue(out.isEmpty())
        assertEquals(listOf("123"), keys)
        assertEquals("", wedge.pending)
    }

    @Test fun singleDigitKeyGoesToScreenAfterPause() {
        // Экран операций: «1» с клавиатуры ТСД открывает инвентаризацию.
        wedge.key(WedgeKey.Text('1'), 0)
        ticks(50, 300)
        assertEquals(listOf("1"), keys)
        assertTrue(out.isEmpty())
    }

    @Test fun slowTypingIsKeysNotCode() {
        // PIN цифрами по одной: человек, не сканер.
        var t = 0L
        for (c in "1234") { wedge.key(WedgeKey.Text(c), t); ticks(t + 50, t + 190); t += 200 }
        assertTrue(out.isEmpty())
        assertEquals("1234", keys.joinToString(""))
    }

    @Test fun slowTypingThenEnterIsKeysAndEnterGoesToScreen() {
        var t = 0L
        for (c in "123456") { wedge.key(WedgeKey.Text(c), t); t += 100 }
        assertFalse(wedge.key(WedgeKey.Enter, t))
        assertTrue(out.isEmpty())
        assertEquals(listOf("123456"), keys)
    }

    @Test fun textChunkWithNewline() {
        wedge.text("4780000000017\n", 10)
        assertEquals("4780000000017", out.single().raw)
        assertEquals(WedgeEnd.ENTER, out.single().end)
    }

    @Test fun doubleScanGuard() {
        val g = DoubleScanGuard(300)
        assertTrue(g.accept("A", 1000))
        assertFalse(g.accept("A", 1299))
        assertTrue(g.accept("B", 1299))
        assertTrue(g.accept("B", 1700))
        assertTrue(g.accept("A", 1750))
    }
}
