package com.edde746.tortuga.data.transfer

import com.edde746.tortuga.data.Db
import com.edde746.tortuga.data.Tx
import com.edde746.tortuga.data.addon.AddonDescriptor
import com.edde746.tortuga.data.addon.toDescriptor
import com.edde746.tortuga.data.addon.writeAddonList
import com.edde746.tortuga.data.db.Setting
import com.edde746.tortuga.data.db.Stream_history
import com.edde746.tortuga.data.library.joinLibraryItem
import com.edde746.tortuga.data.library.toBody
import com.edde746.tortuga.data.library.toRow
import com.edde746.tortuga.data.profile.encodeHomeCatalogs
import com.edde746.tortuga.data.settings.kidsSettingKeys
import com.edde746.tortuga.data.sync.AddonEntry
import com.edde746.tortuga.data.sync.AddonListBody
import com.edde746.tortuga.data.sync.ClockDriftException
import com.edde746.tortuga.data.sync.Hlc
import com.edde746.tortuga.data.sync.LibraryItemBody
import com.edde746.tortuga.data.sync.LibraryStateBody
import com.edde746.tortuga.data.sync.ProfileBody
import com.edde746.tortuga.data.sync.RecordBody
import com.edde746.tortuga.data.sync.RecordKey
import com.edde746.tortuga.data.sync.SettingBody
import com.edde746.tortuga.data.sync.StreamHistoryBody
import com.edde746.tortuga.data.sync.StreamPickBody
import com.edde746.tortuga.data.sync.SyncRecord
import kotlin.time.Instant
import kotlin.uuid.Uuid
import com.edde746.tortuga.data.db.Profile as ProfileRow

/** Where an imported profile's data goes: an existing profile of this account, or a new one. */
internal sealed interface ImportTarget {
    data class Existing(val profileId: String) : ImportTarget

    /** A new profile with the file profile's name and avatar. */
    data object New : ImportTarget
}

/**
 * What an import changed, counted as the user sees it: per category (none at zero) the addons added, the titles added
 * to the library or changed there, the titles whose watch progress changed, the settings and the streams; the profiles
 * created or renamed; and the ids of those created.
 */
internal data class ImportOutcome(val counts: Map<DataCategory, Int>, val profiles: Int, val createdProfileIds: List<String>)

/**
 * Export and import of a profile's synced data as Tortuga's own file ([TransferFile]).
 *
 * An import is a merge, one local write per record that changes, so sync pushes it like any other: per record the
 * newer side by HLC wins (sync's rule), nothing local is deleted and nothing local is unwatched. Addon lists join
 * (local order first, the file's new addons after them in its order); library items take the newer side's library
 * fields and progress by sync's progress rule plus the watched marks and play counts of both sides; a title in the
 * library here stays there. Settings and stream history: newer per key. Every changed record gets a new HLC: it is
 * this device's write now, which other devices' older and newer writes meet like any other.
 *
 * Never in the file: the PIN, a kids profile's flag and Home rows (an import creates no kids profile and
 * changes none), tracker accounts and tokens, the account session, the sync state, downloads, this device's settings,
 * stream picks ([TransferFile.decode] refuses a file that holds one), tombstones.
 * A kids profile's settings ([kidsSettingKeys]: its rating cap, unrated titles, the titles a parent allowed or blocked)
 * aren't either: exported they'd leave a parent's choices in a file, imported a file could loosen them.
 */
