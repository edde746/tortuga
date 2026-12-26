package com.edde746.tortuga.downloads.android

import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.edde746.tortuga.log.Log
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * The network downloads run on: any, or for Wi-Fi only an unmetered Wi-Fi or Ethernet one. The system judges a job's or
 * worker's network on the app's default one, a VPN's while one is up, and counts a VPN metered unless its app declares
 * it unmetered, so [WIFI_UNDER_VPN] asks for a VPN over Wi-Fi or Ethernet, metered or not; the queue itself knows what
 * the network under the VPN costs (`ProcessNetwork`) and holds the downloads back on a metered one.
 *
 * @property tag what a worker for this network is tagged with. "downloads:wifi" was 1.0.0's for Wi-Fi only: never again.
 */
internal enum class DownloadNetwork(val tag: String) {
    ANY("downloads:connected"),
    UNMETERED_WIFI("downloads:unmetered-wifi"),
    WIFI_UNDER_VPN("downloads:vpn-over-wifi");

    /**
     * Whether what runs on this network does where [wanted] is asked for: once the VPN is gone, what was scheduled for it
     * goes on on the Wi-Fi, as another may not be scheduled with the app in the background.
     */
    fun serves(wanted: DownloadNetwork): Boolean = this == wanted || this == WIFI_UNDER_VPN && wanted == UNMETERED_WIFI

    /** Whether a worker with [tags] runs on a network that serves this one. */
    fun servedBy(tags: Set<String>): Boolean = entries.any { it.tag in tags && it.serves(this) }

    /**
     * The network asked for; null for any. With NOT_METERED in it, a metered Wi-Fi (a hotspot) stops the worker or the
     * job and keeps it waiting without waking it, and it starts again as soon as the Wi-Fi is unmetered.
     */
    fun request(): NetworkRequest? {
        if (this == ANY) return null
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
        if (this == UNMETERED_WIFI) request.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        return request.build()
    }
}

/**
 * Has downloads run while a queue is active, on the network Wi-Fi only asks for: Wi-Fi or Ethernet (a VPN over them
 * included), else any connected network. On Android 14+ that is the user's data transfer job ([DownloadJobService]),
 * which only an app on screen can schedule; without one (before Android 14, or for work queued in the background, as
 * Keep synced does, until the app is next on screen) one [DownloadWorker] is enqueued (unique work). Never both: the
 * job's scheduling cancels the worker, whose transfers go on in the job. Either is enqueued again (replacing what's
 * there) when there is none, when the constraint changed, Wi-Fi only's as a VPN comes up too (the running one stops; its
 * transfers queue again and continue in the new one), or when it waits out a retry's backoff although the network is
 * back. It ends on its own once no queue is active. Main thread.
 */
internal class DownloadScheduler(context: Context, private val downloads: AndroidDownloads, private val vpn: StateFlow<Boolean>) {
    private val workManager: WorkManager by lazy { WorkManager.getInstance(context) }
    private val scope = MainScope()
    private val job = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) DownloadJob(context) else null

    /** Wi-Fi only while a queue is active; null while none is. */
    private val wanted = MutableStateFlow<Boolean?>(null)
    private var started = false

    /** [schedule] was called since the worker or the job was last enqueued. */
    private var asked = false

    /** A queue has work: the job or the worker runs, on an unmetered network when [wifiOnly]. */
    fun schedule(wifiOnly: Boolean) {
        wanted.value = wifiOnly
        asked = true
        if (started) return
        started = true
        scope.launch {
            // The app on screen again can hand the worker's downloads to the job.
            val shown = merge(flowOf(0), downloads.foregrounds.drop(1).onEach { delay(AndroidDownloads.FOREGROUND_SETTLE) })
            combine(wanted, vpn, workManager.getWorkInfosForUniqueWorkFlow(WORK), shown) { wifiOnly, vpn, infos, _ ->
                when (wifiOnly) {
                    null -> null
                    false -> DownloadNetwork.ANY
                    true -> if (vpn) DownloadNetwork.WIFI_UNDER_VPN else DownloadNetwork.UNMETERED_WIFI
                } to infos
            }.collect { (network, infos) -> if (network != null) reconcile(network, infos) }
        }
    }

    /** No queue has work: the running worker ends by itself; one waiting for its network stays for when it's back. */
    fun idle() {
        wanted.value = null
    }

    private fun reconcile(network: DownloadNetwork, infos: List<WorkInfo>) {
        val work = infos.firstOrNull { !it.state.isFinished }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && job != null && runsInJob(job, network)) {
            asked = false
            if (work != null) workManager.cancelUniqueWork(WORK)
            return
        }
        val replace = when {
            // A worker that failed (it threw) isn't started over and over: only when the queue asks again.
            work == null -> asked || infos.none { it.state == WorkInfo.State.FAILED }
            // One 1.0.0 left, for Wi-Fi only, is no network's: it is replaced, so it can't wait behind a VPN for good.
            !network.servedBy(work.tags) -> true
            // A retry waiting for its backoff (DownloadWorker ended while the network was away), and the network is back.
            work.state == WorkInfo.State.ENQUEUED && work.runAttemptCount > 0 -> true
            else -> false
        }
        if (!replace) return
        Log.i(TAG) { "Scheduling the download worker (network=$network, was ${work?.state})" }
        asked = false
        workManager.enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, request(network))
    }

    /**
     * The data transfer job has the downloads: scheduled before, or now that it can be. One that waits out a backoff
     * while the queue asks for it is scheduled anew, so it starts at once.
     */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun runsInJob(job: DownloadJob, network: DownloadNetwork): Boolean {
        val on = job.scheduledOn
        val scheduled = on != null && on.serves(network)
        if (scheduled && (downloads.jobRuns || !asked)) return true
        if (job.schedule(network)) {
            Log.i(TAG) { "Scheduled the download job (network=$network)" }
            return true
        }
        if (!scheduled) job.cancel()
        return scheduled
    }

    private fun request(network: DownloadNetwork) = OneTimeWorkRequestBuilder<DownloadWorker>()
        .setConstraints(constraints(network))
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RETRY_SECONDS, TimeUnit.SECONDS)
        .addTag(network.tag)
        .build()

    // The unmetered network type below Android 9, which takes no request: judged on the VPN, it waits behind most VPNs.
    private fun constraints(network: DownloadNetwork): Constraints = Constraints.Builder().apply {
        val request = network.request()
        when {
            request == null -> setRequiredNetworkType(NetworkType.CONNECTED)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> setRequiredNetworkRequest(request, NetworkType.UNMETERED)
            else -> setRequiredNetworkType(NetworkType.UNMETERED)
        }
    }.build()

    private companion object {
        const val TAG = "Downloads"
        const val WORK = "downloads"
        const val RETRY_SECONDS = 30L
    }
}
