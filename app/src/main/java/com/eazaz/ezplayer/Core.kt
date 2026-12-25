package com.eazaz.ezplayer

import java.util.Locale

/** One video, either a normal file or a locked one inside the private vault. */
class Video(
    val key: String,          // file path, or "vault:<id>"
    val name: String,         // file name with extension
    val path: String,         // real path (for locked videos: where it came from)
    val size: Long,
    @Volatile var duration: Long,   // ms, 0 while the length is not known yet
    val date: Long,           // ms
    val mediaId: Long = -1,
    val vaultId: String? = null,
    val link: String? = null, // set when another app opened a video that is not in the library
) {
    var pos = 0L              // where the user stopped, ms
    var last = 0L             // when it was last watched, ms
    var done = false
    var fav = false

    val title: String get() = baseName(name)
    val ext: String get() = name.substringAfterLast('.', "").uppercase(Locale.ROOT)
    val folder: String get() = path.substringBeforeLast('/', "")
    val private: Boolean get() = vaultId != null
    val started: Boolean get() = !done && pos > 5000 && last > 0
}

/** A tile on the home page: a real folder, or a series grouped by name. */
class Group(val key: String, val title: String, val videos: List<Video>) {
    val time: Long get() = videos.sumOf { it.duration }
    val size: Long = videos.sumOf { it.size }
    val date: Long = videos.maxOfOrNull { it.date } ?: 0L
}

fun baseName(name: String): String {
    val i = name.lastIndexOf('.')
    return if (i > 0) name.substring(0, i) else name
}

/** Compares names the way people do: A_2 comes before A_10. */
object Natural : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val x = a[i]
            val y = b[j]
            if (x in '0'..'9' && y in '0'..'9') {
                var si = i
                while (i < a.length && a[i] in '0'..'9') i++
                var sj = j
                while (j < b.length && b[j] in '0'..'9') j++
                while (si < i - 1 && a[si] == '0') si++
                while (sj < j - 1 && b[sj] == '0') sj++
                val la = i - si
                val lb = j - sj
                if (la != lb) return la - lb
                while (si < i) {
                    if (a[si] != b[sj]) return a[si] - b[sj]
                    si++
                    sj++
                }
            } else {
                val cx = x.lowercaseChar()
                val cy = y.lowercaseChar()
                if (cx != cy) return cx.compareTo(cy)
                i++
                j++
            }
        }
        val r = (a.length - i) - (b.length - j)
        return if (r != 0) r else a.compareTo(b)
    }
}

/** Finds the series name inside a file name: "A_1" -> "A", "Show.S01E02.1080p" -> "Show". */
object Series {
    private val brackets = Regex("""\[[^\]]*]|\([^)]*\)|\{[^}]*\}""")
    private val spaces = Regex("""[\s._]+""")
    private val date = Regex("""\b(19|20)\d\d-\d\d-\d\d.*$""")
    private val whatsapp = Regex("""[\s-]*\bWA\d+$""", RegexOption.IGNORE_CASE)
    private val episode = Regex(
        """[\s-]*\b(s\d{1,2}[\s-]*e\d{1,4}|\d{1,2}x\d{2,3}|(season|episode|ep|e|part|pt|vol|chapter|ch)[\s-]*\d{1,4})\b.*$""",
        RegexOption.IGNORE_CASE,
    )
    private val quality = Regex(
        """[\s-]*\b(480p|540p|576p|720p|1080p|1440p|2160p|4k|uhd|x264|x265|h264|h265|hevc|web-?dl|web-?rip|blu-?ray|brrip|bdrip|hdrip|dvdrip|hdtv)\b.*$""",
        RegexOption.IGNORE_CASE,
    )
    private val tail = Regex("""^(.*?)([\s\-#]*)(\d+)$""")
    private val year = Regex("""(19|20)\d\d""")
    private val edge = charArrayOf(' ', '-', '#', '.', '_', ',', '+')

    /** Returns "" when the name is only numbers, such as "01.mp4". */
    fun of(fileName: String): String {
        val base = baseName(fileName)
        var t = brackets.replace(base, " ")
        if (t.isBlank()) t = base
        t = spaces.replace(t, " ").trim(*edge)
        t = cut(t, date)
        t = cut(t, whatsapp)
        val whole = t
        t = cut(t, episode)
        t = cut(t, quality)
        if (t != whole && t.all { it.isDigit() }) return t      // a series called "24"
        while (true) {
            val m = tail.find(t) ?: break
            val num = m.groupValues[3]
            val rest = m.groupValues[1].trim(*edge)
            if (rest.isEmpty()) return if (t.all { it.isDigit() || it in edge }) "" else t
            // "The Batman 2022" is a movie with its year, not episode 2022
            if (m.groupValues[2].isNotEmpty() && year.matches(num)) break
            t = rest
        }
        return t
    }

