@file:OptIn(ExperimentalObjCName::class)

package com.edde746.tortuga.model

import com.edde746.tortuga.net.UriComponent
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName
import kotlin.time.Instant

/**
 * A catalog item (stremio-core `MetaItemPreview`, decoded through its `MetaItemPreviewLegacy`): when `links` is
 * absent, links are built from the legacy `imdbRating`, `genres`, `cast` and `director`; when `trailerStreams` is
 * absent, they are built from the legacy `trailers` of type `Trailer`.
 *
 * Lenient where stremio-core would drop the whole item: an invalid image URL, `released` date or `posterShape` is
 * treated as absent, and a malformed link or trailer is skipped.
 */
@Serializable(with = MetaItemPreviewSerializer::class)
data class MetaItemPreview(
    val id: String,
    val type: String,
    /** Empty when the addon sends none. */
    val name: String = "",
    val poster: String? = null,
    val background: String? = null,
    val logo: String? = null,
    /** `descriptionText` in Swift: `description` would clash with `NSObject.description`. */
    @ObjCName("descriptionText")
    val description: String? = null,
    /** Free text such as `2010` or `2011-2019`; numbers are rendered as text. */
    val releaseInfo: String? = null,
    val runtime: String? = null,
    val released: Instant? = null,
    val posterShape: PosterShape = PosterShape.POSTER,
    val links: List<Link> = emptyList(),
    val trailerStreams: List<Stream> = emptyList(),
    val behaviorHints: MetaItemBehaviorHints = MetaItemBehaviorHints(),
    /**
     * `imdb_id`, which Cinemeta and anime addons add (it isn't in stremio-core's type): the IMDb title of an item whose
     * own id is another kind (`kitsu:…`). Kept only when it is an IMDb title id; the trackers read it.
     */
    val imdbId: String? = null,
    /**
     * `country`, `language` and `awards`, free text that Cinemeta and other addons add (they aren't in stremio-core's
     * type): `United States, United Kingdom`, `Won 10 Primetime Emmys`. Detail lists them.
     */
    val country: String? = null,
    val language: String? = null,
    val awards: String? = null,
    /** `website`, the title's official site (the SDK has it, stremio-core doesn't): an absolute URL, else absent. */
    val website: String? = null,
    /**
     * The age ratings the addon sent, in this order, each once: `certification`, `app_extras.certification`,
     * `app_extras.certificationLocal`, `ageRating` (none is in stremio-core's type; text as sent, `TV-MA`, `16`). A kids
     * profile tightens with them, never loosens.
     */
    val certifications: List<String> = emptyList(),
) {
    /**
     * The title is a live channel (stremio-core `is_live`): `behaviorHints.isLive`, or the type `tv`. It plays its own
     * id, whatever videos it lists (a schedule), and has no next episode.
     */
    val isLive: Boolean get() = behaviorHints.isLive || type == "tv"

    /**
     * The release year: the first four-digit year in [releaseInfo] (`2011–2019` is 2011), else [released]'s (UTC).
     * Derived, never written: the one year a download's folder and a watch-together descriptor name.
     */
    val year: Int? = releaseInfo?.let { YEAR.find(it) }?.value?.toInt() ?: released?.toString()?.take(4)?.toIntOrNull()

    /**
     * The addon's IMDb rating: the leading number of the name of the first [Link.IMDB] link to imdb.com
     * ([imdbRatingOf]); an anime addon files its own list's score under that category, linking its own site.
     * Derived, never written.
     */
    val imdbRating: Double? = links.firstOrNull { it.category == Link.IMDB && it.onImdb }?.let { imdbRatingOf(it.name) }

    /**
     * The title's page on IMDb: the addon's own link to it, else the page of the first IMDb id among [id], [imdbId] and
     * the default video's; null when none names one. Derived, never written.
     */
    internal val imdbPage: String?
        get() = links.firstOrNull { it.category == Link.IMDB && it.imdbTitle != null }?.url
            ?: listOf(id, imdbId, behaviorHints.defaultVideoId).firstNotNullOfOrNull { (it?.let(StremioId::parse) as? StremioId.Imdb)?.id }
                ?.let { "https://www.imdb.com/title/${it.value}/" }

    /** [id] parsed; `null` for an addon's own namespace. Derived, never written. */
    internal val stremioId: StremioId? = StremioId.parse(id)
}

private val YEAR = Regex("""\d{4}""")

private val LEADING_NUMBER = Regex("""^\d{1,2}(\.\d+)?""")

