package com.tunastream.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The controller TunaHome hands Android: every button, the d-pad, sticks and triggers land where they should. */
class XboxReportTest {
    /** An Xbox 360 input report: type 0, 20 bytes. */
    private fun xbox(b2: Int = 0, b3: Int = 0, lt: Int = 0, rt: Int = 0, lx: Int = 0, ly: Int = 0, rx: Int = 0, ry: Int = 0): ByteArray {
        val r = ByteArray(20)
        r[0] = 0; r[1] = 0x14
        r[2] = b2.toByte(); r[3] = b3.toByte(); r[4] = lt.toByte(); r[5] = rt.toByte()
        fun put(i: Int, v: Int) { r[i] = v.toByte(); r[i + 1] = (v shr 8).toByte() }
        put(6, lx); put(8, ly); put(10, rx); put(12, ry)
        return r
    }

    private fun buttons(out: ByteArray) = (out[0].toInt() and 0xff) or ((out[1].toInt() and 0xff) shl 8)
    private fun hat(out: ByteArray) = out[2].toInt() and 0xff
    private fun short(out: ByteArray, i: Int) = (out[i].toInt() and 0xff) or (out[i + 1].toInt() shl 8)

    @Test fun nothingPressed() {
        val out = XboxReport.hidReport(xbox())
        assertEquals(13, out.size)
        assertEquals(0, buttons(out))
        assertEquals(8, hat(out))
    }

    @Test fun everyButtonHasItsOwnPlace() {
        // Xbox report byte, bit -> gamepad button number (1-based), as Android's Xbox 360 layout names them
        val expected = listOf(
            Triple(3, 0x10, 1),   // A
            Triple(3, 0x20, 2),   // B
            Triple(3, 0x40, 4),   // X
            Triple(3, 0x80, 5),   // Y
            Triple(3, 0x01, 7),   // LB
            Triple(3, 0x02, 8),   // RB
            Triple(2, 0x20, 11),  // Back
            Triple(2, 0x10, 12),  // Start
            Triple(3, 0x04, 13),  // Xbox button
            Triple(2, 0x40, 14),  // left stick
            Triple(2, 0x80, 15),  // right stick
        )
        for ((byte, bit, button) in expected) {
            val out = XboxReport.hidReport(if (byte == 2) xbox(b2 = bit) else xbox(b3 = bit))
            assertEquals("bit 0x${bit.toString(16)} of byte $byte", 1 shl (button - 1), buttons(out))
            assertEquals("no d-pad from a button", 8, hat(out))
        }
    }

    @Test fun dpadEightWays() {
        val ways = mapOf(0x01 to 0, 0x09 to 1, 0x08 to 2, 0x0A to 3, 0x02 to 4, 0x06 to 5, 0x04 to 6, 0x05 to 7)
        for ((bits, h) in ways) assertEquals("d-pad 0x${bits.toString(16)}", h, hat(XboxReport.hidReport(xbox(b2 = bits))))
    }

    @Test fun sticksDownIsPositive() {
        // Xbox counts up as positive; Android counts down as positive
        val up = XboxReport.hidReport(xbox(ly = 32767, ry = 32767))
        assertEquals(-32768, short(up, 5))
        assertEquals(-32768, short(up, 9))
        val down = XboxReport.hidReport(xbox(ly = -32768, ry = -32768))
        assertEquals(32767, short(down, 5))
        assertEquals(32767, short(down, 9))
        val right = XboxReport.hidReport(xbox(lx = 32767, rx = -32768))
        assertEquals(32767, short(right, 3))
        assertEquals(-32768, short(right, 7))
    }

    @Test fun triggersPassThrough() {
        val out = XboxReport.hidReport(xbox(lt = 0xff, rt = 0x80))
        assertEquals(0xff, out[11].toInt() and 0xff)
        assertEquals(0x80, out[12].toInt() and 0xff)
    }

    @Test fun descriptorDescribesThirteenBytes() {
        var i = 0
        var size = 0
        var count = 0
        var bits = 0
        val d = XboxReport.DESCRIPTOR
        while (i < d.size) {
            val b = d[i]
            val n = when (b and 3) { 3 -> 4; else -> b and 3 }
            var v = 0
            for (k in 0 until n) v = v or (d[i + 1 + k] shl (8 * k))
            when (b and 0xfc) {
                0x74 -> size = v
                0x94 -> count = v
                0x80 -> bits += size * count
            }
            i += 1 + n
        }
        assertEquals(13 * 8, bits)
    }

    @Test fun messagesForTheHidTool() {
        val register = XboxReport.registerJson()
        assertTrue(register.contains("\"vid\":\"0x045e\",\"pid\":\"0x028e\""))
        assertEquals(XboxReport.DESCRIPTOR.size, Regex("\"0x[0-9a-f]{2}\"").findAll(register.substringAfter("descriptor")).count())
        val report = XboxReport.reportJson(XboxReport.hidReport(xbox(b3 = 0x10)))
        assertEquals("{\"id\":\"1\",\"command\":\"report\",\"report\":[\"0x01\",\"0x00\",\"0x08\",\"0x00\",\"0x00\",\"0xff\",\"0xff\",\"0x00\",\"0x00\",\"0xff\",\"0xff\",\"0x00\",\"0x00\"]}", report)
    }

