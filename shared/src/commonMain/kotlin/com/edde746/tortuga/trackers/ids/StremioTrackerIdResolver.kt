package com.edde746.tortuga.trackers.ids

import com.edde746.tortuga.model.ImdbId
import com.edde746.tortuga.model.SeriesInfo
import com.edde746.tortuga.model.StremioId
import com.edde746.tortuga.model.videoIsTitle
import com.edde746.tortuga.trackers.ResolvedIds
import com.edde746.tortuga.trackers.TrackerIdResolver
import com.edde746.tortuga.trackers.TrackerItem
import dev.edde746.trackers.AnimeIds
import dev.edde746.trackers.ExternalIds

/**
 * The [TrackerIdResolver] for Stremio ids over the Fribb and Anime-Lists mappings:
 *
 * - **IMDb and TMDB ids** (`tt…[:s:e]`, `tmdb:…[:s:e]`) go to Trakt, Simkl and MDBList as they are, season and episode
 *   included; the meta adds the other catalog id where it names one. With anime ids wanted, Fribb finds the anime
 *   entries of that title and Anime-Lists picks the one the episode belongs to (split-cour seasons). The episode's
 *   number on that entry is the Anime-Lists match, or the episode less the entry's offset in its season, or (a single
 *   entry numbered absolutely across seasons) its place counted over the meta's earlier seasons. That entry's episode
 *   then gives the place on the other numbering: Cinemeta counts as TVDB does, a `tmdb:` title's addon as TMDB.
 * - **Anime ids** (`kitsu:`, `mal:`, `anilist:`, `anidb:` with the entry's own episode number) are anime ids
 *   themselves. With anime ids wanted, or where the meta doesn't say what the item is on IMDb, Fribb adds the other
 *   lists' ids and the title's IMDb/TMDB/TVDB ids, and Anime-Lists (or, where it has no entry, Fribb's season and
 *   offset) places the episode on TVDB's and TMDB's seasons.
 * - **The meta** fills what is still missing, before giving up: `imdb_id`, IMDb and TMDB links, and the per-video IMDb
 *   episode that anime addons add, which comes before the datasets' place. For an addon's own ids this is the only way
 *   anything reaches a tracker.
 *
 * A dataset that can't be had (offline, no copy yet) is logged by [AnimeMappings] and the item resolves without it;
 * this resolver doesn't throw.
 */
class StremioTrackerIdResolver internal constructor(private val mappings: AnimeMappingSource) : TrackerIdResolver {
    constructor(mappings: AnimeMappings) : this(mappings.source)

    override suspend fun resolve(item: TrackerItem, animeIds: Boolean): ResolvedIds? {
        val meta = item.meta?.let { MetaIds.of(it, item.videoId) }
        val movie = item.type == MOVIE
        val id = StremioId.ofVideo(item.stremioId, item.videoId, item.meta) ?: meta?.let { videoOf(item, it, movie) } ?: return null
        val resolved = when (id) {
            is StremioId.Catalog -> {
                // A TMDB addon names a `tmdb:` title's episodes by IMDb's id, but counts them as TMDB does.
                val tmdb = id is StremioId.Tmdb || item.stremioId is StremioId.Tmdb
                catalog(id, movie, meta, animeIds, if (tmdb) AnimeListProvider.TMDB else AnimeListProvider.TVDB)
            }
            is StremioId.Anime -> anime(id, movie, meta, animeIds)
        }
        return resolved.takeUnless { it.ids.isEmpty && it.anime == null }
    }

    /**
     * The video [item] plays by the ids its [meta] adds, where its own ids don't say (an addon's own namespace): the
     * title's IMDb id, else its TMDB id, for the title itself; for an episode, the addon's IMDb episode, else the
     * video's season and episode on that id. Null when the meta names neither, or not the episode's place.
     */
    private fun videoOf(item: TrackerItem, meta: MetaIds, movie: Boolean): StremioId? {
        val title = meta.imdb?.let(ImdbId::parse)?.let { StremioId.Imdb(it) } ?: meta.tmdb(movie)?.let { StremioId.Tmdb(it) }
        if (videoIsTitle(item.metaId, item.videoId)) return title
        meta.video?.let { video -> ImdbId.parse(video.id)?.let { return StremioId.Imdb(it, video.season, video.episode) } }
        return StremioId.ofVideo(title ?: return null, item.videoId, item.meta)
    }

