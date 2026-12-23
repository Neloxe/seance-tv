package tv.seance.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlin.test.*

class LibraryTest {
    private fun first(name: String) = cleanName(name).first().let { it.title to it.year }

    @Test fun `nettoie les noms`() {
        val cases = listOf(
            Triple("FR | Dune.Part.Two (2024) 4K MULTI", "Dune Part Two", 2024),
            Triple("|FR| LE COMTE DE MONTE-CRISTO (2024)", "LE COMTE DE MONTE-CRISTO", 2024),
            Triple("[VOSTFR] Anora (2024) [1080p]", "Anora", 2024),
            Triple("4K-FR - Oppenheimer (2023)", "Oppenheimer", 2023),
            Triple("Le.Fabuleux.Destin.2001.TRUEFRENCH.1080p.BluRay.x264", "Le Fabuleux Destin", 2001),
            Triple("Comme.des.betes.2.2019.MULTi.1080p.WEB.x264", "Comme des betes 2", 2019),
            Triple("La.Belle.Saison.2015.MULTi.1080p", "La Belle Saison", 2015),
            Triple("Gladiator II - 2024", "Gladiator II", 2024),
            Triple("1917 (2019)", "1917", 2019),
            Triple("1917", "1917", null),
            Triple("Blade Runner 2049", "Blade Runner 2049", null),
            Triple("The French Dispatch (2021)", "The French Dispatch", 2021),
            Triple("Alien ᴴᴰ", "Alien", null),
            Triple("FR - Breaking Bad S01 E02", "Breaking Bad", null),
            Triple("S.W.A.T. (2017)", "S.W.A.T.", 2017)
        )
        for ((raw, title, year) in cases) assertEquals(title to year, first(raw), raw)
        assertContains(cleanName("Wonder Woman 1984"), NameQuery("Wonder Woman 1984", null))
        assertContains(cleanName("IT: Welcome to Derry"), NameQuery("IT: Welcome to Derry", null))
        assertEquals(listOf("Avion ! Ça recommence", "Avion !", "Ça recommence"), cleanName("Avion ! (Ça recommence)").map { it.title })
        assertEquals("Dark (2017)", seriesName("Dark (2017) S01 E02"))
        assertEquals("Lupin", seriesName("Lupin - 1x03 - Titre"))
        assertEquals(1 to 3, episodeOf("Lupin - 1x03 - Titre"))
    }

    private fun film(id: Int, title: String, year: Int, votes: Int = 500) = Candidate(id, listOf(title), year, votes)

    @Test fun `choisit la bonne fiche`() {
        assertEquals(1.0, similarity("AMELIE & CIE", "Amélie et Cie"))
        assertEquals(1.0, similarity("Rocky 2", "Rocky II"))
        assertEquals(MatchStatus.MATCHED, judge(NameQuery("Conjuring", 2013), listOf(film(1, "The Conjuring", 2013)))?.status)
        assertEquals(2, judge(NameQuery("Belle", 2021), listOf(film(1, "La Belle", 2021), film(2, "Belle", 2021)))?.id)
        assertNotEquals(MatchStatus.MATCHED, judge(NameQuery("Rocky III", null), listOf(film(1, "Rocky II", 1979)))?.status)
        assertEquals(2, judge(NameQuery("Dune", 1984), listOf(film(1, "Dune", 2021, 12000), film(2, "Dune", 1984)))?.id)
        assertEquals(MatchStatus.REVIEW, judge(NameQuery("Dune", null), listOf(film(1, "Dune", 2021, 900), film(2, "Dune", 1984)))?.status)
        assertNull(judge(NameQuery("Compilation de Noël", 2024), listOf(film(1, "Le Pianiste", 2024))))
    }

    @Test fun `ne laisse pas la recherche anglaise trancher entre homonymes`() = runBlocking {
        fun raw(id: Int, votes: Int, date: String) = """{"id":$id,"title":"La Belle et le Clochard","vote_count":$votes,"release_date":"$date"}"""
        val fetch: FetchJson = { _, params ->
            val results = if (params["language"] == "fr-FR") raw(1, 5000, "1955-06-22") + "," + raw(2, 3000, "2019-11-12") else raw(3, 0, "")
            json.parseToJsonElement("""{"results":[$results]}""") as JsonObject
        }
        val result = matchWork(fetch, Work(1, MediaType.MOVIE, "La Belle et le Clochard", null, null))
        assertEquals(MatchStatus.REVIEW, result.status)
        assertEquals(1, result.title?.title?.id)
    }