/** An IMDb link's rating: the leading number of its name (`9.3`; Cinemeta writes the number alone), else null. */
private fun imdbRatingOf(name: String): Double? = LEADING_NUMBER.find(name.trim())?.value?.toDoubleOrNull()

/** A full meta item: the preview fields plus [videos]. */
@Serializable(with = MetaItemSerializer::class)
data class MetaItem(
    val preview: MetaItemPreview,
    /**
     * Unique by id (first wins), sorted as stremio-core does: episodes by season (specials, season 0, last) then
     * episode, before videos without series info; those by release date (oldest first when the item has episodes,
     * newest first otherwise), undated last.
     */
    val videos: List<Video> = emptyList(),
    /**
     * The addon that sent this item ([com.edde746.tortuga.addons.AddonAggregator.meta]): the streams its videos carry
     * ([Video.streams]) are that addon's. Null for an item from elsewhere (the one saved with downloads, a
     * watch-together room's); it isn't written with the item.
     */
    val addon: Descriptor? = null,
    /**
     * The id the addon was asked for, where it answered with another ([id]) of the same title ([askedBy]): an addon that
     * keeps TMDB's ids answers `tt0903747` with `tmdb:1396`, one that keeps IMDb's the other way round. What the device
     * keeps of the title can be under either ([com.edde746.tortuga.data.library.LibraryRepository]), where nothing in
     * the answer shows the id ([unprovenId]) only what is itself of this title. It isn't written with the item.
     */
    val askedId: String? = null,
    /**
     * This isn't an addon's list of now, and its [videos] may be fewer than the title has: the item kept with the
     * title's downloads on this device (an addon can list later ones by now), or one made from what is known of a single
     * video (a download's, a room's). What the library keeps of a video it doesn't list isn't gone
     * ([com.edde746.tortuga.data.library.LibraryRepository]). It isn't written with the item.
     */
    val saved: Boolean = false,
) {
    val id: String get() = preview.id
    val type: String get() = preview.type
    val name: String get() = preview.name

    /** Seasons in [videos] order, specials (0) included. */
    val seasons: List<Int> get() = videos.mapNotNull { it.seriesInfo?.season }.distinct()

    fun videosInSeason(season: Int): List<Video> = videos.filter { it.seriesInfo?.season == season }

    /** Each video's position in [videos], by id (the first of an id listed twice): built once per item. */
    private val positions: Map<String, Int> by lazy {
        HashMap<String, Int>(videos.size * 2).also { map -> videos.forEachIndexed { index, video -> map.getOrPut(video.id) { index } } }
    }

    /** The number of episodes of each season in [videos] (specials, 0, included): counted once per item. */
    internal val episodesPerSeason: Map<Int, Int> by lazy {
        HashMap<Int, Int>().also { map -> videos.forEach { video -> video.seriesInfo?.let { map[it.season] = (map[it.season] ?: 0) + 1 } } }
    }

    /**
     * The ids of [videos] in the order of Stremio's watched marks (stremio-watched-bitfield): season, then episode,
     * then release date, each missing value first (so specials, season 0, come first here, unlike in [videos]); a
     * stable sort of [videos]. Sorted once per item.
     */
    internal val watchedOrder: List<String> by lazy {
        videos.sortedWith(
            compareBy<Video>(
                { it.seriesInfo?.season?.toLong() ?: Long.MIN_VALUE },
                { it.seriesInfo?.episode?.toLong() ?: Long.MIN_VALUE },
                { it.released?.toEpochMilliseconds() ?: Long.MIN_VALUE },
            ),
        ).map { it.id }
    }

    /** The release dates of [videos], of the first dated video of each id, oldest first: sorted once per item. */
    internal val releases: List<Instant> by lazy {
        val seen = HashSet<String>()
        videos.mapNotNull { video -> video.released?.takeIf { seen.add(video.id) } }.sorted()
    }

    /**
     * [videos] as the title's episodes, or a channel's videos: none for a title that lists only itself (Kitsu lists a
     * movie as its season 1, episode 1), and without a live title's programmes, which are never played by themselves.
     */
    internal val episodes: List<Video> by lazy {
        val only = videos.singleOrNull()?.id
        when {
            only != null && (only == id || type == "movie" && only == titleVideoId) -> emptyList()
            preview.isLive && videos.any { it.programme != null } -> videos.filter { it.programme == null }
            else -> videos
        }
    }

    /** The video [videoId] of [episodes]; null when it isn't one of them. */
    internal fun episode(videoId: String): Video? = video(videoId)?.takeIf { episodes === videos || it in episodes }

    /** The position of [videoId] in [videos] (the first of an id listed twice); -1 when it isn't one of them. */
    internal fun indexOfVideo(videoId: String): Int = positions[videoId] ?: -1

    /** The video this title plays as a whole: its default one, which can go by another id (`tt…` of a `tmdb:…` movie), else its own id. */
    internal val titleVideoId: String get() = preview.behaviorHints.defaultVideoId ?: id

    /** The IMDb titles this item names as its own: its id, its `imdb_id` and its IMDb page. */
    private val imdbTitles: Set<ImdbId> by lazy {
        (listOf(id, preview.imdbId) + preview.links.filter { it.category == Link.IMDB }.map { it.imdbTitle }).mapNotNullTo(HashSet()) { it?.let(ImdbId::parse) }
    }

    /**
     * The IMDb title this item is; null when it names none, or more than one, and for an anime list's entry, which can
     * be one season of the IMDb title it names.
     */
    internal val imdbTitle: ImdbId? by lazy { imdbTitles.singleOrNull()?.takeIf { StremioId.parse(id) !is StremioId.Anime } }

    /** Every id the title is known by: its own first, then [askedId] and its IMDb title's. */
    internal val ids: Set<String> get() = setOfNotNull(id, askedId, imdbTitle?.value)

    /**
     * This item as the answer to a request for [asked]: its [askedId] where it can be that title.
     *
     * - An IMDb id has to be one the item itself carries, as its IMDb title, its default video or its videos' prefix: an
     *   answer that doesn't can be any title, a wrong one too, and so can one that names another IMDb title. So does an
     *   anime list's: its entry can be one season of the title that answers.
     * - Of any other id the answer needn't say anything (an addon that keeps IMDb's ids answers `tmdb:1396` with
     *   `tt0903747` alone): it can be the title asked for unless its own id is another of the same kind (`tmdb:1397`).
     *   Without a sign the id is [unprovenId].
     */
    internal fun askedBy(asked: String): MetaItem {
        if (asked == id) return this
        val same = when (StremioId.parse(asked)) {
            is StremioId.Imdb, is StremioId.Anime -> carries(asked)
            else -> ImdbId.parse(id) != null || asked.substringBefore(':', "") != id.substringBefore(':', "")
        }
        return if (same) copy(askedId = asked) else this
    }

    /** This item shows it is the title [asked]: it is its IMDb title and no other is, its default video or its videos' prefix. */
    private fun carries(asked: String): Boolean {
        val title = ImdbId.parse(asked)
        if (title != null && imdbTitles.isNotEmpty()) return imdbTitles.all { it == title }
        return preview.behaviorHints.defaultVideoId == asked || videos.any { it.id.startsWith("$asked:") }
    }

    /**
     * [askedId] where nothing in this item shows it is that title: an addon can map the id to another one, so what is
     * kept under it is this title's only where it says so itself, by its videos ([plays]) or its name ([isNamed]).
     */
    internal val unprovenId: String? by lazy { askedId?.takeUnless(::carries) }

    /** [videoId] is one of this title's: one of [videos], or the title itself ([titleVideoId]). */
    internal fun plays(videoId: String): Boolean = videoId == titleVideoId || video(videoId) != null

    /** [name] is this title's, in any case. */
    internal fun isNamed(name: String): Boolean = name.isNotBlank() && name.trim().equals(this.name.trim(), ignoreCase = true)

    /** What is kept of the video [videoId] under [metaId] (a download, a player app's playback) is this title's. */
    internal fun holds(metaId: String, videoId: String): Boolean = metaId in ids && (metaId != unprovenId || plays(videoId))

    /** The video [videoId] of [videos] (the first of an id listed twice); null when it isn't one of them. */
    internal fun video(videoId: String): Video? = positions[videoId]?.let(videos::get)

    /**
     * The streams this item carries for its video [videoId] (stremio-core `meta_streams`): the video's own `streams`,
     * else, for a YouTube addon's video (`yt_id:{channel}:{video}`), that video's YouTube stream. None for a video the
     * item doesn't list.
     */
    fun carriedStreams(videoId: String): List<Stream> {
        val video = video(videoId) ?: return emptyList()
        if (video.streams.isNotEmpty()) return video.streams
        val ytId = video.id.takeIf { it.startsWith(YOUTUBE_ID_PREFIX) }?.split(':')?.getOrNull(2)?.takeIf { it.isNotEmpty() }
        return listOfNotNull(ytId?.let { Stream(source = StreamSource.YouTube(it)) })
    }
}

