package com.eazaz.ezplayer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView

abstract class Screen(val a: MainActivity) {
    /** Private screens block screenshots and close when the app is left. */
    open val secret = false
    val root: LinearLayout by lazy { column(a).apply { setBackgroundColor(Color.WHITE); isClickable = true; build(this) } }
    abstract fun build(v: LinearLayout)
    open fun refresh() = Unit
    open fun shown() = Unit
    open fun back(): Boolean = false

    fun header(title: String, size: Float = 26f, vararg actions: View): LinearLayout = row(a).apply {
        setPadding(dp(6), dp(12), dp(6), 0)
        addView(iconButton(a, R.drawable.ic_back, "Back") { a.onBackPressed() })
        addView(text(a, title, size, INK, bold).oneLine(), lp(0, WRAP, 1f))
        actions.forEach { addView(it) }
    }
}

fun list(a: MainActivity) = ListView(a).apply {
    divider = null
    selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
    isVerticalScrollBarEnabled = false
    isFastScrollEnabled = true
    clipToPadding = false
    setPadding(0, 0, 0, dp(24))
}

// ---------------------------------------------------------------- tiles

class Tile(a: MainActivity, ratio: Float) : LinearLayout(a) {
    val box = Box(a, ratio)
    val img = ImageView(a).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    val label = badge(a)
    val name = text(a, "", 14f, INK, semi).oneLine()
    val sub = text(a, "", 12f, SUB).oneLine()
    val mark = icon(a, R.drawable.ic_check, Color.WHITE, 26)
    val bar = Bar(a, 0xFF6B7280.toInt(), Prefs.accent)

    init {
        orientation = VERTICAL
        box.rounded(18)
        box.addView(img, MATCH, MATCH)
        box.addView(label, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(8), dp(8)) })
        box.addView(bar, FrameLayout.LayoutParams(MATCH, dp(4), Gravity.BOTTOM))
        mark.setPadding(dp(4), dp(4), dp(4), dp(4))
        box.addView(mark, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(8), dp(8), 0) })
        box.foreground = ripple(null, 18)
        addView(box, lp(MATCH, WRAP))
        addView(name, lp(MATCH, WRAP).apply { topMargin = dp(7) })
        addView(sub, lp(MATCH, WRAP).apply { topMargin = dp(3) })
        bar.visibility = GONE
        mark.visibility = GONE
    }

    fun select(on: Boolean) {
        mark.visibility = if (on) VISIBLE else GONE
        mark.background = round(Prefs.accent, 13)
        img.alpha = if (on) 0.55f else 1f
    }
}

/** Shows any list as rows of tiles, building only the rows on screen. */
class TileAdapter<T>(val a: MainActivity, val cols: () -> Int, val ratio: Float, val bind: (Tile, T) -> Unit, val click: (T) -> Unit, val hold: (T) -> Unit) : BaseAdapter() {
    var items: List<T> = emptyList()
        set(v) { field = v; notifyDataSetChanged() }

    override fun getCount() = (items.size + cols() - 1) / cols()
    override fun getItem(p: Int): Any = p
    override fun getItemId(p: Int) = p.toLong()

    override fun getView(p: Int, old: View?, parent: ViewGroup): View {
        val n = cols()
        val r = (old as? LinearLayout)?.takeIf { it.childCount == n } ?: LinearLayout(a).apply {
            setPadding(dp(11), dp(6), dp(11), dp(6))
            repeat(n) { addView(Tile(a, ratio), lp(0, WRAP, 1f).apply { setMargins(dp(5), 0, dp(5), 0) }) }
        }
        for (i in 0 until n) {
            val t = r.getChildAt(i) as Tile
            val x = items.getOrNull(p * n + i)
            t.visibility = if (x == null) View.INVISIBLE else View.VISIBLE
            if (x == null) { Thumbs.into(t.img, null); t.setOnClickListener(null); t.box.setOnClickListener(null); continue }
            bind(t, x)
            t.box.setOnClickListener { click(x) }
            t.box.setOnLongClickListener { hold(x); true }
            t.setOnClickListener { click(x) }
        }
        return r
    }
}

// ---------------------------------------------------------------- home, normal and private

class HomeScreen(a: MainActivity, private val priv: Boolean) : Screen(a) {
    override val secret get() = priv
    private lateinit var lv: ListView
    private lateinit var top: LinearLayout
    private lateinit var empty: TextView

    private val tiles = TileAdapter<Group>(a, { Prefs.cols }, 1f, { t, g ->
        Thumbs.into(t.img, cover(g))
        t.name.text = g.title
        t.sub.text = countVideos(g.videos.size)
        t.label.text = when (Prefs.folderLabel) { 0 -> fmtLong(g.time); 1 -> fmtSize(g.size); else -> "" }
        t.label.visibility = if (Prefs.folderLabel == 2) View.GONE else View.VISIBLE
    }, { g ->
        if (Prefs.byName && g.videos.size == 1) a.play(g.videos, 0) else a.push(FolderScreen(a, priv, g.key, g.title))
    }, { g -> a.groupMenu(g, priv) })