internal class DataTransfer(private val db: Db) {
    /** The export of [categories] for [profileIds] (live profiles only), written by app version [appVersion] at [nowMillis]. */
    internal suspend fun export(
        profileIds: Set<String>,
        categories: Set<DataCategory>,
        appVersion: String,
        nowMillis: Long,
    ): TransferFile = db.read {
        val profiles = profileQueries.selectAllLive().executeAsList().filter { it.profile_id in profileIds }
        val records = buildList {
            for (profile in profiles) {
                add(record(RecordKey.Profile(profile.profile_id), profile.hlc, ProfileBody(profile.name, profile.avatar, null, profile.created_at)))
            }
            for (profile in profiles) {
                val id = profile.profile_id
                if (DataCategory.ADDONS in categories) {
                    addonQueries.selectList(id).executeAsOneOrNull()?.takeIf { !it.deleted }?.let { list ->
                        val addons = addonQueries.selectAddons(id).executeAsList().map { AddonEntry(it.transport_url, it.manifest_json, it.enabled, it.watch_activity) }
                        add(record(RecordKey.AddonList(id), list.hlc, AddonListBody(addons)))
                    }
                }
                val library = DataCategory.LIBRARY in categories
                val progress = DataCategory.PROGRESS in categories
                if (library || progress) {
                    for (row in libraryItemQueries.selectAllLive(id).executeAsList()) {
                        val body = row.toBody()
                        val carried = when {
                            library && progress -> body
                            library -> body.copy(state = LibraryStateBody())
                            else -> body.outsideLibrary()
                        }
                        if ((library && body.inLibrary) || (progress && body.hasProgress)) {
                            add(record(RecordKey.LibraryItem(id, row.item_id), row.hlc, carried))
                        }
                    }
                }
                if (DataCategory.SETTINGS in categories) {
                    for (row in settingQueries.selectLiveForProfile(id).executeAsList()) {
                        if (row.setting_key in kidsSettingKeys) continue
                        add(record(RecordKey.Setting(id, row.setting_key), row.hlc, SettingBody(row.value_json)))
                    }
                }
                if (DataCategory.STREAMS in categories) {
                    for (row in streamHistoryQueries.selectAllLive(id).executeAsList()) {
                        add(
                            record(
                                RecordKey.StreamHistory(id, row.meta_id, row.video_id),
                                row.hlc,
                                StreamHistoryBody(row.stream_json, row.transport_url, row.updated_at),
                            ),
                        )
                    }
                }
            }
        }
        TransferFile(
            format = TransferFile.FORMAT_NAME,
            version = TransferFile.VERSION,
            app = appVersion,
            exportedAt = Instant.fromEpochMilliseconds(nowMillis).toString(),
            categories = DataCategory.entries.filter { it in categories },
            records = records,
        )
    }

    /**
     * Merges [categories] of the file profiles in [targets] (file profile id to where it goes) into this database, in
     * one transaction. A file profile whose id is a live profile here always goes to it, whatever [targets] says.
     *
     * First this device's clock takes in the file's timestamps, as a pull does: the import's writes then come after
     * every record they merged, so a merged record outlives the copies it merged (the server's included). Where two of
     * the file's profiles go into one, what the first wrote still counts as of its time in the file, not as of now
     * ([FileTimes]).
     *
     * @throws ClockDriftException when the file's newest timestamp is past the clock-skew guard (sync refuses such a
     *   record the same way); nothing is written.
     */
    internal suspend fun import(file: TransferFile, categories: Set<DataCategory>, targets: Map<String, ImportTarget>): ImportOutcome =
        db.write {
            file.records.maxOfOrNull { it.hlc }?.let { receive(it) }
            val applied = categories.intersect(file.categories.toSet())
            val created = mutableListOf<String>()
            var profiles = 0
            val counts = IntArray(DataCategory.entries.size)
            val profileOf = mutableMapOf<String, String>()
            // New profiles list after the ones here, in the file's order: profiles list by when they were created.
            var createdAt = maxOf(now(), q.profileQueries.selectAllLive().executeAsList().maxOfOrNull { it.created_at + 1 } ?: 0)
            val times = FileTimes()
            for ((fileId, body) in file.profiles) {
                val target = targets[fileId] ?: continue
                val local = q.profileQueries.selectLive(fileId).executeAsOneOrNull()
                val record = file.records.first { it.key == RecordKey.Profile(fileId) }
                profileOf[fileId] = when {
                    local != null -> {
                        if (mergeProfile(local, body, record.hlc)) profiles++
                        fileId
                    }
                    target is ImportTarget.Existing && q.profileQueries.selectLive(target.profileId).executeAsOneOrNull() != null -> target.profileId
                    else -> createProfile(body, createdAt++).also {
                        created += it
                        profiles++
                    }
                }
            }
            for (record in file.records) {
                val profileId = profileOf[record.key.profileId] ?: continue
                val body = record.body ?: continue
                when (body) {
                    is AddonListBody -> if (DataCategory.ADDONS in applied) counts[DataCategory.ADDONS.ordinal] += importAddons(profileId, body)
                    is LibraryItemBody -> importLibraryItem(
                        profileId,
                        (record.key as RecordKey.LibraryItem).itemId,
                        body,
                        record.hlc,
                        library = DataCategory.LIBRARY in applied,
                        progress = DataCategory.PROGRESS in applied,
                        counts,
                        times,
                    )
                    is SettingBody -> if (
                        DataCategory.SETTINGS in applied &&
                        (record.key as RecordKey.Setting).key !in kidsSettingKeys &&
                        importSetting(RecordKey.Setting(profileId, record.key.key), body, record.hlc, times)
                    ) {
                        counts[DataCategory.SETTINGS.ordinal]++
                    }
                    is StreamHistoryBody -> if (DataCategory.STREAMS in applied) {
                        val key = record.key as RecordKey.StreamHistory
                        if (importStream(RecordKey.StreamHistory(profileId, key.metaId, key.videoId), body, record.hlc, times)) counts[DataCategory.STREAMS.ordinal]++
                    }
                    // A pick never gets here: TransferFile.decode refuses a file that holds one.
                    is ProfileBody, is StreamPickBody -> Unit
                }
            }
            ImportOutcome(DataCategory.entries.filter { counts[it.ordinal] > 0 }.associateWith { counts[it.ordinal] }, profiles, created)
        }

