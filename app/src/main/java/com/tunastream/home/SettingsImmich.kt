package com.tunastream.home

import android.content.Intent
import android.widget.Toast
import kotlin.concurrent.thread

// TunaHome settings, Background: photos from the viewer's Immich server.

internal fun SettingsActivity.immichRows() {
    val setUp = Immich.isSetUp(this)
    row(R.string.immich_server, if (setUp) Immich.address(this) else getString(R.string.immich_server_none)) { immichServer() }
    if (!setUp) return
    val albums = Immich.chosen(this)
    row(R.string.immich_albums, if (albums.isEmpty()) getString(R.string.immich_albums_none) else albums.joinToString(", ") { it.second }) {
        immichAlbums()
    }
    if (albums.isNotEmpty()) {
        row(R.string.immich_look_now, getString(R.string.immich_look_now_summary)) {
            immichWork({
                Immich.refresh(it)
                Immich.saved(it).size
            }) { count ->
                Look.touch(this)
                Toast.makeText(this, resources.getQuantityString(R.plurals.immich_photos, count, count), Toast.LENGTH_LONG).show()
                changed()
            }
        }
    }
}

/** Where the server is and its key: from the phone, or typed here. */
internal fun SettingsActivity.immichServer() {
    val names = arrayListOf(getString(R.string.immich_from_phone), getString(R.string.immich_type_here))
    if (Immich.isSetUp(this)) names.add(getString(R.string.immich_forget))
    QuietDialog.Builder(this)
        .setTitle(R.string.immich_server)
        .setItems(names.toTypedArray()) { _, which ->
            when (which) {
                0 -> startActivity(Intent(this, PhoneSetupActivity::class.java))
                1 -> askForText(R.string.immich_address_title, Immich.address(this), url = true) { address ->
                    askForText(R.string.immich_key_title, "", url = true) { key ->
                        immichWork({ Immich.connect(it, address, key) }) { immichPick(it) }
                    }
                }
                else -> {
                    Immich.forget(this)
                    if (Backdrop.SOURCE.get(this) == Backdrop.SOURCE_IMMICH) Backdrop.SOURCE.set(this, Backdrop.SOURCE_THEME)
                    changed()
                }
            }
        }
        .setNegativeButton(R.string.cancel, null)
        .show()
}

internal fun SettingsActivity.immichAlbums() = immichWork({ Immich.albums(it) }) { immichPick(it) }

/** The albums, any number of them ticked. Choosing some makes them the background. */
private fun SettingsActivity.immichPick(albums: List<Immich.Album>) {
    if (albums.isEmpty()) {
        QuietDialog.Builder(this).setMessage(R.string.immich_none_there).setPositiveButton(R.string.close, null).show()
        build()
        return
    }
    val before = Immich.chosen(this).map { it.first }.toSet()
    val ticked = BooleanArray(albums.size) { albums[it].id in before }
    val names = albums.map { it.name + "  ·  " + resources.getQuantityString(R.plurals.immich_items, it.count, it.count) }
    QuietDialog.Builder(this)
        .setTitle(R.string.immich_albums)
        .setMultiChoiceItems(names.toTypedArray(), ticked) { _, which, on -> ticked[which] = on }
        .setPositiveButton(R.string.done) { _, _ ->
            val picked = albums.filterIndexed { i, _ -> ticked[i] }
            Immich.setAlbums(this, picked)
            if (picked.isNotEmpty()) Backdrop.SOURCE.set(this, Backdrop.SOURCE_IMMICH)
            changed()
        }
        .setNegativeButton(R.string.cancel, null)
        .show()
}

/** Asks the server something off the main thread, saying so meanwhile, and what went wrong if it did. */
private fun <T> SettingsActivity.immichWork(job: (android.content.Context) -> T, then: (T) -> Unit) {
    Toast.makeText(this, R.string.immich_asking, Toast.LENGTH_SHORT).show()
    val app = applicationContext
    thread(name = "TunaHome Immich") {
        val answer = try {
            Result.success(job(app))
        } catch (e: Exception) {
            Result.failure(e)
        }
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            answer.onSuccess(then).onFailure { e ->
                QuietDialog.Builder(this)
                    .setTitle(R.string.bg_immich)
                    .setMessage((e as? Immich.Failed)?.say(this) ?: e.toString())
                    .setPositiveButton(R.string.close, null)
                    .show()
            }
        }
    }
}
