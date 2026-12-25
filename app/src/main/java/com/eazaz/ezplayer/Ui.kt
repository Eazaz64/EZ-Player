package com.eazaz.ezplayer

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
const val INK = 0xFF111827.toInt()
const val SUB = 0xFF4B5563.toInt()
const val SOFT = 0xFFF1F4F8.toInt()
const val RED = 0xFFC62828.toInt()

private val density by lazy { app.resources.displayMetrics.density }
fun dp(v: Int) = (v * density + 0.5f).toInt()
fun dp(v: Float) = v * density

val regular: Typeface by lazy { Typeface.create("sans-serif", Typeface.NORMAL) }
val semi: Typeface by lazy { Typeface.create(Typeface.create("sans-serif", Typeface.NORMAL), 600, false) }
val bold: Typeface by lazy { Typeface.create(Typeface.create("sans-serif", Typeface.NORMAL), 700, false) }

fun round(color: Int, r: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }

fun ripple(shape: Drawable?, r: Int, dark: Boolean = false): Drawable =
    RippleDrawable(ColorStateList.valueOf(if (dark) 0x33FFFFFF else 0x1F111827), shape, round(Color.WHITE, r))

fun text(c: Context, s: CharSequence, sp: Float, color: Int = INK, face: Typeface = regular) = TextView(c).apply {
    text = s
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
    setTextColor(color)
    typeface = face
    includeFontPadding = false
}

fun TextView.oneLine(middle: Boolean = false) = apply {
    isSingleLine = true
    ellipsize = if (middle) TextUtils.TruncateAt.MIDDLE else TextUtils.TruncateAt.END
}

fun icon(c: Context, res: Int, color: Int = INK, size: Int = 24) = ImageView(c).apply {
    setImageResource(res)
    imageTintList = ColorStateList.valueOf(color)
    layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
}

fun iconButton(c: Context, res: Int, label: String, color: Int = INK, box: Int = 44, size: Int = 24, click: (View) -> Unit) = ImageView(c).apply {
    setImageResource(res)
    imageTintList = ColorStateList.valueOf(color)
    contentDescription = label
    val p = dp(box - size) / 2
    setPadding(p, p, p, p)
    background = ripple(null, box / 2, color == Color.WHITE)
    layoutParams = LinearLayout.LayoutParams(dp(box), dp(box))
    setOnClickListener(click)
}

fun row(c: Context) = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL }
fun column(c: Context) = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
fun gap(c: Context, w: Int = 0, h: Int = 0) = View(c).apply { layoutParams = LinearLayout.LayoutParams(dp(w), dp(h)) }
fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)

fun View.rounded(r: Int) {
    clipToOutline = true
    outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(r).toFloat())
    }
}

/** A picture box with a fixed shape: height = width * ratio. */
class Box(c: Context, private val ratio: Float) : FrameLayout(c) {
    override fun onMeasure(w: Int, h: Int) =
        super.onMeasure(w, MeasureSpec.makeMeasureSpec((MeasureSpec.getSize(w) * ratio).toInt(), MeasureSpec.EXACTLY))
}

class Bar(c: Context, private val back: Int, private val front: Int) : View(c) {
    var value = 0f
        set(v) {
            field = v.coerceIn(0f, 1f)
            invalidate()
        }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(g: Canvas) {
        val r = height / 2f
        p.color = back
        g.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, p)
        if (value <= 0f) return
        p.color = front
        g.drawRoundRect(0f, 0f, width * value, height.toFloat(), r, r, p)
    }
}

class Choice(val icon: Int, val label: String, val red: Boolean = false, val on: Boolean = false, val run: () -> Unit)

private fun window(a: MainActivity, view: View, bottom: Boolean): Dialog {
    val d = Dialog(a)
    d.requestWindowFeature(Window.FEATURE_NO_TITLE)
    d.setContentView(view)
    d.window!!.apply {
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val land = a.resources.configuration.screenWidthDp >= 560
        setLayout(if (land) dp(420) else if (bottom) MATCH else a.resources.displayMetrics.widthPixels - dp(40), WRAP)
        setGravity(if (bottom) Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL else Gravity.CENTER)
        setDimAmount(0.4f)
        addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        if (a.secret) addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (bottom) setWindowAnimations(R.style.Sheet)
    }
    a.track(d)
    return d
}

