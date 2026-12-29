package com.eazaz.ezplayer

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import javax.crypto.Cipher

class App : android.app.Application() {
    override fun onCreate() {
        super.onCreate()
        app = this
        Prefs.init(this)
        // If the app ever crashes, keep the reason so it can be shown at the next start
        val normal = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                val phone = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}"
                val v = packageManager.getPackageInfo(packageName, 0).versionName
                crashFile.writeText("EZ Player $v, $phone\n" + android.util.Log.getStackTraceString(e).take(6000))
            }
            normal?.uncaughtException(t, e)
        }
    }
}

val crashFile: java.io.File get() = java.io.File(app.filesDir, "crash.txt")

class MainActivity : Activity() {
    private lateinit var frame: FrameLayout       // everything
    private lateinit var pages: FrameLayout       // library screens, inside the system bars
    private lateinit var strip: TextView          // "Locking Xman2, 64%"
    private val stack = ArrayList<Screen>()
    private val dialogs = ArrayList<Dialog>()
    private var player: PlayerScreen? = null
    private var pending: Intent? = null
    private val onJobs: () -> Unit = { showJobs() }

    val version: String get() = packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0"

    /** True while something private is on screen: no screenshots, blank in recent apps. */
    val secret: Boolean get() = stack.any { it.secret } || player?.private == true

    // ---------------------------------------------------------------- life

