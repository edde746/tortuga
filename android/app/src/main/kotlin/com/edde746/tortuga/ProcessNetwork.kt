package com.edde746.tortuga

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import com.edde746.tortuga.app.AppBootstrap
import com.edde746.tortuga.net.NetworkState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The device's default network, for the whole process: one callback, registered as the process starts ([start]), so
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

    /** The default network is a VPN's: the system judges what the app asks of its network on the VPN, not what it runs over. */
    val vpn: StateFlow<Boolean> = mutableVpn.asStateFlow()

    /** The default network the state is about; a lost network that isn't it (one replaced already) changes nothing. */
    private var current: Network? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            current = network
            mutableVpn.value = capabilities.vpn()
            report(capabilities.state())
        }

        override fun onLost(network: Network) {
            if (network != current) return
            current = null
            mutableVpn.value = false
            report(NetworkState.OFFLINE)
        }
    }

    /** Reads the default network and follows it from now on; its callbacks come on the main thread. */
    fun start() {
        val connectivity = connectivity ?: return
        val active = connectivity.activeNetwork
        current = active
        val capabilities = active?.let(connectivity::getNetworkCapabilities)
        mutableVpn.value = capabilities?.vpn() == true
        state = capabilities?.state() ?: NetworkState.OFFLINE
        connectivity.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
    }

    /** [boot] was just built: it learns the network as it is. */
    fun tell(boot: AppBootstrap) {
        boot.onNetworkChanged(state.online, state.metered)
    }

    private fun report(state: NetworkState) {
        if (state == this.state) return
        this.state = state
        boots().forEach { it.onNetworkChanged(state.online, state.metered) }
    }

    private fun NetworkCapabilities.state() = NetworkState(
        online = hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        metered = metered(link(), if (vpn()) others() else emptyList()),
    )

    private fun NetworkCapabilities.vpn() = hasTransport(NetworkCapabilities.TRANSPORT_VPN)

    // The device's networks besides the default; allNetworks is deprecated for callbacks, which a one-off read doesn't need.
    @Suppress("DEPRECATION")
    private fun others(): List<NetworkLink> = connectivity?.allNetworks.orEmpty().mapNotNull { connectivity?.getNetworkCapabilities(it)?.link() }

    private fun NetworkCapabilities.link() = NetworkLink(
        transports = TRANSPORTS.filterTo(mutableSetOf(), ::hasTransport),
        unmetered = hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
    )

    private companion object {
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
internal fun metered(default: NetworkLink, others: List<NetworkLink>): Boolean {
    if (default.unmetered) return false
    val vpn = NetworkCapabilities.TRANSPORT_VPN
    if (vpn !in default.transports) return true
    val under = others.filter { vpn !in it.transports && it.transports.any { t -> t in default.transports } }
    return under.isEmpty() || under.any { !it.unmetered }
}