    @Test fun eachPlayerHasItsOwnController() {
        assertEquals("Xbox 360 Controller (TunaHome)", XboxReport.nameFor(0))
        assertEquals("Xbox 360 Controller (TunaHome 2)", XboxReport.nameFor(1))
        assertEquals("Xbox 360 Controller (TunaHome 4)", XboxReport.nameFor(3))
        for (slot in 0 until 4) assertTrue(XboxReport.isOurs(XboxReport.nameFor(slot)))
        assertTrue(!XboxReport.isOurs("Xbox 360 Controller"))
        assertTrue(XboxReport.registerJson(XboxReport.nameFor(1)).contains("\"name\":\"Xbox 360 Controller (TunaHome 2)\""))
    }

    private fun ebd(hat: Int = 0x08, lx: Int = 0x7f, ly: Int = 0x7f, rx: Int = 0x7f, ry: Int = 0x7f,
                    rt: Int = 0, lt: Int = 0, b8: Int = 0, b9: Int = 0, id: Int = 0x03): ByteArray =
        byteArrayOf(id.toByte(), hat.toByte(), lx.toByte(), ly.toByte(), rx.toByte(), ry.toByte(),
            rt.toByte(), lt.toByte(), b8.toByte(), b9.toByte(), 0, 0)

    @Test fun eightBitDoAtRestIsCentred() {
        val x = XboxReport.fromEightBitDo(ebd(), 12)!!
        assertTrue(XboxReport.eightBitDoAtRest(ebd(), 12))
        val h = XboxReport.hidReport(x)
        assertEquals(0, h[0].toInt())                 // no buttons
        assertEquals(8, h[2].toInt() and 0x0f)        // hat centred
    }

    @Test fun eightBitDoButtonsMapToTheXboxOnes() {
        // A, then B, X, Y, LB, RB from byte 8; Start, Back, Home, stick presses from byte 9
        assertEquals(0x10, XboxReport.fromEightBitDo(ebd(b8 = 0x01), 12)!![3].toInt() and 0xff)
        assertEquals(0x20, XboxReport.fromEightBitDo(ebd(b8 = 0x02), 12)!![3].toInt() and 0xff)
        assertEquals(0x40, XboxReport.fromEightBitDo(ebd(b8 = 0x08), 12)!![3].toInt() and 0xff)
        assertEquals(0x80, XboxReport.fromEightBitDo(ebd(b8 = 0x10), 12)!![3].toInt() and 0xff)
        assertEquals(0x01, XboxReport.fromEightBitDo(ebd(b8 = 0x40), 12)!![3].toInt() and 0xff)
        assertEquals(0x02, XboxReport.fromEightBitDo(ebd(b8 = 0x80), 12)!![3].toInt() and 0xff)
        assertEquals(0x04, XboxReport.fromEightBitDo(ebd(b9 = 0x10), 12)!![3].toInt() and 0xff)
        assertEquals(0x10, XboxReport.fromEightBitDo(ebd(b9 = 0x08), 12)!![2].toInt() and 0xff)
        assertEquals(0x20, XboxReport.fromEightBitDo(ebd(b9 = 0x04), 12)!![2].toInt() and 0xff)
        assertEquals(0x40, XboxReport.fromEightBitDo(ebd(b9 = 0x20), 12)!![2].toInt() and 0xff)
        assertEquals(0x80, XboxReport.fromEightBitDo(ebd(b9 = 0x40), 12)!![2].toInt() and 0xff)
        // D-pad up-right
        assertEquals(0x09, XboxReport.fromEightBitDo(ebd(hat = 1), 12)!![2].toInt() and 0xff)
    }

    @Test fun eightBitDoSticksAndTriggers() {
        val x = XboxReport.fromEightBitDo(ebd(lx = 0xff, ly = 0x00, rt = 0xff, lt = 0x80), 12)!!
        fun s16(i: Int) = (x[i].toInt() and 0xff) or (x[i + 1].toInt() shl 8)
        assertTrue(s16(6) > 32000)          // left stick right
        assertTrue(s16(8) > 32000)          // left stick up (8BitDo's 0 is up; Xbox's up is positive)
        assertEquals(0x80, x[4].toInt() and 0xff)   // left trigger
        assertEquals(0xff, x[5].toInt() and 0xff)   // right trigger
    }

    @Test fun otherLayoutsAreNotTakenForIt() {
        assertEquals(null, XboxReport.fromEightBitDo(ebd(id = 0x30), 12))
        assertEquals(null, XboxReport.fromEightBitDo(ebd(), 8))
        assertTrue(!XboxReport.eightBitDoAtRest(ebd(lx = 0x00), 12))
    }
}
