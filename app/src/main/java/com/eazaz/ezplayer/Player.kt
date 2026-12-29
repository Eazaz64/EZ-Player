package com.eazaz.ezplayer

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale
import javax.crypto.Cipher
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Reads a locked video and decrypts it on the way, starting at any position. */
@UnstableApi
class VaultSource(private val key: ByteArray) : BaseDataSource(false) {
    private var file: RandomAccessFile? = null
    private var cipher: Cipher? = null
    private var bytes: ByteArray? = null        // for subtitles
    private var at = 0
    private var left = 0L
    private var spec: Uri? = null
    private var opened = false

    override fun open(d: DataSpec): Long {
        spec = d.uri
        transferInitializing(d)
        val id = d.uri.lastPathSegment ?: throw IOException("Bad address")
        val total: Long
        if (d.uri.host == "sub") {
            val b = try { Vault.readSubtitle(key, id) } catch (e: Exception) { throw IOException(e) }
            bytes = b
            at = d.position.toInt()
            total = b.size.toLong()
        } else {
            val (f, iv) = Vault.openFile(key, id)
            file = f
            total = f.length() - Crypto.HEADER
            f.seek(Crypto.HEADER + d.position)
            cipher = Crypto.ctr(key, iv, d.position)
        }
        left = if (d.length == C.LENGTH_UNSET.toLong()) total - d.position else min(d.length, total - d.position)
        if (left < 0) throw IOException("Past the end")
        opened = true
        transferStarted(d)
        return left
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (left == 0L) return C.RESULT_END_OF_INPUT
        val want = min(left, len.toLong()).toInt()
        val sub = bytes
        val n = if (sub != null) {
            System.arraycopy(sub, at, b, off, want)
            at += want
            want
        } else {
            val r = file!!.read(b, off, want)
            if (r < 0) throw IOException("The locked file is cut short")
            if (cipher!!.update(b, off, r, b, off) != r) throw IOException("Could not decrypt")
            r
        }
        left -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri() = spec

    override fun close() {
        spec = null
        bytes = null
        cipher = null
        try {
            file?.close()
        } finally {
            file = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}

/** Sends private addresses to [VaultSource] and all others to the normal reader. */
@UnstableApi
class AnySource(private val c: Context, private val key: ByteArray?) : DataSource {
    private val listeners = ArrayList<TransferListener>()
    private var real: DataSource? = null
    override fun addTransferListener(l: TransferListener) { listeners.add(l) }
    override fun open(d: DataSpec): Long {
        val s = if (d.uri.scheme == "vault") VaultSource(key ?: throw IOException("Private is locked")) else DefaultDataSource.Factory(c).createDataSource()
        listeners.forEach { s.addTransferListener(it) }
        real = s
        return s.open(d)
    }
    override fun read(b: ByteArray, off: Int, len: Int) = real!!.read(b, off, len)
    override fun getUri() = real?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = real?.responseHeaders ?: emptyMap()
    override fun close() {
        val r = real
        real = null
        r?.close()
    }
}

/** Phone decoders first, then FFmpeg for Dolby and DTS. Also adds subtitle and audio delay. */
@UnstableApi
class Renderers(c: Context) : DefaultRenderersFactory(c) {
    @Volatile var textDelayUs = 0L
    @Volatile var audioDelayUs = 0L

    init {
        setExtensionRendererMode(EXTENSION_RENDERER_MODE_ON)
        setEnableDecoderFallback(true)
    }

    override fun buildTextRenderers(c: Context, output: TextOutput, looper: Looper, mode: Int, out: ArrayList<Renderer>) {
        out.add(object : ForwardingRenderer(TextRenderer(output, looper)) {
            override fun render(positionUs: Long, elapsedRealtimeUs: Long) = super.render(positionUs - textDelayUs, elapsedRealtimeUs)
            override fun isReady() = true       // a delayed subtitle must never hold up the video
            override fun isEnded() = true
        })
    }

    override fun buildAudioSink(c: Context, float: Boolean, params: Boolean): AudioSink? {
        val real = super.buildAudioSink(c, float, params) ?: return null
        return object : ForwardingAudioSink(real) {
            override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
                val p = super.getCurrentPositionUs(sourceEnded)
                return if (p == AudioSink.CURRENT_POSITION_NOT_SET) p else p + audioDelayUs
            }
        }
    }
}

/** The seek line. */
class SeekLine(c: Context) : View(c) {
    var length = 1L
    var pos = 0L
        set(v) { field = v; invalidate() }
    var color = Color.WHITE
    var onMove: (Long, Boolean) -> Unit = { _, _ -> }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var held = false

    override fun onDraw(g: Canvas) {
        val r = dp(7f)
        val w = width - 2 * r
        val y = height / 2f
        val h = dp(2f)
        val x = r + w * (pos.toFloat() / max(1, length)).coerceIn(0f, 1f)
        p.color = 0x66FFFFFF
        g.drawRoundRect(r, y - h, r + w, y + h, h, h, p)
        p.color = color
        g.drawRoundRect(r, y - h, x, y + h, h, h, p)
        p.color = Color.WHITE
        g.drawCircle(x, y, if (held) dp(9f) else r, p)
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val r = dp(7f)
        val t = (((e.x - r) / (width - 2 * r)).coerceIn(0f, 1f) * length).toLong()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { parent.requestDisallowInterceptTouchEvent(true); held = true; pos = t; onMove(t, false) }
            MotionEvent.ACTION_MOVE -> { pos = t; onMove(t, false) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { held = false; pos = t; onMove(t, true) }
        }
        return true
    }
}

@UnstableApi
class PlayerScreen(private val a: MainActivity, private var list: List<Video>, private var at: Int) : VlcEvents {
    val private: Boolean = list[at].private
    private val renderers = Renderers(a)
    private val player: ExoPlayer
    private var vlc: Vlc? = null                                     // set while VLC's engine plays the video
    private val chosen = HashMap<String, Boolean>()                  // videos where the user or an error changed the engine
    private val failed = HashSet<String>()
    private var muted = false
    private var goOn = false                                         // it was playing when the app was left
    private var away = -1L                                           // where VLC was closed when the app was left
    private val am = a.getSystemService(AudioManager::class.java)
    private var boost = 100
    private var loud: LoudnessEnhancer? = null
    private var wantFile: String? = null                            // the one to switch on
    private val extraSubs = HashMap<String, ArrayList<Uri>>()       // subtitle files the user opened

    val view = FrameLayout(a)
    private val surface = SurfaceView(a)
    private val subs = SubtitleView(a)
    private val shade = View(a)
    private val controls = FrameLayout(a)
    private val title = text(a, "", 17f, Color.WHITE, semi).oneLine(true)
    private val line = SeekLine(a)
    private val now = text(a, "00:00", 13f, Color.WHITE, semi)
    private val end = text(a, "00:00", 13f, Color.WHITE, semi)
    private val buttons = LinearLayout(a)
    private val bottom = column(a)
    private lateinit var playBtn: android.widget.ImageView
    private lateinit var muteBtn: android.widget.ImageView
    private lateinit var speedBtn: TextView
    private val brightLevel = Level(R.drawable.ic_sun)
    private val volumeLevel = Level(R.drawable.ic_volume)
    private val message = text(a, "", 18f, Color.WHITE, bold)
    private val lockBtn = iconButton(a, R.drawable.ic_lock, "Hold to unlock", Color.WHITE, 56, 26) { flash("Hold the lock to unlock") }
    private var panel: View? = null

    private var visible = true
    private var locked = false
    private var fit = Prefs.fit
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var size: VideoSize = VideoSize.UNKNOWN
    private var speed = 1f
    private var userRotated = false
    private var repeatOne = false
    private var sleepAt = 0L
    private var sleepAtEnd = false
    private var dragging = false
    private var ready = false
    private var closed = false
    private var insetL = 0
    private var insetR = 0
    private var insetT = 0
    private var insetB = 0

    private val video get() = list[at]
    private val series get() = seriesTitle(video, if (private) Vault.alias else Prefs.alias).lowercase(Locale.ROOT)

    /** Brightness on the left, volume on the right: number, line and icon. */
    private inner class Level(res: Int) {
        val num = text(a, "", 12f, Color.WHITE, semi).apply { setShadowLayer(dp(3f), 0f, 0f, Color.BLACK) }
        val track = FrameLayout(a).apply { background = round(0x66FFFFFF, 2) }
        val fill = View(a).apply { background = round(Color.WHITE, 2) }
        val box = column(a).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(num)
            track.addView(fill, FrameLayout.LayoutParams(MATCH, 0, Gravity.BOTTOM))
            addView(track, lp(dp(4), dp(96)).apply { setMargins(0, dp(9), 0, dp(9)) })
            addView(icon(a, res, Color.WHITE, 20))
        }

        fun set(v: Float) {
            num.text = "${(v * 100).toInt()}%"
            fill.layoutParams = FrameLayout.LayoutParams(MATCH, (dp(96) * v.coerceIn(0f, 1f)).toInt(), Gravity.BOTTOM)
        }
    }

    // ---------------------------------------------------------------- set-up

    init {
        val key = if (private) Vault.session else null
        val sources = DataSource.Factory { AnySource(a, key) }
        player = ExoPlayer.Builder(a, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(sources, DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        player.setVideoSurfaceView(surface)
        player.addListener(Events())
        surface.setSecure(private)
        view.setBackgroundColor(Color.BLACK)
        view.addView(surface, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
        subs.setApplyEmbeddedStyles(true)
        subs.setApplyEmbeddedFontSizes(false)
        subs.setStyle(CaptionStyleCompat(Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, semi))
        view.addView(subs, MATCH, MATCH)
        textSize()
        shade.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x99080C18.toInt(), 0x00080C18, 0x00080C18, 0xD1080C18.toInt()))
        view.addView(shade, MATCH, MATCH)
        view.addView(View(a).apply { setOnTouchListener(Touch()) }, MATCH, MATCH)
        buildControls()
        view.addView(controls, MATCH, MATCH)
        message.background = round(0xB3111827.toInt(), 20)
        message.setPadding(dp(18), dp(10), dp(18), dp(10))
        message.gravity = Gravity.CENTER
        message.visibility = View.GONE
        view.addView(message, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(72) })
        lockBtn.background = ripple(round(0x99111827.toInt(), 28), 28, true)
        lockBtn.visibility = View.GONE
        lockBtn.setOnLongClickListener { setLocked(false); true }
        view.addView(lockBtn)
        place()
        view.setOnApplyWindowInsetsListener { _, i ->
            val c = i.getInsets(WindowInsets.Type.displayCutout())
            insetL = c.left; insetR = c.right; insetT = c.top; insetB = c.bottom
            place()
            i
        }
        view.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob -> if (r - l != or - ol || b - t != ob - ot) view.post { shape() } }
        fullscreen()
    }

