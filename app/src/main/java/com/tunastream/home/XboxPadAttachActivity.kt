package com.tunastream.home

import android.app.Activity
import android.os.Bundle

/**
 * Opened by Android when a controller in Xbox mode is plugged in (and at start-up while it is),
 * once TunaHome has been chosen with "Always": that choice is what lets TunaHome read it after
 * every restart without asking. Nothing to show; the controller just starts working.
 */
class XboxPadAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        XboxPad.check(this)
        finish()
    }
}
