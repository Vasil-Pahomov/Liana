package io.github.vasilpahomov.lianamapper.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import java.net.Inet4Address
import java.net.Proxy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient

/**
 * Keeps the traffic to the unit on Wi-Fi.
 *
 * A unit that runs its own access point gives the phone a Wi-Fi network without internet. Android then keeps
 * the mobile network as the default one, and an ordinary socket to 192.168.4.1 leaves through it and goes
 * nowhere. So the Wi-Fi network is asked for by name, which also keeps it up, and the HTTP client gets the
 * socket factory of that network.
 *
 * Only sockets are bound this way. Host names are still resolved on the default network, which is why units are
 * addressed by IP literals (see [UnitDiscovery], [OkHttpMapperLink]).
 *
 * [start] when the app comes to the foreground, [stop] when it leaves: an outstanding request holds the radio.
 */
class WifiBinding(context: Context, private val baseClient: OkHttpClient = OkHttpClient()) {

    private val connectivity =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val current = MutableStateFlow<Network?>(null)

    /** The Wi-Fi network the phone is on, null when there is none (or before [start]). */
    val network: StateFlow<Network?> = current.asStateFlow()

    private val lock = Any()
    private var request: WifiRequest? = null
    private var boundTo: Network? = null
    private var bound: OkHttpClient? = null

    private inner class WifiRequest : ConnectivityManager.NetworkCallback() {
        /** false once unregistered: a callback that was already on its way must not bring the network back */
        @Volatile
        var active = true

        override fun onAvailable(network: Network) {
            if (active) current.value = network
        }

        override fun onLost(network: Network) {
            if (active) current.compareAndSet(network, null)
        }

        override fun onUnavailable() {
            if (active) current.value = null
        }
    }

    /**
     * Asks for the Wi-Fi network; [network] follows it from now on. Harmless when already started.
     *
     * @return false when the system refused the request (it then stays stopped and [client] is not bound)
     */
    fun start(): Boolean = synchronized(lock) {
        if (request != null) return@synchronized true
        val manager = connectivity ?: return@synchronized false
        val callback = WifiRequest()
        // No capability is asked for beyond the transport: the default set of a request has no INTERNET in it,
        // so the network of a unit's own access point qualifies.
        val wanted = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        try {
            manager.requestNetwork(wanted, callback)
        } catch (e: RuntimeException) {
            // SecurityException, or the per-app limit of requests
            return@synchronized false
        }
        request = callback
        true
    }

    /** Gives the request back. [network] becomes null. Harmless when not started. */
    fun stop() {
        val old: OkHttpClient?
        synchronized(lock) {
            val callback = request ?: return
            request = null
            callback.active = false
            try {
                connectivity?.unregisterNetworkCallback(callback)
            } catch (e: IllegalArgumentException) {
                // it was not registered any more
            }
            current.value = null
            old = bound
            bound = null
            boundTo = null
        }
        old?.connectionPool?.evictAll()
    }

    /**
     * The client for the unit right now: bound to the present Wi-Fi network, not bound at all when there is
     * none (an emulator on its wired network, a phone tethered over USB). The same object until the network
     * changes; pass `binding::client` to [OkHttpMapperLink] so that every new connection uses the present one.
     */
    fun client(): OkHttpClient {
        val wifi = current.value
        val old: OkHttpClient?
        val fresh: OkHttpClient
        synchronized(lock) {
            val ready = bound
            if (ready != null && boundTo == wifi) return ready
            old = ready
            fresh = clientFor(wifi)
            bound = fresh
            boundTo = wifi
        }
        old?.connectionPool?.evictAll()
        return fresh
    }

    /** A client whose sockets are opened on [network] (on the default network when it is null). */
    fun clientFor(network: Network?): OkHttpClient {
        val builder = baseClient.newBuilder()
            // Connections are pooled by address, and the address does not include the socket factory: a pool
            // shared between networks could hand out a connection made on the wrong one.
            .connectionPool(ConnectionPool())
            // a proxy configured for the default network has nothing to do with the unit
            .proxy(Proxy.NO_PROXY)
        if (network != null) builder.socketFactory(network.socketFactory)
        return builder.build()
    }

    /**
     * The IPv4 address of the gateway of the Wi-Fi network: on the access point of a unit that is the unit
     * itself. Null when unknown.
     */
    fun gatewayAddress(): String? {
        val wifi = current.value ?: return null
        val routes = try {
            connectivity?.getLinkProperties(wifi)?.routes
        } catch (e: RuntimeException) {
            null
        } ?: return null
        for (route in routes) {
            val gateway = route.gateway
            if (route.isDefaultRoute && gateway is Inet4Address && !gateway.isAnyLocalAddress) return gateway.hostAddress
        }
        return null
    }
}

/**
 * Keeps the Wi-Fi radio of the phone out of power save while a capture runs. In power save the radio sleeps
 * between the beacons of the access point, and every acknowledgement of a pattern waits for the next beacon:
 * up to 100 ms and more on a path that otherwise takes a few.
 *
 * The low-latency mode works only while the app is in the foreground with the screen on, which is when a
 * capture runs anyway. Needs the WAKE_LOCK permission.
 */
class WifiLowLatencyLock(context: Context) {

    private val wifiLock: WifiManager.WifiLock? = try {
        val manager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        manager?.createWifiLock(lockMode(), TAG)?.apply { setReferenceCounted(false) }
    } catch (e: RuntimeException) {
        null
    }

    /** True between [acquire] and [release], when the system granted the lock. */
    val isHeld: Boolean
        get() = try {
            wifiLock?.isHeld == true
        } catch (e: RuntimeException) {
            false
        }

    /** Harmless when already held; quietly does nothing on a device that refuses the lock. */
    fun acquire() {
        try {
            wifiLock?.acquire()
        } catch (e: RuntimeException) {
            // no permission, or too many locks: the capture works without it, only slower
        }
    }

    /** Harmless when not held. */
    fun release() {
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (e: RuntimeException) {
            // released behind our back
        }
    }

    private companion object {
        const val TAG = "LianaMapper.capture"

        @Suppress("DEPRECATION") // WIFI_MODE_FULL_HIGH_PERF is what the releases before the low-latency mode have
        fun lockMode(): Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else WifiManager.WIFI_MODE_FULL_HIGH_PERF
    }
}
