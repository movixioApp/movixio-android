package top.rootu.lampa.movixio

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.mediarouter.app.MediaRouteChooserDialog
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.Cast
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaQueueItem
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.CastState
import com.google.android.gms.cast.framework.CastStateListener
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.CastMediaOptions
import com.google.android.gms.cast.framework.media.NotificationOptions
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.images.WebImage
import org.json.JSONArray
import org.json.JSONObject
import top.rootu.lampa.MainActivity
import top.rootu.lampa.browser.Browser
import java.lang.ref.WeakReference

/** The Cast framework's settings: Google's Default Media Receiver (the page's Web Sender used it too) and a notification with the controls while it plays. */
class MxCastOptions : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions {
        val note = NotificationOptions.Builder().setTargetActivityClassName(MainActivity::class.java.name).build()
        return CastOptions.Builder()
            .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
            .setCastMediaOptions(CastMediaOptions.Builder().setNotificationOptions(note).build())
            .setStopReceiverApplicationWhenEndingSession(true)
            .build()
    }

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

/**
 * Chromecast from the app. Android's WebView has no Cast; Google Play services' framework does. The page's player-ui
 * (lampa/cast-native.ts) builds the Web Sender's objects that lampa/cast.ts uses on top of window.MovixioCast, so the
 * same code drives a receiver from Chrome and from the app: the device list, the queue of episodes, the controls.
 * Events go to the page as window.__mxc(type, data).
 */
@SuppressLint("StaticFieldLeak") // the activity's browser, let go in detach()
object MxCast {
    private const val TAG = "MxCast"

    private val main = Handler(Looper.getMainLooper())
    private var act: WeakReference<MainActivity>? = null
    private var browser: Browser? = null
    private var ctx: CastContext? = null
    private var starting = false
    private var cast: CastSession? = null
    private var client: RemoteMediaClient? = null
    private var chooser: MediaRouteChooserDialog? = null

    @Volatile
    private var usable = false

    @Volatile
    private var castState = "NO_DEVICES_AVAILABLE"

    @Volatile
    private var sessionState = "NO_SESSION"

    @Volatile
    private var device = ""