    @Test fun `lit les listes M3U`() {
        assertEquals("Moi, moche et méchant (2010)", parseExtinf("#EXTINF:-1 tvg-id=\"\" group-title=\"Films, FR\",Moi, moche et méchant (2010)"))
        assertEquals("Simple", parseExtinf("#EXTINF:0,Simple"))
        assertEquals("Repli", parseExtinf("#EXTINF:-1 tvg-name=\"Repli\","))
        assertEquals(MediaType.MOVIE, classify("Dune", "http://h/movie/u/p/1.mkv"))
        assertEquals(MediaType.TV, classify("Dark S01E01", "http://h/x/2.mp4?t=1"))
        assertNull(classify("TF1", "http://h/u/p/3"))
        assertNull(classify("TF1", "http://h/live/3.ts"))
        val list = "\uFEFF#EXTM3U\n#EXTINF:-1,Dark S01E01\nhttp://h/series/1.mkv\n#EXTINF:-1,Dark S01E02\n#EXTGRP:x\nhttp://h/series/2.mkv\n#EXTINF:-1,TF1\nhttp://h/1"
        assertEquals(listOf("Dark"), parseM3u(list.lineSequence()).map { it.name })
        assertEquals(Failure.SOURCE_INVALID, assertFailsWith<SeanceError> { parseM3u(sequenceOf("<html>")) }.failure)
    }

    private fun item(ref: String, name: String, type: MediaType = MediaType.MOVIE) = ImportedItem(type, ref, name)
    private fun record(id: Int, title: String = "Dune", genres: List<Int> = listOf(878), popularity: Double = 1.0, rating: Double? = 8.0, votes: Int = 100, date: String = "2021-09-15") =
        TitleRecord(Title(id, MediaType.MOVIE, title, date = date, rating = rating), title, votes, popularity, genres, null, true)
    private fun Store.match(work: Long, title: TitleRecord?, status: MatchStatus = MatchStatus.MATCHED, manual: Boolean = false) =
        saveMatches(listOf(work to MatchResult(status, 1.0, title)), manual)

    @Test fun `garde les résultats au réimport et regroupe les versions`() {
        val store = Store(":memory:")
        store.saveImport(null, "a", byteArrayOf(1), listOf(item("1", "Dune VF"), item("2", "Dune 4K"), item("3", "Autre")))
        for (work in store.pending(10).take(2)) store.match(work.id, record(7))
        assertEquals(1, store.browse(Browse()).total)
        assertEquals(2, store.versions(MediaType.MOVIE, 7).size)
        assertEquals(setOf("movie-7"), store.ownedAmong(listOf("movie-7", "tv-7", "movie-8")))
        store.saveImport(1, "", byteArrayOf(1), listOf(item("9", "Dune VF")))
        assertEquals(mapOf(MatchStatus.MATCHED to 1, MatchStatus.PENDING to 0), store.counts())
        for ((search, total) in listOf("DUNE" to 1, "vf" to 1, "rocky" to 0)) assertEquals(total, store.browse(Browse(search = search)).total)
        store.removeSource(1)
        assertEquals(0, store.browse(Browse()).total)
    }

    @Test fun `identifie films et séries en alternance`() {
        val store = Store(":memory:")
        store.saveImport(null, "a", byteArrayOf(1), (1..5).map { item("f$it", "Film $it") } + (1..2).map { item("s$it", "Série $it", MediaType.TV) })
        assertEquals(listOf(MediaType.MOVIE, MediaType.TV, MediaType.MOVIE, MediaType.TV), store.pending(4).map { it.type })
        assertEquals(7, store.pending(50).size)
    }

