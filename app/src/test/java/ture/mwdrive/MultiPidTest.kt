package ture.mwdrive

import ture.mwdrive.obd.ObdClient
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull

class MultiPidTest {
    private val cr = "\r"

    @Test fun parsesMultiPidResponses() {
        val m = ObdClient.parseMulti(listOf("00A", "0: 41 0D 3C 0C 1A", "1: F8 11 4D 00 00 00", "").joinToString(cr))!!
        assertContentEquals(intArrayOf(0x3C), m[0x0D])
        assertContentEquals(intArrayOf(0x1A, 0xF8), m[0x0C])
        assertContentEquals(intArrayOf(0x4D), m[0x11])
        assertNull(ObdClient.parseMulti("NO DATA$cr"))
        assertContentEquals(intArrayOf(0x20), ObdClient.parseMulti("SEARCHING...${cr}410D200C0FA0$cr")!![0x0D])
    }
}
