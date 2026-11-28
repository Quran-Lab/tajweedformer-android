package ai.quranlab.tajweedformer.android

import ai.quranlab.tajweedformer.NetworkPolicy
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/** The network as `diagnose().connection` reports it. Needs ACCESS_NETWORK_STATE (declared by the SDK's manifest).
 *  SDK 4.0.2: it gates nothing but `none` ([NetworkPolicy]); no request waits for Wi-Fi or for the data saver. */
internal class AndroidNetwork(context: Context) : NetworkPolicy {
    private val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    /** `none` without a network that reaches the internet; `metered` on mobile data, a metered hotspot, or while
     *  the system's data saver is on; else `unmetered`. `unknown` when the state cannot be read. */
    override fun connection(): String = try {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        when {
            caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> "none"
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) -> "metered"
            cm.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED -> "metered"
            else -> "unmetered"
        }
    } catch (_: Exception) {
        "unknown"
    }

    /** SDK 4.0.5 (35.6): `wifi`, `cellular`, `wired` (Ethernet) or `other`, from the active network's transport. */
    override fun type(): String = try {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        when {
            caps == null -> "other"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "wired"
            else -> "other"
        }
    } catch (_: Exception) {
        "other"
    }

    /**
     * SDK 4.0.5: the default network's callback (API 24+); [onUsable] runs when the device goes
     * from no network that reaches the internet to one that does, whatever its kind (no Wi-Fi gating, section 33). It
     * runs on the system's callback thread: the SDK hands the work on at once.
     */
    override fun watch(onUsable: () -> Unit): () -> Unit = try {
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var usable = connection() != "none"

            @Synchronized private fun now(u: Boolean) {
                val back = u && !usable
                usable = u
                if (back) try { onUsable() } catch (_: Exception) {}
            }

            override fun onAvailable(network: Network) {
                now(try { cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: true } catch (_: Exception) { true })
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                now(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
            }

            override fun onLost(network: Network) {
                now(false)
            }
        }
        cm.registerDefaultNetworkCallback(cb)
        val stop: () -> Unit = { try { cm.unregisterNetworkCallback(cb) } catch (_: Exception) {} }
        stop
    } catch (_: Exception) {
        {}
    }
}