    /** [numbering]: whose seasons [id]'s season and episode are. */
    private suspend fun catalog(id: StremioId.Catalog, movie: Boolean, meta: MetaIds?, animeIds: Boolean, numbering: AnimeListProvider): ResolvedIds {
        var ids = when (id) {
            is StremioId.Imdb -> ExternalIds(imdb = id.id.value)
            is StremioId.Tmdb -> ExternalIds(tmdb = id.id)
        }
        if (meta != null) ids = ids.copy(imdb = ids.imdb ?: meta.imdb, tmdb = ids.tmdb ?: meta.tmdb(movie))
        val season = id.season
        val episode = id.episode
        val plain = ResolvedIds(ids, season = season, episode = episode, tmdbNumbers = season != null && numbering == AnimeListProvider.TMDB)
        if (!animeIds) return plain

        val fribb = mappings.fribb() ?: return plain
        val found = fribb.lookup(movie = movie, tmdb = ids.tmdb, imdb = ids.imdb)
        if (found.isEmpty()) return plain
        val rows = if (movie) found.filter { it.isFilm(id, ids) } else found
        // The title's other catalog ids, where every candidate entry names the same one.
        ids = ids.copy(
            tmdb = ids.tmdb ?: agreed(rows) { if (movie) it.tmdbMovie else it.tmdbTv },
            tvdb = ids.tvdb ?: if (movie) null else agreed(rows) { it.tvdb },
        )

        if (movie) return ResolvedIds(ids, anime = pickMovieRow(rows)?.animeIds(), isAnime = true)

        val lists = mappings.animeLists()
        if (season == null || episode == null) return ResolvedIds(ids, anime = showRow(rows, lists, ids)?.animeIds(), isAnime = true)

        // Fribb's seasons are read on the id's own numbering where it has any there.
        val seasons = numbering.takeIf { rows.any { row -> row.seasonOn(it) != null } } ?: AnimeListProvider.entries.first { it != numbering }
        val match = lists?.lookupEpisode(ids.tvdb, ids.tmdb, season, episode, numbering) { anidb -> rows.any { it.anidb == anidb } }
        // An AniDB special (anidbseason 0) is numbered beside its entry's regular episodes: written as progress it would
        // rewind or complete the series. One that lies in the entry's own season is an episode of it to the other lists.
        val special = match != null && match.anidbSeason == 0
        val row = when {
            !special -> pickShowRow(rows, season, episode, match, seasons)
            season > 0 -> rows.firstOrNull { it.anidb == match.anidbId && it.isRegularSeries && it.seasonOn(seasons) == season }
            else -> null
        }
        val number = row?.let { entryEpisode(it, rows, season, episode, match.takeUnless { special }, meta, seasons, lists) }
        fun placed(provider: AnimeListProvider) = if (row == null || number == null) null else row.episodeOn(provider, number, lists)
        val tvdb = if (numbering == AnimeListProvider.TMDB) placed(AnimeListProvider.TVDB) else null
        val tmdb = if (numbering == AnimeListProvider.TMDB) SeriesInfo(season, episode) else placed(AnimeListProvider.TMDB)?.let { SeriesInfo(it.season, it.episode) }
        return ResolvedIds(
            ids = ids,
            anime = row?.animeIds(),
            season = tvdb?.season ?: season,
            episode = tvdb?.episode ?: episode,
            animeEpisode = number,
            tmdbNumbers = numbering == AnimeListProvider.TMDB && tvdb == null,
            tmdb = tmdb,
            isAnime = true,
        )
    }

