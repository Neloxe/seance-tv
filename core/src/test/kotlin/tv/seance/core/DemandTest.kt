package tv.seance.core

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.net.InetSocketAddress
import java.util.Collections
import kotlin.test.*

private fun obj(text: String) = json.parseToJsonElement(text) as JsonObject

/** Languages, reconnaissance et pages remplies à la demande : mêmes exigences que Séance pour Mac. */
class DemandTest {
    private fun record(id: Int, title: String, year: Int, votes: Int = 9000, original: String = title) =
        TitleRecord(Title(id, MediaType.MOVIE, title, poster = "/p", date = "$year-01-01", rating = 7.0), original, votes, votes.toDouble(), listOf(18))
    private fun item(ref: String, name: String, provider: Int? = null, type: MediaType = MediaType.MOVIE, language: String? = null) = ImportedItem(type, ref, name, providerId = provider, language = language)
    private fun Store.import(id: Long?, vararg items: ImportedItem) {
        saveImport(id, "s", byteArrayOf(1), items.toList())
        saveClues(withoutClue(MatchStatus.PENDING, 9999).map { it.id to clueOf(it.name, it.year) })
    }
    private fun store(vararg items: ImportedItem) = Store(":memory:").apply { import(null, *items) }

    @Test fun `comprend la langue d'un nom et d'une catégorie`() {
        val names = listOf(
            "FR - Game of Thrones" to "fr", "┃FR┃ Game of Thrones" to "fr", "🇫🇷 Game of Thrones" to "fr", "Dune (2021) VFF 1080p" to "fr",
            "Game of Thrones (Français)" to "fr", "Game of Thrones FRANCAIS" to "fr", "Le.Fabuleux.Destin.2001.TRUEFRENCH.1080p" to "fr",
            "Dune (2021) 4K MULTI" to "multi", "FR| Dune [MULTI-SUB]" to "fr", "[VOSTFR] Anora (2024)" to "vost", "Dune (2021) (VOSTFR)" to "vost",
            "EN - Dune" to "en", "|DE| Dark" to "de", "Dark S01 E02 VF" to "fr", "Dark S01E02 - Le passé" to null,
            "The French Dispatch (2021)" to null, "French Connection" to null, "Un Français" to null, "English Vinglish" to null, "Emily in Paris" to null,
            "Dark" to null, "IT: Welcome to Derry" to "it"
        )
        for ((name, language) in names) assertEquals(language, languageOfName(name), name)
        val categories = listOf(
            "FR | SÉRIES HBO" to "fr", "SÉRIES FRANÇAISES" to "fr", "VOD - France" to "fr", "Films VOSTFR" to "vost", "MULTI SUBS" to null, "|EN| ACTION" to "en",
            "US SERIES" to "en", "Arabic Movies" to "ar", "SERIES | DE" to "de", "SERIES DE NOEL" to null, "SÉRIES EN COURS" to null, "FILMS EN 4K" to null, "Netflix" to null, "ACTION / DRAME" to null
        )
        for ((name, language) in categories) repeat(2) { assertEquals(language, languageIn(name), name) }
        for (name in listOf(
            "┃FR┃ Game of Thrones", "FR ▎ Game of Thrones", "FR• Game of Thrones", "★ FR ★ Game of Thrones", "🇫🇷 Game of Thrones", "FR-Game of Thrones", "FRENCH - Game of Thrones",
            "FRANCE - Game of Thrones", "SRS - FR - Game of Thrones", "Game of Thrones Intégrale", "Game of Thrones FRANCAIS", "Game of Thrones - VF"
        )) assertEquals("Game of Thrones", cleanName(name).first().title, name)
        for (name in listOf("Un Français", "X-Men", "WALL·E", "Spider-Man", "The French Dispatch", "En-dehors")) assertEquals(name, cleanName(name).first().title)
    }

    @Test fun `nomme proprement les pistes`() {
        fun names(vararg t: RawTrack) = nameTracks(t.toList()).map { listOf(it.name, it.detail).filter(String::isNotEmpty).joinToString(", ") }
        assertEquals(
            listOf("Français (VFF), 5.1", "Français (VFQ), 5.1", "Anglais, 7.1", "Anglais, commentaires, stéréo", "Français, audiodescription, stéréo"),
            names(RawTrack("fre", "VFF.DDP5.1.Atmos-GRP", 6), RawTrack("fr-CA", null, 6), RawTrack("eng", "www.exemple.fr", 8), RawTrack("en", "Director's Commentary", 2), RawTrack("fr", "AD", 2))
        )
        assertEquals(listOf("Français, forcés", "Français", "Anglais, malentendants", "Piste 4"), names(RawTrack("fra", "Forced"), RawTrack("fr", "Full"), RawTrack("eng", "English [SDH]"), RawTrack("und", "x264 rip")))
        assertEquals(listOf("Français, 5.1, DTS", "Français, 5.1, AAC"), names(RawTrack("fr", null, 6, "DTS"), RawTrack("fr", null, 6, "AAC")))
        assertEquals(listOf("Français, piste 1", "Français, piste 2", "Piste 3"), names(RawTrack("fr"), RawTrack(null, "FRENCH"), RawTrack(null)))
        assertEquals(listOf("Coréen", "Portugais", "Tchèque"), names(RawTrack("ko"), RawTrack("pt-BR"), RawTrack("cze")))
    }

