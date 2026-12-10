package com.edde746.tortuga.trackers

import com.edde746.tortuga.log.Log
import dev.edde746.trackers.TrackerApp
import dev.edde746.trackers.TrackerLogger
import dev.edde746.trackers.TrackerProvider
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.TrackerSetup
import dev.edde746.trackers.trackerProvider
import io.ktor.client.HttpClient

/**
 * This build's client registrations. A blank value makes the services that need it unavailable, so a
 * build without registrations offers no tracker at all. Client ids ship in the binary, as for every native client of
 * these services; MyAnimeList's and AniList's secrets stay on the relay.
 *
 * @param relayBaseUrl the OAuth relay's base URL (MyAnimeList, AniList).
 */
data class TrackerConfig(
    val traktClientId: String = "",
    val simklClientId: String = "",
    val mdblistClientId: String = "",
    val malClientId: String = "",
    val relayBaseUrl: String = "",
) {
    override fun toString(): String = "TrackerConfig(relayBaseUrl=$relayBaseUrl)"
}

/**
 * The services this build can connect, in [TrackerService] order: each one whose registration [config] carries.
 * Trakt, Simkl and MDBList need their client ids, MyAnimeList its client id (for refreshes) and the relay, AniList the
 * relay. A service left out is reported as unavailable, never half-offered.
 *
 * Every provider also implements [dev.edde746.trackers.catalog.TrackerCatalogProvider].
 */
fun trackerProviders(http: HttpClient, config: TrackerConfig): List<TrackerProvider> = TrackerService.entries.mapNotNull { service ->
    val available = when (service) {
        TrackerService.TRAKT -> config.traktClientId.isNotBlank()
        TrackerService.SIMKL -> config.simklClientId.isNotBlank()
        TrackerService.MDBLIST -> config.mdblistClientId.isNotBlank()
        TrackerService.MYANIMELIST -> config.malClientId.isNotBlank() && config.relayBaseUrl.isNotBlank()
        TrackerService.ANILIST -> config.relayBaseUrl.isNotBlank()
        else -> false
    }
    if (available) trackerProvider(trackerSetup(http), service, config.clientId(service)) else null
}

/**
 * What the tracker clients run with in the apps and on the account server: [http], this app's name to the services
 * that ask, at most [maxBodyBytes] of one answer, and their log lines in the app's log ([TORTUGA_TRACKER_LOGGER]).
 */
fun trackerSetup(http: HttpClient, maxBodyBytes: Long = MAX_APP_ANSWER_BYTES): TrackerSetup =
    TrackerSetup(http, TORTUGA_TRACKER_APP, maxBodyBytes, logger = TORTUGA_TRACKER_LOGGER)

/** The client ID [service]'s grants are issued to in this build: what a sign-in hands the account server. */
fun TrackerConfig.clientId(service: TrackerService): String = when (service) {
    TrackerService.TRAKT -> traktClientId
    TrackerService.SIMKL -> simklClientId
    TrackerService.MDBLIST -> mdblistClientId
    TrackerService.MYANIMELIST -> malClientId
    else -> ""
}

/** How the apps and the account server name themselves to the services that ask (Simkl). */
val TORTUGA_TRACKER_APP: TrackerApp = TrackerApp(name = "tortuga", version = "1")

/** The apps' cap on one answer: 32 MiB, far above the longest list a service sends whole (Simkl's plan-to-watch). */
const val MAX_APP_ANSWER_BYTES: Long = 32L * 1024 * 1024

/** The tracker clients' log lines, through [Log], so they are redacted and filtered as the app's own. */
val TORTUGA_TRACKER_LOGGER: TrackerLogger = TrackerLogger { level, message ->
    val appLevel = when (level) {
        TrackerLogger.Level.DEBUG -> Log.Level.DEBUG
        TrackerLogger.Level.INFO -> Log.Level.INFO
        TrackerLogger.Level.WARN -> Log.Level.WARN
        TrackerLogger.Level.ERROR -> Log.Level.ERROR
    }
    Log.log(appLevel, "trackers", null) { message }
}