/** A list of actions that slides up from the bottom. */
fun sheet(a: MainActivity, title: String?, items: List<Choice>) {
    val box = column(a)
    box.background = GradientDrawable().apply {
        setColor(Color.WHITE)
        val r = dp(26).toFloat()
        cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
    }
    box.setPadding(dp(8), dp(18), dp(8), dp(18))
    lateinit var d: Dialog
    if (title != null) box.addView(text(a, title, 17f, INK, bold).oneLine(true).apply { setPadding(dp(16), 0, dp(16), dp(10)) })
    for (i in items) {
        val col = if (i.red) RED else if (i.on) Prefs.accent else INK
        box.addView(row(a).apply {
            background = ripple(null, 14)
            setPadding(dp(16), 0, dp(16), 0)
            if (i.icon != 0) {
                addView(icon(a, i.icon, col, 22))
                addView(gap(a, 16))
            }
            addView(text(a, i.label, 16f, col, semi), lp(0, WRAP, 1f))
            if (i.on) addView(icon(a, R.drawable.ic_check, col, 20))
            setOnClickListener { d.dismiss(); i.run() }
        }, lp(MATCH, dp(52)))
    }
    val scroll = ScrollView(a).apply { addView(box); isVerticalScrollBarEnabled = false }
    d = window(a, scroll, true)
    d.setCanceledOnTouchOutside(true)
    d.show()
}

fun ask(a: MainActivity, title: String, message: String?, ok: String, red: Boolean = false, extra: View? = null, cancel: String? = "Cancel", onOk: () -> Boolean): Dialog {
    val box = column(a)
    box.background = round(Color.WHITE, 26)
    box.setPadding(dp(24), dp(24), dp(16), dp(14))
    box.addView(text(a, title, 19f, INK, bold).apply { setPadding(0, 0, dp(8), 0) })
    if (message != null) box.addView(text(a, message, 15f, SUB).apply { setPadding(0, dp(10), dp(8), 0); setLineSpacing(dp(3).toFloat(), 1f) })
    if (extra != null) box.addView(extra, lp(MATCH, WRAP).apply { topMargin = dp(16); rightMargin = dp(8) })
    lateinit var d: Dialog
    box.addView(row(a).apply {
        gravity = Gravity.END
        fun b(s: String, col: Int, f: () -> Unit) = addView(text(a, s, 15f, col, bold).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            background = ripple(null, 22)
            setOnClickListener { f() }
        }, lp(WRAP, dp(44)))
        if (cancel != null) b(cancel, SUB) { d.dismiss() }
        b(ok, if (red) RED else Prefs.accent) { if (onOk()) d.dismiss() }
    }, lp(MATCH, WRAP).apply { topMargin = dp(14) })
    d = window(a, box, false)
    if (cancel == null) d.setCancelable(false)
    d.show()
    return d
}

fun field(c: Context, hint: String, value: String = "", secret: Boolean = false) = EditText(c).apply {
    this.hint = hint
    setText(value)
    setSelection(value.length)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
    setTextColor(INK)
    setHintTextColor(0xFF6B7280.toInt())
    isSingleLine = true
    imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    if (secret) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    typeface = regular
    setPadding(dp(18), 0, dp(18), 0)
    minHeight = dp(54)
    background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(18).toFloat(); setStroke(dp(2), Prefs.accent) }
}

fun askText(a: MainActivity, title: String, value: String, ok: String, run: (String) -> Unit) {
    val f = field(a, title, value)
    val d = ask(a, title, null, ok, extra = f) {
        val s = f.text.toString().trim()
        if (s.isNotEmpty()) run(s)
        s.isNotEmpty()
    }
    d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    f.requestFocus()
}

