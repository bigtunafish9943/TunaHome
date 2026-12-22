package com.tunastream.home

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import org.lsposed.hiddenapibypass.HiddenApiBypass
import kotlin.concurrent.thread

/**
 * Two at once: two of the TV's own apps on screen together, each in a window of its own, side by
 * side or one big and one small. Android has had windows like these since Android 7 (freeform
 * windows), but on a TV they stay off until two developer settings are turned on; TunaHome then
 * opens each app in its window, much as the Taskbar app does. Turning the settings off and
 * restarting the TV puts everything back to full screen.
 *
 * Whether a given app keeps playing while the other plays is up to that app: many pause when
 * another starts making sound, and some protected video may not show in a window.
 */
object TwoUp {
    private const val TAG = "TunaHome"

    /** Settings.Global.DEVELOPMENT_ENABLE_FREEFORM_WINDOWS_SUPPORT and ..._FORCE_RESIZABLE_ACTIVITIES */
    private const val FREEFORM = "enable_freeform_support"
    private const val RESIZABLE = "force_resizable_activities"

    /** WindowConfiguration.WINDOWING_MODE_FULLSCREEN and _FREEFORM */
    private const val MODE_FULLSCREEN = 1
    private const val MODE_FREEFORM = 5

    private const val FIRST = "two_up_first"
    private const val SECOND = "two_up_second"
    private const val LAYOUT = "two_up_layout"
    private const val SOUND = "two_up_sound"
    private const val ACTIVE = "two_up_active"
    private const val MUTED = "two_up_muted"
    private const val OWN = "two_up_own_"
    private const val CONTROL_OK = "two_up_control_ok"
    private const val FOCUS = "two_up_focus"
    private const val FIT = "two_up_fit"
    private const val DENSITY_SET = "two_up_density_set"
    /** When the TV last started, as of Two at once starting: a restart since means it's over. */
    private const val ACTIVE_BOOT = "two_up_active_boot"

    /** The first app big and the second small beside it, both the same size, or where they were put. */
    const val BIG_AND_SMALL = 0
    const val HALVES = 1
    const val OWN_PLACES = 2
    /** The first fills the screen and the second sits in a corner over it. */
    const val CORNER = 3

    private const val CORNER_PLACE = "two_up_corner_place"
    private const val CORNER_SIZE = "two_up_corner_size"
    /** The corner window where it was put by hand (cleared when a corner or size is chosen). */
    private const val CORNER_OWN = "two_up_corner_own"
    /** Share of the screen's width for the corner window: small, medium, large. */
    private val CORNER_WIDTHS = floatArrayOf(0.25f, 0.33f, 0.45f)

    fun cornerPlace(context: Context): Int = Prefs.of(context).getInt(CORNER_PLACE, 0)
    fun cornerSize(context: Context): Int = Prefs.of(context).getInt(CORNER_SIZE, 1)

    fun setCorner(context: Context, place: Int = cornerPlace(context), size: Int = cornerSize(context)) {
        Prefs.of(context).edit().putInt(CORNER_PLACE, place.coerceIn(0, 3)).putInt(CORNER_SIZE, size.coerceIn(0, 2))
            .putInt(LAYOUT, CORNER).remove(CORNER_OWN).apply()
        val app = context.applicationContext
        worker.execute { if (active(app)) applyPlaces(app) }
    }

    /** Sound from both, only the first, or only the second. */
    const val SOUND_BOTH = 0
    const val SOUND_FIRST = 1
    const val SOUND_SECOND = 2
    /** Sound from whichever has the remote (the default): it moves when the remote does. */
    const val SOUND_FOLLOW = 3

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    /**
     * Two at once's work with the TV, one step at a time. A step that goes wrong (the TV
     * answering something unexpected) is noted and passed over: it never stops TunaHome.
     */
    private val worker = object : java.util.concurrent.Executor {
        private val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        override fun execute(step: Runnable) = pool.execute {
            try {
                step.run()
            } catch (e: Throwable) {
                Log.e(TAG, "Two at once: a step went wrong", e)
                HomeButtonService.running?.let { CrashLog.note(it, e) }
            }
        }
    }

    private fun global(context: Context, key: String): Boolean = try {
        Settings.Global.getInt(context.contentResolver, key, 0) != 0
    } catch (e: Exception) {
        false
    }

