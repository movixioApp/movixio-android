package top.rootu.lampa.movixio

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import top.rootu.lampa.BuildConfig
import top.rootu.lampa.net.HttpHelper
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/**
 * The download engine. One loop, woken by the page, the network and a timer:
 *
 *  1. the next [WINDOW] downloads get a job on the server (POST /dl/api/jobs), which turns the source (HLS, MKV,
 *     4K HEVC...) into one MP4 of the chosen size; their progress is polled. Only a few are asked for ahead, so a
 *     whole season does not fill the server's disk at once;
 *  2. the first one the server is making (or has ready) is downloaded WHILE the server makes it: the server writes
 *     the MP4 with its index at the end, so what it has written does not change (but the first `head` bytes, which
 *     come last). What is written already goes by [CONNECTIONS] ranges at a time over separate connections (one
 *     TCP stream rarely fills a phone's link; a range that finishes early takes half of the biggest one left);
 *     the rest follows the server on one connection as it is written (/dl/live). A second download runs only while
 *     every running one just follows the server. The ranges and the position are saved: a download goes on after a
 *     network loss, a reboot or the app being killed, from where it stopped;
 *  3. the pictures and subtitles of the downloads are kept here too, for the offline screens.
 *
 * "Исходное" of a torrent skips the server: the file itself comes straight from TorrServer by the same ranges (an
 * MKV as it is, every voice and subtitle), and the app's own engine plays it.
 */
@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
object MxEngine {
    private const val WINDOW = 3                    // server jobs asked for ahead of the downloads
    private const val CONNECTIONS = 4
    private const val CHUNK = 256 * 1024
    private const val MIN_SPLIT = 4L shl 20         // a range is split only when both halves get this much
    private const val RESERVE = 200L shl 20         // free space kept on the phone
    private const val READY_POLL_MS = 10 * 60_000L  // a ready job is asked about now and then: it stays on the server
    private const val MAX_ACTIVE = 2                // downloads at once (a second while the first follows the server)
    private const val BACKLOG = 8L shl 20           // written on the server and not here: this much goes by ranges
    private val QUALITIES = setOf("src", "max", "opt", "min")
    private val VIDEO_EXT = setOf("mkv", "mp4", "m4v", "avi", "ts", "m2ts", "mts", "webm", "mov", "wmv", "mpg", "mpeg", "vob")

    /** The extension of a torrent's file, from its stream link (/stream/<name>?link=...): it goes to the phone as it is. */
    private fun videoExt(link: String?): String {
        val name = link.orEmpty().substringBefore('?').substringBefore('#').substringAfterLast('/')
        val ext = name.substringAfterLast('.', "").lowercase()
        return if (ext in VIDEO_EXT) ext else "mkv"
    }

    enum class Status { IDLE, WORKING, WAIT_NET, WAIT_WIFI, WAIT_SPACE }

    interface Listener {
        /** [seen]: the [kicks] count when the step that found [status] began. */
        fun onStatus(status: Status, seen: Long)
        fun onDone(item: MxItem)
    }

    @Volatile
    var listener: Listener? = null

    @Volatile
    var status = Status.IDLE
        private set

    private lateinit var app: Context
    private lateinit var client: String
    private val json: MediaType? = MediaType.parse("application/json; charset=utf-8")