    private fun cover(g: Group): Video? =
        if (Prefs.byName) g.videos.minWithOrNull { x, y -> Natural.compare(x.name, y.name) } else g.videos.maxByOrNull { it.date }

    override fun build(v: LinearLayout) {
        val head = row(a)
        head.setPadding(dp(if (priv) 6 else 16), dp(12), dp(6), 0)
        if (priv) head.addView(iconButton(a, R.drawable.ic_back, "Back") { a.onBackPressed() })
        val title = row(a)
        title.addView(text(a, if (priv) "Private" else "EZ Player", 26f, INK, bold))
        if (priv) {
            title.addView(gap(a, 8))
            title.addView(icon(a, R.drawable.ic_lock, INK, 20))
        } else holdForPrivate(title)
        head.addView(title, lp(0, dp(44), 1f))
        if (priv) head.addView(iconButton(a, R.drawable.ic_plus, "Add videos") { a.push(PickScreen(a)) })
        head.addView(iconButton(a, R.drawable.ic_search, "Search") { a.push(SearchScreen(a, priv)) })
        head.addView(iconButton(a, R.drawable.ic_more, "Menu") { menu() })
        v.addView(head)
        top = column(a)
        lv = list(a)
        lv.addHeaderView(top, null, false)
        lv.adapter = tiles
        empty = text(a, "", 15f, SUB).apply { gravity = Gravity.CENTER; setPadding(dp(32), dp(48), dp(32), 0); setLineSpacing(dp(3).toFloat(), 1f) }
        v.addView(lv, lp(MATCH, 0, 1f))
        refresh()
    }

    /** Private has no visible button: hold the app name for 2 seconds. */
    private fun holdForPrivate(v: View) {
        val open = Runnable {
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            a.openPrivate()
        }
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.postDelayed(open, 2000)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.removeCallbacks(open)
            }
            true
        }
    }

    private fun menu() = sheet(a, null, buildList {
        add(Choice(R.drawable.ic_heart, "Favourites") { a.push(FolderScreen(a, priv, "f:", "Favourites")) })
        if (priv) {
            add(Choice(R.drawable.ic_key, "Change password") { a.push(PasswordScreen(a, false)) })
            add(Choice(R.drawable.ic_finger, if (Prefs.bio == null) "Turn on fingerprint" else "Turn off fingerprint") {
                if (Prefs.bio == null) a.saveFingerprint() else { Prefs.bio = null; a.say("Fingerprint is off") }
            })
            add(Choice(R.drawable.ic_restore, "New recovery code") { a.newRecoveryCode() })
        } else {
            add(Choice(R.drawable.ic_settings, "Settings") { a.push(SettingsScreen(a)) })
            add(Choice(R.drawable.ic_info, "About") { a.about() })
        }
    })

    override fun refresh() {
        val all = a.videos(priv)
        val scope = if (priv) "phome" else "home"
        top.removeAllViews()
        val recent = all.filter { it.started }.sortedByDescending { it.last }.take(12)
        if (recent.isNotEmpty()) {
            top.addView(text(a, "Continue watching", 15f, INK, semi).apply { setPadding(dp(16), dp(12), dp(16), dp(10)) })
            top.addView(continueRow(a, recent) { a.playInSeries(it) })
        }
        top.addView(row(a).apply {
            setPadding(dp(16), dp(8), dp(16), dp(2))
            fun tab(s: String, name: Boolean) = addView(text(a, s, 15f, if (Prefs.byName == name) INK else 0xFF6B7280.toInt(), if (Prefs.byName == name) bold else semi).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, dp(18), 0)
                setOnClickListener { Prefs.byName = name; refresh() }
            }, lp(WRAP, dp(44)))
            tab("Folder", false)
            tab("Name", true)
            addView(View(a), lp(0, 1, 1f))
            addView(sortButton(a, scope) { refresh() }, lp(WRAP, dp(44)))
        })
        if (all.isEmpty()) {
            empty.text = if (priv) "No private videos yet.\nTap + to add some." else if (Library.loaded) "No videos found on this phone." else "Looking for videos…"
            top.addView(empty)
        }
        tiles.items = sortGroups(a.groups(priv, Prefs.byName), Prefs.sort(scope), Prefs.asc(scope))
    }
}

// ---------------------------------------------------------------- inside a folder or series

class FolderScreen(a: MainActivity, private val priv: Boolean, private val key: String, private val title: String) : Screen(a) {
    override val secret get() = priv
    private lateinit var lv: ListView
    private lateinit var top: FrameLayout
    private lateinit var bar: LinearLayout
    private var items: List<Video> = emptyList()
    private val picked = LinkedHashSet<String>()
    private val scope get() = if (key == "f:") "fav" else if (key.startsWith("n:")) "series" else "folder"

