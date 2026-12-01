package com.tunastream.home

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

object TwoUpApp {
    /** What its card on the home screen opens (the Two at once app's own link). */
    const val ADDRESS = "tunahome://two-at-once"
    private const val CARD_ADDED_2 = "two_up_card_added_2"
    /** Its tile among TunaHome's apps. */
    const val KEY = "tunahome:two-at-once"
    private const val PAIRS = "two_up_pairs"

    /** Two apps and how they sit, saved under a name, with a card of their own that starts them. */
    class Pair2(val id: String, val name: String, val first: String, val second: String, val layout: Int,
                val sound: Int, val cornerPlace: Int, val cornerSize: Int)

    fun pairs(context: Context): List<Pair2> = try {
        val a = org.json.JSONArray(Prefs.of(context).getString(PAIRS, "[]"))
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            Pair2(o.getString("id"), o.getString("name"), o.getString("first"), o.getString("second"),
                o.optInt("layout"), o.optInt("sound"), o.optInt("cornerPlace"), o.optInt("cornerSize", 1))
        }
    } catch (e: Exception) {
        emptyList()
    }

    private fun savePairs(context: Context, list: List<Pair2>) {
        val a = org.json.JSONArray()
        list.forEach {
            a.put(org.json.JSONObject().put("id", it.id).put("name", it.name).put("first", it.first).put("second", it.second)
                .put("layout", it.layout).put("sound", it.sound).put("cornerPlace", it.cornerPlace).put("cornerSize", it.cornerSize))
        }
        Prefs.of(context).edit().putString(PAIRS, a.toString()).apply()
    }

    private fun pairAddress(id: String) = "$ADDRESS?pair=$id"

    /** The two apps and how they sit now, saved as a card in Favourites. Its name, or null when there's nothing to save. */
    fun savePair(context: Context): String? {
        val first = TwoUp.first(context) ?: return null
        val second = TwoUp.second(context) ?: return null
        val name = "${TwoUp.label(context, first)} + ${TwoUp.label(context, second)}"
        val id = java.lang.Long.toString(System.currentTimeMillis(), 36)
        savePairs(context, pairs(context) + Pair2(id, name, first, second, TwoUp.layout(context), TwoUp.sound(context),
            TwoUp.cornerPlace(context), TwoUp.cornerSize(context)))
        val key = Links.add(context, name, pairAddress(id))
        Prefs.setFavourites(context, Prefs.favourites(context).apply { add(key) })
        Apps.forget()
        return name
    }

    /** A saved pair goes, with its card. */
    fun deletePair(context: Context, id: String) {
        savePairs(context, pairs(context).filter { it.id != id })
        val keys = Links.all(context).filter { it.address == pairAddress(id) }.map { Links.PREFIX + it.id }
        keys.forEach { Links.remove(context, it) }
        // Its card goes from Favourites and from any section it was moved to
        Prefs.setFavourites(context, Prefs.favourites(context).filter { it !in keys })
        for (row in Rows.load(context)) {
            if (row.apps.any { it in keys }) Rows.update(context, row.id, restyle = false) { r -> r.apps.removeAll(keys) }
        }
        Apps.forget()
    }

    /** A saved pair's choices made the current ones, then both start. False if it's gone. */
    fun startPair(context: Context, id: String, notReady: () -> Unit): Boolean {
        val pair = pairs(context).firstOrNull { it.id == id } ?: return false
        TwoUp.save(context, pair.first, pair.second, pair.layout)
        TwoUp.setSound(context, pair.sound)
        if (pair.layout == TwoUp.CORNER) TwoUp.setCorner(context, pair.cornerPlace, pair.cornerSize)
        TwoUp.start(context, pair.first, pair.second, pair.layout, done = {}, notReady = notReady)
        return true
    }

    /**
     * Two at once's card goes in Favourites once, when this version first shows the home screen;
     * it can be moved or removed like any card, and isn't put back.
     */
    fun addCardOnce(home: HomeActivity) {
        val prefs = Prefs.of(home)
        if (prefs.getBoolean(CARD_ADDED_2, false)) return
        prefs.edit().putBoolean(CARD_ADDED_2, true).apply()
        // Two at once is among the apps by itself; here it goes to the front of Favourites,
        // unless it (or its older card) is there already
        val favourites = Prefs.favourites(home)
        val older = Links.all(home).filter { it.address == ADDRESS }.map { Links.PREFIX + it.id }
        if (KEY in favourites || older.any { it in favourites }) return
        favourites.add(0, older.firstOrNull() ?: KEY)
        Prefs.setFavourites(home, favourites)
        Apps.forget()
        home.reload()
    }
}