    /**
     * Whether this row's ids are the film [id]'s: a row can hold a series of films, all found by it, and its list ids
     * and [FribbRow]'s catalog ids are the first one's.
     */
    private fun FribbRow.isFilm(id: StremioId.Catalog, ids: ExternalIds): Boolean = when (id) {
        is StremioId.Imdb -> if (imdb != null) imdb == ids.imdb else tmdbMovie == ids.tmdb
        is StremioId.Tmdb -> if (tmdbMovie != null) tmdbMovie == ids.tmdb else imdb == ids.imdb
    }

    /**
     * The entry a whole show is, `null` for one of several: its only regular series, whatever specials and films are
     * filed under the show; without one, the only entry there is.
     */
    private fun showRow(rows: List<FribbRow>, lists: AnimeListsIndex?, ids: ExternalIds): FribbRow? {
        val regular = rows.filter { it.isRegularSeries }
        if (regular.isNotEmpty()) return regular.singleOrNull()
        val entries = lists?.anidbIdsForShow(ids.tvdb, ids.tmdb).orEmpty()
        return when (entries.size) {
            0 -> rows.firstOrNull { !it.isMovie } ?: rows.first()
            1 -> rows.firstOrNull { it.anidb == entries.single() }
            else -> null
        }
    }

    private suspend fun anime(id: StremioId.Anime, movie: Boolean, meta: MetaIds?, animeIds: Boolean): ResolvedIds {
        var anime = when (id.list) {
            StremioId.AnimeList.KITSU -> AnimeIds(kitsu = id.id)
            StremioId.AnimeList.MAL -> AnimeIds(mal = id.id)
            StremioId.AnimeList.ANILIST -> AnimeIds(anilist = id.id)
            StremioId.AnimeList.ANIDB -> AnimeIds(anidb = id.id)
        }
        val entryEpisode = if (movie) null else id.episode?.takeIf { it > 0 }
        var ids = ExternalIds()
        var season: Int? = null
        var episode: Int? = null

        // The addon's IMDb episode comes first: it counts the entry's episodes as the entry's own list does, AniDB's aside.
        val named = if (entryEpisode != null) meta?.video != null else meta != null && (meta.imdb != null || meta.tmdb(movie) != null)
        val row = if (animeIds || !named) mappings.fribb()?.byEntry(id)?.firstOrNull() else null
        var tmdb: SeriesInfo? = null
        var tmdbNumbers = false
        if (row != null) {
            anime = AnimeIds(
                mal = anime.mal ?: row.mal,
                anilist = anime.anilist ?: row.anilist,
                simkl = row.simkl,
                kitsu = anime.kitsu ?: row.kitsu,
                anidb = anime.anidb ?: row.anidb,
            )
            ids = ExternalIds(imdb = row.imdb, tmdb = if (movie) row.tmdbMovie else row.tmdbTv, tvdb = if (movie) null else row.tvdb)
            if (entryEpisode != null) {
                val lists = if (row.anidb != null) mappings.animeLists() else null
                fun placed(provider: AnimeListProvider) = row.episodeOn(provider, entryEpisode, lists, anidbNumber = id.list == StremioId.AnimeList.ANIDB)
                val onTmdb = placed(AnimeListProvider.TMDB)
                val onTvdb = placed(AnimeListProvider.TVDB)
                val place = onTvdb ?: onTmdb
                season = place?.season
                episode = place?.episode
                tmdbNumbers = onTvdb == null && onTmdb != null
                tmdb = onTmdb?.let { SeriesInfo(it.season, it.episode) }
            }
        }

        if (meta != null) {
            ids = ids.copy(imdb = ids.imdb ?: meta.imdb, tmdb = ids.tmdb ?: meta.tmdb(movie))
            val video = meta.video
            // When it is about the same IMDb title as the ids.
            val first = season == null || id.list != StremioId.AnimeList.ANIDB
            if (entryEpisode != null && first && video != null && (ids.imdb == null || ids.imdb == video.id)) {
                ids = ids.copy(imdb = video.id)
                season = video.season
                episode = video.episode
                tmdbNumbers = false
            }
        }
        return ResolvedIds(
            ids = ids,
            anime = anime.takeUnless { it.isEmpty },
            season = season,
            episode = episode,
            animeEpisode = entryEpisode,
            tmdbNumbers = tmdbNumbers,
            tmdb = tmdb,
            isAnime = true,
        )
    }

