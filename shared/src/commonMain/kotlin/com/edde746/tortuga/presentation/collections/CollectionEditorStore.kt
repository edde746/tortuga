package com.edde746.tortuga.presentation.collections

import com.edde746.tortuga.collections.Collection
import com.edde746.tortuga.collections.CollectionFolder
import com.edde746.tortuga.collections.CollectionSource
import com.edde746.tortuga.collections.CollectionSources
import com.edde746.tortuga.collections.CollectionTooLargeException
import com.edde746.tortuga.collections.CollectionViewMode
import com.edde746.tortuga.collections.CollectionsRepository
import com.edde746.tortuga.collections.SourceState
import com.edde746.tortuga.collections.note
import com.edde746.tortuga.log.Log
import com.edde746.tortuga.model.Descriptor
import com.edde746.tortuga.model.Extras
import com.edde746.tortuga.model.ManifestCatalog
import com.edde746.tortuga.model.PosterShape
import com.edde746.tortuga.presentation.board.RowFeed
import com.edde746.tortuga.presentation.board.title
import com.edde746.tortuga.presentation.board.trackerRowTitle
import com.edde746.tortuga.presentation.board.typeLabelInText
import com.edde746.tortuga.presentation.settings.SettingChoiceOption
import com.edde746.tortuga.presentation.settings.SettingChoiceRow
import com.edde746.tortuga.presentation.settings.SettingToggleRow
import com.edde746.tortuga.presentation.settings.serviceName
import com.edde746.tortuga.strings.T
import com.edde746.tortuga.strings.isolate
import com.edde746.tortuga.strings.onLanguageChange
import com.edde746.tortuga.trackers.catalog.stremioType
import dev.edde746.trackers.TrackerException
import dev.edde746.trackers.TrackerService
import dev.edde746.trackers.catalog.TrackerCatalog
import dev.edde746.trackers.catalog.TrackerCatalogSource
import dev.edde746.trackers.trakt.TraktLists
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * The collection editor ([CollectionEditorUiState]) of [profileId]'s collection [collectionId], or of a new one (null).
 * Edits stay in the editor until [save] validates them (a title, at least one folder, each folder with a title and a
 * source, small enough to sync) and stores the collection ([CollectionsRepository.save]: a new one goes first on
 * Home); then it calls [close]. [back] from the editor itself closes it too, as [requestClose] does from any of its
 * pages, asking first whether to discard the changes when the draft differs from the collection as loaded
 * ([CollectionEditorUiState.discard]).
 *
 * The source picker ([openPicker]) offers the enabled [installedAddons]' catalogs that need no filter but a genre (one
 * that requires a genre opens the page of its genres), the connected [trackerSources]' lists (read when the picker opens),
 * and a public list by its link: Trakt's where the build has Trakt ([traktLists], no account needed), MDBList's while
 * MDBList is connected (its key reads it). A link is looked up for its list's name before the list is added.
 *
 * Call everything on the main thread; [release] ends it.
 */
