package uz.signa.spike

import org.junit.Assert.assertEquals
import org.junit.Test

class CrashLogTest {
    @Test fun printableRunsFromTombstoneBytes() {
        val bytes = byteArrayOf(0x0A, 0x05) + "libbarhopper_v3.so".toByteArray() + byteArrayOf(0, 1, 2) +
            "abc".toByteArray() + byteArrayOf(0x12) + "Java_zxingcpp_BarcodeReader".toByteArray()
        assertEquals("libbarhopper_v3.so\nJava_zxingcpp_BarcodeReader\n", CrashLog.printable(bytes))
    }
}
