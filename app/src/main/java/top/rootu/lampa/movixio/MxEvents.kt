package top.rootu.lampa.movixio

import android.os.Handler
import android.os.Looper
import org.json.JSONObject

/**
 * Engine -> page: window.MovixioNative_event(json). Progress is merged per download and sent at most a few times a
 * second; "changed" (the page reads the whole list again) is merged too. Nothing is sent without a page.
 */
object MxEvents {
    /** Runs a script in the page, on the UI thread (set by the activity while the page is there). */
    @Volatile
    var sink: ((String) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val pending = LinkedHashMap<String, JSONObject>()
    private var progressQueued = false
    private var changedQueued = false

    fun progress(items: List<MxItem>) {
        if (sink == null || items.isEmpty()) return
        val snap = MxStore.tx { items.map { it.toProgress() } } // never under our own lock: no lock-order trouble
        synchronized(this) {
            snap.forEach { pending[it.optString("id")] = it }
            if (progressQueued) return
            progressQueued = true
        }
        main.postDelayed({
            val list = synchronized(this) {
                progressQueued = false
                pending.values.toList().also { pending.clear() }
            }
            if (list.isNotEmpty()) {
                val arr = org.json.JSONArray()
                list.forEach { arr.put(it) }
                send(JSONObject().put("type", "progress").put("items", arr))
            }
        }, 400)
    }

    fun changed() {
        if (sink == null) return
        synchronized(this) {
            if (changedQueued) return
            changedQueued = true
        }
        main.postDelayed({
            synchronized(this) {
                changedQueued = false
                pending.clear() // the page reads everything anyway
            }
            send(JSONObject().put("type", "changed"))
        }, 250)
    }

    fun network(online: Boolean) {
        main.post { send(JSONObject().put("type", "network").put("online", online)) }
    }

    /** Opens a screen of the page: 'downloads'. */
    fun open(what: String) {
        val js = "(function(w){var n=0;(function go(){if(window.MovixioOpen){window.MovixioOpen(w)}" +
            "else if(n++<60){setTimeout(go,250)}})()})(" + JSONObject.quote(what) + ")"
        main.post { sink?.invoke(js) }
    }

    private fun send(o: JSONObject) {
        val s = sink ?: return
        s("window.MovixioNative_event&&window.MovixioNative_event(" + JSONObject.quote(o.toString()) + ")")
    }
}
