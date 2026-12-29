package uz.signa.tsd.codes

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uz.signa.tsd.codes.BarcodeValidator.Reasons
import uz.signa.tsd.scan.Gs

/**
 * Те же случаи и тот же корпус VTcloud, что у службы (service/tests/Signa.Tests/BarcodeValidatorTests.cs):
 * фильтр на ТСД обязан давать тот же итог, что на службе.
 */
class BarcodeValidatorTest {
    private val gs = '\u001D'

    // Реальные коды ASL Belgisi с замера пробника 0.3.0 (ML Kit отдаёт ведущий GS, zxing-cpp — флаг gs1 без него).
    private val mlKit = "\u001D010478000000001421lNLHLmvLVwnev\u001D919jBD\u001D92tytoWeKtgatfShSIgYwLIpDKsCxn7c9v9QRocZ8TwbHE"
    private val zxing = "010478000000001421yBNQButEaG3jM\u001D9107G3\u001D92d1cYEpSNWZ=1j3MsLBlN2WoKHHOyoHNX2zcUk4ZYLt0r"

    @Test fun markingCodeFromMlKitWithLeadingGs() {
        val r = BarcodeValidator.check(mlKit, Symbology.DataMatrix)
        assertTrue(r.ok)
        assertEquals(CodeKind.Marking, r.kind)
        assertEquals("04780000000014", r.gtin)
        assertEquals("4780000000014", r.value)
        assertEquals("lNLHLmvLVwnev", r.serial)
        assertEquals(mlKit.substring(1), r.markingCode)
    }

    @Test fun markingCodeFromZxingWithGs1FlagAndWithoutLeadingGs() {
        val r = BarcodeValidator.check(zxing, Symbology.DataMatrix, gs1Flag = true)
        assertTrue(r.ok)
        assertEquals("04780000000014" to "yBNQButEaG3jM", r.gtin to r.serial)
        assertEquals(zxing, r.markingCode)
        assertEquals(r, BarcodeValidator.check(zxing))
        assertEquals(BarcodeValidator.check("\u001D" + zxing, Symbology.DataMatrix).markingCode, r.markingCode)
        assertEquals(BarcodeValidator.check("]d2$zxing").markingCode, r.markingCode)
    }

    @Test fun acceptedCodes() {
        val cases = listOf(
            Triple("4780000005019", "ean13", "4780000005019"),
            Triple("4601234567893", "ean13", "4601234567893"),
            Triple("46012340", "ean8", "46012340"),
            Triple("036000291452", "upca", "0036000291452"),
            Triple("04252614", "upce", "04252614"),
            Triple("14601234567890", "gtin14", "14601234567890"),
            Triple("04601234567893", "gtin14", "4601234567893"),
            Triple("0104601234567893", "gs1", "4601234567893"),
            Triple("]C1010460123456789310LOT42", "gs1", "4601234567893"),
            Triple("(01)04601234567893(3102)000750", "gs1", "4601234567893"),
            Triple("ART-0042", "internal", "ART-0042"),
            Triple("9912345", "internal", "9912345"),
        )
        for ((raw, type, value) in cases) {
            val r = BarcodeValidator.check(raw)
            assertTrue("$raw: ${r.reason}", r.ok)
            assertEquals(raw, type to value, r.type to r.value)
        }
    }

    @Test fun rejectedCodes() {
        val cases = listOf(
            "" to Reasons.EMPTY,
            "   " to Reasons.EMPTY,
            "\u001D" to Reasons.EMPTY,
            "https://bahor.uz/promo" to Reasons.URL,
            "www.bahor.uz" to Reasons.URL,
            "t.me/bahor_uz" to Reasons.URL,
            "info@bahor.uz" to Reasons.URL,
            "Сок яблочный" to Reasons.TEXT,
            "ABC-123 !" to Reasons.TEXT,
            "КОД1234" to Reasons.TEXT,
            "4601234567890" to Reasons.CHECK_DIGIT,
            "46012341" to Reasons.CHECK_DIGIT,
            "036000291453" to Reasons.CHECK_DIGIT,
            "0104601234567890215ABC" to Reasons.CHECK_DIGIT,
            "00046087650000000028" to Reasons.SSCC,
            "]C100046087650000000028" to Reasons.SSCC,
            "A12" to Reasons.LENGTH,
            "ABC" to Reasons.TEXT,
            "A123456789012345678901234567890123456789012345678" to Reasons.LENGTH,
        )
        for ((raw, reason) in cases) {
            val r = BarcodeValidator.check(raw)
            assertFalse(raw, r.ok)
            assertEquals(raw, reason, r.reason)
        }
    }

