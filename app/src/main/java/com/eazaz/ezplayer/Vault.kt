package com.eazaz.ezplayer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.net.Uri
import android.os.Environment
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.KeyStore
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class Cancelled : IOException("Cancelled")

/**
 * Private videos. They sit encrypted in a hidden folder in the phone storage, so they
 * survive an app update or reinstall. One random key encrypts everything. That key is
 * itself stored encrypted: once with the password and once with the recovery code.
 */
object Vault {
    private const val ROUNDS = 210_000
    private const val BIO = "ezplayer_fingerprint"
    private val writer = Executors.newSingleThreadExecutor()

    @Volatile private var key: ByteArray? = null
    @Volatile var videos: List<Video> = emptyList()
    @Volatile var alias: Map<String, String> = emptyMap()
    @Volatile private var langs: Map<String, String> = emptyMap()

    val isOpen: Boolean get() = key != null
    val session: ByteArray? get() = key
    private val dir: File get() = File(Environment.getExternalStorageDirectory(), ".EZPlayer")
    private val meta: File get() = File(dir, "vault.json")
    private val index: File get() = File(dir, "index.bin")
    fun exists() = meta.exists()

    private fun enc(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun dec(s: String) = Base64.decode(s, Base64.NO_WRAP)

    private fun write(f: File, data: ByteArray) {
        val tmp = File(f.path + ".tmp")
        FileOutputStream(tmp).use { it.write(data); it.fd.sync() }
        if (f.exists()) f.copyTo(File(f.path + ".bak"), true)
        if (!tmp.renameTo(f)) throw IOException("Could not save the private list")
    }

    // ---- opening ----

    /** First use. Returns the recovery code, which is shown once. */
    fun create(password: String): String {
        if (exists()) throw IOException("Private already has a password")
        if (!dir.exists() && !dir.mkdirs()) throw IOException("Could not make the private folder")
        File(dir, ".nomedia").createNewFile()
        val k = Crypto.random(32)
        val code = Crypto.recoveryCode()
        write(index, Crypto.seal(k, JSONObject().put("items", JSONArray()).toString().toByteArray()))
        saveMeta(JSONObject().put("v", 1), k, password, code)
        start(k)
        return code
    }

    private fun saveMeta(o: JSONObject, k: ByteArray, password: String?, code: String?) {
        o.put("rounds", ROUNDS)
        for ((name, secret) in listOf("pw" to password, "rc" to code?.let(Crypto::cleanCode))) if (secret != null) {
            val salt = Crypto.random(16)
            o.put(name + "Salt", enc(salt)).put(name, enc(Crypto.seal(Crypto.derive(secret, salt, ROUNDS), k)))
        }
        write(meta, o.toString().toByteArray())
    }

    private fun readMeta() = JSONObject(meta.readText())

    private fun tryOpen(name: String, secret: String): Boolean {
        if (secret.isEmpty()) return false
        val o = readMeta()
        val k = runCatching { Crypto.open(Crypto.derive(secret, dec(o.getString(name + "Salt")), o.getInt("rounds")), dec(o.getString(name))) }
            .getOrNull() ?: return false
        start(k)
        return true
    }

    fun openPassword(p: String) = tryOpen("pw", p)
    fun openCode(c: String) = tryOpen("rc", Crypto.cleanCode(c))
    fun changePassword(p: String) = saveMeta(readMeta(), key ?: throw IOException("Private is locked"), p, null)

    fun newCode(): String {
        val c = Crypto.recoveryCode()
        saveMeta(readMeta(), key ?: throw IOException("Private is locked"), null, c)
        return c
    }

    @Synchronized
    private fun start(k: ByteArray) {
        val o = readIndex(k)
        key = k
        publish(o)
    }

    fun close() {
        key = null
        videos = emptyList()
        alias = emptyMap()
        langs = emptyMap()
        Thumbs.forgetPrivate()
    }

    // ---- fingerprint ----

    fun fingerprintCipherToSave(): Cipher {
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(
            KeyGenParameterSpec.Builder(BIO, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                .build()
        )
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, g.generateKey()) }
    }

    fun saveFingerprint(c: Cipher) {
        val k = key ?: return
        Prefs.bio = enc(c.iv + c.doFinal(k))
    }

