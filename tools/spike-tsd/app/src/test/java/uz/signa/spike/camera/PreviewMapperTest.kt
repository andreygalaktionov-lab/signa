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

    @Test fun unrotateIsInverseOfRotate() {
        for (rot in intArrayOf(0, 90, 180, 270)) {
            val up = PreviewMapper.rotatePoint(123f, 456f, 1920, 1080, rot)
            assertArrayEquals("rot=$rot", floatArrayOf(123f, 456f), PreviewMapper.unrotatePoint(up[0], up[1], 1920, 1080, rot), eps)
        }
        val r = floatArrayOf(100f, 200f, 700f, 900f)
        for (rot in intArrayOf(0, 90, 180, 270)) {
            val up = PreviewMapper.rotateRect(r, 1920, 1080, rot)
            assertArrayEquals("rot=$rot", r, PreviewMapper.unrotateRect(up, 1920, 1080, rot), eps)
        }
    }

    @Test fun inverseTransform() {
        val t = PreviewMapper.Transform(floatArrayOf(0f, 120f, 1080f, 1800f), 540f, 840f)
        assertEquals(540f, t.invX(270f), eps)
        assertEquals(960f, t.invY(420f), eps)
        assertEquals(100f, t.invX(t.x(100f)), eps)
    }

    @Test fun viewRoiToBufferPortrait() {
        // Буфер 1920×1080, поворот 90, ViewPort обрезал x 120..1800 (видимо 1080×1680 в прямом кадре).
        // Вид 540×840 (масштаб 0.5). Окно в центре вида: 54..486 × 204..636 (432×432 px вида = 864×864 кадра).
        val roi = PreviewMapper.viewRoiToBuffer(
            floatArrayOf(54f, 204f, 486f, 636f), 540f, 840f, floatArrayOf(120f, 0f, 1800f, 1080f), 1920, 1080, 90,
        )
        // Прямые: x 108..972, y 528..1392 → буфер: x = yu, y = 1080 - xu.
        assertArrayEquals(intArrayOf(528, 108, 1392, 972), roi)
    }

    @Test fun viewRoiToBufferClampsAndEven() {
        // Окно шире вида — обрезается по кадру; края чётные.
        val roi = PreviewMapper.viewRoiToBuffer(
            floatArrayOf(-50f, 1.3f, 600f, 839.7f), 540f, 840f, floatArrayOf(120f, 0f, 1800f, 1080f), 1920, 1080, 90,
        )
        assertEquals(0, roi[1])
        assertEquals(1080, roi[3])
        for (v in roi) assertEquals(0, v % 2)
        assertEquals(true, roi[0] >= 120 - 2 && roi[2] <= 1800 + 2)
    }

    @Test fun viewRoiToBufferNoRotation() {
        // Камера без поворота (ТСД в альбомной ориентации): буфер 1280×720 целиком на виде 640×360.
        val roi = PreviewMapper.viewRoiToBuffer(
            floatArrayOf(160f, 90f, 480f, 270f), 640f, 360f, floatArrayOf(0f, 0f, 1280f, 720f), 1280, 720, 0,
        )
        assertArrayEquals(intArrayOf(320, 180, 960, 540), roi)
    }
}