    private val rows = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(p: Int): Any = items[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getView(p: Int, old: View?, parent: ViewGroup): View {
            val r = old as? VideoRow ?: VideoRow(a)
            val v = items[p]
            r.bind(v, v.key in picked, picked.isNotEmpty())
            r.setOnClickListener { tap(v) }
            r.setOnLongClickListener { toggle(v); true }
            r.more.setOnClickListener { a.videoMenu(v) }
            return r
        }
    }
    private val tiles = TileAdapter<Video>(a, { maxOf(2, Prefs.cols - 1) }, 0.6f, { t, v ->
        Thumbs.into(t.img, v)
        t.name.text = v.title
        t.sub.text = if (v.started) timeLeft(v) else if (v.done) "Watched" else fmtSize(v.size)
        t.label.text = fmtLong(v.duration)
        t.bar.visibility = if (v.started) View.VISIBLE else View.GONE
        t.bar.value = if (v.duration > 0) v.pos.toFloat() / v.duration else 0f
        t.select(v.key in picked)
    }, { tap(it) }, { toggle(it) })

    override fun build(v: LinearLayout) {
        top = FrameLayout(a)
        v.addView(top, lp(MATCH, WRAP))
        lv = list(a)
        bar = column(a)
        lv.addHeaderView(bar, null, false)
        v.addView(lv, lp(MATCH, 0, 1f))
        refresh()
    }

    private fun tap(v: Video) = if (picked.isNotEmpty()) toggle(v) else a.play(items, items.indexOf(v))

    private fun toggle(v: Video) {
        if (!picked.add(v.key)) picked.remove(v.key)
        head()
        rows.notifyDataSetChanged()
        tiles.notifyDataSetChanged()
    }

    override fun back(): Boolean {
        if (picked.isEmpty()) return false
        picked.clear()
        refresh()
        return true
    }

    /** Redraws only when a video of this folder is being locked. */
    fun progress() {
        if (!Prefs.grid && items.any { it.key == Jobs.now?.current?.key }) rows.notifyDataSetChanged()
    }

    private fun head() {
        top.removeAllViews()
        if (picked.isNotEmpty()) {
            val sel = items.filter { it.key in picked }
            top.addView(row(a).apply {
                setPadding(dp(6), dp(12), dp(6), 0)
                addView(iconButton(a, R.drawable.ic_close, "Cancel") { back() })
                addView(text(a, "${sel.size} selected", 18f, INK, bold).oneLine(), lp(0, WRAP, 1f))
                addView(iconButton(a, R.drawable.ic_all, "Select all") {
                    if (picked.size == items.size) picked.clear() else items.forEach { picked.add(it.key) }
                    refresh()
                })
                addView(iconButton(a, if (priv) R.drawable.ic_unlock else R.drawable.ic_lock, if (priv) "Restore" else "Lock") {
                    if (priv) a.restore(sel) else a.lock(sel)
                    back()
                })
                if (!priv) addView(iconButton(a, R.drawable.ic_share, "Share") { a.share(sel); back() })
                addView(iconButton(a, R.drawable.ic_trash, "Delete") { a.delete(sel) { back() } })
            }, MATCH, dp(68))
            return
        }
        top.addView(row(a).apply {
            setPadding(dp(6), dp(12), dp(6), 0)
            addView(iconButton(a, R.drawable.ic_back, "Back") { a.onBackPressed() })
            addView(column(a).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(row(a).apply {
                    addView(text(a, title, 22f, INK, bold).oneLine(), LinearLayout.LayoutParams(WRAP, WRAP).apply { weight = 0f })
                    if (priv) { addView(gap(a, 7)); addView(icon(a, R.drawable.ic_lock, INK, 17)) }
                })
                addView(text(a, countVideos(items.size) + " · " + fmtLong(items.sumOf { it.duration }), 13f, SUB).oneLine(), lp(MATCH, WRAP).apply { topMargin = dp(3) })
            }, lp(0, WRAP, 1f))
            if (priv && key != "f:") addView(iconButton(a, R.drawable.ic_plus, "Add videos") { a.push(PickScreen(a)) })
            addView(iconButton(a, if (Prefs.grid) R.drawable.ic_list else R.drawable.ic_grid, if (Prefs.grid) "Show as list" else "Show as grid") {
                Prefs.grid = !Prefs.grid
                refresh()
            })
            if (key != "f:") addView(iconButton(a, R.drawable.ic_more, "Menu") { a.groupMenu(Group(key, title, items), priv) })
        }, MATCH, dp(68))
    }

    override fun refresh() {
        items = sortVideos(a.groupVideos(key, priv), Prefs.sort(scope), Prefs.asc(scope))
        picked.retainAll(items.mapTo(HashSet()) { it.key })
        if (items.isEmpty() && key != "f:" && a.isTop(this)) { ui.post { a.closeIfTop(this) }; return }
        head()
        bar.removeAllViews()
        bar.addView(row(a).apply {
            setPadding(dp(16), dp(8), dp(16), dp(6))
            val next = nextUp(items)
            if (next != null) addView(pill(a, (if (next.started) "Continue " else "Next: ") + next.title, R.drawable.ic_play) { a.play(items, items.indexOf(next)) }, lp(WRAP, dp(44)))
            else if (items.isNotEmpty()) addView(pill(a, "Play all", R.drawable.ic_play) { a.play(items, 0) }, lp(WRAP, dp(44)))
            else addView(text(a, "Nothing here yet.", 15f, SUB))
            addView(View(a), lp(0, 1, 1f))
            addView(sortButton(a, scope) { refresh() }, lp(WRAP, dp(44)))
        })
        val want: BaseAdapter = if (Prefs.grid) tiles else rows
        tiles.items = items
        rows.notifyDataSetChanged()
        val have = (lv.adapter as? android.widget.HeaderViewListAdapter)?.wrappedAdapter
        if (have !== want) lv.adapter = want
    }
}