/** stremio-core `YOUTUBE_ADDON_ID_PREFIX`: the YouTube addon's video ids, `yt_id:{channel}:{video}`. */
private const val YOUTUBE_ID_PREFIX = "yt_id:"

/** A video of a meta item: an episode of a series, one video of a channel, or a programme of a live channel. */
@Serializable(with = VideoSerializer::class)
data class Video(
    val id: String,
    /** `title`, or the legacy `name`; empty when neither is set. */
    val title: String = "",
    val released: Instant? = null,
    val overview: String? = null,
    val thumbnail: String? = null,
    /** `streams`, or the legacy single `stream`. */
    val streams: List<Stream> = emptyList(),
    /** Set when both `season` and `episode` are non-negative integers. */
    val seriesInfo: SeriesInfo? = null,
    /** `trailerStreams`, or `trailers` (the SDK's name for them on a video): streams, as the title's trailers are. */
    val trailerStreams: List<Stream> = emptyList(),
    /**
     * Where this video is on IMDb: anime addons' `imdb_id`, `imdbSeason` and `imdbEpisode` (the Kitsu addon's episode
     * 1 of a sequel entry is an IMDb season 2 episode). Set when all three are valid; the trackers read it.
     */
    val imdb: ImdbEpisode? = null,
    /** Set when the video is a scheduled programme of a live channel ([Programme]). */
    val programme: Programme? = null,
    /**
     * `runtime`, the video's own length where the addon knows it, free text (`24 min`, `1h5min`); a number, minutes, as
     * `24 min`. Null for a programme, which has its own.
     */
    val runtime: String? = null,
)

