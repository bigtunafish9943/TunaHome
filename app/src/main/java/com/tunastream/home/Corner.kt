package com.tunastream.home

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import kotlin.concurrent.thread

/**
 * PC in a corner: one of the PC's apps streamed by TunaReceive in a small window, over whatever
 * the TV itself is playing, so two shows are on at once. Android only lets an app shrink itself,
 * and TunaReceive can; Paramount+ and the like can't be put in a corner, but they can play full
 * screen underneath, or in the PC's own browser in the corner (a website added in TunaStream).
 * The corner starts muted, so the show underneath keeps the sound.
 */
object Corner {
    /** Read by TunaReceive's shortcut: shrink once the stream starts. */
    private const val EXTRA = "TunaCorner"
    private const val ACTION = "com.tunastream.receive.CORNER_"

    const val SOUND = "SOUND"
    const val FULL = "FULL"
    const val CLOSE = "CLOSE"

    fun locked(context: Context, game: AppEntry): Boolean =
        AppLock.isLocked(context, game.appPkg) || AppLock.isLocked(context, game.pkg)

    /** Starts a PC app (from TunaHome's PC games) in the corner; [done] after, or after a wrong PIN. */
    fun start(activity: Activity, game: AppEntry, done: () -> Unit = {}) {
        val go = {
            try {
                activity.startActivity(Intent(game.launch).putExtra(EXTRA, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Sounds.play(activity, Sounds.OPEN)
                Toast.makeText(activity, R.string.corner_starting, Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(activity, activity.getString(R.string.open_failed, game.label), Toast.LENGTH_LONG).show()
            }
        }
        if (locked(activity, game)) {
            AppLock.ask(activity, game.label) {
                go()
                done()
            }
        } else {
            go()
            done()
        }
    }

    /** Sound on and off, full screen or close, for the stream in the corner. */
    fun send(context: Context, what: String) {
        context.sendBroadcast(Intent(ACTION + what).setPackage(PcGames.RECEIVER))
    }

    fun receiverInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PcGames.RECEIVER, 0)
        true
    } catch (e: Exception) {
        false
    }
}

/**
 * The corner menu (a shortcut, the phone remote): opens over the show without hiding it, and
 * goes when a choice is made, so Back lands on the show again.
 */
class CornerActivity : Activity() {
    /** Another question is up (a PIN, a size): the menu has gone but this stays until it's answered. */
    private var asking = false

    override fun onCreate(savedInstanceState: Bundle?) {
        CrashLog.install(this)
        super.onCreate(savedInstanceState)
        val withReceiver = Corner.receiverInstalled(this)
        val linked = PcLink.linked(this)
        if (!withReceiver && !linked) {
            Toast.makeText(this, R.string.site_corner_not_linked, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        thread(name = "TunaHome corner") {
            val games = if (withReceiver) PcGames.load(this) else emptyList()
            val sites = if (linked) SiteCorner.sites(this) else null
            runOnUiThread { if (!isFinishing) menu(withReceiver, games, linked, sites) }
        }
    }

    private fun menu(withReceiver: Boolean, games: List<AppEntry>, linked: Boolean, sites: List<String>?) {
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()

        // A website in TunaHome's own corner, on top of everything
        if (SiteCorner.active(this)) {
            val soundOn = SiteCorner.soundOn(this)
            labels.add(getString(if (soundOn) R.string.site_corner_sound_off else R.string.site_corner_sound_on))
            actions.add { SiteCorner.setSound(this, !soundOn) }
            val sizes = resources.getStringArray(R.array.site_corner_sizes)
            labels.add(getString(R.string.site_corner_size, sizes[SiteCorner.size(this).coerceIn(0, sizes.size - 1)]))
            actions.add { pick(getString(R.string.site_corner_size_title), sizes, SiteCorner.size(this)) { SiteCorner.setSize(this, it) } }
            val places = resources.getStringArray(R.array.site_corner_places)
            labels.add(getString(R.string.site_corner_move, places[SiteCorner.place(this).coerceIn(0, places.size - 1)]))
            actions.add { pick(getString(R.string.site_corner_move_title), places, SiteCorner.place(this)) { SiteCorner.setPlace(this, it) } }
            labels.add(getString(R.string.site_corner_close))
            actions.add { SiteCorner.close(this) }
        }
        if (linked) {
            if (sites == null) {
                labels.add(getString(R.string.site_corner_pc_away))
                actions.add { Toast.makeText(this, R.string.site_corner_pc_away_long, Toast.LENGTH_LONG).show() }
            } else if (sites.isEmpty()) {
                labels.add(getString(R.string.site_corner_none))
                actions.add { Toast.makeText(this, R.string.site_corner_none_long, Toast.LENGTH_LONG).show() }
            } else {
                sites.forEach { name ->
                    labels.add(getString(R.string.site_corner_show, name))
                    actions.add {
                        if (HomeButtonService.running == null) {
                            Toast.makeText(this, R.string.site_corner_needs_service, Toast.LENGTH_LONG).show()
                        } else {
                            SiteCorner.start(this, name)
                        }
                    }
                }
            }
        } else {
            labels.add(getString(R.string.site_corner_link))
            actions.add { Toast.makeText(this, R.string.site_corner_not_linked, Toast.LENGTH_LONG).show() }
        }

        // A PC game in Android's picture-in-picture, through TunaReceive
        if (withReceiver) {
            labels.add(getString(R.string.corner_sound))
            actions.add { Corner.send(this, Corner.SOUND) }
            labels.add(getString(R.string.corner_full))
            actions.add { Corner.send(this, Corner.FULL) }
            labels.add(getString(R.string.corner_close))
            actions.add { Corner.send(this, Corner.CLOSE) }
            games.forEach { game ->
                labels.add(getString(R.string.corner_start, game.label))
                actions.add {
                    asking = Corner.locked(this, game)
                    Corner.start(this, game) { finish() }
                }
            }
            if (games.isEmpty()) {
                labels.add(getString(R.string.corner_no_games))
                actions.add {
                    Toast.makeText(this, R.string.corner_no_games_long, Toast.LENGTH_LONG).show()
                }
            }
        }
        QuietDialog.Builder(this)
            .setTitle(R.string.corner_title)
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .setOnDismissListener { if (!asking) finish() }
            .show()
    }

    /** One of a few choices (size, corner), then this goes. */
    private fun pick(title: String, choices: Array<String>, current: Int, then: (Int) -> Unit) {
        asking = true
        QuietDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(choices, current) { dialog, which ->
                then(which)
                dialog.dismiss()
            }
            .setOnDismissListener { finish() }
            .show()
    }

    companion object {
        fun open(context: Context) {
            context.startActivity(Intent(context, CornerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
