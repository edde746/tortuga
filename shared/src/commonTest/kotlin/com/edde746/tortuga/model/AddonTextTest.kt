package com.edde746.tortuga.model

import kotlin.test.Test
import kotlin.test.assertEquals

/** The display texts of an addon's metas hold HTML character references; what goes back to an addon stays as it came. */
class AddonTextTest {
    private fun meta(fields: String): MetaItem =
        (AddonResponse.decode("""{"meta":{"id":"tt1&amp;2","type":"movie",$fields}}""").content as ResourceContent.Meta).item

    private fun preview(fields: String): MetaItemPreview =
        (AddonResponse.decode("""{"metas":[{"id":"tt1","type":"movie",$fields}]}""").content as ResourceContent.Metas).items.single()

    private fun name(text: String) = preview(""""name":"$text"""").name

    @Test
    fun aTitlesTextsAreDecodedAndItsIdsAreNot() {
        val item = meta(
            """"name":"Tom &amp; Jerry","description":"A B&amp;B","videos":[
                {"id":"tt1:1&amp;1","season":1,"episode":1,"name":"It&#39;s","overview":"&#273;&#7891;ng"}]""",
        )
        assertEquals("tt1&amp;2", item.id)
        assertEquals("Tom & Jerry", item.name)
        assertEquals("A B&B", item.preview.description)
        val episode = item.videos.single()
        assertEquals("tt1:1&amp;1", episode.id)
        assertEquals("It's", episode.title)
        assertEquals("đồng", episode.overview)
    }

    @Test
    fun aPersonsLinkSearchesForTheNameItShows() {
        val sent = preview(
            """"links":[{"name":"Judith O&apos;Dea","category":"Cast","url":"stremio:///search?search=Judith%20O%26apos%3BDea"}]""",
        )
        val built = preview(""""cast":["Judith O&apos;Dea"]""")
        for (link in listOf(sent.links.single(), built.links.single())) {
            assertEquals("Judith O'Dea", link.name)
            assertEquals(DeepLink.Search("Judith O'Dea"), DeepLink.parse(link.url))
        }
    }

    @Test
    fun aGenreIsAskedForAsTheAddonWroteIt() {
        val url = "stremio:///discover/https%3A%2F%2Faddon.example%2Fmanifest.json/movie/top?genre=Sci-Fi%20%26amp%3B%20Fantasy"
        val sent = preview(""""links":[{"name":"Sci-Fi &amp; Fantasy","category":"Genres","url":"$url"}]""").links.single()
        val built = preview(""""genres":["Sci-Fi &amp; Fantasy"]""").links.single()
        assertEquals(url, sent.url)
        for (link in listOf(sent, built)) {
            assertEquals("Sci-Fi & Fantasy", link.name)
            assertEquals(listOf(ExtraValue("genre", "Sci-Fi &amp; Fantasy")), (DeepLink.parse(link.url) as DeepLink.Discover).extra)
        }
    }

    @Test
    fun aProgrammesNamesAreDecoded() {
        val programme = meta(
            """"videos":[{"id":"p","startTime":"2026-01-01T10:00:00Z","endTime":"2026-01-01T11:00:00Z",
                "genres":["News &amp; Talk"],"cast":["Jack O&apos;Connell"],"directors":["Maggie O&apos;Farrell"]}]""",
        ).videos.single().programme!!
        assertEquals(listOf("News & Talk"), programme.genres)
        assertEquals(listOf("Jack O'Connell"), programme.cast)
        assertEquals(listOf("Maggie O'Farrell"), programme.directors)
    }

    @Test
    fun namedAndNumericReferencesAreDecodedOneLevel() {
        assertEquals("& < > ' \u00A0", name("&amp; &lt; &gt; &apos; &nbsp;"))
        assertEquals("\"", name("&quot;"))
        assertEquals("'''", name("&#39;&#x27;&#X27;"))
        assertEquals("😀", name("&#128512;"))
        assertEquals("&lt;", name("&amp;lt;"))
    }

    @Test
    fun anythingElseStaysAsItIs() {
        for (text in listOf(
            "Law & Order", "Woodstone B&B; Isaac", "&eacute;", "&AMP;", "&apos", "&;", "&#;", "&#x;", "&#+39;", "&#3a;",
            "&#0;", "&#xD800;", "&#x110000;", "&#99999999999;",
        )) {
            assertEquals(text, name(text))
        }
        assertEquals("& & '&", name("& & &apos;&"))
    }

    /** What the app keeps of a title (a download's meta) reads back as it was, its text not decoded again. */
    @Test
    fun aKeptItemReadsBackTheSame() {
        val item = meta(
            """"name":"&amp;lt;","links":[{"name":"&amp;amp;","category":"Cast","url":"stremio:///search?search=%26amp%3Bamp%3B"}],
                "videos":[{"id":"v","title":"&amp;gt;"}]""",
        )
        assertEquals("&lt;", item.name)
        assertEquals(item, AddonJson.decodeFromString(MetaItem.serializer(), AddonJson.encodeToString(MetaItem.serializer(), item)))
    }
}
