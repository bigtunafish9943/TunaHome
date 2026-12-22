package com.tunastream.home

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/**
 * The Controller page (TunaHome settings): what's plugged in and who runs it, the last button
 * pressed (so it's plain the TV hears it), a rumble test, starting it again, and a self-test
 * that checks every link from the controller to the TV and says which one, if any, is broken.
 */
class ControllerActivity : BaseActivity() {
    private lateinit var list: LinearLayout
    private val rows = ArrayList<View>()
    private var focusIndex = 0
    private val main = Handler(Looper.getMainLooper())
    private var lastPressed: String? = null
    private var control: TvShell.State? = null

    /** The page follows what happens (a game taking the controller, it coming back). */
    private var shownState: XboxPad.State? = null
    private val tick = object : Runnable {
        override fun run() {
            // Rebuilt only when something changed, so moving around the page isn't disturbed
            if (!isFinishing && XboxPad.state(this@ControllerActivity) != shownState) build()
            main.postDelayed(this, 3000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        list = findViewById(R.id.list)
        findViewById<TextView>(R.id.brandVersion)?.text = getString(R.string.version, BuildConfig.VERSION_NAME)
        findViewById<TextView>(R.id.pageTitle).setText(R.string.controller_title)
    }

    override fun onResume() {
        super.onResume()
        build()
        main.postDelayed(tick, 3000)
        thread(name = "TunaHome controller") {
            val state = TvShell.state(this)
            runOnUiThread {
                control = state
                if (!isFinishing) build()
            }
        }
    }

    override fun onPause() {
        main.removeCallbacks(tick)
        super.onPause()
    }

    private fun build() {
        list.removeAllViews()
        rows.clear()
        val state = XboxPad.state(this)
        shownState = state
        val name = XboxPad.deviceName(this) ?: getString(R.string.controller_adapter)
        row(getString(R.string.controller_title), when (state) {
            XboxPad.State.NONE -> getString(R.string.controller_none)
            XboxPad.State.ANDROID_RUNS_IT -> getString(R.string.controller_android_mode)
            XboxPad.State.WORKING -> getString(R.string.controller_working, name)
            XboxPad.State.IN_A_GAME -> getString(R.string.controller_in_game, name)
            XboxPad.State.NO_USB_ACCESS -> getString(R.string.controller_no_usb, name)
            XboxPad.State.NEEDS_CONTROL -> getString(R.string.controller_needs_control, name)
            XboxPad.State.PAD_FAILED -> getString(R.string.controller_pad_failed, name)
            XboxPad.State.STARTING -> getString(R.string.controller_starting, name)
        }) {
            when (state) {
                XboxPad.State.NEEDS_CONTROL -> TvControlActivity.open(this)
                XboxPad.State.PAD_FAILED -> {
                    XboxPad.restart(this)
                    Toast.makeText(this, R.string.controller_restarting, Toast.LENGTH_LONG).show()
                }
                // Asked again (TunaHome otherwise asks once per plug-in)
                XboxPad.State.NO_USB_ACCESS -> XboxPad.restart(this)
                else -> XboxPad.check(this)
            }
        }
        // Each controller plugged in, one row each, and what's happening to it
        for ((title, status) in XboxPad.describe(this)) row(title, status) { XboxPad.check(this) }
        row(getString(R.string.controller_last_pressed), lastPressed?.let { getString(R.string.controller_pressed, it) }
            ?: getString(R.string.controller_press_something)) {}
        row(getString(R.string.controller_self_test), getString(R.string.controller_self_test_summary)) { selfTest() }
        if (state == XboxPad.State.WORKING) {
            row(getString(R.string.controller_rumble), getString(R.string.controller_rumble_summary)) {
                if (!XboxPad.rumbleTest()) Toast.makeText(this, R.string.controller_rumble_cant, Toast.LENGTH_LONG).show()
            }
        }
        row(getString(R.string.controller_restart), getString(R.string.controller_restart_summary)) {
            XboxPad.restart(this)
            Toast.makeText(this, R.string.controller_restarting, Toast.LENGTH_LONG).show()
            main.postDelayed({ if (!isFinishing) build() }, 4000)
        }
        row(getString(R.string.tv_control_title), getString(when (control) {
            TvShell.State.READY -> R.string.two_up_app_control_on
            null -> R.string.controller_checking
            else -> R.string.controller_control_off
        })) { TvControlActivity.open(this) }
        row(getString(R.string.controller_modes), getString(R.string.controller_modes_summary)) {}
        (rows.getOrNull(focusIndex) ?: rows.firstOrNull())?.requestFocus()
    }

    // ------------------------------------------------------------------ the last button pressed

    private fun fromController(source: Int) =
        (source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && fromController(event.source)) {
            val who = event.device?.name ?: "?"
            lastPressed = "${KeyEvent.keyCodeToString(event.keyCode).removePrefix("KEYCODE_")} ($who)"
            rows.getOrNull(1)?.findViewById<TextView>(R.id.summary)?.text = getString(R.string.controller_pressed, lastPressed)
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (fromController(event.source)) {
            val moved = listOf(
                MotionEvent.AXIS_X to "Left stick", MotionEvent.AXIS_Y to "Left stick",
                MotionEvent.AXIS_Z to "Right stick", MotionEvent.AXIS_RZ to "Right stick",
                MotionEvent.AXIS_LTRIGGER to "Left trigger", MotionEvent.AXIS_RTRIGGER to "Right trigger",
            ).firstOrNull { Math.abs(event.getAxisValue(it.first)) > 0.5f }
            if (moved != null) {
                lastPressed = "${moved.second} (${event.device?.name ?: "?"})"
                rows.getOrNull(1)?.findViewById<TextView>(R.id.summary)?.text = getString(R.string.controller_pressed, lastPressed)
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

    // ------------------------------------------------------------------ the self-test

    private fun selfTest() {
        Toast.makeText(this, R.string.controller_testing, Toast.LENGTH_SHORT).show()
        val app = applicationContext
        thread(name = "TunaHome self-test") {
            val lines = SelfTest.run(app)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                QuietDialog.Builder(this)
                    .setTitle(R.string.controller_self_test)
                    .setMessage(lines.joinToString("\n"))
                    .setPositiveButton(R.string.tv_control_ok, null)
                    .show()
                build()
            }
        }
    }

    private fun row(title: String, summary: String, action: () -> Unit) {
        val view = layoutInflater.inflate(R.layout.item_setting, list, false)
        view.findViewById<TextView>(R.id.title).text = title
        view.findViewById<TextView>(R.id.summary).text = summary
        val index = rows.size
        view.setOnClickListener {
            focusIndex = index
            action()
        }
        view.setOnFocusChangeListener { _, focused -> if (focused) focusIndex = index }
        Look.styleText(view)
        list.addView(view)
        rows.add(view)
    }

    companion object {
        fun open(context: Context) {
            context.startActivity(Intent(context, ControllerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

/**
 * Every link from the controller to the TV, checked in order, each with ✓ or ✗ and what to do:
 * the adapter and its mode, USB access, the TV's debugging connection, the TV's hid tool (a test
 * controller is made and removed), the window helper, and TunaHome's controller itself.
 */
object SelfTest {
    fun run(context: Context): List<String> {
        val out = ArrayList<String>()
        fun ok(text: String) = out.add("✓ $text")
        fun bad(text: String) = out.add("✗ $text")
        val c = context

        // 1. The adapter
        val state = XboxPad.state(c)
        when (state) {
            XboxPad.State.NONE -> bad(c.getString(R.string.test_no_adapter))
            XboxPad.State.ANDROID_RUNS_IT -> ok(c.getString(R.string.test_android_mode))
            else -> ok(c.getString(R.string.test_xbox_mode, XboxPad.deviceName(c) ?: "?"))
        }
        val xbox = state != XboxPad.State.NONE && state != XboxPad.State.ANDROID_RUNS_IT
        if (xbox) {
            if (state == XboxPad.State.NO_USB_ACCESS) bad(c.getString(R.string.test_no_usb)) else ok(c.getString(R.string.test_usb))
        }

        // 2. The TV's debugging connection
        val shell = TvShell.state(c)
        if (shell == TvShell.State.READY) {
            ok(c.getString(R.string.test_control))
        } else {
            bad(c.getString(when (shell) {
                TvShell.State.NO_DEBUGGING -> R.string.tv_control_no_debugging
                TvShell.State.PAIRING_ONLY -> R.string.tv_control_pairing_only
                else -> R.string.test_control_not_allowed
            }))
        }

        if (shell == TvShell.State.READY) {
            // 3. The TV's hid tool can make controllers that Android sees: two at once, as for two
            // players, each its own (ids of their own too, or Android takes them for one, or for
            // the controller that's in use)
            val names = listOf("TunaHome self-test", "TunaHome self-test 2")
            val pads = ArrayList<TvShell.Stream>()
            var seen = 0
            try {
                names.forEachIndexed { i, name ->
                    val pad = TvShell.open(c, "hid -") ?: return@forEachIndexed
                    pads.add(pad)
                    pad.writeLine(XboxReport.registerJson(name, 91 + i))
                }
                val until = SystemClock.uptimeMillis() + 5000
                while (seen < names.size && SystemClock.uptimeMillis() < until) {
                    val now = InputDevice.getDeviceIds().toList().mapNotNull { InputDevice.getDevice(it)?.name }
                    seen = names.count { it in now }
                    if (seen < names.size) Thread.sleep(250)
                }
            } finally {
                pads.forEach { it.close() }
            }
            if (seen >= 1) ok(c.getString(R.string.test_hid)) else bad(c.getString(R.string.test_hid_failed))
            if (seen == names.size) ok(c.getString(R.string.test_two_pads)) else if (seen == 1) bad(c.getString(R.string.test_two_pads_failed))

            // 4. The window helper (Two at once)
            if (TvControl.tasks(c) != null) ok(c.getString(R.string.test_helper)) else bad(c.getString(R.string.test_helper_failed))
        }

        // 5. TunaHome's controller itself (watched by the Home button service: plugging in,
        // coming back after a game, starting again if it stops)
        if (xbox) {
            if (HomeButtonService.running != null) ok(c.getString(R.string.test_watch_on))
            else bad(c.getString(R.string.test_watch_off))
            when (XboxPad.state(c)) {
                XboxPad.State.WORKING -> {
                    val ago = XboxPad.lastInputAt.takeIf { it > 0 }?.let { (SystemClock.uptimeMillis() - it) / 1000 }
                    ok(if (ago != null) c.getString(R.string.test_pad_working_seen, ago) else c.getString(R.string.test_pad_working))
                    if (XboxPad.rumbleTest()) ok(c.getString(R.string.test_rumble_sent))
                }
                XboxPad.State.IN_A_GAME -> ok(c.getString(R.string.test_pad_in_game))
                else -> bad(c.getString(R.string.test_pad_not_running))
            }
        }
        val broken = out.count { it.startsWith("✗") }
        out.add("")
        out.add(if (broken == 0) c.getString(R.string.test_all_good) else c.getString(R.string.test_some_broken))
        return out
    }
}