    @Test fun qrIsRejectedByDefaultEvenWithProductContentAndAllowedExplicitly() {
        assertEquals(Reasons.QR, BarcodeValidator.check("4780000005019", Symbology.Qr).reason)
        assertEquals(Reasons.QR, BarcodeValidator.check("]Q1https://x.uz").reason)
        assertTrue(BarcodeValidator.check("LABEL-0001", Symbology.Qr, rules = BarcodeRules(allowQr = true)).ok)
        assertEquals(Reasons.URL, BarcodeValidator.check("https://x.uz", Symbology.Qr, rules = BarcodeRules(allowQr = true)).reason)
    }

    @Test fun datamatrixWithoutGs1IsRejectedAndSymbologyRulesApply() {
        assertEquals(Reasons.TEXT, BarcodeValidator.check("PROMO").reason)
        assertEquals(Reasons.TEXT, BarcodeValidator.check("HELLO_WORLD", Symbology.Code128).reason)
        assertEquals(Reasons.NOT_GS1, BarcodeValidator.check("SOME-LABEL-123", Symbology.DataMatrix).reason)
        assertEquals(Reasons.NOT_GS1, BarcodeValidator.check("\u001D9912345", Symbology.DataMatrix).reason)
        assertEquals(Reasons.LENGTH, BarcodeValidator.check("478000000501", Symbology.Ean13).reason)
        assertEquals(Reasons.TYPE_NOT_ALLOWED, BarcodeValidator.check("ABC12345", Symbology.Other).reason)
        val c128 = BarcodeValidator.check("4601234567890", Symbology.Code128)
        assertTrue(c128.ok)
        assertEquals(CodeKind.Internal, c128.kind)
    }

    @Test fun storeInternalEanIsAcceptedWithWarning() {
        val r = BarcodeValidator.check("2212345012343")
        assertTrue(r.ok)
        assertEquals(Reasons.INTERNAL_STORE, r.warning)
        assertNull(BarcodeValidator.check("4780000005019").warning)
    }

    @Test fun gtinCanonicalFormMatchesEanAndMarking() {
        assertEquals("4780000005019", Gs1.canonical("04780000005019"))
        assertEquals("46012340", Gs1.canonical("00000046012340"))
        assertEquals("14601234567890", Gs1.canonical("14601234567890"))
        assertEquals("0036000291452", Gs1.canonical("036000291452"))
        assertEquals("042100005264", Gs1.expandUpcE("04252614"))
    }

    @Test fun validationIsFast() {
        val start = System.nanoTime()
        for (i in 0 until 100_000) {
            BarcodeValidator.check(mlKit, Symbology.DataMatrix)
            BarcodeValidator.check("4780000005019")
        }
        val ms = (System.nanoTime() - start) / 1_000_000
        // Бюджет фильтра на ТСД — < 1 мс на код; здесь 200 000 проверок.
        assertTrue("$ms ms", ms < 4000)
    }

    /** Путь ТСД: нормализация слоя ввода (AIM, заменители GS, ведущий GS/FNC1, восстановление GS) → фильтр. */
    private fun device(raw: String): Pair<String, CodeCheck> {
        val n = Gs.normalize(raw)
        var sym = Symbology.Unknown
        var g1 = n.gs1
        n.aim?.let { val r = BarcodeValidator.fromAim(it[0], it[1], sym, g1); sym = r.first; g1 = r.second }
        return n.text to BarcodeValidator.check(n.text, sym, g1)
    }

    private fun assertSame(label: String, expected: CodeCheck, actual: CodeCheck) {
        assertEquals(label, expected.ok, actual.ok)
        assertEquals(label, expected.reason, actual.reason)
        assertEquals(label, expected.type, actual.type)
        assertEquals(label, expected.value, actual.value)
        assertEquals(label, expected.gtin, actual.gtin)
        assertEquals(label, expected.serial, actual.serial)
        assertEquals(label, expected.markingCode, actual.markingCode)
    }

    private fun parityRaws() = corpus().map { it.first } + listOf(
        mlKit, zxing, "]d2$zxing", "]C1010460123456789310LOT42", "]E04780000005019", "è0104601234567893",
        "0104601234567893<GS>10LOT", "0104601234567893~10LOT", "AB~12|34", "(01)04601234567893(3102)000750", "  4780000005019\r\n",
        "\u001D4780000005019", "SG00000001",
    )