    @Test fun `reconnaît ses titres par identifiant, sinon par nom et année`() {
        val store = store(item("1", "FR - Dune (2021)", 7), item("2", "Dune (1984) VF"), item("3", "The Intouchables (2011)"), item("4", "Dune.2021.4K"))
        assertEquals(setOf("movie-7", "movie-8", "movie-9"), store.recognize(listOf(record(7, "Dune", 2021), record(8, "Dune", 1984), record(9, "Intouchables", 2011), record(10, "Alien", 1979))))
        assertEquals(2, store.versions(MediaType.MOVIE, 7).size)
        // Sans année, ou pour un titre peu connu, TMDB tranchera.
        val vague = store(item("1", "Alien"), item("2", "Rocky (1976)"))
        assertEquals(emptySet(), vague.recognize(listOf(record(1, "Alien", 1979), record(2, "Rocky", 1976, 12))))
        assertEquals(setOf("Alien", "Rocky (1976)"), vague.works(vague.doubts).map { it.name }.toSet())
    }

    @Test fun `écarte un identifiant qui désigne un autre film`() {
        val store = store(item("1", "Rien à voir", 7), item("2", "Dune", 7))
        assertEquals(setOf("movie-7"), store.ownedAmong(listOf("movie-7")))
        assertEquals(setOf("movie-7"), store.recognize(listOf(record(7, "Dune", 2021))))
        assertEquals(listOf("Dune"), store.versions(MediaType.MOVIE, 7).map { it.name })
        store.link()
        assertEquals(listOf("Rien à voir"), store.doubted(9).map { it.name })
    }

    @Test fun `ne fusionne pas deux films de même nom, sauf correction faite à la main`() {
        val items = arrayOf(item("1", "Dune", 841), item("2", "Dune", 438631), item("3", "Dune"))
        val store = store(*items)
        assertEquals(2, store.ownedAmong(listOf("movie-841", "movie-438631")).size)
        assertEquals(listOf<Int?>(null), store.pending(9).map { it.providerId })
        store.import(1, *items)
        assertEquals(3, store.counts()[MatchStatus.PENDING])
        val other = store(items[0])
        other.saveMatches(listOf(1L to MatchResult(MatchStatus.MATCHED, 1.0, record(9, "Dune", 2000))), true)
        other.import(1, *items)
        assertEquals(1, other.counts()[MatchStatus.MATCHED])
        assertEquals(0, other.counts()[MatchStatus.PENDING])
    }

    @Test fun `relit les listes en entier après un gros changement, sinon d'un coup d'œil`() {
        val many = (0 until 100).map { item("$it", "Film ${it}x", it + 1) }.toTypedArray()
        val store = store(*many)
        val state = FeedState(4, 60, 0, false, 5)
        store.saveFeed("movie//POPULARITY", state)
        store.import(1, *many, item("n", "Nouveau", 500))
        assertEquals(state.copy(at = 0), store.feed("movie//POPULARITY"))
        store.removeSource(1)
        assertEquals(0, store.feed("movie//POPULARITY").page)
    }

    @Test fun `compte une seule fois un film présent partout`() {
        val store = store(item("1", "Dune", 7), item("2", "FR - Dune 4K", 7), item("s", "Dark", type = MediaType.TV))
        store.import(null, item("9", "Dune VF", 7), item("8", "Alien"))
        assertEquals(TitleCount(2, 1), store.size())
        assertEquals(TitleCount(1, 1), store.size(listOf(1)))
    }

