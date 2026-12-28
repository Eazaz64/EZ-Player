package com.eazaz.ezplayer

import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

val ui = Handler(Looper.getMainLooper())
private val io = Executors.newFixedThreadPool(3)

/** Runs [work] in the background, then [done] on the screen thread. */
fun <T> bg(work: () -> T, done: (Result<T>) -> Unit) {
    io.execute {
        val r = runCatching(work)
        ui.post { done(r) }
    }
}

@SuppressLint("StaticFieldLeak")
lateinit var app: Context

/** The user's settings. */
object Prefs {
    lateinit var sp: SharedPreferences

    fun init(c: Context) {
        sp = c.getSharedPreferences("settings", Context.MODE_PRIVATE)
    }

    private fun put(f: SharedPreferences.Editor.() -> Unit) = sp.edit().apply(f).apply()

    var folderLabel: Int get() = sp.getInt("label", 0); set(v) = put { putInt("label", v) }     // 0 time, 1 size, 2 nothing
    var cols: Int get() = sp.getInt("cols", 3); set(v) = put { putInt("cols", v) }
    var accent: Int get() = sp.getInt("accent", 0xFF2563EB.toInt()); set(v) = put { putInt("accent", v) }
    var byName: Boolean get() = sp.getBoolean("byName", false); set(v) = put { putBoolean("byName", v) }
    var grid: Boolean get() = sp.getBoolean("grid", false); set(v) = put { putBoolean("grid", v) }
    var skip: Int get() = sp.getInt("skip", 10); set(v) = put { putInt("skip", v) }
    var autoNext: Boolean get() = sp.getBoolean("next", true); set(v) = put { putBoolean("next", v) }
    var resume: Boolean get() = sp.getBoolean("resume", true); set(v) = put { putBoolean("resume", v) }
    var hold: Float get() = sp.getFloat("hold", 2f); set(v) = put { putFloat("hold", v) }
    var fit: Int get() = sp.getInt("fit", 0); set(v) = put { putInt("fit", v) }
    var subLang: String get() = sp.getString("subLang", "en")!!; set(v) = put { putString("subLang", v) }
    var audioLang: String get() = sp.getString("audioLang", "en")!!; set(v) = put { putString("audioLang", v) }
    var subSize: Int get() = sp.getInt("subSize", 20); set(v) = put { putInt("subSize", v) }
    var engine: Int get() = sp.getInt("engine", 0); set(v) = put { putInt("engine", v) }        // 0 VLC, 1 light
    var bio: String? get() = sp.getString("bio", null); set(v) = put { putString("bio", v) }

    var hidden: Set<String>
        get() = HashSet(sp.getStringSet("hidden", emptySet())!!)
        set(v) = put { putStringSet("hidden", v) }

    fun sort(scope: String) = Sort.entries[sp.getInt("sort_$scope", 0).coerceIn(0, Sort.entries.size - 1)]
    fun asc(scope: String) = sp.getBoolean("asc_$scope", true)
    fun setSort(scope: String, s: Sort, asc: Boolean) = put { putInt("sort_$scope", s.ordinal); putBoolean("asc_$scope", asc) }

    var alias: Map<String, String>
        get() = toMap(JSONObject(sp.getString("alias", "{}")!!))
        set(v) = put { putString("alias", JSONObject(v).toString()) }

    /** Remembered subtitle and audio choice of a series. */
    fun lang(k: String): String? = sp.getString("lang_$k", null)
    fun setLang(k: String, v: String) = put { putString("lang_$k", v) }
}

fun toMap(o: JSONObject): Map<String, String> {
    val m = LinkedHashMap<String, String>()
    for (k in o.keys()) m[k] = o.getString(k)
    return m
}