    /**
     * Служба проверяет то, что прислал ТСД (raw события = код после нормализации). Итог обязан совпасть с решением
     * ТСД — иначе ТСД и служба разойдутся (кроме отклонённого QR: по символике, такие события на службу не уходят).
     */
    @Test fun serviceCheckOfDeviceRawEqualsDeviceDecision() {
        for (raw in parityRaws()) {
            val (sent, dev) = device(raw)
            if (dev.reason == Reasons.QR) continue
            assertSame(raw, BarcodeValidator.check(sent), dev)
        }
    }

    /**
     * Нормализация ТСД не меняет итог проверки сырой строки, кроме одного сознательного отличия: восстановления GS в
     * коде маркировки без разделителей (Gs.restore) — серийный номер 13 знаков вместо «всё до конца строки».
     */
    @Test fun deviceNormalizationEqualsRawCheckExceptGsRestoration() {
        var restored = 0
        for (raw in parityRaws()) {
            val (sent, dev) = device(raw)
            if (Gs.normalize(raw, restoreGs = false).text != sent) {
                restored++
                assertEquals(raw, 13, dev.serial!!.length)
                continue
            }
            assertSame(raw, BarcodeValidator.check(raw), dev)
        }
        assertTrue("corpus has a GS-lost marking code", restored >= 1)
    }

    // ------------------------------------------------------------------ корпус VTcloud

    /** Где правила Signa сознательно расходятся с разбором VTcloud (как в тесте службы). */
    private val signaDiffers = mapOf(
        "9912345" to "internal", "123456789" to "internal", "4601234567893X" to "internal",
        "00123" to "internal", "{SSCC1}" to "internal", "046087650000000028" to "internal", "00ABCDEFGHIJKLMNOPQR" to "internal",
    )

    /** (сырая строка после подстановок, исходная запись, ожидание). */
    private fun corpus(): List<Pair<String, Pair<String, JSONObject>>> {
        val text = javaClass.classLoader!!.getResourceAsStream("vtcloud-parse-codes.json")!!.readBytes().toString(Charsets.UTF_8)
        val cases = JSONObject(text).getJSONArray("cases")
        return (0 until cases.length()).map { i ->
            val c = cases.getJSONObject(i)
            val raw = c.getString("raw")
            expand(raw) to (raw to c.getJSONObject("expect"))
        }
    }

    @Test fun vtcloudParseCorpus() {
        var n = 0
        for ((expanded, src) in corpus()) {
            val (raw, e) = src
            val type = e.getString("type")
            val r = BarcodeValidator.check(expanded)
            n++
            val signaType = signaDiffers[raw]
            if (signaType != null) {
                assertTrue("$raw: ${r.reason} ${r.type}", r.ok && r.type == signaType)
                continue
            }
            when (type) {
                "km" -> {
                    val gtin = e.getString("gtin")
                    if (Gs1.checkDigitOk(gtin)) {
                        assertTrue("$raw: ${r.reason}", r.ok)
                        assertEquals(CodeKind.Marking, r.kind)
                        assertEquals(gtin, r.gtin)
                        assertEquals(e.getString("serial"), r.serial)
                    } else {
                        assertEquals(raw, Reasons.CHECK_DIGIT, r.reason)
                    }
                }
                "ean", "upc", "itf", "weight" -> {
                    assertTrue("$raw: ${r.reason}", r.ok)
                    assertEquals(raw, Gs1.canonical(e.getString("barcode").padStart(8, '0')), Gs1.canonical(r.value!!))
                }
                else -> assertFalse("$raw should be rejected, got ${r.type} ${r.value}", r.ok)
            }
        }
        assertTrue("corpus has $n cases", n >= 50)
    }

    /** Подстановки корпуса — как в тесте службы (VTcloud backend/tests/test_scenarios.py). */
    private fun expand(raw: String): String = Regex("\\{([^}]+)\\}").replace(raw) { m ->
        val t = m.groupValues[1]
        when {
            t == "GS" -> gs.toString()
            t.startsWith("SSCC") -> sscc(t.substring(4).toInt())
            t[0] == 'S' -> {
                var s = sscc(t.substring(1).trimEnd('x').toInt())
                if (t.endsWith('x')) s = s.substring(0, 17) + (if (s[17] != '0') "0" else "1")
                "00$s"
            }
            else -> {
                val parts = t.split(':', limit = 3)
                if (t[0] == 'K') "01${parts[1]}21${parts[2]}${gs}91ABCD${gs}92${"Z".repeat(44)}" else "01${parts[1]}21${parts[2]}"
            }
        }
    }

    private fun sscc(n: Int): String {
        val body = "0" + "4608765" + String.format("%09d", n)
        for (c in 0..9) if (Gs1.checkDigitOk(body + c)) return body + c
        error("no check digit")
    }
}
