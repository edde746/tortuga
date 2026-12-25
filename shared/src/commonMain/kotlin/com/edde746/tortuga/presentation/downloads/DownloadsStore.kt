package com.edde746.tortuga.presentation.downloads

import com.edde746.tortuga.data.library.LibraryItem
import com.edde746.tortuga.data.library.WatchedBitField
import com.edde746.tortuga.data.settings.ProfileSettings
import com.edde746.tortuga.downloads.Download
import com.edde746.tortuga.downloads.DownloadManager
import com.edde746.tortuga.downloads.DownloadStatus
import com.edde746.tortuga.downloads.DownloadStorage
import com.edde746.tortuga.downloads.KeepSyncedRule
import com.edde746.tortuga.kids.KidsGate
import com.edde746.tortuga.model.MetaItem
import com.edde746.tortuga.net.NetworkState
import com.edde746.tortuga.playback.players.PlayerApp
import com.edde746.tortuga.playback.session.localPlayRequest
import com.edde746.tortuga.presentation.board.shownProgress
import com.edde746.tortuga.presentation.detail.hidesSpoilers
import com.edde746.tortuga.presentation.players.playWithMenu
import com.edde746.tortuga.strings.T
import com.edde746.tortuga.strings.onLanguageChange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch

/**
 * The Downloads screen's store (Library's Downloads section): [profileId]'s downloads on this device as they change,
 * grouped by title ([DownloadRows]), with live progress and speed, the storage used and free, and the actions on them.
 *
 * - A row's press ([open]) plays a completed download from the device, opens the Streams sheet in download mode for
 *   an episode no stream could be picked for, and opens the title otherwise. [perform] runs one of its
 *   [DownloadRow.actions] at once; one that fails says so ([DownloadsUiState.notice]), as do Pause all, Resume all and a
 *   group's delete.
 * - A group's delete ([deleteGroup]) deletes several downloads, so it asks first ([DownloadsUiState.deleteDialog]):
 *   [confirmDeleteGroup] deletes them, [dismissDeleteGroup] keeps them.
 * - A completed download whose file is gone fails as it is played (Play, a press, "Play with…"), its row saying why
 *   (its location unavailable, its file missing) and offering Retry and Delete; nothing opens
 *   ([DownloadManager.localVideo]'s `failIfGone`).
 * - A download plays with the title's meta of now where the addons give it at once, else with the one saved with it
 *   ([DownloadManager.metaToPlay]), so it plays offline.
 * - Offline ([network]), queued downloads say they wait for a connection ([DownloadsUiState.offlineNote]); once three
 *   in a row failed, a note says that the rest wait for Resume all ([DownloadsUiState.stoppedNote]).
 * - Player apps ([playerApps], where other apps can open the files): a completed download's row offers "Play with…"
 *   ([DownloadAction.PLAY_WITH]) Tortuga or one of them for this play ([playWith]).
 * - [cacheWording]: failures may speak of instant (cached) streams; Apple builds never do.
 * - While the profile has Keep synced rules, a row leads to their screen ([DownloadsUiState.keepSynced],
 *   [openKeepSynced]).
 * - On a kids profile ([kids]) the downloads and rules of a title it doesn't allow aren't listed; the files stay, and
 *   count as storage used.
 *
 * With the profile's settings blurring unwatched episodes, a row that shows an episode's still blurs it while its
 * title's library item has the episode neither watched nor started ([hidesSpoilers]), as Detail and the Calendar do.
 *
 * Call everything on the main thread; [release] ends it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DownloadsStore internal constructor(
    private val profileId: String,
    private val downloads: DownloadManager,
    private val network: StateFlow<NetworkState>,
    private val cacheWording: Boolean,
    private val host: DownloadsHost,
    parentScope: CoroutineScope,
    /** This device's player apps as they're found, where they can open the downloads' files; null otherwise. */
    private val playerApps: Flow<List<PlayerApp>>? = null,
    /** The profile's kids rules; without them every download is listed. */
    kids: KidsGate?,
    settings: Flow<ProfileSettings>,
    /** The profile's library item of a title, by its id, or by the title's meta where that is known. */
    private val libraryItem: (metaId: String, meta: MetaItem?) -> Flow<LibraryItem?>,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))

    private val titles = DownloadedTitles(profileId, downloads, kids)

    /** The downloads listed: [all] but those of titles a kids profile doesn't allow. */
    private var list: List<Download> = emptyList()
    private var all: List<Download> = emptyList()
    private var listKnown = false
    private var storage: DownloadStorage? = null
    private var online = network.value.online

    /** This device's player apps, for "Play with…". */
    private var players: List<PlayerApp> = emptyList()
    private var notice: String? = null

    /** The queue stopped after failures in a row ([DownloadManager.stoppedByFailures]). */
    private var stopped = false

    /**
     * The downloads whose still the profile may see, watched or started, while it blurs the others; null once it is known
     * to blur none. Empty until the setting and the watch states are read: no still shows before.
     */
    private var revealed: Set<Long>? = emptySet()

    private var rules: List<KeepSyncedRule> = emptyList()

    /** The group [deleteGroup] asks about; null while nothing is asked. */
    private var deleting: String? = null

    /** The last [play], which waits a moment for the title's meta before the player opens. */
    private var playing: Job? = null

    private val mutableState = MutableStateFlow(buildState())
    val state: StateFlow<DownloadsUiState> = mutableState.asStateFlow()

    init {
        scope.onLanguageChange(::publish)
        scope.launch {
            titles.downloads().collect {
                all = it
                listKnown = true
                publish()
            }
        }
        scope.launch {
            downloads.storage.collect {
                storage = it
                publish()
            }
        }
        scope.launch {
            network.collect {
                online = it.online
                publish()
            }
        }
        scope.launch {
            downloads.stoppedByFailures.collect {
                stopped = it
                publish()
            }
        }
        playerApps?.let { found ->
            scope.launch {
                found.collect {
                    players = it
                    publish()
                }
            }
        }
        scope.launch {
            val videos = downloads.downloads(profileId)
                .map { list -> list.filter { it.thumbnail != null }.map { Episode(it.id, it.type, it.metaId, it.videoId) } }
                .distinctUntilChanged()
            settings.map { it.blurUnwatched }.distinctUntilChanged()
                .flatMapLatest { on -> if (on) videos.flatMapLatest { seen(it) }.onStart { emit(emptySet()) } else flowOf(null) }
                .distinctUntilChanged()
                .collect {
                    revealed = it
                    publish()
                }
        }
        scope.launch {
            downloads.keepSyncedRules(profileId).collect {
                rules = it
                publish()
            }
        }
        downloads.refreshStorage()
    }

    /** A press on the row [id]: plays it when downloaded, picks a stream for an episode without one, else opens its title. */
    fun open(id: Long) {
        val download = find(id) ?: return
        when {
            download.status == DownloadStatus.COMPLETED -> play(download)
            download.needsStream -> pickStream(download)
            else -> host.openMeta(download.type, download.metaId)
        }
    }

    /**
     * Runs [action] (one of [DownloadRow.actions], but [DownloadAction.PLAY_WITH], whose pick [playWith] takes) on the
     * download [id].
     */
    fun perform(id: Long, action: DownloadAction) {
        val download = find(id) ?: return
        when (action) {
            DownloadAction.PLAY -> play(download)
            DownloadAction.PLAY_WITH -> error("Play with… is a submenu of players: playWith(id, playerId) plays the one picked")
            DownloadAction.PAUSE -> showFailure(downloads.pause(id), T.downloads.actionFailed)
            DownloadAction.RESUME -> showFailure(downloads.resume(id), T.downloads.actionFailed)
            DownloadAction.RETRY -> showFailure(downloads.retry(id), T.downloads.actionFailed)
            DownloadAction.PICK_STREAM -> pickStream(download)
            DownloadAction.CANCEL -> showFailure(downloads.cancel(profileId, id), T.downloads.actionFailed)
            DownloadAction.DELETE -> showFailure(downloads.delete(profileId, id), T.downloads.actionFailed)
            DownloadAction.OPEN_DETAIL -> host.openMeta(download.type, download.metaId)
        }
    }

    /** Plays the completed download [id] once in the player [playerId] ([DownloadsUiState.playWith]). */
    fun playWith(id: Long, playerId: String) {
        val download = find(id)?.takeIf { it.status == DownloadStatus.COMPLETED } ?: return
        play(download, playerId)
    }

    /** Asks before deleting every download of the group [key] ([DownloadGroup.key]): [DownloadsUiState.deleteDialog]. */
    fun deleteGroup(key: String) {
        deleting = key
        publish()
    }

    /** Deletes every download of the group [DownloadsUiState.deleteDialog] asked about. */
    fun confirmDeleteGroup() {
        val key = deleting ?: return
        deleting = null
        publish()
        showFailure(downloads.deleteMeta(profileId, key), T.downloads.actionsFailed)
    }

    /** [DownloadsUiState.deleteDialog] was dismissed: the downloads stay. */
    fun dismissDeleteGroup() {
        deleting = null
        publish()
    }

    /** Pauses every queued or running download ([DownloadsUiState.pauseAllText]). */
    fun pauseAll() = showFailure(downloads.pauseAll(profileId), T.downloads.actionsFailed)

    /** Resumes every paused download and queues every failed one again ([DownloadsUiState.resumeAllText]). */
    fun resumeAll() = showFailure(downloads.resumeAll(profileId), T.downloads.actionsFailed)

    /** Opens the Keep synced screen ([DownloadsUiState.keepSynced]). */
    fun openKeepSynced() = host.openKeepSynced()

    /** [DownloadsUiState.notice] was shown: it goes. */
    fun dismissNotice() {
        notice = null
        publish()
    }

    /** Reads the free space again (the screen shown again). */
    fun refreshStorage() = downloads.refreshStorage()

    fun release() {
        scope.cancel()
    }

    private fun find(id: Long): Download? = list.firstOrNull { it.id == id }

    /** Shows [text] as the notice if the download command whose [outcome] it is fails (the manager logged why). */
    private fun showFailure(outcome: Deferred<Unit>, text: String) {
        scope.launch {
            try {
                outcome.await()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notice = text
                publish()
            }
        }
    }

    /**
     * Plays [download] from the device: in the player Settings → Player names, or once in [playerId]'s. A lookup that
     * fails says so ([DownloadsUiState.notice]) and goes on to the failure boundary, which reports it. A play asked for
     * before the last one opened its player replaces it.
     */
    private fun play(download: Download, playerId: String? = null) {
        playing?.cancel()
        playing = scope.launch {
            val request = try {
                val local = downloads.localVideo(profileId, download.metaId, download.videoId, failIfGone = true) ?: return@launch
                val meta = downloads.metaToPlay(profileId, download.type, download.metaId, download.videoId) ?: DownloadRows.minimalMeta(download)
                localPlayRequest(meta, download.videoId, local)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notice = T.player.error.notReady
                publish()
                throw e
            }
            if (playerId != null) host.playWith(request, playerId) else host.play(request)
        }
    }

    private fun pickStream(download: Download) {
        scope.launch {
            val meta = downloads.savedMeta(download.type, download.metaId) ?: DownloadRows.minimalMeta(download)
            host.openDownloadStreams(meta, download.videoId)
        }
    }

    /** The video of the download [id], as [seen] looks for it in the library. */
    private data class Episode(val id: Long, val type: String, val metaId: String, val videoId: String)

    /** The ids of [episodes] the profile has watched or started. */
    private fun seen(episodes: List<Episode>): Flow<Set<Long>> {
        val titles = episodes.groupBy { it.metaId }.map { (metaId, ofTitle) ->
            flow { emitAll(libraryItem(metaId, downloads.savedMeta(ofTitle.first().type, metaId))) }
                .map { item -> if (item == null) emptyList() else seen(ofTitle, item) }
        }
        return if (titles.isEmpty()) flowOf(emptySet()) else combine(titles) { ids -> ids.flatMapTo(hashSetOf()) { it } }
    }

    private suspend fun seen(ofTitle: List<Episode>, item: LibraryItem): List<Long> {
        val started = item.state.videoId?.takeIf { item.shownProgress() != null }
        val first = ofTitle.first()
        val meta = if (item.state.watchedVideos != null) downloads.savedMeta(first.type, first.metaId) else null
        val watched = meta?.let { WatchedBitField.of(item.state.watchedVideos, it) }
        return ofTitle.filter { it.videoId == started || watched?.isWatched(it.videoId) == true }.map { it.id }
    }

    private fun publish() {
        val shown = HashMap<String, Boolean>()
        list = all.filter { shown.getOrPut(it.metaId) { titles.shows(it.type, it.metaId) } }
        mutableState.value = buildState()
    }

    private fun buildState(): DownloadsUiState {
        val text = T.downloads
        val playWith = playWithMenu(players)
        // A group gone meanwhile (deleted on another screen) is no longer asked about.
        val deleted = deleting?.let { key -> list.filter { it.metaId == key } }
        if (deleted?.isEmpty() == true) deleting = null
        // Downloads wait for the user: the queue stopped, and Resume all is what runs it again.
        val waiting = stopped && list.any { it.status == DownloadStatus.QUEUED }
        val seen = revealed
        val blurs = { download: Download -> hidesSpoilers(blurUnwatched = seen != null, watched = seen != null && download.id in seen, started = false) }
        val rules = rules.count { titles.shows(it.type, it.metaId) }
        return DownloadsUiState(
            title = text.title,
            body = when {
                !listKnown || list.isEmpty() && all.any { titles.judging(it.type, it.metaId) } -> DownloadsBody.Loading
                list.isEmpty() -> DownloadsBody.Empty(text.empty)
                else -> DownloadsBody.Groups(DownloadRows.groups(list, online, cacheWording, playsWith = playWith != null, blurs))
            },
            offlineNote = if (online) null else text.offline,
            stoppedNote = text.stopped.takeIf { waiting },
            storage = DownloadRows.storage(storage ?: DownloadStorage(usedBytes = 0, freeBytes = null)),
            pauseAllText = text.pauseAll.takeIf { list.any { it.status.active } },
            resumeAllText = text.resumeAll.takeIf { waiting || list.any { it.status == DownloadStatus.PAUSED || it.retryable } },
            playWith = playWith,
            notice = notice,
            keepSynced = KeepSyncedLink(text.keepSynced.title, text.keepSynced.series(rules)).takeIf { rules > 0 },
            deleteDialog = deleted?.takeIf { it.isNotEmpty() }?.let { DownloadRows.deleteDialog(it.first().title, it) },
        )
    }

    companion object {
        /** Its key on the navigator, under the Library's route (test reports read it there). */
        const val KEY: String = "downloads"
    }
}