    // the device search: while the player is open in the page and the app is seen (as a cast button on screen does)
    private var wantScan = false
    private var seen = false
    private var scanning = false
    private val router = object : MediaRouter.Callback() {}
    private val life = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            seen = true
            scan()
        }

        override fun onStop(owner: LifecycleOwner) {
            seen = false
            scan()
        }
    }

    fun attach(a: MainActivity, b: Browser) {
        act = WeakReference(a)
        browser = b
        usable = try {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(a) == ConnectionResult.SUCCESS
        } catch (_: Throwable) {
            false
        }
        if (!usable) return // no Google Play services (Huawei and the like): no Cast, the page shows no button
        b.addJavascriptInterface(MxCastJs, "MovixioCast")
        a.lifecycle.addObserver(life)
        start(a)
    }

    fun detach(a: MainActivity) {
        if (act?.get() !== a) return
        wantScan = false
        scan()
        a.lifecycle.removeObserver(life)
        chooser?.dismiss()
        chooser = null
        unbind()
        ctx?.let {
            it.removeCastStateListener(castListener)
            it.sessionManager.removeSessionManagerListener(sessions, CastSession::class.java)
        }
        ctx = null
        browser = null
        act = null
    }

    private fun start(a: Context) {
        if (ctx != null || starting) return
        starting = true
        try {
            CastContext.getSharedInstance(a.applicationContext, ContextCompat.getMainExecutor(a))
                .addOnSuccessListener { c ->
                    starting = false
                    if (act == null) return@addOnSuccessListener
                    ctx = c
                    c.addCastStateListener(castListener)
                    c.sessionManager.addSessionManagerListener(sessions, CastSession::class.java)
                    castState = name(c.castState)
                    // a session from before (the page was loaded again, or the app came back)
                    c.sessionManager.currentCastSession?.takeIf { it.isConnected }?.let {
                        bind(it)
                        sessionState = "SESSION_RESUMED"
                    }
                    state()
                    scan()
                    media()
                }
                .addOnFailureListener { e ->
                    starting = false
                    usable = false
                    Log.w(TAG, "cast", e)
                }
        } catch (e: Throwable) {
            starting = false
            usable = false
            Log.w(TAG, "cast", e)
        }
    }

    private fun name(s: Int) = when (s) {
        CastState.NOT_CONNECTED -> "NOT_CONNECTED"
        CastState.CONNECTING -> "CONNECTING"
        CastState.CONNECTED -> "CONNECTED"
        else -> "NO_DEVICES_AVAILABLE"
    }

    private val castListener = CastStateListener { s ->
        castState = name(s)
        state()
    }

    private val sessions = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(s: CastSession) = session("SESSION_STARTING", null)
        override fun onSessionStarted(s: CastSession, id: String) = session("SESSION_STARTED", s)
        override fun onSessionStartFailed(s: CastSession, error: Int) = session("SESSION_START_FAILED", null)
        override fun onSessionEnding(s: CastSession) = session("SESSION_ENDING", null)
        override fun onSessionEnded(s: CastSession, error: Int) = session("SESSION_ENDED", null)
        override fun onSessionResuming(s: CastSession, id: String) = Unit
        override fun onSessionResumed(s: CastSession, wasSuspended: Boolean) = session("SESSION_RESUMED", s)
        override fun onSessionResumeFailed(s: CastSession, error: Int) = session("SESSION_ENDED", null)
        override fun onSessionSuspended(s: CastSession, reason: Int) = Unit
    }

    private fun session(st: String, s: CastSession?) {
        if (s != null) bind(s) else if (st == "SESSION_ENDED" || st == "SESSION_START_FAILED") unbind()
        sessionState = st
        state()
        if (s != null) media()
    }

    private val volume = object : Cast.Listener() {
        override fun onVolumeChanged() = media()
    }

    private val mediaCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() = media()
        override fun onMetadataUpdated() = media()
        override fun onQueueStatusUpdated() = media()
    }

    private val progress = RemoteMediaClient.ProgressListener { _, _ -> media() }

    private fun bind(s: CastSession) {
        if (cast === s) return
        unbind()
        cast = s
        device = s.castDevice?.friendlyName ?: ""
        s.addCastListener(volume)
        client = s.remoteMediaClient?.also {
            it.registerCallback(mediaCallback)
            it.addProgressListener(progress, 1000)
        }
    }

    private fun unbind() {
        cast?.removeCastListener(volume)
        client?.let {
            it.unregisterCallback(mediaCallback)
            it.removeProgressListener(progress)
        }
        cast = null
        client = null
        device = ""
    }

    private fun scan() {
        val a = act?.get() ?: return
        val sel = ctx?.mergedSelector ?: return
        val on = wantScan && seen
        if (on == scanning) return
        try {
            val r = MediaRouter.getInstance(a)
            if (on) r.addCallback(sel, router, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY) else r.removeCallback(router)
            scanning = on
        } catch (e: Throwable) {
            Log.w(TAG, "scan", e)
        }
    }

    // ------------------------------------------------------------------------------------------------ to the page

    internal fun stateJson(): JSONObject = JSONObject().put("cast", castState).put("session", sessionState).put("device", device)

    private fun state() = send("state", stateJson())

    /** The receiver's item, where it is, how it plays (as the Web Sender's RemotePlayer has them), its volume. */
    private fun media() {
        val c = client
        val st = c?.mediaStatus
        val o = JSONObject()
        if (c == null || st == null) {
            o.put("has", false)
        } else {
            o.put("has", true)
            o.put(
                "state",
                when (st.playerState) {
                    MediaStatus.PLAYER_STATE_PLAYING -> "PLAYING"
                    MediaStatus.PLAYER_STATE_PAUSED -> "PAUSED"
                    MediaStatus.PLAYER_STATE_BUFFERING, MediaStatus.PLAYER_STATE_LOADING -> "BUFFERING"
                    else -> "IDLE"
                },
            )
            o.put(
                "idle",
                when (st.idleReason) {
                    MediaStatus.IDLE_REASON_FINISHED -> "FINISHED"
                    MediaStatus.IDLE_REASON_CANCELED -> "CANCELLED"
                    MediaStatus.IDLE_REASON_INTERRUPTED -> "INTERRUPTED"
                    MediaStatus.IDLE_REASON_ERROR -> "ERROR"
                    else -> ""
                },
            )
            o.put("time", c.approximateStreamPosition / 1000.0)
            o.put("duration", maxOf(0L, c.streamDuration) / 1000.0)
            c.mediaInfo?.let { mi ->
                o.put("url", mi.contentUrl ?: mi.contentId ?: "")
                mi.customData?.let { o.put("custom", it) }
            }
        }
        cast?.let { s ->
            try {
                o.put("volume", s.volume)
                o.put("muted", s.isMute)
            } catch (_: Throwable) {
            }
        }
        send("media", o)
    }

    private fun result(cb: Int, ok: Boolean, code: Int) = send("result", JSONObject().put("cb", cb).put("ok", ok).put("code", code))

    private fun send(type: String, data: JSONObject) {
        val b = browser ?: return
        main.post {
            if (browser !== b || b.isDestroyed) return@post
            b.evaluateJavascript("window.__mxc&&window.__mxc('$type',$data)") {}
        }
    }

    // ------------------------------------------------------------------------------------------------ the page's calls

    internal fun available() = usable

    internal fun discover(on: Boolean) = main.post {
        wantScan = on
        scan()
    }

    /** The device list (the framework's own dialog); "picked" tells the page whether one was chosen. */
    internal fun pick() = main.post {
        val a = act?.get()
        val c = ctx
        val sel = c?.mergedSelector
        if (a == null || sel == null || a.isFinishing) {
            send("picked", JSONObject().put("ok", false))
            return@post
        }
        chooser?.dismiss()
        val d = MediaRouteChooserDialog(a)
        d.routeSelector = sel
        d.setOnDismissListener {
            if (chooser === d) chooser = null
            val r = try {
                MediaRouter.getInstance(a).selectedRoute
            } catch (_: Throwable) {
                null
            }
            send("picked", JSONObject().put("ok", r != null && !r.isDefault && r.matchesSelector(sel)))
        }
        chooser = d
        d.show()
    }

    internal fun end(stop: Boolean) = main.post { ctx?.sessionManager?.endCurrentSession(stop) }

    /** Items to play: one (load) or a queue that goes on by itself (queue: true, from items[start]). */
    internal fun load(o: JSONObject, cb: Int) = main.post {
        val c = client
        val arr = o.optJSONArray("items") ?: JSONArray()
        val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        if (c == null || items.isEmpty()) {
            result(cb, false, -1)
            return@post
        }
        try {
            val pending = if (o.optBoolean("queue")) {
                val at = o.optInt("start").coerceIn(0, items.size - 1)
                @Suppress("DEPRECATION")
                c.queueLoad(items.map(::queueItem).toTypedArray(), at, MediaStatus.REPEAT_MODE_REPEAT_OFF, millis(items[at]), null)
            } else {
                val it = items[0]
                c.load(MediaLoadRequestData.Builder().setMediaInfo(info(it)).setAutoplay(it.optBoolean("autoplay", true)).setCurrentTime(millis(it)).build())
            }
            pending.setResultCallback { r -> result(cb, r.status.isSuccess, r.status.statusCode) }
        } catch (e: Throwable) {
            Log.w(TAG, "load", e)
            result(cb, false, -2)
        }
    }

    internal fun append(o: JSONObject, cb: Int) = main.post {
        val c = client
        if (c == null) {
            result(cb, false, -1)
            return@post
        }
        try {
            c.queueAppendItem(queueItem(o), null).setResultCallback { r -> result(cb, r.status.isSuccess, r.status.statusCode) }
        } catch (e: Throwable) {
            Log.w(TAG, "append", e)
            result(cb, false, -2)
        }
    }

    internal fun toggle() = main.post { client?.togglePlayback() }

    internal fun seek(sec: Double) = main.post {
        client?.seek(MediaSeekOptions.Builder().setPosition((sec.coerceAtLeast(0.0) * 1000).toLong()).build())
    }

    /** The device's volume, as the Web Sender's controller sets it. */
    internal fun volume(v: Double) = main.post {
        try {
            cast?.volume = v.coerceIn(0.0, 1.0)
        } catch (e: Throwable) {
            Log.w(TAG, "volume", e)
        }
    }

    internal fun mute(m: Boolean) = main.post {
        try {
            cast?.isMute = m
        } catch (e: Throwable) {
            Log.w(TAG, "mute", e)
        }
    }

    private fun millis(o: JSONObject) = (o.optDouble("start", 0.0).coerceAtLeast(0.0) * 1000).toLong()

    private fun queueItem(o: JSONObject): MediaQueueItem = MediaQueueItem.Builder(info(o))
        .setAutoplay(o.optBoolean("autoplay", true))
        .setPreloadTime(o.optDouble("preload", 0.0).coerceAtLeast(0.0))
        .setStartTime(o.optDouble("start", 0.0).coerceAtLeast(0.0))
        .build()

    private fun info(o: JSONObject): MediaInfo {
        val url = o.optString("url")
        val m = o.optJSONObject("meta") ?: JSONObject()
        val kind = m.optString("kind")
        val md = MediaMetadata(
            when (kind) {
                "tv" -> MediaMetadata.MEDIA_TYPE_TV_SHOW
                "movie" -> MediaMetadata.MEDIA_TYPE_MOVIE
                else -> MediaMetadata.MEDIA_TYPE_GENERIC
            },
        )
        m.optString("title").takeIf { it.isNotEmpty() }?.let { md.putString(MediaMetadata.KEY_TITLE, it) }
        if (kind == "tv") {
            m.optString("series").takeIf { it.isNotEmpty() }?.let { md.putString(MediaMetadata.KEY_SERIES_TITLE, it) }
            m.optInt("season").takeIf { it > 0 }?.let { md.putInt(MediaMetadata.KEY_SEASON_NUMBER, it) }
            m.optInt("episode").takeIf { it > 0 }?.let { md.putInt(MediaMetadata.KEY_EPISODE_NUMBER, it) }
        }
        m.optJSONArray("images")?.let { a ->
            for (i in 0 until a.length()) a.optString(i).takeIf { it.startsWith("http") }?.let { md.addImage(WebImage(Uri.parse(it))) }
        }
        val b = MediaInfo.Builder(url)
            .setContentUrl(url)
            .setContentType(o.optString("type").ifEmpty { "video/mp4" })
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setMetadata(md)
        o.optString("seg").takeIf { it.isNotEmpty() }?.let { b.setHlsSegmentFormat(it) }
        o.optString("vseg").takeIf { it.isNotEmpty() }?.let { b.setHlsVideoSegmentFormat(it) }
        o.optJSONObject("custom")?.let { b.setCustomData(it) }
        return b.build()
    }
}

