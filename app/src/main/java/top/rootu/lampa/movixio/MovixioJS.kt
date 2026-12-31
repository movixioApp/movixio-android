package top.rootu.lampa.movixio

import android.os.Build
import android.webkit.JavascriptInterface
import androidx.annotation.RequiresApi
import org.json.JSONObject
import top.rootu.lampa.BuildConfig
import top.rootu.lampa.MainActivity
import top.rootu.lampa.helpers.isTvBox

/**
 * window.MovixioNative: the page's side of the downloads (src/dl/native.ts in Lampac's player-ui). Strings in and
 * out; it runs on the WebView's bridge thread, so everything here only touches the store and wakes the engine.
 */
@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
class MovixioJS(private val activity: MainActivity) {
    private val ctx = activity.applicationContext

    @JavascriptInterface
    fun info(): String = JSONObject()
        .put("app", "MovixioBot")
        .put("version", BuildConfig.VERSION_NAME)
        .put("code", maxOf(BuildConfig.VERSION_CODE, 106)) // the page asks by movixio's number what the downloads can do
        .put("device", Build.MANUFACTURER + " " + Build.MODEL)
        .put("android", Build.VERSION.SDK_INT)
        .put("tv", ctx.isTvBox)
        .toString()

    @JavascriptInterface
    fun dlList(): String {
        MxEngine.init(ctx)
        return MxStore.pageState().toString()
    }

    @JavascriptInterface
    fun dlAdd(json: String?): String {
        MxEngine.init(ctx)
        val n = try {
            val o = JSONObject(json ?: "{}")
            Mx.setAuth(ctx, o.optString("auth"))
            MxEngine.add(o)
        } catch (e: Exception) {
            return JSONObject().put("ok", false).put("error", e.message ?: "bad request").toString()
        }
        MxService.ensure(ctx)
        if (n > 0) activity.runOnUiThread { MxUi.askBackground(activity); MxUi.keepSoon() }
        return JSONObject().put("ok", true).put("added", n).toString()
    }

    @JavascriptInterface
    fun dlCommand(json: String?): String {
        MxEngine.init(ctx)
        try {
            val o = JSONObject(json ?: "{}")
            Mx.setAuth(ctx, o.optString("auth"))
            val ids = mutableListOf<String>()
            o.optJSONArray("ids")?.let { a -> for (i in 0 until a.length()) ids.add(a.optString(i)) }
            MxEngine.command(o.optString("cmd"), ids)
        } catch (e: Exception) {
            return JSONObject().put("ok", false).toString()
        }
        MxService.ensure(ctx)
        MxService.tidy(ctx)
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun dlSettings(json: String?): String {
        MxEngine.init(ctx)
        try {
            MxEngine.settings(JSONObject(json ?: "{}"))
        } catch (e: Exception) {
            return JSONObject().put("ok", false).toString()
        }
        MxService.ensure(ctx)
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun appMenu() {
        activity.runOnUiThread { activity.showAppMenu() }
    }

    /** Movixio Плеер: another server (the page that says this one is out of reach). */
    @JavascriptInterface
    fun changeServer() {
        if (!BuildConfig.MOVIXIO) activity.runOnUiThread { activity.showUrlInputDialog() }
    }

    /** The player is on screen: no system bars (and the phone turns to landscape). */
    @JavascriptInterface
    fun immersive(on: Boolean) {
        activity.runOnUiThread { activity.setPlayerFullscreen(on) }
    }

    /** The same, asked at the very press and at the very close: the phone turns out of sight (player-ui, lampa/stage.ts). */
    @JavascriptInterface
    fun turn(on: Boolean) {
        activity.runOnUiThread { MxUi.turn(activity, on) }
    }
}
