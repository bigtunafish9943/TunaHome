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
 *
 * Each adapter in Xbox mode (one per controller: up to four) gets its own controller for
 * Android, player 1, 2, 3 and 4 in the order they're started, each with its own player light.
 */
object XboxPad {
    private const val TAG = "TunaHome"
    private const val ACTION_PERMISSION = "com.tunastream.home.XBOX_PAD_PERMISSION"

    /** From TunaReceive: a game wants the adapter (to rumble it), or is done with it. */
    const val ACTION_LET_GO = "com.tunastream.home.CONTROLLER_LET_GO"
    const val ACTION_TAKE_BACK = "com.tunastream.home.CONTROLLER_TAKE_BACK"

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    /** The adapters TunaHome is reading now, by USB device name. */
    private val running = java.util.concurrent.ConcurrentHashMap<String, Running>()
    /** TunaReceive has the adapters (a game reads them all). */
    @Volatile private var lent = false
    /**
     * USB access asked for, by device: how many times this plug-in and when last. Asked again
     * after a "no" or a question that went away (30 seconds on), up to 3 times per plug-in.
     */
    private val askedFor = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Long>>()
    private const val ASK_AGAIN_MS = 30_000L
    /** Devices TunaHome tried giving itself access to through the TV (once per plug-in). */
    private val grantTried = java.util.Collections.synchronizedSet(HashSet<String>())
    @Volatile private var granting = false
    private const val ASK_MAX = 3
    /** A USB access question is on screen (Android shows one at a time). */
    @Volatile private var asking = false
    @Volatile var lastProblem: String? = null
        private set
    private val claimTries = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** Since when each adapter's controller interface has been refused (uptime ms). */
    private val refusedSince = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** Why each adapter hasn't started yet, for the Controller page (a string resource). */
    private val whyNot = java.util.concurrent.ConcurrentHashMap<String, Int>()
    const val MAX_PADS = 4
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

    /**
     * An 8BitDo controller in its own mode (a HID gamepad: the Ultimate 2 Wireless's Android
     * mode, 2dc8:6012). Run by TunaHome only when Android doesn't make a controller of it itself; one whose reports turned out not to be in
     * 8BitDo's layout is left alone until it's plugged in again.
     */
    fun isEightBitDoHid(device: UsbDevice): Boolean {
        if (device.vendorId != 0x2dc8 || device.productId !in EIGHTBITDO_HID) return false
        if (device.deviceName in rejectedHid) return false
        return hidInterface(device) != null
    }
    private val EIGHTBITDO_HID = setOf(0x6012)

    /**
     * An 8BitDo 2.4G adapter with no controller connected to it (the controller off, or not
     * paired with this adapter): it shows up as 2dc8:6013 until one connects. Not a controller.
     */
    fun isWaitingAdapter(device: UsbDevice) = device.vendorId == 0x2dc8 && device.productId == 0x6013

    /**
     * Each 8BitDo (or Xbox-mode) controller plugged in, and what's happening to it, one line
     * each, for the Controller page: so with two plugged in, it's plain which one is what.
     */
    fun describe(context: Context): List<Pair<String, String>> {
        val usb = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return emptyList()
        val devices = try {
            usb.deviceList.values.filter { it.vendorId == 0x2dc8 || isXboxMode(it) }.sortedBy { it.deviceName }
        } catch (e: Exception) {
            return emptyList()
        }
        return devices.map { d ->
            val title = context.getString(R.string.controller_device, d.productName ?: context.getString(R.string.controller_adapter),
                String.format(java.util.Locale.ROOT, "%04x:%04x", d.vendorId, d.productId))
            val r = running[d.deviceName]
            val status = when {
                r != null -> context.getString(R.string.controller_device_player, r.slot + 1,
                    context.getString(if (r.hid) R.string.controller_device_own_mode else R.string.controller_device_xbox_mode))
                isWaitingAdapter(d) -> context.getString(R.string.controller_device_waiting)
                d.deviceName in rejectedHid -> context.getString(R.string.controller_device_unknown)
                !isXboxMode(d) && !isEightBitDoHid(d) -> context.getString(R.string.controller_device_not_a_pad)
                androidHasIt(d) -> context.getString(R.string.controller_device_android)
                lent -> context.getString(R.string.controller_device_game)
                !usb.hasPermission(d) -> context.getString(R.string.controller_device_no_usb)
                whyNot[d.deviceName] != null -> context.getString(whyNot[d.deviceName]!!)
                lastProblem == "shell" && hidFailed -> context.getString(R.string.controller_pad_failed, d.productName ?: "")
                lastProblem == "shell" -> context.getString(R.string.controller_device_no_tv_link)
                else -> context.getString(R.string.controller_device_starting)
            }
            title to status
        }
    }
    private val rejectedHid = java.util.Collections.synchronizedSet(HashSet<String>())

