package com.eazaz.ezplayer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.SystemClock
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/** What the player screen needs to hear from the VLC engine. All calls come on the screen thread. */
interface VlcEvents {
    fun vlcReady(length: Long)
    fun vlcState()
    fun vlcSize(width: Int, height: Int, pixel: Float)
    fun vlcEnd()
    fun vlcError()
}

/** One video played by VLC's engine. A new one is made for every video. */
class Vlc(private val a: MainActivity, private val v: Video, private val events: VlcEvents) {
    class Track(val id: Int, val name: String, val info: String)

    companion object {
        private var lib: LibVLC? = null
        private var libSize = 0
        private val closer = Executors.newSingleThreadExecutor()
        private val reader by lazy { HandlerThread("private-reader").apply { start() } }

        /** Loads the engine before the first video is opened. */
        fun warm() { runCatching { engine() } }

        /** The subtitle size is fixed when the engine starts, so a new size makes a new engine. */
        @Synchronized
        private fun engine(): LibVLC {
            val old = lib
            if (old != null && libSize == Prefs.subSize) return old
            // VLC wants "screen height divided by text height"
            val rel = (390 / Prefs.subSize).coerceIn(6, 40)
            val fresh = LibVLC(app, arrayListOf("--audio-time-stretch", "--no-sub-autodetect-file", "--freetype-rel-fontsize=$rel", "--no-stats"))
            lib = fresh
            libSize = Prefs.subSize
            if (old != null) closer.execute { runCatching { old.release() } }
            return fresh
        }
    }

