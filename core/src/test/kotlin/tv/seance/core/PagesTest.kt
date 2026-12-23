package tv.seance.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PagesTest {
    private val now = LocalDate.of(2026, 5, 12)

    /** TMDB en panne partout, sauf ce que le test remplace. */
    private open class Down : Catalog {
        private fun down(): Nothing = throw SeanceError(Failure.NETWORK)
        override suspend fun check() = down()
        override suspend fun details(type: MediaType, id: Int): Details = down()
        override suspend fun trending(): List<TitleRecord> = down()
        override suspend fun nowPlaying(): List<TitleRecord> = down()
        override suspend fun discover(filters: Params, pages: Int): List<TitleRecord> = down()
        override suspend fun collection(id: Int): List<TitleRecord> = down()
        override suspend fun runtime(id: Int): Int? = down()
        override suspend fun season(id: Int, season: Int): Map<Int, EpisodeRecord> = down()
        override suspend fun keyword(name: String): Int? = down()
        override suspend fun leads(type: MediaType, id: Int, role: Role): List<Lead> = down()
        override suspend fun filmography(personId: Int, role: Role): Pair<List<TitleRecord>, Int> = down()
    }

    private fun film(id: Int, date: String = "2010-01-01") = Title(id, MediaType.MOVIE, "Film $id", "Résumé", backdrop = "/$id.jpg", date = date, rating = 7.5)

    private fun record(id: Int) = film(id).let { TitleRecord(it, it.title, 5000, 1.0, listOf(28)) }

    private fun shelf(films: List<Title>): Shelf {
        val store = Store(":memory:")
        store.saveImport(null, "a", byteArrayOf(1), films.map { ImportedItem(MediaType.MOVIE, "${it.id}", "Nom ${it.id}") })
        val works = store.pending(1000).associate { it.name to it.id }
        store.saveMatches(films.map { works.getValue("Nom ${it.id}") to MatchResult(MatchStatus.MATCHED, 1.0, TitleRecord(it, it.title, 5000, 1000.0 - it.id, listOf(if (it.id % 2 == 0) 28 else 35), null, true)) }, false)
        return Shelf(store, Dispatchers.Unconfined)
    }

    private val Page.keys get() = (headlines.map { it.title } + rows.flatMap { it.items }).map { it.key }.toSet()

    @Test fun `l'accueil tient sans TMDB`() = runBlocking {
        val page = composeHome(Down(), shelf((1..60).map { film(it) }), now)
        assertTrue(page.rows.isNotEmpty())
        assertTrue(page.headlines.isNotEmpty())
    }

    @Test fun `rien d'absent de la bibliothèque sur l'accueil`() = runBlocking {
        val catalog = object : Down() {
            override suspend fun trending() = (50..80).map { record(it) }
            override suspend fun discover(filters: Params, pages: Int) = (40..90).map { record(it) }
        }
        val shelf = shelf((1..60).map { film(it) })
        val page = composeHome(catalog, shelf, now)
        assertTrue("movie-50" in page.keys)
        assertEquals(emptyList(), page.keys.filter { it.substringAfter('-').toInt() > 60 })
        val more = composeMore(0, page.rows.map { it.id }.toSet(), page.rows.flatMap { r -> r.items.map { it.key } }.toSet(), catalog, shelf, now)
        assertEquals(emptyList(), more.rows.flatMap { it.items }.filter { it.id > 60 })
        // Aucune rangée ne revient sous un autre passage.
        assertEquals(emptySet(), more.rows.map { it.id }.toSet() intersect page.rows.map { it.id }.toSet())
    }

    @Test fun `la bibliothèque vide n'interroge rien`() = runBlocking {
        assertEquals(Page(), composeHome(Down(), shelf(emptyList()), now))
    }

    @Test fun `un titre refusé quitte l'accueil`() = runBlocking {
        val shelf = shelf((1..60).map { film(it) })
        val refused = composeHome(Down(), shelf, now).rows.first { it.items.isNotEmpty() }.items.first()
        shelf.read { setOpinion(refused.type, refused.id, Opinion(taste = Taste.DISLIKE)) }
        assertTrue(refused.key !in composeHome(Down(), shelf, now).keys)
    }

    @Test fun `un titre n'apparaît que dans une rangée`() {
        val rows = withoutRepeats(listOf(Row("a", "A", (1..8).map { film(it) }), Row("b", "B", (5..20).map { film(it) })), setOf("movie-1"))
        val keys = rows.flatMap { it.items }.map { it.key }
        assertEquals(keys.size, keys.toSet().size)
        assertTrue("movie-1" !in keys)
    }

    @Test fun `classe les sagas par notoriété, et trouve un univers par son nom`() {
        fun films(saga: Int, count: Int) = (1..count).map { Member("movie-${saga * 100 + it}", saga, "Saga $saga", 1.0, null) }
        val known = mapOf(1 to Saga(5.0, 3), 2 to Saga(50.0, 3), 3 to Saga(48.0, 12), 4 to Saga(48.0, 4))
        assertEquals(listOf(2, 4, 3, 1), buildUniverses((1..4).flatMap { films(it, 3) }, emptyList(), known).map { it.collections.single() })
        val cards = listOf("Les Évadés", "Évadés du bagne", "Autre").mapIndexed { i, name -> UniverseCard("u$i", name, UniverseKind.SAGA, 3, null, listOf(i), null, 0) }
        assertEquals(listOf("Évadés du bagne", "Les Évadés"), findUniverses(cards, "evades").map { it.name })
        assertEquals(listOf("Évadés du bagne"), findUniverses(cards, "bagne évadés").map { it.name })
    }

    @Test fun `un univers montre ce qui lui manque`() = runBlocking {
        val franchise = FRANCHISES.first { f -> f.titles.orEmpty().count { it.startsWith("movie-") } >= 3 }
        val ids = franchise.titles.orEmpty().filter { it.startsWith("movie-") }.map { it.substringAfter('-').toInt() }.distinct()
        val catalog = object : Down() {
            override suspend fun details(type: MediaType, id: Int) = Details(Title(id, type, "Film $id", date = "2015-01-01"), null, emptyList(), null, null, null, "", null, null, emptyList(), emptyList(), emptyList(), null)
        }
        val shelf = shelf(ids.take(2).map { film(it) })
        val card = shelf.read { universes() }.first { it.name == franchise.name }
        val universe = composeUniverse(card.key, catalog, shelf)
        assertEquals(ids.take(2).toSet(), universe.items.map { it.id }.toSet())
        assertTrue(ids[2] in universe.missing.map { it.id })
        assertEquals(emptyList(), universe.missing.filter { it.id in ids.take(2) })
    }
}
