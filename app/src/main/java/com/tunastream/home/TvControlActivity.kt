package com.tunastream.home

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import kotlin.concurrent.thread

/**
 * Letting TunaHome use the TV's debugging connection (see [TvShell]), once: what it's for, how to
 * turn Network debugging on, then the TV's own question, answered with "Always allow".
 */
class TvControlActivity : Activity() {
    private var staying = false

    override fun onCreate(savedInstanceState: Bundle?) {
        CrashLog.install(this)
        super.onCreate(savedInstanceState)
        thread(name = "TunaHome TV control") {
            val state = TvShell.state(this)
            runOnUiThread { if (!isFinishing) show(state) }
        }
    }

    private fun show(state: TvShell.State) {
        val builder = QuietDialog.Builder(this).setTitle(R.string.tv_control_title)
        if (state == TvShell.State.READY) {
            builder.setMessage(R.string.tv_control_ready)
                .setPositiveButton(R.string.tv_control_ok, null)
        } else {
            builder.setMessage(getText(R.string.tv_control_steps))
                .setPositiveButton(R.string.tv_control_connect) { _, _ ->
                    staying = true
                    connect()
                }
                .setNeutralButton(R.string.two_up_open_developer) { _, _ ->
                    try {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (e: Exception) {
                        Toast.makeText(this, R.string.two_up_no_developer, Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton(R.string.cancel, null)
        }
        builder.setOnDismissListener { if (!staying) finish() }.show()
    }

    private fun connect() {
        val app = applicationContext
        Toast.makeText(app, R.string.tv_control_look, Toast.LENGTH_LONG).show()
        thread(name = "TunaHome TV control") {
            val state = TvShell.ask(app)
            if (state == TvShell.State.READY) {
                TvControl.allowWindows(app)
            }
            runOnUiThread {
                Toast.makeText(app, when (state) {
                    TvShell.State.READY -> R.string.tv_control_done
                    TvShell.State.NO_DEBUGGING -> R.string.tv_control_no_debugging
                    TvShell.State.PAIRING_ONLY -> R.string.tv_control_pairing_only
                    TvShell.State.NOT_ALLOWED -> R.string.tv_control_not_allowed
                }, Toast.LENGTH_LONG).show()
                if (state == TvShell.State.READY) XboxPad.check(app)
                finish()
            }
        }
    }

    companion object {
        fun open(context: Context) {
            context.startActivity(Intent(context, TvControlActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
