package com.edde746.tortuga.data.library

import app.cash.sqldelight.Query
import com.edde746.tortuga.data.Db
import com.edde746.tortuga.data.Tx
import com.edde746.tortuga.data.db.LibraryItemQueries
import com.edde746.tortuga.data.db.Library_item
import com.edde746.tortuga.data.sync.Hlc
import com.edde746.tortuga.data.sync.RecordKey
import com.edde746.tortuga.log.Log
import com.edde746.tortuga.model.ImdbId
import com.edde746.tortuga.model.MetaItem
import com.edde746.tortuga.model.StremioId
import com.edde746.tortuga.model.Video
import com.edde746.tortuga.playback.session.isEpisode
import com.edde746.tortuga.playback.session.nextUnwatched
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlin.time.Instant

/**
 * A profile's library and watch progress, with stremio-core's semantics
 * (`models/ctx/update_library.rs`, `models/player.rs`) except where noted. Every change bumps `_mtime`, stamps a new
 * HLC and marks the item for sync; a call that changes nothing writes nothing. A write that knows the item's meta ends
 * with the one rule for where the item rests ([LibraryItemState.settled]). An item's poster is the addon's, never a file
 * on this device ([keptPoster]): the item syncs to the profile's other devices and outlives the downloads.
 *
 * A title has one item, found by one rule wherever the meta is known ([itemOf]). Each addon gives a title the id it
 * likes, so the item can be kept under any of the title's ids ([MetaItem.ids]), or under one this meta doesn't name,
 * where the item itself says it is of the same IMDb title ([imdbTitle]). Of several items (each addon's own, from before
 * they were taken for one title) it is the one last watched ([inUse]), whichever addon answers. With none, a new one
 * starts under the meta's id. An item is changed where it is, never copied or merged, so the title's other devices and
 * older builds go on with the same item. (stremio-core's `library_item_update` also looks up the id asked for, but saves
 * what it finds under the meta's id.)
 *
 * Its marks are read over the videos of the meta at hand: where two addons list a title's videos differently before the
 * anchor, they shift as they do when one addon's list changes ([WatchedBitField]). Over an older or partial list
 * ([MetaItem.saved]) a write keeps the marks of the videos it lacks; where it lacks the anchor
 * ([WatchedBitField.isPast]) they can't be read: a write then leaves the marks and the video the item rests on as they
 * are.
 */
class LibraryRepository internal constructor(private val db: Db) {
    fun observeItem(profileId: String, itemId: String): Flow<LibraryItem?> =
        db.observeOneOrNull(db.database.libraryItemQueries.selectLive(profileId, itemId)).map { it?.toModel() }

    /** The item of [meta]'s title (see the class). */
    fun observeItem(profileId: String, meta: MetaItem): Flow<LibraryItem?> =
        db.observeList(db.database.libraryItemQueries.ofTitle(profileId, meta)).map { itemOf(meta, it)?.toModel() }

    /** The user's library (added and not removed), most recently changed first. */
    fun observeLibrary(profileId: String): Flow<List<LibraryItem>> =
        db.observeList(db.database.libraryItemQueries.selectLibrary(profileId)) { it.toModel() }

    /**
     * The items with a resume position, most recently changed first: Continue Watching, without the series a new
     * episode brings back ([com.edde746.tortuga.presentation.library.continueWatching] adds them).
     */
    fun observeContinueWatching(profileId: String, limit: Int): Flow<List<LibraryItem>> =
        db.observeList(db.database.libraryItemQueries.selectContinueWatching(profileId, limit.toLong())) { it.toModel() }

    /**
     * The profile's titles in the library or watched, by id: what a catalog card shows of its title. Whether all of a
     * series is watched its item doesn't say, only that something of it is ([TitleMark.partlyWatched]); its episodes do
     * ([com.edde746.tortuga.presentation.board.titleMarks]).
     */
    fun observeMarks(profileId: String): Flow<Map<String, TitleMark>> =
        db.observeList(db.database.libraryItemQueries.selectMarks(profileId)) { row ->
            val counted = row.times_watched > 0
            row.item_id to if (hasEpisodes(row.type)) {
                TitleMark(inLibrary = !row.removed, watched = false, partlyWatched = counted || WatchedBitField.marksAny(row.watched))
            } else {
                TitleMark(inLibrary = !row.removed, watched = counted)
            }
        }.map { it.toMap() }

    /**
     * The profile's titles watched at least once or with a video marked watched, in the library or not, most recently
     * changed first.
     */
    fun observeWatched(profileId: String): Flow<List<LibraryItem>> =
        db.observeList(db.database.libraryItemQueries.selectWatched(profileId)) { it.toModel() }

