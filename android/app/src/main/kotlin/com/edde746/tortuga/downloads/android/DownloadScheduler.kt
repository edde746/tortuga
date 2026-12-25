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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * Has downloads run while a queue is active, on the network Wi-Fi only asks for: Wi-Fi or Ethernet (a VPN over them
 * included), else any connected network. On Android 14+ that is the user's data transfer job ([DownloadJobService]),
 * which only an app on screen can schedule; without one (before Android 14, or for work queued in the background, as
 * Keep synced does, until the app is next on screen) one [DownloadWorker] is enqueued (unique work). Never both: the
 * job's scheduling cancels the worker, whose transfers go on in the job. Either is enqueued again (replacing what's
 * there) when there is none, when the constraint changed (the running one stops; its transfers queue again and continue
 * in the new one), or when it waits out a retry's backoff although the network is back. It ends on its own once no
 * queue is active. Main thread.
 */
internal class DownloadScheduler(context: Context, private val downloads: AndroidDownloads) {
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
            combine(wanted, workManager.getWorkInfosForUniqueWorkFlow(WORK), shown) { wifiOnly, infos, _ -> wifiOnly to infos }
                .collect { (wifiOnly, infos) -> if (wifiOnly != null) reconcile(wifiOnly, infos) }
        }
    }

    /** No queue has work: the running worker ends by itself; one waiting for its network stays for when it's back. */
    fun idle() {
        wanted.value = null
    }

    private fun reconcile(wifiOnly: Boolean, infos: List<WorkInfo>) {
        val work = infos.firstOrNull { !it.state.isFinished }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && job != null && runsInJob(job, wifiOnly)) {
            asked = false
            if (work != null) workManager.cancelUniqueWork(WORK)
            return
        }
        val replace = when {
            // A worker that failed (it threw) isn't started over and over: only when the queue asks again.
            work == null -> asked || infos.none { it.state == WorkInfo.State.FAILED }
            tag(wifiOnly) !in work.tags -> true
            // A retry waiting for its backoff (DownloadWorker ended while the network was away), and the network is back.
            work.state == WorkInfo.State.ENQUEUED && work.runAttemptCount > 0 -> true
            else -> false
        }
        if (!replace) return
        Log.i(TAG) { "Scheduling the download worker (wifiOnly=$wifiOnly, was ${work?.state})" }
        asked = false
        workManager.enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, request(wifiOnly))
    }

    /**
     * The data transfer job has the downloads: scheduled before, or now that it can be. One that waits out a backoff
     * while the queue asks for it is scheduled anew, so it starts at once.
     */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun runsInJob(job: DownloadJob, wifiOnly: Boolean): Boolean {
        val scheduled = job.isScheduled(wifiOnly)
        if (scheduled && (downloads.jobRuns || !asked)) return true
        if (job.schedule(wifiOnly, if (wifiOnly) unmeteredNetwork() else null)) {
            Log.i(TAG) { "Scheduled the download job (wifiOnly=$wifiOnly)" }
            return true
        }
        if (!scheduled) job.cancel()
        return scheduled
    }

    private fun request(wifiOnly: Boolean) = OneTimeWorkRequestBuilder<DownloadWorker>()
        .setConstraints(constraints(wifiOnly))
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RETRY_SECONDS, TimeUnit.SECONDS)
        .addTag(tag(wifiOnly))
        .build()

    // Wi-Fi only's: an unmetered Wi-Fi or Ethernet network, whether or not a VPN runs over it. The system counts a VPN
    // metered unless its app declares it unmetered, so the unmetered network type alone, which JobScheduler judges on
    // the app's default network (the VPN), would hold the worker back behind most VPNs; this request is met by the
    // network under the VPN. With NOT_METERED in it, a metered Wi-Fi (a hotspot) stops the worker or the job and keeps
    // it waiting without waking it, and it starts again as soon as the Wi-Fi is unmetered.
    private fun constraints(wifiOnly: Boolean): Constraints = Constraints.Builder().apply {
        when {
            !wifiOnly -> setRequiredNetworkType(NetworkType.CONNECTED)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> setRequiredNetworkRequest(unmeteredNetwork(), NetworkType.UNMETERED)
            else -> setRequiredNetworkType(NetworkType.UNMETERED)
        }
    }.build()

    private fun unmeteredNetwork(): NetworkRequest = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
        .build()

    private fun tag(wifiOnly: Boolean): String = if (wifiOnly) TAG_WIFI else TAG_CONNECTED

    private companion object {
        const val TAG = "Downloads"
        const val WORK = "downloads"
        // A worker enqueued with an earlier constraint for Wi-Fi only (unmetered, which held it back behind a VPN) has
        // another tag, so the next schedule replaces it.
        const val TAG_WIFI = "downloads:wifi"
        const val TAG_CONNECTED = "downloads:connected"
        const val RETRY_SECONDS = 30L
    }
}
