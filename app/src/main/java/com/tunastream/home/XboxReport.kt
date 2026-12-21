package com.tunastream.home

/**
 * The controller TunaHome gives Android for a controller in Xbox mode ([XboxPad]): what it is
 * (its HID descriptor, registered with the TV's own `hid` tool as an Xbox 360 controller), and
 * each Xbox 360 input report turned into one of its reports. Nothing here touches Android, so
 * it's checked on every build.
 */
object XboxReport {
    /** The name Android (and games) see. */
    const val NAME = "Xbox 360 Controller (TunaHome)"

    /**
     * A gamepad with 16 buttons, a hat, four 16-bit stick axes and two 8-bit triggers. With an
     * Xbox 360 controller's ids, Android's own layout for that controller names everything
     * (A, B, X, Y, the shoulders, Back, Start, the Xbox button, sticks, triggers, d-pad).
     */
    val DESCRIPTOR = intArrayOf(
        0x05, 0x01, 0x09, 0x05, 0xA1, 0x01,
        // 16 buttons
        0x05, 0x09, 0x19, 0x01, 0x29, 0x10, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x10, 0x81, 0x02,
        // The d-pad as a hat (8 directions, 8 = none), then 4 bits of padding
        0x05, 0x01, 0x09, 0x39, 0x15, 0x00, 0x25, 0x07, 0x35, 0x00, 0x46, 0x3B, 0x01, 0x65, 0x14,
        0x75, 0x04, 0x95, 0x01, 0x81, 0x42,
        0x65, 0x00, 0x45, 0x00, 0x75, 0x04, 0x95, 0x01, 0x81, 0x03,
        // Sticks: X, Y, Rx, Ry
        0x09, 0x30, 0x09, 0x31, 0x09, 0x33, 0x09, 0x34, 0x16, 0x00, 0x80, 0x26, 0xFF, 0x7F,
        0x75, 0x10, 0x95, 0x04, 0x81, 0x02,
        // Triggers: Z (left), Rz (right)
        0x09, 0x32, 0x09, 0x35, 0x15, 0x00, 0x26, 0xFF, 0x00, 0x75, 0x08, 0x95, 0x02, 0x81, 0x02,
        0xC0,
    )

    /** The name of player [slot]'s controller (0 = the first: plain [NAME]). */
    fun nameFor(slot: Int) = if (slot == 0) NAME else NAME.removeSuffix(")") + " ${slot + 1})"

    /** Whether Android's controller of this name is one TunaHome made. */
    fun isOurs(name: String?) = name != null && name.startsWith(NAME.removeSuffix(")"))

    /** The `hid` tool's command that makes the controller. */
    fun registerJson(name: String = NAME): String {
        val descriptor = DESCRIPTOR.joinToString(",") { hex(it) }
        return "{\"id\":\"1\",\"command\":\"register\",\"name\":\"$name\"," +
            "\"vid\":\"0x045e\",\"pid\":\"0x028e\",\"bus\":\"usb\",\"descriptor\":[$descriptor]}"
    }

    // ------------------------------------------------------------------ 8BitDo's own (HID) mode

    /**
     * A report in 8BitDo's own controller layout (the one SDL's 8BitDo driver reads, and
     * TunaReceive's): report ID 0x01, 0x03 or 0x04, the hat at byte 1, sticks at 2-5 (centre
     * 0x7f, Y down), right then left trigger at 6-7, buttons at 8-9. "At rest" also asks the
     * sticks to be near the middle, which is how a different layout is told apart: a controller
     * at rest sends this, a different layout almost never has all four bytes there.
     */
    fun eightBitDoAtRest(r: ByteArray, size: Int): Boolean {
        if (!eightBitDoLayout(r, size)) return false
        for (i in 2..5) {
            val v = r[i].toInt() and 0xff
            if (v < 0x40 || v > 0xc0) return false
        }
        return true
    }

    fun eightBitDoLayout(r: ByteArray, size: Int): Boolean {
        if (size < 10) return false
        val id = r[0].toInt() and 0xff
        if (id != 0x01 && id != 0x03 && id != 0x04) return false
        return (r[1].toInt() and 0xff) <= 0x0f
    }

