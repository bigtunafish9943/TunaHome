package com.tunastream.home

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import java.util.concurrent.Executors

/**
 * A controller in its Xbox mode (8BitDo's 2.4G adapter started with Home alone, and other
 * wired Xbox 360 pads) on a TV with no driver for it: Android sees nothing, so it works nowhere.
 * TunaHome reads it over USB itself and hands Android an Xbox 360 controller made with the TV's
 * own `hid` tool (through [TvShell]), so it works in every app and menu, sticks, triggers and
 * all. During a TunaReceive game the adapter goes to TunaReceive, which reads it and rumbles it
 * itself, and comes back after.
 */
object XboxPad {
    private const val TAG = "TunaHome"
    private const val ACTION_PERMISSION = "com.tunastream.home.XBOX_PAD_PERMISSION"

    /** From TunaReceive: a game wants the adapter (to rumble it), or is done with it. */
    const val ACTION_LET_GO = "com.tunastream.home.CONTROLLER_LET_GO"
    const val ACTION_TAKE_BACK = "com.tunastream.home.CONTROLLER_TAKE_BACK"

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    @Volatile private var running: Running? = null
    /** TunaReceive has the adapter. */
    @Volatile private var lent = false
    /** Asked for USB access for this device already (once per plug-in, so it doesn't nag). */
    private var askedFor: String? = null
    @Volatile var lastProblem: String? = null
        private set
    private var claimTries = 0
    @Volatile private var toldAboutControl = false
    @Volatile private var padFailures = 0

    /** An Xbox 360 wired controller interface: vendor class, subclass 93, protocol 1. */
    fun isXboxMode(device: UsbDevice): Boolean {
        for (i in 0 until device.interfaceCount) {
            val f = device.getInterface(i)
            if (f.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC && f.interfaceSubclass == 93 && f.interfaceProtocol == 1) return true
        }
        return false
    }

    /** Android already runs it as a controller (its own driver): nothing to do. */
    private fun androidHasIt(device: UsbDevice): Boolean = InputDevice.getDeviceIds().any { id ->
        val d = InputDevice.getDevice(id) ?: return@any false
        val pad = (d.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (d.sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        pad && d.vendorId == device.vendorId && d.productId == device.productId
    }

    fun wanted(context: Context): UsbDevice? {
        val usb = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
        return try {
            usb.deviceList.values.firstOrNull { isXboxMode(it) && !androidHasIt(it) }
        } catch (e: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------ from the Home button service

    private var receiver: BroadcastReceiver? = null

    /** The service is up: watch for the adapter coming and going, and start if it's there. */
    fun attach(context: Context) {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                when (intent.action) {
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                        askedFor = null
                        claimTries = 0
                        toldAboutControl = false
                        main.postDelayed({ check(c) }, 1500)
                    }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        val gone = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                        if (gone != null && running?.device?.deviceName == gone.deviceName) stop()
                    }
                    ACTION_PERMISSION -> if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) check(c)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_PERMISSION)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(r, filter)
        }
        receiver = r
        ensureWatchdog(context)
        main.postDelayed({ check(context) }, 3000)
    }

    fun detach(context: Context) {
        receiver?.let {
            try {
                context.unregisterReceiver(it)
            } catch (e: Exception) {
                // Already gone
            }
        }
        receiver = null
        main.removeCallbacks(watchdog)
        watchdogContext = null
        stop()
    }

    /**
     * A TunaReceive game is starting: it reads the adapter itself (and rumbles it). While it has
     * it, TunaHome looks every few seconds whether it's still in use, and takes it back if not,
     * so the controller is never left with nothing reading it (a game that ended without saying
     * so, or one that couldn't take it after all).
     */
    fun letGo(context: Context) {
        lent = true
        stop()
        val app = context.applicationContext
        main.removeCallbacks(stillLent)
        stillLentContext = app
        // After TunaReceive's own tries to take it (up to 8 seconds), so the two never trade it back and forth
        main.postDelayed(stillLent, 12_000)
    }

    private var stillLentContext: Context? = null
    private val stillLent: Runnable = Runnable {
        val c = stillLentContext ?: return@Runnable
        if (!lent) return@Runnable
        worker.execute {
            if (!lent) return@execute
            if (inUseElsewhere(c)) {
                main.postDelayed(stillLent, 5000)
            } else {
                Log.i(TAG, "Xbox pad: nothing is reading the controller now; TunaHome takes it back")
                lent = false
                main.post { check(c) }
            }
        }
    }

    /** The stream may be over: look soon whether the controller is free (without taking it from anyone). */
    fun lookSoon(context: Context) {
        if (!lent) return
        stillLentContext = context.applicationContext
        main.removeCallbacks(stillLent)
        main.postDelayed(stillLent, 3000)
    }