/** One wide row: picture, name, size and what is left to watch. */
class VideoRow(private val a: MainActivity, pick: Boolean = false) : LinearLayout(a) {
    private val box = FrameLayout(a)
    private val img = ImageView(a).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val time = badge(a)
    private val seen = Bar(a, 0xFF6B7280.toInt(), Prefs.accent)
    private val name = text(a, "", 16f, INK, semi).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
    private val info = text(a, "", 13f, SUB).oneLine()
    private val state = text(a, "", 13f, SUB, semi).oneLine()
    private val work = Bar(a, 0xFFDDE3EC.toInt(), Prefs.accent)
    val more = iconButton(a, R.drawable.ic_more, "Video options", 0xFF6B7280.toInt(), 44, 20) {}
    private val check = icon(a, R.drawable.ic_check, Color.WHITE, 24)

    init {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(7), dp(6), dp(7))
        background = ripple(null, 0)
        box.rounded(14)
        box.addView(img, MATCH, MATCH)
        box.addView(time, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(7), dp(8)) })
        box.addView(seen, FrameLayout.LayoutParams(MATCH, dp(4), Gravity.BOTTOM))
        addView(box, lp(dp(136), dp(78)))
        addView(column(a).apply {
            addView(name)
            addView(info, lp(MATCH, WRAP).apply { topMargin = dp(5) })
            addView(state, lp(MATCH, WRAP).apply { topMargin = dp(5) })
            addView(work, lp(MATCH, dp(4)).apply { topMargin = dp(7) })
        }, lp(0, WRAP, 1f).apply { leftMargin = dp(14) })
        if (!pick) addView(more)
        check.setPadding(dp(4), dp(4), dp(4), dp(4))
        addView(check, lp(dp(24), dp(24)).apply { setMargins(dp(10), 0, dp(10), 0) })
    }

    fun bind(v: Video, on: Boolean, picking: Boolean) {
        Thumbs.into(img, v)
        time.text = fmtLong(v.duration)
        name.text = v.title
        name.setTextColor(if (v.done) SUB else INK)
        val job = Jobs.now?.takeIf { it.current?.key == v.key }
        info.text = if (job != null) job.verb + ", " + fmtSize(v.size) else fmtSize(v.size) + " · " + v.ext + if (v.fav) " · ♥" else ""
        state.visibility = if (job == null && !v.started && !v.done) View.GONE else View.VISIBLE
        state.text = if (job != null) "${(job.progress * 100).toInt()}%" else if (v.started) timeLeft(v) else "✓ Watched"
        state.setTextColor(if (job != null || v.started) Prefs.accent else SUB)
        work.visibility = if (job != null) View.VISIBLE else View.GONE
        work.value = job?.progress ?: 0f
        seen.visibility = if (v.started) View.VISIBLE else View.GONE
        seen.value = if (v.duration > 0) v.pos.toFloat() / v.duration else 0f
        more.visibility = if (picking) View.GONE else View.VISIBLE
        check.visibility = if (picking) View.VISIBLE else View.GONE
        check.background = if (on) round(Prefs.accent, 12) else GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setStroke(dp(2), 0xFF9CA3AF.toInt()) }
        check.setImageAlpha(if (on) 255 else 0)
        setBackgroundColor(if (on) (Prefs.accent and 0xFFFFFF) or 0x14000000 else Color.TRANSPARENT)
    }
}

// ---------------------------------------------------------------- search