    /**
     * The times in the file of what one import wrote here, by the record as it is here: a stored record's own time is
     * that of its write, which would win over everything the file still holds for it.
     */
    private class FileTimes {
        private val times = HashMap<RecordKey, Hlc>()

        /** When the record [key], stored as of [hlc], was changed. */
        fun of(key: RecordKey, hlc: String): Hlc = times[key] ?: Hlc.parse(hlc)

        /** [key] holds the file's change of [time] now, whatever was in it older. */
        fun wrote(key: RecordKey, time: Hlc) {
            times[key] = time
        }
    }

    /** The file's name and avatar when its profile record is newer. The PIN and creation time stay. */
    private fun Tx.mergeProfile(local: ProfileRow, body: ProfileBody, hlc: Hlc): Boolean {
        if (hlc <= Hlc.parse(local.hlc) || (body.name == local.name && body.avatar == local.avatar)) return false
        q.profileQueries.upsert(local.copy(name = body.name, avatar = body.avatar, hlc = tick().toString(), dirty = true))
        return true
    }

    private fun Tx.createProfile(body: ProfileBody, createdAt: Long): String {
        val id = Uuid.random().toString()
        q.profileQueries.upsert(
            ProfileRow(
                profile_id = id,
                name = body.name,
                avatar = body.avatar,
                pin_hash = null,
                created_at = createdAt,
                kids = false,
                home_catalogs = encodeHomeCatalogs(emptyList()),
                record_id = RecordKey.Profile(id).recordId(),
                hlc = tick().toString(),
                server_version = null,
                dirty = true,
                deleted = false,
            ),
        )
        return id
    }

    /**
     * The local list, then the file's addons it lacks, in the file's order; a local addon keeps its manifest. An added
     * addon keeps its switch but not an agreement to receive watch activity: a file can come from anywhere, so the user
     * agrees again here. Returns how many it added.
     */
    private fun Tx.importAddons(profileId: String, body: AddonListBody): Int {
        val list = q.addonQueries.selectList(profileId).executeAsOneOrNull()?.takeIf { !it.deleted }
        val local = if (list == null) emptyList() else q.addonQueries.selectAddons(profileId).executeAsList().map { it.toDescriptor() }
        val installed = local.mapTo(HashSet()) { it.transportUrl }
        val added = body.addons.distinctBy { it.transportUrl }.filter { it.transportUrl !in installed }
        if (added.isEmpty()) return 0
        writeAddonList(profileId, local + added.map { AddonDescriptor(it.transportUrl, it.manifest, it.enabled) }, tick(), dirty = true, serverVersion = null)
        return added.size
    }

    /** Adds one to [counts] at [DataCategory.LIBRARY] when the item's library part changed, at [DataCategory.PROGRESS] when its watch state did. */
    private fun Tx.importLibraryItem(
        profileId: String,
        itemId: String,
        file: LibraryItemBody,
        hlc: Hlc,
        library: Boolean,
        progress: Boolean,
        counts: IntArray,
        times: FileTimes,
    ) {
        val takeLibrary = library && file.inLibrary
        val takeProgress = progress && file.hasProgress
        if (!takeLibrary && !takeProgress) return
        val key = RecordKey.LibraryItem(profileId, itemId)
        val row = q.libraryItemQueries.select(profileId, itemId).executeAsOneOrNull()
        // Deleted here after the file's write: the delete is newer.
        if (row != null && row.deleted && times.of(key, row.hlc) >= hlc) return
        val live = row?.takeIf { !it.deleted }
        val changed = live?.let { times.of(key, it.hlc) }
        val local = live?.toBody()
        val merged = if (local == null || changed == null) {
            // New here: the file's item as it is, less the categories not imported.
            val base = if (takeLibrary) file else file.outsideLibrary()
            base.copy(state = if (progress) file.state else LibraryStateBody())
        } else {
            mergeItem(local, file, fileNewer = hlc > changed, takeLibrary, takeProgress)
        }
        times.wrote(key, if (changed == null) hlc else maxOf(changed, hlc))
        if (merged == local) return
        val recordId = row?.record_id ?: key.recordId()
        q.libraryItemQueries.upsert(merged.toRow(profileId, itemId, recordId, tick().toString(), row?.server_version, dirty = true))
        val libraryChanged = if (local == null) takeLibrary else merged.copy(state = local.state, mtime = local.mtime) != local
        val progressChanged = if (local == null) takeProgress else merged.state != local.state
        if (libraryChanged) counts[DataCategory.LIBRARY.ordinal]++
        if (progressChanged) counts[DataCategory.PROGRESS.ordinal]++
    }

