package uz.signa.spike.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uz.signa.spike.scan.Gs
import java.io.ByteArrayInputStream
import java.util.TimeZone
import java.util.zip.GZIPInputStream

class ReportUrlTest {
    private val url = "http://192.168.1.10/signa-rep/AbCdEf0123456789/up"

    @Test fun qrWithPipe() = assertEquals(url, ReportUrl.fromQr("SIGNA-REPORT|$url"))

    @Test fun qrTrimmedAndAimPrefix() {
        assertEquals(url, ReportUrl.fromQr("  SIGNA-REPORT|$url\r\n"))
        assertEquals(url, ReportUrl.fromQr("]Q1SIGNA-REPORT|$url"))
    }

    /** Путь аппаратного сканера (Gs.normalize) превращает «|» в GS — QR всё равно принимается. */
    @Test fun qrAfterScannerNormalize() = assertEquals(url, ReportUrl.fromQr(Gs.normalize("SIGNA-REPORT|$url")))

    @Test fun qrRejectsForeignAndBad() {
        assertNull(ReportUrl.fromQr(url))
        assertNull(ReportUrl.fromQr("SIGNA-REPORT"))
        assertNull(ReportUrl.fromQr("SIGNA-REPORT|"))
        assertNull(ReportUrl.fromQr("SIGNA-REPORTX$url"))
        assertNull(ReportUrl.fromQr("signa-report|$url"))
        assertNull(ReportUrl.fromQr("SIGNA-REPORT|ftp://h/x/up"))
        assertNull(ReportUrl.fromQr("0104780000000014215UrOCLrQsz8bj"))
    }

    @Test fun inputAcceptsQrTextOrPlainUrl() {
        assertEquals(url, ReportUrl.fromInput("SIGNA-REPORT|$url"))
        assertEquals(url, ReportUrl.fromInput(" $url "))
        assertNull(ReportUrl.fromInput("hello"))
    }

    @Test fun validation() {
        assertEquals("https://h.example:8443/a/b/up", ReportUrl.normalize("https://h.example:8443/a/b/up"))
        assertEquals("http://10.0.0.1/up", ReportUrl.normalize("http://10.0.0.1/up"))
        assertNull(ReportUrl.normalize("http://10.0.0.1/signa-rep/t/up/"))
        assertNull(ReportUrl.normalize("http://10.0.0.1/signa-rep/t/upload"))
        assertNull(ReportUrl.normalize("http://10.0.0.1/signa-rep/t/up?x=1"))
        assertNull(ReportUrl.normalize("http://10.0.0.1/signa-rep/t/up#f"))
        assertNull(ReportUrl.normalize("http://user:pw@10.0.0.1/t/up"))
        assertNull(ReportUrl.normalize("http:///t/up"))
        assertNull(ReportUrl.normalize("10.0.0.1/t/up"))
        assertNull(ReportUrl.normalize("http://10.0.0.1/t 1/up"))
        assertNull(ReportUrl.normalize("http://10.0.0.1/t\u001D1/up"))
        assertNull(ReportUrl.normalize("http://сервер/t/up"))
        assertNull(ReportUrl.normalize(""))
    }

    @Test fun maskHidesToken() {
        assertEquals("http://192.168.1.10/signa-rep/Ab…89/up", ReportUrl.masked(url))
        assertEquals("http://h:8080/signa-rep/***/up", ReportUrl.masked("http://h:8080/signa-rep/short/up"))
        assertEquals("192.168.1.10", ReportUrl.host(url))
        assertEquals("h:8080", ReportUrl.host("http://h:8080/x/up"))
        assertFalse(ReportUrl.masked(url).contains("AbCdEf0123456789"))
    }
}

class ReportHeadersTest {
    @Test fun headersPlain() {
        val h = ReportHeaders.build("DT40-a1b2c3", ReportKind.RESULTS, "0.4.0", gzip = false)
        assertEquals("text/plain; charset=utf-8", h["Content-Type"])
        assertNull(h["Content-Encoding"])
        assertEquals("DT40-a1b2c3", h[ReportHeaders.DEVICE])
        assertEquals("results", h[ReportHeaders.KIND])
        assertEquals("0.4.0", h[ReportHeaders.APP])
    }

