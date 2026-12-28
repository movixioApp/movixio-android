package top.rootu.lampa.movixio

import android.net.Uri
import android.os.Build
import android.util.Log
import android.webkit.WebResourceResponse
import androidx.annotation.RequiresApi
import okhttp3.Request
import top.rootu.lampa.App
import top.rootu.lampa.BuildConfig
import top.rootu.lampa.net.HttpHelper
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The start without the server: what its page is made of, kept on the phone. In a browser a service worker does this, but
 * a plain http address (a server at home) cannot have one, and a Lampa that is not ours has none. Kept once there is
 * something downloaded to watch, renewed once a day.
 */
@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
object MxShell {
    private const val DAY = 24 * 3600_000L
    private const val BIG = 12L shl 20

    private val dir by lazy { File(App.context.filesDir, "movixio/shell") }
    private val prefs get() = App.context.getSharedPreferences("movixio", 0)

    /** The server did not answer at this start, though there is a network (a server at home, the phone away from it). */
    @Volatile
    var down = false
        private set

    private val quick by lazy { MxEngine.api.newBuilder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build() }

    /**
     * Is the server there? The app asks it itself at every start: the browser may have its first page in the cache and stop
     * at the next file. [gone]: it is not, and the page is here (once). Then asked again now and then.
     */
    fun start(gone: () -> Unit) {
        down = false
        val home = Mx.home
        if (!has()) return
        Thread {
            while (home == Mx.home) {
                val was = down
                val up = !MxNet.online || try {
                    quick.newCall(Request.Builder().url(home).build()).execute().close()
                    true
                } catch (_: Exception) {
                    false
                }
                if (!up && !was && MxNet.online && lost()) gone()
                if (up && MxNet.online) {
                    down = false
                    return@Thread
                }
                Thread.sleep(30_000)
            }
        }.apply { isDaemon = true }.start()
    }

    /** The server does not answer. true: its page is here, and it was not known yet. */
    @Synchronized
    fun lost(): Boolean {
        if (down || !has()) return false
        down = true
        return true
    }

    /** Without its query: Lampa asks for its files with the time of the day in it. */
    private fun name(uri: Uri): String = Mx.sha1(uri.encodedAuthority + (uri.path?.ifEmpty { "/" } ?: "/"))

    fun has(): Boolean = File(dir, name(Uri.parse(Mx.home))).isFile

    /** No server: its page as it was kept, and nothing is waited for. */
    fun answer(uri: Uri): WebResourceResponse? {
        // where there is a service worker, it answers this itself (dl-sw.js): is the server out of reach
        if (uri.path == "/__mxw/net" && Mx.isOurs(uri))
            return WebResourceResponse("application/json", "utf-8", """{"down":$down}""".byteInputStream())
        if (!down && MxNet.online || !Mx.isOurs(uri)) return null
        val f = File(dir, name(uri))
        val type = try { File(dir, f.name + ".type").readText() } catch (_: IOException) { return if (down) gone() else null }
        val head = mapOf("Cache-Control" to "no-store", "Access-Control-Allow-Origin" to "*")
        return try {
            WebResourceResponse(type.substringBefore(';').trim(), "utf-8", 200, "OK", head, f.inputStream())
        } catch (_: IOException) {
            gone()
        }
    }

    private fun gone() = WebResourceResponse("text/plain", "utf-8", 504, "Gateway Timeout", emptyMap(), "".byteInputStream())

    /** What a page that has no service worker is made of: its scripts, styles and fonts from the server itself. */
    const val PARTS = "(function(){if(!window.appready||navigator.serviceWorker&&navigator.serviceWorker.controller)return'';" +
        "var o=location.origin+'/',s={};s[location.origin+location.pathname]=1;" +
        "performance.getEntriesByType('resource').forEach(function(e){" +
        "if(!e.name.indexOf(o)&&e.name.indexOf('/__mx/')<0&&(e.initiatorType==='script'||/\\.(js|css|woff2?|ttf|otf|svg)([?#]|$)/.test(e.name)))s[e.name]=1});" +
        "return Object.keys(s).join('\\n')})()"

    fun due(): Boolean = MxNet.online && !down && MxStore.tx { items.any { it.state == Q.DONE || it.pending } } &&
        (prefs.getString("shell_of", null) != "${Mx.base} ${BuildConfig.VERSION_CODE}" || System.currentTimeMillis() - prefs.getLong("shell_at", 0) !in 0..DAY)

    /** All of them or none: half a page is no page. */
    @Synchronized
    fun keep(urls: List<String>) {
        if (!due() || urls.size !in 2..200) return
        val of = "${Mx.base} ${BuildConfig.VERSION_CODE}"
        val kept = HashSet<String>()
        try {
            dir.mkdirs()
            for (u in urls) {
                val uri = Uri.parse(u)
                if (!Mx.isOurs(uri)) continue
                val req = Request.Builder().url(u).apply { HttpHelper.userAgent?.let { header("User-Agent", it) } }.build()
                MxEngine.api.newCall(req).execute().use { r ->
                    if (r.code() == 404) return@use // the page lives without it now as well
                    if (!r.isSuccessful) throw IOException("${r.code()} $u")
                    val body = r.body() ?: return@use
                    if (body.contentLength() > BIG) return@use
                    val n = name(uri)
                    File(dir, "$n.new").outputStream().use { o -> body.byteStream().copyTo(o) }
                    File(dir, "$n.type").writeText(r.header("Content-Type") ?: "text/plain")
                    kept += n
                }
            }
        } catch (e: Exception) {
            Log.w(Mx.TAG, "shell: $e")
            return
        }
        kept.forEach { n -> File(dir, "$n.new").renameTo(File(dir, n)) }
        dir.listFiles()?.forEach { f -> if (f.name.substringBefore('.') !in kept) f.delete() }
        prefs.edit().putString("shell_of", of).putLong("shell_at", System.currentTimeMillis()).apply()
        Log.i(Mx.TAG, "shell: ${kept.size} files kept")
    }
}
