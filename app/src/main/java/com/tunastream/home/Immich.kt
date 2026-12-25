package com.tunastream.home

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.util.JsonReader
import android.util.JsonToken
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale

/**
 * Photos from the viewer's own Immich server, behind the home screen and on the screen saver:
 * whichever albums they choose, kept up to date, so a photo added to one of them on a phone comes
 * up on the TV by itself.
 *
 * TunaHome only reads, with an API key the viewer makes in Immich. The key stays on this TV: it's
 * kept out of saved layouts, reports and Android's backup, and is sent to that server only.
 *
 * Written for Immich 2, 3 and 4, which list an album's photos in three different ways. Asked in a
 * way it doesn't know, a server could leave out the album and answer with every photo it has, so
 * an answer bigger than the album is never shown.
 */
object Immich {
    private const val TAG = "TunaHome"

    class Album(val id: String, val name: String, val count: Int)
    class Photo(val id: String, val title: String)

    /** Why something didn't work, in words for the viewer. */
    class Failed(val text: Int, val detail: String = "") : IOException(detail) {
        fun say(context: Context): String = context.getString(text, detail)
    }

    // ------------------------------------------------------------------ the server and its key

    private class Server(val address: String, val key: String)

    private val lock = Any()
    @Volatile
    private var known: Server? = null
    @Volatile
    private var looked = false

    /** Where Android's backup never looks. */
    private fun serverFile(context: Context) = File(context.noBackupFilesDir, "immich.json")

    private fun server(context: Context): Server? {
        if (!looked) synchronized(lock) {
            if (!looked) {
                known = try {
                    val json = JSONObject(serverFile(context).readText())
                    Server(json.getString("address"), json.getString("key"))
                } catch (e: Exception) {
                    null
                }
                looked = true
            }
        }
        return known
    }

    fun isSetUp(context: Context): Boolean = server(context) != null

    /** The server's address, for showing; empty when there is none. */
    fun address(context: Context): String = server(context)?.address ?: ""

    /**
     * Connects to the server at [typed] (as someone would type it) with [typedKey], and keeps both
     * if it lets TunaHome see its albums, which it gives back. Slow: off the main thread.
     */
    fun connect(context: Context, typed: String, typedKey: String): List<Album> {
        val key = typedKey.trim()
        // (letters and digits only: anything else is a slip, and must not reach a request)
        if (key.isEmpty() || !key.all { it.code in 33..126 }) throw Failed(R.string.immich_bad_key)
        val address = find(typed)
        val server = Server(address, key)
        val albums = albums(server)
        serverFile(context).writeText(JSONObject().put("address", address).put("key", key).toString())
        synchronized(lock) {
            known = server
            looked = true
        }
        forgetList(context)
        return albums
    }

    /** Forgets the server, its key and every photo kept from it. */
    fun forget(context: Context) {
        synchronized(lock) {
            serverFile(context).delete()
            known = null
            looked = true
        }
        setAlbums(context, emptyList())
        dir(context).deleteRecursively()
    }

    /** The addresses [typed] could mean, the likeliest first. */
    internal fun candidates(typed: String): List<String> {
        var text = typed.trim()
        if (text.isEmpty()) return emptyList()
        val scheme = when {
            text.startsWith("http://", ignoreCase = true) -> "http"
            text.startsWith("https://", ignoreCase = true) -> "https"
            else -> null
        }
        if (scheme != null) text = text.substring(scheme.length + 3)
        // Only the server: pasted from a browser, a page's path can come with it
        val host = text.substringBefore('/').substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        if (host.isEmpty() || host.any { it.isWhitespace() || it == '@' }) return emptyList()
        val noPort = !host.startsWith("[") && !host.contains(':')
        if (scheme != null) return listOfNotNull("$scheme://$host", "http://$host:2283".takeIf { noPort && scheme == "http" })
        val name = host.substringBefore(':')
        val atHome = !name.contains('.') || name.all { it.isDigit() || it == '.' } || host.startsWith("[") ||
            HOME_NAMES.any { name.endsWith(it) }
        return when {
            // Immich's own port, when none was typed
            atHome -> listOfNotNull("http://$host:2283".takeIf { noPort }, "http://$host", "https://$host")
            // An address on the internet: the key only goes there unprotected if http:// was typed
            noPort -> listOf("https://$host")
            else -> listOf("https://$host", "http://$host")
        }
    }