    private fun cut(s: String, r: Regex): String {
        val c = r.replace(s, "").trim(*edge)
        return c.ifEmpty { s }
    }
}

fun groupByFolder(videos: List<Video>): List<Group> =
    videos.groupBy { it.folder }.map { (path, list) -> Group("d:$path", path.substringAfterLast('/').ifEmpty { "Storage" }, list) }

/** [alias] holds the user's own renames and merges: group key -> new title. */
fun groupByName(videos: List<Video>, alias: Map<String, String>): List<Group> {
    val titles = HashMap<String, String>()
    val map = LinkedHashMap<String, MutableList<Video>>()
    for (v in videos) {
        val s = seriesTitle(v, alias)
        val k = s.lowercase(Locale.ROOT)
        titles.getOrPut(k) { s }
        map.getOrPut(k) { ArrayList() }.add(v)
    }
    return map.map { (k, list) -> Group("n:$k", titles[k]!!, list) }
}

fun rawSeries(v: Video): String =
    Series.of(v.name).ifEmpty { v.folder.substringAfterLast('/').ifEmpty { "Videos" } }

fun seriesTitle(v: Video, alias: Map<String, String>): String {
    val s = rawSeries(v)
    return alias[s.lowercase(Locale.ROOT)] ?: s
}

enum class Sort(val label: String) { NAME("Name"), DATE("Date"), SIZE("Size"), TIME("Length") }

fun sortVideos(l: List<Video>, by: Sort, asc: Boolean): List<Video> {
    val name = Comparator<Video> { a, b -> Natural.compare(a.name, b.name) }
    val c = when (by) {
        Sort.NAME -> name
        Sort.DATE -> compareBy<Video> { it.date }.then(name)
        Sort.SIZE -> compareBy<Video> { it.size }.then(name)
        Sort.TIME -> compareBy<Video> { it.duration }.then(name)
    }
    return l.sortedWith(if (asc) c else c.reversed())
}

fun sortGroups(l: List<Group>, by: Sort, asc: Boolean): List<Group> {
    val name = Comparator<Group> { a, b -> Natural.compare(a.title, b.title) }
    val c = when (by) {
        Sort.NAME -> name
        Sort.DATE -> compareBy<Group> { it.date }.then(name)
        Sort.SIZE -> compareBy<Group> { it.size }.then(name)
        Sort.TIME -> compareBy<Group> { it.time }.then(name)
    }
    return l.sortedWith(if (asc) c else c.reversed())
}

/** The video to continue: the newest half-watched one, or the one after the last finished. */
fun nextUp(list: List<Video>): Video? {
    val lastSeen = list.filter { it.last > 0 }.maxByOrNull { it.last } ?: return null
    if (lastSeen.started) return lastSeen
    if (!lastSeen.done) return null
    return list.getOrNull(list.indexOf(lastSeen) + 1)?.takeIf { !it.done }
}

fun fmtLong(ms: Long): String {          // 2 h 10 m
    val min = (ms + 30_000) / 60_000
    return when {
        ms <= 0 -> "…"
        min < 1 -> "${ms / 1000} s"
        min < 60 -> "$min m"
        min >= 1200 -> "${(min + 30) / 60} h"
        min % 60 == 0L -> "${min / 60} h"
        else -> "${min / 60} h ${min % 60} m"
    }
}

fun timeLeft(v: Video): String =
    if (v.duration > 0) fmtLong(maxOf(1000L, v.duration - v.pos)) + " left" else "Stopped at " + fmtClock(v.pos)

fun fmtClock(ms: Long): String {         // 25:31 or 1:24:32
    val s = maxOf(0, ms) / 1000
    val h = s / 3600
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, s / 60 % 60, s % 60)
    else String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
}

fun fmtSize(b: Long): String = when {
    b >= 1L shl 30 -> String.format(Locale.US, if (b >= 10L shl 30) "%.0f GB" else "%.1f GB", b / 1073741824.0)
    b >= 1L shl 20 -> "${b shr 20} MB"
    else -> "${maxOf(1, b shr 10)} KB"
}

fun countVideos(n: Int) = if (n == 1) "1 video" else "$n videos"
