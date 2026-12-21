package uz.signa.spike.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PreviewMapperTest {
    private val eps = 0.01f

    @Test fun rotatePoint() {
        // Буфер 1920×1080, поворот 90 по часовой: левый верхний угол уходит в правый верхний.
        assertArrayEquals(floatArrayOf(1080f, 0f), PreviewMapper.rotatePoint(0f, 0f, 1920, 1080, 90), eps)
        assertArrayEquals(floatArrayOf(1080f - 100f, 10f), PreviewMapper.rotatePoint(10f, 100f, 1920, 1080, 90), eps)
        assertArrayEquals(floatArrayOf(1910f, 980f), PreviewMapper.rotatePoint(10f, 100f, 1920, 1080, 180), eps)
        assertArrayEquals(floatArrayOf(100f, 1910f), PreviewMapper.rotatePoint(10f, 100f, 1920, 1080, 270), eps)
        assertArrayEquals(floatArrayOf(10f, 100f), PreviewMapper.rotatePoint(10f, 100f, 1920, 1080, 0), eps)
    }

    @Test fun uprightSize() {
        assertArrayEquals(intArrayOf(1080, 1920), PreviewMapper.uprightSize(1920, 1080, 90))
        assertArrayEquals(intArrayOf(1920, 1080), PreviewMapper.uprightSize(1920, 1080, 180))
    }

    @Test fun rotateCropRect() {
        // ViewPort обрезал буфер по ширине: видимо x 120..1800 из 1920. После поворота на 90 это y 120..1800.
        val r = PreviewMapper.rotateRect(floatArrayOf(120f, 0f, 1800f, 1080f), 1920, 1080, 90)
        assertArrayEquals(floatArrayOf(0f, 120f, 1080f, 1800f), r, eps)
    }

    @Test fun fillCenterTransform() {
        // Видимая область 1080×1680 (прямые координаты, сдвиг 120 по y) на экране 540×840: масштаб 0.5.
        val t = PreviewMapper.Transform(floatArrayOf(0f, 120f, 1080f, 1800f), 540f, 840f)
        assertEquals(0.5f, t.scale, eps)
        assertEquals(0f, t.x(0f), eps)
        assertEquals(0f, t.y(120f), eps)
        assertEquals(540f, t.x(1080f), eps)
        assertEquals(840f, t.y(1800f), eps)
        assertArrayEquals(floatArrayOf(270f, 420f), t.map(floatArrayOf(540f, 960f)), eps)
    }

    @Test fun fillCenterCropsLongerSide() {
        // Кадр 1000×1000 на виде 500×1000: масштаб 1 (по высоте), по ширине обрезано по 250 с каждой стороны.
        val t = PreviewMapper.Transform(floatArrayOf(0f, 0f, 1000f, 1000f), 500f, 1000f)
        assertEquals(1f, t.scale, eps)
        assertEquals(-250f, t.x(0f), eps)
        assertEquals(250f, t.x(500f), eps)
    }
}