    /** The two settings are on (and Android is new enough). */
    fun ready(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 28 && global(context, FREEFORM) && global(context, RESIZABLE)

    fun first(context: Context): String? = Prefs.of(context).getString(FIRST, null)
    fun second(context: Context): String? = Prefs.of(context).getString(SECOND, null)
    fun layout(context: Context): Int = Prefs.of(context).getInt(LAYOUT, BIG_AND_SMALL)
    fun sound(context: Context): Int = Prefs.of(context).getInt(SOUND, SOUND_FOLLOW)

    /** Which of the two has the remote (0 the first, 1 the second), as far as TunaHome knows. */
    fun remoteAt(context: Context): Int = Prefs.of(context).getInt(FOCUS, 0)

    /** The sound choice as it works out now: both, the first only, or the second only. */
    fun soundNow(context: Context): Int = when (val chosen = sound(context)) {
        SOUND_FOLLOW -> if (remoteAt(context) == 0) SOUND_FIRST else SOUND_SECOND
        else -> chosen
    }
    fun active(context: Context): Boolean = Prefs.of(context).getBoolean(ACTIVE, false)

    /**
     * Whether TunaHome could use the TV's debugging connection the last time it looked (it's
     * checked off the main thread whenever Two at once is used; this is for choices on the main one).
     */
    fun controlled(context: Context): Boolean = Prefs.of(context).getBoolean(CONTROL_OK, false)

    /** Asks the TV (off the main thread) and remembers the answer. */
    fun checkControl(context: Context): Boolean {
        val ok = TvShell.state(context) == TvShell.State.READY
        Prefs.of(context).edit().putBoolean(CONTROL_OK, ok).apply()
        return ok
    }

    fun save(context: Context, first: String, second: String, layout: Int) {
        Prefs.of(context).edit().putString(FIRST, first).putString(SECOND, second).putInt(LAYOUT, layout).apply()
    }

    /** All of a saved pair's choices at once (nothing on screen changes until it's started). */
    fun save(context: Context, pair: TwoUpApp.Pair2) {
        save(context, pair.first, pair.second, pair.layout)
        val edit = Prefs.of(context).edit().putInt(SOUND, pair.sound)
        if (pair.layout == CORNER) {
            edit.putInt(CORNER_PLACE, pair.cornerPlace.coerceIn(0, 3)).putInt(CORNER_SIZE, pair.cornerSize.coerceIn(0, 2)).remove(CORNER_OWN)
        }
        edit.apply()
    }

    fun label(context: Context, pkg: String?): String = try {
        val pm = context.packageManager
        pm.getApplicationInfo(pkg ?: "", 0).loadLabel(pm).toString()
    } catch (e: Exception) {
        pkg ?: "?"
    }

    /** Apps that can be opened, by name. */
    fun apps(context: Context): List<Pair<String, String>> {
        val pm = context.packageManager
        val found = LinkedHashMap<String, String>()
        for (category in listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)) {
            try {
                pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(category), 0).forEach {
                    val pkg = it.activityInfo.packageName
                    if (pkg != context.packageName && pkg !in found) found[pkg] = it.loadLabel(pm).toString()
                }
            } catch (e: Exception) {
                // That kind can't be listed
            }
        }
        return found.entries.map { it.key to it.value }.sortedBy { it.second.lowercase() }
    }

    fun screen(context: Context): Rect {
        val size = Point()
        @Suppress("DEPRECATION")
        (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealSize(size)
        return Rect(0, 0, size.x, size.y)
    }

    /** Where each window goes: 16:9 windows that don't overlap, so neither hides the other. */
    fun bounds(context: Context, layout: Int): Pair<Rect, Rect> {
        val s = screen(context)
        val w = s.width()
        val h = s.height()
        val gap = w / 80
        return if (layout == HALVES) {
            val ww = (w - gap) / 2
            val wh = ww * 9 / 16
            val top = (h - wh) / 2
            Rect(0, top, ww, top + wh) to Rect(w - ww, top, w, top + wh)
        } else {
            val bw = w * 7 / 10
            val bh = bw * 9 / 16
            val top = (h - bh) / 2
            val sw = w - bw - gap
            val sh = sw * 9 / 16
            Rect(0, top, bw, top + bh) to Rect(w - sw, top, w, top + sh)
        }
    }

    /** Where window [which] (0 the first, 1 the second) is meant to be now. */
    fun boundsOf(context: Context, which: Int): Rect {
        val layout = layout(context)
        if (layout == CORNER) {
            val s = screen(context)
            if (which == 0) return s
            Prefs.of(context).getString(CORNER_OWN, null)?.split(',')?.mapNotNull { it.toIntOrNull() }
                ?.takeIf { it.size == 4 }?.let { return Rect(it[0], it[1], it[2], it[3]) }
            val w = (s.width() * CORNER_WIDTHS[cornerSize(context).coerceIn(0, 2)]).toInt()
            val h = w * 9 / 16
            val m = s.width() / 40
            return when (cornerPlace(context)) {
                1 -> Rect(m, m, m + w, m + h)
                2 -> Rect(s.width() - m - w, s.height() - m - h, s.width() - m, s.height() - m)
                3 -> Rect(m, s.height() - m - h, m + w, s.height() - m)
                else -> Rect(s.width() - m - w, m, s.width() - m, m + h)
            }
        }
        val (a, b) = bounds(context, if (layout == HALVES) HALVES else BIG_AND_SMALL)
        val planned = if (which == 0) a else b
        if (layout != OWN_PLACES) return planned
        val own = Prefs.of(context).getString(OWN + which, null)?.split(',')?.mapNotNull { it.toIntOrNull() }
        return if (own != null && own.size == 4) Rect(own[0], own[1], own[2], own[3]) else planned
    }

    private fun options(mode: Int, bounds: Rect?): Bundle? {
        val options = ActivityOptions.makeBasic()
        try {
            HiddenApiBypass.invoke(ActivityOptions::class.java, options, "setLaunchWindowingMode", mode)
        } catch (e: Throwable) {
            Log.w(TAG, "Two at once: no windowing mode: $e")
            return null
        }
        if (bounds != null) options.setLaunchBounds(bounds)
        return options.toBundle()
    }

    // ------------------------------------------------------------------ with the TV's debugging connection

    /** Opens [pkg] the ordinary way and waits for its window to be there; its task, or null. */
    private fun openAndFind(context: Context, pkg: String): TvControl.Task? {
        TvControl.taskOf(context, pkg)?.let { return it }
        val pm = context.packageManager
        val intent = (pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg)) ?: return null
        try {
            // The Home button service may open apps while TunaHome isn't in front
            (HomeButtonService.running ?: context).startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            return null
        }
        repeat(20) {
            Thread.sleep(300)
            TvControl.taskOf(context, pkg)?.let { return it }
        }
        return null
    }

    private fun failed(context: Context, pkg: String) = main.post {
        Toast.makeText(context, context.getString(R.string.open_failed, label(context, pkg)), Toast.LENGTH_LONG).show()
    }

    /** Both apps in their windows, open or not, then the sound as chosen; false if the TV can't be controlled. */
    private fun startControlled(context: Context, first: String, second: String): Boolean {
        if (!checkControl(context)) return false
        if (!ready(context)) TvControl.allowWindows(context)
        // Windows of any other apps (two started before these, a saved pair replaced) go back
        // full screen, behind, with their sound
        TvControl.tasks(context)?.filter { it.mode == TvControl.WINDOW && it.pkg != first && it.pkg != second }?.forEach {
            TvControl.setMode(context, it.id, TvControl.FULL_SCREEN, toFront = false)
            TvControl.setSound(context, it.pkg, true)
        }
        allFocusable(context)
        // The size first, so each app lays itself out once
        applyFit(context)
        val corner = layout(context) == CORNER
        val placed = ArrayList<Int>()
        // In a corner: the big one first, so the corner one ends on top (with the remote)
        val order = if (corner) listOf(0 to first, 1 to second) else listOf(1 to second, 0 to first)
        for ((which, pkg) in order) {
            val task = openAndFind(context, pkg)
            if (task == null) {
                failed(context, pkg)
                continue
            }
            putInPlace(context, task, which)
            placed.add(task.id)
        }
        if (placed.isEmpty()) {
            // Neither opened (said already): the TV's size and sound as they were
            Prefs.of(context).edit().putBoolean(ACTIVE, false).apply()
            unmuteAll(context)
            resetSize(context)
            return true
        }
        // The last one placed gets the remote (the first, or in a corner the corner one)
        placed.lastOrNull()?.let { TvControl.front(context, it) }
        settle(context)
        if (!corner) placed.lastOrNull()?.let { TvControl.front(context, it) }
        Prefs.of(context).edit().putBoolean(ACTIVE, true).putLong(ACTIVE_BOOT, bootMinute())
            .putInt(FOCUS, if (corner) 1 else 0).apply()
        applySound(context)
        return true
    }

    /** Whether each app is drawn as if full screen and shrunk to its window (the TV's density lowered). */
    fun fit(context: Context): Boolean = Prefs.of(context).getBoolean(FIT, true)

    fun setFit(context: Context, on: Boolean) {
        Prefs.of(context).edit().putBoolean(FIT, on).apply()
        val app = context.applicationContext
        worker.execute { if (active(app)) applyFit(app) else resetSize(app) }
    }

    /**
     * Apps lay themselves out for the room their window gives them, and a TV app in half the
     * screen has half the room it was made for, so its menus spill out. With the whole TV drawn
     * at a lower density, the bigger window gets as much room as a whole screen had: each app
     * looks like itself, made smaller. Put back when Two at once ends (off the main thread).
     */
    private fun applyFit(context: Context) {
        if (!fit(context)) {
            resetSize(context)
            return
        }
        val physical = TvControl.physicalDensity(context) ?: return
        val screen = screen(context)
        // In a corner the corner app is the one that needs room (the big one keeps it, drawn
        // smaller, but not less than half size); otherwise the bigger window gets a whole screen's
        val corner = layout(context) == CORNER
        val widest = if (corner) boundsOf(context, 1).width() else maxOf(boundsOf(context, 0).width(), boundsOf(context, 1).width())
        val share = (widest.toFloat() / screen.width()).let { if (corner) maxOf(it, 0.5f) else it }
        if (share >= 0.95f) {
            resetSize(context)
            return
        }
        val dpi = (Math.round(physical * share / 8f) * 8).coerceIn(120, physical)
        if (TvControl.setDensity(context, dpi)) {
            Prefs.of(context).edit().putBoolean(DENSITY_SET, true).apply()
            Log.i(TAG, "Two at once: drawn at $dpi dpi (the screen's own is $physical) so the apps fit their windows")
        }
    }

    /** The TV's own size back, if Two at once changed it (off the main thread). */
    fun resetSize(context: Context) {
        if (!Prefs.of(context).getBoolean(DENSITY_SET, false)) return
        if (TvControl.setDensity(context, null)) {
            Prefs.of(context).edit().putBoolean(DENSITY_SET, false).apply()
        }
    }

    /** By hand (the Two at once app): the TV's own size back, whatever set it. */
    fun resetSizeNow(context: Context) {
        val app = context.applicationContext
        worker.execute {
            if (TvControl.setDensity(app, null)) {
                Prefs.of(app).edit().putBoolean(DENSITY_SET, false).apply()
                main.post { Toast.makeText(app, R.string.two_up_size_reset_done, Toast.LENGTH_LONG).show() }
            }
        }
    }

    /** After a window was moved or resized by hand: the fit follows its new size. */
    fun refit(context: Context) {
        val app = context.applicationContext
        worker.execute { if (active(app)) applyFit(app) }
    }

    /** One app where its layout puts it: in its window, or (the big one in a corner layout) full screen. */
    private fun putInPlace(context: Context, task: TvControl.Task, which: Int) {
        if (layout(context) == CORNER && which == 0) {
            // To the front, not the back (the back is behind the home screen too); the corner
            // one is brought over it straight after
            if (task.mode != TvControl.FULL_SCREEN) TvControl.setMode(context, task.id, TvControl.FULL_SCREEN)
            return
        }
        if (task.mode != TvControl.WINDOW) TvControl.setMode(context, task.id, TvControl.WINDOW)
        TvControl.place(context, task.id, boundsOf(context, which))
    }

    /**
     * Looks again a moment after windows were placed, and puts right any that isn't where it
     * should be: Android can drop a move made while another app is still changing over.
     */
    private fun settle(context: Context) {
        for (attempt in 0..2) {
            Thread.sleep(600)
            val tasks = TvControl.tasks(context) ?: return
            var moved = false
            for ((which, pkg) in listOf(0 to first(context), 1 to second(context))) {
                val task = tasks.firstOrNull { it.pkg == pkg } ?: continue
                val full = layout(context) == CORNER && which == 0
                val right = if (full) task.mode == TvControl.FULL_SCREEN
                else task.mode == TvControl.WINDOW && near(task.bounds, boundsOf(context, which))
                if (!right) {
                    Log.i(TAG, "Two at once: $pkg wasn't in its place yet; placing it again")
                    putInPlace(context, task, which)
                    moved = true
                }
            }
            if (!moved) return
            if (layout(context) == CORNER) TvControl.tasks(context)?.firstOrNull { it.pkg == second(context) }?.let { TvControl.front(context, it.id) }
        }
    }

    /** Within a few dots: Android may round a window's edges, and placing it again would only restart the app. */
    private fun near(a: Rect, b: Rect) = Math.abs(a.left - b.left) <= 8 && Math.abs(a.top - b.top) <= 8 &&
        Math.abs(a.right - b.right) <= 8 && Math.abs(a.bottom - b.bottom) <= 8

    /** Puts both windows where the layout says (or where they were put). */
    private fun applyPlaces(context: Context) {
        allFocusable(context)
        applyFit(context)
        val tasks = TvControl.tasks(context) ?: return
        var corner: TvControl.Task? = null
        for ((which, pkg) in listOf(0 to first(context), 1 to second(context))) {
            // One that has closed (or stopped) since is opened again in its place
            val task = tasks.firstOrNull { it.pkg == pkg } ?: pkg?.let { openAndFind(context, it) } ?: continue
            putInPlace(context, task, which)
            if (which == 1) corner = task
        }
        // In a corner: the corner one on top
        if (layout(context) == CORNER) corner?.let { TvControl.front(context, it.id) }
        settle(context)
    }

    private fun applySound(context: Context) {
        val a = first(context) ?: return
        val b = second(context) ?: return
        val sound = soundNow(context)
        // An app of the pair before these gets its sound back (tried again later if it can't now)
        val muted = HashSet<String>()
        Prefs.of(context).getStringSet(MUTED, emptySet())?.filter { it != a && it != b }?.forEach {
            if (!TvControl.setSound(context, it, true)) muted.add(it)
        }
        TvControl.setSound(context, a, sound != SOUND_SECOND)
        if (sound == SOUND_SECOND) muted.add(a)
        TvControl.setSound(context, b, sound != SOUND_FIRST)
        if (sound == SOUND_FIRST) muted.add(b)
        Prefs.of(context).edit().putStringSet(MUTED, muted).apply()
    }

    /** Every app TunaHome muted gets its sound back (Two at once off, or found off at start-up). */
    fun unmuteAll(context: Context) {
        val muted = Prefs.of(context).getStringSet(MUTED, emptySet()) ?: emptySet()
        if (muted.isEmpty()) return
        val left = HashSet<String>()
        for (pkg in muted) if (!TvControl.setSound(context, pkg, true)) left.add(pkg)
        Prefs.of(context).edit().putStringSet(MUTED, left).apply()
    }

    /** Come and go over everything without being an app the viewer opened (voice search, the TV's own pop-ups). */
    private val PASSING = setOf("com.android.systemui", "android", "com.google.android.katniss",
        "com.google.android.apps.mediashell", "com.android.vending.billing")

    /**
     * Something came to the front. While Two at once is on, an app other than its two (and
     * TunaHome itself) means the viewer has moved on: Two at once ends, so that app isn't left
     * drawn small, and the two go back full screen behind it with their sound.
     */
    fun frontApp(context: Context, pkg: String) {
        if (pkg == context.packageName) endIfBothClosed(context)
        if (!active(context) || pkg == context.packageName || pkg == first(context) || pkg == second(context) || pkg in PASSING) return
        val pm = context.packageManager
        val anApp = try {
            pm.getLeanbackLaunchIntentForPackage(pkg) != null || pm.getLaunchIntentForPackage(pkg) != null
        } catch (e: Exception) {
            false
        }
        if (!anApp) return
        val app = context.applicationContext
        worker.execute {
            if (!active(app) || pkg == first(app) || pkg == second(app)) return@execute
            // An app being put away (its place taken by another) says it came up as well: only
            // one that's really in front counts
            if (oneOfTheTwoHasRemote(app)) return@execute
            Log.i(TAG, "Two at once: $pkg opened on top; ending Two at once")
            Prefs.of(app).edit().putBoolean(ACTIVE, false).apply()
            if (checkControl(app)) endControlled(app, pkg)
        }
    }

    /** As the TV says, looked at twice (the remote may just be on its way to another app). */
    private fun oneOfTheTwoHasRemote(context: Context): Boolean {
        for (look in 0..1) {
            if (look > 0) Thread.sleep(700)
            val now = TvControl.focusedPackage(context) ?: return false
            if (now != first(context) && now != second(context)) return false
        }
        return true
    }

    @Volatile private var lookingIfClosed = false

    /**
     * TunaHome is in front while Two at once is on: if neither of its apps is open any more
     * (both closed, or stopped by themselves), it's over, and the TV's size and sound go back.
     */
    private fun endIfBothClosed(context: Context) {
        if (!active(context) || lookingIfClosed) return
        lookingIfClosed = true
        val app = context.applicationContext
        main.postDelayed({
            worker.execute {
                try {
                    if (!active(app)) return@execute
                    // (null: the TV can't be asked, which says nothing about the apps)
                    val tasks = TvControl.tasks(app) ?: return@execute
                    if (tasks.any { it.pkg == first(app) || it.pkg == second(app) }) return@execute
                    Log.i(TAG, "Two at once: both apps have closed; ending Two at once")
                    Prefs.of(app).edit().putBoolean(ACTIVE, false).apply()
                    unmuteAll(app)
                    resetSize(app)
                } finally {
                    lookingIfClosed = false
                }
            }
        }, 2000)
    }

    /** At start-up: an app muted for Two at once that is no longer on gets its sound back. */
    fun tidyUp(context: Context) {
        // The TV restarted while it was on: the windows are gone, but the size and the muting
        // stay until put back
        val p = Prefs.of(context)
        if (active(context) && Math.abs(p.getLong(ACTIVE_BOOT, 0) - bootMinute()) > 1) {
            p.edit().putBoolean(ACTIVE, false).apply()
        }
        if (active(context)) return
        val app = context.applicationContext
        val p2 = Prefs.of(app)
        val muted = p2.getStringSet(MUTED, emptySet())?.isNotEmpty() == true
        if (!muted && !p2.getBoolean(DENSITY_SET, false)) return
        // Just after the TV starts its debugging connection may not answer yet: a couple of minutes' tries
        thread(name = "TunaHome two at once tidy") {
            repeat(12) {
                if (TvShell.state(app) == TvShell.State.READY) {
                    worker.execute {
                        unmuteAll(app)
                        resetSize(app)
                    }
                    return@thread
                }
                Thread.sleep(10_000)
            }
        }
    }

    /** Which one has the sound; kept for next time. */
    fun setSound(context: Context, sound: Int) {
        Prefs.of(context).edit().putInt(SOUND, sound).apply()
        val app = context.applicationContext
        worker.execute { if (active(app)) applySound(app) }
    }

    fun setLayout(context: Context, layout: Int) {
        Prefs.of(context).edit().putInt(LAYOUT, layout).apply()
        val app = context.applicationContext
        worker.execute { if (active(app)) applyPlaces(app) }
    }

    /** The two swap places (and the remote and sound go with the apps). */
    fun swap(context: Context) {
        val p = Prefs.of(context)
        val a = first(context) ?: return
        val b = second(context) ?: return
        val ownA = p.getString(OWN + 0, null)
        val ownB = p.getString(OWN + 1, null)
        val sound = when (sound(context)) {
            SOUND_FIRST -> SOUND_SECOND
            SOUND_SECOND -> SOUND_FIRST
            else -> sound(context)
        }
        p.edit().putString(FIRST, b).putString(SECOND, a).putString(OWN + 0, ownB).putString(OWN + 1, ownA)
            .putInt(SOUND, sound).putInt(FOCUS, 1 - remoteAt(context)).apply()
        val app = context.applicationContext
        worker.execute {
            if (active(app)) {
                applyPlaces(app)
                applySound(app)
            }
        }
    }

    /**
     * A different app for window [which] (0 the first, 1 the second). While Two at once is on,
     * the new one takes the window, and the one it replaces goes back full screen, behind,
     * with its sound.
     */
    fun choose(context: Context, which: Int, pkg: String) {
        val old = if (which == 0) first(context) else second(context)
        Prefs.of(context).edit().putString(if (which == 0) FIRST else SECOND, pkg).apply()
        if (old == pkg || !active(context)) return
        val app = context.applicationContext
        worker.execute {
            if (!checkControl(app)) return@execute
            val a = first(app) ?: return@execute
            val b = second(app) ?: return@execute
            if (old != null && old != a && old != b) {
                TvControl.taskOf(app, old)?.let { TvControl.setMode(app, it.id, TvControl.FULL_SCREEN, toFront = false) }
                TvControl.setSound(app, old, true)
            }
            startControlled(app, a, b)
        }
    }

    // ------------------------------------------------------------------ one press each (the phone remote)

    /** The two chosen apps started (a note if none are chosen yet). */
    fun startChosen(context: Context) {
        val a = first(context)
        val b = second(context)
        if (a == null || b == null) {
            main.post { Toast.makeText(context, R.string.two_up_app_choose_first, Toast.LENGTH_LONG).show() }
            return
        }
        start(context, a, b, layout(context), notReady = {
            Toast.makeText(context, R.string.two_up_not_ready_short, Toast.LENGTH_LONG).show()
        })
    }

    private fun say(context: Context, text: String) = main.post { Toast.makeText(context, text, Toast.LENGTH_SHORT).show() }

    /** One big and one small, side by side, where they were put, in a corner, and round again. */
    fun nextLayout(context: Context) {
        val next = (layout(context) + 1) % 4
        if (next == CORNER) setCorner(context) else setLayout(context, next)
        val names = context.resources.getStringArray(R.array.two_up_layouts)
        say(context, context.getString(R.string.two_up_layout, names[next]))
    }

    /** Both, the first only, the second only, and round again. */
    fun nextSound(context: Context) {
        val next = if (sound(context) == SOUND_FOLLOW) SOUND_BOTH else if (sound(context) == SOUND_SECOND) SOUND_FOLLOW else sound(context) + 1
        setSound(context, next)
        val a = label(context, first(context))
        val b = label(context, second(context))
        say(context, context.getString(R.string.two_up_sound, when (next) {
            SOUND_FIRST -> context.getString(R.string.two_up_sound_only, a)
            SOUND_SECOND -> context.getString(R.string.two_up_sound_only, b)
            SOUND_FOLLOW -> context.getString(R.string.two_up_sound_follow)
            else -> context.getString(R.string.two_up_sound_both)
        }))
    }

    /**
     * The sound to the other one: from the one that has it to the one that hasn't (from both:
     * to the one without the remote). It then stays there until changed, the remote or not.
     */
    fun swapSound(context: Context) {
        val next = when (soundNow(context)) {
            SOUND_FIRST -> SOUND_SECOND
            SOUND_SECOND -> SOUND_FIRST
            else -> if (remoteAt(context) == 0) SOUND_SECOND else SOUND_FIRST
        }
        setSound(context, next)
        val name = label(context, if (next == SOUND_FIRST) first(context) else second(context))
        say(context, context.getString(R.string.two_up_sound, context.getString(R.string.two_up_sound_only, name)))
    }

    /** The corner window to the next corner (in a corner layout; it becomes one if it isn't). */
    fun nextCorner(context: Context) {
        val next = if (layout(context) == CORNER) (cornerPlace(context) + 1) % 4 else cornerPlace(context)
        setCorner(context, place = next)
        say(context, context.resources.getStringArray(R.array.site_corner_places)[next])
    }

    /** Window [which] moved or resized with the remote: there it stays (off the main thread). */
    fun place(context: Context, which: Int, r: Rect) {
        val p = Prefs.of(context)
        if (layout(context) == CORNER) {
            // The corner window, moved or resized by hand: still a corner layout, in its new place
            if (which != 1) return
            p.edit().putString(CORNER_OWN, "${r.left},${r.top},${r.right},${r.bottom}").apply()
            val task = TvControl.taskOf(context, second(context) ?: return) ?: return
            TvControl.place(context, task.id, r)
            return
        }
        if (layout(context) != OWN_PLACES) {
            // The other window keeps the place it has now
            val other = 1 - which
            val keep = boundsOf(context, other)
            p.edit().putString(OWN + other, "${keep.left},${keep.top},${keep.right},${keep.bottom}").putInt(LAYOUT, OWN_PLACES).apply()
        }
        p.edit().putString(OWN + which, "${r.left},${r.top},${r.right},${r.bottom}").apply()
        val pkg = (if (which == 0) first(context) else second(context)) ?: return
        val task = TvControl.taskOf(context, pkg) ?: return
        TvControl.place(context, task.id, r)
    }

    // ------------------------------------------------------------------ without it: opening apps in windows

    /** Apps TunaHome put in a window, until they're opened full screen again, and since when. */
    private const val WINDOWED = "two_up_windowed"
    private const val WINDOWED_BOOT = "two_up_windowed_boot"

    /** When the TV last started, to the nearest minute: a restart puts every app back full screen. */
    private fun bootMinute(): Long = (System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()) / 60_000

    private fun windowed(context: Context): MutableSet<String> {
        val prefs = Prefs.of(context)
        if (Math.abs(prefs.getLong(WINDOWED_BOOT, 0) - bootMinute()) > 1) return HashSet()
        return HashSet(prefs.getStringSet(WINDOWED, emptySet()) ?: emptySet())
    }

    private fun setWindowed(context: Context, pkgs: Set<String>) {
        Prefs.of(context).edit().putStringSet(WINDOWED, pkgs).putLong(WINDOWED_BOOT, bootMinute()).apply()
    }

    /**
     * Opening one of Two at once's apps from TunaHome brings it back full screen. With the TV's
     * debugging connection its own window simply goes full screen (with its sound back); without
     * it, a new copy of it opens full screen, except for an app that allows only one copy, which
     * stays in its window until it's closed (the toast says). True when it was taken care of.
     */
    fun takeBack(context: Context, pkg: String): Boolean {
        val app = context.applicationContext
        if (controlled(app) && (active(app) || pkg in (Prefs.of(app).getStringSet(MUTED, emptySet()) ?: emptySet()))) {
            if (pkg != first(app) && pkg != second(app)) return false
            worker.execute {
                if (!endControlled(app, pkg)) main.post { openNormally(app, pkg) }
            }
            return true
        }
        val set = windowed(context)
        if (pkg !in set) return false
        // Off the list either way: it's dealt with here, or said once, never at every opening
        set.remove(pkg)
        setWindowed(app, set)
        if (controlled(app)) {
            // TunaHome can see for itself: if it really is still in a window it goes full screen,
            // and otherwise it's opened the ordinary way, with nothing said
            worker.execute {
                val task = TvControl.taskOf(app, pkg)
                if (task != null && task.mode == TvControl.WINDOW) {
                    TvControl.setMode(app, task.id, TvControl.FULL_SCREEN)
                    TvControl.front(app, task.id)
                } else {
                    main.post { openNormally(app, pkg) }
                }
            }
            return true
        }
        if (!ready(context)) return false
        if (onlyOneCopy(app, pkg)) {
            Toast.makeText(app, app.getString(R.string.two_up_stuck, label(app, pkg)), Toast.LENGTH_LONG).show()
            return false
        }
        return launch(app, pkg, MODE_FULLSCREEN, null, newTask = true)
    }

    private fun openNormally(context: Context, pkg: String) {
        val pm = context.packageManager
        val intent = (pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg)) ?: return
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Log.w(TAG, "Two at once: couldn't open $pkg: $e")
        }
    }

    /**
     * Android moves an app that is already open in or out of a window only as a new copy of it.
     * Apps that allow only one copy (launch mode singleTask or singleInstance) stay where they
     * are until they're closed: the toast says so.
     */
    private fun onlyOneCopy(context: Context, pkg: String): Boolean = try {
        val pm = context.packageManager
        val intent = pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg)
        val mode = intent?.let { pm.resolveActivity(it, 0)?.activityInfo?.launchMode } ?: 0
        mode == android.content.pm.ActivityInfo.LAUNCH_SINGLE_TASK || mode == android.content.pm.ActivityInfo.LAUNCH_SINGLE_INSTANCE
    } catch (e: Exception) {
        false
    }

    private fun launch(context: Context, pkg: String, mode: Int, bounds: Rect?, newTask: Boolean): Boolean {
        val pm = context.packageManager
        val intent = (pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg)) ?: return false
        val bundle = options(mode, bounds) ?: return false
        if (newTask) intent.addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        return try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), bundle)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Two at once: couldn't open $pkg: $e")
            false
        }
    }

    /** The old way: each app opened in its window (an app already open full screen may stay so). */
    private fun startByOpening(context: Context, first: String, second: String, layout: Int, done: () -> Unit): Boolean {
        if (!ready(context)) return false
        val (big, small) = bounds(context, if (layout == HALVES) HALVES else BIG_AND_SMALL)
        setWindowed(context, windowed(context) + setOf(first, second))
        if (!launch(context, second, MODE_FREEFORM, small, newTask = true)) {
            Toast.makeText(context, context.getString(R.string.open_failed, label(context, second)), Toast.LENGTH_LONG).show()
            return false
        }
        main.postDelayed({
            if (!launch(context, first, MODE_FREEFORM, big, newTask = true)) {
                Toast.makeText(context, context.getString(R.string.open_failed, label(context, first)), Toast.LENGTH_LONG).show()
            }
            listOf(first, second).firstOrNull { onlyOneCopy(context, it) }?.let {
                Toast.makeText(context, context.getString(R.string.two_up_one_copy, label(context, it)), Toast.LENGTH_LONG).show()
            }
            done()
        }, 900)
        return true
    }

    /**
     * Both apps back full screen with their sound, [inFront] in front (off the main thread). False
     * when [inFront] isn't open, so it should be opened the ordinary way.
     */
    private fun endControlled(context: Context, inFront: String): Boolean {
        // Every window goes back full screen, not just the newest copy of each app: earlier
        // versions (and Two at once without the debugging connection) opened extra copies
        allFocusable(context)
        for (attempt in 0..1) {
            val tasks = TvControl.tasks(context) ?: break
            val windowed = tasks.filter { it.mode == TvControl.WINDOW }
            if (windowed.isEmpty()) break
            // The one to end in front goes last
            for (task in windowed.sortedBy { it.pkg == inFront }) {
                TvControl.setMode(context, task.id, TvControl.FULL_SCREEN, toFront = task.pkg == inFront)
            }
            Log.i(TAG, "Two at once: ${windowed.size} window(s) back to full screen")
        }
        val front = TvControl.tasks(context)?.firstOrNull { it.pkg == inFront }
        front?.let { TvControl.front(context, it.id) }
        TvControl.tasks(context)?.filter { it.mode == TvControl.WINDOW }?.let {
            if (it.isNotEmpty()) Log.w(TAG, "Two at once: still in a window: ${it.joinToString { t -> t.pkg }}")
        }
        unmuteAll(context)
        resetSize(context)
        Prefs.of(context).edit().putBoolean(ACTIVE, false).apply()
        setWindowed(context, emptySet())
        return front != null
    }

    // ------------------------------------------------------------------ for the menu, shortcuts and the phone

    /**
     * Opens both, each in its window: through the TV's debugging connection when TunaHome may use
     * it (apps already open move into their windows too), otherwise by opening them in windows.
     * [done] on the main thread after; [notReady] if neither way can work yet.
     */
    fun start(context: Context, first: String, second: String, layout: Int, done: () -> Unit = {}, notReady: () -> Unit = {}) {
        val app = context.applicationContext
        worker.execute {
            val controlled = try {
                startControlled(app, first, second)
            } catch (e: Exception) {
                // Something unexpected from the TV: noted, and the menu that asked still closes
                Log.e(TAG, "Two at once: starting went wrong", e)
                CrashLog.note(app, e)
                if (!active(app)) {
                    unmuteAll(app)
                    resetSize(app)
                }
                true
            }
            main.post {
                if (controlled) {
                    done()
                } else if (!startByOpening(app, first, second, layout, done)) {
                    notReady()
                }
            }
        }
    }

    /**
     * The remote to [target], which comes to the front. (Keeping a smaller window over it in
     * sight, without the remote, was tried: Android 11 gives the remote back to the window on
     * top after a moment, so the remote would stay where it was. The remote going where it's
     * sent comes first.)
     */
    private fun giveRemote(context: Context, target: TvControl.Task) {
        TvControl.focusable(context, target.id, true)
        TvControl.front(context, target.id)
    }

    /** Both may take the remote (older versions could leave one that may not). */
    private fun allFocusable(context: Context) {
        val a = first(context)
        val b = second(context)
        TvControl.tasks(context)?.filter { it.pkg == a || it.pkg == b || it.mode == TvControl.WINDOW }
            ?.forEach { TvControl.focusable(context, it.id, true) }
    }

    /** Gives the remote to one of the two (it comes to the front, in its own window). */
    fun focus(context: Context, which: Int) {
        val app = context.applicationContext
        val pkg = (if (which == 0) first(app) else second(app)) ?: return
        Prefs.of(app).edit().putInt(FOCUS, which).apply()
        worker.execute {
            val tasks = if (controlled(app) || checkControl(app)) TvControl.tasks(app) else null
            val task = tasks?.firstOrNull { it.pkg == pkg }
            if (task != null) {
                giveRemote(app, task)
                if (sound(app) == SOUND_FOLLOW && active(app)) applySound(app)
            } else {
                // The window that's already there comes to the front
                val (big, small) = bounds(app, if (layout(app) == HALVES) HALVES else BIG_AND_SMALL)
                main.post { launch(app, pkg, MODE_FREEFORM, if (which == 0) big else small, newTask = false) }
            }
        }
    }

    /**
     * The remote goes to the other window, and back again next time: whichever of the two is in
     * front now steps back. The window that has it is outlined for a moment, with its name.
     */
    fun switchRemote(context: Context) {
        val app = context.applicationContext
        val a = first(app) ?: return
        val b = second(app) ?: return
        worker.execute {
            val tasks = if (controlled(app) || checkControl(app)) TvControl.tasks(app) else null
            if (tasks != null) {
                val ta = tasks.firstOrNull { it.pkg == a }
                val tb = tasks.firstOrNull { it.pkg == b }
                // The one with the remote now: as the TV says, which is what counts; otherwise the
                // one in front (newest first)
                val focused = TvControl.focusedPackage(app)
                val now = when {
                    focused != null && focused == a && ta != null -> ta
                    focused != null && focused == b && tb != null -> tb
                    else -> tasks.firstOrNull { it.pkg == a || it.pkg == b }
                }
                // The other one; if it has closed (or stopped) since, it's opened again in its window
                val wantSecond = now?.pkg == a || ta == null && tb == null
                val target = (if (wantSecond) tb else ta)
                    ?: openAndFind(app, if (wantSecond) b else a)?.also { putInPlace(app, it, if (wantSecond) 1 else 0) }
                    ?: return@execute
                Log.i(TAG, "Two at once: the remote from ${now?.pkg} to ${target.pkg}")
                giveRemote(app, target)
                Prefs.of(app).edit().putInt(FOCUS, if (target.pkg == a) 0 else 1).apply()
                if (sound(app) == SOUND_FOLLOW) applySound(app)
                val bounds = if (target.mode == TvControl.WINDOW) target.bounds else screen(app)
                main.post { TwoUpHighlight.show(app, bounds, label(app, target.pkg)) }
            } else {
                // Without the TV's debugging connection: take turns, as best TunaHome can tell
                val p = Prefs.of(app)
                val next = if (p.getInt(FOCUS, 0) == 0) 1 else 0
                p.edit().putInt(FOCUS, next).apply()
                main.post {
                    focus(app, next)
                    TwoUpHighlight.show(app, boundsOf(app, next), label(app, if (next == 0) a else b))
                }
            }
        }
    }

    /**
     * Two at once off: both apps back full screen, with their sound, the first in front. Without
     * the TV's debugging connection, the first opens full screen as a new copy and the other is
     * stopped once it's out of sight.
     */
    fun end(context: Context) {
        val app = context.applicationContext
        val keep = first(app) ?: return
        val other = second(app)?.takeIf { it != keep }
        worker.execute {
            if (checkControl(app)) {
                endControlled(app, keep)
                main.post { Toast.makeText(app, R.string.two_up_off_done, Toast.LENGTH_LONG).show() }
                return@execute
            }
            main.post {
                Prefs.of(app).edit().putBoolean(ACTIVE, false).apply()
                Toast.makeText(app, R.string.two_up_off_needs_control, Toast.LENGTH_LONG).show()
                if (!takeBack(app, keep)) launch(app, keep, MODE_FULLSCREEN, null, newTask = false)
                if (other != null) {
                    main.postDelayed({
                        try {
                            (app.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).killBackgroundProcesses(other)
                        } catch (e: Exception) {
                            // Not allowed now: it stays paused behind
                        }
                    }, 3000)
                }
            }
        }
    }
}

