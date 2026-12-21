package com.tunastream.home

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * TunaReceive asking for the controller for a game, and giving it back after; the TV having
 * started, and TunaHome updated. In the manifest, so it's heard even when TunaHome's Home button
 * service isn't running.
 */
class XboxPadReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            XboxPad.ACTION_LET_GO -> XboxPad.letGo(context)
            XboxPad.ACTION_TAKE_BACK -> XboxPad.takeBack(context, 1500)
            // The TV has started, or TunaHome was just updated: the controller starts now,
            // without waiting for the Home button service
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val app = context.applicationContext
                XboxPad.check(app)
                // Once more when the TV's debugging connection has had time to come up
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ XboxPad.check(app) }, 8000)
            }
        }
    }
}