    private val thrones = """{"id":1399,"name":"Game of Thrones","original_name":"Game of Thrones","first_air_date":"2011-04-17","vote_count":24000}"""
    private val elsewhere = """{"id":5,"name":"Autre chose","original_name":"Something","first_air_date":"2001-01-01","vote_count":10}"""
    private val series: FetchJson = { path, params ->
        obj(when {
            path.startsWith("/search/") -> when (params["query"].toString().lowercase()) {
                "game of thrones", "le trône de fer" -> """{"results":[$thrones]}"""
                "autre chose" -> """{"results":[$elsewhere]}"""
                else -> """{"results":[]}"""
            }
            path == "/tv/1399" -> if ("append_to_response" in params) thrones.dropLast(1) + ""","alternative_titles":{"results":[{"title":"Le Trône de fer"}]},"translations":{"translations":[]}}""" else thrones
            path == "/tv/5" -> elsewhere
            else -> throw SeanceError(Failure.NOT_FOUND)
        })
    }

    @Test fun `identifie une série sous tous ses noms`() = runBlocking {
        suspend fun match(name: String, provider: Int? = null) = matchWork(series, Work(1, MediaType.TV, name, null, provider))
        for (name in listOf("Le Trône de fer", "FR - Le Trône de Fer (2011)", "Game of Thrones : Le Trône de Fer", "Game of Thrones (Le Trône de fer)"))
            match(name).let { assertEquals(MatchStatus.MATCHED to 1399, it.status to it.title?.title?.id, name) }
        assertEquals(1.0, match("Le Trône de fer", 1399).score)
        assertEquals(MatchStatus.MATCHED, match("GoT saga complète", 1399).status)
        assertEquals(MatchStatus.REVIEW, match("GoT saga complète (1998)", 1399).status)
        assertEquals(5, match("Autre chose", 1399).title?.title?.id)
        assertNotEquals(MatchStatus.MATCHED, match("Game of Thrones : Les coulisses du tournage").status)
    }