/**
 * Two at once as an app of its own (in the TV's apps, on the home screen, and at the top of
 * the home screen while it's on): start it, choose the two apps, which one has the sound, how
 * they sit, swap them, move or resize either, give either the remote, and turn it off, with
 * the layout drawn on the right as it is.
 */
class TwoUpAppActivity : BaseActivity() {
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
    private lateinit var preview: TwoUpPreview
    private val rows = ArrayList<View>()
    private var focusIndex = 0
    private val main = Handler(Looper.getMainLooper())

    /** Rebuilt a moment after a change goes to the TV, so the screen shows how things are. */
    private val refresh = Runnable { if (!isFinishing) build() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_two_up)
        list = findViewById(R.id.list)
        status = findViewById(R.id.twoUpStatus)
        preview = findViewById(R.id.twoUpPreview)
        findViewById<TextView>(R.id.brandVersion)?.text = getString(R.string.version, BuildConfig.VERSION_NAME)
        // A saved pair's card: start it straight away
        intent.data?.getQueryParameter("pair")?.let { id ->
            val app = applicationContext
            if (!TwoUpApp.startPair(this, id) { Toast.makeText(app, R.string.two_up_not_ready_short, Toast.LENGTH_LONG).show() }) {
                Toast.makeText(this, R.string.two_up_pair_gone, Toast.LENGTH_LONG).show()
            }
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        if (outOfDate()) {
            recreate()
            return
        }
        build()
        // Whether TunaHome may use the TV's debugging connection decides what's offered
        thread(name = "TunaHome two at once") {
            val before = TwoUp.controlled(this)
            val now = TwoUp.checkControl(this)
            if (now != before) runOnUiThread { if (!isFinishing) build() }
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(refresh)
        super.onDestroy()
    }

    private fun later() {
        main.removeCallbacks(refresh)
        main.postDelayed(refresh, 1500)
    }

    /**
     * While Two at once is on, the screen is see-through but for its list, so both apps stay on
     * screen (an app that's covered pauses, and some close) and each change shows as it's made;
     * otherwise it's a whole screen, with the layout drawn on the right.
     */
    private fun seeThrough(on: Boolean) {
        val deep = TypedValue().also { theme.resolveAttribute(R.attr.tsDeep, it, true) }.data
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(if (on) android.graphics.Color.TRANSPARENT else deep))
        findViewById<View>(R.id.twoUpPanel).setBackgroundColor(if (on) (deep and 0x00FFFFFF) or 0xF0000000.toInt() else android.graphics.Color.TRANSPARENT)
        preview.visibility = if (on) View.GONE else View.VISIBLE
    }