    /** Whether another app has the controller (a plain claim, which never takes it from anyone). */
    private fun inUseElsewhere(context: Context): Boolean {
        val device = wanted(context) ?: return false
        val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
        if (!usb.hasPermission(device)) return true
        val connection = try {
            usb.openDevice(device)
        } catch (e: Exception) {
            null
        } ?: return true
        try {
            for (i in 0 until device.interfaceCount) {
                val f = device.getInterface(i)
                if (f.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC && f.interfaceSubclass == 93 && f.interfaceProtocol == 1) {
                    if (!connection.claimInterface(f, false)) return true
                    connection.releaseInterface(f)
                    return false
                }
            }
            return false
        } finally {
            connection.close()
        }
    }

    /** The game is over (or out of sight): back to TunaHome after [delayMs]. */
    fun takeBack(context: Context, delayMs: Long) {
        lent = false
        main.removeCallbacks(stillLent)
        val app = context.applicationContext
        main.postDelayed({ check(app) }, delayMs)
    }

    /**
     * Every 15 seconds: a controller in Xbox mode that should be working but isn't (the TV's
     * debugging connection dropped as the TV slept, the adapter came back after a game while
     * nothing was listening, a start that gave up) is started again, and a pad whose
     * connection to the TV ended is replaced. Nothing is ever taken from a game that has it.
     */
    private var watchdogContext: Context? = null
    private val watchdog: Runnable = Runnable {
        val c = watchdogContext ?: return@Runnable
        val r = running
        when {
            r != null && (r.stopped || r.pad?.open != true || r.thread?.isAlive != true) -> {
                Log.i(TAG, "Xbox pad: the controller's link to the TV ended; starting it again")
                stop()
                main.postDelayed({ check(c) }, 1000)
            }
            r == null && !lent && wanted(c) != null -> {
                claimTries = 0
                check(c)
            }
        }
        main.postDelayed(watchdog, WATCHDOG_MS)
    }
    private const val WATCHDOG_MS = 15_000L

    private fun ensureWatchdog(context: Context) {
        if (watchdogContext != null) return
        watchdogContext = context.applicationContext
        main.postDelayed(watchdog, WATCHDOG_MS)
    }

    /** Starts reading the adapter if one in Xbox mode is plugged in, TunaHome may use it, and nothing else has it. */
    fun check(context: Context) {
        ensureWatchdog(context)
        if (lent || running != null) return
        val device = wanted(context) ?: return
        val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
        if (!usb.hasPermission(device)) {
            if (askedFor == device.deviceName) return
            askedFor = device.deviceName
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            try {
                usb.requestPermission(device, PendingIntent.getBroadcast(context, 11,
                    Intent(ACTION_PERMISSION).setPackage(context.packageName), flags))
            } catch (e: Exception) {
                Log.w(TAG, "Xbox pad: can't ask for USB access: $e")
            }
            return
        }
        val app = context.applicationContext
        worker.execute { start(app, usb, device) }
    }

    fun stop() {
        val r = running ?: return
        running = null
        worker.execute { r.stop() }
    }

    // ------------------------------------------------------------------ reading the controller

    private class Running(val device: UsbDevice, val connection: UsbDeviceConnection, val iface: UsbInterface,
                          val input: UsbEndpoint, val output: UsbEndpoint?) {
        @Volatile var stopped = false
        var pad: TvShell.Stream? = null
        var thread: Thread? = null

        fun stop() {
            stopped = true
            thread?.interrupt()
            try {
                pad?.close()
            } catch (e: Exception) {
                // Already gone
            }
            try {
                connection.releaseInterface(iface)
            } catch (e: Exception) {
                // Already gone
            }
            connection.close()
        }
    }