/**
 * A video's slot in a live channel's schedule (stremio-core `VideoEpgInfo`, the addon SDK's `docs/epg.md`): a video
 * with both `startTime` and `endTime`, the end strictly after the start, is a programme; any other video isn't one
 * and no guide shows it. The rest are the SDK's optional programme fields, read leniently: a malformed one is absent.
 * A programme never plays by its own id: its channel does.
 */
data class Programme(
    val start: Instant,
    val end: Instant,
    /** Free text, `45 min`. */
    val runtime: String? = null,
    /** Free text, the original air year: `2026`. */
    val releaseInfo: String? = null,
    val genres: List<String> = emptyList(),
    val cast: List<String> = emptyList(),
    val directors: List<String> = emptyList(),
    val links: List<Link> = emptyList(),
    val ratings: List<Rating> = emptyList(),
) {
    /** On air at [now]: from [start] (included) to [end] (excluded). */
    fun isOn(now: Instant): Boolean = start <= now && now < end

    /** A content rating, `PG` in the `TVPG` system. */
    data class Rating(val value: String, val system: String? = null, val icon: String? = null)
}

@Serializable
data class SeriesInfo(val season: Int, val episode: Int)

/** An episode on IMDb: [id] is the series' title id (`tt5626028`). */
@Serializable
data class ImdbEpisode(val id: String, val season: Int, val episode: Int)

/**
 * A detail link. [category] is free text, trimmed; Cinemeta uses `imdb`, `Genres`, `Cast`, `Directors`, `Writers`,
 * `share`. A category with a fixed meaning is read in any case (`IMDb`) and kept as its constant ([IMDB], [SHARE]);
 * the others keep the addon's case, which Detail shows as a group's title.
 */
@Serializable
data class Link(val name: String, val category: String, val url: String) {
    /** The IMDb title id of an IMDb page's link, else null. */
    internal val imdbTitle: String? get() = IMDB_PAGE.matchEntire(url)?.groupValues?.get(1)?.lowercase()

    /** The link leads to imdb.com. */
    internal val onImdb: Boolean get() = IMDB_SITE.containsMatchIn(url)

    /** A genre's link into Cinemeta's catalogs with a type they don't have: Cinemeta answers it with an error. */
    internal val isDeadGenre: Boolean
        get() = (DeepLink.parse(url) as? DeepLink.Discover)?.let { it.transportUrl == CINEMETA_MANIFEST && it.type !in CINEMETA_TYPES } == true

    companion object {
        private val IMDB_SITE = Regex("^https?://(?:www\\.|m\\.)?imdb\\.com(?:[/?#:]|$)", RegexOption.IGNORE_CASE)
        private val IMDB_PAGE = Regex("^https?://(?:www\\.|m\\.)?imdb\\.com/title/(tt[0-9]{1,10})(?:[/?#].*)?$", RegexOption.IGNORE_CASE)

        /** The category of the title's IMDb page, its name the rating (stremio-core's legacy `imdbRating`). */
        const val IMDB = "imdb"

        /** The category of the title's share link. */
        const val SHARE = "share"
    }
}