    @Suppress("DEPRECATION")
    override fun onCreate(b: Bundle?) {
        super.onCreate(null)
        window.setDecorFitsSystemWindows(false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        frame = FrameLayout(this).apply { setBackgroundColor(Color.WHITE) }
        pages = FrameLayout(this)
        strip = text(this, "", 14f, Color.WHITE, semi).oneLine().apply {
            background = round(INK, 22)
            gravity = Gravity.CENTER
            setPadding(dp(20), 0, dp(20), 0)
            visibility = View.GONE
            setOnClickListener { stopJobs() }
        }
        frame.addView(pages, MATCH, MATCH)
        pages.setOnApplyWindowInsetsListener { v, i ->
            val s = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            v.setPadding(s.left, s.top, s.right, s.bottom)
            (strip.layoutParams as? FrameLayout.LayoutParams)?.let { it.bottomMargin = s.bottom + dp(16); strip.requestLayout() }
            i
        }
        frame.addView(strip, FrameLayout.LayoutParams(WRAP, dp(44), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { setMargins(dp(16), 0, dp(16), dp(24)) })
        setContentView(frame)
        lightBars()
        Jobs.listeners.add(onJobs)
        Jobs.onFinish = { error ->
            if (error != null) say(error, true)
            Library.refresh { refreshAll(); Lengths.fix { refreshLists() } }
        }
        push(if (allowed()) HomeScreen(this, false) else AccessScreen(this), false)
        pending = intent
        if (allowed() && !Jobs.busy) bg({ if (Prefs.engine == 0) Vlc.warm(); Vault.tidy(); Thumbs.removeOld() }) {}
        showCrash()
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        pending = i
    }

    private fun showCrash() {
        val s = runCatching { crashFile.readText() }.getOrNull() ?: return
        crashFile.delete()
        ask(this, "The app closed because of an error", "Copy the report and send it to Claude to get it fixed.\n\n" + s.lines().take(5).joinToString("\n") { it.trim() }.take(400), "Copy report", cancel = "Close") {
            copy(this, s)
            say("Report copied")
            true
        }
    }

    private fun allowed() = Environment.isExternalStorageManager()

    override fun onResume() {
        super.onResume()
        if (!allowed()) return
        if (stack.firstOrNull() is AccessScreen) {
            stack.clear()
            pages.removeAllViews()
            push(HomeScreen(this, false), false)
        }
        Library.refresh {
            refreshAll()
            Lengths.fix { refreshLists() }
            pending?.let { pending = null; openFromOutside(it) }
        }
    }

    override fun onStart() {
        super.onStart()
        player?.comeBack()
    }

    override fun onStop() {
        super.onStop()
        player?.leave()
        if (stack.any { it.secret } || player?.private == true || Vault.isOpen) closePrivate()
    }

    override fun onDestroy() {
        player?.release()
        Jobs.listeners.remove(onJobs)
        super.onDestroy()
    }

    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        player?.relayout()
    }

    /** Leaves every private screen and forgets the key. */
    private fun closePrivate() {
        for (d in dialogs.toList()) runCatching { d.dismiss() }
        if (player?.private == true) closePlayer()
        val at = stack.indexOfFirst { it.secret }
        if (at >= 0) {
            while (stack.size > at) pages.removeView(stack.removeAt(stack.size - 1).root)
            if (stack.isEmpty()) push(HomeScreen(this, false), false)
            stack.last().root.visibility = View.VISIBLE
        }
        Vault.close()
        secure()
    }

    private fun secure() {
        val f = WindowManager.LayoutParams.FLAG_SECURE
        if (secret) window.addFlags(f) else window.clearFlags(f)
    }

    fun track(d: Dialog) {
        dialogs.add(d)
        d.setOnDismissListener { dialogs.remove(d) }
    }

    private fun lightBars() {
        val both = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(both, both)
    }

    fun say(s: String, long: Boolean = false) = Toast.makeText(this, s, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- moving between screens

    fun isTop(s: Screen) = stack.lastOrNull() === s

    fun push(s: Screen, animate: Boolean = true) {
        val old = stack.lastOrNull()
        stack.add(s)
        secure()
        val v = s.root
        pages.addView(v, MATCH, MATCH)
        if (animate && old != null) {
            v.translationX = pages.width * 0.25f
            v.alpha = 0f
            v.animate().translationX(0f).alpha(1f).setDuration(200).setInterpolator(DecelerateInterpolator()).withEndAction {
                if (stack.lastOrNull() !== old) old.root.visibility = View.GONE
                if (isTop(s)) s.shown()
            }.start()
        } else {
            old?.root?.visibility = View.GONE
            v.post { if (isTop(s)) s.shown() }
        }
    }

    /** [keep] leaves Private unlocked, for the step that follows the password screen. */
    fun closeIfTop(s: Screen, keep: Boolean = false) {
        if (isTop(s) && stack.size > 1) pop(keep)
    }

    private fun pop(keep: Boolean = false) {
        val s = stack.removeAt(stack.size - 1)
        val below = stack.last()
        below.root.visibility = View.VISIBLE
        below.refresh()
        s.root.animate().translationX(pages.width * 0.25f).alpha(0f).setDuration(160).withEndAction { pages.removeView(s.root) }.start()
        if (!keep && stack.none { it.secret }) Vault.close()
        secure()
    }

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val p = player
        if (p != null) {
            if (!p.back()) closePlayer()
            return
        }
        val top = stack.last()
        if (top.back()) return
        if (stack.size > 1) {
            keyboard(top.root, false)
            pop()
        } else super.onBackPressed()
    }

    /** Only the video lists, so a settings page never jumps while lengths are being read. */
    fun refreshLists() {
        for (s in stack.toList()) if (s is HomeScreen || s is FolderScreen) s.refresh()
    }

    fun refreshAll() {
        for (s in stack.toList()) s.refresh()
    }

    // ---------------------------------------------------------------- data for the screens

    fun videos(priv: Boolean): List<Video> = if (priv) Vault.videos else Library.visible()
    private fun alias(priv: Boolean) = if (priv) Vault.alias else Prefs.alias
    fun groups(priv: Boolean, byName: Boolean): List<Group> =
        if (byName) groupByName(videos(priv), alias(priv)) else groupByFolder(videos(priv))

    fun groupVideos(key: String, priv: Boolean): List<Video> = when {
        key == "f:" -> videos(priv).filter { it.fav }
        key.startsWith("n:") -> alias(priv).let { al -> videos(priv).filter { "n:" + seriesTitle(it, al).lowercase(Locale.ROOT) == key } }
        else -> videos(priv).filter { "d:" + it.folder == key }
    }

    // ---------------------------------------------------------------- playing

    fun play(list: List<Video>, at: Int) {
        if (at !in list.indices || player != null) return
        val p = PlayerScreen(this, list, at)
        player = p
        secure()
        frame.addView(p.view, MATCH, MATCH)
        p.start()
    }

    /** Plays a video together with the rest of its series, so "next" works. */
    fun playInSeries(v: Video) {
        val list = sortVideos(groupVideos("n:" + seriesTitle(v, alias(v.private)).lowercase(Locale.ROOT), v.private), Sort.NAME, true)
        val at = list.indexOfFirst { it.key == v.key }
        if (at >= 0) play(list, at) else play(listOf(v), 0)
    }

    fun closePlayer() {
        val p = player ?: return
        player = null
        p.release()
        frame.removeView(p.view)
        window.insetsController?.show(WindowInsets.Type.systemBars())
        lightBars()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        window.attributes = window.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
        secure()
        refreshAll()
    }

    private fun openFromOutside(i: Intent) {
        val u = i.data ?: return
        if (i.action != Intent.ACTION_VIEW) return
        i.data = null
        var path = if (u.scheme == "file") u.path else null
        var name = u.lastPathSegment ?: "Video"
        if (u.scheme == "content") runCatching {
            contentResolver.query(u, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(MediaStore.MediaColumns.DATA).let { if (it >= 0) path = c.getString(it) }
                    c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME).let { if (it >= 0) c.getString(it)?.let { n -> name = n } }
                }
            }
        }
        closePlayer()
        val known = Library.videos.firstOrNull { it.path == path }
        if (known != null) playInSeries(known)
        else play(listOf(Video(u.toString(), name.substringAfterLast('/'), path ?: "", 0, 0, 0, link = u.toString())), 0)
    }

    // ---------------------------------------------------------------- private

    fun openPrivate() = withVault { push(HomeScreen(this, true)); Lengths.fix { refreshLists() } }

    /** Asks for the password first when Private is locked, or sets one on first use. */
    private fun withVault(run: () -> Unit) = when {
        Vault.isOpen -> run()
        Vault.exists() -> push(UnlockScreen(this, run))
        else -> push(PasswordScreen(this, false, run))
    }

    fun lock(list: List<Video>) = withVault {
        val k = Vault.session
        if (k != null) {
            Jobs.start(Jobs.Job("Locking", list) { v, p -> Vault.lock(k, v, p) })
            say("Locking ${countVideos(list.size)}. The originals are removed when done.")
        }
        if (stack.none { it.secret }) Vault.close()
    }

    fun restore(list: List<Video>) {
        val k = Vault.session ?: return
        Jobs.start(Jobs.Job("Restoring", list) { v, p -> Vault.restore(k, v, p) })
    }

    private fun showJobs() {
        val j = Jobs.now
        val v = j?.current
        if (j == null || v == null || player != null) {
            strip.visibility = View.GONE
        } else {
            strip.visibility = View.VISIBLE
            // The name of a locked video is shown only while Private is open.
            val name = if (v.private && !Vault.isOpen) "" else " " + v.title
            strip.text = "${j.verb}$name  ·  ${(j.progress * 100).toInt()}%" + if (j.list.size > 1) "  ·  ${j.at + 1} of ${j.list.size}" else ""
        }
        for (s in stack) if (s is FolderScreen) s.progress()
    }

    private fun stopJobs() {
        val j = Jobs.now ?: return
        ask(this, "Stop ${j.verb.lowercase()}?", "The video being worked on stays as it was. Finished ones are kept.", "Stop", true, cancel = "Keep going") { j.cancel = true; true }
    }

    fun showCode(code: String, then: () -> Unit) {
        val t = text(this, code, 21f, INK, bold).apply {
            gravity = Gravity.CENTER
            background = round(SOFT, 16)
            setPadding(dp(12), dp(18), dp(12), dp(18))
            setTextIsSelectable(true)
        }
        val d = ask(this, "Your recovery code", "Write this down and keep it safe. It opens Private if you forget the password. It is shown only now. Without the password or this code, your private videos cannot be opened by anyone.", "I saved it", extra = column(this).apply {
            addView(t, lp(MATCH, WRAP))
            addView(text(this@MainActivity, "Copy code", 15f, Prefs.accent, bold).apply {
                gravity = Gravity.CENTER
                setOnClickListener { copy(this@MainActivity, code); say("Copied") }
            }, lp(MATCH, dp(44)))
        }, cancel = null) { if (Vault.isOpen) then(); true }
        dialogs.remove(d)      // stays open if the user leaves the app to save the code somewhere
    }

    fun newRecoveryCode() = ask(this, "Make a new recovery code?", "Your old code will stop working.", "Make new") {
        bg({ Vault.newCode() }) { r -> r.fold({ if (Vault.isOpen) showCode(it) {} }, { say(it.message ?: "Could not make a code") }) }
        true
    }

    // ---------------------------------------------------------------- fingerprint

    private fun hasFingerprint() =
        getSystemService(BiometricManager::class.java).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS

    fun offerFingerprint() {
        if (Vault.isOpen && hasFingerprint()) ask(this, "Use your fingerprint too?", "You can then open Private without typing the password.", "Yes", cancel = "Not now") { saveFingerprint(); true }
    }

    fun saveFingerprint() {
        if (!hasFingerprint()) return say("No fingerprint is set up on this phone")
        val c = runCatching { Vault.fingerprintCipherToSave() }.getOrElse { return say("Fingerprint is not available") }
        prompt("Turn on fingerprint", c) { ok ->
            if (ok != null && runCatching { Vault.saveFingerprint(ok) }.isSuccess) say("Fingerprint is on")
        }
    }

    fun useFingerprint(done: (Boolean) -> Unit) {
        val c = Vault.fingerprintCipherToOpen() ?: return done(false)
        prompt("Open Private", c) { ok -> if (ok != null) bg({ Vault.openFingerprint(ok) }) { done(it.getOrDefault(false)) } }
    }

    private fun prompt(title: String, c: Cipher, done: (Cipher?) -> Unit) {
        BiometricPrompt.Builder(this).setTitle(title)
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButton("Cancel", mainExecutor) { _, _ -> done(null) }
            .build()
            .authenticate(BiometricPrompt.CryptoObject(c), CancellationSignal(), mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult) = done(r.cryptoObject?.cipher)
                override fun onAuthenticationError(code: Int, s: CharSequence?) = done(null)
            })
    }

    // ---------------------------------------------------------------- actions on videos

    fun videoMenu(v: Video) = sheet(this, v.title, buildList {
        add(Choice(R.drawable.ic_play, "Play") { playInSeries(v) })
        add(Choice(if (v.fav) R.drawable.ic_heart_on else R.drawable.ic_heart, if (v.fav) "Remove from favourites" else "Favourite") {
            v.fav = !v.fav
            saveState(v)
            refreshAll()
        })
        add(Choice(R.drawable.ic_check, if (v.done) "Mark as not watched" else "Mark as watched") {
            v.done = !v.done
            v.pos = 0
            v.last = if (v.done) System.currentTimeMillis() else 0
            saveState(v)
            refreshAll()
        })
        if (v.private) add(Choice(R.drawable.ic_unlock, "Unlock and restore") { restore(listOf(v)) })
        else add(Choice(R.drawable.ic_lock, "Lock in Private") { lock(listOf(v)) })
        add(Choice(R.drawable.ic_edit, "Rename") { rename(v) })
        if (!v.private) add(Choice(R.drawable.ic_share, "Share") { share(listOf(v)) })
        add(Choice(R.drawable.ic_info, "Info") { info(v) })
        add(Choice(R.drawable.ic_trash, "Delete", true) { delete(listOf(v)) {} })
    })

    private fun info(v: Video) {
        val when_ = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(v.date))
        ask(this, v.title, "Length: ${fmtClock(v.duration)}\nSize: ${fmtSize(v.size)}\nType: ${v.ext}\nDate: $when_\n" + (if (v.private) "Came from: " else "Folder: ") + v.folder, "Close", cancel = null) { true }
    }

    private fun rename(v: Video) = askText(this, "Rename", v.title, "Rename") { s ->
        bg({ if (v.private) Vault.rename(v, s) else Library.rename(v, s) }) { r ->
            r.exceptionOrNull()?.let { say(it.message ?: "Could not rename", true) }
            Library.refresh { refreshAll() }
        }
    }

    fun delete(list: List<Video>, after: () -> Unit) {
        val what = if (list.size == 1) list[0].title else countVideos(list.size)
        ask(this, "Delete $what?", "This cannot be undone.", "Delete", true) {
            val k = Vault.session
            bg({ for (v in list) if (v.private) Vault.remove(k!!, v.vaultId!!) else Library.delete(v) }) { r ->
                r.exceptionOrNull()?.let { say(it.message ?: "Could not delete", true) }
                Library.refresh { refreshAll() }
            }
            after()
            true
        }
    }

    fun share(list: List<Video>) {
        val uris = ArrayList<Uri>(list.filter { it.mediaId >= 0 }.map { Library.uri(it) })
        if (uris.isEmpty()) return
        val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        startActivity(Intent.createChooser(i.setType("video/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
    }

    // ---------------------------------------------------------------- actions on tiles

    fun groupMenu(g: Group, priv: Boolean) = sheet(this, g.title, buildList {
        val list = sortVideos(g.videos, Sort.NAME, true)
        add(Choice(R.drawable.ic_play, "Play all") { play(list, 0) })
        if (g.key.startsWith("n:")) {
            add(Choice(R.drawable.ic_edit, "Rename group") { askText(this@MainActivity, "Rename group", g.title, "Rename") { regroup(g, it, priv) } })
            add(Choice(R.drawable.ic_merge, "Merge with another group") { merge(g, priv) })
            if (g.videos.any { rawSeries(it).lowercase(Locale.ROOT) in alias(priv) }) add(Choice(R.drawable.ic_restore, "Undo rename and merge") {
                val names = g.videos.mapTo(HashSet()) { rawSeries(it).lowercase(Locale.ROOT) }
                setAlias(alias(priv).filterKeys { it !in names }, priv)
            })
        }
        if (priv) add(Choice(R.drawable.ic_unlock, "Unlock and restore all") { restore(list) })
        else {
            add(Choice(R.drawable.ic_lock, "Lock all in Private") { lock(list) })
            if (g.key.startsWith("d:")) add(Choice(R.drawable.ic_eye_off, "Hide this folder") {
                Prefs.hidden = Prefs.hidden + g.key.drop(2)
                refreshAll()
                say("Hidden. Show it again in Settings.")
            })
        }
        add(Choice(R.drawable.ic_trash, "Delete all", true) { delete(list) {} })
    })

    private fun setAlias(m: Map<String, String>, priv: Boolean) {
        if (priv) Vault.saveAlias(m) else Prefs.alias = m
        refreshAll()
    }

    private fun regroup(g: Group, title: String, priv: Boolean) =
        setAlias(alias(priv) + g.videos.associate { rawSeries(it).lowercase(Locale.ROOT) to title }, priv)

    private fun merge(g: Group, priv: Boolean) {
        val others = sortGroups(groups(priv, true).filter { it.key != g.key }, Sort.NAME, true)
        if (others.isEmpty()) return say("There is no other group")
        sheet(this, "Merge ${g.title} into", others.map { o -> Choice(0, "${o.title}  (${o.videos.size})") { regroup(g, o.title, priv) } })
    }

    // ---------------------------------------------------------------- about

    fun about() = ask(this, "EZ Player", "Version $version\n\nMade by Eazaz Ahamad.\n\nPlays video with VLC's engine, libVLC (LGPL 2.1), and AndroidX Media3. Dolby and DTS sound use the FFmpeg decoder from the Jellyfin project (GPL 3.0).", "Close", cancel = null) { true }
}
