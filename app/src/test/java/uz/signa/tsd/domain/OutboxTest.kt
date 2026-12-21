package uz.signa.tsd.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/** Исходящая очередь: номер устройства монотонный, uuid уникален, время — UTC независимо от пояса устройства. */
class OutboxTest {
    @Test fun seqIsMonotonicAndContinuesAfterRestart() {
        val a = SeqAllocator(0)
        val got = (1..1000).map { a.next() }
        assertEquals((1L..1000L).toList(), got)
        // Перезапуск: старт — максимум из базы.
        val b = SeqAllocator(a.current)
        assertEquals(1001L, b.next())
    }

    @Test fun failedTransactionRollsBackSeqWithoutGapsOrRepeats() {
        val a = SeqAllocator(41)
        val mark = a.mark()
        a.next(); a.next()
        a.rollbackTo(mark)
        assertEquals(42L, a.next())
    }

    @Test(expected = IllegalArgumentException::class)
    fun rollbackForwardIsRejected() {
        val a = SeqAllocator(5)
        a.rollbackTo(6)
    }

    @Test fun uuidsAreUniqueV4() {
        val ids = (1..20_000).map { Ids.uuid() }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.all { Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}").matches(it) })
    }

    @Test fun timeIsUtcRegardlessOfDeviceTimezone() {
        val saved = TimeZone.getDefault()
        try {
            for (tz in listOf("Asia/Tashkent", "America/Los_Angeles", "Pacific/Kiritimati", "UTC")) {
                TimeZone.setDefault(TimeZone.getTimeZone(tz))
                assertEquals("2026-12-21T09:15:02.120Z", Utc.iso(1_797_844_502_120L))
                assertEquals("1970-01-01T00:00:00.000Z", Utc.iso(0))
            }
        } finally {
            TimeZone.setDefault(saved)
        }
    }
}