    /** Null when the fingerprint is off, or no longer valid because fingerprints were changed. */
    fun fingerprintCipherToOpen(): Cipher? {
        val saved = Prefs.bio ?: return null
        return runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, ks.getKey(BIO, null) as SecretKey, GCMParameterSpec(128, dec(saved), 0, 12))
            }
        }.getOrElse { Prefs.bio = null; null }
    }

    fun openFingerprint(c: Cipher): Boolean {
        val d = dec(Prefs.bio ?: return false)
        val k = runCatching { c.doFinal(d, 12, d.size - 12) }.getOrNull() ?: return false
        return runCatching { start(k) }.isSuccess
    }

    // ---- the encrypted list ----

    private fun readIndex(k: ByteArray): JSONObject {
        var problem: Throwable? = null
        for (f in listOf(index, File(index.path + ".bak"))) if (f.exists()) {
            runCatching { return JSONObject(String(Crypto.open(k, f.readBytes()))) }.onFailure { problem = it }
        }
        throw IOException("The private list could not be read", problem)
    }

    @Synchronized
    private fun <T> edit(k: ByteArray, change: (JSONObject) -> T): T {
        val o = readIndex(k)
        val r = change(o)
        write(index, Crypto.seal(k, o.toString().toByteArray()))
        if (key != null) publish(o)
        return r
    }

    private fun publish(o: JSONObject) {
        val old = videos.associateBy { it.key }
        videos = list(o).map { j ->
            Video(
                "vault:" + j.getString("id"), j.getString("name"), j.getString("path"), j.getLong("size"),
                j.getLong("dur"), j.getLong("date"), vaultId = j.getString("id"),
            ).also {
                val was = old[it.key]
                it.pos = was?.pos ?: j.optLong("pos")
                it.last = was?.last ?: j.optLong("last")
                it.done = was?.done ?: j.optBoolean("done")
                it.fav = was?.fav ?: j.optBoolean("fav")
                if (it.duration <= 0) it.duration = was?.duration ?: 0
            }
        }
        alias = toMap(o.optJSONObject("alias") ?: JSONObject())
        langs = toMap(o.optJSONObject("langs") ?: JSONObject())
    }

    private fun list(o: JSONObject): List<JSONObject> {
        val a = o.getJSONArray("items")
        return (0 until a.length()).map { a.getJSONObject(it) }
    }

    private fun item(o: JSONObject, id: String) = list(o).firstOrNull { it.getString("id") == id }

    fun saveState(v: Video) {
        val k = key ?: return
        val pos = v.pos; val last = v.last; val done = v.done; val fav = v.fav
        writer.execute {
            runCatching { edit(k) { o -> item(o, v.vaultId!!)?.put("pos", pos)?.put("last", last)?.put("done", done)?.put("fav", fav) } }
        }
    }

    fun saveAlias(m: Map<String, String>) {
        val k = key ?: return
        alias = m
        writer.execute { runCatching { edit(k) { it.put("alias", JSONObject(m)) } } }
    }

    fun lang(k: String): String? = langs[k]

    fun saveLength(v: Video, ms: Long) {
        val k = key ?: return
        writer.execute { runCatching { edit(k) { o -> item(o, v.vaultId!!)?.put("dur", ms) } } }
    }

    fun setLang(name: String, v: String) {
        val k = key ?: return
        langs = langs + (name to v)
        val all = langs
        writer.execute { runCatching { edit(k) { it.put("langs", JSONObject(all)) } } }
    }

    fun rename(v: Video, title: String) {
        val clean = title.trim().replace('/', '_')
        if (clean.isEmpty()) throw IOException("Enter a name")
        val ext = v.name.substringAfterLast('.', "")
        val name = if (ext.isEmpty()) clean else "$clean.$ext"
        edit(key ?: throw IOException("Private is locked")) {
            item(it, v.vaultId!!)?.put("name", name)?.put("path", v.folder + "/" + name)
        }
    }

    // ---- files ----

    fun file(id: String) = File(dir, "$id.v")

    fun thumb(v: Video): Bitmap? {
        val k = key ?: return null
        val id = v.vaultId!!
        val f = File(dir, "$id.p")
        if (f.exists()) runCatching { Crypto.open(k, f.readBytes()) }.getOrNull()?.let { return BitmapFactory.decodeByteArray(it, 0, it.size) }
        // Locked by version 1.1 or older: make a new picture from the locked video itself
        val b = Thumbs.frame(Thumbs.fifth(v)) { it.setDataSource(reader(k, id)) } ?: return null
        if (file(id).exists()) {
            savePicture(k, id, b)
            File(dir, "$id.t").delete()
        }
        return b
    }

    private fun savePicture(k: ByteArray, id: String, b: Bitmap): File {
        val o = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, 82, o)
        val tmp = File(dir, "$id.${System.nanoTime()}.part")
        tmp.writeBytes(Crypto.seal(k, o.toByteArray()))
        val f = File(dir, "$id.p")
        tmp.renameTo(f)
        return f
    }

    /** Lets Android take a picture out of a locked video without writing it anywhere. */
    fun reader(k: ByteArray, id: String): MediaDataSource = object : MediaDataSource() {
        private val open = openFile(k, id)
        private val size = open.first.length() - Crypto.HEADER

        @Synchronized
        override fun readAt(at: Long, b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (at >= size) return -1
            val (f, iv) = open
            f.seek(Crypto.HEADER + at)
            val n = f.read(b, off, minOf(len.toLong(), size - at).toInt())
            if (n > 0) Crypto.ctr(k, iv, at).update(b, off, n, b, off)
            return n
        }

        override fun getSize() = size
        override fun close() = open.first.close()
    }

    /** Subtitle files that were locked together with the video: name and address. */
    fun subtitles(v: Video): List<Pair<String, Uri>> {
        val k = key ?: return emptyList()
        val o = runCatching { readIndex(k) }.getOrNull() ?: return emptyList()
        val a = item(o, v.vaultId!!)?.optJSONArray("subs") ?: return emptyList()
        return (0 until a.length()).map { a.getJSONObject(it) }.map { it.getString("name") to Uri.parse("vault://sub/" + it.getString("id")) }
    }

    fun readSubtitle(k: ByteArray, id: String): ByteArray = Crypto.open(k, File(dir, "$id.s").readBytes())

    /** Encrypts one video, checks the copy, and only then deletes the original. */
    fun lock(k: ByteArray, v: Video, progress: (Float) -> Unit) {
        val src = File(v.path)
        if (!src.exists()) throw IOException("${v.name} was not found")
        if (dir.usableSpace < src.length() + 100_000_000L) throw IOException("Not enough free space. ${fmtSize(src.length())} is needed.")
        val id = Crypto.id()
        val tmp = File(dir, "$id.part")
        val made = ArrayList<File>()
        try {
            Crypto.lock(k, src, tmp, progress)
            val out = file(id)
            if (!tmp.renameTo(out)) throw IOException("Could not save the locked video")
            made.add(out)
            runCatching {
                Thumbs.make(v)?.let { made.add(savePicture(k, id, it)) }
            }
            val subs = Library.subtitlesOf(src).filter { it.length() < 20_000_000 }
            val subList = JSONArray()
            for (s in subs) {
                val sid = Crypto.id()
                val f = File(dir, "$sid.s")
                f.writeBytes(Crypto.seal(k, s.readBytes()))
                made.add(f)
                subList.put(JSONObject().put("id", sid).put("name", s.name))
            }
            edit(k) { o ->
                o.getJSONArray("items").put(
                    JSONObject().put("id", id).put("name", v.name).put("path", v.path).put("size", src.length())
                        .put("dur", v.duration).put("date", v.date).put("pos", v.pos).put("last", v.last)
                        .put("done", v.done).put("fav", v.fav).put("subs", subList)
                )
            }
            made.clear()
            val gone = src.delete()
            for (s in subs) s.delete()
            States.remove(v.path)
            Thumbs.forget(v)
            Library.scan(listOf(v.path))
            if (!gone) throw IOException("${v.name} is locked, but the original could not be deleted. Delete it yourself.")
        } finally {
            tmp.delete()
            for (f in made) f.delete()
        }
    }

    /** Puts a locked video back where it came from. */
    fun restore(k: ByteArray, v: Video, progress: (Float) -> Unit) {
        val id = v.vaultId!!
        val src = file(id)
        var parent = File(v.path).parentFile!!
        if (!parent.isDirectory && !parent.mkdirs()) {
            parent = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Restored")
            parent.mkdirs()
        }
        if (parent.usableSpace < src.length() + 50_000_000L) throw IOException("Not enough free space. ${fmtSize(src.length())} is needed.")
        val tmp = File(parent, ".$id.part")
        try {
            Crypto.unlock(k, src, tmp, progress)
            val to = free(File(parent, v.name))
            if (!tmp.renameTo(to)) throw IOException("Could not restore ${v.name}")
            to.setLastModified(v.date)
            val o = readIndex(k)
            val subs = item(o, id)?.optJSONArray("subs") ?: JSONArray()
            for (i in 0 until subs.length()) runCatching {
                val s = subs.getJSONObject(i)
                val f = File(parent, s.getString("name"))
                if (!f.exists()) f.writeBytes(readSubtitle(k, s.getString("id")))
            }
            States.save(v, to.path)
            remove(k, id)
            Library.scan(listOf(to.path))
        } finally {
            tmp.delete()
        }
    }

    private fun free(f: File): File {
        var t = f
        var n = 1
        while (t.exists()) t = File(f.parentFile, "${baseName(f.name)} (${n++}).${f.extension}")
        return t
    }

    fun remove(k: ByteArray, id: String) {
        val subs = edit(k) { o ->
            val a = o.getJSONArray("items")
            val keep = JSONArray()
            var s: JSONArray? = null
            for (i in 0 until a.length()) {
                val j = a.getJSONObject(i)
                if (j.getString("id") == id) s = j.optJSONArray("subs") else keep.put(j)
            }
            o.put("items", keep)
            s ?: JSONArray()
        }
        file(id).delete()
        File(dir, "$id.t").delete()
        File(dir, "$id.p").delete()
        for (i in 0 until subs.length()) File(dir, subs.getJSONObject(i).getString("id") + ".s").delete()
    }

    /** Removes half-finished files left by a job that was stopped. */
    fun tidy() {
        dir.listFiles { f -> f.name.endsWith(".part") }?.forEach { it.delete() }
    }

    fun openFile(k: ByteArray, id: String): Pair<RandomAccessFile, ByteArray> {
        val f = RandomAccessFile(file(id), "r")
        return try {
            f to Crypto.readIv(f)
        } catch (e: Exception) {
            f.close()
            throw e
        }
    }
}
