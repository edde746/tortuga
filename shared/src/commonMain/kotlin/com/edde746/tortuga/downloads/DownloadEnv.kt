package com.edde746.tortuga.downloads

import com.edde746.tortuga.addons.AddonAggregator
import com.edde746.tortuga.data.downloads.DownloadRepository
import com.edde746.tortuga.data.library.LibraryRepository
import com.edde746.tortuga.data.settings.DeviceSettings
import com.edde746.tortuga.data.settings.DeviceSettingsRepository
import com.edde746.tortuga.data.settings.SettingsRepository
import com.edde746.tortuga.data.streams.StreamHistoryRepository
import com.edde746.tortuga.model.Descriptor
import com.edde746.tortuga.model.MetaItem
import com.edde746.tortuga.net.NetworkState
import com.edde746.tortuga.playback.resolve.StreamResolver
import com.edde746.tortuga.playback.subtitles.SubtitleResolver
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock

/** What the download engine's parts share: the graph's services, the platform and the device's settings as they are now. */
internal class DownloadEnv(
    val repo: DownloadRepository,
    val platform: DownloadPlatform,
    val files: DownloadFiles,
    val resolver: StreamResolver,
    val aggregator: AddonAggregator,
    val subtitles: SubtitleResolver,
    val http: HttpClient,
    val settings: SettingsRepository,
    val deviceSettings: DeviceSettingsRepository,
    val library: LibraryRepository,
    val streamHistory: StreamHistoryRepository,
    /** A profile's installed addons, in order. */
    val addons: suspend (profileId: String) -> List<Descriptor>,
    /** Whether a profile may have the title, known by the ids too: false for one a kids profile's rules block, or can't judge now. */
    val allows: suspend (profileId: String, title: MetaItem, ids: Set<String>) -> Boolean,
    val network: StateFlow<NetworkState>,
    /** Whether the app is in the foreground ([com.edde746.tortuga.app.AppGraph.foreground]). */
    val foreground: StateFlow<Boolean>,
    /** `Tortuga/<version>`, sent with every transfer unless the stream asks for its own. */
    val userAgent: String,
    /** Where file operations run. */
    val io: CoroutineContext,
    val clock: Clock,
) {
    /** This device's settings, as last read (the manager follows them); null before the first read. */
    val device = MutableStateFlow<DeviceSettings?>(null)

    /** Wi-Fi only as it applies: the setting, else the platform's default, else off. */
    fun wifiOnly(): Boolean = device.value?.downloadWifiOnly ?: platform.wifiOnlyDefault ?: false

    /** The network lets downloads run: online, and unmetered when [wifiOnly]. */
    fun networkAllows(state: NetworkState = network.value): Boolean = state.online && !(wifiOnly() && state.metered)

    /** The directory of the location [id] now; null when it's gone (an SD card removed). Asks the platform on [io]. */
    suspend fun locationPath(id: String): String? =
        withContext(io) { platform.locations() }.firstOrNull { it.id == id }?.path ?: DownloadLocation.folderPath(id)

    /**
     * The directory of the location [id] when it can be told there which files it has; null otherwise. The device's own
     * storage always is (a device set up from a backup has none of the files, nor their folders); a card or a picked
     * folder, whose empty mount folder can outlast the volume, while the top folder of [relativePath] is in it (null:
     * while the folder itself is there).
     */
    suspend fun presentPath(id: String, relativePath: String?): String? = withContext(io) {
        val location = platform.locations().firstOrNull { it.id == id }
        val directory = location?.path ?: DownloadLocation.folderPath(id) ?: return@withContext null
        val shows = if (relativePath == null) Path(directory) else child(directory, relativePath.substringBefore('/'))
        directory.takeIf { location?.removable == false || files.exists(shows) }
    }

    /** Runs a file operation on [io]. */
    suspend fun <T> io(block: DownloadFiles.() -> T): T = withContext(io) { files.block() }

    /**
     * Creates [relativeDirectory] under [directory] (the location's), the location's own directory included; a top
     * directory created now is excluded from backups ([DownloadPlatform.excludeFromBackup]). False when that fails.
     */
    fun createDirectories(directory: String, relativeDirectory: String): Boolean {
        val top = child(directory, relativeDirectory.substringBefore('/'))
        val existed = files.exists(top)
        if (!files.createDirectories(child(directory, relativeDirectory))) return false
        if (!existed) platform.excludeFromBackup(top.toString())
        return true
    }

    /** The addons of [id]'s owners, each once, in their order (the first owner's first). */
    suspend fun ownerAddons(id: Long): List<Descriptor> =
        repo.owners(id).flatMap { addons(it) }.distinctBy { it.transportUrl }
}
