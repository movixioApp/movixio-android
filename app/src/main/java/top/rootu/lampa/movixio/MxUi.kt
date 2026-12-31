package top.rootu.lampa.movixio

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import android.util.Log
import top.rootu.lampa.BuildConfig
import top.rootu.lampa.MainActivity
import top.rootu.lampa.R
import top.rootu.lampa.browser.Browser
import top.rootu.lampa.helpers.hideSystemUI
import top.rootu.lampa.helpers.isTvBox
import top.rootu.lampa.helpers.showSystemUI
import java.io.File
import java.lang.ref.WeakReference

/**
 * The app around the page: system bars over the page (our layout) or in its colour (any other),
 * full screen only while the player is open, the bridge, the /__mx/ files, the offline start.
 */
@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
object MxUi {
    private const val BAR = 0xFF09080D.toInt() // the page's (--mxu-bg, --mx-bg)
    private val main = Handler(Looper.getMainLooper())
    private var current: WeakReference<MainActivity>? = null
    private var listening = false

    @Volatile
    var immersive = false
        private set
    private var docStartView: WeakReference<WebView>? = null // the WebView that has the start script
    private val docStart: Boolean get() = docStartView?.get() != null
    private var offlineShown = false

    // ------------------------------------------------------------------------------------------------ bars

    private fun root(a: MainActivity): View? =
        (a.findViewById<ViewGroup>(android.R.id.content))?.getChildAt(0)

    // Our phone layout draws under the bars and keeps clear of them itself, as in the iPhone's home-screen app. Any other
    // page (Lampa's own look, the offline page) stands below them, on its own colour. The page's script tells which.
    private var ours: Boolean? = null
    private var tint = BAR
    private var told: Insets? = null

    /** The page has our phone layout (what it was last time, until it says so itself). */
    fun ours(a: MainActivity): Boolean =
        ours ?: a.getSharedPreferences("movixio", Context.MODE_PRIVATE).getBoolean("edge", MainActivity.LAMPA_URL == BuildConfig.defaultAppUrl).also { ours = it }

