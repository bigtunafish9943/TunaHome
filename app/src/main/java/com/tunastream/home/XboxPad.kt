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
            val busy = try {
                inUseElsewhere(c)
            } catch (e: Throwable) {
                false
            }
            if (busy) {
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
        // Without access TunaHome can't tell; it's taken as free, so check() asks for access
        // (a controller that came back from sleep is a new device, with no access yet)
        if (!usb.hasPermission(device)) return false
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
        worker.execute {
            // A controller that goes at the wrong moment never stops TunaHome: the watchdog tries again
            try {
                start(app, usb, device)
            } catch (e: Throwable) {
                Log.w(TAG, "Xbox pad: couldn't start", e)
                CrashLog.note(app, e)
            }
        }
    }

    fun stop() {
        val r = running ?: return
        running = null
        worker.execute { r.stop() }
    }

    // ------------------------------------------------------------------ for the Controller page

    enum class State { NONE, ANDROID_RUNS_IT, WORKING, IN_A_GAME, NO_USB_ACCESS, NEEDS_CONTROL, PAD_FAILED, STARTING }

    /** When the controller last sent anything (uptime ms; 0 = not yet). */
    @Volatile var lastInputAt = 0L
        private set

    /** What's plugged in and who runs it, for the Controller page. */
    fun state(context: Context): State {
        val usb = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return State.NONE
        val devices = try {
            usb.deviceList.values.toList()
        } catch (e: Exception) {
            emptyList()
        }
        val xbox = devices.firstOrNull { isXboxMode(it) }
        if (xbox == null) {
            return if (devices.any { it.vendorId == 0x2dc8 }) State.ANDROID_RUNS_IT else State.NONE
        }
        if (androidHasIt(xbox)) return State.ANDROID_RUNS_IT
        return when {
            running != null -> State.WORKING
            lent -> State.IN_A_GAME
            !usb.hasPermission(xbox) -> State.NO_USB_ACCESS
            lastProblem == "shell" && hidFailed -> State.PAD_FAILED
            lastProblem == "shell" -> State.NEEDS_CONTROL
            else -> State.STARTING
        }
    }

    fun deviceName(context: Context): String? = wanted(context)?.let { it.productName ?: it.deviceName }

    /** A short buzz, straight to the controller over USB (while TunaHome has it). False if it can't. */
    fun rumbleTest(): Boolean {
        val r = running ?: return false
        val out = r.output ?: return false
        worker.execute {
            r.connection.bulkTransfer(out, byteArrayOf(0x00, 0x08, 0x00, 0xff.toByte(), 0xff.toByte(), 0x00, 0x00, 0x00), 8, 300)
            Thread.sleep(600)
            r.connection.bulkTransfer(out, byteArrayOf(0x00, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00), 8, 300)
        }
        return true
    }

    /** Everything started again (asked for by hand on the Controller page). */
    fun restart(context: Context) {
        lent = false
        claimTries = 0
        askedFor = null
        toldAboutControl = false
        padFailures = 0
        main.removeCallbacks(stillLent)
        stop()
        val app = context.applicationContext
        main.postDelayed({ check(app) }, 1000)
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
            Log.w(TAG, "Xbox pad: no controller for Android (${if (hidFailed) "the hid tool" else "the TV's debugging connection"}; $padFailures in a row)")
            r.stop()
            // Said once each time it's plugged in (or the TV starts), and only when it's not just
            // the TV still starting up: the watchdog tries again in the meantime
            val shell = if (hidFailed) TvShell.State.READY else TvShell.state(context)
            if (shell == TvShell.State.NOT_ALLOWED && TvShell.allowedBefore(context) && !askedAgain) {
                // It allowed TunaHome before and has forgotten it: the TV asks again now (once
                // each time TunaHome starts), rather than the controller quietly not working
                askedAgain = true
                askAgain(context)
            } else if (padFailures >= 3 && !toldAboutControl && shell != TvShell.State.READY) {
                toldAboutControl = true
                main.post { android.widget.Toast.makeText(context, R.string.xbox_pad_needs_control, android.widget.Toast.LENGTH_LONG).show() }
            }
            return
        }
        padFailures = 0
        // While connected: the TV stops forgetting TunaHome after a week (once)
        TvControl.keepAllowed(context)
        r.pad = pad
        lastProblem = null
        // Everything in place before it counts as running (the watchdog looks at all of it)
        val thread = Thread({
            try {
                readLoop(context, r)
            } catch (e: Throwable) {
                Log.w(TAG, "Xbox pad: reading stopped", e)
                if (running === r) {
                    running = null
                    r.stop()
                }
            }
        }, "TunaHome Xbox pad")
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
                // A timeout takes the full second; failing at once means the connection ended
                if (SystemClock.uptimeMillis() - began < 900) {
                    if (!r.stopped) {
                        // The adapter went (the controller asleep, or unplugged), or an app took
                        // it. Either way TunaHome looks again shortly: a plain claim, which
                        // never takes it from an app that has it, and tries again while it's busy.
                        Log.i(TAG, "Xbox pad: the controller's connection ended; looking again shortly")
                        val app = context.applicationContext
                        main.postDelayed({ check(app) }, 2000)
                    }
                    break
                }
                continue
            }
            // Input reports: type 0, 20 bytes
            if (n < 14 || buffer[0].toInt() != 0x00 || buffer[1].toInt() != 0x14) continue
            lastInputAt = SystemClock.uptimeMillis()
            val report = XboxReport.hidReport(buffer)
            if (last != null && report.contentEquals(last)) continue
            last = report
            val pad = r.pad
            if (pad == null || !pad.writeLine(XboxReport.reportJson(report))) {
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

    /** The controller Android sees, made with the TV's hid tool: null if it can't be made. */
    private fun openPad(context: Context): TvShell.Stream? {
        val before = padIds()
        val pad = TvShell.open(context, "hid -") ?: run {
            hidFailed = false
            return null
        }
        if (!pad.writeLine(XboxReport.registerJson())) {
            pad.close()
            return null
        }
        // Only once Android has the new controller (the hid tool may refuse, or end, quietly)
        val until = SystemClock.uptimeMillis() + 4000
        while (SystemClock.uptimeMillis() < until) {
            if (!pad.open) break
            if ((padIds() - before).isNotEmpty()) {
                hidFailed = false
                return pad
            }
            Thread.sleep(100)
        }
        val said = generateSequence { pad.readLine(0) }.take(5).joinToString(" | ")
        Log.w(TAG, "Xbox pad: the TV's hid tool didn't make the controller${if (said.isNotEmpty()) ": $said" else ""}")
        pad.close()
        hidFailed = true
        return null
    }

    /** The controllers TunaHome made that Android has now. */
    private fun padIds(): Set<Int> = InputDevice.getDeviceIds().filter {
        InputDevice.getDevice(it)?.name == XboxReport.NAME
    }.toSet()

    /** Asked the TV again this time TunaHome is running (after it forgot TunaHome). */
    @Volatile private var askedAgain = false

    /** The TV's own "Allow network debugging?" for TunaHome, then the controller starts. */
    private fun askAgain(context: Context) {
        Log.i(TAG, "Xbox pad: the TV forgot TunaHome's permission; asking again")
        main.post { android.widget.Toast.makeText(context, R.string.xbox_pad_ask_again, android.widget.Toast.LENGTH_LONG).show() }
        Thread({
            val state = try {
                TvShell.ask(context)
            } catch (e: Throwable) {
                TvShell.State.NOT_ALLOWED
            }
            Log.i(TAG, "Xbox pad: after asking again: $state")
            if (state == TvShell.State.READY) {
                padFailures = 0
                main.post { check(context) }
            }
        }, "TunaHome ask again").start()
    }

    /** The TV's debugging connection works, but its hid tool didn't make the controller. */
    @Volatile private var hidFailed = false

}