/** Remembers where each normal video was stopped. Private videos never go in here. */
object States {
    private class Db(c: Context) : SQLiteOpenHelper(c, "state.db", null, 2) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE s(path TEXT PRIMARY KEY, pos INTEGER, last INTEGER, done INTEGER, fav INTEGER)")
            onUpgrade(db, 1, 2)
        }

        // Version 2 also remembers lengths that Android does not know
        override fun onUpgrade(db: SQLiteDatabase, a: Int, b: Int) =
            db.execSQL("CREATE TABLE IF NOT EXISTS d(path TEXT PRIMARY KEY, size INTEGER, dur INTEGER)")
    }

    private val db by lazy { Db(app) }

    @Synchronized
    fun fill(list: List<Video>) {
        val m = list.associateBy { it.path }
        db.readableDatabase.rawQuery("SELECT path,pos,last,done,fav FROM s", null).use { c ->
            while (c.moveToNext()) m[c.getString(0)]?.let {
                it.pos = c.getLong(1)
                it.last = c.getLong(2)
                it.done = c.getInt(3) == 1
                it.fav = c.getInt(4) == 1
            }
        }
        if (list.any { it.duration <= 0 }) db.readableDatabase.rawQuery("SELECT path,size,dur FROM d", null).use { c ->
            while (c.moveToNext()) m[c.getString(0)]?.let { if (it.duration <= 0 && it.size == c.getLong(1)) it.duration = c.getLong(2) }
        }
    }

    @Synchronized
    fun saveLength(v: Video, ms: Long) {
        val cv = ContentValues()
        cv.put("path", v.path)
        cv.put("size", v.size)
        cv.put("dur", ms)
        db.writableDatabase.insertWithOnConflict("d", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun save(v: Video, path: String = v.path) {
        val cv = ContentValues()
        cv.put("path", path)
        cv.put("pos", v.pos)
        cv.put("last", v.last)
        cv.put("done", if (v.done) 1 else 0)
        cv.put("fav", if (v.fav) 1 else 0)
        db.writableDatabase.insertWithOnConflict("s", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun remove(path: String) {
        db.writableDatabase.delete("s", "path=?", arrayOf(path))
    }
}

/** Saves the position of any video to the right place. */
fun saveState(v: Video) {
    if (v.link != null) return
    // The lists may have been read again since playing began, so update the copy on screen too
    (if (v.private) Vault.videos else Library.videos).firstOrNull { it.key == v.key }?.let {
        if (it !== v) { it.pos = v.pos; it.last = v.last; it.done = v.done; it.fav = v.fav }
    }
    if (v.private) Vault.saveState(v) else io.execute { runCatching { States.save(v) } }
}

/** Finds the length of videos when Android's own list says 0, then remembers it. */
object Lengths {
    private val worker = Executors.newSingleThreadExecutor()
    private val failed = java.util.Collections.synchronizedSet(HashSet<String>())
    @Volatile private var busy = false

    /** Reads the missing lengths in the background. [show] updates the screen now and then. */
    fun fix(show: () -> Unit) {
        if (busy) return
        val list = (Library.videos + Vault.videos).filter { it.duration <= 0 && it.link == null && it.key !in failed }
        if (list.isEmpty()) return
        busy = true
        worker.execute {
            var shown = System.currentTimeMillis()
            for (v in list) {
                val ms = runCatching { read(v) }.getOrDefault(0L)
                if (ms > 0) learn(v, ms) else if (!v.private || Vault.isOpen) failed.add(v.key)
                val t = System.currentTimeMillis()
                if (t - shown > 2500) {
                    shown = t
                    ui.post(show)
                }
            }
            busy = false
            ui.post(show)
        }
    }

    private fun read(v: Video): Long {
        val r = MediaMetadataRetriever()
        try {
            if (v.private) r.setDataSource(Vault.reader(Vault.session ?: return 0, v.vaultId!!)) else r.setDataSource(v.path)
            return r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
        } finally {
            runCatching { r.release() }
        }
    }

    /** Also used by the player, which knows the length of every video that it can play. */
    fun learn(v: Video, ms: Long) {
        v.duration = ms
        // The list may have been read again since, so update the copy on screen too
        (if (v.private) Vault.videos else Library.videos).firstOrNull { it.key == v.key }?.duration = ms
        if (v.private) Vault.saveLength(v, ms) else runCatching { States.saveLength(v, ms) }
    }
}

object Library {
    @Volatile var videos: List<Video> = emptyList()
    @Volatile var loaded = false
    private val exts = setOf("mp4", "mkv", "webm", "avi", "mov", "m4v", "3gp", "ts", "m2ts", "mts", "flv", "mpg", "mpeg", "wmv", "ogv")
    val root: File get() = Environment.getExternalStorageDirectory()

    /** Reads Android's own list of videos, so it stays fast with thousands of files. */
    fun load(): List<Video> {
        val out = ArrayList<Video>()
        val col = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val want = arrayOf(
            MediaStore.Video.Media._ID, MediaStore.Video.Media.DATA, MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DURATION, MediaStore.Video.Media.DATE_MODIFIED,
        )
        app.contentResolver.query(col, want, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val path = c.getString(1) ?: continue
                if ("/Android/data/" in path || "/.EZPlayer/" in path) continue
                out.add(Video(path, path.substringAfterLast('/'), path, c.getLong(2), c.getLong(3), c.getLong(4) * 1000, c.getLong(0)))
            }
        }
        States.fill(out)
        return out
    }

    fun refresh(done: () -> Unit) = bg({ load() }) {
        it.getOrNull()?.let { l -> videos = l }
        loaded = true
        done()
    }

    fun visible(): List<Video> {
        val h = Prefs.hidden
        return if (h.isEmpty()) videos else videos.filter { it.folder !in h }
    }

    /** Looks through the storage for videos that Android has not noticed yet. */
    fun deepScan(): Int {
        val known = videos.mapTo(HashSet()) { it.path }
        val fresh = ArrayList<String>()
        root.walkTopDown().onEnter { d ->
            !d.name.startsWith(".") && d.path != root.path + "/Android" && !File(d, ".nomedia").exists()
        }.forEach { f ->
            if (f.extension.lowercase() in exts && f.path !in known && !f.name.startsWith(".") && f.isFile) fresh.add(f.path)
        }
        scan(fresh)
        return fresh.size
    }

    /** Tells Android about new or removed files and waits a moment for it to finish. */
    fun scan(paths: List<String>) {
        if (paths.isEmpty()) return
        val left = java.util.concurrent.CountDownLatch(paths.size)
        MediaScannerConnection.scanFile(app, paths.toTypedArray(), null) { _, _ -> left.countDown() }
        left.await(minOf(60L, 5L + paths.size / 20), TimeUnit.SECONDS)
    }

    fun delete(v: Video) {
        val f = File(v.path)
        if (f.exists() && !f.delete()) throw java.io.IOException("Could not delete ${v.name}")
        States.remove(v.path)
        scan(listOf(v.path))
    }

    fun rename(v: Video, title: String) {
        val clean = title.trim().replace(Regex("""[/\\:*?"<>|]"""), "_")
        if (clean.isEmpty()) throw java.io.IOException("Enter a name")
        val ext = v.name.substringAfterLast('.', "")
        val f = File(v.path)
        val to = File(f.parentFile, if (ext.isEmpty()) clean else "$clean.$ext")
        if (to.path == f.path) return
        if (to.exists() && !to.path.equals(f.path, true)) throw java.io.IOException("That name is already used")
        if (!f.renameTo(to)) throw java.io.IOException("Could not rename")
        for (s in subtitlesOf(f)) s.renameTo(File(f.parentFile, clean + s.name.substring(baseName(f.name).length)))
        States.save(v, to.path)
        States.remove(v.path)
        scan(listOf(v.path, to.path))
    }

    /** Subtitle files that belong to a video: A_4.srt, A_4.en.srt ... */
    fun subtitlesOf(video: File): List<File> {
        val base = baseName(video.name).lowercase() + "."
        return video.parentFile?.listFiles { f ->
            val n = f.name.lowercase()
            n.startsWith(base) && n.substringAfterLast('.') in setOf("srt", "ass", "ssa", "vtt")
        }?.sortedBy { it.name }.orEmpty()
    }

    fun uri(v: Video): Uri =
        if (v.link != null) Uri.parse(v.link)
        else if (v.mediaId >= 0) ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v.mediaId) else Uri.fromFile(File(v.path))
}

/** Loads pictures for the tiles, newest request first. */
object Thumbs {
    private val mem = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 6).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val queue = object : LinkedBlockingDeque<Runnable>() {
        override fun offer(e: Runnable) = super.offerFirst(e)
    }
    private val pool = ThreadPoolExecutor(4, 4, 10, TimeUnit.SECONDS, queue)
    private val tint = intArrayOf(
        0xFFC9D6DF.toInt(), 0xFFE3D5CA.toInt(), 0xFFB8C4B0.toInt(), 0xFFD6C6E1.toInt(), 0xFFA7BBC7.toInt(),
        0xFFE8DCC2.toInt(), 0xFFBFCFC3.toInt(), 0xFFD9C3B0.toInt(), 0xFFC4CBD9.toInt(), 0xFFDDE3D0.toInt(),
    )

    fun color(v: Video?) = tint[(v?.name.hashCode() and 0x7fffffff) % tint.size]

    /** The normal picture of a video, from 20% into it. */
    fun into(img: ImageView, v: Video?) = show(img, v, v?.key.orEmpty()) { load(it) }

    /** Continue watching: the scene where the user stopped. */
    fun scene(img: ImageView, v: Video) = show(img, v, v.key + "@" + v.pos / 1000) { loadScene(it) ?: load(it) }

    private fun show(img: ImageView, v: Video?, tag: String, work: (Video) -> Bitmap?) {
        img.setTag(R.id.thumb, tag)
        img.background = GradientDrawable().apply { setColor(color(v)) }
        if (v == null) return img.setImageDrawable(null)
        val hit = mem.get(tag)
        if (hit != null) return img.setImageBitmap(hit)
        img.setImageDrawable(null)
        pool.execute {
            if (img.getTag(R.id.thumb) != tag) return@execute       // scrolled away already
            val b = runCatching { work(v) }.getOrNull() ?: return@execute
            ui.post {
                if (v.private && !Vault.isOpen) return@post
                mem.put(tag, b)
                if (img.getTag(R.id.thumb) == tag) {
                    img.setImageBitmap(b)
                    img.alpha = 0f
                    img.animate().alpha(1f).setDuration(140).start()
                }
            }
        }
    }

    fun forgetPrivate() {
        for (k in mem.snapshot().keys) if (k.startsWith("vault:")) mem.remove(k)
    }

    private val dir: File get() = File(app.cacheDir, "pictures")
    private fun prefix(v: Video) = Integer.toHexString(v.path.hashCode()) + "_"

    /** Removes every saved picture of a video, for example after it was locked. */
    fun forget(v: Video) {
        dir.listFiles { f -> f.name.startsWith(prefix(v)) }?.forEach { it.delete() }
    }

    /** The pictures of version 1.1 and older came from the black start of the video. */
    fun removeOld() {
        File(app.cacheDir, "thumbs").deleteRecursively()
    }

    private fun saved(name: String, make: () -> Bitmap?): Bitmap? {
        val f = File(dir, name)
        if (f.exists()) BitmapFactory.decodeFile(f.path)?.let { return it }
        val b = make() ?: return null
        dir.mkdirs()
        val tmp = File(f.path + "." + System.nanoTime())
        tmp.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 82, it) }
        tmp.renameTo(f)
        return b
    }

    private fun load(v: Video): Bitmap? =
        if (v.private) Vault.thumb(v) else saved(prefix(v) + java.lang.Long.toHexString(v.size + v.date)) { make(v) }

    private fun loadScene(v: Video): Bitmap? {
        val at = if (v.duration > 0) v.pos.coerceIn(0, maxOf(0, v.duration - 1000)) else v.pos
        // Private scenes stay in memory only and are never written to the phone
        if (v.private) return Vault.session?.let { k -> frame(at) { it.setDataSource(Vault.reader(k, v.vaultId!!)) } }
        val name = prefix(v) + "s" + v.pos / 1000
        dir.listFiles { f -> f.name.startsWith(prefix(v) + "s") && f.name != name }?.forEach { it.delete() }
        return saved(name) { frame(at) { it.setDataSource(v.path) } }
    }

    /** A picture from 20% into the video, because many videos start with a black screen. */
    fun make(v: Video): Bitmap? =
        frame(fifth(v)) { it.setDataSource(v.path) }
            ?: if (v.mediaId >= 0) runCatching { app.contentResolver.loadThumbnail(Library.uri(v), Size(480, 480), null) }.getOrNull() else null

    /** -1 when the length is not known yet: then [frame] asks the video itself. */
    fun fifth(v: Video) = if (v.duration > 0) v.duration / 5 else -1L

    fun frame(ms: Long, open: (MediaMetadataRetriever) -> Unit): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            open(r)
            val at = if (ms >= 0) ms else (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0) / 5
            r.getScaledFrameAtTime(at * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 480)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { r.release() }
        }
    }
}