    private fun fullscreen() {
        a.window.attributes = a.window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
        a.window.insetsController?.let {
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            it.hide(WindowInsets.Type.systemBars())
        }
    }

    private fun buildControls() {
        val head = row(a).apply {
            addView(iconButton(a, R.drawable.ic_back, "Back", Color.WHITE, 48) { a.closePlayer() })
            addView(gap(a, 48))
            title.gravity = Gravity.CENTER
            addView(title, lp(0, WRAP, 1f))
            addView(iconButton(a, R.drawable.ic_episodes, "Episode list", Color.WHITE, 48) { episodes() })
            addView(iconButton(a, R.drawable.ic_more, "More options", Color.WHITE, 48) { more() })
        }
        controls.addView(head, FrameLayout.LayoutParams(MATCH, dp(48), Gravity.TOP))
        controls.addView(brightLevel.box, FrameLayout.LayoutParams(dp(48), WRAP, Gravity.START or Gravity.CENTER_VERTICAL))
        controls.addView(volumeLevel.box, FrameLayout.LayoutParams(dp(48), WRAP, Gravity.END or Gravity.CENTER_VERTICAL))
        bottom.addView(row(a).apply {
            setPadding(dp(12), 0, dp(12), 0)
            addView(now, lp(0, WRAP, 1f))
            addView(end)
        })
        bottom.addView(line, lp(MATCH, dp(30)).apply { setMargins(dp(5), 0, dp(5), 0) })
        bottom.addView(buttons, lp(MATCH, dp(52)))
        controls.addView(bottom, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        buttons.gravity = Gravity.CENTER_VERTICAL

        playBtn = iconButton(a, R.drawable.ic_pause, "Pause", INK, 50, 24) { toggle() }
        playBtn.background = ripple(round(Color.WHITE, 25), 25)
        muteBtn = iconButton(a, R.drawable.ic_volume, "Mute", Color.WHITE, 48) {
            muted = !muted
            mute()
        }
        speedBtn = text(a, "1x", 16f, Color.WHITE, bold).apply {
            gravity = Gravity.CENTER
            background = ripple(null, 24, true)
            contentDescription = "Speed"
            setOnClickListener { speeds() }
        }
        line.color = 0xFF5B9BFF.toInt()
        line.onMove = { t, last ->
            dragging = !last
            now.text = fmtClock(t)
            if (last) seek(t) else jump(t, false)
            wake()
        }
        relayout()
        mute()
        volumeLevel.set(volume())
        brightLevel.set(brightness())
    }

    private fun mute() {
        val off = muted
        player.volume = if (off) 0f else 1f
        vlc?.volume(if (off) 0 else boost)
        muteBtn.setImageResource(if (off) R.drawable.ic_mute else R.drawable.ic_volume)
        muteBtn.contentDescription = if (off) "Turn sound on" else "Mute"
    }

    /** Lock, mute, speed | previous, pause, next | subtitles, rotate, fit. */
    fun relayout() {
        val all = listOf(
            iconButton(a, R.drawable.ic_lock, "Lock screen", Color.WHITE, 48) { setLocked(true) }, muteBtn, speedBtn,
            iconButton(a, R.drawable.ic_prev, "Previous video", Color.WHITE, 48, 28) { go(-1) }, playBtn, iconButton(a, R.drawable.ic_next, "Next video", Color.WHITE, 48, 28) { go(1) },
            iconButton(a, R.drawable.ic_subs, "Subtitles and audio", Color.WHITE, 48) { tracks(true) }, iconButton(a, R.drawable.ic_rotate, "Rotate screen", Color.WHITE, 48) { rotate() },
            iconButton(a, R.drawable.ic_fit, "Screen fit", Color.WHITE, 48) { fits() },
        )
        buttons.removeAllViews()
        val wide = a.resources.configuration.screenWidthDp >= 560
        all.forEachIndexed { i, b ->
            if (i == 3 || i == 6) buttons.addView(View(a), lp(0, 1, if (wide) 1f else 0.35f))
            val h = if (b === playBtn) dp(50) else dp(48)
            if (wide || b === playBtn) buttons.addView(b, lp(h, h).apply { val m = if (i in 3..5) dp(9) else dp(4); setMargins(if (wide) m else 0, 0, if (wide) m else 0, 0) })
            else buttons.addView(b, lp(0, h, 1f))
        }
        closePanel()
        place()
        view.post { shape() }
    }

    private fun place() {
        val side = dp(20)
        controls.setPadding(side + insetL, dp(12) + insetT, side + insetR, dp(8) + insetB)
        lockBtn.layoutParams = FrameLayout.LayoutParams(dp(56), dp(56), Gravity.BOTTOM or Gravity.START).apply {
            setMargins(side + insetL, 0, 0, dp(16) + insetB)
        }
    }

    // ---------------------------------------------------------------- opening videos

    fun start() {
        open()
        view.post(tick)
        wake()
    }

    /** Subtitle files of a video, and which one to switch on: the newest that the user opened, else the first. */
    private fun subtitleFiles(v: Video): Pair<List<Pair<String, Uri>>, Int> {
        val files = ArrayList<Pair<String, Uri>>()
        if (v.private) files += Vault.subtitles(v)
        else if (v.path.isNotEmpty()) files += Library.subtitlesOf(File(v.path)).map { it.name to Uri.fromFile(it) }
        val own = files.size
        extraSubs[v.key]?.forEach { files += (it.lastPathSegment ?: "Subtitle") to it }
        return files to if (files.size > own) files.size - 1 else 0
    }

    private fun item(v: Video): MediaItem {
        val (files, on) = subtitleFiles(v)
        val b = MediaItem.Builder().setUri(if (v.private) Uri.parse("vault://video/" + v.vaultId) else Library.uri(v))
        // The file name tells the player which reader to use when the address does not
        b.setSubtitleConfigurations(files.mapIndexed { i, (name, uri) ->
            val type = when (name.substringAfterLast('.').lowercase()) {
                "ass", "ssa" -> MimeTypes.TEXT_SSA
                "vtt" -> MimeTypes.TEXT_VTT
                else -> MimeTypes.APPLICATION_SUBRIP
            }
            val lang = baseName(name).substringAfterLast('.', "").takeIf { it.length in 2..3 && it.all(Char::isLetter) }?.lowercase()
            MediaItem.SubtitleConfiguration.Builder(uri).setMimeType(type).setLabel(name).setId("file$i").setLanguage(lang)
                .setSelectionFlags(if (i == on) C.SELECTION_FLAG_DEFAULT else 0).build()
        })
        return b.build()
    }

    private fun open(from: Long = -1L, paused: Boolean = false) {
        val v = video
        ready = false
        if (from < 0) { size = VideoSize.UNKNOWN; wantFile = null }
        title.text = v.title
        line.length = max(1, v.duration)
        end.text = fmtClock(v.duration)
        closePanel()
        val saved = if (private) Vault.lang(series) else Prefs.lang(series)
        val part = saved?.split(';').orEmpty().associate { it.substringBefore('=') to it.substringAfter('=', "") }
        val off = part["s"] == "off"
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverrides()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, off)
            .setPreferredAudioLanguage(part["a"]?.ifEmpty { null } ?: Prefs.audioLang)
            .setPreferredTextLanguage(part["s"]?.takeIf { it.isNotEmpty() && !off } ?: Prefs.subLang)
            .build()
        val audio = part["a"]?.ifEmpty { null } ?: Prefs.audioLang
        val sub = part["s"]?.takeIf { it.isNotEmpty() && !off } ?: Prefs.subLang
        val begin = if (from >= 0) from else if (Prefs.resume && v.started && (v.duration <= 0 || v.pos < v.duration - 3000)) v.pos else 0L
        if (from < 0 && begin > 0) flash("Continuing from ${fmtClock(begin)}")
        vlc?.let { old ->
            vlc = null
            view.removeView(old.box)
            old.release()
        }
        if (chosen[v.key] ?: (Prefs.engine == 0)) return openVlc(v, begin, audio, sub, off, part["va"], part["vs"], paused)
        surface.visibility = View.VISIBLE
        player.setMediaItem(item(v), begin)
        player.repeatMode = if (repeatOne) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        player.setPlaybackParameters(PlaybackParameters(speed))
        player.prepare()
        player.playWhenReady = !paused
        a.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // ---------------------------------------------------------------- VLC's engine

    private fun openVlc(v: Video, begin: Long, audio: String, sub: String, off: Boolean, audioName: String?, textName: String?, paused: Boolean) {
        player.stop()
        player.clearMediaItems()
        subs.setCues(emptyList())
        surface.visibility = View.GONE
        val (files, on) = subtitleFiles(v)
        val opened = extraSubs[v.key]?.isNotEmpty() == true
        val e = Vlc(a, v, this)
        vlc = e
        view.addView(e.box, 1, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
        a.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try {
            e.start(begin, audio, sub, files.map { it.second }, if (off && !opened) -1 else on, paused) {
                if (speed != 1f) e.speed(speed)
                e.volume(if (muted) 0 else boost)
                if (renderers.audioDelayUs != 0L) e.audioDelay(renderers.audioDelayUs)
                if (renderers.textDelayUs != 0L) e.textDelay(renderers.textDelayUs)
                // Tracks arrive a moment later than the picture
                view.postDelayed({
                    if (vlc === e) {
                        audioName?.let { n -> e.audios().firstOrNull { plain(it.name) == n }?.let { if (it.id != e.audio) e.useAudio(it.id) } }
                        if (off && !opened) { if (e.textTrack >= 0) e.useText(-1) }
                        else if (!opened) textName?.let { n -> e.texts().firstOrNull { plain(it.name) == n }?.let { e.useText(it.id) } }
                    }
                }, 600)
            }
        } catch (x: Exception) {
            view.post { if (vlc === e) vlcError() }
        }
        shape()
    }

    private fun plain(s: String) = s.replace(';', ' ').replace('=', ' ')

    override fun vlcReady(length: Long) {
        ready = true
        known(length)
    }

    override fun vlcState() = playState()

    override fun vlcSize(width: Int, height: Int, pixel: Float) = sized(VideoSize(width, height, pixel))

    override fun vlcEnd() = finished()

    override fun vlcError() = otherEngine("Could not play this video")

    /** One engine cannot play it, so give the video to the other one, once. */
    private fun otherEngine(why: String) {
        val v = video
        val p = if (ready) pos() else -1L
        if (failed.add(v.key)) {
            chosen[v.key] = vlc == null
            open(p)
        } else {
            ready = false
            show(true)
            flash(why, 6000)
        }
    }

    // ---------------------------------------------------------------- one set of controls for both engines

    private fun pos() = vlc?.pos ?: player.currentPosition
    private fun dur(): Long = vlc?.length ?: player.duration
    private fun playing() = vlc?.playing ?: player.isPlaying
    private fun wants() = vlc?.wants ?: player.playWhenReady
    private fun ended() = vlc?.ended ?: (player.playbackState == Player.STATE_ENDED)

    private fun resume() {
        val e = vlc
        if (e != null) return if (e.ended) open(0) else e.play()
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
    }

    private fun pause() = vlc?.pause() ?: player.pause()

    private fun rate(s: Float) = vlc?.speed(s) ?: player.setPlaybackParameters(PlaybackParameters(s))

    private fun jump(t: Long, last: Boolean, exact: Boolean = false) {
        val e = vlc
        if (e != null) return if (e.ended) open(t) else e.seek(t, last, exact)
        player.setSeekParameters(if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
        player.seekTo(t)
    }

    private fun known(length: Long) {
        if (length <= 0) return
        line.length = length
        if (video.duration <= 0) Lengths.learn(video, length)
        end.text = fmtClock(length)
    }

    private fun playState() {
        val w = wants()
        playBtn.setImageResource(if (w) R.drawable.ic_pause else R.drawable.ic_play)
        playBtn.contentDescription = if (w) "Pause" else "Play"
        val f = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (w) a.window.addFlags(f) else a.window.clearFlags(f)
        if (playing()) wake()
    }

    private fun finished() {
        save()
        if (repeatOne) return open(0)
        if (sleepAtEnd) { sleepAtEnd = false; return show(true) }
        if (Prefs.autoNext && at + 1 < list.size) {
            ready = false
            go(1)
        } else show(true)
    }

    private fun sized(s: VideoSize) {
        if (s.width == 0 || s.height == 0) return
        val first = size.width == 0
        size = s
        if (first && !userRotated) a.requestedOrientation =
            if (s.width * s.pixelWidthHeightRatio >= s.height) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        shape()
    }

    private fun go(step: Int) {
        val to = at + step
        if (to !in list.indices) return flash(if (step > 0) "This is the last video" else "This is the first video")
        save()
        at = to
        list[at].let { if (it.done) it.pos = 0 }
        open()
        wake()
    }

    private fun save() {
        if (!ready) return
        val v = video
        val d = if (dur() > 0) dur() else v.duration
        val p = pos()
        if (d <= 0) return
        v.last = System.currentTimeMillis()
        if (p >= d - max(15_000L, d / 25) && d > 60_000 || ended()) {
            v.done = true
            v.pos = 0
        } else {
            if (p > 5000) v.done = false
            v.pos = p
        }
        saveState(v)
    }

    private inner class Events : Player.Listener {
        override fun onIsPlayingChanged(on: Boolean) = playState()

        override fun onPlaybackStateChanged(s: Int) {
            if (vlc != null) return
            if (s == Player.STATE_READY) {
                ready = true
                known(player.duration)
            }
            if (s == Player.STATE_ENDED) finished()
        }

        override fun onVideoSizeChanged(s: VideoSize) {
            if (vlc == null) sized(s)
        }

        override fun onCues(c: CueGroup) = subs.setCues(c.cues)

        override fun onAudioSessionIdChanged(id: Int) {
            loud?.release()
            loud = null
            setBoost(boost)
        }

        override fun onPlayerError(e: PlaybackException) {
            if (vlc != null) return
            if (e.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND) {
                ready = false
                show(true)
                flash("This video was not found", 6000)
            } else otherEngine("Could not play this video (${e.errorCodeName})")
        }

        override fun onTracksChanged(t: Tracks) {
            wantFile?.let { id ->
                val g = t.groups.firstOrNull { it.type == C.TRACK_TYPE_TEXT && it.getTrackFormat(0).id.orEmpty().substringAfterLast(':') == id }
                if (g != null) {
                    wantFile = null
                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, 0)).build()
                }
            }
            if (vlc != null) return
            val hasSound = t.groups.any { it.type == C.TRACK_TYPE_AUDIO }
            if (hasSound && !t.isTypeSupported(C.TRACK_TYPE_AUDIO)) view.post { if (vlc == null) otherEngine("The sound format of this video is not supported") }
        }
    }

    // ---------------------------------------------------------------- time

    private var lastSave = 0L
    private val tick = object : Runnable {
        override fun run() {
            if (closed) return
            val p = pos()
            if (!dragging && ready) {
                line.pos = p
                now.text = fmtClock(p)
            }
            val t = System.currentTimeMillis()
            if (playing() && t - lastSave > 10_000) {
                lastSave = t
                save()
            }
            if (sleepAt in 1..t) {
                sleepAt = 0
                pause()
                flash("Sleep timer: paused")
            }
            view.postDelayed(this, if (visible) 250 else 1000)
        }
    }

    private fun toggle() {
        if (wants() && !ended()) { pause(); save(); show(true) } else resume()
        playState()
        wake()
    }

    private fun seek(t: Long, exact: Boolean = false) {
        val d = if (dur() > 0) dur() else line.length
        val to = t.coerceIn(0, max(0, d - 500))
        jump(to, true, exact)
        line.pos = to
        now.text = fmtClock(to)
    }

    // ---------------------------------------------------------------- showing and hiding

    private val hide = Runnable { if (playing() && panel == null && !dragging) show(false) }

    private fun wake() {
        view.removeCallbacks(hide)
        if (visible) view.postDelayed(hide, 3200)
    }

    private fun show(on: Boolean) {
        if (locked) {
            lockBtn.visibility = if (on) View.VISIBLE else View.GONE
            if (on) view.postDelayed({ if (locked) lockBtn.visibility = View.GONE }, 2500)
            return
        }
        visible = on
        for (v in listOf(controls, shade)) {
            v.animate().cancel()
            if (on) { v.visibility = View.VISIBLE; v.animate().alpha(1f).setDuration(150).withEndAction(null).start() }
            else v.animate().alpha(0f).setDuration(200).withEndAction { v.visibility = View.GONE }.start()
        }
        for (v in listOf<View>(title, bottom)) v.visibility = View.VISIBLE
        subs.animate().translationY(if (on) -dp(88).toFloat() else 0f).setDuration(180).start()
        if (on) {
            volumeLevel.set(volume())
            brightLevel.set(brightness())
            wake()
        }
    }

    private fun setLocked(on: Boolean) {
        if (on) show(false)
        locked = on
        lockBtn.visibility = if (on) View.VISIBLE else View.GONE
        if (on) {
            flash("Screen locked. Hold the lock to unlock.")
            view.postDelayed({ if (locked) lockBtn.visibility = View.GONE }, 2500)
        } else show(true)
    }

    private val hideMessage = Runnable { message.visibility = View.GONE }
    private fun flash(s: String, ms: Long = 1200) {
        message.text = s
        message.visibility = View.VISIBLE
        view.removeCallbacks(hideMessage)
        view.postDelayed(hideMessage, ms)
    }

    /** True when the back key only closed something inside the player. */
    fun back(): Boolean {
        if (locked) { show(true); flash("Hold the lock to unlock"); return true }
        if (panel != null) { closePanel(); return true }
        return false
    }

    // ---------------------------------------------------------------- picture size

    private fun shape() {
        val w = view.width
        val h = view.height
        if (w == 0 || h == 0 || size.width == 0) return
        val real = size.width * size.pixelWidthHeightRatio / size.height
        val screen = w.toFloat() / h
        val ratio = when (fit) { 2 -> screen; 3 -> 16f / 9; 4 -> 4f / 3; else -> real }
        var vw: Float
        var vh: Float
        if ((ratio > screen) != (fit == 1)) { vw = w.toFloat(); vh = w / ratio } else { vh = h.toFloat(); vw = h * ratio }
        vw *= zoom
        vh *= zoom
        val mx = max(0f, (vw - w) / 2)
        val my = max(0f, (vh - h) / 2)
        panX = panX.coerceIn(-mx, mx)
        panY = panY.coerceIn(-my, my)
        vlc?.let { return it.place(vw.toInt(), vh.toInt(), panX, panY) }
        val p = surface.layoutParams as FrameLayout.LayoutParams
        if (p.width != vw.toInt() || p.height != vh.toInt()) {
            p.width = vw.toInt()
            p.height = vh.toInt()
            surface.layoutParams = p
        }
        surface.translationX = panX
        surface.translationY = panY
    }

    private fun rotate() {
        userRotated = true
        val wide = a.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        a.requestedOrientation = if (wide) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    // ---------------------------------------------------------------- sound and light

    private fun volume() = am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))

