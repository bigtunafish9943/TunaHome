package com.tunastream.home

import android.content.Context
import android.graphics.Rect
import android.util.Log

/**
 * What TunaHome can do through the TV's debugging shell ([TvShell]): other apps' windows (in a
 * window or full screen, where and how big, which is in front) through TunaHome's own helper
 * ([ShellTool]) running as the shell, and one app's sound on or off. Everything here waits on
 * the TV, so it's called off the main thread.
 */
object TvControl {
    private const val TAG = "TunaHome"

    /** Android's windowing modes. */
    const val FULL_SCREEN = 1
    const val WINDOW = 5

    class Task(val id: Int, val pkg: String, val mode: Int, val bounds: Rect, val visible: Boolean)

    private var helper: TvShell.Stream? = null
    private val lock = Any()

    /** The helper, started if it isn't running. */
    private fun helper(context: Context): TvShell.Stream? {
        helper?.let { if (it.open) return it }
        val apk = context.applicationInfo.sourceDir
        val started = TvShell.open(context.applicationContext,
            "CLASSPATH=$apk app_process /system/bin com.tunastream.home.ShellTool serve") ?: return null
        // It answers once it's up (the first start takes a moment)
        // (anything Android prints as it starts comes first, and is passed over)
        var up = started.writeLine("ping")
        if (up) {
            val until = android.os.SystemClock.uptimeMillis() + 8000
            up = false
            while (!up) {
                val left = until - android.os.SystemClock.uptimeMillis()
                if (left <= 0) break
                val line = started.readLine(left) ?: break
                up = line == "ok"
            }
        }
        if (!up) {
            Log.w(TAG, "TV control: the helper didn't start")
            started.close()
            return null
        }
        helper = started
        return started
    }

    /** One command to the helper; its answer lines (the last being "ok" or "error ..."), or null. */
    private fun ask(context: Context, command: String): List<String>? = synchronized(lock) {
        for (attempt in 0..1) {
            val h = helper(context) ?: return null
            if (!h.writeLine(command)) {
                h.close()
                continue
            }
            val lines = ArrayList<String>()
            while (true) {
                val line = h.readLine(6000)
                if (line == null) {
                    h.close()
                    break
                }
                lines.add(line)
                if (line == "ok" || line.startsWith("error")) {
                    if (line.startsWith("error")) Log.w(TAG, "TV control: $command: $line")
                    return lines
                }
            }
        }
        null
    }

    private fun done(answer: List<String>?) = answer?.lastOrNull() == "ok"

    /** The tasks on the screen, newest first; null when the TV can't be asked. */
    fun tasks(context: Context): List<Task>? {
        val answer = ask(context, "tasks") ?: return null
        if (!done(answer)) return null
        return parseTasks(answer)
    }

    /** The helper's "task ..." lines (anything else is passed over). */
    internal fun parseTasks(answer: List<String>): List<Task> {
        return answer.mapNotNull { line ->
            val p = line.split(' ')
            if (p.size < 9 || p[0] != "task") return@mapNotNull null
            try {
                Task(p[1].toInt(), p[2], p[3].toInt(), Rect(p[4].toInt(), p[5].toInt(), p[6].toInt(), p[7].toInt()), p[8] == "true")
            } catch (e: NumberFormatException) {
                null
            }
        }
    }

    /** The newest task of [pkg], if it's open. */
    fun taskOf(context: Context, pkg: String): Task? = tasks(context)?.firstOrNull { it.pkg == pkg }

    fun setMode(context: Context, taskId: Int, mode: Int, toFront: Boolean = true) =
        done(ask(context, "mode $taskId $mode" + if (toFront) "" else " back"))

    fun place(context: Context, taskId: Int, r: Rect) = done(ask(context, "place $taskId ${r.left} ${r.top} ${r.right} ${r.bottom}"))

    fun front(context: Context, taskId: Int) = done(ask(context, "front $taskId"))

    /** [top] stays on top where it can be seen while [focus], under it, gets the remote. */
    fun keepOnTop(context: Context, top: Int, focus: Int): Boolean {
        val answer = ask(context, "keep $top $focus")
        answer?.dropLast(1)?.forEach { Log.i(TAG, "TV control: keep: $it") }
        return done(answer)
    }

    /**
     * TunaHome may always use each controller adapter in Xbox mode that's plugged in, and is its
     * app: Android never asks about it again. The number given access, or null if the TV
     * can't be asked.
     */
    fun usbGrant(context: Context): Int? {
        val lines = ask(context, "usb-grant ${context.packageName} ${android.os.Process.myUid()}") ?: return null
        if (lines.lastOrNull() != "ok") return null
        return lines.count { it.startsWith("granted ") }.also { Log.i(TAG, "TV control: USB access for $it adapter(s)") }
    }

    /** The app whose window has the remote now (as the TV's window manager says), or null. */
    fun focusedPackage(context: Context): String? =
        ask(context, "focus")?.firstOrNull { it.startsWith("focus ") }?.removePrefix("focus ")?.trim()?.takeIf { it != "-" }

    /** Whether a window may take the remote (one kept on top by [keepOnTop] may not, until this). */
    fun focusable(context: Context, taskId: Int, on: Boolean) = done(ask(context, "focusable $taskId ${if (on) 1 else 0}"))

    /** An app's sound on or off (Android mutes everything it plays while off). Kept until changed. */
    fun setSound(context: Context, pkg: String, on: Boolean): Boolean {
        val mode = if (on) "allow" else "ignore"
        return TvShell.run(context, "appops set $pkg PLAY_AUDIO $mode") != null
    }

    /** The two developer settings windows need, turned on (they take effect at once). */
    fun allowWindows(context: Context): Boolean {
        keepAllowed(context)
        return TvShell.run(context,
            "settings put global enable_freeform_support 1",
            "settings put global force_resizable_activities 1") != null
    }

    /**
     * The TV stops forgetting TunaHome: Android 11 and later drop an allowed debugging key that
     * hasn't connected for 7 days ("Disable adb authorization timeout" in Developer options is
     * this setting). Done once, while connected; true when it's done.
     */
    fun keepAllowed(context: Context): Boolean {
        val p = Prefs.of(context)
        if (p.getBoolean(KEEP_ALLOWED, false)) return true
        val out = TvShell.run(context,
            "settings put global adb_allowed_connection_time 0",
            "settings get global adb_allowed_connection_time") ?: return false
        val done = out.getOrNull(1)?.trim() == "0"
        if (done) {
            p.edit().putBoolean(KEEP_ALLOWED, true).apply()
            Log.i(TAG, "TV control: the TV no longer forgets TunaHome after a week")
        }
        return done
    }
    private const val KEEP_ALLOWED = "tv_keep_allowed"

    /** The screen's own density (dots per inch, as Android counts them), or null when the TV can't be asked. */
    fun physicalDensity(context: Context): Int? {
        val out = TvShell.run(context, "wm density")?.firstOrNull() ?: return null
        return Regex("Physical density: (\\d+)").find(out)?.groupValues?.get(1)?.toIntOrNull()
    }

    /** Draws everything at [dpi] (smaller numbers: everything smaller), or back to the screen's own with null. */
    fun setDensity(context: Context, dpi: Int?): Boolean =
        TvShell.run(context, if (dpi == null) "wm density reset" else "wm density $dpi") != null

    fun stop() = synchronized(lock) {
        helper?.let {
            it.writeLine("quit")
            it.close()
        }
        helper = null
    }
}
