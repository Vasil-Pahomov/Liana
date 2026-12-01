package io.github.vasilpahomov.lianamapper.app.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.net.Inet4Address
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A unit that announces itself on the network. */
data class DiscoveredUnit(
    /** the mDNS instance name, which is the host name of the unit: "liana-a1b2c3" */
    val name: String,
    /** IPv4 literal: what [OkHttpMapperLink] takes */
    val address: String,
    /** the HTTP port */
    val port: Int,
    /** the WebSocket port from the TXT record "ws"; null when the record did not come (GET /api/info tells it) */
    val wsPort: Int?,
)

/**
 * Finds the units of the local network by their mDNS service "_liana._tcp" (docs/mapping.md, section 2.3).
 *
 * One code path for Android 8 to 15: discoverServices() and resolveService(), the latter deprecated since
 * Android 14 but working, one resolve at a time through [SerialResolveQueue]. Only IPv4 addresses are taken:
 * a unit has no other, and the link wants a literal.
 *
 * The callbacks of NsdManager come on a thread of its own; everything is passed on to the main thread, which is
 * the only one that touches the state here. [start] and [stop] may be called from any thread and take effect in
 * the order they were called.
 */
class UnitDiscovery(context: Context) {

    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val main = Handler(Looper.getMainLooper())

    private val unitsFlow = MutableStateFlow<List<DiscoveredUnit>>(emptyList())
    private val searchingFlow = MutableStateFlow(false)

    /** The units seen now, by name. A unit that stops announcing itself leaves the list; [stop] empties it. */
    val units: StateFlow<List<DiscoveredUnit>> = unitsFlow.asStateFlow()

    /** True while the system is searching: between a [start] it accepted and [stop]. */
    val searching: StateFlow<Boolean> = searchingFlow.asStateFlow()

    /** main thread only */
    private var search: Search? = null

    /** Starts searching. Harmless while searching. */
    fun start() {
        main.post {
            val manager = nsd
            if (search == null && manager != null) {
                val s = Search(manager)
                search = s
                try {
                    manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, s)
                } catch (e: RuntimeException) {
                    search = null
                }
            }
        }
    }

    /** Stops searching and forgets what was found. Harmless when not searching. */
    fun stop() {
        main.post {
            val s = search
            if (s != null) {
                search = null
                try {
                    s.manager.stopServiceDiscovery(s)
                } catch (e: RuntimeException) {
                    // the system never took the listener, or has dropped it already
                }
                unitsFlow.value = emptyList()
                searchingFlow.value = false
            }
        }
    }

    /** One run of the discovery. A listener must not be registered twice, so every [start] makes a new one. */
    private inner class Search(val manager: NsdManager) : NsdManager.DiscoveryListener {
        private val queue = SerialResolveQueue<String>(MAX_RESOLVE_ATTEMPTS)

        /** the services as discovery reported them, by instance name: what resolveService() takes */
        private val found = HashMap<String, NsdServiceInfo>()
        private val resolved = HashMap<String, DiscoveredUnit>()

        /** grows with every resolve that is started or over: tells the answer of the current one from late ones */
        private var resolveId = 0
        private var notBeforeMs = 0L

        /** On the main thread, and only while this search is the current one. */
        private fun onMain(block: () -> Unit) {
            main.post { if (search === this) block() }
        }

        override fun onDiscoveryStarted(serviceType: String) = onMain { searchingFlow.value = true }

        override fun onDiscoveryStopped(serviceType: String) = Unit

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = onMain {
            // the listener is not registered: the next start() begins anew
            search = null
            searchingFlow.value = false
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            val name = serviceInfo.serviceName ?: return
            onMain {
                found[name] = serviceInfo
                queue.offer(name)
                pump()
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            val name = serviceInfo.serviceName ?: return
            onMain {
                found.remove(name)
                queue.drop(name)
                if (resolved.remove(name) != null) publish()
            }
        }

        private fun pump() {
            if (SystemClock.uptimeMillis() < notBeforeMs) return // a pump is scheduled for then
            while (true) {
                val name = queue.poll() ?: return
                val info = found[name]
                if (info == null) {
                    queue.finish(name, retry = false)
                    continue
                }
                val id = ++resolveId
                // a new listener for every call: the system refuses one that is in use
                val listener = object : NsdManager.ResolveListener {
                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) = onMain {
                        if (id == resolveId) onResolved(name, serviceInfo)
                    }

                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = onMain {
                        if (id == resolveId) onFailed(name)
                    }
                }
                try {
                    @Suppress("DEPRECATION") // the replacement needs Android 14; this one works on all of 8..15
                    manager.resolveService(info, listener)
                } catch (e: RuntimeException) {
                    onFailed(name)
                    return
                }
                // an answer that never comes (the unit left in the middle) must not block the queue
                main.postDelayed({ if (search === this && id == resolveId) onFailed(name) }, RESOLVE_TIMEOUT_MS)
                return
            }
        }

        private fun onResolved(name: String, info: NsdServiceInfo) {
            resolveId++
            val address = ipv4Of(info)?.hostAddress
            val wanted = name in found
            if (address != null && wanted) {
                resolved[name] = DiscoveredUnit(name, address, info.port, wsPortOf(info))
                publish()
            }
            // A unit has an IPv4 address. An answer without one is asked for again, after a moment.
            if (queue.finish(name, retry = address == null && wanted)) pause()
            pump()
        }

        /**
         * FAILURE_ALREADY_ACTIVE (a resolve of the system is still running), an internal error of a daemon that
         * is restarting, no answer in time: all of them want a moment and another try.
         */
        private fun onFailed(name: String) {
            resolveId++
            queue.finish(name, retry = name in found)
            pause()
        }

        private fun pause() {
            notBeforeMs = SystemClock.uptimeMillis() + RETRY_DELAY_MS
            main.postDelayed({ if (search === this) pump() }, RETRY_DELAY_MS)
        }

        private fun publish() {
            unitsFlow.value = resolved.values.sortedBy { it.name }
        }
    }

    private companion object {
        const val SERVICE_TYPE = "_liana._tcp"
        const val TXT_WS_PORT = "ws"
        const val MAX_RESOLVE_ATTEMPTS = 4
        const val RETRY_DELAY_MS = 400L
        const val RESOLVE_TIMEOUT_MS = 8000L

        @Suppress("DEPRECATION") // getHost() is what the releases before Android 14 have
        fun ipv4Of(info: NsdServiceInfo): Inet4Address? {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // there the first address may well be an IPv6 link-local one
                for (address in info.hostAddresses) if (address is Inet4Address) return address
            }
            return info.host as? Inet4Address
        }

        fun wsPortOf(info: NsdServiceInfo): Int? {
            val text = info.attributes[TXT_WS_PORT]?.toString(Charsets.UTF_8) ?: return null
            return text.trim().toIntOrNull()?.takeIf { it in 1..65535 }
        }
    }
}
