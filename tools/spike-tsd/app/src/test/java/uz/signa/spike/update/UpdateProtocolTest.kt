package uz.signa.spike.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VersionJsonTest {
    private val base = "http://10.0.0.1/signa/0f2f331a40a069f42f6d7305a6e2678a/"
    private val sha = "a".repeat(32) + "B".repeat(32)
    private val ok = """{"versionCode":5,"versionName":"0.5.0","apk":"signa-20261221-0700.apk","sha256":"$sha",""" +
        """"size":14367298,"label":"Пробник 0.5.0 (обновление)"}"""

    @Test fun parsesExample() {
        val i = VersionJson.parse(ok, base)
        assertEquals(5L, i.versionCode)
        assertEquals("0.5.0", i.versionName)
        assertEquals("signa-20261221-0700.apk", i.apk)
        assertEquals(sha.lowercase(), i.sha256)
        assertEquals(14367298L, i.size)
        assertEquals("Пробник 0.5.0 (обновление)", i.label)
        assertEquals(base + "signa-20261221-0700.apk", i.apkUrl)
    }

    @Test fun labelOptionalExtraFieldsIgnoredWhitespaceAndBom() {
        val t = "﻿ {\n \"apk\" : \"a.apk\", \"x\": [1, 2.5, {\"y\": null}], \"versionCode\": 12,\n" +
            " \"versionName\": \"1.2\", \"sha256\": \"${"0".repeat(64)}\", \"size\": 1, \"ok\": true }\n"
        val i = VersionJson.parse(t, base)
        assertEquals(12L, i.versionCode)
        assertEquals("", i.label)
    }

    @Test fun unicodeEscapesInLabel() {
        val t = ok.replace("Пробник", "\\u041f\\u0440\\u043e\\u0431\\u043d\\u0438\\u043a \\\"q\\\"")
        assertEquals("Пробник \"q\" 0.5.0 (обновление)", VersionJson.parse(t, base).label)
    }

    private fun bad(t: String) {
        try {
            VersionJson.parse(t, base)
            fail("accepted: $t")
        } catch (e: BadVersionJson) { /* ok */ }
    }

    @Test fun rejectsBrokenJson() {
        bad("")
        bad("<html>portal</html>")
        bad("[1,2]")
        bad(ok.dropLast(1))
        bad("$ok x")
        bad(ok.replace(":5,", ":5,,"))
    }

    @Test fun rejectsBadFields() {
        bad(ok.replace("\"versionCode\":5", "\"versionCode\":\"5\""))
        bad(ok.replace("\"versionCode\":5", "\"versionCode\":5.5"))
        bad(ok.replace("\"versionCode\":5", "\"versionCode\":0"))
        bad(ok.replace("\"versionCode\":5,", ""))
        bad(ok.replace("\"0.5.0\"", "\"  \""))
        bad(ok.replace("signa-20261221-0700.apk", "../evil.apk"))
        bad(ok.replace("signa-20261221-0700.apk", "sub/x.apk"))
        bad(ok.replace("signa-20261221-0700.apk", "http://evil/x.apk"))
        bad(ok.replace("signa-20261221-0700.apk", "x.apk?y=1"))
        bad(ok.replace("signa-20261221-0700.apk", "x.zip"))
        bad(ok.replace("signa-20261221-0700.apk", ".apk"))
        bad(ok.replace(sha, sha.drop(1)))
        bad(ok.replace(sha, "g" + sha.drop(1)))
        bad(ok.replace("14367298", "0"))
        bad(ok.replace("14367298", "-1"))
        bad(ok.replace("14367298", "999999999999"))
    }
}

class UpdateUrlsTest {
    private val base = "http://46.8.195.109/signa/0f2f331a40a069f42f6d7305a6e2678a/"

    @Test fun validBases() {
        assertEquals(base, UpdateUrls.normalizeBase(" $base "))
        assertEquals("https://h.example:8443/x/", UpdateUrls.normalizeBase("https://h.example:8443/x/"))
        assertEquals("http://10.0.0.1/", UpdateUrls.normalizeBase("http://10.0.0.1/"))
    }

    @Test fun invalidBases() {
        assertNull(UpdateUrls.normalizeBase(base.dropLast(1)))
        assertNull(UpdateUrls.normalizeBase("http://10.0.0.1"))
        assertNull(UpdateUrls.normalizeBase("ftp://10.0.0.1/x/"))
        assertNull(UpdateUrls.normalizeBase("http://10.0.0.1/x/?a=1"))
        assertNull(UpdateUrls.normalizeBase("http://10.0.0.1/x/#f"))
        assertNull(UpdateUrls.normalizeBase("http://u:p@10.0.0.1/x/"))
        assertNull(UpdateUrls.normalizeBase("http:///x/"))
        assertNull(UpdateUrls.normalizeBase("10.0.0.1/x/"))
        assertNull(UpdateUrls.normalizeBase("http://сервер/x/"))
        assertNull(UpdateUrls.normalizeBase("http://10.0.0.1/a b/"))
        assertNull(UpdateUrls.normalizeBase(""))
    }

    @Test fun versionUrlAndMask() {
        assertEquals(base + "version.json", UpdateUrls.versionUrl(base))
        assertEquals("http://46.8.195.109/signa/0f…8a/", UpdateUrls.masked(base))
        assertEquals("http://h:8080/signa/***/", UpdateUrls.masked("http://h:8080/signa/short/"))
    }
}

class VersionsTest {
    @Test fun newerOnlyIfGreater() {
        assertTrue(Versions.isNewer(5, 4))
        assertFalse(Versions.isNewer(5, 5))
        assertFalse(Versions.isNewer(4, 5))
        assertTrue(Versions.isNewer(10, 9)) // числа, не строки: 10 > 9
    }

    @Test fun backgroundThrottle() {
        val ten = 10 * 60_000L
        assertTrue(Versions.isDue(0, 1_000_000, ten))
        assertFalse(Versions.isDue(1_000_000, 1_000_000 + ten - 1, ten))
        assertTrue(Versions.isDue(1_000_000, 1_000_000 + ten, ten))
        assertTrue(Versions.isDue(1_000_000, 500_000, ten)) // часы назад
    }
}

class Sha256Test {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun knownVectors() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", Sha256.hex("".byteInputStream()))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Sha256.hex("abc".byteInputStream()))
    }

    @Test fun verifyFile() {
        val f = tmp.newFile("x.apk").apply { writeText("abc") }
        val sha = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertEquals(Sha256.Check.OK, Sha256.verify(f, 3, sha))
        assertEquals(Sha256.Check.OK, Sha256.verify(f, 3, sha.uppercase()))
        assertEquals(Sha256.Check.SIZE_MISMATCH, Sha256.verify(f, 4, sha))
        assertEquals(Sha256.Check.SHA_MISMATCH, Sha256.verify(f, 3, "0".repeat(64)))
        assertEquals(Sha256.Check.SIZE_MISMATCH, Sha256.verify(tmp.root.resolve("none.apk"), 3, sha))
    }

    @Test fun largeFileMultipleBuffers() {
        val f = tmp.newFile("big.bin")
        val bytes = ByteArray(200_000) { (it % 251).toByte() }
        f.writeBytes(bytes)
        val expect = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals(expect, Sha256.hex(f))
        assertEquals(Sha256.Check.OK, Sha256.verify(f, 200_000, expect))
    }
}