internal object MxCastJs {
    @JavascriptInterface
    fun available(): Boolean = MxCast.available()

    @JavascriptInterface
    fun state(): String = MxCast.stateJson().toString()

    @JavascriptInterface
    fun discover(on: Boolean) {
        MxCast.discover(on)
    }

    @JavascriptInterface
    fun pick() {
        MxCast.pick()
    }

    @JavascriptInterface
    fun end(stop: Boolean) {
        MxCast.end(stop)
    }

    @JavascriptInterface
    fun load(json: String, cb: Int) {
        try {
            MxCast.load(JSONObject(json), cb)
        } catch (e: Exception) {
            Log.w("MxCast", "load", e)
        }
    }

    @JavascriptInterface
    fun append(json: String, cb: Int) {
        try {
            MxCast.append(JSONObject(json), cb)
        } catch (e: Exception) {
            Log.w("MxCast", "append", e)
        }
    }

    @JavascriptInterface
    fun toggle() {
        MxCast.toggle()
    }

    @JavascriptInterface
    fun seek(sec: Double) {
        MxCast.seek(sec)
    }

    @JavascriptInterface
    fun volume(v: Double) {
        MxCast.volume(v)
    }

    @JavascriptInterface
    fun mute(m: Boolean) {
        MxCast.mute(m)
    }
}