    /** A film: the first `MOVIE` row, else any (TMDB lists some OVAs and specials as films). */
    private fun pickMovieRow(rows: List<FribbRow>): FribbRow? = rows.firstOrNull { it.isMovie } ?: rows.firstOrNull()

    /**
     * The entry for an episode: the Anime-Lists [match]'s, else the one mapped to [season] of [seasons]' numbering. Where
     * a season holds several entries (split cours), the one whose episode offset in it is the largest below [episode]:
     * Fribb's `episode_offset`. A season no entry is mapped to yet (a new cour) takes an entry without season mapping (an
     * absolutely numbered show), never another season's, and specials take none. Otherwise regular series entries come
     * first, then anything but a film.
     */
    private fun pickShowRow(rows: List<FribbRow>, season: Int, episode: Int, match: AnimeEpisodeMatch?, seasons: AnimeListProvider): FribbRow? {
        if (match != null) return rows.firstOrNull { it.anidb == match.anidbId }
        val inSeason = rows.filter { it.seasonOn(seasons) == season }
        if (inSeason.isNotEmpty()) {
            return inSeason.filter { it.offsetOn(seasons) < episode }.maxWithOrNull(compareBy({ it.offsetOn(seasons) }, { it.isRegularSeries })) ?: inSeason.first()
        }
        if (season <= 0) return null
        val candidates = rows.filter { !it.hasSeasonMapping }
        return candidates.firstOrNull { it.isRegularSeries } ?: candidates.firstOrNull { !it.isMovie } ?: candidates.firstOrNull()
    }

    /**
     * The episode's number on [selected]'s entry (numbered from the episode itself): the Anime-Lists match, less a
     * prologue only AniDB counts; for an entry that is exactly this season, the episode less the entry's offset in it;
     * for the one regular entry of an absolutely numbered show, the episode's place across seasons. `null` where the
     * entry can't be numbered (specials, films, an entry of another season).
     */
    private fun entryEpisode(
        selected: FribbRow,
        rows: List<FribbRow>,
        season: Int,
        episode: Int,
        match: AnimeEpisodeMatch?,
        meta: MetaIds?,
        seasons: AnimeListProvider,
        lists: AnimeListsIndex?,
    ): Int? {
        if (season <= 0) return null
        if (match != null && selected.anidb == match.anidbId) {
            val prologue = lists?.byAnidb?.get(match.anidbId)?.prologueOn(match.provider) ?: 0
            return (match.anidbEpisode - prologue).takeIf { it > 0 }
        }
        if (selected.hasSeasonMapping) {
            if (selected.seasonOn(seasons) != season || selected.isMovie) return null
            return (episode - selected.offsetOn(seasons)).takeIf { it > 0 }
        }
        val regular = rows.filter { it.isRegularSeries }
        if (regular.size != 1 || regular.single() !== selected) return null
        return if (season == 1) episode else meta?.absoluteEpisode(season, episode)
    }

    private fun FribbRow.animeIds(): AnimeIds? =
        AnimeIds(mal = mal, anilist = anilist, simkl = simkl, kitsu = kitsu, anidb = anidb).takeUnless { it.isEmpty }

    private fun MetaIds.tmdb(movie: Boolean): Int? = if (movie) tmdbMovie else tmdbTv

    private inline fun agreed(rows: List<FribbRow>, value: (FribbRow) -> Int?): Int? =
        rows.mapNotNullTo(HashSet(), value).singleOrNull()

    private companion object {
        /** The Stremio type whose ids are films; everything else (`series`, `anime`, …) is a show. */
        const val MOVIE = "movie"
    }
}