class SearchScreen(a: MainActivity, private val priv: Boolean) : Screen(a) {
    override val secret get() = priv
    private var found: List<Video> = emptyList()
    private lateinit var box: EditText
    private lateinit var note: TextView
    private val rows = object : BaseAdapter() {
        override fun getCount() = found.size
        override fun getItem(p: Int): Any = found[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getView(p: Int, old: View?, parent: ViewGroup): View {
            val r = old as? VideoRow ?: VideoRow(a)
            val v = found[p]
            r.bind(v, false, false)
            r.setOnClickListener { keyboard(box, false); a.playInSeries(v) }
            r.more.setOnClickListener { keyboard(box, false); a.videoMenu(v) }
            return r
        }
    }

    override fun build(v: LinearLayout) {
        box = field(a, "Search videos")
        box.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable) = refresh()
            override fun beforeTextChanged(s: CharSequence, x: Int, y: Int, z: Int) = Unit
            override fun onTextChanged(s: CharSequence, x: Int, y: Int, z: Int) = Unit
        })
        v.addView(row(a).apply {
            setPadding(dp(6), dp(10), dp(16), dp(6))
            addView(iconButton(a, R.drawable.ic_back, "Back") { a.onBackPressed() })
            addView(box, lp(0, dp(50), 1f))
        })
        note = text(a, "", 14f, SUB).apply { setPadding(dp(20), dp(6), dp(20), dp(6)) }
        v.addView(note)
        v.addView(list(a).apply { adapter = rows }, lp(MATCH, 0, 1f))
        refresh()
    }

    override fun shown() = keyboard(box, true)

    override fun refresh() {
        val words = box.text.toString().lowercase().split(' ').filter { it.isNotEmpty() }
        found = if (words.isEmpty()) emptyList() else sortVideos(a.videos(priv).filter { v ->
            val n = v.name.lowercase() + " " + v.folder.substringAfterLast('/').lowercase()
            words.all { it in n }
        }, Sort.NAME, true)
        note.text = if (words.isEmpty()) "Type part of a video or folder name" else if (found.isEmpty()) "Nothing found" else countVideos(found.size)
        rows.notifyDataSetChanged()
    }
}

// ---------------------------------------------------------------- choosing videos to lock

class PickScreen(a: MainActivity) : Screen(a) {
    override val secret = true
    private val picked = LinkedHashSet<String>()
    private var lines: List<Any> = emptyList()       // a folder title (Group) or a Video
    private lateinit var go: TextView
    private val rows = object : BaseAdapter() {
        override fun getCount() = lines.size
        override fun getItem(p: Int): Any = lines[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(p: Int) = if (lines[p] is Video) 0 else 1
        override fun getView(p: Int, old: View?, parent: ViewGroup): View {
            val x = lines[p]
            if (x is Video) return (old as? VideoRow ?: VideoRow(a, true)).apply {
                bind(x, x.key in picked, true)
                setOnClickListener { if (!picked.add(x.key)) picked.remove(x.key); show() }
            }
            val g = x as Group
            return (old as? TextView ?: text(a, "", 15f, Prefs.accent, bold).apply { setPadding(dp(16), dp(16), dp(16), dp(8)) }).apply {
                text = "${g.title}  ·  ${if (g.videos.all { it.key in picked }) "clear" else "select all"}"
                setOnClickListener {
                    if (g.videos.all { it.key in picked }) g.videos.forEach { picked.remove(it.key) } else g.videos.forEach { picked.add(it.key) }
                    show()
                }
            }
        }
    }

    override fun build(v: LinearLayout) {
        v.addView(header("Add videos", 22f))
        v.addView(list(a).apply { adapter = rows }, lp(MATCH, 0, 1f))
        go = bigButton(a, "") {
            val sel = Library.videos.filter { it.key in picked }
            if (sel.isNotEmpty()) { a.closeIfTop(this); a.lock(sel) }
        }
        v.addView(go, lp(MATCH, dp(54)).apply { setMargins(dp(16), dp(8), dp(16), dp(12)) })
        refresh()
    }

    private fun show() {
        val sel = Library.videos.filter { it.key in picked }
        go.text = if (sel.isEmpty()) "Choose videos to lock" else "Lock ${countVideos(sel.size)}, ${fmtSize(sel.sumOf { it.size })}"
        go.alpha = if (sel.isEmpty()) 0.5f else 1f
        rows.notifyDataSetChanged()
    }

    override fun refresh() {
        lines = sortGroups(groupByFolder(Library.videos), Sort.NAME, true).flatMap { g -> listOf<Any>(g) + sortVideos(g.videos, Sort.NAME, true) }
        show()
    }
}

// ---------------------------------------------------------------- private: password

class UnlockScreen(a: MainActivity, private val opened: () -> Unit) : Screen(a) {
    override val secret = true
    private lateinit var pw: EditText
    private lateinit var note: TextView
    private var asked = false

