package com.tunastream.home

import android.app.Application

/**
 * TunaHome itself, however it was started: by a screen, the Home button service, or a controller
 * or TV start-up message. A problem is noted from the first moment in all of them.
 */
class TunaHomeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        CrashLog.noteLastStop(this)
    }
}