enum class PosterShape { POSTER, SQUARE, LANDSCAPE }

/** `behaviorHints` of a meta item. Keys this client doesn't know are kept in [other]. */
data class MetaItemBehaviorHints(
    val isLive: Boolean = false,
    val defaultVideoId: String? = null,
    val featuredVideoId: String? = null,
    val hasScheduledVideos: Boolean = false,
    val other: Map<String, JsonElement> = emptyMap(),
)

/** TMDB's image server's SVG logos, each of which it also serves as a PNG under the same name. */
private val TMDB_SVG = Regex("""(https?://image\.tmdb\.org/t/p/[^?#]+)\.svg""", RegexOption.IGNORE_CASE)

/** The logo at [url], one of TMDB's as the PNG in place of the SVG, which the apps' image loaders don't all draw. */
private fun drawableLogo(url: String): String = TMDB_SVG.matchEntire(url)?.let { "${it.groupValues[1]}.png" } ?: url

/** stremio-core `CINEMETA_URL`: the base of the genre links built for legacy items. */
private const val CINEMETA_MANIFEST = "https://v3-cinemeta.strem.io/manifest.json"

/** The types of Cinemeta's catalogs. */
private val CINEMETA_TYPES = setOf("movie", "series")

/**
 * How the readers below take a display text (names, descriptions, overviews, link names): as it is, which is right for
 * an item this app wrote. An addon's answer is read with [decodeHtmlReferences] instead ([AddonResponse.decode]), once:
 * over the app's own copy a second pass would take `&lt;`, meant as it reads, for a reference.
 */
private val AS_WRITTEN: (String) -> String = { it }

internal object MetaItemPreviewSerializer : JsonTreeSerializer<MetaItemPreview>("MetaItemPreview") {
    override fun read(element: JsonElement): MetaItemPreview = read(element.asObject("meta item"), DropCounter())

    fun read(o: JsonObject, drops: DropCounter, text: (String) -> String = AS_WRITTEN): MetaItemPreview {
        val id = o.reqString("id")
        val type = o.reqString("type")
        return MetaItemPreview(
            id = id,
            type = type,
            name = text(o.optString("name").orEmpty()),
            poster = o.optUrlLenient("poster"),
            background = o.optUrlLenient("background"),
            logo = o.optUrlLenient("logo")?.let(::drawableLogo),
            description = o.optString("description")?.let(text),
            releaseInfo = o.optNumberAsString("releaseInfo"),
            runtime = o.optNumberAsString("runtime"),
            released = o.releasedLenient(allowMillis = true),
            posterShape = when ((o["posterShape"] as? JsonPrimitive)?.takeIf { it.isString }?.content) {
                "square" -> PosterShape.SQUARE
                "landscape" -> PosterShape.LANDSCAPE
                else -> PosterShape.POSTER
            },
            links = when (val links = o["links"]) {
                null, JsonNull -> legacyLinks(o, id, type, text)
                else -> decodeEach(links, drops) { readLink(it, text) }
            },
            trailerStreams = when (val trailerStreams = o["trailerStreams"]) {
                null, JsonNull -> legacyTrailers(o["trailers"])
                else -> decodeEach(trailerStreams, drops) { StreamSerializer.read(it, drops) }
            },
            behaviorHints = o["behaviorHints"]?.takeUnless { it is JsonNull }?.let(::readHints) ?: MetaItemBehaviorHints(),
            imdbId = o.imdbTitleId("imdb_id"),
            country = o.optText("country"),
            language = o.optText("language"),
            awards = o.optText("awards"),
            website = o.optUrlLenient("website"),
            certifications = certificationsOf(o),
        )
    }