    override fun build(v: LinearLayout) {
        v.addView(header("", 22f))
        val c = column(a).apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(32), dp(36), dp(32), dp(20)) }
        c.addView(FrameLayout(a).apply {
            background = round(INK, 24)
            addView(icon(a, R.drawable.ic_lock, Color.WHITE, 32), FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER))
        }, lp(dp(72), dp(72)))
        c.addView(text(a, "Enter password", 24f, INK, bold), lp(WRAP, WRAP).apply { topMargin = dp(22) })
        pw = field(a, "Password", secret = true)
        pw.setOnEditorActionListener { _, _, _ -> open(); true }
        c.addView(passwordBox(a, pw), lp(MATCH, dp(56)).apply { topMargin = dp(26) })
        note = text(a, "", 14f, RED, semi).apply { gravity = Gravity.CENTER; visibility = View.GONE }
        c.addView(note, lp(MATCH, WRAP).apply { topMargin = dp(10) })
        c.addView(bigButton(a, "Unlock") { open() }, lp(MATCH, dp(54)).apply { topMargin = dp(14) })
        if (Prefs.bio != null) c.addView(column(a).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(FrameLayout(a).apply {
                background = ripple(round(0xFFEEF3FC.toInt(), 38), 38)
                addView(icon(a, R.drawable.ic_finger, Prefs.accent, 38), FrameLayout.LayoutParams(dp(38), dp(38), Gravity.CENTER))
                contentDescription = "Use fingerprint"
                setOnClickListener { finger() }
            }, lp(dp(76), dp(76)))
            addView(text(a, "Use fingerprint", 14f, SUB, semi), lp(WRAP, WRAP).apply { topMargin = dp(12) })
        }, lp(WRAP, WRAP).apply { topMargin = dp(44) })
        c.addView(text(a, "Forgot password? Use recovery code", 14f, Prefs.accent, semi).apply {
            gravity = Gravity.CENTER
            setOnClickListener { code() }
        }, lp(MATCH, dp(48)).apply { topMargin = dp(36) })
        v.addView(ScrollView(a).apply { addView(c) }, lp(MATCH, 0, 1f))
    }

    override fun shown() {
        if (asked) return
        asked = true
        if (Prefs.bio != null) finger() else keyboard(pw, true)
    }

    private fun finger() = a.useFingerprint { ok -> if (ok) finish() else fail("Use your password this time") }

    private fun fail(s: String) {
        note.text = s
        note.visibility = View.VISIBLE
    }

    private fun open() {
        val p = pw.text.toString()
        if (p.isEmpty()) return
        fail("Checking…")
        note.setTextColor(SUB)
        bg({ Vault.openPassword(p) }) { r ->
            note.setTextColor(RED)
            when {
                r.isFailure -> fail(r.exceptionOrNull()?.message ?: "Could not open")
                r.getOrThrow() -> finish()
                else -> { fail("Wrong password"); pw.setText("") }
            }
        }
    }

    private fun code() = askText(a, "Recovery code", "", "Open") { s ->
        bg({ Vault.openCode(s) }) { r ->
            if (r.getOrDefault(false)) {
                keyboard(pw, false)
                a.closeIfTop(this, true)
                a.push(PasswordScreen(a, true, opened))
            } else fail("That code is not right")
        }
    }

    private fun finish() {
        if (!a.isTop(this)) { Vault.close(); return }     // the app was left meanwhile
        keyboard(pw, false)
        a.closeIfTop(this, true)
        opened()
    }
}

fun passwordBox(a: MainActivity, f: EditText): FrameLayout = FrameLayout(a).apply {
    f.setPadding(dp(20), 0, dp(56), 0)
    addView(f, MATCH, MATCH)
    var show = false
    addView(iconButton(a, R.drawable.ic_eye, "Show password", SUB, 44, 22) {
        show = !show
        val at = f.selectionEnd
        f.inputType = InputType.TYPE_CLASS_TEXT or if (show) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD
        f.typeface = regular
        f.setSelection(at)
    }, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END or Gravity.CENTER_VERTICAL).apply { rightMargin = dp(6) })
}

/** Sets the first password, or changes it. Any length is fine, even 1 character. */
class PasswordScreen(a: MainActivity, private val reset: Boolean, private val then: (() -> Unit)? = null) : Screen(a) {
    override val secret = true
    private lateinit var one: EditText

    override fun build(v: LinearLayout) {
        val first = !Vault.exists()
        v.addView(header(if (first) "Set a password" else "New password", 22f))
        val c = column(a).apply { setPadding(dp(24), dp(20), dp(24), dp(20)) }
        c.addView(text(a, if (first) "Your private videos open only with this password." else "This replaces your old password.", 15f, SUB).apply { setLineSpacing(dp(3).toFloat(), 1f) })
        one = field(a, "Password", secret = true)
        val two = field(a, "Type it again", secret = true)
        val note = text(a, "Any length works, even 1 character. A longer one is harder to guess.", 14f, SUB).apply { setLineSpacing(dp(3).toFloat(), 1f) }
        c.addView(passwordBox(a, one), lp(MATCH, dp(56)).apply { topMargin = dp(20) })
        c.addView(passwordBox(a, two), lp(MATCH, dp(56)).apply { topMargin = dp(12) })
        c.addView(note, lp(MATCH, WRAP).apply { topMargin = dp(12) })
        var busy = false
        c.addView(bigButton(a, "Save") {
            val p = one.text.toString()
            if (busy) return@bigButton
            if (p.isEmpty() || p != two.text.toString()) {
                note.setTextColor(RED)
                note.text = if (p.isEmpty()) "Type a password" else "The two passwords are different"
                return@bigButton
            }
            busy = true
            keyboard(one, false)
            bg({ if (first) Vault.create(p) else { Vault.changePassword(p); null } }) { r ->
                busy = false
                val e = r.exceptionOrNull()
                if (e != null) {
                    note.setTextColor(RED)
                    note.text = e.message
                    return@bg
                }
                if (!a.isTop(this)) { Vault.close(); return@bg }
                a.closeIfTop(this, true)
                val code = r.getOrNull()
                if (code != null) a.showCode(code) { then?.invoke(); a.offerFingerprint() }
                else { a.say("Password saved"); then?.invoke() }
            }
        }, lp(MATCH, dp(54)).apply { topMargin = dp(18) })
        v.addView(ScrollView(a).apply { addView(c) }, lp(MATCH, 0, 1f))
    }

