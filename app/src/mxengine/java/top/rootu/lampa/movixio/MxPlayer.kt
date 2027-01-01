package top.rootu.lampa.movixio

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.util.Rational
import android.view.Gravity
import android.view.PixelCopy
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.webkit.JavascriptInterface
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.NalUnitUtil
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.MxHttp
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultAllocator
import org.json.JSONArray
import org.json.JSONObject
import top.rootu.lampa.MainActivity
import top.rootu.lampa.R
import top.rootu.lampa.browser.Browser
import top.rootu.lampa.helpers.isTvBox
import top.rootu.lampa.net.HttpHelper
import java.io.File
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The player's picture drawn by ExoPlayer instead of the WebView. A SurfaceView lies under the page and the page goes
 * see-through over it while it plays; Lampa's player and our controls stay in the page and drive it through
 * window.MovixioVideo (player-ui's lampa/video.ts makes it a video for Lampa). A SurfaceView shows HDR as it is (HDR10,
 * HLG, Dolby Vision where the phone decodes it); FFmpeg decodes the audio the phone cannot (AC3, E-AC3, DTS, TrueHD)
 * and the video it has no decoder for (MxRenderers). With the screen off a phone plays on (MxSession: the lock screen's
 * card). Also the small window (picture-in-picture) for this video and for the page's own.
 */
@OptIn(UnstableApi::class)
@SuppressLint("StaticFieldLeak") // the activity's views, let go in detach()
object MxPlayer : MxPlayerHook {
    private const val TAG = "MxPlayer"
    private const val ACTION_PIP = "top.rootu.lampa.movixio.PIP"
    /** Dolby Vision codec strings (RFC 6381) */
    private val DV = listOf("dvhe", "dvh1", "dvav", "dva1", "dav1")

    private val main = Handler(Looper.getMainLooper())
    private var act: WeakReference<MainActivity>? = null
    private var browser: Browser? = null
    private var box: FrameLayout? = null
    private var surface: SurfaceView? = null
    private var player: ExoPlayer? = null
    private var load: Load? = null
    private var receiver: BroadcastReceiver? = null
    private var webBackground: Drawable? = null // the WebView's own (layout) background, away while the video shows
    private var webBare = false

    private var session = 0      // the page's number of what plays: its events carry it, older calls are dropped
    private var url = ""
    private var asHls = false    // tried again as HLS: the link had no .m3u8 and the container was not recognized
    private var fit = "default"
    private var partW = 1f       // the share of the frame that is picture: the rest is black bars of the file (peek)
    private var partH = 1f
    private var zoom = 0f        // the viewer's own size, the whole frame inside the screen being 1; 0: by `fit`
    private var moveX = 0f       // and how far the picture is moved, in shares of the screen
    private var moveY = 0f
    private var vw = 0
    private var vh = 0
    private var par = 1f
    private var ready = false
    private var inPip = false
    private var pipKey = ""
    private var byPage = false   // a play/pause the page asked for (else: the small window, headphones, another app)

    private var seen = false     // the activity is on screen (or in the small window)
    private var quiet = false    // a seek of our own to where it plays: the page is not told
    private var decoder = ""     // the video decoder at work, by name

    // ------------------------------------------------------------------------------------------------ the activity

    override val showing: Boolean
        get() = session != 0