    internal val api: OkHttpClient by lazy {
        HttpHelper.getOkHttpClient(30_000).newBuilder()
            .callTimeout(30, TimeUnit.SECONDS)
            .addInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("User-Agent", ua).build()) }
            .build()
    }

    // HTTP/1.1: every range on a connection of its own (HTTP/2 would put them all on one TCP stream)
    private val files: OkHttpClient by lazy {
        api.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .callTimeout(0, TimeUnit.SECONDS)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    private val ua: String get() = "MovixioBot/${BuildConfig.VERSION_NAME} (Android ${Build.VERSION.RELEASE})"

    private var scope: CoroutineScope? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)

    private val actives = ConcurrentHashMap<String, Job>()                 // item id -> its download
    private val calls = ConcurrentHashMap<String, MutableSet<Call>>()       // item id -> its requests in flight
    private val following: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap()) // ids on /dl/live

    private var offlineSince = 0L
    private var lastCleanup = 0L
    private var lastAssets = 0L
    private val assetRetry = HashMap<String, Long>()  // link -> not before

    fun init(ctx: Context) {
        app = ctx.applicationContext
        client = Mx.clientId(app)
        MxStore.init(app)
    }

    fun running() = scope != null

    fun start(ctx: Context) {
        init(ctx)
        synchronized(this) {
            if (scope != null) return
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { s -> s.launch { loop() } }
        }
        kick()
    }

    fun stop() {
        synchronized(this) {
            scope?.cancel()
            scope = null
        }
        stopActive()
        MxStore.tx { items.forEach { it.speed = 0 } }
        MxStore.save()
    }

    private val kickCount = AtomicLong()

    /** Changes so far (a command, a new download, a finished one): a step begun at an older count did not see them. */
    fun kicks(): Long = kickCount.get()

    fun kick() {
        kickCount.incrementAndGet()
        wake.trySend(Unit)
    }

    /** How long the service may wait without the network before it gives the work to the system. */
    fun offlineFor(): Long = if (offlineSince == 0L) 0 else System.currentTimeMillis() - offlineSince

    // ------------------------------------------------------------------------------------------------ the loop

    private suspend fun loop() {
        while (coroutineContext.isActive) {
            val seen = kickCount.get()
            val st = try {
                step()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(Mx.TAG, "step", e)
                Status.WORKING
            }
            status = st
            listener?.onStatus(st, seen)
            withTimeoutOrNull(if (st == Status.WORKING) 1500L else 5000L) { wake.receive() }
        }
    }

    private suspend fun step(): Status {
        MxNet.refresh()
        val now = System.currentTimeMillis()
        if (now - lastCleanup > 60_000) {
            lastCleanup = now
            cleanup()
        }
        val pending = MxStore.tx { items.filter { it.pending } }
        if (MxNet.online) {
            offlineSince = 0
            if (now - lastAssets > 20_000 || pending.isEmpty()) assets()
        } else if (offlineSince == 0L) {
            offlineSince = now
        }
        if (pending.isEmpty()) return Status.IDLE
        if (!MxNet.online) {
            MxStore.tx { pending.forEach { it.speed = 0 } }
            return Status.WAIT_NET
        }
        val wifiBlocked = MxStore.wifiOnly && MxNet.metered
        if (wifiBlocked && actives.isNotEmpty()) stopActive()

        // 1. the server side, for the first few (a download polls its own job)
        var window = 0
        for (it in pending) {
            if (actives.containsKey(it.id) || it.direct || it.state == Q.SPACE && it.srvState == "ready") continue
            if (window >= WINDOW) break
            window++
            if (now < it.retryAt) continue
            if (it.job == null) {
                submit(it)
            } else if (now >= it.nextPoll) {
                poll(it)
            }
        }

        // 2. downloads: the first one being made or ready; a second only while every running one just follows the
        //    server (it gets bytes as fast as the server writes them, the phone's link has room for more)
        if (!wifiBlocked) {
            while (actives.size < MAX_ACTIVE && actives.keys.all { it in following }) {
                val next = MxStore.tx {
                    items.firstOrNull {
                        it.pending && !actives.containsKey(it.id) && now >= it.retryAt &&
                            (it.direct || it.job != null && (it.srvState == "ready" || it.srvStream))
                    }
                } ?: break
                if (!hasSpace(next)) {
                    MxStore.tx { next.state = Q.SPACE }
                    break
                }
                startDownload(next)
            }
        }

        // 3. what each one shows
        var changed = false
        MxStore.tx {
            for (it in pending) {
                if (!it.pending) continue // paused or deleted meanwhile
                val st = when {
                    actives.containsKey(it.id) -> Q.DOWNLOADING
                    it.state == Q.SPACE && !hasSpace(it) -> Q.SPACE
                    (it.srvState == "ready" || it.direct) && wifiBlocked -> Q.WIFI
                    it.job != null && it.srvState != null && it.srvState != "ready" -> Q.SERVER
                    else -> Q.QUEUED
                }
                if (st != it.state) {
                    it.state = st
                    changed = true
                }
            }
        }
        if (changed) MxEvents.progress(pending)

        val left = MxStore.tx { items.filter { it.pending } }
        return when {
            left.isEmpty() -> Status.IDLE
            actives.isNotEmpty() || left.any { it.state == Q.SERVER || it.state == Q.DOWNLOADING } -> Status.WORKING
            wifiBlocked && left.any { it.state == Q.WIFI } -> Status.WAIT_WIFI
            left.all { it.state == Q.SPACE } -> Status.WAIT_SPACE
            else -> Status.WORKING
        }
    }

    private fun hasSpace(it: MxItem): Boolean = spaceShort(it) <= 0

    /** How much more free space [it] needs (0 or less: enough). While the server makes it: its estimate. */
    fun spaceShort(it: MxItem): Long {
        val left = when {
            it.total > 0 -> it.total - it.bytes
            it.srvSize > 0 -> it.srvSize
            it.direct -> maxOf(0L, it.srcSize - it.bytes)
            else -> maxOf(0L, it.srvExpected - it.bytes)
        }
        return left + RESERVE - MxStore.freeSpace()
    }

    // ------------------------------------------------------------------------------------------------ server

    /** The /dl/ of the download's server (a local stand-in in tests: BuildConfig.dlApi). */
    private fun url(path: String, server: String): String {
        val sep = if (path.contains('?')) '&' else '?'
        return BuildConfig.dlApi.ifEmpty { server }.trimEnd('/') + path + sep + "client=" + client
    }

    private fun titleOf(it: MxItem): String =
        if (it.kind == "episode" && it.season > 0) "${it.title} S%02dE%02d".format(it.season, it.episode) else it.title

    private suspend fun submit(it: MxItem) {
        val body = JSONObject()
            .put("quality", it.quality)
            .put("key", it.serverKey.ifEmpty { it.key })
            .put("title", titleOf(it))
            .put("client", client)
        Mx.auth(app, it.server).takeIf { t -> t.isNotEmpty() }?.let { t -> body.put("token", t) }
        Mx.abs(it.src, it.server)?.let { body.put("src", it) }
        Mx.abs(it.call, it.server)?.let { body.put("call", it) }
        it.qualities?.let { q ->
            val abs = JSONObject()
            q.keys().forEach { k -> Mx.abs(q.optString(k), it.server)?.let { abs.put(k, it) } }
            if (abs.length() > 0) body.put("qualities", abs)
        }
        it.headers?.let { body.put("headers", it) }
        it.callHeaders?.let { body.put("callHeaders", it) }
        if (it.audio >= 0) body.put("audio", it.audio)
        val req = Request.Builder().url(url("/dl/api/jobs", it.server))
            .post(RequestBody.create(json, body.toString())).build()
        try {
            exec(api.newCall(req)) { r ->
                val text = r.body()?.string().orEmpty()
                when (r.code()) {
                    200 -> MxStore.tx { applyView(it, JSONObject(text)) }
                    429 -> MxStore.tx { backoff(it, 60_000) } // the server has enough of ours in work
                    400 -> fail(it, "источник не дал ссылку на видео")
                    401 -> fail(it, "войдите в аккаунт, чтобы скачивать")
                    else -> MxStore.tx { backoff(it) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) { // no network, or not our JSON (a proxy's error page)
            MxStore.tx { backoff(it) }
        }
    }

    private suspend fun poll(it: MxItem) {
        val id = it.job ?: return
        val req = Request.Builder().url(url("/dl/api/jobs/$id", it.server)).build()
        try {
            exec(api.newCall(req)) { r ->
                when (r.code()) {
                    200 -> MxStore.tx { applyView(it, JSONObject(r.body()?.string().orEmpty())) }
                    404 -> MxStore.tx { lost(it) } // expired: ask again
                    else -> MxStore.tx { backoff(it) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            MxStore.tx { backoff(it) }
        }
    }

    private fun applyView(it: MxItem, v: JSONObject) {
        it.job = v.optStr("id") ?: it.job
        it.srvState = v.optStr("state")
        it.srvProgress = v.optDouble("progress", 0.0).let { p -> if (p.isNaN()) 0.0 else p }
        it.srvEta = if (v.isNull("eta")) -1 else v.optInt("eta", -1)
        it.srvMode = v.optStr("mode")
        if (v.optLong("size") > 0) it.srvSize = v.optLong("size")
        // being made: the attempt, what is written so far (an older server says nothing: it waits for "ready")
        it.srvRun = v.optStr("run")
        it.srvStream = v.optBoolean("stream", false) && it.srvRun != null
        it.srvAvail = v.optLong("avail", 0L)
        it.srvHead = v.optLong("head", 65536L).takeIf { h -> h > 0 } ?: 65536L
        it.srvExpected = v.optLong("expected", 0L)
        v.optDouble("duration", 0.0).let { d -> if (!d.isNaN() && d > 0) it.duration = d }
        it.failures = 0
        it.nextPoll = System.currentTimeMillis() + when (it.srvState) {
            "ready" -> READY_POLL_MS
            "processing" -> 2000L
            else -> 3000L
        }
        if (it.srvState == "error") {
            val err = v.optStr("error").orEmpty()
            it.job = null
            it.srvState = null
            fail(it, humanError(err))
        }
    }

    private fun lost(it: MxItem) {
        it.job = null
        it.srvState = null
        it.srvSize = 0
        it.srvStream = false
        it.acked = false
        startOver(it)
    }

    /** What the phone has of [it] is not the server's file any more (another attempt made it): from zero. */
    private fun startOver(it: MxItem) {
        it.parts = null
        it.total = 0
        it.bytes = 0
        it.progress = 0.0
        it.run = null
        it.live = 0
        it.liveTo = 0
        MxStore.partOf(it).delete()
    }

    private fun backoff(it: MxItem, ms: Long = 0) {
        it.failures++
        val wait = if (ms > 0) ms else minOf(300_000L, 3000L shl minOf(it.failures, 7))
        it.retryAt = System.currentTimeMillis() + wait
    }

    private fun fail(it: MxItem, msg: String) {
        MxStore.tx {
            it.state = Q.ERROR
            it.error = msg
            it.speed = 0
        }
        MxStore.save()
        MxEvents.changed()
    }

    private fun humanError(e: String): String = when {
        e.contains("rch") -> "этот источник нельзя скачать, выберите другой"
        e.contains("live stream") -> "это прямой эфир, его нельзя скачать"
        e.contains("no link") || e.contains("has no link") || e.contains("did not return") -> "источник не дал ссылку на серию"
        Regex("HTTP 4(03|04|10)").containsMatchIn(e) -> "источник больше не отдаёт видео, выберите другой"
        e.contains("cancelled") -> "отменено на сервере"
        e.contains("нет места") -> e.take(120) // the server's own words, with the file's size
        e.contains("TorrServer") -> "торрент не отдаёт файл: мало раздающих, попробуйте позже"
        else -> "сервер не смог подготовить файл"
    }

    private fun ack(it: MxItem) {
        val id = it.job ?: return
        val req = Request.Builder().url(url("/dl/api/jobs/$id/ack", it.server))
            .post(RequestBody.create(json, JSONObject().put("client", client).toString())).build()
        try {
            api.newCall(req).execute().use { r -> if (r.isSuccessful) MxStore.tx { it.acked = true } }
        } catch (_: IOException) {
        }
    }

    /** The server's copy is not needed by us any more (deleted before the download ended). */
    private fun forget(job: String, server: String) {
        val req = Request.Builder().url(url("/dl/api/jobs/$job", server)).delete().build()
        api.newCall(req).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) = response.close()
        })
    }

    private suspend fun <T> exec(call: Call, block: (Response) -> T): T = runInterruptible { call.execute().use(block) }

    // ------------------------------------------------------------------------------------------------ download

    private class Gone : IOException("the job is gone from the server")
    private class NotReady : IOException("not being made")
    private class RunChanged : IOException("the server makes the file again")
    private class Stopped : IOException("failed on the server")
    private class NoSpace : IOException("no room for the file")

    private fun startDownload(it: MxItem) {
        val s = scope ?: return
        MxStore.tx {
            it.state = Q.DOWNLOADING
            it.error = null
        }
        val id = it.id
        val mine: MutableSet<Call> = Collections.newSetFromMap(ConcurrentHashMap())
        val job = s.launch(start = CoroutineStart.LAZY) {
            try {
                download(it, mine)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Gone) {
                when {
                    !MxStore.tx { it.direct } -> MxStore.tx { lost(it) }
                    MxStore.tx { it.failures } >= 6 -> fail(it, "торрент не отдаёт файл: раздача удалена или нет раздающих")
                    else -> MxStore.tx { backoff(it) }
                }
            } catch (e: NoSpace) {
                MxStore.tx { it.state = Q.SPACE }
            } catch (e: RunChanged) {
                MxStore.tx { startOver(it); it.nextPoll = 0 }
            } catch (e: NotReady) {
                MxStore.tx {
                    it.srvStream = false
                    if (it.srvState == "ready") it.srvState = "processing"
                    it.nextPoll = 0
                }
            } catch (e: Stopped) {
                // the job failed on the server: the item shows the error
            } catch (e: Exception) {
                Log.w(Mx.TAG, "download $id: $e")
                MxStore.tx { backoff(it, if (MxNet.online) 0 else 2000) }
            } finally {
                MxStore.tx {
                    it.speed = 0
                    if (it.state == Q.DOWNLOADING) it.state = Q.QUEUED
                }
                MxStore.save()
            }
        }
        actives[id] = job
        calls[id] = mine
        job.invokeOnCompletion {
            mine.forEach { c -> c.cancel() }
            calls.remove(id, mine)
            actives.remove(id, job)
            following.remove(id)
            kick()
        }
        job.start()
        MxEvents.progress(listOf(it))
    }

    private fun stopActive() {
        actives.values.forEach { it.cancel() }
        calls.values.forEach { set -> set.forEach { it.cancel() } }
    }

    /** Pause, delete or Wi-Fi only: the running download stops at once (its ranges stay for later). */
    private fun cancelIf(id: String) {
        actives[id]?.cancel()
        calls[id]?.forEach { it.cancel() }
    }

    private suspend fun download(it: MxItem, mine: MutableSet<Call>) {
        if (MxStore.tx { it.direct }) return direct(it, mine)
        val link = url("/dl/file/${it.job}.mp4", it.server)
        val part = MxStore.partOf(it)
        val counter = AtomicLong(0)
        coroutineScope {
            val ticker = launch { tick(it, counter) }
            try {
                // 1. while the server makes it: what it has written (all but the file's first bytes)
                while (MxStore.tx { it.srvState } != "ready") {
                    refresh(it)
                    val (state, stream) = MxStore.tx { it.srvState to it.srvStream }
                    if (state == "ready") break
                    if (!stream) throw NotReady()
                    follow(it, link, part, mine, counter)
                }
                // 2. the finished file: its start and whatever is not here yet
                rest(it, link, part, mine, counter)
            } finally {
                ticker.cancel()
            }
        }
    }

    /**
     * "Исходное" of a torrent: the file itself, straight from TorrServer by ranges (no server job, nothing on the
     * server's disk), resumed like any other download.
     */
    private suspend fun direct(it: MxItem, mine: MutableSet<Call>) {
        val link = Mx.abs(MxStore.tx { it.src }, it.server) ?: throw Gone()
        val want = MxStore.tx { it.srcSize }
        var total = MxStore.tx { it.srvSize }
        if (total <= 0) total = probe(link, it)
        // while TorrServer looks for peers it answers a page: only the file itself, of the release's size, counts
        if (total > 0 && want > 0 && total != want && MxStore.tx { it.failures } >= 3) {
            // a file, but of another size again and again: not the one that was picked
            fail(it, "торрент отдаёт другой файл: выберите раздачу заново")
            return
        }
        if (total <= 0 || want > 0 && total != want) throw IOException("TorrServer gives no file yet: $total of $want")
        val short = MxStore.tx {
            it.srvSize = total
            it.srvRun = null
            spaceShort(it)
        }
        if (short > 0) throw NoSpace()
        val counter = AtomicLong(0)
        coroutineScope {
            val ticker = launch { tick(it, counter) }
            try {
                rest(it, link, MxStore.partOf(it), mine, counter)
            } finally {
                ticker.cancel()
            }
        }
    }

    /** The job as the server sees it now (a download polls its own job; the loop skips it). */
    private suspend fun refresh(it: MxItem) {
        val id = it.job ?: throw Gone()
        val req = Request.Builder().url(url("/dl/api/jobs/$id", it.server)).build()
        exec(api.newCall(req)) { r ->
            when (r.code()) {
                200 -> MxStore.tx { applyView(it, JSONObject(r.body()?.string().orEmpty())) }
                404 -> throw Gone()
                else -> throw IOException("HTTP ${r.code()}")
            }
        }
        if (MxStore.tx { it.state == Q.ERROR }) throw Stopped()
    }

    /**
     * What the server has written of the file so far, past its first `head` bytes: a backlog of [BACKLOG] or more by
     * parallel ranges, else the live stream, which follows the file as it is written and ends with it (or after a
     * quiet while, or once this phone falls behind: the backlog then goes by ranges). Returns to have the job looked
     * at again.
     */
    private suspend fun follow(it: MxItem, link: String, part: File, mine: MutableSet<Call>, counter: AtomicLong) {
        val (run, head, avail) = MxStore.tx { Triple(it.srvRun!!, it.srvHead, it.srvAvail) }
        if (MxStore.tx { it.run != run || part.length() < it.live }) {
            // nothing yet, or bytes of another attempt (the server started over): from the start on
            MxStore.tx {
                startOver(it)
                it.run = run
                it.head = head
                it.live = head
            }
            MxStore.save()
        }
        val parts = MxStore.tx {
            if (it.parts == null && avail - it.live >= BACKLOG) {
                it.liveTo = avail
                it.parts = split(it.live, avail - 1)
            }
            it.parts // a backlog in work, maybe saved before a restart
        }
        if (parts != null) {
            ranges(it, link, part, parts, mine, counter, run)
            MxStore.tx {
                it.live = it.liveTo
                it.liveTo = 0
                it.parts = null
            }
            MxStore.save(false)
            return
        }
        if (!stream(it, part, mine, counter, run)) delay(1000)
    }

    /** The live stream from it.live on, as the server writes the file. False: the server had nothing for it now. */
    private suspend fun stream(it: MxItem, part: File, mine: MutableSet<Call>, counter: AtomicLong, run: String): Boolean {
        val from = it.live
        val req = Request.Builder().url(url("/dl/live/${it.job}?from=$from&run=$run", it.server)).build()
        val call = files.newCall(req)
        mine.add(call)
        following.add(it.id)
        kick() // the phone's link has room: a second download may start meanwhile
        try {
            return runInterruptible {
                call.execute().use { r ->
                    when (r.code()) {
                        200 -> if (r.header("X-Dl-Run") != run) throw RunChanged()
                        404 -> throw Gone()
                        409 -> return@use false // not being made now: the job is looked at again
                        else -> throw IOException("HTTP ${r.code()}")
                    }
                    val input = r.body()!!.byteStream()
                    RandomAccessFile(part, "rw").use { raf ->
                        val buf = ByteArray(CHUNK)
                        var pos = from
                        while (true) {
                            val n = input.read(buf) // what has come: the stream is as fast as the server writes
                            if (n < 0) break
                            raf.seek(pos)
                            raf.write(buf, 0, n)
                            pos += n
                            it.live = pos
                            counter.addAndGet(n.toLong())
                            if (Thread.currentThread().isInterrupted) break
                        }
                    }
                    true
                }
            }
        } finally {
            mine.remove(call)
            following.remove(it.id)
        }
    }

    /** The finished file: what is not on the phone yet, then the file goes to the downloads. */
    private suspend fun rest(it: MxItem, link: String, part: File, mine: MutableSet<Call>, counter: AtomicLong) {
        var total = MxStore.tx { it.srvSize }
        if (total <= 0) total = probe(link, it)
        if (total <= 0) throw IOException("no size")
        val run = MxStore.tx { it.srvRun }
        val parts = MxStore.tx {
            val p = it.parts
            when {
                // as saved (a restart in the middle)
                p != null && it.total == total && part.length() == total && (run == null || it.run == run) -> p
                // taken while it was made: the start, a backlog left, and what was written since
                run != null && it.run == run && it.live >= it.head && it.live <= total && part.length() >= it.live -> {
                    val list = mutableListOf(MxPart(0, it.head - 1))
                    var from = it.live
                    if (p != null && it.liveTo > it.live) {
                        list.addAll(p)
                        from = it.liveTo
                    }
                    if (from < total) list.add(MxPart(from, total - 1))
                    it.total = total
                    it.liveTo = 0
                    it.parts = list
                    list
                }
                else -> {
                    startOver(it)
                    it.run = run
                    it.total = total
                    val list = split(0, total - 1)
                    it.parts = list
                    list
                }
            }
        }
        part.parentFile?.mkdirs()
        RandomAccessFile(part, "rw").use { raf -> if (raf.length() != total) raf.setLength(total) }
        MxStore.save()
        ranges(it, link, part, parts, mine, counter, run)
        finish(it, part, total)
    }

    /** [from, to] in CONNECTIONS ranges (a small one in one). */
    private fun split(from: Long, to: Long): MutableList<MxPart> {
        val len = to - from + 1
        val n = if (len < 4 * MIN_SPLIT) 1 else CONNECTIONS
        val size = len / n
        return MutableList(n) { i ->
            val a = from + i * size
            MxPart(a, if (i == n - 1) to else a + size - 1)
        }
    }

    /** [parts] over CONNECTIONS connections; throws unless all of them came. */
    private suspend fun ranges(it: MxItem, link: String, part: File, parts: MutableList<MxPart>, mine: MutableSet<Call>,
                               counter: AtomicLong, run: String?) {
        coroutineScope {
            List(CONNECTIONS) { _ -> launch { worker(it, link, part, parts, mine, counter, run) } }.forEach { w -> w.join() }
        }
        val left = synchronized(parts) { parts.sumOf { p -> p.left } }
        if (left > 0) throw IOException("ranges left: $left")
    }

    /** A free range, or the second half of the biggest one in work. */
    private fun take(parts: MutableList<MxPart>): MxPart? = synchronized(parts) {
        parts.firstOrNull { !it.busy && it.left > 0 }?.let { it.busy = true; return it }
        val big = parts.filter { it.busy && it.left > 2 * MIN_SPLIT }.maxByOrNull { it.left } ?: return null
        val mid = big.pos + big.left / 2
        val half = MxPart(mid, big.end).apply { busy = true }
        big.end = mid - 1
        parts.add(half)
        half
    }

    private suspend fun worker(it: MxItem, link: String, part: File, parts: MutableList<MxPart>, mine: MutableSet<Call>,
                               counter: AtomicLong, run: String?) {
        while (true) {
            coroutineContext.ensureActive()
            val p = take(parts) ?: return
            try {
                fetch(it, link, part, parts, p, mine, counter, run)
            } finally {
                synchronized(parts) {
                    p.busy = false
                    parts.removeAll { x -> x.left == 0L && !x.busy && parts.size > 1 }
                }
            }
        }
    }

    private suspend fun fetch(it: MxItem, link: String, part: File, parts: MutableList<MxPart>, p: MxPart, mine: MutableSet<Call>,
                              counter: AtomicLong, run: String?) {
        var tries = 0
        while (p.left > 0) {
            coroutineContext.ensureActive()
            val from = p.pos
            val req = Request.Builder().url(link).sign(it).header("Range", "bytes=$from-${p.end}").build()
            val call = files.newCall(req)
            mine.add(call)
            try {
                runInterruptible {
                    call.execute().use { r ->
                        when (r.code()) {
                            206 -> {
                                val cr = r.header("Content-Range").orEmpty()
                                if (!cr.startsWith("bytes $from-")) throw IOException("bad range: $cr")
                            }
                            200 -> if (from != 0L) throw IOException("no ranges")
                            404 -> throw Gone()
                            409 -> throw NotReady()
                            else -> throw IOException("HTTP ${r.code()}")
                        }
                        // a page or an error in place of the file (TorrServer looking for peers) is not written down
                        if (notFile(r)) throw IOException("not the file: ${r.header("Content-Type")}")
                        // the bytes of another attempt are not this file (an older server says nothing)
                        val got = r.header("X-Dl-Run")
                        if (run != null && got != null && got != run) throw RunChanged()
                        val input = r.body()!!.byteStream()
                        RandomAccessFile(part, "rw").use { raf ->
                            val buf = ByteArray(CHUNK)
                            while (true) {
                                var n = 0
                                while (n < buf.size) { // fill the buffer: fewer, bigger writes
                                    val k = input.read(buf, n, buf.size - n)
                                    if (k < 0) break
                                    n += k
                                }
                                if (n == 0) break
                                val ok = synchronized(parts) { minOf(n.toLong(), p.end - p.pos + 1) }.toInt()
                                if (ok <= 0) break
                                raf.seek(p.pos)
                                raf.write(buf, 0, ok)
                                synchronized(parts) { p.pos += ok }
                                counter.addAndGet(ok.toLong())
                                if (ok < n || Thread.currentThread().isInterrupted) break
                            }
                        }
                    }
                }
                if (p.pos > from) tries = 0
            } catch (e: IOException) {
                if (e is Gone || e is NotReady || e is RunChanged) throw e
                coroutineContext.ensureActive()
                if (p.pos > from) tries = 0
                tries++
                if (tries > 6 || !MxNet.online) throw e
                delay(1000L shl minOf(tries, 4))
            } finally {
                mine.remove(call)
            }
        }
    }

    private suspend fun tick(it: MxItem, counter: AtomicLong) {
        var last = counter.get()
        var t0 = System.currentTimeMillis()
        var n = 0
        while (true) {
            delay(1000)
            val now = System.currentTimeMillis()
            val got = counter.get()
            val rate = ((got - last) * 1000 / maxOf(1L, now - t0))
            last = got
            t0 = now
            MxStore.tx {
                val have = held(it)
                it.bytes = have
                it.progress = if (it.total > 0) have.toDouble() / it.total else {
                    val est = estimate(it)
                    if (est > 0) minOf(0.99, have.toDouble() / est) else 0.0
                }
                it.speed = if (it.speed == 0L) rate else (it.speed * 6 + rate * 4) / 10
            }
            MxEvents.progress(listOf(it))
            listener?.onStatus(Status.WORKING, kickCount.get())
            if (++n % 3 == 0) MxStore.save(false) // the ranges and the position, for a restart
            // a live stream says nothing of how far the server is: the job, now and then, for the progress shown
            if (n % 5 == 0 && MxStore.tx { it.srvState } != "ready") peek(it)
        }
    }

    /** The job as the server sees it, for the progress shown only: what goes wrong is the download's business. */
    private suspend fun peek(it: MxItem) {
        val id = MxStore.tx { it.job } ?: return
        val req = Request.Builder().url(url("/dl/api/jobs/$id", it.server)).build()
        try {
            exec(api.newCall(req)) { r ->
                if (r.code() == 200) {
                    val v = JSONObject(r.body()?.string().orEmpty())
                    MxStore.tx { if (it.job == id) applyView(it, v) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /** Bytes of the file on the phone. */
    private fun held(it: MxItem): Long {
        val left = it.parts?.let { p -> synchronized(p) { p.sumOf { x -> x.left } } } ?: 0L
        return when {
            it.total > 0 -> it.total - left
            it.live > 0 -> it.live - it.head + if (it.liveTo > it.live) it.liveTo - it.live - left else 0L
            else -> 0L
        }
    }

    /** The finished file's size, as far as it can be told while the server makes it. */
    private fun estimate(it: MxItem): Long = when {
        it.srvProgress > 0.02 && it.srvAvail > 0 -> maxOf(it.srvAvail, (it.srvAvail / it.srvProgress).toLong())
        else -> maxOf(it.srvExpected, it.srvAvail)
    }

    /** A torrent's file: what its TorrServer wants to be told (a password). The server's own /dl/ asks for nothing. */
    private fun Request.Builder.sign(it: MxItem): Request.Builder = apply {
        if (it.direct) it.headers?.let { h -> h.keys().forEach { k -> header(k, h.optString(k)) } }
    }

    /** The file's size; for a torrent only an answer that is the file itself counts (-1 for a page or an error). */
    private fun probe(link: String, it: MxItem): Long {
        val media = it.direct
        val req = Request.Builder().url(link).sign(it).header("Range", "bytes=0-0").build()
        files.newCall(req).execute().use { r ->
            when (r.code()) {
                404 -> throw Gone()
                409 -> throw NotReady()
            }
            if (media && (r.code() !in 200..299 || notFile(r))) return -1
            val cr = r.header("Content-Range") ?: return r.body()?.contentLength() ?: -1
            return cr.substringAfterLast('/').toLongOrNull() ?: -1
        }
    }

    private fun notFile(r: Response): Boolean {
        val type = r.header("Content-Type").orEmpty().lowercase()
        return type.startsWith("text/") || "json" in type
    }

    private fun finish(it: MxItem, part: File, total: Long) {
        if (part.length() != total) throw IOException("size ${part.length()} != $total")
        val out = MxStore.fileOf(it)
        out.delete()
        if (!part.renameTo(out)) {
            part.copyTo(out, overwrite = true)
            part.delete()
        }
        MxStore.tx {
            it.state = Q.DONE
            it.size = total
            it.bytes = total
            it.total = total
            it.progress = 1.0
            it.speed = 0
            it.parts = null
            it.error = null
            it.doneAt = System.currentTimeMillis()
        }
        MxStore.save()
        ack(it)
        MxStore.save()
        MxEvents.changed()
        listener?.onDone(it)
        lastAssets = 0 // its still and subtitles next
    }

    // ------------------------------------------------------------------------------------------------ pictures, subtitles

    private suspend fun assets() {
        lastAssets = System.currentTimeMillis()
        val now = lastAssets
        val pics = MxStore.usedImages().filter { url ->
            MxStore.tx { !images.containsKey(url) } && (assetRetry[url] ?: 0) <= now && !url.startsWith("/__mx/")
        }
        var got = 0
        for (link in pics.take(12)) {
            coroutineContext.ensureActive()
            val abs = Mx.abs(link) ?: continue
            val name = Mx.sha1(link).take(24) + "." + extOf(abs, "jpg")
            if (fetchSmall(abs, File(MxStore.img, name))) {
                MxStore.tx { images[link] = name }
                got++
            } else {
                assetRetry[link] = now + 10 * 60_000L
            }
        }
        val subs = MxStore.tx {
            items.flatMap { item -> item.subtitles.mapIndexedNotNull { i, s -> if (s.local == null) Triple(item, i, s) else null } }
        }
        for ((item, i, s) in subs.take(12)) {
            coroutineContext.ensureActive()
            val link = Mx.abs(s.url, item.server) ?: continue
            if ((assetRetry[link] ?: 0) > now) continue
            val name = "${item.id}-$i." + extOf(link, "vtt")
            if (fetchSmall(link, File(MxStore.sub, name), item)) {
                MxStore.tx { s.local = name }
                got++
            } else {
                assetRetry[link] = now + 10 * 60_000L
            }
        }
        if (got > 0) {
            MxStore.save()
            MxEvents.changed()
        }
    }

    private fun extOf(link: String, def: String): String {
        val path = link.substringBefore('?').substringBefore('#')
        val ext = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()
        return if (ext.length in 2..4 && ext.all { it.isLetterOrDigit() }) ext else def
    }

    private suspend fun fetchSmall(link: String, out: File, it: MxItem? = null): Boolean = try {
        runInterruptible {
            api.newCall(Request.Builder().url(link).apply { if (it != null) sign(it) }.build()).execute().use { r ->
                if (!r.isSuccessful) return@use false
                val tmp = File(out.parentFile, out.name + ".tmp")
                r.body()!!.byteStream().use { input -> tmp.outputStream().use { o -> input.copyTo(o) } }
                tmp.length() > 0 && (tmp.renameTo(out) || run { tmp.copyTo(out, true); tmp.delete() })
            }
        }
    } catch (e: IOException) {
        false
    } catch (e: IllegalArgumentException) {
        false
    }

    /** Files nobody refers to any more (a deleted download whose range was still being written, old pictures). */
    private fun cleanup() {
        val (ids, pics, subs) = MxStore.tx {
            Triple(items.map { it.id }.toSet(), images.values.toSet(), items.flatMap { i -> i.subtitles.mapNotNull { it.local } }.toSet())
        }
        val activeNow = actives.keys.toSet()
        MxStore.files.listFiles()?.forEach { f ->
            val id = f.name.substringBefore('.')
            if (id !in ids && id !in activeNow) f.delete()
        }
        MxStore.img.listFiles()?.forEach { f -> if (f.name !in pics && !f.name.endsWith(".tmp")) f.delete() }
        MxStore.sub.listFiles()?.forEach { f -> if (f.name !in subs && !f.name.endsWith(".tmp")) f.delete() }
    }

    // ------------------------------------------------------------------------------------------------ the page's commands

    /** dlAdd: {items: NewItem[], group: DlGroup}. Returns how many are new. */
    fun add(o: JSONObject): Int {
        val g = o.optJSONObject("group")
        val list = o.optJSONArray("items") ?: JSONArray()
        var added = 0
        MxStore.tx {
            if (g != null) {
                val key = g.optString("group")
                if (key.isNotEmpty()) groups[key] = merge(groups[key], here(g))
            }
            for (i in 0 until list.length()) {
                val n = list.optJSONObject(i) ?: continue
                val key = n.optString("key")
                if (key.isEmpty()) continue
                val old = items.firstOrNull { it.key == key }
                if (old != null) {
                    if (old.state == Q.ERROR || old.state == Q.PAUSED) {
                        if (old.state == Q.ERROR) old.job = null // fresh links, a new job
                        fill(old, n)
                        old.state = Q.QUEUED
                        old.error = null
                        old.retryAt = 0
                        old.failures = 0
                    }
                    continue
                }
                val it = MxItem()
                it.id = Mx.newId()
                it.added = System.currentTimeMillis() + i // keeps the order of one batch
                fill(it, n)
                items.add(it)
                added++
            }
        }
        MxStore.save()
        MxEvents.changed()
        kick()
        return added
    }

    /** A link of the page as it is kept: the ones that start with / say whose they are ([Mx.first]'s stay as they always were). */
    private fun here(u: String?): String? =
        if (u != null && u.startsWith("/") && !u.startsWith("//") && Mx.base != Mx.first) Mx.base + u else u

    private fun here(g: JSONObject): JSONObject = g.apply {
        for (k in arrayOf("poster", "backdrop", "logo")) optStr(k)?.let { put(k, here(it)) }
        optJSONObject("seasons")?.let { s -> s.keys().forEach { n -> s.optJSONObject(n)?.let(::here) } }
    }

    private fun fill(it: MxItem, n: JSONObject) {
        it.key = n.optString("key")
        it.group = n.optString("group")
        it.kind = n.optString("kind", "episode")
        it.quality = n.optString("quality", "opt").takeIf { q -> q in QUALITIES } ?: "opt"
        it.title = n.optString("title")
        it.name = n.optStr("name")
        it.season = n.optInt("season")
        it.episode = n.optInt("episode")
        it.voice = n.optStr("voice")
        it.balanser = n.optStr("balanser")
        it.hash = n.optStr("hash")
        it.still = here(n.optStr("still"))
        it.runtime = n.optInt("runtime")
        it.overview = n.optStr("overview")
        it.airDate = n.optStr("airDate")
        it.src = n.optStr("src")
        it.qualities = n.optJSONObject("qualities")
        it.call = n.optStr("call")
        it.callHeaders = n.optJSONObject("callHeaders")
        it.headers = n.optJSONObject("headers")
        it.audio = n.optInt("audio", -1).takeIf { a -> a >= 0 } ?: -1
        it.serverKey = n.optString("serverKey")
        // "Исходное" of a torrent: the file itself from TorrServer, as it is (.mkv, every voice)
        val direct = n.optBoolean("direct", false) && it.src != null
        // what is on the phone is of the other kind, or its job is on another server: from the start
        if (direct != it.direct || it.server != Mx.base) {
            startOver(it)
            it.job = null
            it.srvState = null
            it.srvSize = 0
        }
        it.direct = direct
        it.server = Mx.base
        it.srcSize = n.optLong("size", 0L).coerceAtLeast(0L)
        it.ext = if (direct) videoExt(it.src) else "mp4"
        it.subtitles.clear()
        n.optJSONArray("subtitles")?.let { a ->
            for (k in 0 until a.length()) a.optJSONObject(k)?.let { s ->
                val u = s.optString("url")
                if (u.isNotEmpty()) it.subtitles.add(MxSub(s.optString("label"), here(u)!!))
            }
        }
    }

    /** A group as the page sent it, over what we had (a new season adds to the old ones). */
    private fun merge(old: JSONObject?, g: JSONObject): JSONObject {
        if (old == null) return JSONObject(g.toString())
        val out = JSONObject(old.toString())
        g.keys().forEach { k ->
            if (k == "seasons") return@forEach
            val v = g.opt(k)
            if (v != null && v != JSONObject.NULL && v.toString().isNotEmpty()) out.put(k, v)
        }
        g.optJSONObject("seasons")?.let { s ->
            val all = out.optJSONObject("seasons") ?: JSONObject()
            s.keys().forEach { n -> all.put(n, s.opt(n)) }
            out.put("seasons", all)
        }
        return out
    }

    /** dlCommand: pause / resume / delete / retry / pauseAll / resumeAll. */
    fun command(cmd: String, ids: List<String>) {
        val gone = mutableListOf<Pair<String, String>>()
        MxStore.tx {
            val sel = if (cmd == "pauseAll" || cmd == "resumeAll") items.toList() else items.filter { it.id in ids }
            for (it in sel) {
                when (cmd) {
                    "pause", "pauseAll" -> if (it.pending) {
                        cancelIf(it.id)
                        it.state = Q.PAUSED
                        it.speed = 0
                    }
                    "resume", "resumeAll" -> if (it.state == Q.PAUSED) {
                        it.state = Q.QUEUED
                        it.retryAt = 0
                        it.failures = 0
                    }
                    "retry" -> if (it.state == Q.ERROR || it.state == Q.PAUSED) {
                        it.state = Q.QUEUED
                        it.error = null
                        if (it.srvState != "ready") it.job = null
                        it.retryAt = 0
                        it.failures = 0
                    }
                    "delete" -> {
                        cancelIf(it.id)
                        items.remove(it)
                        if (!it.acked) it.job?.let { job -> gone.add(job to it.server) }
                        MxStore.fileOf(it).delete()
                        MxStore.partOf(it).delete()
                        it.subtitles.forEach { s -> s.local?.let { n -> File(MxStore.sub, n).delete() } }
                    }
                }
            }
            if (cmd == "delete") {
                // a series with nothing left goes, with its pictures
                val used = items.map { it.group }.toSet()
                groups.keys.retainAll(used)
                val pics = HashSet<String>()
                items.forEach { i -> i.still?.let(pics::add) }
                groups.values.forEach { gr ->
                    for (k in arrayOf("poster", "backdrop", "logo")) gr.optStr(k)?.let(pics::add)
                    gr.optJSONObject("seasons")?.let { s -> s.keys().forEach { n -> s.optJSONObject(n)?.optStr("poster")?.let(pics::add) } }
                }
                val drop = images.keys.filter { it !in pics }
                drop.forEach { k -> images.remove(k)?.let { n -> File(MxStore.img, n).delete() } }
            }
        }
        gone.forEach { (job, server) -> forget(job, server) }
        MxStore.save()
        MxEvents.changed()
        kick()
    }

    /** dlSettings: {quality?, wifiOnly?}. */
    fun settings(o: JSONObject) {
        MxStore.tx {
            if (o.has("quality")) {
                val q = o.optString("quality")
                quality = if (q in QUALITIES) q else ""
            }
            if (o.has("wifiOnly")) wifiOnly = o.optBoolean("wifiOnly", true)
        }
        MxStore.save()
        MxEvents.changed()
        kick()
    }

    fun hasWork(ctx: Context): Boolean {
        init(ctx)
        return MxStore.tx { items.any { it.pending } }
    }
}