    private fun start(context: Context, usb: UsbManager, device: UsbDevice) {
        if (running != null || lent) return
        val connection = usb.openDevice(device) ?: return
        var iface: UsbInterface? = null
        for (i in 0 until device.interfaceCount) {
            val f = device.getInterface(i)
            if (f.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC && f.interfaceSubclass == 93 && f.interfaceProtocol == 1) {
                iface = f
                break
            }
        }
        // A plain claim: never taken from another app (TunaReceive in a game) that has it
        if (iface == null || !connection.claimInterface(iface, false)) {
            Log.w(TAG, "Xbox pad: couldn't take the controller (something else has it)")
            connection.close()
            // TunaReceive may still be letting go of it: a few more tries
            if (claimTries++ < 8) main.postDelayed({ check(context) }, 4000)
            return
        }
        claimTries = 0
        var input: UsbEndpoint? = null
        var output: UsbEndpoint? = null
        for (i in 0 until iface.endpointCount) {
            val e = iface.getEndpoint(i)
            if (e.direction == UsbConstants.USB_DIR_IN && input == null) input = e
            if (e.direction == UsbConstants.USB_DIR_OUT && output == null) output = e
        }
        if (input == null) {
            connection.releaseInterface(iface)
            connection.close()
            return
        }
        val r = Running(device, connection, iface, input, output)
        // Windows' and Linux's Xbox 360 drivers send this when a controller starts; some adapters
        // (8BitDo's among them) say nothing until it arrives
        val dummy = ByteArray(20)
        connection.controlTransfer(UsbConstants.USB_DIR_IN or UsbConstants.USB_TYPE_VENDOR or 0x01, 0x01, 0x100, 0, dummy, dummy.size, 100)
        // The first player's light
        output?.let { connection.bulkTransfer(it, byteArrayOf(0x01, 0x03, 0x06), 3, 300) }

        val pad = openPad(context)
        if (pad == null) {
            lastProblem = "shell"
            padFailures++
            Log.w(TAG, "Xbox pad: the TV's debugging connection can't be used ($padFailures in a row)")
            r.stop()
            // Said once each time it's plugged in (or the TV starts), and only when it's not just
            // the TV still starting up: the watchdog tries again in the meantime
            if (padFailures >= 3 && !toldAboutControl && TvShell.state(context) != TvShell.State.READY) {
                toldAboutControl = true
                main.post { android.widget.Toast.makeText(context, R.string.xbox_pad_needs_control, android.widget.Toast.LENGTH_LONG).show() }
            }
            return
        }
        padFailures = 0
        r.pad = pad
        lastProblem = null
        // Everything in place before it counts as running (the watchdog looks at all of it)
        val thread = Thread({ readLoop(context, r) }, "TunaHome Xbox pad")
        r.thread = thread
        running = r
        thread.start()
        Log.i(TAG, "Xbox pad: ${device.productName ?: device.deviceName} in Xbox mode now works as an Xbox 360 controller")
    }

    private fun readLoop(context: Context, r: Running) {
        val buffer = ByteArray(64)
        var last: ByteArray? = null
        while (!r.stopped) {
            val began = SystemClock.uptimeMillis()
            val n = r.connection.bulkTransfer(r.input, buffer, buffer.size, 1000)
            if (n < 0) {
                // A timeout takes the full second; failing at once means the adapter has gone
                if (SystemClock.uptimeMillis() - began < 900) {
                    if (wanted(context)?.deviceName == r.device.deviceName) {
                        // Still plugged in: another app took it; it comes back when that's done
                        Log.i(TAG, "Xbox pad: another app took the controller")
                        lent = true
                        stillLentContext = context.applicationContext
                        main.removeCallbacks(stillLent)
                        main.postDelayed(stillLent, 8000)
                    } else {
                        Log.i(TAG, "Xbox pad: the controller went")
                    }
                    break
                }
                continue
            }
            // Input reports: type 0, 20 bytes
            if (n < 14 || buffer[0].toInt() != 0x00 || buffer[1].toInt() != 0x14) continue
            val report = hidReport(buffer)
            if (last != null && report.contentEquals(last)) continue
            last = report
            val pad = r.pad
            if (pad == null || !pad.writeLine(reportJson(report))) {
                // The TV's hid tool ended: start it again once
                pad?.close()
                r.pad = openPad(context)
                if (r.pad == null) break
                last = null
            }
        }
        if (running === r) {
            running = null
            r.stop()
        }
    }

    // ------------------------------------------------------------------ the controller Android sees

    /**
     * A gamepad with 16 buttons, a hat, four 16-bit stick axes and two 8-bit triggers. With an
     * Xbox 360 controller's ids, Android's own layout for that controller names everything
     * (A, B, X, Y, the shoulders, Back, Start, the Xbox button, sticks, triggers, d-pad).
     */
    private val DESCRIPTOR = intArrayOf(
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

    private fun openPad(context: Context): TvShell.Stream? {
        val pad = TvShell.open(context, "hid -") ?: return null
        val descriptor = DESCRIPTOR.joinToString(",") { "\"0x%02x\"".format(it) }
        val registered = pad.writeLine(
            "{\"id\":\"1\",\"command\":\"register\",\"name\":\"Xbox 360 Controller (TunaHome)\"," +
                "\"vid\":\"0x045e\",\"pid\":\"0x028e\",\"bus\":\"usb\",\"descriptor\":[$descriptor]}")
        if (!registered) {
            pad.close()
            return null
        }
        return pad
    }

    /** Xbox 360 input report -> the gamepad's 13-byte report. */
    internal fun hidReport(x: ByteArray): ByteArray {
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

    internal fun reportJson(report: ByteArray): String =
        "{\"id\":\"1\",\"command\":\"report\",\"report\":[" +
            report.joinToString(",") { "\"0x%02x\"".format(it.toInt() and 0xff) } + "]}"
}