fun keyboard(v: View, show: Boolean) {
    val m = v.context.getSystemService(InputMethodManager::class.java)
    if (show) { v.requestFocus(); v.postDelayed({ m.showSoftInput(v, 0) }, 150) } else m.hideSoftInputFromWindow(v.windowToken, 0)
}

fun pill(c: Context, s: String, res: Int, click: () -> Unit) = row(c).apply {
    background = ripple(round(INK, 22), 22, true)
    setPadding(dp(14), 0, dp(18), 0)
    addView(icon(c, res, Color.WHITE, 16))
    addView(gap(c, 8))
    addView(text(c, s, 14f, Color.WHITE, semi).oneLine().apply { maxWidth = dp(200) })
    setOnClickListener { click() }
}

fun bigButton(c: Context, s: String, click: () -> Unit) = text(c, s, 16f, Color.WHITE, semi).apply {
    gravity = Gravity.CENTER
    background = ripple(round(INK, 18), 18, true)
    setOnClickListener { click() }
}

/** The dark label on a picture, such as "44 min". */
fun badge(c: Context) = text(c, "", 12f, Color.WHITE, semi).apply {
    background = round(0xFF1F2937.toInt(), 10)
    setPadding(dp(7), dp(3), dp(7), dp(3))
}

fun sortButton(a: MainActivity, scope: String, changed: () -> Unit): View = row(a).apply {
    addView(icon(a, R.drawable.ic_sort, SUB, 17))
    addView(gap(a, 6))
    val by = Prefs.sort(scope)
    val asc = Prefs.asc(scope)
    addView(text(a, if (by == Sort.NAME) (if (asc) "A→Z" else "Z→A") else by.label + (if (asc) " ↑" else " ↓"), 13f, SUB, semi))
    setPadding(dp(8), 0, 0, 0)
    contentDescription = "Sort"
    setOnClickListener { sortSheet(a, scope, changed) }
}

fun sortSheet(a: MainActivity, scope: String, changed: () -> Unit) {
    val by = Prefs.sort(scope)
    val asc = Prefs.asc(scope)
    sheet(a, "Sort by", Sort.entries.map { s ->
        Choice(0, s.label, on = s == by) { Prefs.setSort(scope, s, asc); changed() }
    } + listOf(
        Choice(0, if (by == Sort.NAME) "A to Z" else "Smallest or oldest first", on = asc) { Prefs.setSort(scope, by, true); changed() },
        Choice(0, if (by == Sort.NAME) "Z to A" else "Largest or newest first", on = !asc) { Prefs.setSort(scope, by, false); changed() },
    ))
}

/** Continue watching: wide cards that swipe sideways. */
fun continueRow(a: MainActivity, list: List<Video>, open: (Video) -> Unit): View {
    val r = row(a)
    r.setPadding(dp(16), 0, dp(6), 0)
    for (v in list) {
        val card = FrameLayout(a)
        card.rounded(18)
        val img = ImageView(a).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        Thumbs.into(img, v)
        card.addView(img, MATCH, MATCH)
        card.addView(View(a).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xE0111827.toInt(), 0x99111827.toInt(), 0x00111827))
        }, FrameLayout.LayoutParams(MATCH, dp(84), Gravity.BOTTOM))
        val info = column(a)
        info.addView(row(a).apply {
            addView(text(a, v.title, 16f, Color.WHITE, bold).oneLine(), lp(0, WRAP, 1f))
            addView(gap(a, 8))
            addView(text(a, fmtLong(v.duration - v.pos) + " left", 12f, Color.WHITE, semi))
        })
        info.addView(Bar(a, 0x66FFFFFF, Color.WHITE).apply { value = if (v.duration > 0) v.pos.toFloat() / v.duration else 0f }, lp(MATCH, dp(3)).apply { topMargin = dp(8) })
        card.addView(info, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM).apply { setMargins(dp(14), 0, dp(14), dp(12)) })
        card.foreground = ripple(null, 18, true)
        card.setOnClickListener { open(v) }
        card.setOnLongClickListener { a.videoMenu(v); true }
        r.addView(card, lp(dp(228), dp(128)).apply { rightMargin = dp(10) })
    }
    return HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(r) }
}