/**
 * The Two at once menu (a shortcut, the phone remote, TunaHome settings): start the two apps,
 * choose them, which one has the remote and the sound, how they sit, moving and resizing either
 * one, and back to full screen.
 */
class TwoUpActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // From the automatic checks on each build: start these two straight away
        val first = intent.getStringExtra(EXTRA_FIRST)
        val second = intent.getStringExtra(EXTRA_SECOND)
        if (first != null && second != null) {
            TwoUp.save(this, first, second, intent.getIntExtra(EXTRA_LAYOUT, TwoUp.BIG_AND_SMALL))
            begin(first, second, TwoUp.layout(this))
            return
        }
        if (intent.getBooleanExtra(EXTRA_END, false)) {
            TwoUp.end(this)
            finish()
            return
        }
        // One change at a time, as the phone remote and the automatic checks send them
        intent.getStringExtra(EXTRA_COMMAND)?.let { command ->
            val p = command.split(':')
            when (p[0]) {
                "switch" -> TwoUp.switchRemote(this)
                "swap" -> TwoUp.swap(this)
                "sound" -> p.getOrNull(1)?.toIntOrNull()?.let { TwoUp.setSound(this, it.coerceIn(0, 3)) }
                "soundswap" -> TwoUp.swapSound(this)
                "layout" -> p.getOrNull(1)?.toIntOrNull()?.let { if (it == TwoUp.CORNER) TwoUp.setCorner(this) else TwoUp.setLayout(this, it.coerceIn(0, 2)) }
                "corner" -> TwoUp.setCorner(this, place = p.getOrNull(1)?.toIntOrNull() ?: 0, size = p.getOrNull(2)?.toIntOrNull() ?: 1)
                "fit" -> TwoUp.setFit(this, p.getOrNull(1) == "1")
                "start" -> TwoUp.startChosen(this)
            }
            finish()
            return
        }
        // Whether TunaHome may use the TV's debugging connection decides what the menu offers
        kotlin.concurrent.thread(name = "TunaHome two at once") {
            val controlled = TwoUp.checkControl(this)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (!controlled && !TwoUp.ready(this)) setup() else menu(controlled)
            }
        }
    }

    private fun begin(first: String, second: String, layout: Int) {
        TwoUp.start(this, first, second, layout, done = { finish() }, notReady = {
            Toast.makeText(this, R.string.two_up_not_ready_short, Toast.LENGTH_LONG).show()
            finish()
        })
    }

    /** Neither way works yet: the debugging connection (best), or the two developer settings. */
    private fun setup() {
        QuietDialog.Builder(this)
            .setTitle(R.string.two_up_title)
            .setMessage(getText(R.string.two_up_setup_control))
            .setPositiveButton(R.string.tv_control_title) { _, _ -> TvControlActivity.open(this) }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { finish() }
            .show()
    }

    private var staying = false

    private fun menu(controlled: Boolean) {
        val first = TwoUp.first(this)
        val second = TwoUp.second(this)
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        if (first != null && second != null) {
            val a = TwoUp.label(this, first)
            val b = TwoUp.label(this, second)
            val on = TwoUp.active(this)
            if (!on || !controlled) {
                labels.add(getString(R.string.two_up_start, a, b))
                actions.add {
                    staying = true
                    begin(first, second, TwoUp.layout(this))
                }
            }
            labels.add(getString(R.string.two_up_switch))
            actions.add { TwoUp.switchRemote(this) }
            labels.add(getString(R.string.two_up_remote_to, a))
            actions.add { TwoUp.focus(this, 0) }
            labels.add(getString(R.string.two_up_remote_to, b))
            actions.add { TwoUp.focus(this, 1) }
            if (controlled) {
                val sounds = arrayOf(getString(R.string.two_up_sound_both), getString(R.string.two_up_sound_only, a),
                    getString(R.string.two_up_sound_only, b), getString(R.string.two_up_sound_follow))
                labels.add(getString(R.string.two_up_sound, sounds[TwoUp.sound(this).coerceIn(0, 3)]))
                actions.add {
                    staying = true
                    pickOne(getString(R.string.two_up_sound_title), sounds, TwoUp.sound(this)) { TwoUp.setSound(this, it) }
                }
                labels.add(getString(R.string.two_up_sound_swap))
                actions.add { TwoUp.swapSound(this) }
                val layouts = arrayOf(getString(R.string.two_up_big_small), getString(R.string.two_up_halves), getString(R.string.two_up_own),
                    getString(R.string.two_up_corner))
                labels.add(getString(R.string.two_up_layout, layouts[TwoUp.layout(this).coerceIn(0, 3)]))
                actions.add {
                    staying = true
                    pickOne(getString(R.string.two_up_pick_layout), layouts, TwoUp.layout(this)) { TwoUp.setLayout(this, it) }
                }
                labels.add(getString(R.string.two_up_swap))
                actions.add { TwoUp.swap(this) }
                // In a corner layout the big one fills the screen: only the corner one moves
                if (TwoUp.layout(this) != TwoUp.CORNER) {
                    labels.add(getString(R.string.two_up_move, a))
                    actions.add { TwoUpMoveActivity.open(this, 0) }
                }
                labels.add(getString(R.string.two_up_move, b))
                actions.add { TwoUpMoveActivity.open(this, 1) }
            }
            labels.add(getString(R.string.two_up_off))
            actions.add { TwoUp.end(this) }
        }
        labels.add(getString(R.string.two_up_all))
        actions.add { TwoUpAppActivity.open(this) }
        labels.add(getString(R.string.two_up_choose))
        actions.add {
            staying = true
            choose()
        }
        if (!controlled) {
            // Mute, move and resize, and apps already open, need the TV's debugging connection
            labels.add(getString(R.string.two_up_more))
            actions.add { TvControlActivity.open(this) }
        }
        labels.add(getString(R.string.two_up_undo_title))
        actions.add {
            staying = true
            undo()
        }
        QuietDialog.Builder(this)
            .setTitle(R.string.two_up_title)
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .setOnDismissListener { if (!staying) finish() }
            .show()
    }

    /** Big app, small app, layout, then both open. */
    private fun choose() {
        val apps = TwoUp.apps(this)
        val names = apps.map { it.second as CharSequence }
        pick(getString(R.string.two_up_pick_first), names) { a ->
            pick(getString(R.string.two_up_pick_second), names) { b ->
                pick(getString(R.string.two_up_pick_layout),
                    listOf(getString(R.string.two_up_big_small), getString(R.string.two_up_halves), getString(R.string.two_up_own),
                        getString(R.string.two_up_corner))) { layout ->
                    TwoUp.save(this, apps[a].first, apps[b].first, layout)
                    begin(apps[a].first, apps[b].first, layout)
                }
            }
        }
    }

    private fun pick(title: String, names: List<CharSequence>, then: (Int) -> Unit) {
        var picked = false
        QuietDialog.Builder(this)
            .setTitle(title)
            .setItems(names.toTypedArray()) { _, which ->
                picked = true
                then(which)
            }
            .setOnDismissListener { if (!picked) finish() }
            .show()
    }

    /** One of a few (sound, layout), then this goes. */
    private fun pickOne(title: String, choices: Array<String>, current: Int, then: (Int) -> Unit) {
        QuietDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(choices, current) { dialog, which ->
                then(which)
                dialog.dismiss()
            }
            .setOnDismissListener { finish() }
            .show()
    }

    private fun undo() {
        QuietDialog.Builder(this)
            .setTitle(R.string.two_up_undo_title)
            .setMessage(R.string.two_up_undo)
            .setPositiveButton(R.string.two_up_open_developer) { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {
                    Toast.makeText(this, R.string.two_up_no_developer, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { finish() }
            .show()
    }

    companion object {
        const val EXTRA_FIRST = "two_up_first"
        const val EXTRA_SECOND = "two_up_second"
        const val EXTRA_LAYOUT = "two_up_layout"
        const val EXTRA_END = "two_up_end"
        const val EXTRA_COMMAND = "two_up_command"

        fun open(context: Context, arg: String? = null) {
            val intent = Intent(context, TwoUpActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val parts = arg?.split(',') ?: emptyList()
            if (parts.size >= 2) {
                intent.putExtra(EXTRA_FIRST, parts[0]).putExtra(EXTRA_SECOND, parts[1])
                    .putExtra(EXTRA_LAYOUT, parts.getOrNull(2)?.toIntOrNull() ?: TwoUp.BIG_AND_SMALL)
            } else if (arg == "end") {
                intent.putExtra(EXTRA_END, true)
            } else if (arg != null) {
                intent.putExtra(EXTRA_COMMAND, arg)
            }
            context.startActivity(intent)
        }
    }
}

/**
 * A moment's outline around the window that has the remote, with its name, drawn over
 * everything by the Home button service (it never takes the remote).
 */
object TwoUpHighlight {
    private var shown: android.view.View? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val hide = Runnable { remove() }

    fun show(context: Context, bounds: Rect, name: String) {
        val service = HomeButtonService.running ?: return
        remove()
        val density = service.resources.displayMetrics.density
        val frame = android.widget.FrameLayout(service).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setStroke((5 * density).toInt(), 0xFFFFC447.toInt())
                cornerRadius = 8 * density
            }
        }
        val tag = android.widget.TextView(service).apply {
            text = context.getString(R.string.two_up_remote_here, name)
            setTextColor(0xFF14202C.toInt())
            textSize = 16f
            setPadding((12 * density).toInt(), (6 * density).toInt(), (12 * density).toInt(), (6 * density).toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFFFFC447.toInt())
                cornerRadius = 6 * density
            }
        }
        frame.addView(tag, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.TOP or android.view.Gravity.START).apply {
            leftMargin = (10 * density).toInt()
            topMargin = (10 * density).toInt()
        })
        val params = WindowManager.LayoutParams(
            bounds.width(), bounds.height(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            x = bounds.left
            y = bounds.top
        }
        try {
            (service.getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(frame, params)
            shown = frame
            main.removeCallbacks(hide)
            main.postDelayed(hide, 1600)
        } catch (e: Exception) {
            Log.w("TunaHome", "Two at once: couldn't outline the window: $e")
        }
    }

    private fun remove() {
        val v = shown ?: return
        shown = null
        try {
            (v.context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v)
        } catch (e: Exception) {
            // Already gone
        }
    }
}
