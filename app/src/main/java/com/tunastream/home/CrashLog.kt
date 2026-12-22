package com.tunastream.home

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Keeps a note of the last time TunaHome stopped with an error, so it can be read in Settings
 * (Updates, Last problem) and passed on, instead of needing a computer to read the TV's logs.
 * Nothing is sent anywhere.
 */
object CrashLog {
    private const val FILE = "last_problem.txt"
    private const val TIMES = "problem_times.txt"
    /** When the newest stop Android told of was, so each is only noted once. */
    private const val STOP_SEEN = "last_stop_seen.txt"
    private var installed = false

    fun install(context: Context) {
        if (installed) {
            return
        }
        installed = true
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                // When, for the safety net below (the last three times)
                val times = File(app.filesDir, TIMES)
                val kept = (if (times.exists()) times.readLines() else emptyList()).takeLast(2) +
                    System.currentTimeMillis().toString()
                times.writeText(kept.joinToString("\n"))
                write(app, System.currentTimeMillis(), "thread ${thread.name}", traceOf(error))
            } catch (e: Throwable) {
                // Nothing more to do: let Android handle it as usual
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /**
     * Whether TunaHome stopped with an error twice in the last three minutes. The Home button
     * service then lets the TV's own home screen open instead, so a TunaHome that keeps failing
     * can never leave the TV without a home screen.
     */
    fun failingLately(context: Context): Boolean = try {
        val file = File(context.filesDir, TIMES)
        val now = System.currentTimeMillis()
        file.exists() && file.readLines().mapNotNull { it.trim().toLongOrNull() }.count { now - it in 0..180_000 } >= 2
    } catch (e: Exception) {
        false
    }

    /**
     * A problem TunaHome caught and got past (nothing stopped), kept the same way so it can be
     * read in Settings and passed on.
     */
    fun note(context: Context, error: Throwable) {
        try {
            write(context, System.currentTimeMillis(), "caught and passed over (nothing stopped)", traceOf(error))
        } catch (e: Throwable) {
            // Nothing more to do
        }
    }

    private fun traceOf(error: Throwable) = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()

    private fun write(context: Context, at: Long, what: String, details: String) {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(at))
        File(context.filesDir, FILE).writeText(
            "TunaHome ${BuildConfig.VERSION_NAME} on ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n$time, $what\n\n$details"
        )
    }

    /**
     * The stops TunaHome can't note itself, because it's gone by then: Android ending it for not
     * answering, or a problem outside its own code. Android 11 and later keep a list; a new one
     * on it is noted the next time TunaHome starts.
     */
    fun noteLastStop(context: Context) {
        thread(name = "TunaHome last stop") {
            try {
                // In the TV's own log too, for a computer reading it
                read(context)?.lineSequence()?.drop(1)?.firstOrNull()?.let { Log.i("TunaHome", "Last problem on file: $it") }
                if (Build.VERSION.SDK_INT < 30) return@thread
                val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val stops = manager.getHistoricalProcessExitReasons(context.packageName, 0, 10)
                val newest = stops.maxOfOrNull { it.timestamp } ?: return@thread
                val seenFile = File(context.filesDir, STOP_SEEN)
                val seen = if (seenFile.exists()) seenFile.readText().trim().toLongOrNull() ?: 0 else 0
                if (newest <= seen) return@thread
                seenFile.writeText(newest.toString())
                val stop = stops.filter {
                    it.timestamp > seen && (it.reason == ApplicationExitInfo.REASON_ANR || it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE)
                }.maxByOrNull { it.timestamp } ?: return@thread
                // Something newer noted already counts for more
                val noted = File(context.filesDir, FILE)
                if (noted.exists() && noted.lastModified() >= stop.timestamp) return@thread
                val what = if (stop.reason == ApplicationExitInfo.REASON_ANR) "Android ended it for not answering" else "stopped outside its own code"
                write(context, stop.timestamp, what, "${stop.description ?: ""}\n\n${mainThreadOf(stop)}")
            } catch (e: Throwable) {
                Log.w("TunaHome", "Couldn't look up the last stop: $e")
            }
        }
    }

    /** What the main thread was doing, from Android's record of not answering. */
    @androidx.annotation.RequiresApi(30)
    private fun mainThreadOf(stop: ApplicationExitInfo): String {
        val input = stop.traceInputStream ?: return ""
        return input.bufferedReader().useLines { lines ->
            lines.dropWhile { !it.startsWith("\"main\"") }.takeWhile { it.isNotBlank() }.take(60).joinToString("\n")
        }
    }

    fun read(context: Context): String? {
        val file = File(context.filesDir, FILE)
        return if (file.exists()) file.readText() else null
    }

    fun clear(context: Context) {
        File(context.filesDir, FILE).delete()
    }
}