    /** A non-blank string at [key], trimmed; anything else (absent, a number, a list) as absent. */
    private fun JsonObject.optText(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

    /** [MetaItemPreview.certifications] from where addons put them; a number counts as its text. */
    private fun certificationsOf(o: JsonObject): List<String> {
        val extras = o["app_extras"] as? JsonObject
        return listOf(o["certification"], extras?.get("certification"), extras?.get("certificationLocal"), o["ageRating"])
            .mapNotNull { (it as? JsonPrimitive)?.takeUnless { p -> p is JsonNull }?.content?.trim()?.takeIf { text -> text.isNotEmpty() } }
            .distinct()
    }

    internal fun readLink(element: JsonElement, text: (String) -> String): Link {
        val o = element.asObject("link")
        val category = o.reqString("category").trim()
        val known = listOf(Link.IMDB, Link.SHARE).firstOrNull { it.equals(category, ignoreCase = true) }
        return Link(name = text(o.reqString("name")), category = known ?: category, url = searchedAs(o.reqUrl("url"), text))
    }

    /**
     * [url], a search link's with its query as the display text it is: Cinemeta's link of a person holds the name with
     * its references (`Judith O&apos;Dea`), by which no addon finds anything. Any other link stays as the addon sent it.
     */
    private fun searchedAs(url: String, text: (String) -> String): String {
        if ("%26" !in url) return url
        val query = (DeepLink.parse(url) as? DeepLink.Search)?.query ?: return url
        val read = text(query)
        return if (read == query) url else DeepLink.Search(read).toUrl()
    }

    /**
     * `imdbRating` → an `imdb` link, `genres` → `Genres` links into Cinemeta's `top` catalog, `cast` and `director`
     * (the SDK's deprecated name lists, which stremio-core drops) → `Cast` and `Directors` links that search for the
     * name, as Cinemeta's own links do. A genre's link sends the genre back as the addon wrote it.
     */
    private fun legacyLinks(o: JsonObject, id: String, type: String, text: (String) -> String): List<Link> {
        val imdb = runCatching { o.optNumberAsString("imdbRating") }.getOrNull()?.let {
            Link(name = it, category = Link.IMDB, url = "https://imdb.com/title/" + UriComponent.encode(id))
        }
        val genres = o.names("genres").map { genre ->
            Link(
                name = text(genre),
                category = "Genres",
                url = DeepLink.Discover(CINEMETA_MANIFEST, type, "top", listOf(ExtraValue(Extras.GENRE, genre))).toUrl(),
            )
        }
        fun people(key: String, category: String) = o.names(key).map { sent ->
            val name = text(sent)
            Link(name = name, category = category, url = DeepLink.Search(name).toUrl())
        }
        return listOfNotNull(imdb) + genres + people("cast", "Cast") + people("director", "Directors")
    }

    /** The non-blank strings of the list at [key], trimmed; anything else in it, or at [key], is left out. */
    private fun JsonObject.names(key: String): List<String> = (this[key] as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()?.takeIf { name -> name.isNotEmpty() } }

    /** Legacy `trailers`: `{source, type}` entries of type `Trailer` (or YouTube streams) become YouTube streams. */
    private fun legacyTrailers(element: JsonElement?): List<Stream> = (element as? JsonArray).orEmpty().mapNotNull { item ->
        val t = item as? JsonObject ?: return@mapNotNull null
        val source = (t["source"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val kind = (t["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        when {
            source != null && kind != null -> source.takeIf { kind == "Trailer" }
            else -> (t["ytId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        }?.let { Stream(source = StreamSource.YouTube(it)) }
    }

    private fun readHints(element: JsonElement): MetaItemBehaviorHints {
        val o = element.asObject("behaviorHints")
        return MetaItemBehaviorHints(
            isLive = o.optBoolean("isLive"),
            defaultVideoId = o.optString("defaultVideoId"),
            featuredVideoId = o.optString("featuredVideoId"),
            hasScheduledVideos = o.optBoolean("hasScheduledVideos"),
            other = o.filterKeys { it !in KNOWN_HINTS },
        )
    }

    private val KNOWN_HINTS = setOf("isLive", "defaultVideoId", "featuredVideoId", "hasScheduledVideos")

    override fun write(value: MetaItemPreview): JsonElement = buildJsonObject { writeFields(value) }

    fun JsonObjectBuilder.writeFields(value: MetaItemPreview) {
        put("id", value.id)
        put("type", value.type)
        put("name", value.name)
        putIfNotNull("poster", value.poster)
        putIfNotNull("background", value.background)
        putIfNotNull("logo", value.logo)
        putIfNotNull("description", value.description)
        putIfNotNull("releaseInfo", value.releaseInfo)
        putIfNotNull("runtime", value.runtime)
        putIfNotNull("released", value.released?.toString())
        put("posterShape", value.posterShape.name.lowercase())
        put("links", JsonArray(value.links.map { AddonJson.encodeToJsonElement(Link.serializer(), it) }))
        put("trailerStreams", JsonArray(value.trailerStreams.map(StreamSerializer::write)))
        putIfNotNull("imdb_id", value.imdbId)
        putIfNotNull("country", value.country)
        putIfNotNull("language", value.language)
        putIfNotNull("awards", value.awards)
        putIfNotNull("website", value.website)
        // Back where the reader looks, in its order, so the list reads back the same.
        value.certifications.getOrNull(0)?.let { put("certification", it) }
        if (value.certifications.size > 1) {
            put("app_extras", buildJsonObject {
                put("certification", value.certifications[1])
                value.certifications.getOrNull(2)?.let { put("certificationLocal", it) }
            })
        }
        value.certifications.getOrNull(3)?.let { put("ageRating", it) }
        val hints = value.behaviorHints
        if (hints != MetaItemBehaviorHints()) {
            put("behaviorHints", buildJsonObject {
                if (hints.isLive) put("isLive", true)
                putIfNotNull("defaultVideoId", hints.defaultVideoId)
                putIfNotNull("featuredVideoId", hints.featuredVideoId)
                if (hints.hasScheduledVideos) put("hasScheduledVideos", true)
                hints.other.forEach { (k, v) -> put(k, v) }
            })
        }
    }
}

internal object MetaItemSerializer : JsonTreeSerializer<MetaItem>("MetaItem") {
    override fun read(element: JsonElement): MetaItem = read(element, DropCounter())

    fun read(element: JsonElement, drops: DropCounter, text: (String) -> String = AS_WRITTEN): MetaItem {
        val o = element.asObject("meta item")
        val preview = MetaItemPreviewSerializer.read(o, drops, text)
        val videos = decodeEach(o["videos"], drops) { VideoSerializer.read(it, drops, text) }.distinctBy { it.id }
        return MetaItem(preview, sortVideos(videos))
    }

    /** stremio-core `VideoSortedVecAdapter`; a stable sort, so equal videos keep the addon's order. */
    private fun sortVideos(videos: List<Video>): List<Video> {
        val isSeries = videos.any { it.seriesInfo != null }
        return videos.sortedWith { a, b ->
            val sa = a.seriesInfo
            val sb = b.seriesInfo
            when {
                sa != null && sb != null -> {
                    val seasonA = if (sa.season == 0) Int.MAX_VALUE else sa.season
                    val seasonB = if (sb.season == 0) Int.MAX_VALUE else sb.season
                    compareValues(seasonA, seasonB).takeIf { it != 0 } ?: compareValues(sa.episode, sb.episode)
                }
                sa != null -> -1
                sb != null -> 1
                a.released != null && b.released != null ->
                    if (isSeries) a.released.compareTo(b.released) else b.released.compareTo(a.released)
                a.released != null -> -1
                b.released != null -> 1
                else -> 0
            }
        }
    }

    override fun write(value: MetaItem): JsonElement = buildJsonObject {
        with(MetaItemPreviewSerializer) { writeFields(value.preview) }
        put("videos", JsonArray(value.videos.map(VideoSerializer::write)))
    }
}

internal object VideoSerializer : JsonTreeSerializer<Video>("Video") {
    override fun read(element: JsonElement): Video = read(element, DropCounter())

    fun read(element: JsonElement, drops: DropCounter, text: (String) -> String = AS_WRITTEN): Video {
        val o = element.asObject("video")
        val season = o.uint("season")
        val episode = o.uint("episode")
        val programme = readProgramme(o, text)
        val streams = when (val s = o["streams"] ?: o["stream"]) {
            null, JsonNull -> emptyList()
            is JsonArray -> decodeEach(s, drops) { StreamSerializer.read(it, drops) }
            else -> listOf(StreamSerializer.read(s, drops))
        }
        return Video(
            id = o.reqString("id"),
            title = text(o.optString("title") ?: o.optString("name").orEmpty()),
            released = o.releasedLenient(allowMillis = false),
            overview = o.optString("overview")?.let(text),
            thumbnail = o.optString("thumbnail"),
            streams = streams,
            seriesInfo = if (season != null && episode != null) SeriesInfo(season, episode) else null,
            trailerStreams = decodeEach(o["trailerStreams"]?.takeUnless { it is JsonNull } ?: o["trailers"], drops) { StreamSerializer.read(it, drops) },
            imdb = o.imdbTitleId("imdb_id")?.let { id ->
                val imdbSeason = o.uint("imdbSeason")
                val imdbEpisode = o.uint("imdbEpisode")
                if (imdbSeason != null && imdbEpisode != null) ImdbEpisode(id, imdbSeason, imdbEpisode) else null
            },
            programme = programme,
            runtime = if (programme == null) o.textLenient("runtime") ?: o.uint("runtime")?.takeIf { it > 0 }?.let { "$it min" } else null,
        )
    }

    /** The video's [Programme]: both times valid and the end after the start; null otherwise. */
    private fun readProgramme(o: JsonObject, text: (String) -> String): Programme? {
        val start = o.instantLenient("startTime") ?: return null
        val end = o.instantLenient("endTime")?.takeIf { it > start } ?: return null
        val ignored = DropCounter()
        return Programme(
            start = start,
            end = end,
            runtime = o.textLenient("runtime"),
            releaseInfo = o.textLenient("releaseInfo"),
            genres = o.namesLenient("genres", text),
            cast = o.namesLenient("cast", text),
            directors = o.namesLenient("directors", text),
            links = (o["links"] as? JsonArray)?.let { links ->
                decodeEach(links, ignored) { MetaItemPreviewSerializer.readLink(it, text) }
            }.orEmpty(),
            ratings = (o["ratings"] as? JsonArray)?.let { ratings -> decodeEach(ratings, ignored, ::readRating) }.orEmpty(),
        )
    }

    private fun readRating(element: JsonElement): Programme.Rating {
        val o = element.asObject("rating")
        return Programme.Rating(value = o.reqString("value"), system = o.textLenient("system"), icon = o.optUrlLenient("icon"))
    }

    private fun JsonObject.instantLenient(key: String): Instant? =
        textLenient(key)?.let { text ->
            try {
                Instant.parse(text)
            } catch (_: IllegalArgumentException) {
                null
            }
        }

    /** A non-blank string, trimmed; anything else is absent. */
    private fun JsonObject.textLenient(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

    /** The non-blank strings of a list; anything else in it, or a value that isn't a list, is left out. */
    private fun JsonObject.namesLenient(key: String, text: (String) -> String): List<String> =
        (this[key] as? JsonArray).orEmpty().mapNotNull { item ->
            (item as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }?.let(text)
        }

    private fun JsonObject.uint(key: String): Int? =
        (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it in 0..UInt.MAX_VALUE.toLong() }
            ?.let { if (it > Int.MAX_VALUE) null else it.toInt() }

    override fun write(value: Video): JsonElement = buildJsonObject {
        put("id", value.id)
        put("title", value.title)
        putIfNotNull("released", value.released?.toString())
        putIfNotNull("overview", value.overview)
        putIfNotNull("thumbnail", value.thumbnail)
        if (value.streams.isNotEmpty()) put("streams", JsonArray(value.streams.map(StreamSerializer::write)))
        value.seriesInfo?.let {
            put("season", it.season)
            put("episode", it.episode)
        }
        if (value.trailerStreams.isNotEmpty()) put("trailerStreams", JsonArray(value.trailerStreams.map(StreamSerializer::write)))
        value.imdb?.let {
            put("imdb_id", it.id)
            put("imdbSeason", it.season)
            put("imdbEpisode", it.episode)
        }
        putIfNotNull("runtime", value.runtime)
        value.programme?.let { programme ->
            put("startTime", programme.start.toString())
            put("endTime", programme.end.toString())
            putIfNotNull("runtime", programme.runtime)
            putIfNotNull("releaseInfo", programme.releaseInfo)
            if (programme.genres.isNotEmpty()) putStrings("genres", programme.genres)
            if (programme.cast.isNotEmpty()) putStrings("cast", programme.cast)
            if (programme.directors.isNotEmpty()) putStrings("directors", programme.directors)
            if (programme.links.isNotEmpty()) put("links", JsonArray(programme.links.map { AddonJson.encodeToJsonElement(Link.serializer(), it) }))
            if (programme.ratings.isNotEmpty()) {
                put("ratings", JsonArray(programme.ratings.map { rating ->
                    buildJsonObject {
                        put("value", rating.value)
                        putIfNotNull("system", rating.system)
                        putIfNotNull("icon", rating.icon)
                    }
                }))
            }
        }
    }
}

/** An RFC 3339 date string, or (for catalog items) epoch milliseconds; anything unparseable is null. */
private fun JsonObject.releasedLenient(allowMillis: Boolean): Instant? {
    val e = this["released"] as? JsonPrimitive ?: return null
    return if (e.isString) {
        try {
            Instant.parse(e.content)
        } catch (_: IllegalArgumentException) {
            null
        }
    } else if (allowMillis) {
        e.longOrNull?.let { Instant.fromEpochMilliseconds(it) }
    } else {
        null
    }
}

/** An IMDb title id (`tt0944947`) under [key]; any other value is ignored, since these fields are addon extras. */
private fun JsonObject.imdbTitleId(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { ImdbId.parse(it) != null }
