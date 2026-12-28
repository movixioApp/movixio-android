package top.rootu.lampa.movixio

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.core.content.edit
import top.rootu.lampa.App
import top.rootu.lampa.BuildConfig
import top.rootu.lampa.MainActivity
import top.rootu.lampa.helpers.Prefs.appUrl
import top.rootu.lampa.helpers.isTvBox
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * MovixioBot: the app of one server. Downloads for offline watching are done here, natively, so they go on with
 * the screen off and the app closed:
 *
 *  - the page (Lampac's player-ui bundle, src/dl) asks for episodes through [MovixioJS] (window.MovixioNative);
 *  - [MxEngine] asks the server's dl service (/dl/api, tools/abr/dl.py) to prepare one phone-sized MP4 per
 *    episode, downloads it with parallel resumable ranges and keeps posters, stills and subtitles next to it;
 *  - [MxWeb] serves the files back to the page under /__mx/ (same origin: the Lampa player plays them like any
 *    link, also with no network at all), [MxService] keeps the work alive in the background.
 */
object Mx {
    const val TAG = "Movixio"

    /**
     * The downloads, their bridge and the start offline: movixio, and Movixio Плеер on a phone, whatever server it is
     * at (on a TV it is the video engine alone).
     */
    val enabled: Boolean
        get() = engine && (BuildConfig.MOVIXIO || !tv)

    private val tv by lazy { App.context.isTvBox }

    /**
     * The video engine (MxPlayerHook: ExoPlayer under the page, picture-in-picture, Chromecast): movixio, and the
     * player flavor, which is Lampa for any server with this engine (Media3 needs 21).
     */
    val engine: Boolean
        get() = BuildConfig.MX_ENGINE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP

    /** The address the app opens, no trailing slash: movixio's own is built in, Movixio Плеер's is the user's choice. */
    val home: String
        get() = (if (BuildConfig.MOVIXIO) BuildConfig.defaultAppUrl else MainActivity.LAMPA_URL.ifEmpty { App.context.appUrl }).trimEnd('/')

    /** Where that address has led to (http to https, a name with www): the origin of the page itself. */
    @Volatile
    private var landed: String? = null

    /** The server the page is from, https://movixio.ru: its links that start with / and its /dl/ are there. */
    val base: String
        get() = landed ?: originOf(home)

    /** The server of the downloads taken before they remembered their own. */
    val first: String by lazy { originOf(BuildConfig.defaultAppUrl) }

    fun landed(url: String?) {
        val u = url?.let(Uri::parse) ?: return
        if ((u.scheme == "http" || u.scheme == "https") && u.path?.startsWith("/__mx/") != true) landed = originOf(url)
    }

    /** Another address is set: the page there is not loaded yet. */
    fun moved() {
        landed = null
    }

    private fun originOf(url: String): String {
        val u = Uri.parse(url)
        return u.scheme.orEmpty().lowercase(Locale.ROOT) + "://" + u.encodedAuthority.orEmpty().lowercase(Locale.ROOT)
    }

    /** A link of the page as the server needs it: absolute ([base]: the server the page was from). */
    fun abs(url: String?, base: String = Mx.base): String? {
        val u = url?.trim().orEmpty()
        return when {
            u.isEmpty() -> null
            u.startsWith("http://", true) || u.startsWith("https://", true) -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> base + u
            else -> "$base/$u"
        }
    }

    fun isOurs(uri: Uri?): Boolean = uri != null &&
        uri.encodedAuthority.let { it.equals(base.substringAfter("://"), true) || it.equals(originOf(home).substringAfter("://"), true) }

    private const val PREFS = "movixio"

    /** This install, for the server's per-client queue and cleanup (no personal data in it). */
    fun clientId(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.getString("client", null)?.let { return it }
        val id = "mx-" + UUID.randomUUID().toString().replace("-", "").take(20)
        p.edit { putString("client", id) }
        return id
    }

    /**
     * The account's token at a server (Lampac's login in the page), passed with the page's commands: the server
     * prepares downloads only for accounts. Kept for the downloads that go on with the app closed; a sign-out does
     * not stop the ones already asked for. Every server has its own: one's token is never told to another.
     */
    fun auth(ctx: Context, server: String): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(authKey(server), null).orEmpty()

    private fun authKey(server: String) = if (server == first) "auth" else "auth@$server"

    fun setAuth(ctx: Context, token: String?) {
        val t = token?.trim().orEmpty()
        if (t.isEmpty() || t.length > 128) return
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = authKey(base)
        if (p.getString(key, null) != t) p.edit { putString(key, t) }
    }

    /**
     * Lampa's language on the first start (it asks otherwise): Russian, as everything MovixioBot adds (downloads,
     * notifications) and its sources are. Lampa's settings change it.
     */
    fun lampaLang(): String = "ru"

    fun sha1(s: String): String {
        val d = MessageDigest.getInstance("SHA-1").digest(s.toByteArray())
        return d.joinToString("") { "%02x".format(it) }
    }

    fun newId(): String = "m" + UUID.randomUUID().toString().replace("-", "").take(11)

    /** Russian plural: 1 серия, 2 серии, 5 серий. */
    fun plural(n: Int, one: String, few: String, many: String): String {
        val m10 = n % 10
        val m100 = n % 100
        return when {
            m10 == 1 && m100 != 11 -> one
            m10 in 2..4 && m100 !in 12..14 -> few
            else -> many
        }
    }

    /** Time left: "1 мин", "25 мин", "1 ч 20 мин". */
    fun timeText(sec: Long): String {
        val m = maxOf(1L, (sec + 59) / 60)
        return if (m < 60) "$m мин" else "${m / 60} ч" + (if (m % 60 > 0) " ${m % 60} мин" else "")
    }

    fun bytesText(b: Long): String {
        val nb = ' '
        return when {
            b >= 1L shl 30 -> String.format(Locale("ru"), "%.1f${nb}ГБ", b / 1073741824.0)
            b >= 1L shl 20 -> String.format(Locale("ru"), "%.0f${nb}МБ", b / 1048576.0)
            else -> String.format(Locale("ru"), "%.0f${nb}КБ", b / 1024.0)
        }
    }
}
