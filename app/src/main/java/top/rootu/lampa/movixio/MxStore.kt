package top.rootu.lampa.movixio

import android.content.Context
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One range of a file still to fetch, from pos to end (inclusive); done when pos > end. */
class MxPart(pos: Long, end: Long) {
    @Volatile
    var pos: Long = pos

    @Volatile
    var end: Long = end

    @Volatile
    var busy = false
    val left: Long get() = if (pos > end) 0 else end - pos + 1
}

class MxSub(var label: String, var url: String, var local: String? = null)

/** A download: what the page sees (DlItem in src/dl/native.ts) plus what the engine needs to make it. */
class MxItem {
    var id = ""
    var key = ""
    var group = ""
    var kind = "episode"
    var quality = "opt"
    var title = ""
    var name: String? = null
    var season = 0
    var episode = 0
    var voice: String? = null
    var balanser: String? = null
    var hash: String? = null
    var state = Q.QUEUED
    var progress = 0.0
    var bytes = 0L
    var total = 0L
    @Volatile
    var speed = 0L
    var error: String? = null
    var added = 0L
    var doneAt = 0L
    var size = 0L
    var runtime = 0
    var overview: String? = null
    var airDate: String? = null
    var duration = 0.0
    var still: String? = null
    var subtitles = mutableListOf<MxSub>()

    var server = Mx.first // whose page asked for it: its /dl/, its links that start with /

    // the server job
    var src: String? = null
    var qualities: JSONObject? = null
    var call: String? = null
    var callHeaders: JSONObject? = null
    var headers: JSONObject? = null
    var audio = -1 // the audio stream to keep (its number among the audio streams); -1: the server picks
    var serverKey = ""
    var direct = false // "Исходное" of a torrent: the file itself, straight from TorrServer (no server job)
    var srcSize = 0L   // what the source file weighs, when the page knows it (a torrent's file): the space check
    var ext = "mp4"    // the file's extension here: a torrent's file keeps its own (mkv...)
    var job: String? = null
    var srvState: String? = null
    var srvProgress = 0.0
    var srvEta = -1
    var srvMode: String? = null
    var srvSize = 0L
    var srvError: String? = null
    var acked = false

    // the download
    var parts: MutableList<MxPart>? = null
    // taken while the server makes the file (see MxEngine.follow): the server attempt these bytes come from, the
    // file's start the server patches last (it is taken from the finished file), [head, live) on the phone, and the
    // end (exclusive) of a backlog in work as [parts] (0: none)
    var run: String? = null
    var head = 65536L
    @Volatile
    var live = 0L
    var liveTo = 0L

    // engine-only, not saved
    @Transient
    var nextPoll = 0L
    @Transient
    var failures = 0
    @Transient
    var retryAt = 0L
    @Transient
    var srvRun: String? = null
    @Transient
    var srvStream = false
    @Transient
    var srvAvail = 0L
    @Transient
    var srvHead = 65536L
    @Transient
    var srvExpected = 0L

    val pending: Boolean
        get() = state == Q.QUEUED || state == Q.SERVER || state == Q.DOWNLOADING || state == Q.WIFI || state == Q.SPACE