    val box = FrameLayout(a)
    private var level = 100           // the volume the user wants, in percent
    private var drag = false          // the finger is moving
    private var startAt = 0L
    private var quiet = false         // no sound while dragging, or while loading a paused picture
    private var shown = false         // a picture is on the screen
    private var settling = false      // a jump was sent and has not arrived yet
    private var sent = -1L
    private var next = -1L
    private var before = 0L           // where the video was when the jump was sent
    private var placed = ""
    private val picture = SurfaceView(a)
    private val text = SurfaceView(a)
    private val mp = MediaPlayer(engine())
    private val open = ArrayList<ParcelFileDescriptor>()
    private val am = a.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
        .setOnAudioFocusChangeListener({ if (it < 0 && it != AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) pause() }, ui)
        .build()
    private val unplugged = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = pause()      // headphones were removed
    }

    var wants = true
        private set
    var ended = false
        private set
    var ready = false
        private set
    private var closed = false
    private var target = -1L
    private var targetAt = 0L
    private var codedW = 0
    private var codedH = 0
    private var seenW = 0
    private var seenH = 0
    private var onReady: () -> Unit = {}

    val length: Long get() = if (closed) 0 else mp.length
    val playing: Boolean get() = wants && ready && !ended && !closed
    val pos: Long
        get() = when {
            closed -> 0
            next >= 0 -> next
            target >= 0 && (!ready || settling) -> target
            else -> max(0L, mp.time)
        }

    init {
        picture.setSecure(v.private)
        text.setSecure(v.private)
        text.setZOrderMediaOverlay(true)
        text.holder.setFormat(PixelFormat.TRANSLUCENT)
        box.addView(picture, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.TOP or Gravity.START))
        box.addView(text, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.TOP or Gravity.START))
        a.registerReceiver(unplugged, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
    }

    // ---------------------------------------------------------------- opening

    /** Decrypts a private file on the fly. Nothing readable is written to the phone. */
    private fun secret(size: Long, read: (Long, ByteArray, Int, Int) -> Int, done: () -> Unit): ParcelFileDescriptor {
        val pfd = a.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
            ParcelFileDescriptor.MODE_READ_ONLY,
            object : ProxyFileDescriptorCallback() {
                override fun onGetSize() = size
                override fun onRead(offset: Long, want: Int, data: ByteArray): Int {
                    var n = 0
                    try {
                        while (n < want) {
                            val r = read(offset + n, data, n, want - n)
                            if (r <= 0) break
                            n += r
                        }
                    } catch (e: Exception) {
                        throw ErrnoException("read", OsConstants.EIO)
                    }
                    return n
                }
                override fun onRelease() = done()
            },
            android.os.Handler(reader.looper),
        )
        open.add(pfd)
        return pfd
    }

    private fun media(): Media {
        val e = engine()
        if (v.private) {
            val r = Vault.reader(Vault.session ?: throw IOException("Private is locked"), v.vaultId!!)
            return Media(e, secret(r.size, { at, b, off, len -> r.readAt(at, b, off, len) }, { r.close() }).fileDescriptor)
        }
        if (v.path.isNotEmpty() && File(v.path).canRead()) return Media(e, v.path)
        val pfd = a.contentResolver.openFileDescriptor(Library.uri(v), "r") ?: throw IOException("Not found")
        open.add(pfd)
        return Media(e, pfd.fileDescriptor)
    }

    private fun langs(code: String): String =
        listOf(code, runCatching { Locale.forLanguageTag(code).isO3Language }.getOrDefault("")).filter { it.isNotEmpty() }.distinct().joinToString(",")

    /** [subtitles] are files; the one at [select] is switched on. */
    fun start(at: Long, audio: String, sub: String, subtitles: List<Uri>, select: Int, paused: Boolean, whenReady: () -> Unit) {
        wants = !paused
        quiet = paused
        val m = media()
        m.setHWDecoderEnabled(true, false)
        if (at > 0) {
            m.addOption(":start-time=" + String.format(Locale.US, "%.3f", at / 1000.0))
            // Begin at the nearest full picture. An exact start must first decode everything before it.
            m.addOption(":input-fast-seek")
        }
        m.addOption(":audio-language=" + langs(audio))
        m.addOption(":sub-language=" + langs(sub))
        mp.media = m
        m.release()
        target = at
        startAt = at
        targetAt = SystemClock.elapsedRealtime()
        onReady = {
            subtitles.forEachIndexed { i, u -> runCatching { mp.addSlave(IMedia.Slave.Type.Subtitle, address(u), i == select) } }
            whenReady()
        }
        mp.setEventListener { e -> if (!closed) event(e) }
        val out = mp.vlcVout
        out.setVideoView(picture)
        out.setSubtitlesView(text)
        out.attachViews { _, w, h, vw, vh, sarN, sarD ->
            if (!closed && w > 0 && h > 0 && vw > 0 && vh > 0) {
                codedW = w
                codedH = h
                seenW = vw
                seenH = vh
                events.vlcSize(vw, vh, if (sarN > 0 && sarD > 0) sarN.toFloat() / sarD else 1f)
            }
        }
        // A first guess, until the shape of the video is known
        val screen = a.window.decorView
        if (screen.width > 0 && screen.height > 0) out.setWindowSize(screen.width, screen.height)
        if (wants) am.requestAudioFocus(focus) else mp.volume = 0     // paused: load silently, and do not stop other music
        mp.play()
    }

    private fun address(u: Uri): Uri {
        if (u.scheme != "vault") return u
        val b = Vault.readSubtitle(Vault.session ?: throw IOException("Private is locked"), u.lastPathSegment!!)
        val pfd = secret(b.size.toLong(), { at, d, off, len ->
            val n = minOf(len.toLong(), b.size - at).toInt()
            if (n > 0) System.arraycopy(b, at.toInt(), d, off, n)
            n
        }, {})
        return Uri.parse("fd://" + pfd.fd)
    }

    private fun event(e: MediaPlayer.Event) {
        when (e.type) {
            MediaPlayer.Event.Playing -> {
                if (!ready) {
                    ready = true
                    targetAt = SystemClock.elapsedRealtime()
                    onReady()
                    if (quiet) mp.volume = 0
                    if (abs(target - startAt) > 400) send(target, true)      // moved while it was still loading
                    events.vlcReady(mp.length)
                }
                if (!wants) holdStill(if (shown) 300 else 2000)
                events.vlcState()
            }
            MediaPlayer.Event.Paused -> events.vlcState()
            MediaPlayer.Event.TimeChanged -> if (settling && moved(e.timeChanged)) arrived()
            MediaPlayer.Event.LengthChanged -> events.vlcReady(mp.length)
            MediaPlayer.Event.Vout -> {
                shown = e.voutCount > 0
                if (codedW == 0) mp.currentVideoTrack?.let { t ->
                    if (t.width > 0 && t.height > 0) {
                        val turned = t.orientation >= IMedia.VideoTrack.Orientation.LeftTop
                        val sar = if (t.sarNum > 0 && t.sarDen > 0) t.sarNum.toFloat() / t.sarDen else 1f
                        if (turned) events.vlcSize(t.height, t.width, 1f / sar) else events.vlcSize(t.width, t.height, sar)
                    }
                }
                if (shown && !wants) holdStill(300)
            }
            MediaPlayer.Event.EndReached -> {
                ended = true
                wants = false
                events.vlcState()
                events.vlcEnd()
            }
            MediaPlayer.Event.EncounteredError -> events.vlcError()
        }
    }

    /** Pauses once a picture is visible. Pausing earlier would leave the screen black. */
    private fun holdStill(ms: Long) {
        ui.postDelayed({
            if (!closed && !wants && mp.isPlaying) mp.pause()
            if (!closed && !wants) { quiet = false; mp.volume = level }
        }, ms)
    }

    // ---------------------------------------------------------------- controls

    fun play() {
        if (closed || ended) return
        wants = true
        quiet = false
        mp.volume = level
        am.requestAudioFocus(focus)
        mp.play()
        events.vlcState()
    }

    fun pause() {
        if (closed || !wants) return
        wants = false
        if (mp.isPlaying) mp.pause()
        events.vlcState()
    }

    /**
     * [last] is false while the finger is still moving. Then only one jump is on its way at a time,
     * and older wishes are dropped, so jumps never pile up. [exact] is for small skips. It is slower,
     * because everything since the last full picture must be decoded first.
     */
    fun seek(t: Long, last: Boolean, exact: Boolean) {
        if (closed || ended) return
        if (!last) {
            drag = true
            if (!quiet) { quiet = true; mp.volume = 0 }
            if (settling) next = t else send(t, true)
            return
        }
        val dragged = drag
        drag = false
        if (dragged) { quiet = false; mp.volume = level }
        next = -1
        // The picture under the finger is already there, so do not jump to it a second time
        if (dragged && abs(t - sent) < 400) return
        send(t, !exact)
    }

    private fun send(t: Long, fast: Boolean) {
        target = t
        sent = t
        targetAt = SystemClock.elapsedRealtime()
        if (!ready) return
        settling = true
        before = mp.time
        mp.setTime(t, fast)
        val mine = targetAt
        ui.postDelayed({ if (!closed && settling && targetAt == mine) arrived() }, if (wants) 700 else 350)
    }

    /** After a jump VLC can still report the old place for a moment. That must not move the slider back. */
    private fun moved(t: Long): Boolean {
        val passed = SystemClock.elapsedRealtime() - targetAt
        if (drag) return passed > 60
        return t < before - 300 || t > before + passed * max(1f, mp.rate) + 400
    }

    private fun arrived() {
        settling = false
        val n = next
        next = -1
        if (n >= 0 && abs(n - sent) > 200) send(n, true)
    }

    fun speed(s: Float) { if (!closed) mp.rate = s }
    fun volume(percent: Int) {
        level = percent
        if (!closed && !quiet) mp.volume = percent
    }
    fun audioDelay(us: Long) { if (!closed) mp.setAudioDelay(us) }
    fun textDelay(us: Long) { if (!closed) mp.setSpuDelay(us) }

    // ---------------------------------------------------------------- tracks

    private fun details(): Map<Int, String> {
        val out = HashMap<Int, String>()
        val m = mp.media ?: return out
        try {
            for (i in 0 until m.trackCount) {
                val t = m.getTrack(i) ?: continue
                val ch = if (t is IMedia.AudioTrack) when (t.channels) { 1 -> "mono"; 2 -> "stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> "" } else ""
                out[t.id] = listOf(t.codec.orEmpty().trim(), ch).filter { it.isNotEmpty() }.joinToString(", ")
            }
        } finally {
            m.release()
        }
        return out
    }

    private fun list(d: Array<MediaPlayer.TrackDescription>?): List<Track> {
        val more = runCatching { details() }.getOrDefault(emptyMap())
        return d.orEmpty().filter { it.id >= 0 }.map { Track(it.id, it.name ?: "Track", more[it.id].orEmpty()) }
    }

    fun audios() = if (closed) emptyList() else list(mp.audioTracks)
    fun texts() = if (closed) emptyList() else list(mp.spuTracks)
    val audio: Int get() = if (closed) -1 else mp.audioTrack
    val textTrack: Int get() = if (closed) -1 else mp.spuTrack
    fun useAudio(id: Int) { if (!closed) mp.setAudioTrack(id) }
    fun useText(id: Int) { if (!closed) mp.setSpuTrack(id) }

    // ---------------------------------------------------------------- picture

    /** Puts the picture in a box of w x h. The box decides the shape, and VLC fills it. */
    fun place(w: Int, h: Int, x: Float, y: Float) {
        if (closed || w <= 0 || h <= 0) return
        fun size(v: View, vw: Int, vh: Int) {
            val p = v.layoutParams
            if (p.width != vw || p.height != vh) {
                p.width = vw
                p.height = vh
                v.layoutParams = p
            }
        }
        size(box, w, h)
        box.translationX = x
        box.translationY = y
        // Telling VLC the same size again would make it redraw for nothing
        val key = "$w $h $codedW $codedH $seenW $seenH"
        if (key == placed) return
        placed = key
        mp.vlcVout.setWindowSize(w, h)
        mp.scale = 0f
        if (codedW > 0) {
            // The decoder draws straight to the surface, sometimes with unused edges
            mp.aspectRatio = null
            val fw = ceil(w.toDouble() * codedW / seenW).toInt()
            val fh = ceil(h.toDouble() * codedH / seenH).toInt()
            size(picture, fw, fh)
            size(text, fw, fh)
        } else mp.aspectRatio = "$w:$h"
    }

    fun release() {
        if (closed) return
        closed = true
        runCatching { a.unregisterReceiver(unplugged) }
        am.abandonAudioFocusRequest(focus)
        mp.setEventListener(null)
        mp.vlcVout.detachViews()
        val files = open.toList()
        closer.execute {
            runCatching { mp.stop() }
            runCatching { mp.release() }
            files.forEach { runCatching { it.close() } }
        }
    }
}