class CollectionEditorStore internal constructor(
    private val profileId: String,
    private val collectionId: String?,
    private val collections: CollectionsRepository,
    private val installedAddons: Flow<List<Descriptor>>,
    private val trackerSources: Flow<List<TrackerCatalogSource>>,
    private val traktLists: TraktLists?,
    private val close: () -> Unit,
    parentScope: CoroutineScope,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))

    /** A tracker's lists in the picker: null while they are read; [failed] when they couldn't be. */
    private class TrackerLists(val source: TrackerCatalogSource) {
        var lists: List<TrackerCatalog>? = null
        var failed = false
    }

    @OptIn(ExperimentalUuidApi::class)
    private val id = collectionId ?: Uuid.random().toString()
    private var loaded = collectionId == null
    private var title = ""
    private var viewMode = CollectionViewMode.TABS
    private var showAllTab = true
    private var shape = PosterShape.POSTER
    private var backdropUrl: String? = null
    private var folders: List<CollectionFolder> = emptyList()
    private var saving = false
    private var error: String? = null

    /** The draft as loaded (a new collection's: empty): Back asks before dropping a draft that differs. */
    private var baseline = draft()
    private var discardOpen = false

    /** The folder whose page is open, by index in [folders]. */
    private var folderIndex: Int? = null
    private var pickerOpen = false

    /** The catalog whose genres the picker shows, and its addon. */
    private var genresOf: Pair<Descriptor, ManifestCatalog>? = null
    private var pickerTrackers: List<TrackerLists> = emptyList()
    private var pickerJob: Job? = null

    /**
     * The service whose list-by-link form is open; [urlResolving] while its link is looked up ([urlJob], which closing
     * the form cancels), [urlError] why it gave no list.
     */
    private var urlService: TrackerService? = null
    private var urlResolving = false
    private var urlJob: Job? = null
    private var urlError: String? = null

    private var addons: List<Descriptor> = emptyList()
    private var trackers: List<TrackerCatalogSource> = emptyList()

    /** The number each source shown here has in its row's key ([EditorSourceRow.key]): a source can hold an addon's link. */
    private val sourceNumbers = HashMap<CollectionSource, Int>()

    /** The picker's choices as last shown, by key: the sources, and the catalogs that open their genres. */
    private var choices: Map<String, CollectionSource> = emptyMap()
    private var genreCatalogs: Map<String, Pair<Descriptor, ManifestCatalog>> = emptyMap()

    private val mutableState = MutableStateFlow(buildState())
    val state: StateFlow<CollectionEditorUiState> = mutableState.asStateFlow()

    init {
        scope.onLanguageChange(::publish)
        if (collectionId != null) {
            scope.launch {
                val collection = collections.collections(profileId).firstOrNull { it.id == collectionId }
                    ?: return@launch close()
                title = collection.title
                viewMode = collection.viewMode
                showAllTab = collection.showAllTab
                shape = collection.shape
                backdropUrl = collection.backdropUrl
                folders = collection.folders
                loaded = true
                baseline = draft()
                publish()
            }
        }
        scope.launch {
            installedAddons.collect {
                addons = it
                if (genresOf?.first !in it) genresOf = null
                publish()
            }
        }
        scope.launch {
            trackerSources.collect {
                trackers = it
                if (pickerOpen) readTrackerLists()
                publish()
            }
        }
    }

    fun setTitle(text: String) = change { title = text }

    /** Chooses [optionId] of the choice row [rowId]: the view ([CollectionEditorUiState.viewMode]), the tiles' shape. */
    fun choose(rowId: String, optionId: String) = change {
        when (rowId) {
            VIEW_MODE -> viewMode = CollectionViewMode.valueOf(optionId)
            SHAPE -> shape = PosterShape.valueOf(optionId)
            else -> error("The collection editor has no choice $rowId")
        }
    }

    /** Switches the row [rowId]: the All tab ([CollectionEditorUiState.showAllTab]), a folder's hidden title. */
    fun toggle(rowId: String, checked: Boolean) = change {
        when (rowId) {
            SHOW_ALL_TAB -> showAllTab = checked
            HIDE_TITLE -> editFolder { it.copy(hideTitle = checked) }
            else -> error("The collection editor has no switch $rowId")
        }
    }

    /** Adds a folder at the end and opens its page. */
    @OptIn(ExperimentalUuidApi::class)
    fun addFolder() = change {
        folders = folders + CollectionFolder(Uuid.random().toString(), "", sources = emptyList())
        folderIndex = folders.lastIndex
    }

    /** Opens the page of the folder at [index]. */
    fun openFolder(index: Int) = change {
        if (index in folders.indices) folderIndex = index
    }

    fun moveFolderUp(index: Int) = moveFolderTo(index, index - 1)

    fun moveFolderDown(index: Int) = moveFolderTo(index, index + 1)

    /** Moves the folder at [index] to [to] (dragging). */
    fun moveFolderTo(index: Int, to: Int) = change { folders = folders.moved(index, to) }

    fun deleteFolder(index: Int) = change {
        if (index !in folders.indices) return@change
        folders = folders.filterIndexed { i, _ -> i != index }
        folderIndex = null
    }

    /** The open folder's title. */
    fun setFolderTitle(text: String) = change { editFolder { it.copy(title = text) } }

    /** The open folder's cover image link; blank for none. */
    fun setCoverUrl(text: String) = change { editFolder { it.copy(coverUrl = text) } }

    fun moveSourceUp(index: Int) = moveSourceTo(index, index - 1)

    fun moveSourceDown(index: Int) = moveSourceTo(index, index + 1)

    /** Moves the open folder's source at [index] to [to] (dragging). */
    fun moveSourceTo(index: Int, to: Int) = change { editFolder { it.copy(sources = it.sources.moved(index, to)) } }

    fun removeSource(index: Int) = change { editFolder { folder -> folder.copy(sources = folder.sources.filterIndexed { i, _ -> i != index }) } }

    /** Opens the source picker over the open folder's page, reading the connected trackers' lists. */
    fun openPicker() {
        if (folderIndex == null) return
        pickerOpen = true
        readTrackerLists()
        publish()
    }

    /**
     * Adds the source [key] ([SourceChoice.key]) to the open folder and closes the picker; a list by link opens its form,
     * a catalog that requires a genre its genres ([SourcePickerUiState.genresOf]).
     */
    fun pick(key: String) {
        genreCatalogs[key]?.let {
            genresOf = it
            return publish()
        }
        if (key.startsWith(URL_PREFIX)) {
            urlService = TrackerService.fromId(key.removePrefix(URL_PREFIX)) ?: return
            urlError = null
            return publish()
        }
        val source = choices[key] ?: return
        change {
            editFolder { folder -> if (shown(source) in folder.sources.map(::shown)) folder else folder.copy(sources = folder.sources + source) }
            genresOf = null
            pickerOpen = false
        }
    }

    /** Looks up the list [url] links to on the open form's service, then adds it to the open folder (the form's). */
    fun submitListUrl(url: String) {
        val service = urlService ?: return
        if (urlResolving) return
        val text = T.collections.editor.picker
        val name = serviceName(service)
        val source = if (service == TrackerService.TRAKT) traktLists else trackers.firstOrNull { it.service == service }
        if (source == null) return
        urlResolving = true
        urlError = null
        publish()
        urlJob = scope.launch {
            val list = try {
                source.publicList(url.trim()).also { if (it == null) urlError = text.notAList(name) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TrackerException) {
                Log.w(TAG, e) { "${service.id} list lookup failed" }
                urlError = if ((e as? TrackerException.Api)?.status == 404) text.notFound(name) else text.unreachable(name)
                null
            }
            urlResolving = false
            urlJob = null
            if (list != null) {
                val added = CollectionSource.TrackerList(service.id, list.id, TrackerCatalog.Kind.PUBLIC_LIST, list.type?.stremioType, list.name)
                editFolder { folder -> if (added in folder.sources) folder else folder.copy(sources = folder.sources + added) }
                urlService = null
                pickerOpen = false
            }
            publish()
        }
    }

    /**
     * Back: closes the discard question (keeping the draft), else the list-by-link form (dropping its lookup), else the
     * picker's page of genres, else the picker, else the folder's page, else the editor ([requestClose]).
     */
    fun back() {
        when {
            discardOpen -> discardOpen = false
            urlService != null -> {
                urlJob?.cancel()
                urlJob = null
                urlResolving = false
                urlService = null
            }
            genresOf != null -> genresOf = null
            pickerOpen -> pickerOpen = false
            folderIndex != null -> folderIndex = null
            else -> return requestClose()
        }
        publish()
    }

    /**
     * Closes the editor from whichever page is open (a click beside the sheet, a drag down): at once when nothing
     * changed, else after asking ([CollectionEditorUiState.discard]).
     */
    fun requestClose() {
        if (!loaded || saving || draft() == baseline) return close()
        discardOpen = true
        publish()
    }

    /** The discard question's Discard: drops the draft and closes the editor. */
    fun discard() {
        if (!discardOpen) return
        discardOpen = false
        close()
    }

    /** The discard question's Keep editing: back to the draft. */
    fun keepEditing() {
        discardOpen = false
        publish()
    }

    /** Checks the collection and stores it, then closes the editor; [CollectionEditorUiState.error] says what's wrong. */
    fun save() {
        if (!loaded || saving) return
        val text = T.collections.editor
        val collection = draft()
        error = when {
            collection.title.isEmpty() -> text.noTitle
            collection.folders.isEmpty() -> text.noFolder
            else -> collection.folders.withIndex().firstNotNullOfOrNull { (i, folder) ->
                when {
                    folder.title.isEmpty() -> text.folderNoTitle((i + 1).toString())
                    folder.sources.isEmpty() -> text.folderNoSource(isolate(folder.title))
                    else -> null
                }
            }
        }
        if (error != null) return publish()
        saving = true
        publish()
        scope.launch {
            try {
                collections.save(profileId, collection)
                saving = false
                return@launch close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: CollectionTooLargeException) {
                error = e.message
            } catch (e: Exception) {
                Log.e(TAG, e) { "saving a collection failed (${e::class.simpleName})" }
                error = text.saveFailed
            }
            saving = false
            publish()
        }
    }

    fun release() {
        scope.cancel()
    }

    /** Applies [edit] unless the collection isn't read yet or is being saved; the last refusal goes. */
    private fun change(edit: () -> Unit) {
        if (!loaded || saving) return
        edit()
        error = null
        publish()
    }

    /** The collection as it would be saved: titles trimmed, a blank cover link none. */
    private fun draft() = Collection(
        id = id,
        title = title.trim(),
        viewMode = viewMode,
        showAllTab = showAllTab,
        shape = shape,
        backdropUrl = backdropUrl,
        folders = folders.map { it.copy(title = it.title.trim(), coverUrl = it.coverUrl?.trim()?.takeIf(String::isNotEmpty)) },
    )

    /** Replaces the open folder with what [edit] makes of it. */
    private fun editFolder(edit: (CollectionFolder) -> CollectionFolder) {
        val index = folderIndex ?: return
        folders = folders.mapIndexed { i, folder -> if (i == index) edit(folder) else folder }
    }

    /** Reads the connected trackers' lists for the picker, keeping those read for a tracker still connected. */
    private fun readTrackerLists() {
        val previous = pickerTrackers
        pickerTrackers = trackers.map { source -> previous.firstOrNull { it.source === source && !it.failed } ?: TrackerLists(source) }
        pickerJob?.cancel()
        pickerJob = scope.launch {
            for (tracker in pickerTrackers.filter { it.lists == null }) {
                try {
                    tracker.lists = tracker.source.catalogs().distinctBy { it.id }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, e) { "${tracker.source.service.id} lists failed" }
                    tracker.failed = true
                }
                publish()
            }
        }
    }

    private fun publish() {
        mutableState.value = buildState()
    }

    private fun buildState(): CollectionEditorUiState {
        val text = T.collections.editor
        val home = T.settings.home
        return CollectionEditorUiState(
            heading = if (collectionId == null) text.newHeading else text.editHeading,
            loaded = loaded,
            title = title,
            viewMode = SettingChoiceRow(
                VIEW_MODE, text.view, text.viewHint,
                listOf(
                    CollectionViewMode.TABS to text.viewTabs,
                    CollectionViewMode.ROWS to text.viewRows,
                    CollectionViewMode.FOLLOW_APP to text.viewFollow,
                ).map { (mode, label) -> SettingChoiceOption(mode.name, label, mode == viewMode) },
            ),
            showAllTab = SettingToggleRow(SHOW_ALL_TAB, text.allTab, text.allTabHint, showAllTab),
            shape = SettingChoiceRow(
                SHAPE, text.shape, null,
                listOf(PosterShape.POSTER to text.shapePoster, PosterShape.LANDSCAPE to text.shapeLandscape, PosterShape.SQUARE to text.shapeSquare)
                    .map { (option, label) -> SettingChoiceOption(option.name, label, option == shape) },
            ),
            folders = folders.mapIndexed { i, folder ->
                val name = isolate(folder.title.ifBlank { text.newFolder })
                EditorFolderRow(
                    id = folder.id,
                    title = folder.title,
                    detail = text.sources(folder.sources.size),
                    canMoveUp = i > 0,
                    canMoveDown = i < folders.lastIndex,
                    moveUpLabel = home.moveUpNamed(name),
                    moveDownLabel = home.moveDownNamed(name),
                    dragLabel = home.dragToReorderNamed(name),
                    deleteLabel = text.deleteNamed(name),
                    moreLabel = T.detail.moreActionsNamed(name),
                )
            },
            saving = saving,
            error = error,
            folder = folderIndex?.let { folders.getOrNull(it) }?.let(::folderPage),
            picker = if (pickerOpen) picker() else null,
            discard = if (discardOpen) DiscardQuestion(text.discardTitle, text.discard, text.keepEditing) else null,
            changed = loaded && draft() != baseline,
        )
    }

    private fun folderPage(folder: CollectionFolder): FolderEditorUiState {
        val text = T.collections.editor
        val home = T.settings.home
        val states = folder.sources.map { CollectionSources.resolve(it, addons, trackers, traktLists) }
        val titles = sourceTitles(folder.sources.zip(states))
        val seen = HashMap<CollectionSource, Int>()
        return FolderEditorUiState(
            heading = folder.title.ifBlank { text.newFolder },
            title = folder.title,
            coverUrl = folder.coverUrl.orEmpty(),
            hideTitle = SettingToggleRow(HIDE_TITLE, text.hideTitle, text.hideTitleHint, folder.hideTitle),
            sources = folder.sources.mapIndexed { i, source ->
                val name = isolate(titles[i])
                val occurrence = seen.getOrElse(source) { 0 }
                seen[source] = occurrence + 1
                EditorSourceRow(
                    key = "${sourceNumbers.getOrPut(source) { sourceNumbers.size }}.$occurrence",
                    title = titles[i],
                    detail = sourceOrigin(source, states[i]),
                    note = states[i].note,
                    canMoveUp = i > 0,
                    canMoveDown = i < folder.sources.lastIndex,
                    moveUpLabel = home.moveUpNamed(name),
                    moveDownLabel = home.moveDownNamed(name),
                    dragLabel = home.dragToReorderNamed(name),
                    removeLabel = text.removeNamed(name),
                    moreLabel = T.detail.moreActionsNamed(name),
                )
            },
        )
    }

    /** The picker's groups; [choices] and [genreCatalogs] follow them. */
    private fun picker(): SourcePickerUiState {
        val text = T.collections.editor.picker
        val have = folderIndex?.let { folders.getOrNull(it) }?.sources.orEmpty().mapTo(HashSet(), ::shown)
        val choices = LinkedHashMap<String, CollectionSource>()
        val genreCatalogs = LinkedHashMap<String, Pair<Descriptor, ManifestCatalog>>()
        this.choices = choices
        this.genreCatalogs = genreCatalogs

        genresOf?.let { (addon, catalog) ->
            val genres = catalog.extraProp(Extras.GENRE)?.options.orEmpty().mapIndexed { g, genre ->
                val key = "genre/$g"
                val source = addonSource(addon, catalog, genre)
                choices[key] = source
                SourceChoice(key, genre, addon.manifest.name, shown(source) in have)
            }
            val group = SourcePickerGroup(T.browse.discover.genre, genres, loading = false, notes = emptyList())
            return SourcePickerUiState(listOf(group), genresOf = catalogTitle(catalog), urlForm = null)
        }

        val addonChoices = addons.flatMapIndexed { a, addon ->
            addon.manifest.catalogs.mapIndexedNotNull { c, catalog ->
                val required = catalog.extra.filter { it.isRequired }
                val key = "addon/$a/$c"
                when {
                    // It needs a filter other than a genre (a search, a date), or a genre without naming one.
                    required.any { it.name != Extras.GENRE || it.options.isEmpty() } -> null
                    required.isEmpty() -> {
                        val source = addonSource(addon, catalog, genre = null)
                        choices[key] = source
                        SourceChoice(key, catalogTitle(catalog), addon.manifest.name, shown(source) in have)
                    }
                    else -> {
                        genreCatalogs[key] = addon to catalog
                        SourceChoice(key, catalogTitle(catalog), addon.manifest.name, added = false)
                    }
                }
            }
        }
        val trackerChoices = pickerTrackers.flatMap { tracker ->
            val service = tracker.source.service
            tracker.lists.orEmpty().map { list ->
                val key = "tracker/${service.id}/${list.id}"
                val source = CollectionSource.TrackerList(service.id, list.id, list.kind, list.type?.stremioType, list.name)
                choices[key] = source
                SourceChoice(key, trackerRowTitle(list), serviceName(service), source in have)
            }
        }
        val byLink = listOfNotNull(
            TrackerService.TRAKT.takeIf { traktLists != null },
            TrackerService.MDBLIST.takeIf { trackers.any { it.service == TrackerService.MDBLIST } },
        ).map { service -> SourceChoice("$URL_PREFIX${service.id}", text.byLink(serviceName(service)), serviceName(service), added = false) }

        val service = urlService
        return SourcePickerUiState(
            genresOf = null,
            groups = listOf(
                SourcePickerGroup(text.addons, addonChoices, loading = false, notes = if (addonChoices.isEmpty()) listOf(text.noAddons) else emptyList()),
                SourcePickerGroup(
                    text.trackers,
                    trackerChoices + byLink,
                    loading = pickerTrackers.any { it.lists == null && !it.failed },
                    notes = pickerTrackers.filter { it.failed }.map { text.listsFailed(serviceName(it.source.service)) } +
                        if (trackers.isEmpty() && byLink.isEmpty()) listOf(text.noTrackers) else emptyList(),
                ),
            ),
            urlForm = service?.let {
                ListUrlForm(
                    title = text.byLink(serviceName(it)),
                    hint = if (it == TrackerService.TRAKT) text.traktHint else text.mdblistHint,
                    addLabel = text.add,
                    resolving = urlResolving,
                    error = urlError,
                )
            },
        )
    }

    /**
     * What [source] shows now, by which the picker knows a choice the folder has already: an addon catalog's request,
     * as one catalog can be stored with its installation and without; anything else [source] itself.
     */
    private fun shown(source: CollectionSource): Any {
        if (source !is CollectionSource.AddonCatalog) return source
        val feed = (CollectionSources.resolve(source, addons, trackers, traktLists) as? SourceState.Ready)?.feed
        return (feed as? RowFeed.Addon)?.planned?.request ?: source
    }

    /** [catalog] of [addon] as a source; it names this installation when others have the same manifest id. */
    private fun addonSource(addon: Descriptor, catalog: ManifestCatalog, genre: String?) = CollectionSource.AddonCatalog(
        addonId = addon.manifest.id, type = catalog.type, catalogId = catalog.id, genre = genre,
        addonName = addon.manifest.name, catalogName = catalog.title,
        installation = if (addons.count { it.manifest.id == addon.manifest.id } > 1) CollectionSources.installationId(addon) else null,
    )

    private fun catalogTitle(catalog: ManifestCatalog): String = T.browse.rowTitle(isolate(catalog.title), typeLabelInText(catalog.type))

    /** [this] with the item at [from] moved to [to] (kept within bounds); the same list when either is out of it. */
    private fun <T> List<T>.moved(from: Int, to: Int): List<T> {
        if (from !in indices) return this
        val target = to.coerceIn(0, lastIndex)
        if (target == from) return this
        return toMutableList().apply { add(target, removeAt(from)) }
    }

    private companion object {
        const val TAG = "collectionEditor"
        const val VIEW_MODE = "viewMode"
        const val SHOW_ALL_TAB = "showAllTab"
        const val SHAPE = "shape"
        const val HIDE_TITLE = "folder.hideTitle"
        const val URL_PREFIX = "url/"
    }
}
