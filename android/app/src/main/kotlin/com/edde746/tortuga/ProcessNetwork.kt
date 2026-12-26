package com.edde746.tortuga

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import com.edde746.tortuga.app.AppBootstrap
import com.edde746.tortuga.net.NetworkState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The device's default network, for the whole process: followed from the process's start ([start]), so
 * the shared cores hear it with or without an activity (the download worker runs without one). Every core the
 * process has ([boots]: the product's, a debug launch's dev session) gets each change ([AppBootstrap.onNetworkChanged]:
 * offline states, Wi-Fi only downloads, the trackers' replay when it comes back); one built later is told the current
 * state ([tell]). Main thread.
 */
internal class ProcessNetwork(context: Context, private val boots: () -> List<AppBootstrap>) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    /** The default network now: from the system at [start], [NetworkState.ONLINE] before. */
    var state: NetworkState = NetworkState.ONLINE
        private set

    private val mutableVpn = MutableStateFlow(false)

    /**
     * The default network is a VPN's that counts as metered: the system judges what the app asks of its network on the
     * VPN, not what it runs over. A VPN whose app declares it unmetered is asked for as any network is.
     */
    val vpn: StateFlow<Boolean> = mutableVpn.asStateFlow()

    /** The default network the state is about; a lost network that isn't it (one replaced already) changes nothing. */
    private var current: Network? = null
    private var capabilities: NetworkCapabilities? = null

    /** The networks that aren't VPNs, which one may run over. */
    private val others = HashMap<Network, NetworkLink>()

    /**
     * Follows [others]: the Wi-Fi under a VPN can turn metered while the VPN's own capabilities, metered all along, stay
     * as they are.
     */
    private val othersCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            others[network] = capabilities.link()
            read()
        }

        override fun onLost(network: Network) {
            others -= network
            read()
        }
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            current = network
            this@ProcessNetwork.capabilities = capabilities
            read()
        }

        override fun onLost(network: Network) {
            if (network != current) return
            current = null
            capabilities = null
            read()
        }
    }

    /** Reads the default network and follows it from now on; its callbacks come on the main thread. */
    fun start() {
        val connectivity = connectivity ?: return
        current = connectivity.activeNetwork
        capabilities = current?.let(connectivity::getNetworkCapabilities)
        // allNetworks is deprecated for callbacks, which follow it from here on.
        @Suppress("DEPRECATION")
        for (network in connectivity.allNetworks) {
            val capabilities = connectivity.getNetworkCapabilities(network) ?: continue
            if (FOLLOWED.all(capabilities::hasCapability)) others[network] = capabilities.link()
        }
        mutableVpn.value = capabilities?.meteredVpn() == true
        state = capabilities?.state() ?: NetworkState.OFFLINE
        val handler = Handler(Looper.getMainLooper())
        connectivity.registerDefaultNetworkCallback(callback, handler)
        val followed = NetworkRequest.Builder().apply { FOLLOWED.forEach(::addCapability) }.build()
        connectivity.registerNetworkCallback(followed, othersCallback, handler)
    }

    /** [boot] was just built: it learns the network as it is. */
    fun tell(boot: AppBootstrap) {
        boot.onNetworkChanged(state.online, state.metered)
    }

    /** The default network's state, read again as it or one under it changed. */
    private fun read() {
        mutableVpn.value = capabilities?.meteredVpn() == true
        val state = capabilities?.state() ?: NetworkState.OFFLINE
        if (state == this.state) return
        this.state = state
        boots().forEach { it.onNetworkChanged(state.online, state.metered) }
    }

    private fun NetworkCapabilities.state() = NetworkState(
        online = hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        metered = metered(link(), others.values),
    )

    private fun NetworkCapabilities.meteredVpn() =
        hasTransport(NetworkCapabilities.TRANSPORT_VPN) && !hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)

    private fun NetworkCapabilities.link() = NetworkLink(
        transports = TRANSPORTS.filterTo(mutableSetOf(), ::hasTransport),
        unmetered = hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
    )

    private companion object {
        /** What [others] have: the internet, for every app, over no VPN (all but the first a request's defaults). */
        val FOLLOWED = listOf(
            NetworkCapabilities.NET_CAPABILITY_INTERNET,
            NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED,
            NetworkCapabilities.NET_CAPABILITY_TRUSTED,
            NetworkCapabilities.NET_CAPABILITY_NOT_VPN,
        )
        val TRANSPORTS = listOf(
            NetworkCapabilities.TRANSPORT_CELLULAR,
            NetworkCapabilities.TRANSPORT_WIFI,
            NetworkCapabilities.TRANSPORT_ETHERNET,
            NetworkCapabilities.TRANSPORT_BLUETOOTH,
            NetworkCapabilities.TRANSPORT_VPN,
        )
    }
}

/** A network as [metered] reads it: its transports (`NetworkCapabilities.TRANSPORT_*`) and whether it is unmetered. */
internal class NetworkLink(val transports: Set<Int>, val unmetered: Boolean)

/**
 * Whether the [default] network costs per byte. A VPN counts as metered unless its app declares it unmetered, which many
 * VPN apps don't, whatever it runs over; it costs what the networks under it cost: those of [others] (the device's other
 * networks) that aren't VPNs and have a transport the VPN lists beside its own (a VPN over Wi-Fi lists Wi-Fi). A VPN with
 * none of them under it, or one metered, is metered.
 */
internal fun metered(default: NetworkLink, others: Collection<NetworkLink>): Boolean {
    if (default.unmetered) return false
    val vpn = NetworkCapabilities.TRANSPORT_VPN
    if (vpn !in default.transports) return true
    val under = others.filter { vpn !in it.transports && it.transports.any { t -> t in default.transports } }
    return under.isEmpty() || under.any { !it.unmetered }
}