    override fun shown() = keyboard(one, true)
}

// ---------------------------------------------------------------- settings

val LANGS = listOf("en" to "English", "hi" to "Hindi", "ar" to "Arabic", "ja" to "Japanese", "ko" to "Korean", "zh" to "Chinese", "es" to "Spanish", "fr" to "French", "de" to "German", "tr" to "Turkish")
fun langName(code: String?): String {
    if (code.isNullOrEmpty() || code == "und") return "Unknown language"
    return java.util.Locale.forLanguageTag(code).getDisplayLanguage(java.util.Locale.ENGLISH).ifEmpty { code }
}
val FITS = listOf("Fit", "Zoom", "Stretch", "16:9", "4:3")
fun fmtSpeed(s: Float) = (if (s % 1f == 0f) s.toInt().toString() else s.toString()) + "x"

class SettingsScreen(a: MainActivity) : Screen(a) {
    private lateinit var c: LinearLayout

    override fun build(v: LinearLayout) {
        v.addView(header("Settings"))
        c = column(a).apply { setPadding(dp(16), 0, dp(16), dp(32)) }
        v.addView(ScrollView(a).apply { addView(c); isVerticalScrollBarEnabled = false }, lp(MATCH, 0, 1f))
        refresh()
    }

    private fun head(s: String) = c.addView(text(a, s, 14f, Prefs.accent, bold).apply { setPadding(0, dp(24), 0, dp(4)) })

    private fun pick(s: String, options: List<String>, at: Int, set: (Int) -> Unit) {
        c.addView(text(a, s, 16f, INK, semi).apply { setPadding(0, dp(12), 0, dp(10)) })
        c.addView(LinearLayout(a).apply {
            background = round(SOFT, 14)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            options.forEachIndexed { i, o ->
                addView(text(a, o, 14f, if (i == at) Prefs.accent else SUB, semi).apply {
                    gravity = Gravity.CENTER
                    if (i == at) { background = round(Color.WHITE, 11); elevation = dp(1).toFloat() }
                    setOnClickListener { set(i); refresh() }
                }, lp(0, dp(40), 1f))
            }
        }, lp(MATCH, WRAP).apply { bottomMargin = dp(10) })
    }

    private fun line(s: String, value: String, dot: Boolean = false, run: () -> Unit) = c.addView(row(a).apply {
        background = ripple(null, 10)
        addView(text(a, s, 16f, INK, semi), lp(0, WRAP, 1f))
        if (dot) addView(View(a).apply { background = round(Prefs.accent, 10) }, lp(dp(20), dp(20)))
        addView(text(a, value, 14f, SUB))
        addView(gap(a, 8))
        addView(icon(a, R.drawable.ic_right, 0xFF6B7280.toInt(), 16))
        setOnClickListener { run() }
    }, lp(MATCH, dp(52)))

    private fun switch(s: String, sub: String, on: Boolean, set: (Boolean) -> Unit) = c.addView(row(a).apply {
        background = ripple(null, 10)
        addView(column(a).apply { addView(text(a, s, 16f, INK, semi)); addView(text(a, sub, 13f, SUB), lp(WRAP, WRAP).apply { topMargin = dp(4) }) }, lp(0, WRAP, 1f))
        addView(FrameLayout(a).apply {
            background = round(if (on) Prefs.accent else 0xFF9CA3AF.toInt(), 14)
            addView(View(a).apply { background = round(Color.WHITE, 11) }, FrameLayout.LayoutParams(dp(22), dp(22), (if (on) Gravity.END else Gravity.START) or Gravity.CENTER_VERTICAL).apply { setMargins(dp(3), 0, dp(3), 0) })
        }, lp(dp(46), dp(28)))
        contentDescription = "$s, ${if (on) "on" else "off"}"
        setOnClickListener { set(!on); refresh() }
    }, lp(MATCH, dp(62)))

    private fun <T> choose(title: String, options: List<Pair<T, String>>, now: T, set: (T) -> Unit) =
        sheet(a, title, options.map { (v, s) -> Choice(0, s, on = v == now) { set(v); refresh() } })