    fun fileName() = "$id.$ext"

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("key", key); put("group", group); put("kind", kind); put("quality", quality)
        put("title", title); putOpt("name", name); put("season", season); put("episode", episode)
        putOpt("voice", voice); putOpt("balanser", balanser); putOpt("hash", hash)
        put("state", state); put("progress", progress); put("bytes", bytes); put("total", total)
        putOpt("error", error); put("added", added); put("doneAt", doneAt); put("size", size)
        put("runtime", runtime); putOpt("overview", overview); putOpt("airDate", airDate); put("duration", duration)
        putOpt("still", still)
        put("subtitles", JSONArray().apply {
            subtitles.forEach { s -> put(JSONObject().put("label", s.label).put("url", s.url).putOpt("local", s.local)) }
        })
        put("srv", server)
        putOpt("src", src); putOpt("qualities", qualities); putOpt("call", call); putOpt("callHeaders", callHeaders)
        putOpt("headers", headers); if (audio >= 0) put("audio", audio); put("serverKey", serverKey); putOpt("job", job); putOpt("srvState", srvState)
        put("srvProgress", srvProgress); put("srvSize", srvSize); putOpt("srvError", srvError); put("acked", acked)
        parts?.let { list ->
            put("parts", JSONArray().apply { list.forEach { p -> put(JSONArray().put(p.pos).put(p.end)) } })
        }
        putOpt("run", run); put("head", head); put("live", live); put("liveTo", liveTo)
        if (direct) put("direct", true)
        if (srcSize > 0) put("srcSize", srcSize)
        put("ext", ext)
    }

    /** The page's DlItem. */
    fun toPage(): JSONObject = JSONObject().apply {
        put("id", id); put("key", key); put("group", group); put("kind", kind); put("quality", quality)
        put("title", title); putOpt("name", name)
        if (season > 0) put("season", season)
        if (episode > 0) put("episode", episode)
        putOpt("voice", voice); putOpt("hash", hash)
        put("state", state); put("progress", progress); put("bytes", bytes); put("total", total); put("speed", speed)
        put("stream", true) // progress is the whole file's, taken while the server makes it (no server share first)
        if (direct) put("direct", true)
        putOpt("error", error); put("added", added)
        if (doneAt > 0) put("doneAt", doneAt)
        if (size > 0) put("size", size)
        if (state == Q.DONE) put("file", "/__mx/file/${fileName()}")
        putOpt("still", MxStore.imageFor(still))
        if (runtime > 0) put("runtime", runtime)
        putOpt("overview", overview); putOpt("airDate", airDate)
        if (duration > 0) put("duration", duration)
        put("server", serverJson())
        put("subtitles", JSONArray().apply {
            subtitles.forEach { s ->
                put(JSONObject().put("label", s.label).put("url", s.local?.let { "/__mx/sub/$it" } ?: s.url))
            }
        })
    }

    fun serverJson(): Any = if (srvState == null) JSONObject.NULL else JSONObject().apply {
        put("state", srvState)
        put("progress", srvProgress)
        put("eta", if (srvEta >= 0) srvEta else JSONObject.NULL)
        put("mode", srvMode ?: JSONObject.NULL)
    }

    /** The few fields that change while it works (the page's 'progress' event). */
    fun toProgress(): JSONObject = JSONObject().apply {
        put("id", id); put("state", state); put("progress", progress); put("bytes", bytes); put("total", total)
        put("speed", speed); put("server", serverJson())
        putOpt("error", error)
    }

    companion object {
        fun fromJson(o: JSONObject): MxItem = MxItem().apply {
            id = o.optString("id"); key = o.optString("key"); group = o.optString("group")
            kind = o.optString("kind", "episode"); quality = o.optString("quality", "opt")
            title = o.optString("title"); name = o.optStr("name"); season = o.optInt("season")
            episode = o.optInt("episode"); voice = o.optStr("voice"); balanser = o.optStr("balanser")
            hash = o.optStr("hash"); state = o.optString("state", Q.QUEUED); progress = o.optDouble("progress", 0.0)
            bytes = o.optLong("bytes"); total = o.optLong("total"); error = o.optStr("error")
            added = o.optLong("added"); doneAt = o.optLong("doneAt"); size = o.optLong("size")
            runtime = o.optInt("runtime"); overview = o.optStr("overview"); airDate = o.optStr("airDate")
            duration = o.optDouble("duration", 0.0).let { if (it.isNaN()) 0.0 else it }
            still = o.optStr("still")
            o.optJSONArray("subtitles")?.let { a ->
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { s ->
                    val url = s.optString("url")
                    if (url.isNotEmpty()) subtitles.add(MxSub(s.optString("label"), url, s.optStr("local")))
                }
            }
            server = o.optStr("srv") ?: Mx.first
            src = o.optStr("src"); qualities = o.optJSONObject("qualities"); call = o.optStr("call")
            callHeaders = o.optJSONObject("callHeaders"); headers = o.optJSONObject("headers")
            audio = o.optInt("audio", -1)
            serverKey = o.optString("serverKey"); job = o.optStr("job"); srvState = o.optStr("srvState")
            srvProgress = o.optDouble("srvProgress", 0.0); srvSize = o.optLong("srvSize")
            srvError = o.optStr("srvError"); acked = o.optBoolean("acked")
            o.optJSONArray("parts")?.let { a ->
                val list = mutableListOf<MxPart>()
                for (i in 0 until a.length()) a.optJSONArray(i)?.let { p -> list.add(MxPart(p.optLong(0), p.optLong(1))) }
                parts = list
            }
            run = o.optStr("run"); head = o.optLong("head", 65536L).takeIf { it > 0 } ?: 65536L
            live = o.optLong("live"); liveTo = o.optLong("liveTo")
            direct = o.optBoolean("direct"); srcSize = o.optLong("srcSize")
            ext = o.optString("ext", "mp4").takeIf { e -> EXT.matches(e) } ?: "mp4"
        }

        private val EXT = Regex("^[a-z0-9]{2,5}$")
    }
}