    /** What a device's reports were, when they weren't in 8BitDo's layout (for the Controller page). */
    @Volatile var unknownReport: String? = null
        private set

    /**
     * Its controller's HID interface: one with an interrupt input, a plain one (not a boot
     * keyboard or mouse, which some adapters also have) first.
     */
    private fun hidInterface(device: UsbDevice): UsbInterface? {
        val withInput = (0 until device.interfaceCount).map { device.getInterface(it) }.filter { f ->
            f.interfaceClass == UsbConstants.USB_CLASS_HID && (0 until f.endpointCount).any { e ->
                val ep = f.getEndpoint(e)
                ep.direction == UsbConstants.USB_DIR_IN && ep.type == UsbConstants.USB_ENDPOINT_XFER_INT
            }
        }
        return withInput.firstOrNull { it.interfaceSubclass == 0 && it.interfaceProtocol == 0 } ?: withInput.firstOrNull()
    }

    /** A controller TunaHome runs: in Xbox mode, or an 8BitDo in its own mode. */
    private fun ours(device: UsbDevice) = isXboxMode(device) || isEightBitDoHid(device)

    /** Android already runs it as a controller (its own driver): nothing to do. */
    private fun androidHasIt(device: UsbDevice): Boolean = InputDevice.getDeviceIds().any { id ->
        val d = InputDevice.getDevice(id) ?: return@any false
        val pad = (d.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (d.sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        pad && d.vendorId == device.vendorId && d.productId == device.productId && worksAsController(d)
    }

    /**
     * Android's device really is a controller: an A button and a stick. Some adapters' other
     * interface is listed as a joystick under the same IDs (8BitDo's 2.4G adapter with newer
     * firmware, in Xbox mode) while nothing in it is a controller's: that doesn't count as
     * Android running the controller.
     */
    private fun worksAsController(d: InputDevice): Boolean =
        d.hasKeys(android.view.KeyEvent.KEYCODE_BUTTON_A).firstOrNull() == true &&
            d.getMotionRange(android.view.MotionEvent.AXIS_X) != null

    /** Every adapter in Xbox mode that Android doesn't run itself, in a steady order. */
    fun wantedAll(context: Context): List<UsbDevice> {
        val usb = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return emptyList()
        return try {
            usb.deviceList.values.filter { ours(it) && !androidHasIt(it) }.sortedBy { it.deviceName }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun wanted(context: Context): UsbDevice? = wantedAll(context).firstOrNull()

    // ------------------------------------------------------------------ from the Home button service

    private var receiver: BroadcastReceiver? = null

    /** The service is up: watch for the adapter coming and going, and start if it's there. */
    fun attach(context: Context) {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                when (intent.action) {
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                        intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)?.let {
                            askedFor.remove(it.deviceName)
                            grantTried.remove(it.deviceName)
                            rejectedHid.remove(it.deviceName)
                            main.post { toldStuck.remove(it.deviceName) }
                            claimTries.remove(it.deviceName)
                        }
                        toldAboutControl = false
                        // At once, and again once the adapter has settled
                        main.postDelayed({ check(c) }, 300)
                        main.postDelayed({ check(c) }, 2000)
                    }
                    // The TV woke: every controller looked at now (links that ended while it
                    // slept replaced, adapters that came back started), not at the next round
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                        claimTries.clear()
                        main.removeCallbacks(watchdog)
                        main.postDelayed(watchdog, 500)
                        main.postDelayed({ check(c) }, 1500)
                    }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        val gone = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                        if (gone != null) stopOne(gone.deviceName)
                    }
                    ACTION_PERMISSION -> {
                        asking = false
                        if (!intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                            Log.i(TAG, "Xbox pad: USB access refused; asked again shortly")
                            android.widget.Toast.makeText(c, R.string.xbox_pad_usb_refused, android.widget.Toast.LENGTH_LONG).show()
                            main.postDelayed({ check(c) }, ASK_AGAIN_MS + 500)
                        }
                        // Granted: it starts. Either way, the next adapter's question (if any)
                        check(c)
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_PERMISSION)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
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
        main.postDelayed(stillLent, 10_000)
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
                main.postDelayed(stillLent, 3000)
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
    private fun inUseElsewhere(context: Context): Boolean = wantedAll(context).any { inUseElsewhere(context, it) }

    private fun inUseElsewhere(context: Context, device: UsbDevice): Boolean {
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
            // An 8BitDo in its own mode: a game that took it holds it (TunaReceive takes it
            // from Android's driver, and gives it back after with word to TunaHome)
            hidInterface(device)?.let { f ->
                if (!connection.claimInterface(f, false)) return true
                connection.releaseInterface(f)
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
        var broken = false
        val now = SystemClock.uptimeMillis()
        val pads = padNames()
        for (r in running.values) {
            val why = when {
                r.stopped || r.thread?.isAlive != true -> "its reading stopped"
                r.pad?.open != true -> "its link to the TV ended"
                // Android itself must still have the controller (the TV may stop the tool behind it)
                now - r.padSince > 5000 && XboxReport.nameFor(r.slot) !in pads -> "Android no longer has its controller"
                now - r.lastBeat > 75_000 -> "the adapter stopped answering"
                else -> null
            }
            if (why != null) {
                Log.i(TAG, "Xbox pad: player ${r.slot + 1}: $why; starting it again")
                stopOne(r.device.deviceName)
                broken = true
            } else if (now - r.lastBeat > 30_000) {
                heartbeat(r)
            }
        }
        val waiting = if (lent) emptyList() else wantedAll(c).filter { !running.containsKey(it.deviceName) }
        if (broken) {
            main.postDelayed({ check(c) }, 1000)
        } else if (waiting.isNotEmpty()) {
            claimTries.clear()
            check(c)
        }
        noticeIfStuck(c, waiting.map { it.deviceName }.toSet(), now)
        main.postDelayed(watchdog, WATCHDOG_MS)
    }
    private const val WATCHDOG_MS = 5_000L

    /** Since when each plugged-in adapter hasn't been working (uptime ms), and those told about. */
    private val notWorkingSince = HashMap<String, Long>()
    private val toldStuck = HashSet<String>()
    private const val STUCK_MS = 30_000L

    /**
     * An adapter plugged in that hasn't worked for 30 seconds (and isn't with a game): said on
     * screen, with one press to fix it, once per plug-in, while the TV is on.
     */
    private fun noticeIfStuck(context: Context, waiting: Set<String>, now: Long) {
        notWorkingSince.keys.retainAll(waiting)
        for (name in waiting) notWorkingSince.getOrPut(name) { now }
        val stuck = notWorkingSince.filter { now - it.value > STUCK_MS && it.key !in toldStuck }.keys
        if (stuck.isEmpty() || asking || granting) return
        val power = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        if (power?.isInteractive == false) return
        toldStuck.addAll(stuck)
        Log.i(TAG, "Xbox pad: ${stuck.size} controller(s) not working after ${STUCK_MS / 1000} s; saying so on screen")
        try {
            ControllerProblemActivity.open(context)
        } catch (e: Exception) {
            Log.w(TAG, "Xbox pad: can't show the notice: $e")
        }
    }

    /** The names of Android's controllers now. */
    private fun padNames(): Set<String> = InputDevice.getDeviceIds().toList().mapNotNull { id -> InputDevice.getDevice(id)?.name }.toSet()

    /**
     * Every 30 seconds, each adapter's player light is set again (harmless): an adapter that
     * takes it is alive; one that has stopped answering for over a minute is started again
     * (frozen, though still listed as plugged in).
     */
    private val beats = Executors.newSingleThreadExecutor()
    private fun heartbeat(r: Running) {
        val out = r.output
        if (out == null) {
            r.lastBeat = SystemClock.uptimeMillis()
            return
        }
        if (r.beating) return
        r.beating = true
        beats.execute {
            try {
                val n = r.connection.bulkTransfer(out, byteArrayOf(0x01, 0x03, (0x06 + r.slot).toByte()), 3, 500)
                if (n >= 0) {
                    r.lastBeat = SystemClock.uptimeMillis()
                    r.beatOk = true
                } else if (!r.beatOk) {
                    // Never takes it (some adapters): not a sign of anything
                    r.lastBeat = SystemClock.uptimeMillis()
                } else {
                    Log.w(TAG, "Xbox pad: player ${r.slot + 1}'s adapter didn't take the heartbeat")
                }
            } catch (e: Throwable) {
                // Counted as no answer
            } finally {
                r.beating = false
            }
        }
    }

    /**
     * One look again, soon. Only one is ever waiting (a new one replaces it), so tries from
     * several places never pile up into many.
     */
    private var retryContext: Context? = null
    private val retry = Runnable { retryContext?.let { check(it) } }
    private fun retrySoon(context: Context, delayMs: Long) {
        main.post {
            retryContext = context.applicationContext
            main.removeCallbacks(retry)
            main.postDelayed(retry, delayMs)
        }
    }

    private fun ensureWatchdog(context: Context) {
        if (watchdogContext != null) return
        watchdogContext = context.applicationContext
        main.postDelayed(watchdog, WATCHDOG_MS)
    }

    /** Starts reading each adapter in Xbox mode that's plugged in, TunaHome may use, and nothing else has. */
    fun check(context: Context) {
        ensureWatchdog(context)
        if (lent) return
        val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val app = context.applicationContext
        for (device in wantedAll(context)) {
            if (running.containsKey(device.deviceName)) continue
            if (!usb.hasPermission(device)) {
                // First, without a question: TunaHome gives itself access through the TV's
                // debugging connection (and becomes the adapter's app, so Android never asks)
                if (granting) continue
                if (device.deviceName !in grantTried) {
                    grantTried.add(device.deviceName)
                    granting = true
                    worker.execute {
                        val n = try {
                            TvControl.usbGrant(app)
                        } catch (e: Throwable) {
                            null
                        }
                        granting = false
                        Log.i(TAG, "Xbox pad: USB access through the TV: ${n ?: "not possible"}")
                        main.post { check(app) }
                    }
                    continue
                }
                // Otherwise Android's own question. One at a time (Android shows one); the answer brings the next
                if (asking) continue
                val (times, last) = askedFor[device.deviceName] ?: (0 to 0L)
                if (times >= ASK_MAX || (times > 0 && SystemClock.uptimeMillis() - last < ASK_AGAIN_MS)) continue
                askedFor[device.deviceName] = (times + 1) to SystemClock.uptimeMillis()
                asking = true
                val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                try {
                    usb.requestPermission(device, PendingIntent.getBroadcast(context, 11,
                        Intent(ACTION_PERMISSION).setPackage(context.packageName), flags))
                } catch (e: Exception) {
                    asking = false
                    Log.w(TAG, "Xbox pad: can't ask for USB access: $e")
                }
                // A question never answered (dismissed some other way) doesn't block the next for long
                main.postDelayed({ asking = false }, ASK_AGAIN_MS)
                continue
            }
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
    }

    /** Every adapter let go of. */
    fun stop() {
        for (name in running.keys.toList()) stopOne(name)
    }

    private fun stopOne(deviceName: String) {
        val r = running.remove(deviceName) ?: return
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
        val all = devices.filter { ours(it) }
        if (all.isEmpty()) {
            return if (devices.any { it.vendorId == 0x2dc8 }) State.ANDROID_RUNS_IT else State.NONE
        }
        val ours = all.filter { !androidHasIt(it) }
        if (ours.isEmpty()) return State.ANDROID_RUNS_IT
        // The one that isn't working yet, if any, says what's wrong
        val waiting = ours.firstOrNull { !running.containsKey(it.deviceName) }
        return when {
            waiting == null -> State.WORKING
            lent -> State.IN_A_GAME
            !usb.hasPermission(waiting) -> State.NO_USB_ACCESS
            lastProblem == "shell" && hidFailed -> State.PAD_FAILED
            lastProblem == "shell" -> State.NEEDS_CONTROL
            else -> State.STARTING
        }
    }

    /** What's plugged in, for the Controller page: its name, or "2 controllers" and so on. */
    fun deviceName(context: Context): String? {
        val all = wantedAll(context)
        if (all.size > 1) return context.getString(R.string.controller_several, all.size)
        return all.firstOrNull()?.let { it.productName ?: it.deviceName }
    }

    /** How many of the plugged-in adapters TunaHome is reading now. */
    fun workingCount() = running.size

    /** A short buzz, straight to the controller over USB (while TunaHome has it). False if it can't. */
    fun rumbleTest(): Boolean {
        // Each controller in turn, player 1 first, so it's plain which is which
        val all = running.values.filter { it.output != null }.sortedBy { it.slot }
        if (all.isEmpty()) return false
        worker.execute {
            for (r in all) {
                val out = r.output ?: continue
                try {
                    r.connection.bulkTransfer(out, byteArrayOf(0x00, 0x08, 0x00, 0xff.toByte(), 0xff.toByte(), 0x00, 0x00, 0x00), 8, 300)
                    Thread.sleep(600)
                    r.connection.bulkTransfer(out, byteArrayOf(0x00, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00), 8, 300)
                    Thread.sleep(300)
                } catch (e: Exception) {
                    // That one went meanwhile
                }
            }
        }
        return true
    }

    /** Everything started again (asked for by hand on the Controller page). */
    fun restart(context: Context) {
        lent = false
        claimTries.clear()
        askedFor.clear()
        grantTried.clear()
        // (The on-screen notice stays once per plug-in: "Fix it" never brings it straight back)
        notWorkingSince.clear()
        asking = false
        toldAboutControl = false
        padFailures = 0
        main.removeCallbacks(stillLent)
        stop()
        val app = context.applicationContext
        main.postDelayed({ check(app) }, 1000)
    }

    // ------------------------------------------------------------------ reading the controller

    private class Running(val device: UsbDevice, val connection: UsbDeviceConnection, val iface: UsbInterface,
                          val input: UsbEndpoint, val output: UsbEndpoint?, val slot: Int,
                          /** An 8BitDo in its own mode (HID reports, translated), not Xbox mode. */
                          val hid: Boolean = false) {
        @Volatile var stopped = false
        var pad: TvShell.Stream? = null
        var thread: Thread? = null
        /** When its controller for Android was made (uptime ms). */
        @Volatile var padSince = 0L
        /** When the adapter last answered a heartbeat (uptime ms). */
        @Volatile var lastBeat = SystemClock.uptimeMillis()
        @Volatile var beating = false
        /** The adapter has taken a heartbeat at least once (one that never does isn't judged by it). */
        @Volatile var beatOk = false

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

    /** The lowest player number free (0 = player 1). */
    private fun freeSlot(): Int {
        val taken = running.values.map { it.slot }.toSet()
        return (0 until MAX_PADS).firstOrNull { it !in taken } ?: -1
    }

    private fun start(context: Context, usb: UsbManager, device: UsbDevice) {
        if (running.containsKey(device.deviceName) || lent) return
        val slot = freeSlot()
        if (slot < 0) {
            Log.w(TAG, "Xbox pad: already ${running.size} controllers; ${device.productName} is left out")
            return
        }
        val connection = usb.openDevice(device) ?: run {
            whyNot[device.deviceName] = R.string.controller_device_no_open
            return
        }
        var iface: UsbInterface? = null
        for (i in 0 until device.interfaceCount) {
            val f = device.getInterface(i)
            if (f.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC && f.interfaceSubclass == 93 && f.interfaceProtocol == 1) {
                iface = f
                break
            }
        }
        val hid = iface == null && isEightBitDoHid(device)
        if (hid) iface = hidInterface(device)
        // Xbox mode: a plain claim, never taken from another app (TunaReceive in a game) that has
        // it. An 8BitDo in its own mode: taken from Android's driver (which makes nothing of it),
        // only while no game has it (TunaReceive asks TunaHome to let go before it takes it)
        var claimed = iface != null && !lent && connection.claimInterface(iface, hid)
        if (!claimed && iface != null && !lent && !hid) {
            // Refused for a few seconds while no game has it (TunaReceive asks TunaHome to let go
            // first, and gives it back with word after): a driver on the TV holds it and makes
            // nothing of it (some adapters' firmware), so it's taken from that driver, as
            // TunaReceive does in a game
            val since = refusedSince.getOrPut(device.deviceName) { SystemClock.uptimeMillis() }
            if (SystemClock.uptimeMillis() - since > 3000) {
                claimed = connection.claimInterface(iface, true)
                Log.i(TAG, "Xbox pad: ${device.productName} held by a driver on the TV that does nothing with it; taken from it: $claimed")
            }
        }
        if (!claimed) {
            whyNot[device.deviceName] = if (iface == null) R.string.controller_device_no_open else R.string.controller_device_refused
            Log.w(TAG, "Xbox pad: couldn't take the controller (something else has it)")
            connection.close()
            // TunaReceive may still be letting go of it: a few more tries
            val tries = (claimTries[device.deviceName] ?: 0) + 1
            claimTries[device.deviceName] = tries
            // Every 2 seconds for a minute, then on each watchdog round: never given up on
            if (tries <= 30) retrySoon(context, 2000)
            return
        }
        claimTries.remove(device.deviceName)
        refusedSince.remove(device.deviceName)
        whyNot.remove(device.deviceName)
        if (iface == null) return
        var input: UsbEndpoint? = null
        var output: UsbEndpoint? = null
        for (i in 0 until iface.endpointCount) {
            val e = iface.getEndpoint(i)
            if (e.direction == UsbConstants.USB_DIR_IN && input == null) input = e
            if (e.direction == UsbConstants.USB_DIR_OUT && output == null) output = e
        }
        // (In its own mode the Xbox commands below mean nothing to it: no light, no heartbeat)
        if (hid) output = null
        if (input == null) {
            connection.releaseInterface(iface)
            connection.close()
            return
        }
        val r = Running(device, connection, iface, input, output, slot, hid)
        if (!hid) {
            // Windows' and Linux's Xbox 360 drivers send this when a controller starts; some adapters
            // (8BitDo's among them) say nothing until it arrives
            val dummy = ByteArray(20)
            connection.controlTransfer(UsbConstants.USB_DIR_IN or UsbConstants.USB_TYPE_VENDOR or 0x01, 0x01, 0x100, 0, dummy, dummy.size, 100)
        }
        // Its player's light (1 to 4); whether it takes it says whether heartbeats can be judged
        val lightTaken = output?.let { connection.bulkTransfer(it, byteArrayOf(0x01, 0x03, (0x06 + slot).toByte()), 3, 300) >= 0 } == true
        r.beatOk = lightTaken

        // None running yet: any controller of TunaHome's that Android still has is left over (from
        // before TunaHome restarted) and would sit there as a dead player 1, so it goes first
        if (running.isEmpty()) clearGhosts(context)
        val pad = openPad(context, slot)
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
        r.padSince = SystemClock.uptimeMillis()
        lastProblem = null
        // Everything in place before it counts as running (the watchdog looks at all of it)
        val thread = Thread({
            try {
                readLoop(context, r)
            } catch (e: Throwable) {
                Log.w(TAG, "Xbox pad: reading stopped", e)
                if (running.remove(device.deviceName, r)) r.stop()
            }
        }, "TunaHome Xbox pad ${slot + 1}")
        r.thread = thread
        running[device.deviceName] = r
        thread.start()
        Log.i(TAG, "Xbox pad: ${device.productName ?: device.deviceName} ${if (hid) "in its own mode" else "in Xbox mode"} now works as an Xbox 360 controller (player ${slot + 1})")
    }

    private fun readLoop(context: Context, r: Running) {
        val buffer = ByteArray(64)
        var last: ByteArray? = null
        // An 8BitDo in its own mode: its reports must be in 8BitDo's layout (checked on one at rest)
        var layoutOk = !r.hid
        var reports = 0
        var firstAt = 0L
        var first = ""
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
                        retrySoon(app, 1000)
                    }
                    break
                }
                continue
            }
            val x360: ByteArray
            if (r.hid) {
                if (!layoutOk) {
                    reports++
                    if (reports == 1) {
                        firstAt = SystemClock.uptimeMillis()
                        first = buffer.take(minOf(n, 20)).joinToString("") { String.format(java.util.Locale.ROOT, "%02x", it.toInt() and 0xff) }
                        Log.i(TAG, "Xbox pad: ${r.device.productName} (%04x) first report $first".format(r.device.productId))
                    }
                    if (XboxReport.eightBitDoAtRest(buffer, n)) {
                        layoutOk = true
                    } else {
                        if (reports >= 40 && SystemClock.uptimeMillis() - firstAt > 5000) {
                            // Five seconds and not one report in this layout: left alone, and what it
                            // sends kept for the Controller page, to be read and added
                            Log.w(TAG, "Xbox pad: ${r.device.productName} doesn't send 8BitDo's layout; leaving it")
                            rejectedHid.add(r.device.deviceName)
                            unknownReport = "%04x:%04x, %d bytes: %s".format(java.util.Locale.ROOT, r.device.vendorId, r.device.productId, n, first)
                            break
                        }
                        continue
                    }
                }
                x360 = XboxReport.fromEightBitDo(buffer, n) ?: continue
            } else {
                // Input reports: type 0, 20 bytes
                if (n < 14 || buffer[0].toInt() != 0x00 || buffer[1].toInt() != 0x14) continue
                x360 = buffer
            }
            lastInputAt = SystemClock.uptimeMillis()
            val report = XboxReport.hidReport(x360)
            if (last != null && report.contentEquals(last)) continue
            last = report
            val pad = r.pad
            if (pad == null || !pad.writeLine(XboxReport.reportJson(report))) {
                // The TV's hid tool ended: start it again once
                pad?.close()
                r.pad = openPad(context, r.slot)
                if (r.pad == null) break
                r.padSince = SystemClock.uptimeMillis()
                last = null
            }
        }
        if (running.remove(r.device.deviceName, r)) r.stop()
    }

    // ------------------------------------------------------------------ the controller Android sees

    /** The controller Android sees, made with the TV's hid tool: null if it can't be made. */
    private fun openPad(context: Context, slot: Int): TvShell.Stream? {
        val name = XboxReport.nameFor(slot)
        val before = padIds(name)
        val pad = TvShell.open(context, "hid -") ?: run {
            hidFailed = false
            return null
        }
        if (!pad.writeLine(XboxReport.registerJson(name))) {
            pad.close()
            return null
        }
        // Only once Android has the new controller (the hid tool may refuse, or end, quietly)
        val until = SystemClock.uptimeMillis() + 4000
        while (SystemClock.uptimeMillis() < until) {
            if (!pad.open) break
            if ((padIds(name) - before).isNotEmpty()) {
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

    /** All of Android's controllers that TunaHome made. */
    private fun ourPads(): List<Int> = InputDevice.getDeviceIds().filter { XboxReport.isOurs(InputDevice.getDevice(it)?.name) }

    /** Left-over controllers of TunaHome's ended (the TV's hid tool that made them is stopped). */
    private fun clearGhosts(context: Context) {
        if (ourPads().isEmpty()) return
        Log.i(TAG, "Xbox pad: ${ourPads().size} left-over controller(s) from before; removing them")
        TvShell.run(context, "pkill -f com.android.commands.hid")
        val until = SystemClock.uptimeMillis() + 3000
        while (ourPads().isNotEmpty() && SystemClock.uptimeMillis() < until) Thread.sleep(100)
        if (ourPads().isNotEmpty()) Log.w(TAG, "Xbox pad: left-over controllers still there")
    }

    /** Android's controllers of this name (the ones TunaHome made for that player). */
    private fun padIds(name: String): Set<Int> = InputDevice.getDeviceIds().filter {
        InputDevice.getDevice(it)?.name == name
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
