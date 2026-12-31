package top.rootu.lampa.movixio

import android.os.Bundle
import top.rootu.lampa.MainActivity
import top.rootu.lampa.browser.Browser

/**
 * The native video (ExoPlayer under the page), picture-in-picture and Chromecast (MxCast) of the builds with the
 * engine (movixio and player, Mx.engine). Its code lives in their shared source set (src/mxengine): Media3 and the
 * Cast framework need API 21 and are libraries of those flavors only, so the shared code reaches it through this
 * interface (null in the other flavors).
 */
interface MxPlayerHook {
    /** Before the first page load: the page's bridge and the video's place under the page. */
    fun attach(a: MainActivity, b: Browser)

    fun detach(a: MainActivity)

    /** Home pressed: true when the video goes on in a small window (the page must keep running then). */
    fun userLeaving(a: MainActivity): Boolean

    fun pipChanged(a: MainActivity, inPip: Boolean)

    /** The activity is no longer seen (a small window closed, or the app left without one): the video stops. */
    fun stopped(a: MainActivity)

    /** The system may take the app from memory while nobody sees it: whether the player was open is written down... */
    fun keep(out: Bundle)

    /** ...and read when the app is made anew: the page opens it again (MovixioVideo.revived). */
    fun kept(saved: Bundle?)

    /** The page's player plays through the engine now (its video is under the page). */
    val showing: Boolean

    companion object {
        val instance: MxPlayerHook? by lazy {
            try {
                Class.forName("top.rootu.lampa.movixio.MxPlayer").getField("INSTANCE").get(null) as MxPlayerHook
            } catch (_: Throwable) {
                null
            }
        }
    }
}
