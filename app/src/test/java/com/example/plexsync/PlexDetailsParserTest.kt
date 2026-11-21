package com.example.plexsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

/** Fixtures are trimmed, sanitised replies from a real server (app/src/test/resources/details). */
class PlexDetailsParserTest {

    private fun xml(text: String): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(text.toByteArray())).documentElement

    private fun fixture(name: String): Element {
        val stream = javaClass.classLoader!!.getResourceAsStream("details/$name") ?: error("missing fixture $name")
        return stream.use { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it).documentElement }
    }

    @Test
    fun movieHeaderFields() {
        val d = PlexDetailsParser.parseDetails(fixture("movie_main.xml"))!!
        assertEquals("40378", d.ratingKey)
        assertEquals("movie", d.type)
        assertEquals("Trolls", d.title)
        assertEquals(2016, d.year)
        assertEquals("PG", d.contentRating)
        assertEquals("Find your happy place.", d.tagline)
        assertEquals("DreamWorks Animation", d.studio)
        assertEquals("2016-10-12", d.originallyAvailableAt)
        assertEquals("1", d.librarySectionId)
        assertEquals(5546560L, d.durationMs)
        assertEquals(2069711L, d.viewOffsetMs)
        assertEquals(listOf("Comedy", "Animation", "Adventure", "Family", "Fantasy", "Music", "Musical"), d.genres)
        assertEquals(listOf("Mike Mitchell"), d.directors.map { it.name })
        assertEquals(5, d.writers.size)
    }

    @Test
    fun movieCastHasCharacterThumbAndActorId() {
        val d = PlexDetailsParser.parseDetails(fixture("movie_main.xml"))!!
        val first = d.roles.first()
        assertEquals("Anna Kendrick", first.name)
        assertEquals("Poppy (voice)", first.role)
        assertEquals("21667", first.id)
        assertTrue(first.thumb!!.startsWith("https://metadata-static.plex.tv/"))
        assertEquals(10, d.roles.size)
    }

    @Test
    fun movieMediaInfo() {
        val d = PlexDetailsParser.parseDetails(fixture("movie_main.xml"))!!
        assertEquals("4k", d.videoResolution)
        assertEquals("HDR10", d.hdrFormat)
        assertEquals("eac3", d.audioCodec)
        assertEquals(8, d.audioChannels)
        assertEquals(listOf("English"), d.audioLanguages)
        assertEquals(listOf("English", "Español", "Français"), d.subtitleLanguages)
    }

    @Test
    fun movieRatingsComeFromRatingChildren() {
        val d = PlexDetailsParser.parseDetails(fixture("movie_main.xml"))!!
        val critic = d.ratings.single { it.type == "critic" }
        assertEquals("rottentomatoes://image.rating.ripe", critic.image)
        assertEquals(7.6, critic.value, 0.001)
        assertEquals(4, d.ratings.size) // IMDb, RT critic, RT audience, TMDB
    }

    @Test
    fun movieInlineExtrasAndRelated() {
        val d = PlexDetailsParser.parseDetails(fixture("movie_main.xml"))!!
        assertTrue(d.extras.isNotEmpty())
        assertTrue(d.extras.first().isTrailer)
        assertEquals(
            listOf("The Trolls Collection", "More by Mike Mitchell", "More with Anna Kendrick", "More with Justin Timberlake"),
            d.related.map { it.title }
        )
        // Nested items' people never leak into the title's own lists.
        assertEquals(1, d.directors.size)
    }

    @Test
    fun extrasEndpoint() {
        val extras = PlexDetailsParser.parseExtras(fixture("movie_extras.xml"))
        assertEquals(6, extras.size)
        val trailer = extras.first()
        assertEquals("40379", trailer.item.ratingKey)
        assertEquals("clip", trailer.item.type)
        assertEquals(152000L, trailer.item.durationMs)
        assertTrue(trailer.isTrailer)
        assertTrue(trailer.isOnline) // Plex Pass online trailer: /services/iva/...
        assertEquals(5, extras[4].extraType)
        assertFalse(extras[4].isTrailer)
    }

    @Test
    fun emptyExtras() {
        assertTrue(PlexDetailsParser.parseExtras(fixture("show_extras.xml")).isEmpty())
    }

    @Test
    fun relatedHubsInServerOrder() {
        val hubs = PlexDetailsParser.parseHubs(fixture("movie_related.xml"))
        assertEquals(
            listOf("The Trolls Collection", "More by Mike Mitchell", "More with Anna Kendrick", "More with Justin Timberlake"),
            hubs.map { it.title }
        )
        assertEquals("movie.same.actor.0", hubs[2].identifier)
        assertTrue(hubs[2].more)
        assertTrue(hubs.all { h -> h.items.all { it.type == "movie" } })
    }

    @Test
    fun showRelated() {
        val hubs = PlexDetailsParser.parseHubs(fixture("show_related.xml"))
        assertEquals(listOf("Related Shows", "More from Toei Animation"), hubs.map { it.title })
        assertEquals("show", hubs[0].items.first().type)
    }

    @Test
    fun similarIsOneRow() {
        val hub = PlexDetailsParser.parseSimilar(fixture("show_similar.xml"))
        assertNotNull(hub)
        assertEquals("More Like This", hub!!.title)
        assertEquals(3, hub.items.size)
        assertNull(PlexDetailsParser.parseSimilar(xml("<MediaContainer size=\"0\"/>")))
    }

    @Test
    fun showFields() {
        val d = PlexDetailsParser.parseDetails(fixture("show_main.xml"))!!
        assertTrue(d.isShow)
        assertEquals("One Piece", d.title)
        assertEquals(15, d.childCount)
        assertEquals(578, d.leafCount)
        assertEquals(1, d.viewedLeafCount)
        assertFalse(d.isWatched)
        assertEquals("Toei Animation", d.studio)
        assertEquals("PG-13 - Teens 13 or older", d.contentRating)
        assertEquals(listOf("Action", "Adventure", "Fantasy", "Shounen"), d.genres)
        assertEquals(12, d.roles.size)
        assertNull(d.videoResolution)
    }

    @Test
    fun peopleAreCapped() {
        val roles = (1..50).joinToString("") { "<Role id=\"$it\" tag=\"Actor $it\"/>" }
        val writers = (1..40).joinToString("") { "<Writer tag=\"Writer $it\"/>" }
        val d = PlexDetailsParser.parseDetails(xml("<MediaContainer><Directory ratingKey=\"1\" type=\"show\" title=\"T\">$roles$writers</Directory></MediaContainer>"))!!
        assertEquals(PlexDetailsParser.MAX_PEOPLE, d.roles.size)
        assertEquals(PlexDetailsParser.MAX_PEOPLE, d.writers.size)
        assertEquals("Actor 1", d.roles.first().name)
    }

    @Test
    fun hubItemsAreCapped() {
        val items = (1..30).joinToString("") { "<Video ratingKey=\"$it\" type=\"movie\" title=\"M$it\"/>" }
        val hubs = PlexDetailsParser.parseHubs(xml("<MediaContainer><Hub title=\"H\" more=\"1\" key=\"/k\">$items</Hub></MediaContainer>"))
        assertEquals(PlexDetailsParser.MAX_HUB_ITEMS, hubs.single().items.size)
        assertFalse(PlexDetailsParser.needsMore(hubs.single()))
    }

    @Test
    fun moreHubsAreFollowedOnlyWhenShort() {
        val hub = PlexHub("id", "/k", "H", "movie", more = true, items = listOf(PlexItem("1", "A", "movie")))
        assertTrue(PlexDetailsParser.needsMore(hub))
        assertFalse(PlexDetailsParser.needsMore(hub.copy(more = false)))
        assertFalse(PlexDetailsParser.needsMore(hub.copy(key = null)))
        val full = (1..25).map { PlexItem("$it", "M$it", "movie") }
        val merged = PlexDetailsParser.withMore(hub, full)
        assertEquals(PlexDetailsParser.MAX_HUB_ITEMS, merged.items.size)
        assertEquals(hub, PlexDetailsParser.withMore(hub, emptyList()))
    }

    @Test
    fun ratingAttributesFallback() {
        val d = PlexDetailsParser.parseDetails(xml(
            "<MediaContainer><Video ratingKey=\"1\" type=\"movie\" title=\"T\" rating=\"8.7\" ratingImage=\"rottentomatoes://image.rating.ripe\"" +
                " audienceRating=\"9.1\" audienceRatingImage=\"rottentomatoes://image.rating.upright\"/></MediaContainer>"
        ))!!
        assertEquals(listOf("critic", "audience"), d.ratings.map { it.type })
    }

    @Test
    fun audienceImageWithoutValueIsDropped() {
        // As One Piece: an audience image but no audienceRating; `rating` is the only value.
        val d = PlexDetailsParser.parseDetails(xml(
            "<MediaContainer><Directory ratingKey=\"1\" type=\"show\" title=\"T\" rating=\"8.7\" audienceRatingImage=\"themoviedb://image.rating\"/></MediaContainer>"
        ))!!
        assertEquals(1, d.ratings.size)
        assertNull(d.ratings.single().image)
    }

    @Test
    fun duplicateRatingSourcesCollapse() {
        val d = PlexDetailsParser.parseDetails(xml(
            "<MediaContainer><Video ratingKey=\"1\" type=\"movie\" title=\"T\">" +
                "<Rating image=\"rottentomatoes://image.rating.ripe\" value=\"8.0\" type=\"critic\"/>" +
                "<Rating image=\"rottentomatoes://image.rating.ripe\" value=\"8.1\" type=\"critic\"/>" +
                "<Rating image=\"rottentomatoes://image.rating.upright\" value=\"9.0\" type=\"audience\"/>" +
                "<Rating image=\"imdb://image.rating\" type=\"audience\"/>" +
                "</Video></MediaContainer>"
        ))!!
        assertEquals(2, d.ratings.size)
        assertEquals(8.0, d.ratings.first().value, 0.001)
    }

    @Test
    fun missingAttributesAreNull() {
        val d = PlexDetailsParser.parseDetails(xml("<MediaContainer><Video ratingKey=\"9\" type=\"movie\"/></MediaContainer>"))!!
        assertEquals("(untitled)", d.title)
        assertNull(d.tagline)
        assertNull(d.audioCodec)
        assertTrue(d.ratings.isEmpty())
        assertTrue(d.roles.isEmpty())
        assertNull(PlexDetailsParser.parseDetails(xml("<MediaContainer size=\"0\"/>")))
    }
}
