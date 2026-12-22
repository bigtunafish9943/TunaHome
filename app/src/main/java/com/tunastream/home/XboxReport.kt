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

    /**
     * The id player [slot]'s controller is made with, never shared: the hid tool turns it into
     * the controller's serial number, and Android 11 takes two of one model with the same serial
     * number for one and the same controller.
     */
    fun idFor(slot: Int) = slot + 1

    /** The `hid` tool's command that makes the controller. */
    fun registerJson(name: String = NAME, id: Int = idFor(0)): String {
        val descriptor = DESCRIPTOR.joinToString(",") { hex(it) }
        return "{\"id\":\"$id\",\"command\":\"register\",\"name\":\"$name\"," +
            "\"vid\":\"0x045e\",\"pid\":\"0x028e\",\"bus\":\"usb\",\"descriptor\":[$descriptor]}"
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

    fun reportJson(report: ByteArray, id: Int = idFor(0)): String =
        "{\"id\":\"$id\",\"command\":\"report\",\"report\":[" +
            report.joinToString(",") { hex(it.toInt() and 0xff) } + "]}"

    /** "0x1f" in quotes, in plain digits whatever the TV's language. */
    private fun hex(value: Int) = String.format(java.util.Locale.ROOT, "\"0x%02x\"", value)
}