    private fun Tx.importSetting(key: RecordKey.Setting, body: SettingBody, hlc: Hlc, times: FileTimes): Boolean {
        val row = q.settingQueries.select(key.profileId, key.key).executeAsOneOrNull()
        if (row != null && times.of(key, row.hlc) >= hlc) return false
        times.wrote(key, hlc)
        if (row != null && !row.deleted && row.value_json == body.value) return false
        q.settingQueries.upsert(
            Setting(
                profile_id = key.profileId,
                setting_key = key.key,
                value_json = body.value,
                record_id = row?.record_id ?: key.recordId(),
                hlc = tick().toString(),
                server_version = row?.server_version,
                dirty = true,
                deleted = false,
            ),
        )
        return true
    }

    private fun Tx.importStream(key: RecordKey.StreamHistory, body: StreamHistoryBody, hlc: Hlc, times: FileTimes): Boolean {
        val row = q.streamHistoryQueries.select(key.profileId, key.metaId, key.videoId).executeAsOneOrNull()
        if (row != null && times.of(key, row.hlc) >= hlc) return false
        times.wrote(key, hlc)
        if (row != null && !row.deleted && row.stream_json == body.stream && row.transport_url == body.transportUrl) return false
        q.streamHistoryQueries.upsert(
            Stream_history(
                profile_id = key.profileId,
                meta_id = key.metaId,
                video_id = key.videoId,
                stream_json = body.stream,
                transport_url = body.transportUrl,
                updated_at = body.updatedAt,
                record_id = row?.record_id ?: key.recordId(),
                hlc = tick().toString(),
                server_version = row?.server_version,
                dirty = true,
                deleted = false,
            ),
        )
        return true
    }
}

/**
 * This item without its place in the library, as one outside it is kept: Continue Watching shows it, unless it was taken
 * out of the library, which took it out of there too.
 */
private fun LibraryItemBody.outsideLibrary() = copy(removed = true, temp = !removed || temp)

/**
 * One library item from here and from a file: the newer side's library fields (a title in the library here stays
 * there) when [takeLibrary], and when [takeProgress] the watch state of both ([joinLibraryItem]).
 *
 * What only playing or adding a title here made isn't newer than what the file says: a title that is just in Continue
 * Watching here joins the library as in the file, and one without any watch state here takes the file's.
 */
internal fun mergeItem(local: LibraryItemBody, file: LibraryItemBody, fileNewer: Boolean, takeLibrary: Boolean, takeProgress: Boolean): LibraryItemBody {
    var merged = local
    if (takeLibrary && fileNewer) {
        merged = merged.copy(
            type = file.type,
            name = file.name,
            poster = file.poster,
            posterShape = file.posterShape,
            ctime = file.ctime ?: local.ctime,
            removed = if (local.inLibrary) local.removed else file.removed,
            temp = if (local.inLibrary) local.temp else file.temp,
            certifications = file.certifications ?: local.certifications,
        )
    } else if (takeLibrary && local.removed && local.temp) {
        merged = merged.copy(ctime = file.ctime ?: local.ctime, removed = file.removed, temp = file.temp)
    }
    if (takeProgress) {
        val (winner, loser) = if (fileNewer || !local.hasProgress) file to local else local to file
        merged = merged.copy(state = joinLibraryItem(winner, loser).state)
    }
    return if (fileNewer && merged != local) merged.copy(mtime = maxOf(local.mtime, file.mtime)) else merged
}

private fun record(key: RecordKey, hlc: String, body: RecordBody) = SyncRecord(key, Hlc.parse(hlc), body)