    suspend fun item(profileId: String, itemId: String): LibraryItem? =
        db.read { libraryItemQueries.selectLive(profileId, itemId).executeAsOneOrNull()?.toModel() }

    /** [observeItem]'s item of [meta]'s title now. */
    suspend fun item(profileId: String, meta: MetaItem): LibraryItem? = db.read {
        itemOf(meta, libraryItemQueries.ofTitle(profileId, meta).executeAsList())?.toModel()
    }

    /**
     * Adds the item to the library, creating it or refreshing its meta fields. Returns whether it entered the library:
     * false when it was in it already (an item only in Continue Watching wasn't). One that enters counts as created then
     * (`_ctime`, what "Recently added" sorts by), however long ago it was first played. [at] is the change's time (epoch
     * milliseconds, what the library sorts by); null is now. [item] is the title's whole meta, where the caller has it:
     * the title's item then, not only [meta]'s id's.
     */
    suspend fun addToLibrary(profileId: String, meta: MetaSnapshot, at: Long? = null, item: MetaItem? = null): Boolean = db.write(at) {
        val existing = rowOf(profileId, meta.id, item)
        val entered = existing == null || existing.removed
        val row = (existing?.let { withMeta(it, meta) } ?: newRow(profileId, meta)).copy(removed = false, temp = false)
        save(if (entered) row.copy(ctime = now()) else row)
        entered
    }

    /**
     * Refreshes the item's meta fields, or creates it as a temporary item (not in the library, shown in Continue
     * Watching once it has progress). Playback calls this before [recordProgress]. [at] and [item] as for [addToLibrary].
     */
    suspend fun upsertFromMeta(profileId: String, meta: MetaSnapshot, at: Long? = null, item: MetaItem? = null): LibraryItem = db.write(at) {
        save(rowOf(profileId, meta.id, item)?.let { withMeta(it, meta) } ?: newRow(profileId, meta))
    }.toModel()

    /**
     * Removes the item from the library, keeping its watch state (Stremio's `RemoveFromLibrary`). Returns whether it
     * left the library (it was in it).
     */
    suspend fun removeFromLibrary(profileId: String, itemId: String): Boolean = db.write {
        val row = liveRow(profileId, itemId) ?: return@write false
        save(row.copy(removed = true, temp = false))
        !row.removed
    }

    /** Deletes the item and its watch state on every device (a tombstone). */
    suspend fun delete(profileId: String, itemId: String) {
        db.write {
            val row = liveRow(profileId, itemId) ?: return@write
            q.libraryItemQueries.upsert(row.copy(hlc = tick().toString(), dirty = true, deleted = true))
        }
    }