    @Test fun headersGzip() = assertEquals("gzip", ReportHeaders.build("d", ReportKind.LOG, "0.4.0", gzip = true)["Content-Encoding"])

    @Test(expected = IllegalArgumentException::class)
    fun unknownKindRejected() {
        ReportHeaders.build("d", "other", "0.4.0", gzip = false)
    }

    @Test fun deviceIdAsciiShort() {
        assertEquals("SM-A515F-c3d4e5", ReportHeaders.deviceId("SM-A515F", "a1b2c3d4e5"))
        assertEquals("Galaxy_S24_Ultra-123456", ReportHeaders.deviceId("Galaxy S24 Ultra", "ff123456"))
        assertEquals("DT40", ReportHeaders.deviceId("DT40", null))
        assertEquals("unknown", ReportHeaders.deviceId("", ""))
        val long = ReportHeaders.deviceId("X".repeat(100), "abcdef")
        assertTrue(long.length <= 40)
        assertTrue(long.endsWith("-abcdef"))
        assertTrue(ReportHeaders.safe("Модель ТСД").all { it.code < 0x80 })
    }

    @Test fun headerBlock() {
        val f = DeviceFacts(
            manufacturer = "Urovo", brand = "UBX", model = "DT40", release = "9", sdk = 28, appVersion = "0.4.0",
            appCode = 4, debug = false, preset = "urovo", widthPx = 720, heightPx = 1280, dpi = 320, density = 2.0f,
            deviceId = "DT40-a1b2c3",
        )
        val b = ReportHeader.block(f, ReportKind.RESULTS, 0L, TimeZone.getTimeZone("GMT+05:00"))
        assertEquals(
            "--- Signa spike report ---\n" +
                "kind: results\n" +
                "time: 1970-01-01 05:00:00 +0500\n" +
                "device: Urovo / UBX / DT40 (id DT40-a1b2c3)\n" +
                "android: 9 (API 28)\n" +
                "app: 0.4.0 (4) release\n" +
                "scanner preset: urovo\n" +
                "screen: 720x1280 px, 320 dpi, density 2.0\n" +
                "---\n",
            b,
        )
        assertTrue(ReportHeader.block(f.copy(preset = null, debug = true), ReportKind.LOG, 0L).contains("scanner preset: -\n"))
    }
}

class ReportBodyTest {
    @Test fun gzipThreshold() {
        assertFalse(ReportBody.shouldGzip(0))
        assertFalse(ReportBody.shouldGzip(64 * 1024))
        assertTrue(ReportBody.shouldGzip(64 * 1024 + 1))
    }

    @Test fun smallBodyIsPlainUtf8() {
        val e = ReportBody.encode("Привет, oʻ ␝")
        assertFalse(e.gzip)
        assertEquals("Привет, oʻ ␝", String(e.bytes, Charsets.UTF_8))
    }

    /** Порог считается в байтах UTF-8, не в знаках: 40 000 кириллических знаков = 80 000 байт → gzip. */
    @Test fun thresholdInBytes() {
        val text = "ж".repeat(40_000)
        val e = ReportBody.encode(text)
        assertTrue(e.gzip)
        assertTrue(e.bytes.size < 80_000)
        assertEquals(text, GZIPInputStream(ByteArrayInputStream(e.bytes)).readBytes().toString(Charsets.UTF_8))
    }
}

class ReportReplyTest {
    @Test fun ok() {
        assertEquals(SendResult.Ok("20261221-140322-DT40-results.txt"), ReportReply.parse(200, "ok 20261221-140322-DT40-results.txt\n"))
        assertEquals(SendResult.Ok("?"), ReportReply.parse(200, "ok"))
    }

