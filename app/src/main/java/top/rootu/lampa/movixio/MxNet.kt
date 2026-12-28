package top.rootu.lampa.movixio

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.annotation.RequiresApi
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Is there a network, and does it cost money. "Online" is only "some network with internet": the system's own
 * check (VALIDATED) fails on some networks that work fine, and a wrong "offline" would hide Lampa behind the
 * downloads screen.
 */
@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
object MxNet {
    @Volatile
    var online = true
        private set

    @Volatile
    var metered = false
        private set

    private var cm: ConnectivityManager? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private var started = false

    /** Called (on a system thread) when the network appears, goes, or changes between metered and not. */
    fun listen(fn: () -> Unit) {
        listeners.add(fn)
    }

    fun init(ctx: Context) {
        synchronized(this) {
            if (started) return
            started = true
        }
        val c = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm = c
        refresh()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refresh()
            override fun onLost(network: Network) = refresh()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                c.registerDefaultNetworkCallback(cb)
            } else {
                c.registerNetworkCallback(
                    NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb
                )
            }
        } catch (_: Exception) {
            // some vendor builds throw here: the state is still read on every engine step
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun refresh() {
        val c = cm ?: return
        val was = online
        val wasMetered = metered
        try {
            online = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val n = c.activeNetwork
                val caps = n?.let { c.getNetworkCapabilities(it) }
                caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            } else {
                c.activeNetworkInfo?.isConnected == true
            }
            metered = c.isActiveNetworkMetered
        } catch (_: Exception) {
            online = true
        }
        if (was != online || wasMetered != metered) listeners.forEach { fn -> try { fn() } catch (_: Exception) { } }
    }
}