    /**
     * Records playback of [videoId] at [timeMs] of [durationMs] (stremio-core `ActionPlayer::TimeChanged`). Call it
     * while playing and on pause, stop and exit; report seeks with [recordSeek] first, or the jump counts as
     * watched time.
     *
     * - A new video moves the pointer, and its time watched and watched flag start over.
     * - Otherwise the time played since the last update is added to time watched and the overall, and the position
     *   only moves forward.
     * - Unlike Stremio, the resume position moves to a new video right away, and the overall counts each played
     *   millisecond once (Stremio adds a video's time watched to it again when the pointer moves).
     * - The first update [watched] (the playback counts the video as watched, `PlaybackRules.countsAsWatched` with the
     *   profile's watched threshold) flags the video, `timesWatched` goes up once and, given [meta], the video's watched
     *   mark is set ([WatchedBitField]; not over a stored field that can't be read, which stays as it is);
     *   [ProgressUpdate.crossedWatchedThreshold] reports it. An episode then moves the pointer on in the same write
     *   ([LibraryItemState.settled]).
     * - Unlike Stremio, a rewatch (an episode of [meta] already watched that the pointer isn't on) leaves the pointer
     *   where it is: Continue Watching keeps the episode it had, and the rewatch's position is the player's alone. With
     *   no position to keep, the item moves to the next episode not watched after it ([movedOnFrom]). So does an episode
     *   of a saved [meta] that the marks are past ([WatchedBitField.isPast]), watched or not, and the one the pointer is
     *   on once it counted: its mark isn't set to say so, and a later position would bring it back to Continue Watching.
     *
     * The item is [itemId]'s, the one [upsertFromMeta] gave as the playback began; once that is gone, [meta]'s title's.
     * Returns `null` when there is none. [at] as for [addToLibrary].
     */
    suspend fun recordProgress(
        profileId: String,
        itemId: String,
        videoId: String,
        timeMs: Long,
        durationMs: Long,
        meta: MetaItem? = null,
        watched: Boolean = false,
        at: Long? = null,
    ): ProgressUpdate? =
        db.write(at) {
            val row = playedRow(profileId, itemId, meta) ?: return@write null
            val past = meta != null && WatchedBitField.isPast(row.watched, meta)
            if (past && (row.video_id != videoId || row.flagged_watched == 1L)) {
                return@write ProgressUpdate(save(row.copy(last_watched = now())).toModel(), crossedWatchedThreshold = false)
            }
            if (meta != null && row.video_id != videoId && meta.isEpisode(videoId) && WatchedBitField.of(row.watched, meta).isWatched(videoId)) {
                return@write ProgressUpdate(save(movedOnFrom(row, meta, videoId).copy(last_watched = now()), meta).toModel(), crossedWatchedThreshold = false)
            }
            var next = row.copy(last_watched = now())
            next = if (row.video_id != videoId) {
                next.copy(
                    video_id = videoId,
                    time_watched = 0,
                    flagged_watched = 0,
                    time_offset = timeMs.coerceAtLeast(0),
                    duration = durationMs.coerceAtLeast(0),
                )
            } else {
                val played = (timeMs - row.time_offset).coerceAtLeast(0)
                next.copy(
                    time_watched = row.time_watched + played,
                    overall_time_watched = row.overall_time_watched + played,
                ).let { if (timeMs > row.time_offset) it.copy(time_offset = timeMs, duration = durationMs.coerceAtLeast(0)) else it }
            }
            val crossed = next.flagged_watched == 0L && watched
            if (crossed) {
                next = next.copy(flagged_watched = 1, times_watched = next.times_watched + 1)
                if (meta != null && meta.videos.isNotEmpty()) {
                    marksToChange(next, meta)?.let { marks -> next = next.copy(watched = marks.apply { set(videoId, true) }.serialize()) }
                }
                // Watched, but not in the marks, which would move the item on: it leaves Continue Watching.
                if (past) next = next.copy(time_offset = 0)
            }
            if (next.temp && next.times_watched == 0L) next = next.copy(removed = true)
            if (next.removed) next = next.copy(temp = true)
            ProgressUpdate(save(next, meta).toModel(), crossed)
        }

    /**
     * A seek in [videoId] to [timeMs] (stremio-core `ActionPlayer::Seek`): moves the position without counting watched
     * time, when the pointer is on [videoId] (a rewatch leaves it where it was, [recordProgress], whose item this is) and
     * the video hasn't counted over a saved [meta] that the marks are past, as there.
     */
    suspend fun recordSeek(profileId: String, itemId: String, videoId: String, timeMs: Long, durationMs: Long, meta: MetaItem? = null) {
        db.write {
            val row = playedRow(profileId, itemId, meta)?.takeIf { it.video_id == videoId } ?: return@write
            if (row.flagged_watched == 1L && meta != null && WatchedBitField.isPast(row.watched, meta)) return@write
            save(row.copy(last_watched = now(), time_offset = timeMs.coerceAtLeast(0), duration = durationMs.coerceAtLeast(0)))
        }
    }

    /**
     * Marks the item watched or unwatched (Stremio's `MetaItemMarkAsWatched`): watched counts one more watch, clears
     * the resume position and creates the item if needed; unwatched resets the count and the current video's watched
     * flag, so playing it again counts as a watch. Per-video marks are left alone ([markAllWatched] sets them too).
     * Returns whether it marked: false for unwatched without an item.
     */
    suspend fun markWatched(profileId: String, meta: MetaSnapshot, watched: Boolean): Boolean = db.write {
        val row = liveRow(profileId, meta.id) ?: if (watched) newRow(profileId, meta) else return@write false
        save(row.markedWatched(watched, now()))
        true
    }

    /**
     * Marks one video of [meta] watched or unwatched ([WatchedBitField]; stremio-core `MarkVideoAsWatched`), creating
     * the item (not in the library) to mark one watched. Marking watched moves `lastWatched` up to the video's
     * release date if that is later; an item that rests on a video now watched moves on ([LibraryItemState.settled]).
     * Unmarking one clears the watched flag of the video the item rests on, unless that is watched with nothing out left
     * after it: playing it again counts as a watch, and the series has an episode left.
     * Returns whether the video's mark changed: never over a stored field that can't be read ([marksToChange]).
     * [played]: the video was played to its end where nothing recorded it (a player app that reports nothing): an item
     * without a position moves on from it, as after a playback here ([movedOnFrom]).
     */
    suspend fun markVideoWatched(
        profileId: String,
        meta: MetaItem,
        videoId: String,
        watched: Boolean,
        played: Boolean = false,
    ): Boolean = db.write {
        val video = meta.videos.firstOrNull { it.id == videoId } ?: return@write false
        val row = rowForMarks(profileId, meta, watched) ?: return@write false
        val marks = marksToChange(row, meta) ?: return@write false
        val changed = marks.isWatched(videoId) != watched
        marks.set(videoId, watched)
        var next = row.copy(watched = marks.serialize())
        if (watched) next = next.copy(last_watched = laterOf(next.last_watched, video.released))
        if (!watched) next = next.copy(flagged_watched = 0)
        if (played) next = movedOnFrom(next, meta, videoId)
        save(next, meta)
        changed
    }