    private fun serve(answer: (Map<String, String>) -> String): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val query = exchange.requestURI.query.orEmpty().split('&').filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
            val bytes = answer(query).toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }

    @Test fun `lit une source qui refuse les lecteurs vidéo ou ajoute une marque d'encodage`() = runBlocking {
        for (accepted in listOf("node", "VLC")) {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/") { exchange ->
                    val ok = exchange.requestHeaders.getFirst("User-Agent").startsWith(accepted) && exchange.requestHeaders.getFirst("Accept") != null
                    val query = exchange.requestURI.query.orEmpty()
                    val bytes = "\uFEFF${if ("get_vod_streams" in query) """[{"stream_id":1,"name":"Dune (2021)"}]""" else if ("action" in query) "[]" else """{"user_info":{"auth":1,"status":"Active"}}"""}".toByteArray()
                    exchange.sendResponseHeaders(if (ok) 200 else 403, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
                start()
            }
            val client = SourceClient()
            val input = SourceInput.Xtream("http://127.0.0.1:${server.address.port}", "u", "p")
            assertEquals(listOf("Dune (2021)"), client.import(input) {}.map { it.name })
            assertEquals(AccountState.ACTIVE, client.checkup(input, 5000).account?.state)
            server.stop(0)
        }
        // Une panne passagère se retente ; une panne qui dure dit son code et ce qui était demandé.
        for ((failures, expected) in listOf(1 to null, 99 to "erreur 503 sur les films")) {
            var left = failures
            val asked = Collections.synchronizedList(mutableListOf<String>())
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/") { exchange ->
                    asked += exchange.requestHeaders.getFirst("User-Agent")
                    val list = "get_vod_streams" in exchange.requestURI.query
                    val down = list && asked.last() == "node" && left-- > 0 || list && asked.last() != "node"
                    val bytes = (if (list) """[{"stream_id":1,"name":"Dune (2021)"}]""" else if ("action" in exchange.requestURI.query) "[]" else """{"user_info":{"auth":1}}""").toByteArray()
                    exchange.sendResponseHeaders(if (down) 503 else 200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
                start()
            }
            val outcome = runCatching { SourceClient().import(SourceInput.Xtream("http://127.0.0.1:${server.address.port}", "u", "p")) {} }
            server.stop(0)
            assertEquals("node", asked.first())
            assertEquals(expected, (outcome.exceptionOrNull() as? SeanceError)?.detail)
            if (expected == null) assertEquals(1, outcome.getOrThrow().size)
        }
        // Adresses copiées de travers : la même destination que sur le Mac.
        for (typed in listOf("http://h.tv:80", "h.tv/", "http://h.tv/player_api.php?username=a&password=b", "http://h.tv/get.php?x=1", "http://h.tv/#/login"))
            assertEquals("http://h.tv/movie/u/p/7.mkv", SourceClient().file(SourceInput.Xtream(typed, "u", "p"), "movie", "7", "mkv"))
        assertEquals("http://h.tv:8080/c/movie/u/p/7.mkv", SourceClient().file(SourceInput.Xtream("http://h.tv:8080/c/", "u", "p"), "movie", "7", "mkv"))
        val lost = assertFailsWith<SeanceError> { SourceClient().check(SourceInput.Xtream("http://introuvable.invalid", "u", "p")) }
        assertEquals(Failure.SOURCE_ADDRESS, lost.failure)
    }

    @Test fun `garde le français et l'anglais d'un même nom, d'après les catégories`() = runBlocking {
        fun row(id: Int, category: String) = """{"series_id":$id,"name":"Game of Thrones","category_id":"$category","tmdb":"1399"}"""
        val server = serve { q ->
            when (q["action"]) {
                null -> """{"user_info":{"auth":1}}"""
                "get_series" -> listOf(row(100, "7"), row(200, "9"), row(300, "9"), row(400, "11"), row(500, "404")).toString()
                "get_series_categories" -> """[{"category_id":"7","category_name":"EN | SERIES"},{"category_id":9,"category_name":"FR | SÉRIES"},{"category_id":"11","category_name":"HBO"}]"""
                "get_vod_categories" -> "\"panne\""
                else -> "[]"
            }
        }
        val items = SourceClient().import(SourceInput.Xtream("http://127.0.0.1:${server.address.port}", "u", "p")) {}
        server.stop(0)
        val store = store(*items.toTypedArray())
        assertEquals(0, store.pending(9).size)
        assertEquals(setOf("tv-1399"), store.ownedAmong(listOf("tv-1399")))
        val versions = store.versions(MediaType.TV, 1399)
        assertEquals(listOf("fr" to "FR | SÉRIES", null to null, null to "HBO", "en" to "EN | SERIES"), versions.map { it.language to it.category })
        val order = rankVersions(versions, wishFor(AudioChoice.FR, "en")).map { c -> versions.first { it.key == c.version }.language }
        assertEquals(listOf("fr", null, null, "en"), order)
    }

    @Test fun `ne prend pas une liste coupée pour une liste entière`() = runBlocking {
        fun rows(vararg odd: String) = ((1..2000).map { """{"stream_id":$it,"name":"Film $it"}""" }.toMutableList().apply { addAll(900, odd.toList()) }).joinToString(",", "[", "]")
        suspend fun read(vararg answers: String): Result<Int> {
            var asked = 0
            val server = serve { q ->
                when (q["action"]) {
                    null -> """{"user_info":{"auth":1}}"""
                    "get_vod_streams" -> answers[minOf(asked++, answers.lastIndex)]
                    else -> "false"
                }
            }
            return runCatching { SourceClient().import(SourceInput.Xtream("http://127.0.0.1:${server.address.port}", "u", "p")) {}.size }.also { server.stop(0) }
        }
        val cut = rows().take(20_000)
        assertEquals(2000, read(rows("null", "[]", "3")).getOrThrow())
        assertEquals(2000, read("\uFEFF\n " + rows()).getOrThrow())
        assertEquals(2000, read(cut, rows()).getOrThrow())
        assertEquals(Failure.SOURCE_PARTIAL, (read(cut).exceptionOrNull() as? SeanceError)?.failure)
        assertEquals(Failure.SOURCE_EMPTY, (read("{}").exceptionOrNull() as? SeanceError)?.failure)
    }

    @Test fun `sépare et relit les langues d'une liste M3U`() = runBlocking {
        val list = listOf(
            "#EXTM3U", "#EXTINF:-1 group-title=\"EN SERIES | EN\",Dark S01 E01", "http://h/series/en1.mkv", "#EXTINF:-1 group-title=\"FR | SERIES\",Dark S01 E01", "http://h/series/fr1.mkv",
            "#EXTINF:-1 group-title=\"FR | SERIES\",Dark S01 E02", "http://h/series/fr2.mkv", "#EXTINF:-1,Lupin S01 E01 VOSTFR", "http://h/series/v.mkv", "#EXTINF:-1,Lupin S01 E01 VF", "http://h/series/f.mkv",
            "#EXTINF:-1,Alien", "http://h/movie/a.mkv", "#EXTINF:-1 group-title=\"FR | FILMS\",Alien", "http://h/movie/af.mkv"
        ).joinToString("\n")
        val server = serve { list }
        val client = SourceClient()
        val input = SourceInput.M3u("http://127.0.0.1:${server.address.port}/l.m3u")
        val items = client.import(input) {}
        assertEquals(listOf("Dark" to "en", "Dark" to "fr", "Lupin" to "vost", "Lupin" to "fr", "Alien" to null, "Alien" to "fr"), items.map { it.name to it.language })
        val streams = Streams(client)
        suspend fun urls(ref: String, key: String) = streams.episodes(input, ref, key).map { it.url.substringAfterLast('/') }
        assertEquals(listOf(listOf("en1.mkv"), listOf("fr1.mkv", "fr2.mkv"), listOf("v.mkv"), listOf("f.mkv")), (0..3).map { urls(items[it].ref, "t$it") })
        assertEquals(listOf("a.mkv", "af.mkv"), (4..5).map { streams.movie(input, items[it].ref, "m$it").substringAfterLast('/') })
        // Référence d'avant, sans langue : on lit quand même.
        assertEquals(2, urls("Dark", "vieux").size)
        server.stop(0)
    }

    @Test fun `montre une saga sans avoir lu ses fiches, avec les films absents`() = runBlocking {
        val store = store(item("1", "A", 1), item("2", "B", 2), item("3", "C", 3), item("4", "D", 4))
        var read = 0
        val lines = { read++; sequenceOf("50\tMa saga\t/b.jpg\t3\t1,2,3,4,5\t/logo.png", "51\tAutre\t\t1\t9") }
        store.loadSagas("a", lines)
        store.loadSagas("a", lines)
        assertEquals(1, read)
        val card = store.universes().single()
        assertEquals("https://image.tmdb.org/t/p/w500/logo.png", card.logo?.src)
        assertEquals(Triple("saga-50", 4, "https://image.tmdb.org/t/p/w1280/b.jpg"), Triple(card.key, card.count, card.backdrop))
        store.recognize((1..3).map { record(it, "ABC"[it - 1].toString(), 2000 + it) })
        val catalog = TmdbCatalog { path, _ -> obj(if (path == "/collection/50") """{"parts":[${(1..5).joinToString { """{"id":$it,"title":"${"ABCDE"[it - 1]}","release_date":"200$it-01-01","poster_path":"/p"}""" }}]}""" else """{"results":[]}""") }
        val universe = composeUniverse("saga-50", catalog, Shelf(store, Dispatchers.Unconfined))
        assertEquals(listOf(1, 2, 3), universe.items.map { it.id })
        assertEquals(listOf(4, 5).filter { it == 5 }, universe.missing.map { it.id }.filter { it == 5 })
    }

    @Test fun `lit les sagas livrées avec l'app`() {
        val all = Library::class.java.getResourceAsStream("/sagas.txt")!!.bufferedReader().readLines()
        val store = store(item("1", "La Guerre des étoiles", 11), item("2", "Autre", 1891), item("3", "Encore", 1892))
        store.loadSagas(all[0]) { all.asSequence().drop(1) }
        assertEquals(listOf(11, 1891, 1892).size, store.universes().single { "Star Wars" in it.name }.count)
    }

    // À la demande

    private val asked: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private var down = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @AfterTest fun stop() = scope.cancel()

    private fun raw(id: Int) = """{"id":$id,"title":"Film ${id}x","original_title":"Film ${id}x","release_date":"2001-01-01","vote_count":900,"vote_average":7,"popularity":${10_000 - id},"poster_path":"/p","overview":"","genre_ids":[18]}"""
    private val films: FetchJson = { path, params ->
        asked += path
        if (down) throw SeanceError(Failure.NETWORK)
        val one = Regex("^/movie/(\\d+)$").find(path)?.groupValues?.get(1)
        val query = params["query"]?.toString()
        obj(when {
            path == "/discover/movie" -> (params["page"] as Int).let { p -> """{"total_pages":100,"results":[${(1..20).joinToString { raw((p - 1) * 20 + it) }}]}""" }
            one != null -> raw(one.toInt()).dropLast(1) + ""","alternative_titles":{"titles":[{"title":"Movie ${one}x"}]}}"""
            query != null && Regex("(?i)^film \\d+x").containsMatchIn(query) -> """{"results":[${raw(Regex("\\d+").find(query)!!.value.toInt())}]}"""
            else -> """{"results":[],"total_pages":1}"""
        })
    }
    private fun library(vararg items: ImportedItem) = Library(":memory:", scope, SourceClient(), { byteArrayOf(1) }, { SourceInput.M3u("http://127.0.0.1:1/") }).also { library ->
        runBlocking { library.shelf.read { import(null, *items) } }
        library.use(films, null)
    }
    /** Un film sur deux, jusqu'à 1200 : trop pour être lus en entier. */
    private val half = (0 until 600).map { item("$it", "Film ${2 * it + 1}x (2001)", if (it % 3 > 0) 2 * it + 1 else null) }.toTypedArray()
    private val query = Browse(MediaType.MOVIE, limit = 60)

    @Test fun `ne lit que ce que la page montre, et ne redemande rien ensuite`() = runBlocking {
        val library = library(*half)
        val page = library.shelf.browse(query.copy(whole = true))
        assertEquals((0 until 60).map { 2 * it + 1 }, page.items.map { it.id })
        assertTrue(page.more)
        assertTrue(asked.size < 14, "${asked.size} demandes")
        val before = asked.count { it == "/discover/movie" }
        library.shelf.browse(query.copy(whole = true))
        assertEquals(before, asked.count { it == "/discover/movie" })
        assertEquals(121, library.shelf.browse(query.copy(offset = 60, whole = true)).items.first().id)
        val status = library.status.first { it != null }!!
        assertEquals(TitleCount(600, 0), status.size)
    }

    @Test fun `trouve par la recherche un titre que les pages n'ont pas montré`() = runBlocking {
        val found = library(*half, item("r", "Film 9001x"), item("s", "Film 9003x", 9003)).shelf.browse(Browse(search = "film 900", limit = 60))
        assertEquals(listOf(9001, 9003), found.items.map { it.id }.sorted())
    }

    @Test fun `retrouve les versions sous un autre nom à l'ouverture de la fiche`() = runBlocking {
        val library = library(*half, item("v", "EN - Movie 7x (2001)"), item("w", "EN - Movie 7x (1950)"))
        assertEquals(setOf("EN - Movie 7x (2001)", "Film 7x (2001)"), library.versions(MediaType.MOVIE, 7).map { it.name }.toSet())
    }

    @Test fun `lit en entier une petite bibliothèque`() = runBlocking {
        val library = library(item("1", "Film 9001x"), item("2", "Film 9003x", 9003))
        withTimeout(8000) { library.status.first { it != null && it.activity == null && it.counts[MatchStatus.MATCHED] == 2 && it.counts[MatchStatus.PENDING] == 0 } }
        Unit
    }

    @Test fun `dit quand TMDB ne répond pas, et garde ce qui est déjà là`() = runBlocking {
        down = true
        val library = library(*half)
        assertEquals(Failure.NETWORK, assertFailsWith<SeanceError> { library.shelf.browse(query) }.failure)
        down = false
        library.shelf.browse(query)
        down = true
        assertTrue(library.shelf.browse(query.copy(sort = Sort.RATING)).items.isNotEmpty())
    }

    @Test fun `met à niveau la bibliothèque des versions précédentes`() = listOf(2, 1).forEach { version ->
        val file = File.createTempFile("seance", ".db").apply { delete() }
        BundledSQLiteDriver().open(file.path).use { db ->
            OLD.split(";\n").map { it.trim().removeSuffix(";") }.filter { it.isNotEmpty() }.forEach(db::execSQL)
            if (version == 1) listOf("DROP INDEX works_clue", "ALTER TABLE works DROP COLUMN clue", "PRAGMA user_version = 1").forEach(db::execSQL)
        }
        val store = Store(file.path)
        assertEquals(mapOf(MatchStatus.MATCHED to 1, MatchStatus.PENDING to 2, MatchStatus.NONE to 1), store.counts())
        assertEquals(listOf("1/1" to "fr"), store.versions(MediaType.TV, 1).map { it.key to it.language })
        assertTrue(store.sources().single().outdated)
        store.import(1, item("1", "FR - Dark", type = MediaType.TV, language = "fr"))
        assertFalse(store.sources().single().outdated)
        store.close()
        Store(file.path).run {
            assertEquals(1, counts()[MatchStatus.MATCHED])
            removeSource(1)
            close()
        }
        BundledSQLiteDriver().open(file.path).use { db -> db.prepare("PRAGMA foreign_key_check").use { assertFalse(it.step()) } }
        file.delete()
    }

    @Test fun `ajoute les logos des sagas à la bibliothèque de la version 3`() {
        val file = File.createTempFile("seance", ".db").apply { delete() }
        Store(file.path).run {
            import(null, item("1", "A", 1), item("2", "B", 2), item("3", "C", 3))
            loadSagas("avant") { sequenceOf("50\tMa saga\t\t3\t1,2,3") }
            close()
        }
        BundledSQLiteDriver().open(file.path).use { db -> listOf("ALTER TABLE sagas DROP COLUMN logo", "ALTER TABLE progress DROP COLUMN picked", "PRAGMA user_version = 3").forEach(db::execSQL) }
        Store(file.path).run {
            assertEquals(null, universes().single().logo)
            loadSagas("après") { sequenceOf("50\tMa saga\t\t3\t1,2,3\t/l.png") }
            assertTrue(universes().single().logo!!.src.endsWith("/l.png"))
            close()
        }
        file.delete()
    }

    // Univers dont la source ne donne pas tous les identifiants

    private val potter = listOf(
        Triple(671, "Harry Potter à l'école des sorciers", 2001), Triple(672, "Harry Potter et la Chambre des secrets", 2002),
        Triple(673, "Harry Potter et le Prisonnier d'Azkaban", 2004), Triple(674, "Harry Potter et la Coupe de feu", 2005)
    )
    private fun film(f: Triple<Int, String, Int>) =
        """{"id":${f.first},"title":"${f.second}","original_title":"${f.second}","release_date":"${f.third}-11-01","vote_count":20000,"vote_average":8,"popularity":50,"poster_path":"/p","backdrop_path":"/b","overview":"","genre_ids":[14]}"""
    private val magic: FetchJson = { path, _ ->
        asked += path
        if (down) throw SeanceError(Failure.NETWORK)
        val one = potter.firstOrNull { path == "/movie/${it.first}" }
        obj(when {
            path == "/collection/1241" -> """{"id":1241,"name":"Harry Potter - Saga","parts":[${potter.joinToString(transform = ::film)}]}"""
            one != null -> film(one).dropLast(1) + ""","alternative_titles":{"titles":[${if (one.first == 674) """{"title":"HP4 Le Tournoi"}""" else ""}]}}"""
            else -> """{"results":[],"parts":[],"id":1}"""
        })
    }
    private val names = potter.map { "FR - ${it.second} (${it.third})" }
    private val filler = (0 until 700).map { item("f$it", "Inconnu $it", 9_000_000 + it) }
    private fun shelfOf(vararg items: ImportedItem): Pair<Shelf, Demand> {
        val shelf = Shelf(store(*items, *filler.toTypedArray()), Dispatchers.Default.limitedParallelism(1))
        return shelf to Demand(shelf, scope, { magic }).also { shelf.demand = it }
    }
    private suspend fun Demand.compare() = survey("essai", { emptySequence() }) {}

    @Test fun `ne dit pas absent un film possédé, même quand les autres fiches sont déjà là`() = runBlocking {
        val (shelf) = shelfOf(item("1", names[0], 671), item("2", names[1], 672), item("3", names[2]), item("4", "HP4 - Le Tournoi (2005)"))
        shelf.read { recognize(potter.take(2).map { record(it.first, it.second, it.third).copy(collection = 1241 to "Harry Potter - Saga") }) }
        val universe = composeUniverse("franchise-harry-potter", TmdbCatalog(magic), shelf)
        assertEquals(listOf(671, 672, 673, 674) to emptyList<Int>(), universe.items.map { it.id } to universe.missing.map { it.id })
    }

    @Test fun `fait paraître un univers sans aucun identifiant, une seule fois par arrivée`() = runBlocking {
        val items = names.mapIndexed { i, n -> item("$i", n) } + item("x", "Jamais identifié")
        val (shelf, demand) = shelfOf(*items.toTypedArray())
        assertEquals(emptyList(), shelf.read { universes() })
        down = true
        demand.compare()
        assertEquals(emptyList(), shelf.read { universes() })
        down = false
        demand.compare()
        assertEquals(listOf("franchise-harry-potter" to 4), shelf.read { universes() }.map { it.key to it.count })
        val before = asked.size
        demand.compare()
        assertEquals(before, asked.size)
        shelf.read { import(1, *items.toTypedArray(), item("y", "Nouveau venu"), *filler.toTypedArray()) }
        demand.compare()
        assertTrue(asked.size > before)
    }

    @Test fun `ne demande rien pour les univers quand la source identifie tout`() = runBlocking {
        val (_, demand) = shelfOf(*names.mapIndexed { i, n -> item("$i", n, potter[i].first) }.toTypedArray())
        demand.compare()
        assertEquals(emptyList<String>(), asked.toList())
    }

    @Test fun `reconnaît sans rien demander les films des sagas livrées avec l'app`() {
        val store = store(item("1", "FR - La Guerre des étoiles (1977)"), item("2", "Star Wars (1977) 4K"), item("3", "La Guerre des étoiles"), item("4", "Star Wars (1980)"))
        store.linkFilms(filmsOf("10\tStar Wars\t\t1\t11\t\t11|1977|La Guerre des étoiles|Star Wars") + filmsOf("11\tAncienne\t\t1\t12"))
        assertEquals(listOf("FR - La Guerre des étoiles (1977)", "Star Wars (1977) 4K"), store.versions(MediaType.MOVIE, 11).map { it.name }.sorted())
    }
}

/** Base telle que la laisse la version 1.3. */
private const val OLD = """
  CREATE TABLE sources (id INTEGER PRIMARY KEY, name TEXT NOT NULL, sealed BLOB NOT NULL, imported_at INTEGER NOT NULL);
  CREATE TABLE works (
    id INTEGER PRIMARY KEY, type TEXT NOT NULL, name TEXT NOT NULL, year INTEGER NOT NULL, provider_id INTEGER,
    status TEXT NOT NULL DEFAULT 'PENDING', manual INTEGER NOT NULL DEFAULT 0, score REAL,
    tmdb_id INTEGER, search TEXT NOT NULL, added INTEGER, present INTEGER NOT NULL DEFAULT 1, recent INTEGER NOT NULL DEFAULT 0, clue TEXT,
    UNIQUE (type, name, year)
  );
  CREATE TABLE items (
    source_id INTEGER NOT NULL REFERENCES sources ON DELETE CASCADE,
    type TEXT NOT NULL, ref TEXT NOT NULL, work_id INTEGER NOT NULL REFERENCES works,
    PRIMARY KEY (source_id, type, ref)
  ) WITHOUT ROWID;
  CREATE TABLE titles (
    type TEXT NOT NULL, tmdb_id INTEGER NOT NULL, title TEXT NOT NULL, sort_title TEXT NOT NULL, search TEXT NOT NULL,
    overview TEXT NOT NULL, poster TEXT, backdrop TEXT, date TEXT, rating REAL,
    votes INTEGER NOT NULL DEFAULT 0, popularity REAL NOT NULL DEFAULT 0,
    collection_id INTEGER, collection_name TEXT, complete INTEGER NOT NULL DEFAULT 0, owned INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (type, tmdb_id)
  );
  CREATE TABLE title_genres (
    type TEXT NOT NULL, genre_id INTEGER NOT NULL, tmdb_id INTEGER NOT NULL,
    PRIMARY KEY (type, genre_id, tmdb_id),
    FOREIGN KEY (type, tmdb_id) REFERENCES titles ON DELETE CASCADE
  ) WITHOUT ROWID;
  CREATE TABLE opinions (
    type TEXT NOT NULL, tmdb_id INTEGER NOT NULL, listed INTEGER NOT NULL, taste TEXT, at INTEGER NOT NULL,
    PRIMARY KEY (type, tmdb_id)
  ) WITHOUT ROWID;
  CREATE TABLE progress (
    type TEXT NOT NULL, tmdb_id INTEGER NOT NULL, season INTEGER NOT NULL, episode INTEGER NOT NULL,
    position REAL NOT NULL, duration REAL NOT NULL, done INTEGER NOT NULL, hidden INTEGER NOT NULL DEFAULT 0,
    version TEXT NOT NULL, at INTEGER NOT NULL,
    PRIMARY KEY (type, tmdb_id, season, episode)
  ) WITHOUT ROWID;
  CREATE TABLE episodes (
    tmdb_id INTEGER NOT NULL, season INTEGER NOT NULL, episode INTEGER NOT NULL, since INTEGER NOT NULL,
    PRIMARY KEY (tmdb_id, season, episode)
  ) WITHOUT ROWID;
  CREATE INDEX works_tmdb ON works (type, tmdb_id, status);
  CREATE INDEX works_state ON works (status, present, recent DESC, id);
  CREATE INDEX works_clue ON works (clue, type) WHERE clue IS NOT NULL;
  CREATE INDEX items_work ON items (work_id);
  CREATE INDEX genres_title ON title_genres (type, tmdb_id);
  CREATE INDEX titles_popularity ON titles (popularity DESC, tmdb_id) WHERE owned = 1;
  CREATE INDEX titles_date ON titles (type, date DESC) WHERE owned = 1;
  CREATE VIEW owned AS SELECT * FROM titles WHERE owned = 1;
  INSERT INTO sources VALUES (1, 's', x'01', 5);
  INSERT INTO titles (type, tmdb_id, title, sort_title, search, overview, complete, owned) VALUES ('tv', 1, 'Dark', 'dark', 'dark', '', 1, 1);
  INSERT INTO works (id, type, name, year, provider_id, status, manual, score, tmdb_id, search, clue) VALUES
    (1, 'tv', 'FR - Dark', 0, NULL, 'MATCHED', 0, 1, 1, 'dark', 'x'), (2, 'tv', 'Le Trône de fer', 0, 1399, 'REVIEW', 0, 0.5, 1, 'x', 'x'),
    (3, 'tv', 'Rien', 0, NULL, 'NONE', 1, 1, NULL, 'x', 'x'), (4, 'tv', 'Vide', 0, NULL, 'NONE', 0, 0, NULL, 'x', 'x');
  INSERT INTO items VALUES (1, 'tv', '1', 1), (1, 'tv', '2', 2), (1, 'tv', '3', 3), (1, 'tv', '4', 4);
  PRAGMA user_version = 2;
"""
