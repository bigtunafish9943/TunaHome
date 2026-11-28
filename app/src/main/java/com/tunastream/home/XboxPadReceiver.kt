package com.tunastream.home

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * TunaReceive asking for the controller for a game, and giving it back after. In the manifest,
 * so it's heard even when TunaHome's Home button service isn't running.
 */
class XboxPadReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            XboxPad.ACTION_LET_GO -> XboxPad.letGo(context)
            XboxPad.ACTION_TAKE_BACK -> XboxPad.takeBack(context, 1500)
        }
    }
}