    override fun attach(a: MainActivity, b: Browser) {
        act = WeakReference(a)
        browser = b
        b.addJavascriptInterface(MxVideoJs, "MovixioVideo")
        MxCast.attach(a, b)
        a.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = started()
        })
        if (receiver == null) {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    val p = player ?: return
                    when (i.getStringExtra("cmd")) {
                        "play" -> p.play()
                        "pause" -> p.pause()
                        "back" -> p.seekTo(maxOf(0L, p.currentPosition - 10_000))
                        "fwd" -> p.seekTo(p.currentPosition + 10_000)
                    }
                }
            }
            ContextCompat.registerReceiver(a.applicationContext, r, IntentFilter(ACTION_PIP), ContextCompat.RECEIVER_NOT_EXPORTED)
            receiver = r
            MxNet.listen { main.post { if (MxNet.online) doubt() } }
        }
    }

    override fun keep(out: Bundle) = out.putBoolean(OPEN, session != 0 || revived)

    override fun kept(saved: Bundle?) {
        revived = saved?.getBoolean(OPEN) == true
    }

    private const val OPEN = "mx_player_open"
    @Volatile
    private var revived = false

    internal fun wasOpen(): Boolean = revived.also { revived = false }

    override fun detach(a: MainActivity) {
        if (act?.get() !== a) return
        MxCast.detach(a)
        main.removeCallbacks(tick)
        main.removeCallbacks(closeLater)
        main.removeCallbacks(again)
        session = 0
        dropSpare()
        MxSession.closeNow()
        player?.release()
        player = null
        renderers = null
        httpFactory = null
        load = null
        box = null
        surface = null
        browser = null
        act = null
        webBackground = null
        webBare = false
    }

    override fun userLeaving(a: MainActivity): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || session == 0 || player?.playWhenReady != true) return false
        // Android 12+ goes into the small window by itself (setAutoEnterEnabled), older ones are asked here
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S || enterPip()
    }

    override fun pipChanged(a: MainActivity, inPip: Boolean) {
        this.inPip = inPip
        send("pip", JSONObject().put("on", inPip), any = true)
    }

    /**
     * Nobody sees the activity any more. The phone's screen went off (from the player or from the small window): the
     * sound plays on, the page too (it saves the place, opens the next episode). The small window was closed, or the
     * app left without one: like a browser, the video stops. A TV box that goes to sleep stops too.
     */
    override fun stopped(a: MainActivity) {
        seen = false
        leftAt = SystemClock.elapsedRealtime()
        dropSpare(if (spare?.next == true) "gone" else "no")
        val p = player ?: return
        if (session == 0) return
        if (!p.playWhenReady || a.isTvBox || !screenOff(a)) {
            p.pause()
            return
        }
        browser?.resumeTimers() // onPause has just stopped them
        // a page nobody sees gets one timer a minute, and the next episode would wait for it: it is told it is seen
        main.postDelayed({ if (!seen && MxSession.away) browser?.getView()?.dispatchWindowVisibilityChanged(View.VISIBLE) }, 1_000)
        MxSession.background(true)
    }

    private fun screenOff(a: Context): Boolean =
        !(a.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive ||
            (a.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked

    private fun started() {
        seen = true
        MxSession.background(false)
        if (leftAt > 0 && SystemClock.elapsedRealtime() - leftAt > SLEPT_MS) doubt()
        leftAt = 0
    }

    private val TORRENT = Regex("[?&]link=[0-9a-fA-F]{40}")
    private const val SLEPT_MS = 15_000L
    private var leftAt = 0L      // when the activity was last seen
    private var doubtAt = 0L

    /**
     * The phone has slept or the network is another one: the connections may be dead without the player's knowing. The
     * reader takes new ones (MxHttp), and a start put off after an error is made now.
     */
    private fun doubt() {
        if (session == 0) return
        doubtAt = SystemClock.elapsedRealtime()
        httpFactory?.doubt()
        tries = 0
        if (player?.playerError != null) {
            main.removeCallbacks(again)
            main.post(again)
        }
    }

    // ------------------------------------------------------------------------------------------------ the page's calls

    internal fun open(o: JSONObject) {
        val a = act?.get() ?: return
        main.removeCallbacks(closeLater)
        val next = spare
        if (next != null && next.id == o.optInt("take")) return take(a, next, o)
        dropSpare()
        session = o.optInt("id")
        val given = o.optString("url")
        url = local(a, given)
        // web links only: the app's own downloads become files in local(), no page (Movixio Плеер opens any server's)
        // gets the phone's file: or content: links played
        if (url == given && !given.startsWith("http://", true) && !given.startsWith("https://", true)) {
            Log.w(TAG, "open: not a web link")
            send("error", JSONObject().put("code", 0).put("name", "not a web link").put("ready", false))
            return
        }
        main.removeCallbacks(again)
        tries = 0
        stage = 0
        renderers?.force = false
        asHls = false
        ready = false
        vw = 0
        vh = 0
        par = 1f
        fit = o.optString("fit").ifEmpty { "default" }
        part(o.optJSONObject("part"))
        zoom(o.optJSONObject("zoom"))
        show(a)
        // FFmpeg drew on this surface by hand: the phone's decoder can't have it any more
        if (decoder == MxFfmpegVideo.NAME) freshSurface(a)
        decoder = ""
        val p = player ?: create(a).let { e ->
            surface?.let { e.p.setVideoSurfaceView(it) }
            own(e)
            e.p
        }
        choose(p, o)
        httpFactory?.let { headers(it, o) }
        p.setMediaItem(item(url, o.optString("type")), (o.optDouble("start", 0.0) * 1000).toLong())
        p.volume = o.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1f)
        p.setPlaybackSpeed(o.optDouble("rate", 1.0).toFloat().coerceIn(0.25f, 4f))
        byPage = true
        try {
            p.playWhenReady = o.optBoolean("play", true)
        } finally {
            byPage = false
        }
        p.prepare()
        main.removeCallbacks(tick)
        main.post(tick)
        if (!a.isTvBox) MxSession.open(a, p)
    }

    internal fun on(id: Int, f: (ExoPlayer) -> Unit) {
        main.post {
            val p = player
            if (id != session || p == null) return@post
            byPage = true
            try {
                f(p)
            } finally {
                byPage = false
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ bars of the file

    private const val ROWS = 270
    private const val COLS = 160
    private val eyes by lazy { Handler(HandlerThread("MxEyes").also { it.start() }.looper) }
    private var growing: ValueAnimator? = null

    private fun part(o: JSONObject?) {
        growing?.cancel()
        partW = (o?.optDouble("w", 1.0) ?: 1.0).toFloat().coerceIn(0.4f, 1f)
        partH = (o?.optDouble("h", 1.0) ?: 1.0).toFloat().coerceIn(0.4f, 1f)
    }

    internal fun part(id: Int, w: Float, h: Float, smooth: Boolean) {
        main.post {
            if (id != session || (w == partW && h == partH && growing == null)) return@post
            growing?.cancel()
            growing = null
            val w0 = partW
            val h0 = partH
            val w1 = w.coerceIn(0.4f, 1f)
            val h1 = h.coerceIn(0.4f, 1f)
            // older systems move a SurfaceView a frame behind the page
            if (!smooth || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                partW = w1
                partH = h1
                return@post layout()
            }
            growing = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 400
                addUpdateListener {
                    val k = it.animatedValue as Float
                    partW = w0 + (w1 - w0) * k
                    partH = h0 + (h1 - h0) * k
                    layout()
                }
                start()
            }
        }
    }

    private var zooming: ValueAnimator? = null

    private fun zoom(o: JSONObject?) {
        zooming?.cancel()
        zooming = null
        zoomTo(o?.optDouble("z", 0.0)?.toFloat() ?: 0f, o?.optDouble("x", 0.0)?.toFloat() ?: 0f, o?.optDouble("y", 0.0)?.toFloat() ?: 0f)
    }

    private fun zoomTo(z: Float, x: Float, y: Float) {
        zoom = if (z > 0f) z.coerceIn(0.5f, 8f) else 0f
        moveX = if (z > 0f) x.coerceIn(-4f, 4f) else 0f
        moveY = if (z > 0f) y.coerceIn(-4f, 4f) else 0f
    }

    /** The picture follows two fingers or a remote's arrows (player-ui's lampa/bars.ts); z 0: back to `fit`, at once. */
    internal fun zoom(id: Int, z: Float, x: Float, y: Float, ms: Long) {
        main.post {
            if (id != session || (zooming == null && z == zoom && x == moveX && y == moveY)) return@post
            zooming?.cancel()
            zooming = null
            val z0 = zoom
            val x0 = moveX
            val y0 = moveY
            if (ms <= 0 || z <= 0f || z0 <= 0f) {
                zoomTo(z, x, y)
                return@post layout()
            }
            zooming = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = ms
                interpolator = DecelerateInterpolator(2f)
                addUpdateListener {
                    val k = it.animatedValue as Float
                    zoomTo(z0 + (z - z0) * k, x0 + (x - x0) * k, y0 + (y - y0) * k)
                    layout()
                }
                start()
            }
        }
    }

    /** How bright the rows and columns of the picture are, for the page to find the bars (player-ui's lampa/bars.ts). */
    internal fun peek(id: Int) {
        main.post {
            val sv = surface
            if (id != session || sv == null || !seen || !sv.holder.surface.isValid || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return@post
            val b = Bitmap.createBitmap(COLS, ROWS, Bitmap.Config.ARGB_8888)
            try {
                PixelCopy.request(sv, b, { r ->
                    if (r != PixelCopy.SUCCESS) {
                        Log.i(TAG, "peek: $r")
                        return@request
                    }
                    val px = IntArray(COLS * ROWS)
                    b.getPixels(px, 0, COLS, 0, 0, COLS, ROWS)
                    b.recycle()
                    val rows = light(ROWS, COLS) { i, j -> px[i * COLS + j] }
                    val cols = light(COLS, ROWS) { i, j -> px[j * COLS + i] }
                    main.post { if (id == session) send("peek", JSONObject().put("rows", rows).put("cols", cols)) }
                }, eyes)
            } catch (e: IllegalArgumentException) { // the surface has just gone
                Log.i(TAG, "peek", e)
            }
        }
    }

    /** The fourth brightest point of each line: three stray ones are noise. */
    private inline fun light(n: Int, m: Int, at: (Int, Int) -> Int): String {
        val out = ByteArray(n)
        val best = IntArray(4)
        for (i in 0 until n) {
            best.fill(0)
            for (j in 0 until m) {
                val c = at(i, j)
                val x = maxOf((c shr 16) and 255, (c shr 8) and 255, c and 255)
                if (x > best[0]) {
                    best[0] = x
                    best.sort()
                }
            }
            out[i] = best[0].toByte()
        }
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    internal fun fit(id: Int, mode: String) {
        main.post { if (id == session) { fit = mode; layout() } }
    }

    internal fun audio(id: Int, g: Int, i: Int) {
        main.post {
            val p = if (id == session) player else spare?.takeIf { it.id == id }?.p
            val group = p?.currentTracks?.groups?.getOrNull(g)
            if (p == null || group == null || group.type != C.TRACK_TYPE_AUDIO) return@post
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                .build()
        }
    }

    internal fun text(id: Int, g: Int, i: Int) {
        main.post {
            val p = player
            if (id != session || p == null) return@post
            val b = p.trackSelectionParameters.buildUpon()
            val group = p.currentTracks.groups.getOrNull(g)
            if (g < 0 || group == null || group.type != C.TRACK_TYPE_TEXT) {
                b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).clearOverridesOfType(C.TRACK_TYPE_TEXT)
            } else {
                b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
            }
            p.trackSelectionParameters = b.build()
        }
    }

    /** The page let the video go. A moment later: switching quality or episode opens the next one right away. */
    internal fun close(id: Int) {
        main.post {
            if (id != session) return@post
            main.removeCallbacks(closeLater)
            main.postDelayed(closeLater, 400)
        }
    }

    private val closeLater = Runnable {
        session = 0
        dropSpare()
        main.removeCallbacks(tick)
        main.removeCallbacks(again)
        MxSession.close()
        player?.let { it.stop(); it.clearMediaItems() }
        surface?.keepScreenOn = false
        hide()
        pipUpdate()
    }

    internal fun caps(): String {
        val o = JSONObject().put("v", 1)
        val hdr = JSONArray()
        try {
            val a = act?.get()
            @Suppress("DEPRECATION")
            val types = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) a?.windowManager?.defaultDisplay?.hdrCapabilities?.supportedHdrTypes else null
            types?.forEach { t ->
                hdr.put(when (t) { 1 -> "dv"; 2 -> "hdr10"; 3 -> "hlg"; 4 -> "hdr10+"; else -> "t$t" })
            }
        } catch (_: Throwable) {
        }
        o.put("display", hdr)
        o.put("hevc10", decodes(MimeTypes.VIDEO_H265) { it == CodecProfileLevel.HEVCProfileMain10 || it == CodecProfileLevel.HEVCProfileMain10HDR10 })
        o.put("dv", decodes(MimeTypes.VIDEO_DOLBY_VISION))
        o.put("av1", decodes(MimeTypes.VIDEO_AV1))
        o.put("pip", canPip())
        o.put("next", true) // the next episode waits ready beside the playing one (spare)
        o.put("local", Mx.enabled) // movixio's downloads on the phone (/__mx/file/...) play here too
        return o.toString()
    }

    /** A decoder of the type on the phone (and of the profile, when one is asked for). */
    private fun decodes(mime: String, profile: ((Int) -> Boolean)? = null): Boolean = try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            val type = if (info.isEncoder) null else info.supportedTypes.firstOrNull { it.equals(mime, true) }
            type != null && (profile == null || info.getCapabilitiesForType(type).profileLevels.any { profile(it.profile) })
        }
    } catch (_: Throwable) {
        false
    }

    // ------------------------------------------------------------------------------------------------ the picture

    private var ffmpegNamed = false
    private var renderers: MxRenderers? = null

    /** ExoPlayer with what belongs to it alone. */
    private class Engine(val p: ExoPlayer, val r: MxRenderers, val http: MxHttp.Factory, val load: Load)

    /**
     * [short]: two videos load at once, neither runs far ahead (the memory and the network are for both).
     * [far]: the next episode, so much of it (µs) and no more than [most] bytes; [hold]: what plays has too little ahead,
     * the network is for that one now.
     */
    private class Load : DefaultLoadControl(
        DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE), DEFAULT_MIN_BUFFER_MS, DEFAULT_MAX_BUFFER_MS,
        DEFAULT_BUFFER_FOR_PLAYBACK_MS, DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS, DEFAULT_TARGET_BUFFER_BYTES,
        DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS,
        // what has been shown is kept from the last key frame on: a new decoder starts there without loading again
        0, true,
    ) {
        @Volatile
        var short = false
        @Volatile
        var far = 0L
        @Volatile
        var most = 0L
        @Volatile
        var hold = false

        override fun shouldContinueLoading(playbackPositionUs: Long, bufferedDurationUs: Long, playbackSpeed: Float): Boolean =
            if (far > 0) !hold && bufferedDurationUs < far && allocator.totalBytesAllocated < most
            else super.shouldContinueLoading(playbackPositionUs, bufferedDurationUs, playbackSpeed) && !(short && bufferedDurationUs > 12_000_000)
    }

    /** This one plays from now on. */
    private fun own(e: Engine) {
        player = e.p
        renderers = e.r
        httpFactory = e.http
        load = e.load
        e.p.addListener(listener)
    }

    private fun create(a: Context): Engine {
        if (!ffmpegNamed) {
            ffmpegNamed = true
            // our copy of FFmpeg (16 KB aligned, see build.gradle): named before Media3 first loads it
            try {
                FfmpegLibrary.setLibraries("mxffmpeg")
            } catch (e: Throwable) {
                Log.w(TAG, "ffmpeg name", e)
            }
        }
        val http = MxHttp.Factory(10_000, 30_000)
        http.setUserAgent(HttpHelper.userAgent ?: "MovixioBot")
        val r = MxRenderers(a)
        val store = Load()
        // for the sound FFmpeg first: it decodes every common film sound (AAC, AC3, E-AC3, DTS, TrueHD, FLAC, Opus...), and a
        // playlist's tracks of one name (AAC + AC3 + E-AC3) go to one renderer together, which then has to play them
        // all; what FFmpeg lacks still goes to the phone's own decoders
        r.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true)
        val p = ExoPlayer.Builder(a, r)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(a, http)))
            .setLoadControl(store)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK) // with the screen off the processor and Wi-Fi sleep otherwise
            .build()
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(e: AnalyticsListener.EventTime, name: String, atMs: Long, tookMs: Long) {
                if (player !== p) {
                    spare?.takeIf { it.p === p }?.decoder = name
                    return
                }
                decoder = name
                send("decoder", JSONObject().put("name", name))
            }

            override fun onRenderedFirstFrame(e: AnalyticsListener.EventTime, output: Any, atMs: Long) {
                Log.i(TAG, "picture at ${e.currentPlaybackPositionMs}, ${if (player === p) decoder else "beside"}")
            }
        })
        return Engine(p, r, http, store)
    }

    private fun choose(p: ExoPlayer, o: JSONObject) {
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage(o.optString("lang").ifEmpty { null })
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true) // subtitles only when asked for
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
            .clearOverrides()
            .build()
    }

    private var httpFactory: MxHttp.Factory? = null

    /** What the browser sends (its page as Referer), and the source's own headers when Lampa has them (as for an outside player). */
    private fun headers(f: MxHttp.Factory, o: JSONObject) {
        val props = HashMap<String, String>()
        var ua: String? = null
        o.optJSONObject("headers")?.let { h ->
            val keys = h.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = h.optString(k)
                when {
                    v.isEmpty() || k.equals("content-length", true) || k.equals("range", true) || k.equals("host", true) -> Unit
                    k.equals("user-agent", true) -> ua = v
                    else -> props[k] = v
                }
            }
        }
        val ref = o.optString("ref")
        if (ref.startsWith("http") && props.keys.none { it.equals("referer", true) }) props["Referer"] = ref
        f.setUserAgent(ua ?: HttpHelper.userAgent ?: "MovixioBot")
        f.setDefaultRequestProperties(props)
    }

    /** The app's own downloads (/__mx/file/<name>, which MxWeb serves to the page): the file on the phone itself. */
    private fun local(a: Context, u: String): String {
        val uri = Uri.parse(u)
        if (!MxWeb.isMx(uri)) return u
        val seg = (uri.path ?: "").removePrefix("/__mx/").split('/')
        if (seg.size != 2 || seg[0] != "file") return u
        MxStore.init(a)
        val f = File(MxStore.files, seg[1])
        return if (f.isFile) Uri.fromFile(f).toString() else u
    }

    private fun item(u: String, type: String, hls: Boolean = asHls): MediaItem {
        val b = MediaItem.Builder().setUri(u)
        when {
            type == "hls" || hls || Regex("\\.m3u8", RegexOption.IGNORE_CASE).containsMatchIn(u) -> b.setMimeType(MimeTypes.APPLICATION_M3U8)
            type == "dash" || Regex("\\.mpd([?#]|$)", RegexOption.IGNORE_CASE).containsMatchIn(u) -> b.setMimeType(MimeTypes.APPLICATION_MPD)
        }
        return b.build()
    }

    /** The box under the page (black around the picture) with the surface in it; the page goes see-through. */
    private fun show(a: MainActivity) {
        val web = browser?.getView() ?: return
        val root = web.parent as? ViewGroup ?: return
        var b = box
        if (b == null || b.parent !== root) {
            (b?.parent as? ViewGroup)?.removeView(b)
            b = FrameLayout(a).apply { setBackgroundColor(Color.BLACK) }
            root.addView(b, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            b.addOnLayoutChangeListener { _, l, t, r, bt, ol, ot, or, ob -> if (r - l != or - ol || bt - t != ob - ot) layout() }
            box = b
            surface = null
            freshSurface(a)
        }
        b.visibility = View.VISIBLE
        // WebView.setBackgroundColor colours only what lies under the page; the view's own background (the layout's)
        // would still cover the picture
        if (!webBare) {
            webBackground = web.background
            web.background = null
            webBare = true
        }
        web.setBackgroundColor(Color.TRANSPARENT)
        // Lampa app's menu button (it shows on every turn) stays off the player's controls (MxUi.setImmersive turns the phone)
        if (!a.isTvBox) a.hideFab()
    }

    /** A new surface for the picture in place of the old one. */
    private fun freshSurface(a: Context) {
        val b = box ?: return
        surface?.let { b.removeView(it) }
        val sv = layer(a)
        b.addView(sv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        sv.keepScreenOn = player?.isPlaying == true
        surface = sv
        player?.setVideoSurfaceView(sv)
        layout()
    }

    private fun layer(a: Context): SurfaceView {
        val sv = SurfaceView(a)
        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) = Unit
            override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hgt: Int) = Unit
            /**
             * The screen went off and the decoder with it; a new one starts at a key frame only, and the last may be
             * long past (the next, a minute further on). So the reading goes back to it now, inside what is loaded:
             * from here on it waits at the latest key frame, and on the screen's return the picture is there at once.
             */
            override fun surfaceDestroyed(h: SurfaceHolder) {
                main.post { // after the player has let the decoder go: the old one would swallow that very frame
                    val p = player ?: return@post
                    if (surface === sv && !h.surface.isValid && session != 0 && decoder != MxFfmpegVideo.NAME &&
                        (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_BUFFERING)
                    ) seekHere(p)
                }
            }
        })
        return sv
    }

    /** The same place anew, a millisecond aside: ExoPlayer passes over a jump to exactly where it stands. */
    private fun seekHere(p: ExoPlayer) {
        val at = p.currentPosition
        quiet = true
        p.seekTo(if (at > 0) at - 1 else 1)
        quiet = false
    }

    // ------------------------------------------------------------------------------------------------ another one beside it

    /**
     * Another quality, release or source of what plays, loaded out of sight and without sound while the video goes on
     * (player-ui's handover.ts asks). It has a player and a surface of its own, two pixels large, so its first picture
     * is decoded and drawn beforehand; it waits a little ahead for the one that plays to come to its second. Then the
     * page changes the video, and [take] puts this one in the other's place.
     *
     * [next]: the next episode instead. It stands at its own second and stores two minutes, for as long as it takes. A TV
     * box often has one decoder: there it has no surface ([sv]) and no picture yet, only the data; the decoder comes to
     * it from the other one. The same on a phone that gives no second decoder.
     */
    private class Spare(val id: Int, val url: String, val e: Engine, var sv: SurfaceView?, val next: Boolean) {
        val p get() = e.p
        val born = SystemClock.elapsedRealtime()
        var decoder = ""
        var hls = false
        var lead = 1_500L    // how far ahead it is put, ms
        var able = 0L        // since when it could play
        var told = 0L        // when the page heard that it is ready
        var tracksSaid = false
        var ear: Player.Listener? = null
    }

    private var spare: Spare? = null

    internal fun spare(o: JSONObject) {
        dropSpare("gone")
        val id = o.optInt("id")
        val a = act?.get()
        val b = box
        val old = player
        val given = o.optString("url")
        val u = if (a == null) given else local(a, given)
        val web = u != given || given.startsWith("http://", true) || given.startsWith("https://", true)
        val next = o.optBoolean("next")
        // a TV box: often one decoder, and the second takes it from the first
        if (a == null || b == null || old == null || session == 0 || !ready || !seen || !web || (a.isTvBox && !next) || old.isCurrentMediaItemLive || !roomy(a)) {
            tell(id, "no")
            return
        }
        val heap = Runtime.getRuntime().let { (it.maxMemory() - it.totalMemory() + it.freeMemory()) / 2 }
        if (next && heap < 16_000_000) return tell(id, "no")
        val blind = next && (a.isTvBox || o.optBoolean("blind")) // (asked so by a test)
        val e = create(a)
        val sv = if (blind) null else layer(a).also { b.addView(it, FrameLayout.LayoutParams(2, 2, Gravity.BOTTOM or Gravity.START)) }
        val s = Spare(id, u, e, sv, next)
        spare = s
        if (next) {
            e.load.most = minOf(heap, if (blind) 48_000_000L else 100_000_000L)
            e.load.far = (o.optDouble("store", 120.0) * 1_000_000).toLong()
        } else {
            load?.short = true
            e.load.short = true
        }
        val start = (o.optDouble("at", 0.0) * 1000).toLong().coerceAtLeast(0L)
        val type = o.optString("type")
        val ear = object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                if (spare !== s || tracks.isEmpty) return
                // no decoder for its picture: the page has other ways for such a file
                if (tracks.containsType(C.TRACK_TYPE_VIDEO) && !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO, true)) return dropSpare("no")
                if (s.tracksSaid) return
                s.tracksSaid = true
                tell(id, "tracks", tracks(tracks))
            }

            override fun onPlayerError(error: PlaybackException) {
                if (spare !== s) return
                val unknown = error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                    error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
                if (unknown && !s.hls) {
                    s.hls = true
                    s.p.setMediaItem(item(u, "hls"), if (next) start else old.currentPosition)
                    s.p.prepare()
                    return
                }
                Log.w(TAG, "beside: ${error.errorCodeName}", error)
                if (next && s.sv != null && error.errorCode in 4000..4999) {
                    val lone = s.sv
                    s.sv = null
                    picture(s.p, false)
                    s.p.clearVideoSurface()
                    s.p.prepare()
                    main.post { (lone?.parent as? ViewGroup)?.removeView(lone) }
                    return
                }
                // the link gives nothing: what plays plays on; a second decoder the phone has no room for: one at a time
                dropSpare(if (error.errorCode < 4000) "bad" else "no")
            }
        }
        s.ear = ear
        s.p.addListener(ear)
        choose(s.p, o)
        if (blind) picture(s.p, false)
        headers(e.http, o)
        sv?.let { s.p.setVideoSurfaceView(it) }
        s.p.volume = 0f
        s.p.playWhenReady = false
        s.p.setMediaItem(item(u, type, false), if (next) start else old.currentPosition + if (old.isPlaying) s.lead else 0)
        s.p.prepare()
        main.removeCallbacks(beside)
        main.postDelayed(beside, 100)
    }

    internal fun unspare(id: Int) {
        main.post { if (spare?.id == id) dropSpare() }
    }

    private fun picture(p: ExoPlayer, on: Boolean) {
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !on).build()
    }

    /** Memory for two videos at once. */
    private fun roomy(a: Context): Boolean {
        val m = a.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return !m.isLowRamDevice && !ActivityManager.MemoryInfo().also { m.getMemoryInfo(it) }.lowMemory
    }

    private val beside = object : Runnable {
        override fun run() {
            val s = spare ?: return
            val old = player
            if (old == null || session == 0) return dropSpare("gone")
            val now = SystemClock.elapsedRealtime()
            if (s.next) {
                val left = if (old.duration == C.TIME_UNSET) Long.MAX_VALUE else old.duration - old.currentPosition
                s.e.load.hold = old.playbackState != Player.STATE_ENDED && old.totalBufferedDuration < minOf(15_000, left - 1_000)
                if (now - s.born > if (s.told == 0L && old.isPlaying) 180_000 else 900_000) return dropSpare(if (s.told == 0L) "bad" else "gone")
                if (s.told == 0L && s.p.playbackState == Player.STATE_READY) offer(s) else main.postDelayed(this, 500)
                return
            }
            if (s.told > 0) { // the page has not taken it
                if (now - s.told > 2_000) dropSpare() else main.postDelayed(this, 500)
                return
            }
            if (now - s.born > 40_000) return dropSpare("bad")
            var next = 100L
            val p = s.p
            if (p.playbackState == Player.STATE_READY) {
                if (s.able == 0L) s.able = now
                val t = old.currentPosition
                val lead = p.currentPosition - t
                val left = if (p.duration == C.TIME_UNSET) Long.MAX_VALUE else p.duration - t
                val rate = old.playbackParameters.speed
                if (left < 1_000) return dropSpare("bad") // it is shorter than where the viewer is
                if (!old.isPlaying) { // paused, starved or on its way to another second: it is taken over where it stands
                    if (abs(lead) <= if (old.playWhenReady) 300 else 40) return offer(s)
                    p.seekTo(t)
                } else if (lead < -150 || lead > s.lead * rate + 1_000) {
                    p.seekTo(minOf(t + (s.lead * rate).toLong(), if (left == Long.MAX_VALUE) left else p.duration - 500))
                    s.lead = minOf(8_000, s.lead * 17 / 10) // it was late: next time with more to spare
                } else if (p.totalBufferedDuration >= minOf(4_000, left - 600) || now - s.able > 5_000) {
                    val wait = (lead / rate).toLong() - 60 // the page's answer takes a moment
                    if (wait <= 10) return offer(s)
                    next = minOf(next, wait)
                }
            }
            main.postDelayed(this, next)
        }
    }

    private fun offer(s: Spare) {
        s.told = SystemClock.elapsedRealtime()
        val f = s.p.videoSize
        tell(
            s.id, "ready",
            status(s.p).put("w", (f.width * f.pixelWidthHeightRatio).roundToInt()).put("h", f.height).put("tracks", tracks(s.p.currentTracks)),
        )
        main.postDelayed(beside, 500)
    }

    private fun tell(id: Int, state: String, data: JSONObject = JSONObject()) {
        val b = browser ?: return
        if (!b.isDestroyed) b.evaluateJavascript("window.__mxv&&window.__mxv($id,'spare',${data.put("state", state)})") {}
    }

    /** [why]: the word for the page, when it waits for one. */
    private fun dropSpare(why: String? = null) {
        val s = spare ?: return
        spare = null
        load?.short = false
        main.removeCallbacks(beside)
        s.ear?.let { s.p.removeListener(it) }
        if (why != null && (s.told == 0L || s.next)) tell(s.id, why)
        main.post { // not from inside the player's own word
            s.p.release()
            (s.sv?.parent as? ViewGroup)?.removeView(s.sv)
        }
    }

    /** The ready one takes the place of what plays: its surface grows over the old one, which goes a moment later. */
    private fun take(a: MainActivity, s: Spare, o: JSONObject) {
        val old = player
        val under = surface
        spare = null
        main.removeCallbacks(beside)
        main.removeCallbacks(again)
        session = s.id
        url = s.url
        asHls = s.hls
        tries = 0
        stage = 0
        frames = -1
        movedAt = SystemClock.elapsedRealtime()
        smoothAt = movedAt
        fit = o.optString("fit").ifEmpty { "default" }
        part(o.optJSONObject("part"))
        zoom(o.optJSONObject("zoom"))
        old?.removeListener(listener)
        s.ear?.let { s.p.removeListener(it) }
        old?.volume = 0f
        val byHand = decoder == MxFfmpegVideo.NAME
        decoder = s.decoder
        surface = s.sv ?: under
        s.e.load.short = false
        s.e.load.far = 0
        s.p.volume = o.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1f)
        s.p.setPlaybackSpeed(o.optDouble("rate", 1.0).toFloat().coerceIn(0.25f, 4f))
        byPage = true
        try {
            own(s.e)
            s.p.playWhenReady = o.optBoolean("play", true)
        } finally {
            byPage = false
        }
        old?.playWhenReady = false
        ready = true
        if (s.sv == null) { // the decoder changes hands: the last picture stays on the screen till the new one draws
            old?.release()
            if (byHand) freshSurface(a) else s.p.setVideoSurfaceView(under)
            picture(s.p, true)
        } else {
            val f = s.p.videoSize
            vw = f.width
            vh = f.height
            par = if (decoder == MxFfmpegVideo.NAME) s.p.videoFormat?.pixelWidthHeightRatio ?: 1f else f.pixelWidthHeightRatio
            if (par <= 0) par = 1f
            layout()
        }
        surface?.keepScreenOn = s.p.playWhenReady
        send("tracks", tracks(s.p.currentTracks))
        main.removeCallbacks(tick)
        main.post(tick)
        if (!a.isTvBox) MxSession.open(a, s.p)
        pipUpdate()
        if (s.sv != null) main.postDelayed({
            old?.release()
            (under?.parent as? ViewGroup)?.removeView(under)
        }, 150)
    }

    // ------------------------------------------------------------------------------------------------ when it stands still

    private const val STUCK_MS = 4_000L
    private var frames = -1      // shown
    private var work = 0         // all the decoder has given, with those it hurries past on the way to the place
    private var movedAt = 0L     // when the picture (unseen: the time) last moved
    private var workAt = 0L
    private var smoothAt = 0L    // since when all has been well
    private var spot = 0L
    private var stage = 0        // what has been tried against a frozen picture
    private var tries = 0        // how many times in a row it was started again after an error

    /**
     * The time runs and the picture stands, or it "loads" for ever with enough loaded (a decoder the system took away
     * or that never woke): first the same place anew, then a new surface and decoder, then FFmpeg.
     */
    private fun watch(p: ExoPlayer) {
        val now = SystemClock.elapsedRealtime()
        val shown = seen && surface?.holder?.surface?.isValid == true && p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
        val c = p.videoDecoderCounters?.also { it.ensureUpdated() }
        val n = if (shown) c?.renderedOutputBufferCount ?: 0 else -1
        val w = c?.let { it.renderedOutputBufferCount + it.skippedOutputBufferCount + it.droppedBufferCount } ?: 0
        val at = p.currentPosition
        val held = p.playbackState == Player.STATE_BUFFERING && p.playWhenReady && p.totalBufferedDuration > 5_000 &&
            p.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
        val moved = if (shown) frames >= 0 && n != frames else at != spot
        if (w != work) workAt = now
        frames = n
        work = w
        spot = at
        // a picture often ends before the sound does
        if (!(p.isPlaying || held) || moved || (p.duration != C.TIME_UNSET && at > p.duration - 15_000)) {
            movedAt = now
            if (!p.isPlaying) smoothAt = now
            else if (now - smoothAt > 30_000) { stage = 0; tries = 0 }
            return
        }
        smoothAt = now
        if (now - maxOf(workAt, movedAt) < STUCK_MS && now - movedAt < 4 * STUCK_MS) return
        if (stage >= 3) return
        if (now - movedAt < STUCK_MS || stage >= 3) return
        movedAt = now
        stage++
        Log.w(TAG, "stands still at $at, decoder $decoder: try $stage")
        when (stage) {
            1 -> seekHere(p)
            2 -> restart(p, false)
            else -> if (canForce(p.videoFormat)) restart(p, true)
        }
    }

    private fun canForce(f: Format?): Boolean =
        renderers?.force == false && f != null && MxFfmpegVideo.codecOf(f.sampleMimeType, f.codecs) >= 0

    /** The same place with everything new: surface, decoder, connection; [soft]: with FFmpeg instead of the phone's decoder. */
    private fun restart(p: ExoPlayer, soft: Boolean) {
        val a = act?.get() ?: return
        if (soft) renderers?.force = true
        val at = p.currentPosition
        p.stop()
        freshSurface(a)
        quiet = true
        p.seekTo(at)
        quiet = false
        p.prepare()
    }

    private val again = Runnable { player?.let { if (session != 0) it.prepare() } }

    /**
     * Errors the viewer need not hear of: the phone's decoder failed (FFmpeg goes on), and, once it has played, a
     * connection lost in sleep, a decoder or the sound's output taken away: it goes on from the same place.
     */
    private fun recover(p: ExoPlayer, e: PlaybackException): Boolean {
        if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            p.seekToDefaultPosition()
            p.prepare()
            return true
        }
        val f = (e as? ExoPlaybackException)?.takeIf { it.type == ExoPlaybackException.TYPE_RENDERER }?.rendererFormat
        if (f != null && MimeTypes.isVideo(f.sampleMimeType) && canForce(f)) {
            Log.w(TAG, "decoder $decoder failed (${e.errorCodeName}): FFmpeg", e)
            restart(p, true)
            return true
        }
        // a phone just woken: the network comes in some seconds, TorrServer opens the release again
        val woken = doubtAt > 0 && SystemClock.elapsedRealtime() - doubtAt < 60_000
        val io = e.errorCode in 2000..2999
        val most = if (e.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS && !(woken && TORRENT.containsMatchIn(url))) 2 else 6
        // without a network nothing is counted: it is waited for (doubt() starts it then)
        val off = io && !MxNet.online
        if (!off && (!ready && !(woken && io) || tries >= most)) return false
        if (!off) tries++
        Log.w(TAG, "${e.errorCodeName}: again ($tries)", e)
        send("waiting")
        main.removeCallbacks(again)
        main.postDelayed(again, if (off) 5_000L else tries * 1000L)
        return true
    }

    private fun hide() {
        box?.visibility = View.GONE
        val a = act?.get() ?: return
        val web = browser?.getView() ?: return
        web.setBackgroundColor(ContextCompat.getColor(a, R.color.lampa_background))
        if (webBare) {
            web.background = webBackground
            webBackground = null
            webBare = false
        }
    }

    /**
     * Lampa's picture sizes: fit (default), stretch (fill), zoom by 15/34% (s115, s130, v115, v130), else crop. Fit and
     * crop go by the picture, not by the black bars the file has round it.
     */
    private fun layout() {
        val b = box ?: return
        val sv = surface ?: return
        val bw = b.width.toFloat()
        val bh = b.height.toFloat()
        if (bw <= 0 || bh <= 0) return
        val w0 = if (vw > 0) vw * par else 16f
        val h0 = if (vh > 0) vh.toFloat() else 9f
        val k = minOf(bw / w0, bh / h0)
        var w = w0 * k
        var h = h0 * k
        // from Android 7 on a surface is scaled and moved with its view: no new layout for every step of the fingers
        val own = zoom > 0
        val byView = own && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
        if (own && !byView) {
            w *= zoom
            h *= zoom
        }
        if (!own) when (fit) {
            "default", "" -> { val s = minOf(bw / (w * partW), bh / (h * partH)); w *= s; h *= s }
            "fill" -> { w = bw; h = bh }
            "s115" -> { w *= 1.15f; h *= 1.15f }
            "s130" -> { w *= 1.34f; h *= 1.34f }
            "v115" -> { w *= 1.01f; h *= 1.15f }
            "v130" -> { w *= 1.01f; h *= 1.34f }
            else -> { // the bars are measured a line short: a filled screen shows no thread of them
                val s = maxOf(bw / (w * if (partW < 1) partW - 0.016f else 1f), bh / (h * if (partH < 1) partH - 0.016f else 1f))
                w *= s
                h *= s
            }
        }
        sv.scaleX = if (byView) zoom else 1f
        sv.scaleY = sv.scaleX
        sv.translationX = if (own) moveX * bw else 0f
        sv.translationY = if (own) moveY * bh else 0f
        val lp = sv.layoutParams as FrameLayout.LayoutParams
        val nw = w.roundToInt()
        val nh = h.roundToInt()
        if (lp.width != nw || lp.height != nh) {
            lp.width = nw
            lp.height = nh
            lp.gravity = Gravity.CENTER
            sv.layoutParams = lp
        }
    }

    // ------------------------------------------------------------------------------------------------ to the page

    /** A button the page answers for (the next episode is its own). */
    internal fun ask(cmd: String) = send("cmd", JSONObject().put("name", cmd))

    private fun send(type: String, data: JSONObject? = null, any: Boolean = false) {
        val b = browser ?: return
        if (b.isDestroyed || (session == 0 && !any)) return
        b.evaluateJavascript("window.__mxv&&window.__mxv($session,'$type',${data ?: "{}"})") {}
    }

    private fun status(p: ExoPlayer): JSONObject {
        val d = p.duration
        return JSONObject()
            .put("t", p.currentPosition / 1000.0)
            .put("d", if (d == C.TIME_UNSET) 0.0 else d / 1000.0)
            .put("b", p.bufferedPosition / 1000.0)
            .put("p", !p.playWhenReady)
            .put("live", p.isCurrentMediaItemLive)
            .put("w", (vw * par).roundToInt())
            .put("h", vh)
    }

    private val tick = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (session == 0) return
            send("time", status(p))
            if (p.playbackState == Player.STATE_BUFFERING || p.totalBufferedDuration < 15_000) httpFactory?.cut()
            watch(p)
            main.postDelayed(this, 250)
        }
    }

    private fun tracks(t: Tracks): JSONObject {
        val audio = JSONArray()
        val text = JSONArray()
        var hdr = ""
        t.groups.forEachIndexed { gi, g ->
            for (ti in 0 until g.length) {
                val f = g.getTrackFormat(ti)
                val o = JSONObject().put("g", gi).put("i", ti).put("lang", f.language ?: "").put("label", f.label ?: "")
                    .put("on", g.isTrackSelected(ti)).put("ok", g.isTrackSupported(ti))
                when (g.type) {
                    C.TRACK_TYPE_AUDIO -> audio.put(o.put("ch", maxOf(0, f.channelCount)).put("codec", codecName(f.sampleMimeType)))
                    C.TRACK_TYPE_TEXT -> text.put(o.put("codec", f.sampleMimeType ?: ""))
                    C.TRACK_TYPE_VIDEO -> if (g.isTrackSelected(ti)) hdr = hdrOf(f)
                }
            }
        }
        return JSONObject().put("audio", audio).put("text", text).put("hdr", hdr)
    }

    private fun codecName(mime: String?): String = when (mime) {
        null -> ""
        MimeTypes.AUDIO_AC3 -> "AC3"
        MimeTypes.AUDIO_E_AC3 -> "E-AC3"
        MimeTypes.AUDIO_E_AC3_JOC -> "E-AC3 Atmos"
        MimeTypes.AUDIO_AC4 -> "AC4"
        MimeTypes.AUDIO_DTS -> "DTS"
        MimeTypes.AUDIO_DTS_HD -> "DTS-HD"
        MimeTypes.AUDIO_DTS_EXPRESS -> "DTS Express"
        MimeTypes.AUDIO_TRUEHD -> "TrueHD"
        MimeTypes.AUDIO_AAC -> "AAC"
        MimeTypes.AUDIO_MPEG, MimeTypes.AUDIO_MPEG_L2 -> "MP3"
        MimeTypes.AUDIO_OPUS -> "Opus"
        MimeTypes.AUDIO_FLAC -> "FLAC"
        MimeTypes.AUDIO_VORBIS -> "Vorbis"
        MimeTypes.AUDIO_RAW -> "PCM"
        else -> mime.substringAfter('/').uppercase()
    }

    private fun hdrOf(f: Format): String {
        val codecs = f.codecs ?: ""
        if (f.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION || DV.any { codecs.startsWith(it) }) return "Dolby Vision"
        // an MKV gives the colours only from its own header, and many have none there: the stream's SPS then says
        val transfer = f.colorInfo?.colorTransfer?.takeIf { it != Format.NO_VALUE } ?: spsTransfer(f)
        return when (transfer) {
            C.COLOR_TRANSFER_ST2084 -> "HDR10"
            C.COLOR_TRANSFER_HLG -> "HLG"
            else -> ""
        }
    }

    /** The transfer an HEVC stream's SPS gives: the extractors put it in the format, after a start code. */
    private fun spsTransfer(f: Format): Int {
        if (f.sampleMimeType != MimeTypes.VIDEO_H265) return Format.NO_VALUE
        for (b in f.initializationData) {
            val prefix = BooleanArray(3)
            var at = NalUnitUtil.findNalUnit(b, 0, b.size, prefix)
            while (at + 3 < b.size) {
                val next = NalUnitUtil.findNalUnit(b, at + 3, b.size, prefix)
                if (NalUnitUtil.getH265NalUnitType(b, at) == 33) {
                    return try { NalUnitUtil.parseH265SpsNalUnit(b, at + 3, next).colorTransfer } catch (e: Exception) { Format.NO_VALUE }
                }
                at = next
            }
        }
        return Format.NO_VALUE
    }

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            val p = player ?: return
            when (state) {
                Player.STATE_BUFFERING -> send("waiting")
                Player.STATE_READY -> {
                    if (!ready) {
                        ready = true
                        send("ready", status(p).put("tracks", tracks(p.currentTracks)))
                    }
                    send("canplay")
                }
                Player.STATE_ENDED -> send("ended")
                Player.STATE_IDLE -> Unit
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            send(if (playWhenReady) "play" else "pause", JSONObject().put("page", byPage).put("reason", reason))
            pipUpdate()
            MxSession.update()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) send("playing")
            surface?.keepScreenOn = isPlaying
            MxSession.update()
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK && !quiet) player?.let { send("seeked", status(it)) }
            MxSession.update()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width <= 0 || videoSize.height <= 0) return
            vw = videoSize.width
            vh = videoSize.height
            // FFmpeg's renderer doesn't say it: the file does (old films' pixels are not square)
            val ratio = if (decoder == MxFfmpegVideo.NAME) player?.videoFormat?.pixelWidthHeightRatio ?: 1f else videoSize.pixelWidthHeightRatio
            par = if (ratio > 0) ratio else 1f
            layout()
            send("size", JSONObject().put("w", (vw * par).roundToInt()).put("h", vh))
            pipUpdate()
        }

        override fun onTracksChanged(tracks: Tracks) {
            send("tracks", tracks(tracks))
            // a picture neither the phone nor FFmpeg can decode: only its sound would play, over a black screen
            if (!ready && tracks.containsType(C.TRACK_TYPE_VIDEO) && !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO, true)) {
                player?.stop()
                val code = PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
                send("error", JSONObject().put("code", code).put("name", PlaybackException.getErrorCodeName(code)).put("ready", false))
            }
        }

        override fun onCues(cueGroup: CueGroup) {
            send("cues", JSONObject().put("text", cueGroup.cues.mapNotNull { it.text?.toString() }.joinToString("\n")))
        }

        override fun onPlayerError(error: PlaybackException) {
            val p = player
            val unknown = error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
            if (p != null && !ready && !asHls && unknown) {
                // a playlist behind a link without .m3u8 (proxies): once more as HLS
                asHls = true
                p.setMediaItem(item(url, "hls"))
                p.prepare()
                return
            }
            if (p != null && session != 0 && recover(p, error)) return
            Log.w(TAG, "error ${error.errorCodeName}", error)
            send("error", JSONObject().put("code", error.errorCode).put("name", error.errorCodeName).put("message", error.message ?: "").put("ready", ready))
        }
    }

    // ------------------------------------------------------------------------------------------------ the small window

    private fun canPip(): Boolean {
        val a = act?.get() ?: return false
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && a.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    }

    /** From the player's button: the native video, or the page's own (the page then shows only its picture). */
    internal fun enterPip(): Boolean {
        val a = act?.get() ?: return false
        if (!canPip()) return false
        return try {
            a.enterPictureInPictureMode(pipParams(a))
        } catch (e: Exception) {
            Log.w(TAG, "pip", e)
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun pipParams(a: MainActivity): PictureInPictureParams {
        val w = if (vw > 0) (vw * par).roundToInt() else 16
        val h = if (vh > 0) vh else 9
        val r = w.toDouble() / h
        // the system takes 1:2.39 .. 2.39:1
        val ratio = when {
            r > 2.39 -> Rational(239, 100)
            r < 1 / 2.39 -> Rational(100, 239)
            else -> Rational(w, h)
        }
        val playing = session != 0 && player?.playWhenReady == true
        val b = PictureInPictureParams.Builder().setAspectRatio(ratio)
        if (session != 0) b.setActions(pipActions(a, playing))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) b.setAutoEnterEnabled(playing).setSeamlessResizeEnabled(true)
        return b.build()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun pipActions(a: MainActivity, playing: Boolean): List<RemoteAction> {
        fun action(cmd: String, icon: Int, title: String, code: Int): RemoteAction {
            val i = Intent(ACTION_PIP).setPackage(a.packageName).putExtra("cmd", cmd)
            val pi = PendingIntent.getBroadcast(a, code, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            return RemoteAction(Icon.createWithResource(a, icon), title, title, pi)
        }
        return listOf(
            action("back", R.drawable.ic_mx_pip_back, "Назад на 10 секунд", 31),
            if (playing) action("pause", R.drawable.ic_mx_pip_pause, "Пауза", 32) else action("play", R.drawable.ic_mx_pip_play, "Смотреть", 33),
            action("fwd", R.drawable.ic_mx_pip_fwd, "Вперёд на 10 секунд", 34),
        )
    }

    /** The small window's shape and buttons follow the video; Android 12+ also learns whether Home should open it. */
    private fun pipUpdate() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val a = act?.get() ?: return
        if (!canPip()) return
        val key = "$session:$vw:$vh:${player?.playWhenReady}"
        if (key == pipKey) return
        pipKey = key
        try {
            a.setPictureInPictureParams(pipParams(a))
        } catch (e: Exception) {
            Log.w(TAG, "pip params", e)
        }
    }
}

/** window.MovixioVideo: the page's calls come on the WebView's own thread, the player lives on the main one. */
internal object MxVideoJs {
    @JavascriptInterface
    fun caps(): String = MxPlayer.caps()

    @JavascriptInterface
    fun open(json: String) {
        Handler(Looper.getMainLooper()).post {
            try {
                MxPlayer.open(JSONObject(json))
            } catch (e: Exception) {
                Log.w("MxPlayer", "open", e)
            }
        }
    }

    /** Another link of what plays, loaded beside it: MxPlayer.spare. */
    @JavascriptInterface
    fun spare(json: String) {
        Handler(Looper.getMainLooper()).post {
            try {
                MxPlayer.spare(JSONObject(json))
            } catch (e: Exception) {
                Log.w("MxPlayer", "spare", e)
            }
        }
    }

    @JavascriptInterface
    fun unspare(id: Int) = MxPlayer.unspare(id)

    @JavascriptInterface
    fun play(id: Int) = MxPlayer.on(id) { it.play() }

    @JavascriptInterface
    fun pause(id: Int) = MxPlayer.on(id) { it.pause() }

    @JavascriptInterface
    fun seek(id: Int, sec: Double) = MxPlayer.on(id) { it.seekTo((sec * 1000).toLong().coerceAtLeast(0L)) }

    @JavascriptInterface
    fun rate(id: Int, r: Double) = MxPlayer.on(id) { it.setPlaybackSpeed(r.toFloat().coerceIn(0.25f, 4f)) }

    @JavascriptInterface
    fun volume(id: Int, v: Double) = MxPlayer.on(id) { it.volume = v.toFloat().coerceIn(0f, 1f) }

    @JavascriptInterface
    fun fit(id: Int, mode: String) = MxPlayer.fit(id, mode)

    @JavascriptInterface
    fun peek(id: Int) = MxPlayer.peek(id)

    @JavascriptInterface
    fun part(id: Int, w: Double, h: Double, smooth: Boolean) = MxPlayer.part(id, w.toFloat(), h.toFloat(), smooth)

    @JavascriptInterface
    fun zoom(id: Int, z: Double, x: Double, y: Double, ms: Int) = MxPlayer.zoom(id, z.toFloat(), x.toFloat(), y.toFloat(), ms.toLong())

    @JavascriptInterface
    fun audio(id: Int, g: Int, i: Int) = MxPlayer.audio(id, g, i)

    @JavascriptInterface
    fun text(id: Int, g: Int, i: Int) = MxPlayer.text(id, g, i)

    @JavascriptInterface
    fun close(id: Int) = MxPlayer.close(id)

    /** The app was taken from memory (or the page's process died) with the player open. Told once. */
    @JavascriptInterface
    fun revived(): Boolean = MxPlayer.wasOpen()

    @JavascriptInterface
    fun about(json: String) {
        Handler(Looper.getMainLooper()).post {
            try {
                val o = JSONObject(json)
                MxSession.about(o.optString("title"), o.optString("sub"), o.optString("art"), o.optBoolean("next"))
            } catch (e: Exception) {
                Log.w("MxPlayer", "about", e)
            }
        }
    }

    @JavascriptInterface
    fun pip(): Boolean {
        Handler(Looper.getMainLooper()).post { MxPlayer.enterPip() }
        return true
    }
}