object Q {
    const val QUEUED = "queued"
    const val SERVER = "server"
    const val DOWNLOADING = "downloading"
    const val PAUSED = "paused"
    const val DONE = "done"
    const val ERROR = "error"
    const val WIFI = "wifi"
    const val SPACE = "space"
}

fun JSONObject.optStr(name: String): String? =
    if (has(name) && !isNull(name)) optString(name).takeIf { it.isNotEmpty() } else null

/**
 * The downloads, their series/films (groups) and the settings, in one JSON file in the app's private folder.
 * Every access goes through [tx]: the page's bridge, the engine and the service run on different threads.
 */
object MxStore {
    private lateinit var app: Context
    private var loaded = false

    val items = mutableListOf<MxItem>()             // in the order they were asked for
    val groups = LinkedHashMap<String, JSONObject>() // DlGroup of the page, as it gave it
    val images = HashMap<String, String>()          // remote link -> file in img/
    var quality = ""                                 // '' = ask every time, else src|max|opt|min
    var wifiOnly = true
    lateinit var root: File                          // the media: files/, img/, sub/

    private val main = Handler(Looper.getMainLooper())
    private var saveQueued = false
    private val dbFile: File get() = File(app.filesDir, "movixio/db.json")

    fun init(ctx: Context) {
        synchronized(this) {
            if (loaded) return
            app = ctx.applicationContext
            load()
            loaded = true
        }
    }

    fun <T> tx(block: MxStore.() -> T): T = synchronized(this) { block() }

    val files: File get() = File(root, "files").apply { mkdirs() }
    val img: File get() = File(root, "img").apply { mkdirs() }
    val sub: File get() = File(root, "sub").apply { mkdirs() }

    private fun pickRoot(saved: String?): File {
        saved?.let { p -> File(p).takeIf { it.isDirectory && it.canWrite() }?.let { return it } }
        val ext = try {
            app.getExternalFilesDir(null)?.takeIf {
                Environment.getExternalStorageState(it) == Environment.MEDIA_MOUNTED
            }
        } catch (_: Exception) {
            null
        }
        return File(ext ?: app.filesDir, "movixio").apply { mkdirs() }
    }

    private fun load() {
        var savedRoot: String? = null
        try {
            if (dbFile.exists()) {
                val o = JSONObject(dbFile.readText())
                savedRoot = o.optStr("root")
                quality = o.optString("quality", "")
                wifiOnly = o.optBoolean("wifiOnly", true)
                o.optJSONArray("items")?.let { a ->
                    for (i in 0 until a.length()) a.optJSONObject(i)?.let { items.add(MxItem.fromJson(it)) }
                }
                o.optJSONObject("groups")?.let { g -> g.keys().forEach { k -> g.optJSONObject(k)?.let { groups[k] = it } } }
                o.optJSONObject("images")?.let { m -> m.keys().forEach { k -> images[k] = m.optString(k) } }
            }
        } catch (e: Exception) {
            Log.e(Mx.TAG, "db load", e)
            // a broken file must not take the downloads with it: keep it aside for a look
            try { dbFile.renameTo(File(dbFile.parentFile, "db.broken.json")) } catch (_: Exception) { }
        }
        root = pickRoot(savedRoot)
        // what was in work when the app died goes on from where it was
        items.forEach { if (it.state == Q.DOWNLOADING) it.state = Q.QUEUED; it.speed = 0 }
    }