    private fun brightness(): Float {
        val own = a.window.attributes.screenBrightness
        if (own >= 0) return own
        return runCatching { android.provider.Settings.System.getInt(a.contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS) / 255f }.getOrDefault(0.5f).coerceIn(0f, 1f)
    }

    private fun setBoost(v: Int) {
        boost = v
        vlc?.let { return it.volume(if (muted) 0 else v) }
        if (v == 100 && loud == null) return
        runCatching {
            val l = loud ?: LoudnessEnhancer(player.audioSessionId).also { loud = it }
            l.setTargetGain((v - 100) * 12)      // 200% is +12 dB
            l.enabled = v > 100
        }
    }

    // ---------------------------------------------------------------- touch

    private inner class Touch : View.OnTouchListener {
        private var mode = 0        // 1 seek, 2 brightness, 3 volume, 4 pinch, 5 hold for speed, 9 ignore
        private var x0 = 0f
        private var y0 = 0f
        private var start = 0f
        private var from = 0L
        private var target = 0L
        private var dist = 0f
        private var zoom0 = 1f
        private var midX = 0f
        private var midY = 0f
        private var tapAt = 0L
        private var tapX = 0f
        private val slop = dp(12f)
        private val single = Runnable { show(!visible) }
        private val hold = Runnable {
            if (playing()) {
                mode = 5
                rate(Prefs.hold)
                message.text = "${fmtSpeed(Prefs.hold)} speed"
                message.visibility = View.VISIBLE
                view.removeCallbacks(hideMessage)
            }
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            if (locked) {
                if (e.actionMasked == MotionEvent.ACTION_UP) show(true)
                return true
            }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x0 = e.x
                    y0 = e.y
                    // The edges belong to the phone's own gestures
                    mode = if (e.y < dp(24) || e.y > v.height - dp(24) || e.x < dp(16) || e.x > v.width - dp(16)) 9 else 0
                    if (mode == 0) v.postDelayed(hold, 450)
                }
                MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2 && mode != 5) {
                    v.removeCallbacks(hold)
                    if (mode == 1) { seek(from); dragging = false; hideMessage.run() }
                    mode = 4
                    dist = spread(e)
                    zoom0 = zoom
                    midX = (e.getX(0) + e.getX(1)) / 2
                    midY = (e.getY(0) + e.getY(1)) / 2
                }
                MotionEvent.ACTION_MOVE -> move(v, e)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(hold)
                    when (mode) {
                        0 -> if (e.actionMasked == MotionEvent.ACTION_UP) tap(v, e)
                        1 -> { seek(if (e.actionMasked == MotionEvent.ACTION_UP) target else from); dragging = false; flash(message.text.toString(), 400) }
                        2, 3 -> v.postDelayed({ if (mode == 0) restore() }, 700)
                        5 -> { rate(speed); hideMessage.run() }
                    }
                    mode = 0
                    wake()
                }
            }
            return true
        }

        private fun spread(e: MotionEvent) = kotlin.math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))

        private fun move(v: View, e: MotionEvent) {
            val dx = e.x - x0
            val dy = e.y - y0
            if (mode == 0) {
                if (abs(dx) < slop && abs(dy) < slop) return
                v.removeCallbacks(hold)
                if (abs(dx) > abs(dy)) {
                    if (!ready) { mode = 9; return }
                    mode = 1
                    from = pos()
                    target = from
                    dragging = true
                } else {
                    mode = if (x0 < v.width / 2f) 2 else 3
                    start = if (mode == 2) brightness() else volume()
                    only(mode)
                }
                x0 = e.x
                y0 = e.y
                return
            }
            when (mode) {
                1 -> {
                    val span = min(line.length, 180_000L)
                    target = (from + (dx / v.width * span).toLong()).coerceIn(0, line.length)
                    val by = target - from
                    message.text = "${fmtClock(target)}   ${if (by < 0) "−" else "+"}${fmtClock(abs(by))}"
                    message.visibility = View.VISIBLE
                    view.removeCallbacks(hideMessage)
                    line.pos = target
                    now.text = fmtClock(target)
                    jump(target, false)       // the picture follows the finger
                }
                2, 3 -> {
                    val x = (start - dy / (v.height * 0.7f)).coerceIn(0f, 1f)
                    if (mode == 2) {
                        a.window.attributes = a.window.attributes.apply { screenBrightness = max(0.01f, x) }
                        brightLevel.set(x)
                    } else {
                        val m = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(x * m), 0) }
                        volumeLevel.set(x)
                        if (muted) { muted = false; mute() }
                    }
                }
                4 -> if (e.pointerCount >= 2) {
                    zoom = (zoom0 * spread(e) / max(1f, dist)).coerceIn(1f, 6f)
                    val mx = (e.getX(0) + e.getX(1)) / 2
                    val my = (e.getY(0) + e.getY(1)) / 2
                    panX += mx - midX
                    panY += my - midY
                    midX = mx
                    midY = my
                    shape()
                    flash("${(zoom * 100).toInt()}%", 600)
                }
            }
        }

        /** While swiping, only that one level is on the picture. */
        private fun only(m: Int) {
            if (visible) return
            controls.animate().cancel()
            controls.visibility = View.VISIBLE
            controls.alpha = 1f
            for (i in 0 until controls.childCount) controls.getChildAt(i).visibility = View.GONE
            (if (m == 2) brightLevel else volumeLevel).box.visibility = View.VISIBLE
        }

        private fun restore() {
            for (i in 0 until controls.childCount) controls.getChildAt(i).visibility = View.VISIBLE
            if (!visible) controls.visibility = View.GONE
        }

        private fun tap(v: View, e: MotionEvent) {
            restore()
            val t = e.eventTime
            if (t - tapAt < 300 && abs(e.x - tapX) < dp(90)) {
                v.removeCallbacks(single)
                tapAt = t
                val s = Prefs.skip * 1000L
                when {
                    e.x < v.width * 0.38f -> { seek(pos() - s, true); flash("− ${Prefs.skip} s", 600) }
                    e.x > v.width * 0.62f -> { seek(pos() + s, true); flash("+ ${Prefs.skip} s", 600) }
                    else -> toggle()
                }
            } else {
                tapAt = t
                v.postDelayed(single, 300)
            }
            tapX = e.x
        }
    }

    // ---------------------------------------------------------------- side panel

    private fun closePanel() {
        val p = panel ?: return
        panel = null
        view.removeView(p)
        wake()
    }

    /** Opens on the right, so the video stays visible beside it. */
    private fun panel(name: String, tabs: List<Pair<String, () -> Unit>> = emptyList(), on: Int = 0, fill: (LinearLayout) -> Unit) {
        val fresh = panel == null
        panel?.let { view.removeView(it) }
        show(false)
        val wide = view.width > view.height
        val back = FrameLayout(a)
        back.setOnClickListener { closePanel() }
        val box = column(a)
        box.isClickable = true
        val r = dp(24f)
        box.background = GradientDrawable().apply {
            setColor(0xFF141A29.toInt())
            cornerRadii = if (wide) floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r) else floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        box.setPadding(dp(24), dp(10) + if (wide) insetT else 0, dp(20) + if (wide) insetR else 0, insetB)
        box.addView(row(a).apply {
            if (tabs.isEmpty()) addView(text(a, name, 16f, Color.WHITE, bold), lp(0, WRAP, 1f))
            else {
                tabs.forEachIndexed { i, (s, f) ->
                    addView(text(a, s, 16f, if (i == on) Color.WHITE else 0xFF9AA5B8.toInt(), if (i == on) bold else semi).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, 0, dp(22), 0)
                        setOnClickListener { f() }
                    }, lp(WRAP, dp(44)))
                }
                addView(View(a), lp(0, 1, 1f))
            }
            addView(iconButton(a, R.drawable.ic_close, "Close", Color.WHITE, 44, 22) { closePanel() })
        }, lp(MATCH, dp(44)))
        val c = column(a).apply { setPadding(0, dp(6), 0, dp(16)) }
        fill(c)
        box.addView(ScrollView(a).apply { addView(c); isVerticalScrollBarEnabled = false }, lp(MATCH, 0, 1f))
        back.addView(box, if (wide) FrameLayout.LayoutParams(min(dp(384) + insetR, view.width * 3 / 5), MATCH, Gravity.END) else FrameLayout.LayoutParams(MATCH, min(dp(460), view.height * 2 / 3), Gravity.BOTTOM))
        view.addView(back, MATCH, MATCH)
        panel = back
        if (fresh) {
            if (wide) box.translationX = dp(384f) else box.translationY = dp(420f)
            box.animate().translationX(0f).translationY(0f).setDuration(200).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }
    }

    private fun LinearLayout.line(s: String, sub: String?, on: Boolean, run: () -> Unit) = addView(row(a).apply {
        val blue = 0xFF7DB0FF.toInt()
        background = ripple(null, 10, true)
        addView(column(a).apply {
            addView(text(a, s, 15f, if (on) blue else Color.WHITE, semi).oneLine(true))
            if (sub != null) addView(text(a, sub, 12f, 0xFFA9B3C4.toInt()).oneLine(true), lp(MATCH, WRAP).apply { topMargin = dp(4) })
        }, lp(0, WRAP, 1f))
        if (on) addView(icon(a, R.drawable.ic_check, blue, 20))
        setOnClickListener { run() }
    }, lp(MATCH, dp(50)))

    private fun LinearLayout.rule() = addView(View(a).apply { setBackgroundColor(0xFF2B354A.toInt()) }, lp(MATCH, dp(1)).apply { setMargins(0, dp(8), 0, dp(8)) })

    private fun LinearLayout.stepper(s: String, value: () -> String, change: (Int) -> Unit) {
        val v = text(a, value(), 14f, Color.WHITE, semi).apply { gravity = Gravity.CENTER }
        addView(row(a).apply {
            addView(text(a, s, 15f, Color.WHITE, semi), lp(0, WRAP, 1f))
            addView(row(a).apply {
                background = round(0xFF232C40.toInt(), 20)
                addView(iconButton(a, R.drawable.ic_minus, "$s down", Color.WHITE, 42, 18) { change(-1); v.text = value() })
                addView(v, lp(dp(64), WRAP))
                addView(iconButton(a, R.drawable.ic_plus, "$s up", Color.WHITE, 42, 18) { change(1); v.text = value() })
            })
        }, lp(MATCH, dp(48)))
    }

    private fun trackName(f: Format, type: Int): Pair<String, String> {
        val lang = langName(f.language)
        val label = f.label?.takeIf { it.isNotBlank() }
        val file = f.id?.contains("file") == true && label != null
        if (type == C.TRACK_TYPE_TEXT) {
            val kind = when (f.codecs ?: f.sampleMimeType) {
                MimeTypes.TEXT_SSA -> "ASS"
                MimeTypes.APPLICATION_SUBRIP -> "SRT"
                MimeTypes.APPLICATION_PGS, MimeTypes.APPLICATION_VOBSUB -> "picture"
                else -> "text"
            }
            return if (file) (if (f.language == null) baseName(label) else lang) to "File: $label" else (label ?: lang) to "Inside the video, $kind"
        }
        val kind = when (f.sampleMimeType) {
            MimeTypes.AUDIO_AC3 -> "Dolby Digital"
            MimeTypes.AUDIO_E_AC3 -> "Dolby Digital Plus"
            MimeTypes.AUDIO_E_AC3_JOC -> "Dolby Digital Plus, Atmos"
            MimeTypes.AUDIO_AC4 -> "Dolby AC-4"
            MimeTypes.AUDIO_TRUEHD -> "Dolby TrueHD"
            MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_EXPRESS -> "DTS"
            MimeTypes.AUDIO_DTS_HD -> "DTS-HD"
            else -> f.sampleMimeType?.substringAfter('/')?.removePrefix("mp4a-").orEmpty().uppercase().replace("LATM", "AAC")
        }
        val ch = when (f.channelCount) { 1 -> "mono"; 2 -> "stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> if (f.channelCount > 0) "${f.channelCount} channels" else "" }
        return (label ?: lang) to listOf(kind, ch).filter { it.isNotEmpty() }.joinToString(", ")
    }

    private fun remember(which: String, value: String) {
        val old = (if (private) Vault.lang(series) else Prefs.lang(series))?.split(';').orEmpty().filter { !it.startsWith("$which=") }
        val s = (old + "$which=$value").joinToString(";")
        if (private) Vault.setLang(series, s) else Prefs.setLang(series, s)
    }

    private fun tracks(text: Boolean) {
        val type = if (text) C.TRACK_TYPE_TEXT else C.TRACK_TYPE_AUDIO
        panel("", listOf("Subtitles" to { tracks(true) }, "Audio" to { tracks(false) }), if (text) 0 else 1) { c ->
            val e = vlc
            if (e != null) vlcTracks(c, e, text) else {
            val groups = player.currentTracks.groups.filter { it.type == type }
            val any = groups.any { it.isSelected }
            if (text) c.line("Off", null, !any) {
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverridesOfType(type).setTrackTypeDisabled(type, true).build()
                remember("s", "off")
                view.postDelayed({ if (panel != null) tracks(true) }, 150)
            }
            if (!text && groups.isEmpty()) c.addView(text(a, "This video has no sound.", 14f, 0xFFA9B3C4.toInt()).apply { setPadding(0, dp(12), 0, dp(12)) })
            for (g in groups) for (i in 0 until g.length) {
                val f = g.getTrackFormat(i)
                val (name, info) = trackName(f, type)
                val ok = g.isTrackSupported(i, true)
                c.line(name, if (ok) info else "$info, not supported", g.isTrackSelected(i)) {
                    if (!ok) return@line flash("This track cannot be played")
                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(type, false)
                        .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build()
                    remember(if (text) "s" else "a", f.language ?: "")
                    view.postDelayed({ if (panel != null) tracks(text) }, 150)
                }
            }
            }
            if (text) c.line("Open a subtitle file", null, false) { files(File(video.path).parentFile?.takeIf { it.isDirectory } ?: Library.root) }
            c.rule()
            if (text) {
                c.stepper("Size", { "${Prefs.subSize}" }) { Prefs.subSize = (Prefs.subSize + it * 2).coerceIn(10, 48); textSize() }
                c.stepper("Delay", { fmtDelay(renderers.textDelayUs) }) { renderers.textDelayUs = (renderers.textDelayUs + it * 250_000L).coerceIn(-60_000_000L, 60_000_000L); vlc?.textDelay(renderers.textDelayUs) }
            } else {
                c.stepper("Delay", { fmtDelay(renderers.audioDelayUs) }) { renderers.audioDelayUs = (renderers.audioDelayUs + it * 50_000L).coerceIn(-5_000_000L, 5_000_000L); vlc?.audioDelay(renderers.audioDelayUs) }
                c.stepper("Volume boost", { "$boost%" }) { setBoost((boost + it * 10).coerceIn(100, 200)) }
            }
        }
    }

    private fun vlcTracks(c: LinearLayout, e: Vlc, text: Boolean) {
        val all = if (text) e.texts() else e.audios()
        val on = if (text) e.textTrack else e.audio
        fun use(id: Int, key: String, value: String) {
            if (text) e.useText(id) else e.useAudio(id)
            remember(key, value)
            view.postDelayed({ if (panel != null && vlc === e) tracks(text) }, 200)
        }
        if (text) c.line("Off", null, on < 0) { use(-1, "s", "off") }
        else if (all.isEmpty()) c.addView(text(a, "This video has no sound.", 14f, 0xFFA9B3C4.toInt()).apply { setPadding(0, dp(12), 0, dp(12)) })
        for (t in all) c.line(t.name, t.info.ifEmpty { null }, t.id == on) {
            if (text) remember("s", "")
            use(t.id, if (text) "vs" else "va", plain(t.name))
        }
    }

    private val newSize = Runnable { if (vlc != null && !closed) { val p = pos(); val w = wants(); save(); open(p, !w) } }

    private fun textSize() {
        subs.setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, Prefs.subSize.toFloat())
        // VLC reads the size only when it starts, so continue from the same place once the user is done
        if (vlc != null) {
            view.removeCallbacks(newSize)
            view.postDelayed(newSize, 1500)
        }
    }

    private fun fmtDelay(us: Long) = String.format(Locale.US, "%.2f s", us / 1_000_000.0)

    /** A small file list inside the player, so Private does not have to close. */
    private fun files(dir: File): Unit = panel(dir.name.let { if (dir.path == Library.root.path) "Storage" else it }) { c ->
        val up = dir.parentFile
        if (up != null && dir.path != Library.root.path && up.canRead()) c.line("‹ Back", up.name, false) { files(up) }
        val all = dir.listFiles().orEmpty().filter { !it.name.startsWith(".") }.sortedWith { x, y -> Natural.compare(x.name, y.name) }
        val good = all.filter { it.extension.lowercase() in setOf("srt", "ass", "ssa", "vtt") }
        for (f in good) c.line(f.name, "Subtitle, ${fmtSize(f.length())}", false) {
            extraSubs.getOrPut(video.key) { ArrayList() }.add(Uri.fromFile(f))
            val p = pos()
            save()
            val own = if (private) Vault.subtitles(video).size else if (video.path.isNotEmpty()) Library.subtitlesOf(File(video.path)).size else 0
            wantFile = "file" + (own + extraSubs[video.key]!!.size - 1)
            open(p)
            flash("Subtitle opened")
        }
        for (f in all.filter { it.isDirectory }) c.line(f.name, "Folder", false) { files(f) }
        if (good.isEmpty()) c.addView(text(a, "No subtitle files in this folder.", 13f, 0xFFA9B3C4.toInt()).apply { setPadding(0, dp(12), 0, dp(12)) })
    }

    private fun speeds(): Unit = panel("Speed") { c ->
        for (s in listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f, 4f)) c.line(fmtSpeed(s), if (s == 1f) "Normal" else null, s == speed) {
            speed = s
            rate(s)
            speedBtn.text = fmtSpeed(s)
            closePanel()
        }
    }

    private fun fits(): Unit = panel("Screen fit") { c ->
        val about = listOf("The whole picture", "Fills the screen, cuts the edges", "Fills the screen, changes the shape", null, null)
        FITS.forEachIndexed { i, s ->
            c.line(s, about[i], i == fit) {
                fit = i
                zoom = 1f
                panX = 0f
                panY = 0f
                shape()
                fits()
            }
        }
    }

    private fun episodes() {
        val from = max(0, at - 1)
        panel(if (list.size == 1) "1 video" else "${at + 1} of ${list.size}") { c ->
            list.forEachIndexed { i, v ->
                c.line(v.title, fmtLong(v.duration) + if (v.done) ", watched" else if (v.started) ", ${fmtLong(v.duration - v.pos)} left" else "", i == at) {
                    if (i != at) go(i - at) else closePanel()
                }
            }
            c.post { (c.parent as? ScrollView)?.scrollTo(0, from * dp(50)) }
        }
    }

    private fun more(): Unit = panel("More") { c ->
        val v = video
        c.line("Favourite", null, v.fav) { v.fav = !v.fav; saveState(v); more() }
        c.line("Repeat this video", null, repeatOne) {
            repeatOne = !repeatOne
            player.repeatMode = if (repeatOne) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            more()
        }
        c.line("Player engine", if (vlc != null) "VLC, plays almost everything" else "Light", false) { engines() }
        if (list.size > 2) c.line("Shuffle the list", null, false) {
            list = listOf(v) + (list - v).shuffled()
            at = 0
            closePanel()
            flash("Shuffled")
        }
        c.line("Sleep timer", if (sleepAtEnd) "At the end of this video" else if (sleepAt > 0) "In ${fmtLong(sleepAt - System.currentTimeMillis())}" else "Off", false) { sleep() }
        val f = if (vlc == null) player.videoFormat else null
        val info = listOfNotNull(
            if (size.width > 0) "${size.width} × ${size.height}" else null,
            f?.sampleMimeType?.substringAfter('/')?.uppercase(),
            f?.frameRate?.takeIf { it > 0 }?.let { "${Math.round(it)} fps" },
            v.size.takeIf { it > 0 }?.let { fmtSize(it) },
        ).joinToString(", ")
        c.line(v.name, info, false) {}
    }

    private fun engines(): Unit = panel("Player engine") { c ->
        val v = video
        fun use(on: Boolean) {
            closePanel()
            if (on == (vlc != null)) return
            val p = pos()
            save()
            failed.remove(v.key)
            chosen[v.key] = on
            open(p)
        }
        c.line("VLC", "Plays almost every video", vlc != null) { use(true) }
        c.line("Light", "Google's player, for normal files", vlc == null) { use(false) }
        c.addView(text(a, "This is for the video that is open. The normal choice is in Settings.", 13f, 0xFFA9B3C4.toInt()).apply { setPadding(0, dp(12), 0, 0) })
    }

    private fun sleep(): Unit = panel("Sleep timer") { c ->
        c.line("Off", null, sleepAt == 0L && !sleepAtEnd) { sleepAt = 0; sleepAtEnd = false; closePanel() }
        for (m in listOf(15, 30, 45, 60, 90)) c.line("$m minutes", null, false) {
            sleepAt = System.currentTimeMillis() + m * 60_000L
            sleepAtEnd = false
            closePanel()
            flash("Pauses in $m minutes")
        }
        c.line("End of this video", null, sleepAtEnd) { sleepAtEnd = true; sleepAt = 0; closePanel() }
    }

    // ---------------------------------------------------------------- leaving

    /** The app went to the background. */
    fun leave() {
        if (closed) return
        save()
        val p = if (ended()) 0L else pos()
        goOn = wants() && !ended()
        val e = vlc
        if (e == null) return pause()
        // VLC loses its drawing surface when the app is left, so close the video properly now
        away = p
        ready = false
        vlc = null
        view.removeView(e.box)
        e.release()
    }

    /** The app is on the screen again: show the same place, and go on if it was playing. */
    fun comeBack() {
        val p = away
        away = -1
        val go = goOn
        goOn = false
        if (closed) return
        if (p >= 0) open(p, !go) else if (go) resume()
        if (!go && !locked) show(true)
    }

    fun release() {
        if (closed) return
        save()
        closed = true
        view.removeCallbacks(tick)
        view.removeCallbacks(hide)
        view.removeCallbacks(hideMessage)
        vlc?.release()
        loud?.release()
        player.release()
    }
}