    @Test fun notOk() {
        assertEquals(SendResult.Http(404, "not found"), ReportReply.parse(404, "not found"))
        assertEquals(SendResult.Http(201, "ok x"), ReportReply.parse(201, "ok x"))
        // 200 со страницей портала Wi-Fi — не принято
        assertTrue(ReportReply.parse(200, "<html>login</html>") is SendResult.Http)
        assertTrue(ReportReply.parse(200, "okay") is SendResult.Http)
    }
}

class LogTailTest {
    @Test fun keepsLast() {
        assertEquals(listOf("3", "4", "5"), LogTail.tail((1..5).map { it.toString() }.asSequence(), 3))
        assertEquals(listOf("1", "2"), LogTail.tail(sequenceOf("1", "2"), 3000))
        assertEquals(emptyList<String>(), LogTail.tail(sequenceOf("1"), 0))
    }
}

class DevServerConfigTest {
    private val rep = "http://46.8.195.109/signa-rep/0f2f331a40a069f42f6d7305a6e2678a/up"
    private val dl = "http://46.8.195.109/signa/0123456789abcdef0123456789abcdef/"

    @Test fun newFormatWithPipe() = assertEquals(DevServerConfig(rep, dl), DevServerConfig.fromQr("SIGNA-DEV|$rep|$dl"))

    @Test fun newFormatWithGsAndMixed() {
        assertEquals(DevServerConfig(rep, dl), DevServerConfig.fromQr("SIGNA-DEV\u001D$rep\u001D$dl"))
        assertEquals(DevServerConfig(rep, dl), DevServerConfig.fromQr("SIGNA-DEV|$rep\u001D$dl"))
        assertEquals(DevServerConfig(rep, dl), DevServerConfig.fromQr("]Q1SIGNA-DEV|$rep|$dl\r\n"))
    }

    /** Путь аппаратного сканера: «|» → GS. */
    @Test fun newFormatAfterScannerNormalize() =
        assertEquals(DevServerConfig(rep, dl), DevServerConfig.fromQr(Gs.normalize("SIGNA-DEV|$rep|$dl")))

    @Test fun oldFormatReportOnly() {
        assertEquals(DevServerConfig(rep, null), DevServerConfig.fromQr("SIGNA-REPORT|$rep"))
        assertEquals(DevServerConfig(rep, null), DevServerConfig.fromQr(Gs.normalize("SIGNA-REPORT|$rep")))
    }

    @Test fun newFormatRejectsBad() {
        assertNull(DevServerConfig.fromQr("SIGNA-DEV|$rep"))
        assertNull(DevServerConfig.fromQr("SIGNA-DEV|$rep|"))
        assertNull(DevServerConfig.fromQr("SIGNA-DEV|$rep|$dl|x"))
        assertNull(DevServerConfig.fromQr("SIGNA-DEV|$dl|$rep")) // порядок важен
        assertNull(DevServerConfig.fromQr("SIGNA-DEV|$rep|${dl.dropLast(1)}")) // раздача без «/» на конце
        assertNull(DevServerConfig.fromQr("SIGNA-DEV|$rep|$dl?x=1"))
        assertNull(DevServerConfig.fromQr("SIGNA-DEV|$rep|ftp://h/x/"))
        assertNull(DevServerConfig.fromQr("SIGNA-DEVX|$rep|$dl"))
        assertNull(DevServerConfig.fromQr("signa-dev|$rep|$dl"))
        assertNull(DevServerConfig.fromQr("SIGNA-DEV"))
        assertNull(DevServerConfig.fromQr(rep))
    }

    @Test fun manualInput() {
        assertEquals(DevServerConfig(rep, dl), DevServerConfig.fromInput("SIGNA-DEV|$rep|$dl"))
        assertEquals(DevServerConfig(rep, null), DevServerConfig.fromInput(" $rep "))
        assertEquals(DevServerConfig(null, dl), DevServerConfig.fromInput(dl))
        assertNull(DevServerConfig.fromInput("hello"))
    }
}