    /**
     * Marks the videos of [season] (0 for specials) watched or unwatched (stremio-core `MarkSeasonAsWatched`). Unlike
     * Stremio, marking watched leaves videos released after now unmarked, so an episode doesn't arrive already
     * watched. An item that rests on a video now watched moves on past the watched videos ([LibraryItemState.settled]);
     * unmarking clears its watched flag as [markVideoWatched] does.
     * Returns the videos whose mark changed, in the season's order: none over a stored field that can't be read
     * ([marksToChange]).
     */
    suspend fun markSeasonWatched(profileId: String, meta: MetaItem, season: Int, watched: Boolean): List<String> = db.write {
        val videos = meta.videosInSeason(season).filter { !watched || isReleased(it) }
        if (videos.isEmpty()) return@write emptyList()
        val row = rowForMarks(profileId, meta, watched) ?: return@write emptyList()
        val marks = marksToChange(row, meta) ?: return@write emptyList()
        val changed = videos.filter { marks.isWatched(it.id) != watched }.map { it.id }
        videos.forEach { marks.set(it.id, watched) }
        var next = row.copy(watched = marks.serialize())
        if (watched) next = next.copy(last_watched = laterOf(next.last_watched, videos.last().released))
        if (!watched) next = next.copy(flagged_watched = 0)
        save(next, meta)
        changed
    }

    /**
     * Marks the whole item watched or unwatched: [markWatched], plus every video's mark for an item with videos
     * (only videos released by now when marking watched, as [markSeasonWatched]); a stored field that can't be read
     * keeps its marks ([marksToChange]). Unwatched, an item with videos also rests on none of them, at no position, so the
     * title starts over at its first; and it is every item of the title ([itemOf]), or another one's marks would be the
     * title's next. Returns the videos whose mark changed on the title's item, as [markSeasonWatched]; null for unwatched
     * without an item, which marks nothing. Marks past a saved [meta] ([WatchedBitField.isPast]) stay when marking
     * watched; unwatched clears them with the rest.
     */
    suspend fun markAllWatched(profileId: String, meta: MetaItem, watched: Boolean): List<String>? = db.write {
        val row = rowForMarks(profileId, meta, watched) ?: return@write null
        val (marked, changed) = allMarked(row, meta, watched)
        save(marked, meta)
        if (!watched) {
            q.libraryItemQueries.ofTitle(profileId, meta).executeAsList()
                .filter { it.item_id != row.item_id && it.isOf(meta) }
                .forEach { save(allMarked(it, meta, watched = false).first, meta) }
        }
        changed
    }

    /** [row] with [meta]'s title and videos marked, and the videos whose mark that changed ([markAllWatched]). */
    private fun Tx.allMarked(row: Library_item, meta: MetaItem, watched: Boolean): Pair<Library_item, List<String>> {
        val past = WatchedBitField.isPast(row.watched, meta)
        if (past && watched) return row to emptyList()
        val marked = row.markedWatched(watched, now())
        if (meta.videos.isEmpty() || !watched && row.watched == null && row.video_id == null) return marked to emptyList()
        // Its marks field stays, if empty: by its anchor the item is still known as this title's (imdbTitle).
        val next = if (watched) marked else marked.copy(video_id = null, time_offset = 0, time_watched = 0)
        if (past) return next.copy(watched = WatchedBitField.empty(meta.watchedOrder).serialize()) to meta.videos.map { it.id }
        val marks = marksToChange(row, meta) ?: return next to emptyList()
        val videos = meta.videos.filter { !watched || isReleased(it) }
        val changed = videos.filter { marks.isWatched(it.id) != watched }.map { it.id }
        if (!watched) return next.copy(watched = WatchedBitField.empty(meta.watchedOrder).serialize()) to changed
        videos.forEach { marks.set(it.id, true) }
        return next.copy(watched = marks.serialize()) to changed
    }

