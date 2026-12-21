package com.tunastream.home

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/**
 * Said on screen when a controller in Xbox mode has been plugged in for a while and still
 * doesn't work: why, and one press to fix it (Control the TV, the USB question again, or
 * starting it again). Shown by [XboxPad]'s watchdog, once per plug-in.
 */
class ControllerProblemActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        CrashLog.install(this)
        super.onCreate(savedInstanceState)
        val state = XboxPad.state(this)
        val name = XboxPad.deviceName(this) ?: getString(R.string.controller_adapter)
        val message = when (state) {
            XboxPad.State.NEEDS_CONTROL -> getString(R.string.controller_needs_control, name)
            XboxPad.State.NO_USB_ACCESS -> getString(R.string.controller_no_usb, name)
            XboxPad.State.PAD_FAILED -> getString(R.string.controller_pad_failed, name)
            XboxPad.State.WORKING, XboxPad.State.IN_A_GAME, XboxPad.State.NONE, XboxPad.State.ANDROID_RUNS_IT -> {
                // Working after all (or gone): nothing to say
                finish()
                return
            }
            else -> getString(R.string.controller_problem_starting, name)
        }
        QuietDialog.Builder(this)
            .setTitle(R.string.controller_problem_title)
            .setMessage(message)
            .setPositiveButton(R.string.controller_problem_fix) { _, _ ->
                val app = applicationContext
                when (state) {
                    XboxPad.State.NEEDS_CONTROL -> {
                        TvControlActivity.open(this)
                    }
                    else -> {
                        XboxPad.restart(app)
                        Toast.makeText(app, R.string.controller_restarting, Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNeutralButton(R.string.controller_problem_page) { _, _ ->
                ControllerActivity.open(this)
            }
            .setNegativeButton(R.string.controller_problem_later, null)
            .setOnDismissListener { finish() }
            .show()
    }

    companion object {
        fun open(context: Context) {
            context.startActivity(Intent(context, ControllerProblemActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