    @Test fun `ne montre que les titres possédés, filtrés et triés`() {
        val store = Store(":memory:")
        store.saveImport(null, "a", byteArrayOf(1), listOf("a", "b", "c", "d").map { item(it, it) })
        val works = store.pending(10).associate { it.name to it.id }
        store.match(works["a"]!!, record(1, "Le Zèbre", listOf(27), 5.0, 9.5, 25, "2020-01-01"))
        store.match(works["b"]!!, record(2, "Alien", listOf(27, 878), 9.0, 8.2, 15000, "1979-09-12"))
        store.match(works["c"]!!, record(3, "Futur", listOf(878), 1.0, null, 0, "2999-01-01"))
        store.match(works["d"]!!, record(4, "Douteux", listOf(27)), MatchStatus.REVIEW)
        fun ids(q: Browse) = store.browse(q).items.map { it.id }
        assertEquals(listOf(2, 1, 3), ids(Browse()))
        assertEquals(listOf(2, 1), ids(Browse(genre = 27)))
        assertEquals(listOf(1, 2, 3), ids(Browse(sort = Sort.DATE)))
        assertEquals(listOf(2, 1, 3), ids(Browse(sort = Sort.RATING)))
        assertEquals(emptyList(), ids(Browse(MediaType.TV)))
        assertEquals(listOf(1, 3), store.alike(MediaType.MOVIE, 2, 5).map { it.id })
        assertEquals(setOf("movie-2"), store.ownedAmong(listOf("movie-2", "movie-4")))
        // Confirmée à la main, la fiche rejoint les pages ; corrigée, l'ancienne les quitte.
        store.match(works["d"]!!, record(4, "Douteux", listOf(27)), manual = true)
        assertTrue(4 in ids(Browse()))
        store.match(works["d"]!!, null, MatchStatus.NONE, manual = true)
        assertFalse(4 in ids(Browse()))
    }

    @Test fun `ne remplace jamais une correction manuelle`() {
        val store = Store(":memory:")
        store.saveImport(null, "a", byteArrayOf(1), listOf(item("1", "Dune")))
        val work = store.pending(1).single()
        store.match(work.id, record(7), manual = true)
        store.match(work.id, null, MatchStatus.NONE)
        assertEquals(1, store.counts()[MatchStatus.MATCHED])
        store.removeSource(1)
        assertEquals(0, store.counts()[MatchStatus.MATCHED])
        store.saveImport(null, "a", byteArrayOf(1), listOf(item("1", "Dune")))
        assertEquals(1, store.counts()[MatchStatus.MATCHED])
        assertEquals(1, store.browse(Browse()).total)
    }

    @Test fun `suit la lecture d'une série`() {
        val store = Store(":memory:")
        store.saveImport(null, "a", byteArrayOf(1), listOf(item("1", "Dark", MediaType.TV)))
        val show = TitleRecord(Title(5, MediaType.TV, "Dark"), complete = true)
        store.match(store.pending(1).single().id, show)
        store.saveEpisodes(5, (1..3).map { EpisodeStream(1, it, "", null) })
        val version = store.versions(MediaType.TV, 5).single().key
        store.saveProgress(PlayTarget(MediaType.TV, 5, 1, 1), version, 10.0, 3000.0)
        assertEquals(emptyList(), store.resumeList())
        store.saveProgress(PlayTarget(MediaType.TV, 5, 1, 1), version, 1500.0, 3000.0)
        assertEquals(1, store.resumeList().single().episode)
        store.saveProgress(PlayTarget(MediaType.TV, 5, 1, 1), version, 2990.0, 3000.0)
        assertEquals(2, store.resumeList().single().episode)
        assertEquals(version to false, store.lastVersion(MediaType.TV, 5))
        Thread.sleep(5)
        store.saveEpisodes(5, listOf(EpisodeStream(1, 4, "", null)))
        assertEquals(4, store.fresh().single().episode)
        store.hideFromResume(MediaType.TV, 5)
        assertEquals(emptyList(), store.resumeList())
    }

    @Test fun `préfère la version française, puis la qualité adaptée à la télé`() {
        val versions = listOf("Dune VOSTFR", "Dune MULTI 4K", "Dune FR").mapIndexed { i, name -> Version("1/$i", i.toLong(), name, "a") }
        fun first(audio: AudioChoice, original: String? = "en", uhd: Boolean = false) = rankVersions(versions, wishFor(audio, original), uhd = uhd).first().version.let { key -> versions.first { it.key == key }.name }
        assertEquals("Dune FR", first(AudioChoice.FR))
        assertEquals("Dune MULTI 4K", first(AudioChoice.FR, uhd = true))
        assertEquals(listOf("Dune VOSTFR", "Dune VOSTFR", "Dune FR"), listOf("en", null, "fr").map { first(AudioChoice.ORIGINAL, it) })
        assertEquals("Dune MULTI 4K", first(AudioChoice.DE))
    }
}