    /**
     * [row]'s marks of [meta]'s videos to change; null when its stored field can't be read, or not over a saved [meta]
     * ([WatchedBitField.isPast]), and stays as it is (logged): marks set over none would replace every mark it holds,
     * here and, through sync, everywhere.
     */
    private fun marksToChange(row: Library_item, meta: MetaItem): WatchedBitField? {
        if (WatchedBitField.isPast(row.watched, meta)) {
            Log.w("library") { "${row.item_id}: its marks are past the episodes saved with its downloads, and a mark doesn't replace them" }
            return null
        }
        val marks = WatchedBitField.readable(row.watched, meta)
        if (marks == null) Log.e("library") { "${row.item_id}: its watched field can't be read, and a mark doesn't replace it" }
        return marks
    }

    /**
     * Keeps [certifications], the age ratings [meta]'s addon sent, with its title's item, if there is one: by them a kids
     * profile judges it where only the library's copy is at hand. Not a change of the user's: `_mtime` stays, and what
     * another device recorded since the version kept here wins over it ([Tx.after]).
     */
    suspend fun keepCertifications(profileId: String, meta: MetaItem, certifications: List<String>) {
        if (certifications.isEmpty()) return
        db.write {
            val row = rowOf(profileId, meta.id, meta) ?: return@write
            val kept = row.copy(certifications = encodeCertifications(certifications))
            if (kept != row) q.libraryItemQueries.upsert(kept.copy(hlc = after(Hlc.parse(row.hlc)).toString(), dirty = true))
        }
    }

    /** Stores Stremio's watched-videos bitfield ([LibraryItemState.watchedVideos]) as given. */
    suspend fun setWatchedVideos(profileId: String, itemId: String, watchedVideos: String?) {
        mutate(profileId, itemId) { it.copy(watched = watchedVideos) }
    }

    /**
     * Takes the item out of Continue Watching as Stremio's dismiss does (`RewindLibraryItem` and
     * `DismissNotificationItem`): clears the resume position and moves `lastWatched` to now, so the episodes out by now
     * are no longer new and a series comes back only for one out later
     * ([com.edde746.tortuga.presentation.calendar.newEpisodesUpNext]). Where the title goes on with another item
     * ([inUse]), this one keeps its `lastWatched`, which would make it that item, and stays out by following no new
     * episodes instead (`noNotif`). The other item isn't written: it could be behind what another device watched.
     */
    suspend fun rewind(profileId: String, itemId: String) {
        db.write {
            val row = liveRow(profileId, itemId) ?: return@write
            val items = row.imdbTitle()?.let { title ->
                q.libraryItemQueries.ofImdbTitle(profileId, setOf(title.value), title).executeAsList().filter { it.imdbTitle() == title }
            }
            val goesOn = items?.maxWithOrNull(inUse) ?: row
            save(if (goesOn.item_id == itemId) row.copy(time_offset = 0, last_watched = now()) else row.copy(time_offset = 0, no_notif = true))
        }
    }

    /**
     * Moves the pointer to [videoId] of [meta] (stremio-core `advance_to_video`) as the user asks for it as the next one:
     * it starts unwatched at position 1 ms, which keeps the item in Continue Watching; a video already watched moves on
     * past it ([LibraryItemState.settled]). An item that rests on the episode this ends at, with a position (a later one
     * left partway, then an earlier one played), keeps it, and one whose marks are past a saved [meta] stays where it
     * rests ([WatchedBitField.isPast]). [itemId]: the item the playback records to, as for [recordProgress]; null is the
     * title's.
     */
    suspend fun advanceToVideo(profileId: String, meta: MetaItem, videoId: String, itemId: String? = null) {
        db.write {
            val row = playedRow(profileId, itemId, meta)?.takeUnless { WatchedBitField.isPast(it.watched, meta) } ?: return@write
            val advanced = row.advancedTo(videoId).settled(meta, now())
            save(if (row.time_offset > 0 && advanced.video_id == row.video_id) row else advanced, meta)
        }
    }

    /**
     * [videoId] of [meta] was left past its credits before it counts as watched (a threshold past them), or Up next goes
     * on from it by itself: the pointer moves to [next] at its start, past it when it is watched, or without one back to
     * [videoId]'s start (a movie, an episode with nothing out after it). Only from [videoId]: a rewatch leaves the
     * episode Continue Watching had, its position with it ([recordProgress]). An episode that counts as watched moved on
     * as it was recorded. [itemId] as for [advanceToVideo].
     */
    suspend fun moveOn(profileId: String, meta: MetaItem, videoId: String, next: Video?, itemId: String? = null) {
        db.write {
            val row = playedRow(profileId, itemId, meta)?.takeIf { it.video_id == videoId } ?: return@write
            save(if (next != null) row.advancedTo(next.id) else row.copy(time_offset = 0, last_watched = now()), meta)
        }
    }

