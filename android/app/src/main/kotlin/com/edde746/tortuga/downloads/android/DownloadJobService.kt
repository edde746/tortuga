package com.edde746.tortuga.downloads.android

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.annotation.RequiresApi
import com.edde746.tortuga.TortugaApplication
import com.edde746.tortuga.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/**
 * Where downloads the user started run on Android 14+ ([DownloadJob] schedules it): a user-initiated data transfer job
 * with the downloads' notification. Unlike the [DownloadWorker]'s foreground service it starts again from the
 * background once its network is back, with its notification and without a time limit, so a download goes on after the
 * Wi-Fi dropped with the phone locked. It ends once no queue has been active for a moment, and runs again later when
 * downloads wait for the network or a server then. Started in a process of its own (the app was killed, the device
 * restarted), it builds the product's graph, whose manager resumes the queue.
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
internal class DownloadJobService : JobService() {
    private val scope = MainScope()
    private var run: Job? = null
    private val downloads get() = (application as TortugaApplication).downloads

    override fun onStartJob(params: JobParameters): Boolean {
        Log.i(TAG) { "Starting the download job" }
        val downloads = downloads
        downloads.jobRuns = true
        run = scope.launch {
            val again = try {
                downloads.ensureInstalled()
                downloads.notifications.ensureChannel()
                setNotification(params, DownloadNotifications.ID, downloads.notifications.build(), JOB_END_NOTIFICATION_POLICY_REMOVE)
                downloads.retryUnreachable()
                withTimeoutOrNull(AndroidDownloads.START_GRACE) { downloads.active.first { it } }
                // Again when the queue has work anew as it ends: the job counts as scheduled until it finished.
                while (downloads.active.first()) {
                    downloads.serve(offlineGrace = OFFLINE_GRACE) {
                        while (true) {
                            delay(AndroidDownloads.UPDATE_INTERVAL)
                            downloads.notifications.update()
                        }
                    }
                }
                downloads.waitingForNetwork()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, e) { "The download job failed" }
                false
            }
            downloads.jobRuns = false
            jobFinished(params, again)
        }
        return true
    }

    /** The system stops the job, its network gone most often: it runs again when it can. */
    override fun onStopJob(params: JobParameters): Boolean {
        Log.i(TAG) { "Download job stopped (reason ${params.stopReason})" }
        downloads.jobRuns = false
        run?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "Downloads"

        /**
         * With the network away the system stops the job itself, which runs again as soon as the network is back; a job
         * that ended on its own would wait out a backoff first.
         */
        val OFFLINE_GRACE = 30.seconds
    }
}

/** The one scheduled [DownloadJobService] job. Main thread. */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
internal class DownloadJob(private val context: Context) {
    private val jobs = context.getSystemService(JobScheduler::class.java)

    /** The network the scheduled job (it may be running) asks for; null when none is scheduled. */
    val scheduledOn: DownloadNetwork?
        get() = jobs.getPendingJob(ID)?.extras?.getString(NETWORK)?.let { name -> DownloadNetwork.entries.firstOrNull { it.name == name } }

    /**
     * Schedules the job on [network], in place of the one there; false when the system refuses it: only an
     * app the user sees may start a user's data transfer.
     */
    fun schedule(network: DownloadNetwork): Boolean {
        val builder = JobInfo.Builder(ID, ComponentName(context, DownloadJobService::class.java))
            .setUserInitiated(true)
            .setPersisted(true)
            .setExtras(PersistableBundle().apply { putString(NETWORK, network.name) })
        val request = network.request()
        if (request != null) builder.setRequiredNetwork(request) else builder.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        return jobs.schedule(builder.build()) == JobScheduler.RESULT_SUCCESS
    }

    fun cancel() = jobs.cancel(ID)

    private companion object {
        /** Apart from WorkManager's job ids, which count up from 0. */
        const val ID = 0x7D010001
        const val NETWORK = "network"
    }
}