    private fun build() {
        list.removeAllViews()
        rows.clear()
        seeThrough(TwoUp.active(this))
        val first = TwoUp.first(this)
        val second = TwoUp.second(this)
        val a = first?.let { TwoUp.label(this, it) }
        val b = second?.let { TwoUp.label(this, it) }
        val on = TwoUp.active(this)
        val controlled = TwoUp.controlled(this)
        status.text = when {
            on && a != null && b != null -> getString(R.string.two_up_app_on, a, b)
            a != null && b != null -> getString(R.string.two_up_app_off)
            else -> getString(R.string.two_up_app_choose_first)
        }
        preview.show(this, a, b, on)

        if (a != null && b != null) {
            if (!on) {
                row(getString(R.string.two_up_app_start), getString(R.string.two_up_start, a, b)) {
                    TwoUp.start(this, first!!, second!!, TwoUp.layout(this),
                        done = {},
                        notReady = { Toast.makeText(this, R.string.two_up_not_ready_short, Toast.LENGTH_LONG).show() })
                    finish()
                }
            }
            // Always there: also for windows left over from before
            row(getString(R.string.two_up_off), getString(R.string.two_up_app_off_summary)) {
                TwoUp.end(this)
                finish()
            }
        }
        heading(R.string.two_up_app_apps)
        row(getString(R.string.two_up_app_big), a ?: getString(R.string.two_up_app_none)) { pickApp(0) }
        row(getString(R.string.two_up_app_small), b ?: getString(R.string.two_up_app_none)) { pickApp(1) }
        if (a != null && b != null) {
            row(getString(R.string.two_up_swap), getString(R.string.two_up_app_swap_summary)) {
                TwoUp.swap(this)
                build()
                later()
            }
        }

        if (a != null && b != null) {
            heading(R.string.two_up_app_sound_layout)
            val sounds = arrayOf(getString(R.string.two_up_sound_both), getString(R.string.two_up_sound_only, a),
                getString(R.string.two_up_sound_only, b), getString(R.string.two_up_sound_follow))
            val layouts = arrayOf(getString(R.string.two_up_big_small), getString(R.string.two_up_halves), getString(R.string.two_up_own),
                getString(R.string.two_up_corner))
            if (controlled) {
                row(getString(R.string.two_up_sound_title), sounds[TwoUp.sound(this).coerceIn(0, 3)]) {
                    chooseOne(getString(R.string.two_up_sound_title), sounds.toList(), TwoUp.sound(this)) {
                        TwoUp.setSound(this, it)
                        build()
                    }
                }
                row(getString(R.string.two_up_sound_swap), getString(R.string.two_up_sound_swap_summary)) {
                    TwoUp.swapSound(this)
                    build()
                }
            }
            row(getString(R.string.two_up_pick_layout), layouts[TwoUp.layout(this).coerceIn(0, 3)]) {
                chooseOne(getString(R.string.two_up_pick_layout), layouts.toList(), TwoUp.layout(this)) {
                    TwoUp.setLayout(this, it)
                    build()
                    later()
                }
            }
            if (TwoUp.layout(this) == TwoUp.CORNER) {
                val places = resources.getStringArray(R.array.site_corner_places)
                val sizes = resources.getStringArray(R.array.site_corner_sizes)
                row(getString(R.string.two_up_corner_which), places[TwoUp.cornerPlace(this).coerceIn(0, 3)]) {
                    chooseOne(getString(R.string.two_up_corner_which), places.toList(), TwoUp.cornerPlace(this)) {
                        TwoUp.setCorner(this, place = it)
                        build()
                    }
                }
                row(getString(R.string.two_up_corner_size), sizes[TwoUp.cornerSize(this).coerceIn(0, 2)]) {
                    chooseOne(getString(R.string.two_up_corner_size), sizes.toList(), TwoUp.cornerSize(this)) {
                        TwoUp.setCorner(this, size = it)
                        build()
                    }
                }
            }
            if (controlled) {
                row(getString(R.string.two_up_fit), getString(if (TwoUp.fit(this)) R.string.two_up_fit_on else R.string.two_up_fit_off)) {
                    TwoUp.setFit(this, !TwoUp.fit(this))
                    build()
                }
            }
            if (on && controlled && TwoUp.layout(this) != TwoUp.CORNER) {
                row(getString(R.string.two_up_move, a), getString(R.string.two_up_app_move_summary)) {
                    // This screen steps aside, so the window can be seen as it moves
                    TwoUpMoveActivity.open(this, 0)
                    finish()
                }
            }
            if (on && controlled) {
                row(getString(R.string.two_up_move, b), getString(R.string.two_up_app_move_summary)) {
                    TwoUpMoveActivity.open(this, 1)
                    finish()
                }
            }
            if (on) {
                heading(R.string.two_up_app_remote)
                row(getString(R.string.two_up_switch), getString(R.string.two_up_app_switch_summary)) {
                    TwoUp.switchRemote(this)
                    finish()
                }
                row(getString(R.string.two_up_remote_to, a), getString(R.string.two_up_app_remote_summary)) {
                    TwoUp.focus(this, 0)
                    finish()
                }
                row(getString(R.string.two_up_remote_to, b), getString(R.string.two_up_app_remote_summary)) {
                    TwoUp.focus(this, 1)
                    finish()
                }
            }
        }

        heading(R.string.two_up_pairs)
        if (a != null && b != null) {
            row(getString(R.string.two_up_pair_save), getString(R.string.two_up_pair_save_summary)) {
                TwoUpApp.savePair(this)?.let { Toast.makeText(this, getString(R.string.two_up_pair_saved, it), Toast.LENGTH_LONG).show() }
                build()
            }
        }
        for (pair in TwoUpApp.pairs(this)) {
            row(pair.name, getString(R.string.two_up_pair_summary)) {
                chooseOne(pair.name, listOf(getString(R.string.two_up_app_start), getString(R.string.two_up_pair_delete)), -1) { which ->
                    if (which == 0) {
                        TwoUpApp.startPair(this, pair.id) { Toast.makeText(applicationContext, R.string.two_up_not_ready_short, Toast.LENGTH_LONG).show() }
                        finish()
                    } else {
                        TwoUpApp.deletePair(this, pair.id)
                        build()
                    }
                }
            }
        }

        heading(R.string.two_up_app_setup)
        row(getString(R.string.tv_control_title),
            getString(if (controlled) R.string.two_up_app_control_on else R.string.two_up_app_control_off)) {
            TvControlActivity.open(this)
        }
        if (controlled) {
            row(getString(R.string.two_up_size_reset), getString(R.string.two_up_size_reset_summary)) { TwoUp.resetSizeNow(this) }
        }
        row(getString(R.string.two_up_undo_title), getString(R.string.two_up_app_undo_summary)) {
            QuietDialog.Builder(this)
                .setTitle(R.string.two_up_undo_title)
                .setMessage(R.string.two_up_undo)
                .setPositiveButton(R.string.two_up_open_developer) { _, _ ->
                    try {
                        startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (e: Exception) {
                        Toast.makeText(this, R.string.two_up_no_developer, Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
        (rows.getOrNull(focusIndex) ?: rows.firstOrNull())?.requestFocus()
    }

    /** The big window's app (0) or the second's (1); while it's on, the new one takes its place. */
    private fun pickApp(which: Int) {
        val apps = TwoUp.apps(this)
        val current = if (which == 0) TwoUp.first(this) else TwoUp.second(this)
        chooseOne(getString(if (which == 0) R.string.two_up_pick_first else R.string.two_up_pick_second),
            apps.map { it.second }, apps.indexOfFirst { it.first == current }) { picked ->
            TwoUp.choose(this, which, apps[picked].first)
            build()
            later()
        }
    }

    private fun chooseOne(title: String, choices: List<String>, current: Int, then: (Int) -> Unit) {
        QuietDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(choices.toTypedArray(), current) { dialog, which ->
                dialog.dismiss()
                then(which)
            }
            .show()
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

    private fun heading(text: Int) {
        val view = layoutInflater.inflate(R.layout.item_heading, list, false) as TextView
        view.setText(text)
        Look.styleText(view)
        list.addView(view)
    }

    companion object {
        fun open(context: Context) {
            context.startActivity(Intent(context, TwoUpAppActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

/**
 * The TV drawn small, with the two windows where they go: the first (with the remote) in front,
 * each named, and which one plays its sound.
 */
class TwoUpPreview @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private var screen = Rect(0, 0, 1920, 1080)
    private var first: Rect? = null
    private var second: Rect? = null
    private var labelA: String? = null
    private var labelB: String? = null
    private var soundA = true
    private var soundB = true
    private var on = false
    private var corner = false

    private fun colour(attr: Int): Int {
        val value = TypedValue()
        context.theme.resolveAttribute(attr, value, true)
        return value.data
    }

    private val dp = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * dp
    }
    private val name = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 16 * resources.displayMetrics.scaledDensity
        isFakeBoldText = true
    }
    private val note = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 12 * resources.displayMetrics.scaledDensity
    }

    fun show(context: Context, a: String?, b: String?, on: Boolean) {
        screen = TwoUp.screen(context)
        labelA = a
        labelB = b
        first = TwoUp.boundsOf(context, 0)
        second = TwoUp.boundsOf(context, 1)
        val sound = TwoUp.soundNow(context)
        soundA = sound != TwoUp.SOUND_SECOND
        soundB = sound != TwoUp.SOUND_FIRST
        this.on = on
        corner = TwoUp.layout(context) == TwoUp.CORNER
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val pad = 4 * dp
        val scale = minOf((width - 2 * pad) / screen.width(), (height - 2 * pad) / screen.height())
        val left = (width - screen.width() * scale) / 2
        val top = (height - screen.height() * scale) / 2
        fun place(r: Rect) = RectF(left + r.left * scale, top + r.top * scale, left + r.right * scale, top + r.bottom * scale)
        val radius = 10 * dp

        // The TV
        val tv = RectF(left, top, left + screen.width() * scale, top + screen.height() * scale)
        fill.color = colour(R.attr.tsSurface)
        canvas.drawRoundRect(tv, radius, radius, fill)
        line.color = colour(R.attr.tsSurfaceBorder)
        canvas.drawRoundRect(tv, radius, radius, line)

        // The second window behind, then the first (it has the remote) in front
        val back = Triple(second, labelB, soundB) to R.attr.tsAccentSoft
        val front = Triple(first, labelA, soundA) to R.attr.tsAccent
        // In a corner layout the corner one sits over the big one
        val windows = if (corner) listOf(front, back) else listOf(back, front)
        for ((w, colourAttr) in windows) {
            val (rect, label, sound) = w
            if (rect == null) continue
            val r = place(rect)
            fill.color = colour(colourAttr)
            fill.alpha = if (on) 235 else 140
            canvas.drawRoundRect(r, radius * 0.6f, radius * 0.6f, fill)
            name.color = colour(R.attr.tsText)
            note.color = colour(R.attr.tsText)
            note.alpha = 200
            val cy = r.centerY()
            canvas.drawText(label ?: "?", r.centerX(), cy, name)
            canvas.drawText(context.getString(if (sound) R.string.two_up_app_with_sound else R.string.two_up_app_muted),
                r.centerX(), cy + note.textSize * 1.5f, note)
        }
    }
}
