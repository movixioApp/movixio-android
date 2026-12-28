package top.rootu.lampa.movixio

import android.net.Uri
import android.os.Build
import android.webkit.WebResourceResponse
import androidx.annotation.RequiresApi
import top.rootu.lampa.App
import top.rootu.lampa.BuildConfig
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/**
 * The page's /__mx/ links, served from the phone: /__mx/file/<id>.mp4 (with ranges, so the player seeks),
 * /__mx/img/<name>, /__mx/sub/<name>. Same origin as the page: Lampa's player and the downloads screens use them as
 * any link, online or not. And /__mx/ui/<name>: the player for a Lampa that has none of ours (MxUi.PLAYER).
 */
@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
object MxWeb {
    private val NAME = Regex("^[A-Za-z0-9_-]{1,64}\\.[a-z0-9]{2,5}$")

    fun isMx(uri: Uri?): Boolean = uri != null && Mx.isOurs(uri) && (uri.path ?: "").startsWith("/__mx/")

    fun intercept(uri: Uri?, headers: Map<String, String>?): WebResourceResponse? {
        if (!Mx.engine || !isMx(uri)) return null
        val seg = (uri!!.path ?: "").removePrefix("/__mx/").split('/')
        if (seg.size != 2 || !NAME.matches(seg[1])) return error(404, "Not Found")
        if (seg[0] == "ui") return try {
            WebResourceResponse("application/javascript", "utf-8", 200, "OK", head(), App.context.assets.open("mx/" + seg[1]))
        } catch (_: IOException) {
            error(404, "Not Found")
        }
        if (!Mx.enabled) return error(404, "Not Found")
        MxStore.init(App.context)
        val dir = when (seg[0]) {
            "file" -> MxStore.files
            "img" -> MxStore.img
            "sub" -> MxStore.sub
            else -> return error(404, "Not Found")
        }
        val f = File(dir, seg[1])
        if (!f.isFile) return error(404, "Not Found")
        if (seg[0] == "file") { // only a finished download: a .mp4 being written is still a .part
            val id = seg[1].substringBefore('.')
            if (MxStore.tx { items.none { it.id == id && it.state == Q.DONE } }) return error(404, "Not Found")
        }
        val range = headers?.entries?.firstOrNull { it.key.equals("Range", true) }?.value
        return serve(f, mimeOf(f.name), range)
    }

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.').lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        "ts", "m2ts", "mts" -> "video/mp2t"
        "mov" -> "video/quicktime"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "svg" -> "image/svg+xml"
        "vtt" -> "text/vtt"
        "srt" -> "application/x-subrip"
        else -> "application/octet-stream"
    }

    private val RANGE = Regex("^bytes=(\\d*)-(\\d*)$")

    /** The largest size WebView takes from a stream: available() is an int. */
    private const val SIZED = Int.MAX_VALUE.toLong()

    private fun head(): MutableMap<String, String> = mutableMapOf(
        "Accept-Ranges" to "bytes",
        "Cache-Control" to "no-store",
        "Access-Control-Allow-Origin" to "*"
    )

    /**
     * WebView cuts the asked range out of the stream it is given (android_stream_reader_url_loader, input_stream_reader):
     * it takes available() as the size, checks the range against it, sets Content-Length and skips to the range start.
     * So the stream starts at byte 0 and ends after the range's last byte, and this only adds the 206 and Content-Range.
     * The size is an int: an answer starting below 2 GiB stops there (the player asks again for the rest), and past
     * 2 GiB the stream states no size, which makes WebView skip without checking.
     */
    private fun serve(f: File, mime: String, range: String?): WebResourceResponse {
        val len = f.length()
        val enc = if (mime.startsWith("text/") || mime.contains("subrip")) "utf-8" else null
        // Several ranges: WebView sends the whole file, so the answer says so.
        val m = range?.trim()?.let { RANGE.matchEntire(it) }
            ?: return WebResourceResponse(mime, enc, 200, "OK", head(), Window(f, 0, len, len <= SIZED))
        val (a, b) = m.destructured
        val suffix = a.isEmpty() // the last N bytes
        val start: Long
        var end: Long
        if (suffix) {
            start = len - minOf(len, b.toLongOrNull() ?: 0L)
            end = len - 1
        } else {
            start = a.toLong()
            end = b.toLongOrNull()?.coerceAtMost(len - 1) ?: (len - 1)
        }
        if (start >= len || start > end) {
            val h = head()
            h["Content-Range"] = "bytes */$len"
            return WebResourceResponse(mime, enc, 416, "Range Not Satisfiable", h, empty())
        }
        if (!suffix && start < SIZED && end >= SIZED) end = SIZED - 1
        val sized = end < SIZED
        // Unsized, WebView does not work out a suffix range, so it starts where it is; any other range it skips to.
        val body = Window(f, if (suffix && !sized) start else 0, end + 1, sized)
        val h = head()
        h["Content-Range"] = "bytes $start-$end/$len"
        return WebResourceResponse(mime, enc, 206, "Partial Content", h, body)
    }

    private fun error(code: Int, reason: String): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", code, reason, head(), empty())

    /** No body. It skips anything: WebView skips to the asked range before it sends the status. */
    private fun empty(): InputStream = object : InputStream() {
        override fun read(): Int = -1
        override fun skip(n: Long): Long = n.coerceIn(0, SIZED)
    }

    /** Bytes [pos, end) of [f]. available() states the size only when [sized]. */
    private class Window(f: File, private var pos: Long, private val end: Long, private val sized: Boolean) : InputStream() {
        private val input = FileInputStream(f).also { if (pos > 0) it.channel.position(pos) }

        override fun read(): Int {
            if (pos >= end) return -1
            val r = input.read()
            if (r >= 0) pos++
            return r
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (pos >= end) return -1
            val r = input.read(b, off, minOf(len.toLong(), end - pos).toInt())
            if (r > 0) pos += r
            return r
        }

        /** At most an int a call: WebView reads the answer as one, and calls again for the rest. */
        override fun skip(n: Long): Long {
            val k = minOf(n, end - pos, SIZED)
            if (k <= 0) return 0
            pos += k
            input.channel.position(pos)
            return k
        }

        override fun available(): Int = if (sized) minOf(end - pos, SIZED).toInt() else 0

        override fun close() = input.close()
    }

    // ------------------------------------------------------------------------------------------------ page start

    /**
     * Runs before the page's own scripts: Lampa starts in the phone's language (its first start would ask), the
     * page knows it is in the app from the first line, and with [tabs] (a server of ours) Lampa's own bottom bar is
     * hidden from the first frame: the player UI turns it into the app's tab bar a moment later, and Lampa's bar must
     * not flash before that. A page that makes no such bar gets Lampa's back.
     */
    fun startScript(tabs: Boolean): String {
        // movixio.ru (Movixio Плеер) picks the phone's language itself
        val lang = if (!BuildConfig.MOVIXIO) "" else """
              var L=window.localStorage;
              if(L&&!L.getItem('language')){L.setItem('language','${Mx.lampaLang()}');}
              if(L&&!L.getItem('tmdb_lang')){L.setItem('tmdb_lang','${Mx.lampaLang()}');}"""
        return """
            (function(){try{$lang
            }catch(e){}
            try{if($tabs){
              var css='.navigation-bar:not(.mx-tabbar){display:none!important}';
              var add=function(){
                if(document.getElementById('mx-early'))return true;
                var r=document.head||document.documentElement;if(!r)return false;
                var st=document.createElement('style');st.id='mx-early';st.textContent=css;r.appendChild(st);return true;
              };
              if(!add()){ // no <html> yet (the fallback before the page's start): as soon as there is one
                var mo=new MutationObserver(function(){if(add())mo.disconnect();});
                mo.observe(document,{childList:true,subtree:true});
              }
              document.addEventListener('DOMContentLoaded',add);
              setTimeout(function(){var st=document.getElementById('mx-early');if(st&&!document.querySelector('.mx-tabbar'))st.disabled=true;},15000);
            }}catch(e){}
            window.movixio_app=true;})();
        """.trimIndent()
    }

    /**
     * The page shown when the app could not load at all: the first start without a network (later the service worker
     * has the app), or the server out of reach.
     */
    fun offlinePage(online: Boolean): String {
        val title = if (online) "Сервер не отвечает" else "Нет подключения к интернету"
        val text = if (online) {
            "Попробуйте ещё раз через минуту. Скачанные фильмы и серии смотрите в разделе загрузок, когда приложение откроется."
        } else {
            "Movixio откроется, как только появится сеть. Скачанные фильмы и серии будут доступны и без интернета после первого запуска."
        }
        return page(title, text)
    }

    // the address may be the wrong one: movixio's is built in
    private val menu = if (BuildConfig.MOVIXIO) "" else """
        <button style="background:none;margin-top:.6em;color:rgba(255,255,255,.7)" onclick="MovixioNative.changeServer()">Изменить адрес сервера</button>"""

    private fun page(title: String, text: String): String = """
        <!DOCTYPE html><html lang="ru"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
        <style>
          html,body{margin:0;height:100%;background:#09080d;color:#fff;font-family:sans-serif}
          .b{height:100%;display:flex;flex-direction:column;align-items:center;justify-content:center;text-align:center;padding:0 2em;box-sizing:border-box}
          .i{width:72px;height:72px;border-radius:50%;background:rgba(255,85,0,.14);display:flex;align-items:center;justify-content:center;margin-bottom:1.4em}
          h1{font-size:1.25em;margin:0 0 .5em;font-weight:600}
          p{margin:0 0 1.8em;color:rgba(255,255,255,.62);line-height:1.45;max-width:22em}
          button{background:#ff5500;color:#fff;border:0;border-radius:.6em;padding:.85em 2.2em;font-size:1em;font-weight:600}
          button:focus{outline:3px solid #fff;outline-offset:3px}
        </style></head><body><div class="b">
        <div class="i"><svg width="36" height="36" viewBox="0 0 24 24" fill="none" stroke="#ff5500" stroke-width="2" stroke-linecap="round">
        <path d="M2 8.8a15 15 0 0 1 20 0M5 12.4a10 10 0 0 1 14 0M8.5 15.9a5 5 0 0 1 7 0M12 19.5h.01M3 3l18 18"/></svg></div>
        <h1>$title</h1>
        <p>$text</p>
        <button id="r" autofocus onclick="location.replace('${Mx.home}')">Повторить</button>$menu
        </div><script>document.getElementById('r').focus();</script></body></html>
    """.trimIndent()
}
