package uz.signa.spike.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodeAccumulatorTest {
    @Test fun accumulatesUniqueAcrossFrames() {
        val a = CodeAccumulator(target = 4)
        val f1 = a.addFrame(listOf("A", "B"), 100)
        assertEquals(listOf("A", "B"), f1.newCodes)
        val f2 = a.addFrame(listOf("B", "C", "C"), 200)
        assertEquals(listOf("C"), f2.newCodes)
        assertEquals(false, f2.reachedNow)
        assertEquals(3, a.size)
        assertEquals(2, a.duplicates) // B повтор из прошлого кадра, C дважды в одном кадре
        val f3 = a.addFrame(listOf("D", "A"), 300)
        assertEquals(true, f3.reachedNow)
        assertEquals(300L, a.targetNs)
        val f4 = a.addFrame(listOf("E"), 400)
        assertEquals(false, f4.reachedNow) // цель достигается один раз
        assertEquals(100L, a.firstCodeNs)
        assertEquals(400L, a.lastNewNs)
        assertEquals(listOf("A", "B", "C", "D", "E"), a.codes)
        assertEquals(4, a.frames)
        val pf = a.perFrame.summary()!!
        assertEquals(3L, pf.max)
    }

    @Test fun emptyFramesAndNoTarget() {
        val a = CodeAccumulator(target = null)
        a.addFrame(emptyList(), 10)
        a.addFrame(listOf(""), 20)
        assertEquals(0, a.size)
        assertNull(a.firstCodeNs)
        assertEquals(false, a.reached)
        assertEquals(2, a.frames)
    }
}