    private val HOME_NAMES = listOf(".local", ".lan", ".home", ".internal", ".home.arpa")

    /** The one of [typed]'s addresses where Immich answers. No key is sent yet. */
    private fun find(typed: String): String {
        val tries = candidates(typed)
        if (tries.isEmpty()) throw Failed(R.string.immich_bad_address)
        var problem: Failed? = null
        for (address in tries) {
            try {
                ping(address)?.let { return it }
                problem = problem ?: Failed(R.string.immich_not_there, address)
            } catch (e: Failed) {
                problem = problem ?: e
            }
        }
        throw problem ?: Failed(R.string.immich_not_there, tries.first())
    }

    /** [address] (or its https one, if it sends there) if Immich answers at it. */
    private fun ping(address: String): String? {
        val conn = open("$address/api/server/ping", null)
        try {
            val code = answerOf(conn)
            if (code in 300..399) {
                val to = conn.getHeaderField("Location") ?: return null
                val here = URI(address)
                val there = try { URI(address).resolve(to) } catch (e: Exception) { return null }
                // Only the same server, made secure
                if (there.scheme == "https" && here.scheme == "http" && there.host.equals(here.host, ignoreCase = true)) {
                    return ping("https://" + there.authority)
                }
                return null
            }
            if (code != 200) return null
            val said = conn.inputStream.use { String(readAll(it, 10_000), Charsets.UTF_8) }
            return address.takeIf { said.contains("pong") }
        } finally {
            conn.disconnect()
        }
    }

    // ------------------------------------------------------------------ asking it things

    /** Never follows the server elsewhere: the key goes nowhere but the address it was given for. */
    private fun open(address: String, key: String?): HttpURLConnection {
        val conn = URL(address).openConnection() as HttpURLConnection
        conn.connectTimeout = 8_000
        conn.readTimeout = 25_000
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        conn.setRequestProperty("User-Agent", "TunaHome/" + BuildConfig.VERSION_NAME)
        if (key != null) conn.setRequestProperty("x-api-key", key)
        return conn
    }

    /** The answer's number, or [Failed] saying why there was none. */
    private fun answerOf(conn: HttpURLConnection): Int = try {
        conn.responseCode
    } catch (e: javax.net.ssl.SSLException) {
        throw Failed(R.string.immich_not_secure, conn.url.host)
    } catch (e: IOException) {
        Log.i(TAG, "Immich: ${conn.url.host}: $e")
        throw Failed(R.string.immich_no_answer, conn.url.host)
    }