    private fun write() {
        val o = JSONObject()
        synchronized(this) {
            o.put("v", 1)
            o.put("root", root.path)
            o.put("quality", quality)
            o.put("wifiOnly", wifiOnly)
            o.put("items", JSONArray().apply { items.forEach { put(it.toJson()) } })
            o.put("groups", JSONObject().apply { groups.forEach { (k, v) -> put(k, v) } })
            o.put("images", JSONObject().apply { images.forEach { (k, v) -> put(k, v) } })
        }
        try {
            val f = dbFile
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "db.json.tmp")
            tmp.writeText(o.toString())
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
        } catch (e: Exception) {
            Log.e(Mx.TAG, "db save", e)
        }
    }

    /** Saves now, or within two seconds for the many small changes of a running download. */
    fun save(now: Boolean = true) {
        if (now) {
            synchronized(this) { saveQueued = false }
            write()
            return
        }
        synchronized(this) {
            if (saveQueued) return
            saveQueued = true
        }
        main.postDelayed({
            val go = synchronized(this) { saveQueued.also { saveQueued = false } }
            if (go) Thread { write() }.start()
        }, 2000)
    }

    fun item(id: String): MxItem? = tx { items.firstOrNull { it.id == id } }

    fun fileOf(it: MxItem) = File(files, it.fileName())
    fun partOf(it: MxItem) = File(files, it.id + ".part")

    /** A local /__mx/img/ path for a cached picture, else the link itself (the page shows it online). */
    fun imageFor(url: String?): String? {
        if (url.isNullOrEmpty()) return null
        return images[url]?.let { "/__mx/img/$it" } ?: url
    }

    fun storage(): JSONObject {
        var free = 0L
        var total = 0L
        try {
            val st = StatFs(root.path)
            free = st.availableBytes
            total = st.totalBytes
        } catch (_: Exception) {
        }
        val used = tx { items.sumOf { if (it.state == Q.DONE) it.size else it.bytes } }
        return JSONObject().put("free", free).put("total", total).put("used", used)
    }

    fun freeSpace(): Long = try { StatFs(root.path).availableBytes } catch (_: Exception) { Long.MAX_VALUE }

    /** The page's DlGroup with the pictures it has here. */
    private fun groupPage(g: JSONObject): JSONObject {
        val o = JSONObject(g.toString())
        for (k in arrayOf("poster", "backdrop", "logo")) o.optStr(k)?.let { o.put(k, imageFor(it)) }
        o.optJSONObject("seasons")?.let { s ->
            s.keys().forEach { n -> s.optJSONObject(n)?.let { one -> one.optStr("poster")?.let { one.put("poster", imageFor(it)) } } }
        }
        return o
    }

    /** dlList: everything the page shows. */
    fun pageState(): JSONObject {
        val out = JSONObject()
        tx {
            out.put("items", JSONArray().apply { items.forEach { put(it.toPage()) } })
            out.put("groups", JSONObject().apply { groups.forEach { (k, v) -> put(k, groupPage(v)) } })
            out.put("settings", JSONObject().put("quality", quality).put("wifiOnly", wifiOnly))
        }
        out.put("storage", storage())
        out.put("online", MxNet.online)
        return out
    }

    /** Every remote picture the downloads still show (the rest can go). */
    fun usedImages(): Set<String> = tx {
        val set = HashSet<String>()
        items.forEach { it.still?.let(set::add) }
        groups.values.forEach { g ->
            for (k in arrayOf("poster", "backdrop", "logo")) g.optStr(k)?.let(set::add)
            g.optJSONObject("seasons")?.let { s ->
                s.keys().forEach { n -> s.optJSONObject(n)?.optStr("poster")?.let(set::add) }
            }
        }
        set
    }
}
