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

    @Test fun `réunit les films au cinéma et les dernières sorties, sans les refusés`() = runBlocking {
        val dates = mapOf(1 to "2026-01-01", 2 to "2026-04-01", 4 to "2026-05-01", 5 to "2026-03-01", 6 to "2025-12-01", 7 to "2025-11-01", 9 to "2025-10-01", 10 to "2027-01-01")
        val catalog = object : Down() { override suspend fun nowPlaying() = listOf(record(3), film(2, "2026-04-01").let { TitleRecord(it, it.title, 5000, 1.0, listOf(28)) }) }
        val shelf = shelf((1..12).map { film(it, dates[it] ?: "2001-01-01") })
        shelf.read { setOpinion(MediaType.MOVIE, 5, Opinion(taste = Taste.DISLIKE)) }
        // La reprise en salle reste, même ancienne ; ni sortie à venir, ni vieux film, ni titre refusé.
        val expected = listOf(2, 3, 4, 1, 6, 7, 9)
        assertEquals(expected, composeType(MediaType.MOVIE, catalog, shelf, now).rows.first().items.map { it.id })
        assertEquals(expected, composeHome(catalog, shelf, now).rows.first { it.id == "recent" }.items.map { it.id })
        assertTrue(composeType(MediaType.TV, catalog, shelf, now).rows.none { it.id == "recent" })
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
        val cards = listOf("Les Évadés", "Évadés du bagne", "Autre").mapIndexed { i, name -> UniverseCard("u$i", name, UniverseKind.SAGA, 3, null, listOf(i), null, null, 0) }
        assertEquals(listOf("Évadés du bagne", "Les Évadés"), findUniverses(cards, "evades").map { it.name })
        assertEquals(listOf("Évadés du bagne"), findUniverses(cards, "bagne évadés").map { it.name })
    }

    @Test fun `présente seul une saga sans récit écrit`() {
        fun name(saga: String, title: String) = chapterName(title, saga)
        assertEquals("Bienvenue dans la jungle" to null, name("Jumanji", "Jumanji : Bienvenue dans la jungle"))
        assertEquals("Next level" to 3, name("Jumanji", "Jumanji 3: next level"))
        assertEquals("2e partie" to null, name("Le Parrain", "Le Parrain, 2e partie"))
        assertEquals("Gladiator II" to 2, name("Gladiator", "Gladiator II"))
        assertEquals("Aladdin et le Roi des voleurs" to null, name("Aladdin", "Aladdin et le Roi des voleurs"))
        assertEquals("À l’aube" to null, name("Évadés", "Les Evadés - À l’aube"))
        fun film(id: Int, date: String?, title: String = "Film $id") = Title(id, MediaType.MOVIE, title, "", null, null, date, null)
        val short = layoutFrom("Saga", listOf(film(3, "2030-01-01"), film(1, "1999-01-01"), film(2, "2005-01-01"))) as UniverseLayout.Chapters
        assertEquals("La saga en trois films", short.heading)
        assertEquals(listOf(1 to "1", 2 to "2", 3 to "3"), short.chapters.map { it.title.id to it.mark })
        val ocean = layoutFrom("Ocean", listOf(film(1, "2001-01-01", "Ocean 11"), film(2, "2004-01-01", "Ocean 12"))) as UniverseLayout.Chapters
        assertEquals(listOf("2001", "2004"), ocean.chapters.map { it.mark })
        val long = layoutFrom("Saga", (0..8).map { film(it, "${1975 + it * 2}-01-01") } + film(50, null)) as UniverseLayout.Eras
        assertEquals(listOf("Années 1970" to 3, "Années 1980" to 5, "Années 1990" to 1, "Sans date" to 1), long.eras.map { it.name to it.items.size })
    }

    @Test fun `tire la teinte d'une image`() {
        fun image(vararg parts: Pair<Int, Int>) = parts.flatMap { (n, color) -> List(n) { color } }.toIntArray()
        val blue = lookOf(image(90 to 0x5A5A5A, 10 to 0x1428C8))!!.color
        assertEquals(true, blue.takeLast(2).toInt(16) > 70 && blue.substring(1, 3).toInt(16) < 40)
        assertEquals(null, lookOf(image(100 to 0x505254)))
        val red = lookOf(image(50 to 0xFA000A, 50 to 0xFA0A00))!!.color
        assertEquals(true, red.substring(1, 3).toInt(16) > 70 && red.takeLast(2).toInt(16) < 40)
    }

    @Test fun `un univers montre ce qui lui manque`() = runBlocking {
        val franchise = FRANCHISES.first { f -> f.titles.orEmpty().count { it.startsWith("movie-") } >= 3 }
        val ids = franchise.titles.orEmpty().filter { it.startsWith("movie-") }.map { it.substringAfter('-').toInt() }.distinct()
        val catalog = object : Down() {
            override suspend fun details(type: MediaType, id: Int) = Details(Title(id, type, "Film $id", date = "2015-01-01"), null, emptyList(), null, null, null, null, "", null, null, emptyList(), emptyList(), emptyList(), null)
        }
        val shelf = shelf(ids.take(2).map { film(it) })
        val card = shelf.read { universes() }.first { it.name == franchise.name }
        val universe = composeUniverse(card.key, catalog, shelf)
        assertEquals(ids.take(2).toSet(), universe.items.map { it.id }.toSet())
        assertTrue(ids[2] in universe.missing.map { it.id })
        assertEquals(emptyList(), universe.missing.filter { it.id in ids.take(2) })
    }
}