    /** One request with the key, its answer read by [read]. */
    private fun <T> ask(server: Server, path: String, body: String? = null, read: (InputStream) -> T): T {
        val conn = open(server.address + "/api" + path, server.key)
        try {
            if (body != null) {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                val bytes = body.toByteArray()
                conn.setFixedLengthStreamingMode(bytes.size)
                try {
                    conn.outputStream.use { it.write(bytes) }
                } catch (e: javax.net.ssl.SSLException) {
                    throw Failed(R.string.immich_not_secure, conn.url.host)
                } catch (e: IOException) {
                    throw Failed(R.string.immich_no_answer, conn.url.host)
                }
            }
            when (val code = answerOf(conn)) {
                200, 201 -> return try {
                    conn.inputStream.use(read)
                } catch (e: Failed) {
                    throw e
                } catch (e: IOException) {
                    throw Failed(R.string.immich_no_answer, conn.url.host)
                } catch (e: RuntimeException) {
                    // Not what Immich says: something else is at that address now
                    Log.w(TAG, "Immich: $path: $e")
                    throw Failed(R.string.immich_odd_answer, "200")
                }
                401 -> throw Failed(R.string.immich_wrong_key)
                403 -> {
                    val said = try {
                        conn.errorStream?.use { String(readAll(it, 20_000), Charsets.UTF_8) } ?: ""
                    } catch (e: IOException) {
                        ""
                    }
                    val missing = Regex("[a-zA-Z]+\\.[a-zA-Z]+").find(said.substringAfter("permission", ""))?.value
                    throw Failed(R.string.immich_not_allowed, missing ?: "album.read, asset.read, asset.view")
                }
                else -> {
                    Log.w(TAG, "Immich: $path answered $code")
                    throw Failed(R.string.immich_odd_answer, code.toString())
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun readAll(input: InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(32 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) return out.toByteArray()
            out.write(buf, 0, n)
            if (out.size() > max) throw IOException("too big")
        }
    }

    private fun json(input: InputStream) = JsonReader(input.reader(Charsets.UTF_8).buffered())

    private fun JsonReader.text(): String =
        if (peek() == JsonToken.STRING || peek() == JsonToken.NUMBER) nextString() else { skipValue(); "" }

    private fun JsonReader.number(): Int = text().toDoubleOrNull()?.toInt() ?: 0

    private fun JsonReader.each(read: (String) -> Unit) {
        if (peek() != JsonToken.BEGIN_OBJECT) return skipValue()
        beginObject()
        while (hasNext()) read(nextName())
        endObject()
    }

    /** Ids go into addresses and file names: only what an id is made of. */
    private fun safe(id: String) = id.isNotEmpty() && id.length <= 64 && id.all { it.isLetterOrDigit() && it.code < 128 || it == '-' }

    /** The server's version, such as 3 to 2 for 3.2. */
    private fun version(server: Server): Pair<Int, Int> = ask(server, "/server/version") { input ->
        var major = -1
        var minor = 0
        val reader = json(input)
        reader.each { name ->
            when (name) {
                "major" -> major = reader.number()
                "minor" -> minor = reader.number()
                else -> reader.skipValue()
            }
        }
        if (major < 0) throw Failed(R.string.immich_odd_answer, "version")
        major to minor
    }

    // ------------------------------------------------------------------ albums

    /** Every album the key's owner can see, theirs and shared with them, by name. Slow. */
    fun albums(context: Context): List<Album> = albums(server(context) ?: throw Failed(R.string.immich_not_set_up))

    private fun albums(server: Server): List<Album> {
        val shared = if (version(server).first >= 3) "isShared" else "shared"
        val all = LinkedHashMap<String, Album>()
        ask(server, "/albums", read = ::readAlbums).forEach { all[it.id] = it }
        try {
            // Some versions leave out albums shared by someone else unless asked for them
            ask(server, "/albums?$shared=true", read = ::readAlbums).forEach { all[it.id] = it }
        } catch (e: Failed) {
            Log.i(TAG, "Immich: shared albums: ${e.detail}")
        }
        return all.values.sortedBy { it.name.lowercase() }
    }

    private fun readAlbums(input: InputStream): List<Album> {
        val list = ArrayList<Album>()
        val reader = json(input)
        reader.beginArray()
        while (reader.hasNext()) {
            readAlbum(reader)?.let { list.add(it) }
        }
        reader.endArray()
        return list
    }

    /** One album; its photos too, into [photos], where the server still lists them there. */
    private fun readAlbum(reader: JsonReader, photos: MutableList<Photo>? = null): Album? {
        var id = ""
        var name = ""
        var count = 0
        reader.each { field ->
            when {
                field == "id" -> id = reader.text()
                field == "albumName" -> name = reader.text()
                field == "assetCount" -> count = reader.number()
                field == "assets" && photos != null -> readPhotos(reader, photos)
                else -> reader.skipValue()
            }
        }
        return if (safe(id)) Album(id, name, count) else null
    }

    private const val ALBUMS = "immich_albums"

    /** The albums chosen for this setup: id and name. */
    fun chosen(context: Context): List<Pair<String, String>> =
        (Prefs.of(context).getString(ALBUMS, "") ?: "").split('\n').mapNotNull { line ->
            val id = line.substringBefore('\t')
            if (safe(id)) id to line.substringAfter('\t', "") else null
        }

    fun setAlbums(context: Context, albums: List<Album>) {
        val text = albums.joinToString("\n") { it.id + "\t" + it.name.replace('\n', ' ').replace('\t', ' ') }
        Prefs.of(context).edit().putString(ALBUMS, text).apply()
        forgetList(context)
        Look.touch(context)
    }

    // ------------------------------------------------------------------ the photos in them

    /** Adds each photo in the list [reader] is at (no videos, nothing in the bin). */
    private fun readPhotos(reader: JsonReader, into: MutableList<Photo>) {
        if (reader.peek() != JsonToken.BEGIN_ARRAY) return reader.skipValue()
        reader.beginArray()
        while (reader.hasNext()) {
            var id = ""
            var type = ""
            var taken = ""
            var city = ""
            var gone = false
            reader.each { field ->
                when (field) {
                    "id" -> id = reader.text()
                    "type" -> type = reader.text()
                    "localDateTime" -> taken = reader.text()
                    "isTrashed" -> if (reader.peek() == JsonToken.BOOLEAN) gone = reader.nextBoolean() else reader.skipValue()
                    "exifInfo" -> reader.each { if (it == "city") city = reader.text() else reader.skipValue() }
                    else -> reader.skipValue()
                }
            }
            if (safe(id) && type == "IMAGE" && !gone) into.add(Photo(id, title(city, taken)))
        }
        reader.endArray()
    }

    /** "Lisbon · 12 May 2024", as much of it as Immich knows. */
    internal fun title(city: String, taken: String): String {
        val day = try {
            val date = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }.parse(taken.take(10))
            java.text.DateFormat.getDateInstance(java.text.DateFormat.LONG).format(date!!)
        } catch (e: Exception) {
            ""
        }
        return listOf(city, day).filter { it.isNotBlank() }.joinToString(" · ").replace('\n', ' ').replace('\t', ' ')
    }

    /** An album's photos, asked for the way this version of Immich wants. */
    private fun photosOf(server: Server, version: Pair<Int, Int>, id: String): List<Photo> {
        val listed = ArrayList<Photo>()
        val album = ask(server, "/albums/$id") { readAlbum(json(it), listed) } ?: throw Failed(R.string.immich_odd_answer, "album")
        val (major, minor) = version
        if (major < 3) return listed

        val byFilter = major > 3 || minor >= 2
        val found = LinkedHashMap<String, Photo>()
        var next: String? = null
        do {
            val body = JSONObject().put("size", PAGE)
            if (byFilter) {
                body.put("filter", JSONObject()
                    .put("albumIds", JSONObject().put("any", org.json.JSONArray().put(id)))
                    .put("type", JSONObject().put("eq", "IMAGE")))
                next?.let { body.put("cursor", it) }
            } else {
                body.put("albumIds", org.json.JSONArray().put(id)).put("type", "IMAGE").put("page", next?.toIntOrNull() ?: 1)
            }
            val before = next
            val page = ArrayList<Photo>()
            next = ask(server, "/search/metadata", body.toString()) { input ->
                var following: String? = null
                val reader = json(input)
                reader.each { part ->
                    if (part != "assets") reader.skipValue() else reader.each { field ->
                        when (field) {
                            "items" -> readPhotos(reader, page)
                            (if (byFilter) "nextCursor" else "nextPage") -> following = reader.text().ifEmpty { null }
                            else -> reader.skipValue()
                        }
                    }
                }
                following
            }
            page.forEach { found[it.id] = it }
            // More than the album holds (counted again, in case some were just added): the server
            // didn't keep to the album, and its other photos aren't for showing
            if (found.size > album.count) {
                val now = ask(server, "/albums/$id") { readAlbum(json(it)) }?.count ?: 0
                if (found.size > now) {
                    Log.w(TAG, "Immich: ${found.size} photos given for an album of $now: none of them used")
                    throw Failed(R.string.immich_not_the_album)
                }
            }
        } while (next != null && next != before && page.isNotEmpty() && found.size < MOST)
        return found.values.toList()
    }

    // ------------------------------------------------------------------ kept on the TV

    private const val PAGE = 250
    private const val MOST = 5000
    private const val DUE_MS = 4L * 60 * 1000
    private const val KEPT_PHOTOS = 80
    private const val MAX_PHOTO = 40 * 1024 * 1024

    private class Listed(val of: String, val photos: List<Photo>)

    @Volatile
    private var list: Listed? = null
    @Volatile
    private var listedAt = 0L

    private fun dir(context: Context) = File(context.cacheDir, "immich")
    private fun listFile(context: Context) = File(dir(context), "list.txt")

    /** What the kept list is a list of: this server's chosen albums. */
    private fun wanted(context: Context) = address(context) + " " + chosen(context).joinToString(",") { it.first }

    private fun forgetList(context: Context) {
        list = null
        listedAt = 0
        listFile(context).delete()
    }

    /** Whether it's time to ask the server again. */
    fun isDue(): Boolean = listedAt == 0L || SystemClock.elapsedRealtime() - listedAt > DUE_MS

    fun lookAgain() {
        listedAt = 0
    }

    /** The photos as last listed, at once and without the server. Off the main thread. */
    fun saved(context: Context): List<Photo> {
        val of = wanted(context)
        list?.let { if (it.of == of) return it.photos }
        val lines = try {
            listFile(context).readLines()
        } catch (e: IOException) {
            return emptyList()
        }
        if (lines.firstOrNull() != of) return emptyList()
        val photos = lines.drop(1).mapNotNull { line ->
            val id = line.substringBefore('\t')
            if (safe(id)) Photo(id, line.substringAfter('\t', "")) else null
        }
        list = Listed(of, photos)
        return photos
    }

    /** Asks the server for the chosen albums' photos now. [Failed] says why not. Slow. */
    fun refresh(context: Context): Unit = synchronized(this) {
        val server = server(context) ?: throw Failed(R.string.immich_not_set_up)
        val albums = chosen(context)
        if (albums.isEmpty()) throw Failed(R.string.immich_no_albums)
        val of = wanted(context)
        val version = version(server)
        val all = LinkedHashMap<String, Photo>()
        var problem: Failed? = null
        var read = 0
        for ((id, _) in albums) {
            if (all.size >= MOST) break
            try {
                photosOf(server, version, id).forEach { all[it.id] = it }
                read++
            } catch (e: Failed) {
                // One album gone from the server doesn't stop the others
                problem = e
            }
        }
        if (read == 0) throw problem ?: Failed(R.string.immich_no_albums)
        // (the choice may have changed while it was being asked)
        if (of != wanted(context)) return
        val photos = all.values.take(MOST)
        list = Listed(of, photos)
        listedAt = SystemClock.elapsedRealtime()
        try {
            dir(context).mkdirs()
            listFile(context).writeText(of + "\n" + photos.joinToString("\n") { it.id + "\t" + it.title })
        } catch (e: IOException) {
            Log.w(TAG, "Immich: couldn't keep the list: $e")
        }
        Log.i(TAG, "Immich: ${photos.size} photos in $read album(s), Immich ${version.first}.${version.second}")
    }

    private fun photoFile(context: Context, id: String) = File(dir(context), "$id.photo")

    /** The listed photos whose pictures are on the TV already, for when the server is away. */
    fun kept(context: Context): List<Photo> {
        val here = dir(context).list()?.toSet() ?: return emptyList()
        return saved(context).filter { "${it.id}.photo" in here }
    }

    /** One photo, big enough for the TV, from what's kept or the server. Slow. */
    fun picture(context: Context, id: String): Bitmap? {
        if (!safe(id)) return null
        val file = photoFile(context, id)
        if (!file.exists()) {
            val server = server(context) ?: throw Failed(R.string.immich_not_set_up)
            val bytes = ask(server, "/assets/$id/thumbnail?size=preview") { readAll(it, MAX_PHOTO) }
            dir(context).mkdirs()
            val part = File.createTempFile("photo", ".part", dir(context))
            try {
                part.writeBytes(bytes)
                if (!part.renameTo(file)) throw IOException("rename")
            } catch (e: IOException) {
                part.delete()
                throw e
            }
            tidy(context)
        } else {
            file.setLastModified(System.currentTimeMillis())
        }
        val picture = Pictures.decode(context, Uri.fromFile(file), 1920, 1080)
        if (picture == null) file.delete()
        return picture
    }

    /** Keeps the photos shown last, and no more than that. */
    private fun tidy(context: Context) {
        val now = System.currentTimeMillis()
        val files = dir(context).listFiles() ?: return
        files.filter { it.name.endsWith(".part") && now - it.lastModified() > 10 * 60 * 1000 }.forEach { it.delete() }
        files.filter { it.name.endsWith(".photo") }.sortedByDescending { it.lastModified() }.drop(KEPT_PHOTOS).forEach { it.delete() }
    }
}