    /** Status and navigation bars as they should be now (call after setContentView and on every resume). */
    fun bars(a: MainActivity) {
        val root = root(a) ?: return
        val tv = a.isTvBox
        // Lampa for any server is full screen, as its app always was; with our layout it has the phone's bars
        val full = tv || immersive || (!BuildConfig.MOVIXIO && !ours(a))
        if (!tv) {
            WindowCompat.setDecorFitsSystemWindows(a.window, false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) { // under the camera as well: a black strip otherwise
                val lp = a.window.attributes
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                if (lp.layoutInDisplayCutoutMode != mode) {
                    lp.layoutInDisplayCutoutMode = mode
                    a.window.attributes = lp
                }
            }
        }
        if (full) {
            a.hideSystemUI()
        } else {
            a.window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN) // the theme is full screen for TVs
            @Suppress("DEPRECATION")
            a.window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION) // hideSystemUI's
            @Suppress("DEPRECATION")
            a.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) // the keyboard's height, on old phones too
            val c = a.resources.configuration
            // a phone on its side has no height to spare: no status bar there, as on the iPhone
            val low = ours(a) && c.orientation == Configuration.ORIENTATION_LANDSCAPE && c.screenHeightDp < 480 &&
                !(Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && a.isInMultiWindowMode)
            a.window.statusBarColor = Color.TRANSPARENT
            WindowInsetsControllerCompat(a.window, a.window.decorView).apply {
                if (low) {
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    show(WindowInsetsCompat.Type.navigationBars())
                    hide(WindowInsetsCompat.Type.statusBars())
                } else {
                    a.showSystemUI()
                }
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        }
        root.setBackgroundColor(if (ours(a)) BAR else tint)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            if (tv || immersive) {
                v.setPadding(0, 0, 0, 0)
                shade(v, 0)
                insets
            } else {
                val under = ours(a)
                val b = insets.getInsets(
                    if (full) WindowInsetsCompat.Type.displayCutout()
                    else WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
                )
                val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                v.setPadding(b.left, if (under) 0 else b.top, b.right, maxOf(if (under) 0 else b.bottom, ime))
                if (!full) {
                    // the gesture line lies on the page; the three buttons need something darker under them
                    val buttons = b.bottom > 36 * a.resources.displayMetrics.density
                    a.window.navigationBarColor = if (!under) tint else if (buttons) BAR and 0xB3FFFFFF.toInt() else Color.TRANSPARENT
                }
                shade(v, if (under) b.top else 0)
                // the menu's round button (Movixio Плеер): not on the page's tabs
                val tabs = under && a.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
                v.findViewById<View>(R.id.fab)?.translationY =
                    if (under) -(b.bottom + if (tabs) 76 * a.resources.displayMetrics.density else 0f) else 0f
                val page = if (under) Insets.of(0, b.top, 0, if (ime > 0) 0 else b.bottom) else Insets.NONE
                tell(page)
                // the same for env(safe-area-inset-*) (the player's rules), and nothing for a page that stands below the
                // bars: it would keep clear of them twice. Zeroes, not CONSUMED: those reach the WebView and take back
                // what it was told while the player was full screen
                WindowInsetsCompat.Builder(insets)
                    .setInsets(WindowInsetsCompat.Type.systemBars(), page)
                    .setInsets(WindowInsetsCompat.Type.displayCutout(), if (under) Insets.of(0, minOf(page.top, insets.displayCutout?.safeInsetTop ?: 0), 0, 0) else Insets.NONE)
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.NONE)
                    .setDisplayCutout(if (under && b.left == 0 && b.right == 0) insets.displayCutout else null)
                    .build()
            }
        }
        ViewCompat.requestApplyInsets(root)
    }

    /** The clock and the signs stay readable on a light picture. */
    private fun shade(v: View, top: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        v.foreground = if (top == 0) null else LayerDrawable(
            arrayOf(GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(BAR and 0x8CFFFFFF.toInt(), BAR and 0x00FFFFFF))),
        ).apply {
            setLayerGravity(0, Gravity.TOP)
            setLayerHeight(0, top * 3 / 2)
        }
    }

    /** What the page keeps clear of, by our layout's own names (movixio-ui's phone.css, player-ui's dl.css). */
    private fun tell(i: Insets) {
        if (i == told) return
        told = i
        page?.get()?.evaluateJavascript(
            "(function(t,b){var s=document.body&&document.body.style,k=window.devicePixelRatio||1;if(!s)return;" +
                "function p(n,v){if(v)s.setProperty(n,(v/k).toFixed(2)+'px');else s.removeProperty(n)}" +
                "p('--mxu-safe-top',t);p('--mx-top',t);p('--mxu-safe-bottom',b);p('--mx-bottom',b)})(${i.top},${i.bottom})",
        ) {}
    }

    private var page: WeakReference<Browser>? = null

    /** Before the first page load, on a phone: the page says what it is. */
    fun watch(a: MainActivity, b: Browser) {
        if (a.isTvBox) return
        page = WeakReference(b)
        b.addJavascriptInterface(object {
            @JavascriptInterface
            fun page(under: Boolean, film: Boolean, color: String) {
                main.post { seen(a, under, film, color) }
            }
        }, "MovixioEdge")
    }

    private fun seen(a: MainActivity, under: Boolean, film: Boolean, color: String) {
        if (a.isFinishing || a.isDestroyed) return
        ours = under
        a.getSharedPreferences("movixio", Context.MODE_PRIVATE).edit().putBoolean("edge", under).apply()
        try {
            tint = Color.parseColor(color)
        } catch (_: Exception) {
        }
        told = null // a new page knows nothing yet
        if (!BuildConfig.MOVIXIO) {
            if (!turns) setImmersive(a, film) // our player says it itself
            if (under) a.hideFab() // our layout has the app's menu in its settings
        }
        bars(a)
    }

    /** Movixio Плеер: another server. Nothing known of the last one's page goes for the new one's. */
    fun moved(a: MainActivity) {
        Mx.moved()
        ours = null
        tint = BAR
        a.getSharedPreferences("movixio", Context.MODE_PRIVATE).edit().remove("edge").apply()
    }

    /**
     * Our layout or not, a film or not, and the page's colour: told at once and on every change. A page still loading is
     * not called foreign for the first seconds: the bars would jump on every start.
     */
    fun look(b: Browser?) {
        if (page?.get() != null) b?.evaluateJavascript(LOOK) {}
        if (!BuildConfig.MOVIXIO) b?.evaluateJavascript(PLAYER) {}
    }

    /**
     * Movixio Плеер at a Lampa without our player: the app's own copy of it (assets/mx, movixio/ui.sh). The page's
     * plugins come first: a server of ours brings its own, and so may the user (Расширения).
     */
    private const val PLAYER = "(function(){if(window.__mxPlayer)return;window.__mxPlayer=1;var n=0,at=0,t=setInterval(function(){" +
        "if(window.lampac_player_ui||++n>240)return clearInterval(t);if(!window.Lampa||!window.appready)return;" +
        "if(!at)at=n;if(n-at<5)return;clearInterval(t);" +
        "var s=document.createElement('script');s.src='/__mx/ui/player-ui.js';document.body.appendChild(s)},500)})()"

    private const val LOOK = "(function(){if(window.__mxEdge||!window.MovixioEdge)return;window.__mxEdge=1;var was='',known=false,t0=Date.now();" +
        "function hex(e){var m=/^rgba?\\((\\d+), ?(\\d+), ?(\\d+)(?:, ?([\\d.]+))?\\)/.exec(getComputedStyle(e).backgroundColor);" +
        "return m&&m[4]!=='0'?'#'+[m[1],m[2],m[3]].map(function(x){return(256+ +x).toString(16).slice(1)}).join(''):''}" +
        "function look(){var c=document.body.classList,o=c.contains('mxu-phone'),f=c.contains('player--viewing')||c.contains('lpx-open'),w=5000-(Date.now()-t0);" +
        "if(o)known=true;if(!o&&!known&&!f&&w>0){setTimeout(look,w+50);return}" +
        "var s=o+'|'+f;if(s===was)return;was=s;MovixioEdge.page(o,f,o?'':hex(document.body)||hex(document.documentElement)||'#000000')}" +
        "function go(){look();new MutationObserver(look).observe(document.body,{attributes:true,attributeFilter:['class']})}" +
        "if(document.body)go();else document.addEventListener('DOMContentLoaded',go)})()"

    private val off = Runnable {
        val a = current?.get() ?: return@Runnable
        immersive = false
        bars(a)
        if (Mx.enabled && !a.isTvBox) a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
    }

    /**
     * The player opened or closed. Closing waits a moment: the next episode closes and opens the player again, and
     * the bars must not jump in between.
     */
    fun setImmersive(a: MainActivity, on: Boolean) {
        main.removeCallbacks(off)
        current = WeakReference(a)
        if (!on) {
            if (!immersive) return
            main.postDelayed(off, 700)
            return
        }
        if (immersive) return
        immersive = true
        bars(a)
        if (Mx.enabled && !a.isTvBox) a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    private var turns = false // the page asks for the turn itself
    private var curtain: View? = null
    private var act = 0 // the latest turn

    /**
     * The page opens its player (its first screen), or has left it. The phone turns behind a curtain as dark as the page:
     * Android's turning picture and the page being laid out anew for the other shape are not seen, only one of them
     * fading into the other.
     */
    fun turn(a: MainActivity, on: Boolean) {
        turns = true
        main.removeCallbacks(off)
        current = WeakReference(a)
        if (on == immersive || a.isFinishing || a.isDestroyed) return
        immersive = on
        if (a.isTvBox) return bars(a)
        val mine = ++act
        val c = curtain?.takeIf { it.context === a } ?: View(a).also {
            it.setBackgroundColor(BAR)
            it.alpha = 0f
            a.findViewById<ViewGroup>(android.R.id.content).addView(it, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            curtain = it
        }
        c.isClickable = true // nothing under it is pressed meanwhile
        main.postDelayed({ if (mine == act) open(c) }, 3000) // whatever happens, the page is seen again
        // leaving the player: the page lies on its side under it, that is not to be seen
        c.animate().alpha(1f).setDuration(if (on) 140 else 50).withEndAction {
            if (mine != act) return@withEndAction
            rotation(a, WindowManager.LayoutParams.ROTATION_ANIMATION_JUMPCUT)
            bars(a)
            a.requestedOrientation = if (on) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_FULL_USER
            shaped(c, on) {
                if (mine == act) drawn {
                    if (mine == act) open(c)
                    if (mine == act && !on) rotation(a, WindowManager.LayoutParams.ROTATION_ANIMATION_ROTATE)
                }
            }
        }.start()
    }

    private fun open(c: View) {
        c.isClickable = false
        c.animate().alpha(0f).setDuration(220).withEndAction {
            (c.parent as? ViewGroup)?.removeView(c)
            if (curtain === c) curtain = null
        }.start()
    }

    private fun rotation(a: MainActivity, how: Int) {
        a.window.attributes = a.window.attributes.apply { rotationAnimation = how }
    }

    /** then(): the window is wide (tall), or it stays as it is: a phone held on its side, two apps on the screen. */
    private fun shaped(c: View, wide: Boolean, then: () -> Unit) {
        var over = false
        val done = Runnable {
            if (!over) {
                over = true
                then()
            }
        }
        if ((c.width > c.height) == wide) {
            main.postDelayed(done, 60)
            return
        }
        c.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                if (!over && (r - l > b - t) != wide) return
                v.removeOnLayoutChangeListener(this)
                done.run()
            }
        })
        main.postDelayed(done, 700)
    }

    /** then(): the page has drawn itself at its present size. */
    private fun drawn(then: () -> Unit) {
        val web = page?.get()?.takeIf { !it.isDestroyed }?.getView() as? WebView
        if (web == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            main.postDelayed(then, 250)
            return
        }
        web.evaluateJavascript("0") { // its scripts have heard of the new size
            web.postVisualStateCallback(0, object : WebView.VisualStateCallback() {
                override fun onComplete(id: Long) {
                    main.postDelayed(then, 32)
                }
            })
        }
    }

    // ------------------------------------------------------------------------------------------------ the page

    /** Before the first page load: the bridge, the start script, the service worker's way to /__mx/. */
    fun attach(a: MainActivity, b: Browser) {
        current = WeakReference(a)
        MxEngine.init(a)
        MxNet.init(a)
        cache(b)
        MxShell.start { main.post { if (!b.isDestroyed) b.loadUrl(Mx.home) } }
        // a new version of the app takes the page's code afresh: the HTTP cache would keep the old one up to a day
        // (the offline shell is in the service worker's storage, the downloads are files: neither goes)
        val prefs = a.getSharedPreferences("movixio", Context.MODE_PRIVATE)
        if (prefs.getInt("cache_version", 0) != BuildConfig.VERSION_CODE) {
            b.clearCache(true)
            prefs.edit().putInt("cache_version", BuildConfig.VERSION_CODE).apply()
        }
        b.addJavascriptInterface(MovixioJS(a), "MovixioNative")
        MxPlayerHook.instance?.attach(a, b) // the player's own video engine and small window
        val wv = b.getView() as? WebView
        if (wv != null && docStartView?.get() !== wv && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                // an address typed as http may lead to https
                WebViewCompat.addDocumentStartJavaScript(wv, startScript(a), setOf(Mx.base, Mx.base.replaceFirst("http://", "https://")))
                docStartView = WeakReference(wv)
            } catch (e: Exception) {
                Log.w(Mx.TAG, "start script", e)
            }
        }
        Log.i(Mx.TAG, "attach: start script ${if (docStart) "on" else "off"}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
            WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)
        ) {
            try {
                ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(object : ServiceWorkerClientCompat() {
                    override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
                        MxWeb.intercept(request.url, request.requestHeaders)
                })
            } catch (_: Exception) {
            }
        }
        MxEvents.sink = { js -> main.post { if (!b.isDestroyed) b.evaluateJavascript(js) {} } }
        if (!listening) {
            listening = true
            MxNet.listen {
                MxEvents.network(MxNet.online)
                main.post { page?.get()?.let(::cache) }
                val act = current?.get()
                if (MxNet.online && act != null) {
                    MxService.ensure(act.applicationContext)
                    main.post { if (offlineShown) reload(act) }
                }
            }
        }
    }

    private var goneAt = 0L

    /** The page's process is no more: the activity is made anew with a new page, and what played goes on (MxPlayer.kept).
     *  A page that dies again at once is left to the system. */
    fun pageGone(a: MainActivity, crashed: Boolean): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (goneAt > 0 && now - goneAt < 15_000) return false
        goneAt = now
        Log.w(Mx.TAG, "the page's process is gone, crashed: $crashed")
        a.recreate()
        return true
    }

    /** Without a network a Lampa that has no offline start of its own opens from what the browser keeps of it. */
    private fun cache(b: Browser) {
        (b.getView() as? WebView)?.settings?.cacheMode = if (MxNet.online) WebSettings.LOAD_DEFAULT else WebSettings.LOAD_CACHE_ELSE_NETWORK
    }

    private fun startScript(a: MainActivity) = MxWeb.startScript(BuildConfig.MOVIXIO || ours(a))

    fun detach(a: MainActivity) {
        MxPlayerHook.instance?.detach(a)
        if (current?.get() === a) {
            MxEvents.sink = null
            current = null
        }
    }

    /**
     * The first start: a page of the app's own origin puts the phone's language into Lampa's storage, then opens the
     * app (Lampa would ask for the language otherwise). Returns false when it is not needed.
     */
    fun firstStart(a: MainActivity, b: Browser): Boolean {
        val prefs = a.getSharedPreferences("movixio", Context.MODE_PRIVATE)
        if (prefs.getBoolean("lang_preset", false)) return false
        prefs.edit().putBoolean("lang_preset", true).apply()
        val wv = b.getView() as? WebView ?: return false
        val html = "<!DOCTYPE html><html><body style=\"background:#09080d\"><script>" + startScript(a) +
            "location.replace(" + JSONObject.quote(Mx.base + "/") + ");</script></body></html>"
        wv.loadDataWithBaseURL(Mx.base + "/__mx/start", html, "text/html", "utf-8", null)
        return true
    }

    /** No start script in this WebView: as early as we can. */
    fun onPageStarted(view: WebView, url: String?) {
        Mx.landed(url)
        turns = false
        if (immersive) main.postDelayed(off, 700) // it was left in its player
        val a = current?.get() ?: return
        if (Mx.enabled && docStartView?.get() !== view && Mx.isOurs(url?.let(Uri::parse))) view.evaluateJavascript(startScript(a), null)
    }

    fun intercept(request: WebResourceRequest): WebResourceResponse? = MxWeb.intercept(request.url, request.requestHeaders)
        ?: if (Mx.enabled && request.method == "GET") MxShell.answer(request.url) else null

    /** The app could not load at all (first start offline): our own page, and back as soon as there is a network. */
    fun onMainFrameError(view: WebView, url: String?): Boolean {
        if (!Mx.isOurs(url?.let(Uri::parse))) return false
        if (MxShell.lost()) { // the page as it was kept: the downloads are in it
            view.loadUrl(Mx.home)
            return true
        }
        offlineShown = true
        MxNet.refresh()
        view.loadDataWithBaseURL(OFFLINE, MxWeb.offlinePage(MxNet.online), "text/html", "utf-8", null)
        return true
    }

    /** The app itself loaded (its "Повторить" worked): a network coming back later must not reload it. */
    fun onPageFinished(url: String?) {
        if (url != null && Mx.isOurs(Uri.parse(url)) && !url.startsWith(OFFLINE)) offlineShown = false
        main.removeCallbacks(parts)
        main.postDelayed(parts, 20_000)
    }

    /** What a start without the server needs, when there is something to watch without it. */
    private val parts = Runnable {
        val b = page?.get()?.takeIf { !it.isDestroyed } ?: return@Runnable
        if (!MxShell.due()) return@Runnable
        b.evaluateJavascript(MxShell.PARTS) { r ->
            val list = try { JSONArray("[$r]").optString(0).split('\n').filter { it.isNotEmpty() } } catch (_: Exception) { emptyList() }
            if (list.isNotEmpty()) Thread { MxShell.keep(list) }.start()
        }
    }

    /** The first download of this start: soon it may be all there is to watch. */
    fun keepSoon() {
        main.removeCallbacks(parts)
        main.postDelayed(parts, 5_000)
    }

    private val OFFLINE: String get() = Mx.base + "/__mx/offline"

    private fun reload(a: MainActivity) {
        offlineShown = false
        a.reloadApp()
    }

    // ------------------------------------------------------------------------------------------------ background

    private var bgWanted = false

    /**
     * After a download is asked for, once: the system's question whether MovixioBot may always run in the background.
     * Without it the battery saver of many phones stops the downloads some time after the screen goes off. On Android
     * 13+ the first download also brings the notifications question: this one waits until that one is answered.
     */
    fun askBackground(a: MainActivity) {
        if (!needsBackground(a)) return
        bgWanted = true
        main.postDelayed({ tryBackground() }, 1500)
    }

    /** The app is in front again (a system question closed): what waited for that. */
    fun resumed(a: MainActivity) {
        if (bgWanted && current?.get() === a) main.postDelayed({ tryBackground() }, 700)
    }

    private fun needsBackground(a: MainActivity): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || a.isTvBox) return false
        if (a.getSharedPreferences("movixio", Context.MODE_PRIVATE).getBoolean("bg_asked", false)) return false
        val pm = a.getSystemService(Context.POWER_SERVICE) as PowerManager
        return !pm.isIgnoringBatteryOptimizations(a.packageName)
    }

    private fun tryBackground() {
        val a = current?.get() ?: return
        // another window on top (the notifications question): resumed() comes back here once it is answered
        if (!bgWanted || !a.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        bgWanted = false
        if (!needsBackground(a)) return
        a.getSharedPreferences("movixio", Context.MODE_PRIVATE).edit().putBoolean("bg_asked", true).apply()
        try {
            @android.annotation.SuppressLint("BatteryLife")
            val ask = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + a.packageName))
            a.startActivity(ask)
        } catch (_: Exception) {
            // no such screen on this phone
        }
    }

    // ------------------------------------------------------------------------------------------------ outside players

    /** A downloaded file for an outside player (VLC, MX...): our content:// link instead of /__mx/file/. */
    fun externalize(ctx: Context, json: JSONObject): List<Uri> {
        val out = mutableListOf<Uri>()
        fun conv(u: String): String {
            val uri = Uri.parse(if (u.startsWith("/")) Mx.base + u else u)
            if (!MxWeb.isMx(uri)) return u
            val seg = uri.pathSegments
            if (seg.size != 3) return u
            MxStore.init(ctx)
            val dir = when (seg[1]) {
                "file" -> MxStore.files
                "sub" -> MxStore.sub
                else -> return u
            }
            val f = File(dir, seg[2])
            if (!f.isFile) return u
            return try {
                val c = FileProvider.getUriForFile(ctx, ctx.packageName + ".mx", f)
                out.add(c)
                c.toString()
            } catch (_: Exception) {
                u
            }
        }
        // the video and its subtitles (the player takes them from each item's "subtitles")
        fun item(o: JSONObject) {
            o.optString("url").takeIf { it.isNotEmpty() }?.let { o.put("url", conv(it)) }
            o.optJSONArray("subtitles")?.let { subs ->
                for (k in 0 until subs.length()) subs.optJSONObject(k)?.let { s ->
                    s.optString("url").takeIf { it.isNotEmpty() }?.let { s.put("url", conv(it)) }
                }
            }
        }
        item(json)
        json.optJSONArray("playlist")?.let { arr -> for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { item(it) } }
        if (out.isNotEmpty()) Log.d(Mx.TAG, "externalize: ${out.size} link(s), first ${out[0]}")
        return out
    }

    /** Lets the player (or every player of a chooser) read our files. */
    fun grant(ctx: Context, intent: Intent, uris: List<Uri>) {
        val all = (uris + listOfNotNull(intent.data)).filter { it.scheme == "content" && it.authority == ctx.packageName + ".mx" }
        if (all.isEmpty()) return
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val pkgs = (intent.`package` ?: intent.component?.packageName)?.let { listOf(it) }
            ?: ctx.packageManager.queryIntentActivities(intent, 0).map { it.activityInfo.packageName }
        for (p in pkgs.distinct()) for (u in all.distinct()) {
            try {
                ctx.grantUriPermission(p, u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
        }
    }
}