    /** 8BitDo's own report -> the Xbox 360 input report it stands for (20 bytes), or null. */
    fun fromEightBitDo(r: ByteArray, size: Int): ByteArray? {
        if (!eightBitDoLayout(r, size)) return null
        val x = ByteArray(20)
        x[0] = 0x00
        x[1] = 0x14
        val hat = r[1].toInt() and 0xff
        val up = hat == 0 || hat == 1 || hat == 7
        val right = hat == 1 || hat == 2 || hat == 3
        val down = hat == 3 || hat == 4 || hat == 5
        val left = hat == 5 || hat == 6 || hat == 7
        val b8 = r[8].toInt() and 0xff
        val b9 = r[9].toInt() and 0xff
        var b2 = 0
        if (up) b2 = b2 or 0x01
        if (down) b2 = b2 or 0x02
        if (left) b2 = b2 or 0x04
        if (right) b2 = b2 or 0x08
        if (b9 and 0x08 != 0) b2 = b2 or 0x10   // Start
        if (b9 and 0x04 != 0) b2 = b2 or 0x20   // Back (Select)
        if (b9 and 0x20 != 0) b2 = b2 or 0x40   // left stick press
        if (b9 and 0x40 != 0) b2 = b2 or 0x80   // right stick press
        var b3 = 0
        if (b8 and 0x40 != 0) b3 = b3 or 0x01   // LB
        if (b8 and 0x80 != 0) b3 = b3 or 0x02   // RB
        if (b9 and 0x10 != 0) b3 = b3 or 0x04   // Home (the Xbox button)
        if (b8 and 0x01 != 0) b3 = b3 or 0x10   // A
        if (b8 and 0x02 != 0) b3 = b3 or 0x20   // B
        if (b8 and 0x08 != 0) b3 = b3 or 0x40   // X
        if (b8 and 0x10 != 0) b3 = b3 or 0x80   // Y
        x[2] = b2.toByte()
        x[3] = b3.toByte()
        x[4] = r[7]   // left trigger
        x[5] = r[6]   // right trigger
        fun axis(v: Byte, flip: Boolean): Int {
            val c = (v.toInt() and 0xff) - 127
            val scaled = (if (flip) -c else c) * 32767 / 127
            return scaled.coerceIn(-32768, 32767)
        }
        fun put(i: Int, v: Int) {
            x[i] = (v and 0xff).toByte()
            x[i + 1] = ((v shr 8) and 0xff).toByte()
        }
        put(6, axis(r[2], false))   // left X
        put(8, axis(r[3], true))    // left Y (Xbox: up is positive)
        put(10, axis(r[4], false))  // right X
        put(12, axis(r[5], true))   // right Y
        return x
    }

    /** Xbox 360 input report -> the gamepad's 13-byte report. */
    fun hidReport(x: ByteArray): ByteArray {
        val b2 = x[2].toInt() and 0xff
        val b3 = x[3].toInt() and 0xff
        var buttons = 0
        if (b3 and 0x10 != 0) buttons = buttons or (1 shl 0)   // A
        if (b3 and 0x20 != 0) buttons = buttons or (1 shl 1)   // B
        if (b3 and 0x40 != 0) buttons = buttons or (1 shl 3)   // X
        if (b3 and 0x80 != 0) buttons = buttons or (1 shl 4)   // Y
        if (b3 and 0x01 != 0) buttons = buttons or (1 shl 6)   // LB
        if (b3 and 0x02 != 0) buttons = buttons or (1 shl 7)   // RB
        if (b2 and 0x20 != 0) buttons = buttons or (1 shl 10)  // Back
        if (b2 and 0x10 != 0) buttons = buttons or (1 shl 11)  // Start
        if (b3 and 0x04 != 0) buttons = buttons or (1 shl 12)  // Xbox button
        if (b2 and 0x40 != 0) buttons = buttons or (1 shl 13)  // left stick press
        if (b2 and 0x80 != 0) buttons = buttons or (1 shl 14)  // right stick press
        val up = b2 and 0x01 != 0
        val down = b2 and 0x02 != 0
        val left = b2 and 0x04 != 0
        val right = b2 and 0x08 != 0
        val hat = when {
            up && right -> 1
            down && right -> 3
            down && left -> 5
            up && left -> 7
            up -> 0
            right -> 2
            down -> 4
            left -> 6
            else -> 8
        }
        fun short(i: Int) = (x[i].toInt() and 0xff) or (x[i + 1].toInt() shl 8)
        // Xbox sticks count up as positive; HID (and Android) count down as positive
        val lx = short(6)
        val ly = -short(8) - 1
        val rx = short(10)
        val ry = -short(12) - 1
        val out = ByteArray(13)
        out[0] = buttons.toByte()
        out[1] = (buttons shr 8).toByte()
        out[2] = hat.toByte()
        out[3] = lx.toByte(); out[4] = (lx shr 8).toByte()
        out[5] = ly.toByte(); out[6] = (ly shr 8).toByte()
        out[7] = rx.toByte(); out[8] = (rx shr 8).toByte()
        out[9] = ry.toByte(); out[10] = (ry shr 8).toByte()
        out[11] = x[4]
        out[12] = x[5]
        return out
    }

    fun reportJson(report: ByteArray): String =
        "{\"id\":\"1\",\"command\":\"report\",\"report\":[" +
            report.joinToString(",") { hex(it.toInt() and 0xff) } + "]}"

    /** "0x1f" in quotes, in plain digits whatever the TV's language. */
    private fun hex(value: Int) = String.format(java.util.Locale.ROOT, "\"0x%02x\"", value)
}