    /** Holds the item [itemId], [meta]'s title, to the one rule ([LibraryItemState.settled]); writes only a change. */
    private suspend fun settle(profileId: String, itemId: String, meta: MetaItem) {
        db.write {
            val row = liveRow(profileId, itemId) ?: return@write
            save(row, meta)
        }
    }

    /**
     * Holds Continue Watching to the one rule ([LibraryItemState.settled]) for what writers without the meta stored (a
     * sync from another device's older build, a file import, a state an older build left here): each of its episode
     * items with watched marks is [settle]d with its meta from [metaOf], asked once per item it answers for. An item it
     * has no meta for (no addon answered: offline, a timeout) is asked for again with a change of the episode it rests on
     * or of its marks, as [answersMayDiffer] emits another value, or a while later ([AskedMetas]), not with each change of
     * the library. Runs until cancelled; a change whose settling throws is logged, and the next change settles what is
     * left.
     */
    suspend fun settleContinueWatching(
        profileId: String,
        answersMayDiffer: Flow<Any?> = flowOf(null),
        metaOf: suspend (type: String, id: String) -> MetaItem?,
    ) {
        val metas = AskedMetas(db.wallClock, metaOf)
        val items = db.observeList(db.database.libraryItemQueries.selectContinueWatching(profileId, Long.MAX_VALUE))
        combine(items, answersMayDiffer, ::Pair).collect { (rows, answers) ->
            metas.answersAsOf(answers)
            try {
                for (row in rows) {
                    if (row.video_id == null || row.video_id == row.item_id || row.watched == null) continue
                    val meta = metas.meta(row.type, row.item_id, state = row.video_id to row.watched) ?: continue
                    val state = row.toModel().state
                    if (state.settled(meta, Instant.fromEpochMilliseconds(db.wallClock())) != state) settle(profileId, row.item_id, meta)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("library", e) { "settling Continue Watching failed (${e::class.simpleName})" }
            }
        }
    }

    private suspend fun mutate(profileId: String, itemId: String, change: Tx.(Library_item) -> Library_item) {
        db.write {
            val row = liveRow(profileId, itemId) ?: return@write
            save(change(row))
        }
    }

    private fun Tx.liveRow(profileId: String, itemId: String) =
        q.libraryItemQueries.selectLive(profileId, itemId).executeAsOneOrNull()

    /** The item to change: [itemId]'s, or [meta]'s title's where the caller has the meta of that id ([itemOf]). */
    private fun Tx.rowOf(profileId: String, itemId: String, meta: MetaItem?): Library_item? =
        if (meta == null) liveRow(profileId, itemId) else itemOf(meta, q.libraryItemQueries.ofTitle(profileId, meta).executeAsList())

    /** The item a playback records to: [itemId]'s, or once that is gone (or for null) [meta]'s title's. */
    private fun Tx.playedRow(profileId: String, itemId: String?, meta: MetaItem?): Library_item? =
        itemId?.let { liveRow(profileId, it) } ?: meta?.let { rowOf(profileId, it.id, it) }

    /** The item to change marks on, with [meta]'s fields; created (not in the library) only to mark something watched. */
    private fun Tx.rowForMarks(profileId: String, meta: MetaItem, watched: Boolean): Library_item? {
        val snapshot = meta.librarySnapshot()
        return rowOf(profileId, meta.id, meta)?.let { withMeta(it, snapshot) } ?: if (watched) newRow(profileId, snapshot) else null
    }

    /**
     * [row] after a playback of [videoId], an episode of [meta] watched already: on the next episode out that isn't, at
     * its start (Up next), so the series played is in Continue Watching; as it was when it has a position to keep, or
     * nothing is left to watch after [videoId].
     */
    private fun Tx.movedOnFrom(row: Library_item, meta: MetaItem, videoId: String): Library_item {
        if (row.time_offset > 0) return row
        val next = meta.nextUnwatched(videoId, WatchedBitField.of(row.watched, meta), Instant.fromEpochMilliseconds(now())) ?: return row
        return row.advancedTo(next.id).let { if (it.removed) it.copy(temp = true) else it }
    }

    /** [row] with [meta]'s fields, its poster as [keptPoster] keeps it. */
    private fun Tx.withMeta(row: Library_item, meta: MetaSnapshot) =
        row.copy(
            type = meta.type,
            name = meta.name,
            poster = keptPoster(meta, row.poster),
            poster_shape = meta.posterShape,
            certifications = encodeCertifications(meta.certifications) ?: row.certifications,
        )

    /**
     * The poster the item keeps of [meta]: its own, unless it is a file on this device (the artwork a download saved,
     * which the download manager's saved meta and downloads give as `file:` URLs): then the item's [current] one, else
     * the addon's poster the title's downloads were saved with, else none.
     */
    private fun Tx.keptPoster(meta: MetaSnapshot, current: String?): String? {
        fun String?.isFile() = this?.startsWith("file:", ignoreCase = true) == true
        if (!meta.poster.isFile()) return meta.poster
        return current?.takeUnless { it.isFile() }
            ?: q.libraryItemQueries.selectDownloadPoster(meta.id).executeAsOneOrNull()
    }

    /** Out by now; a video without a date counts as out. */
    private fun Tx.isReleased(video: Video): Boolean = video.released?.let { it.toEpochMilliseconds() <= now() } ?: true

    /**
     * A new temporary item (Stremio's `LibraryItem::from(MetaItemPreview)`). A tombstone of the same item is
     * replaced, keeping its record id and server version so the revival pushes on top of the deletion.
     */
    private fun Tx.newRow(profileId: String, meta: MetaSnapshot): Library_item {
        val now = now()
        val tombstone = q.libraryItemQueries.select(profileId, meta.id).executeAsOneOrNull()
        return Library_item(
            profile_id = profileId,
            item_id = meta.id,
            type = meta.type,
            name = meta.name,
            poster = keptPoster(meta, current = null),
            poster_shape = meta.posterShape,
            removed = true,
            temp = true,
            ctime = now,
            mtime = now,
            last_watched = now,
            time_watched = 0,
            time_offset = 0,
            overall_time_watched = 0,
            times_watched = 0,
            flagged_watched = 0,
            duration = 0,
            video_id = null,
            watched = null,
            no_notif = false,
            record_id = tombstone?.record_id ?: RecordKey.LibraryItem(profileId, meta.id).recordId(),
            hlc = "",
            server_version = tombstone?.server_version,
            dirty = true,
            deleted = false,
            certifications = encodeCertifications(meta.certifications),
        )
    }

    /**
     * Writes [row] as a local change, held to the one rule ([LibraryItemState.settled]) when the write knows the item's
     * [meta], unless its content equals the stored row (Stremio's `eq_no_mtime`), and returns the stored row.
     */
    private fun Tx.save(row: Library_item, meta: MetaItem? = null): Library_item {
        val settled = if (meta == null) row else row.settled(meta, now())
        val stored = q.libraryItemQueries.select(settled.profile_id, settled.item_id).executeAsOneOrNull()
        if (stored != null && !stored.deleted && stored.sameContent(settled)) return stored
        val written = settled.copy(mtime = now(), hlc = tick().toString(), dirty = true, deleted = false)
        q.libraryItemQueries.upsert(written)
        return written
    }
}

/** The live items that can be [meta]'s title's ([itemOf] picks): under its ids, or of its IMDb title. */
private fun LibraryItemQueries.ofTitle(profileId: String, meta: MetaItem): Query<Library_item> =
    meta.imdbTitle?.let { ofImdbTitle(profileId, meta.ids, it) } ?: selectLiveOf(profileId, meta.ids)

private fun LibraryItemQueries.ofImdbTitle(profileId: String, ids: Set<String>, title: ImdbId): Query<Library_item> =
    selectLiveOfImdbTitle(profileId, ids, title.value, "${title.value}:", "${title.value};")

/**
 * The item of [meta]'s title among [rows] ([ofTitle]; see [LibraryRepository]): of those that are of it the one
 * [inUse], else the one under the meta's own id whatever it rests on; null when there is neither.
 */
private fun itemOf(meta: MetaItem, rows: List<Library_item>): Library_item? =
    rows.filter { it.isOf(meta) }.maxWithOrNull(inUse) ?: rows.firstOrNull { it.item_id == meta.id }

/**
 * Which of a title's items it goes on with, the greatest: one with any history before one only added, then the one last
 * watched. Not the one last changed (`_mtime`): Continue Watching settling an item, a sync and a refreshed name or poster
 * change the others too, where only a playback, a mark of the title and the item in use leaving Continue Watching
 * ([LibraryRepository.rewind]) move `lastWatched`. The rest settles a tie the same way for every addon.
 *
 * Two cases pick what the user may not expect, and lose nothing: an older build moves `lastWatched` on whichever item
 * leaves Continue Watching there, so the title can go on with the older history; and two TMDB titles whose episodes
 * share an IMDb id are taken for one where the meta lists the episode.
 */
private val inUse: Comparator<Library_item> = compareBy(
    { it.video_id != null || it.watched != null || it.times_watched > 0 },
    { it.last_watched },
    { ImdbId.parse(it.item_id) != null },
    { it.item_id },
)

/**
 * The IMDb title this item is of, by its own id, else by the episode it rests on or its marks are anchored on; a
 * `tmdb:…` movie's by the video it rests on. Null when nothing says: an anime list's entry can be one season of the
 * title its episodes go by, and a collection rests on one of its movies.
 */
private fun Library_item.imdbTitle(): ImdbId? {
    val key = StremioId.parse(item_id)
    if (key is StremioId.Imdb) return key.id
    if (key is StremioId.Anime) return null
    fun titleOf(videoId: String): ImdbId? = (StremioId.parse(videoId) as? StremioId.Imdb)?.takeIf { it.episode != null || key is StremioId.Tmdb }?.id
    return video_id?.let(::titleOf) ?: watched?.let(WatchedBitField::anchor)?.let(::titleOf)
}

/**
 * This item can go on as [meta]'s: it is kept under one of [meta]'s ids or is of its IMDb title, a movie's for a movie;
 * it rests on no video, or on one that [meta] lists or plays the title as ([MetaItem.titleVideoId]); and its marks, if
 * any, are of [meta]'s videos ([WatchedBitField.isOf]); of a saved [meta]'s own IMDb title, it can also be past the
 * videos listed then ([MetaItem.saved]). An item that rests on another id for the movie stays as it is,
 * for the devices that play it by that one. One with neither, under an id nothing in [meta] shows ([MetaItem.unprovenId]),
 * has to have [meta]'s name.
 */
private fun Library_item.isOf(meta: MetaItem): Boolean {
    if ((type == MOVIE) != (meta.type == MOVIE) || item_id !in meta.ids && imdbTitle() != meta.imdbTitle) return false
    if (meta.saved && type != MOVIE && meta.imdbTitle != null && imdbTitle() == meta.imdbTitle) return true
    val video = video_id
    if (video == null && watched == null) return item_id != meta.unprovenId || meta.isNamed(name)
    return (video == null || meta.plays(video)) && watched.let { it == null || WatchedBitField.isOf(it, meta) }
}

private const val MOVIE = "movie"

/** stremio-core `LibraryItem::mark_as_watched`, at [now]; unwatched also clears the current video's watched flag. */
private fun Library_item.markedWatched(watched: Boolean, now: Long) =
    if (watched) copy(times_watched = times_watched + 1, last_watched = now, time_offset = 0) else copy(times_watched = 0, flagged_watched = 0)

/** stremio-core `advance_to_video`, without adding the time watched to the overall again (see recordProgress). */
private fun Library_item.advancedTo(videoId: String) =
    copy(video_id = videoId, time_watched = 0, flagged_watched = 0, time_offset = 1)

/** [LibraryItemState.settled] on a stored row, at [now] (epoch milliseconds). */
private fun Library_item.settled(meta: MetaItem, now: Long): Library_item {
    val state = toModel().state.settled(meta, Instant.fromEpochMilliseconds(now))
    return copy(video_id = state.videoId, time_watched = state.timeWatched, time_offset = state.timeOffset, flagged_watched = state.flaggedWatched)
}

/** `lastWatched` after marking a video released at [released] watched (stremio-core `mark_video_as_watched`). */
private fun laterOf(lastWatched: Long?, released: Instant?): Long? {
    val releasedMs = released?.toEpochMilliseconds()
    return when {
        lastWatched == null -> releasedMs
        releasedMs != null && lastWatched < releasedMs -> releasedMs
        else -> lastWatched
    }
}

/** Equal apart from `_mtime` and the sync columns. */
private fun Library_item.sameContent(other: Library_item) =
    copy(mtime = 0, hlc = "", server_version = null, dirty = false) ==
        other.copy(mtime = 0, hlc = "", server_version = null, dirty = false)

internal fun Library_item.toModel() = LibraryItem(
    id = item_id,
    type = type,
    name = name,
    poster = poster,
    posterShape = poster_shape,
    removed = removed,
    temp = temp,
    ctime = ctime,
    mtime = mtime,
    state = LibraryItemState(
        lastWatched = last_watched,
        timeWatched = time_watched,
        timeOffset = time_offset,
        overallTimeWatched = overall_time_watched,
        timesWatched = times_watched,
        flaggedWatched = flagged_watched,
        duration = duration,
        videoId = video_id,
        watchedVideos = watched,
        noNotif = no_notif,
    ),
    certifications = decodeCertifications(certifications).orEmpty(),
)