    override fun refresh() {
        c.removeAllViews()
        head("Home")
        pick("Show on folder", listOf("Total time", "Size", "Nothing"), Prefs.folderLabel) { Prefs.folderLabel = it }
        pick("Columns", listOf("2", "3", "4", "5"), Prefs.cols - 2) { Prefs.cols = it + 2 }
        line("Colors", "", true) { colors() }
        line("Hidden folders", Prefs.hidden.size.let { if (it == 0) "None" else "$it" }) { hidden() }
        head("Player")
        val sec = listOf(5, 10, 15, 30)
        pick("Double-tap skip", sec.map { "$it s" }, sec.indexOf(Prefs.skip)) { Prefs.skip = sec[it] }
        line("Player engine", if (Prefs.engine == 0) "VLC" else "Light") {
            choose("Player engine", listOf(0 to "VLC, plays almost everything", 1 to "Light, Google's player"), Prefs.engine) { Prefs.engine = it }
        }
        switch("Play next video", "Starts the next episode by itself", Prefs.autoNext) { Prefs.autoNext = it }
        switch("Resume", "Continues from where you stopped", Prefs.resume) { Prefs.resume = it }
        line("Hold for speed", fmtSpeed(Prefs.hold)) { choose("Speed while holding the screen", listOf(1.5f, 2f, 3f, 4f).map { it to fmtSpeed(it) }, Prefs.hold) { Prefs.hold = it } }
        line("Screen fit", FITS[Prefs.fit]) { choose("Screen fit", FITS.mapIndexed { i, s -> i to s }, Prefs.fit) { Prefs.fit = it } }
        head("Subtitles and audio")
        line("Subtitle language", langName(Prefs.subLang)) { choose("Subtitle language", LANGS, Prefs.subLang) { Prefs.subLang = it } }
        line("Subtitle style", "Size ${Prefs.subSize}") { choose("Subtitle size", (14..36 step 2).map { it to "$it" }, Prefs.subSize) { Prefs.subSize = it } }
        line("Audio language", langName(Prefs.audioLang)) { choose("Audio language", LANGS, Prefs.audioLang) { Prefs.audioLang = it } }
        head("App")
        line("Scan for new videos", "") {
            a.say("Scanning the phone…")
            bg({ Library.deepScan() }) { r -> Library.refresh { a.refreshAll(); Lengths.fix { a.refreshLists() }; a.say(r.fold({ if (it == 0) "No new videos" else "Found ${countVideos(it)}" }, { "Could not scan" })) } }
        }
        line("About EZ Player", "Version ${a.version}") { a.about() }
    }

    private fun colors() {
        val all = listOf(0xFF2563EB, 0xFF0F766E, 0xFFC2410C, 0xFF7C3AED, 0xFFBE185D, 0xFF15803D, 0xFF111827, 0xFFB45309).map { it.toInt() }
        val f = field(a, "#2563EB", "#%06X".format(Prefs.accent and 0xFFFFFF))
        val box = column(a)
        all.chunked(4).forEach { part ->
            box.addView(LinearLayout(a).apply {
                part.forEach { col ->
                    addView(FrameLayout(a).apply {
                        addView(View(a).apply { background = round(col, 20) }, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER))
                        contentDescription = "Color #%06X".format(col and 0xFFFFFF)
                        setOnClickListener { f.setText("#%06X".format(col and 0xFFFFFF)) }
                    }, lp(0, dp(52), 1f))
                }
            })
        }
        box.addView(f, lp(MATCH, dp(54)).apply { topMargin = dp(12) })
        ask(a, "App color", "Tap a color or type a color code.", "Use", extra = box) {
            val col = runCatching { Color.parseColor(f.text.toString().trim().let { if (it.startsWith("#")) it else "#$it" }) }.getOrNull()
            if (col == null) { a.say("That color code is not right"); false } else { Prefs.accent = col or 0xFF000000.toInt(); a.refreshAll(); true }
        }
    }

    private fun hidden() {
        val h = Prefs.hidden.sorted()
        if (h.isEmpty()) return a.say("Hold a folder on the home page to hide it")
        sheet(a, "Tap a folder to show it again", h.map { p ->
            Choice(R.drawable.ic_eye, p.substringAfterLast('/')) { Prefs.hidden = Prefs.hidden - p; a.refreshAll() }
        })
    }
}

class AccessScreen(a: MainActivity) : Screen(a) {
    override fun build(v: LinearLayout) {
        v.gravity = Gravity.CENTER
        v.setPadding(dp(32), 0, dp(32), 0)
        v.addView(icon(a, R.drawable.ic_play, Prefs.accent, 72))
        v.addView(text(a, "EZ Player", 28f, INK, bold), lp(WRAP, WRAP).apply { topMargin = dp(20) })
        v.addView(text(a, "To find, rename and lock your videos, the app needs access to your files.", 16f, SUB).apply { gravity = Gravity.CENTER; setLineSpacing(dp(4).toFloat(), 1f) }, lp(WRAP, WRAP).apply { topMargin = dp(12) })
        v.addView(bigButton(a, "Give access") {
            val own = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + a.packageName))
            runCatching { a.startActivity(own) }.onFailure { a.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        }, lp(MATCH, dp(54)).apply { topMargin = dp(28) })
    }
}

fun copy(a: MainActivity, s: String) =
    a.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("EZ Player", s))
