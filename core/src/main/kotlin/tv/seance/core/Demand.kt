package tv.seance.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private const val DAY = 86_400_000L
/** TMDB ne va pas plus loin. */
private const val LAST_PAGE = 500
/** Autant de pages sans un seul titre à vous : la suite n'en donnera pas davantage. */
private const val BARREN = 60
/** Une liste aussi peu fournie mérite de faire attendre. Sinon, les noms douteux passent après l'affichage. */
private const val SCARCE = 5
/** Pages relues quand une liste date de la veille. */
private const val RENEWED = 5
/** Pages lues au plus pour une rangée. Une rangée trop pointue reste masquée. */
private const val ROW_PAGES = 12
private const val ROW_WANT = 60
private const val ARRIVALS = 40
private const val SOUGHT = 24
private const val PARALLEL = 8
private const val LEISURE = 2
/** Écrits ensemble : une mémoire de télé est lente à chaque validation. */
private const val BATCH = 40
private const val SETTLE_AFTER = 3000L
/** Au-delà, la fiche s'ouvre avec les versions déjà connues. */
private const val PATIENCE = 2500L
private const val FILMS = 200
/** Votes à partir desquels une note compte dans le tri par note. */
const val RATED = 300

/** Une liste de TMDB, dont on ne garde que les titres possédés. */
class Feed(val key: String, val type: MediaType, val params: Params)

/** Jusqu'où une liste a été lue. `barren` : pages de suite sans rien à vous. */
data class FeedState(val page: Int = 0, val found: Int = 0, val barren: Int = 0, val done: Boolean = false, val at: Long = 0)

private fun dateOf(type: MediaType): String = if (type == MediaType.MOVIE) "primary_release_date" else "first_air_date"
private fun sortBy(type: MediaType, sort: Sort): String = when (sort) {
    Sort.POPULARITY -> "popularity.desc"
    Sort.DATE -> "${dateOf(type)}.desc"
    Sort.RATING -> "vote_average.desc"
}

fun feedsOf(q: Browse): List<Feed> = (q.type?.let(::listOf) ?: MediaType.entries).map { type ->
    Feed("${type.id}/${q.genre ?: ""}/${q.sort.name}", type, buildMap {
        put("sort_by", sortBy(type, q.sort))
        q.genre?.let { put("with_genres", it) }
        if (q.sort == Sort.DATE) {
            put("${dateOf(type)}.lte", today())
            put("vote_count.gte", 10)
        }
        if (q.sort == Sort.RATING) put("vote_count.gte", RATED)
    })
}

fun feedOf(p: Pick): Feed {
    val params = buildMap<String, Any> {
        put("sort_by", sortBy(p.type, p.sort))
        if (p.genres.isNotEmpty()) put("with_genres", p.genres.joinToString("|"))
        if (p.not.isNotEmpty()) put("without_genres", p.not.joinToString(","))
        p.from?.let { put("${dateOf(p.type)}.gte", it) }
        p.to?.let { put("${dateOf(p.type)}.lte", it) }
        p.minRating?.let { put("vote_average.gte", it) }
        p.minVotes?.let { put("vote_count.gte", it) }
        p.maxVotes?.let { put("vote_count.lte", it) }
    }
    return Feed("${p.type.id}?${params.entries.joinToString("&") { "${it.key}=${it.value}" }}", p.type, params)
}

/**
 * TMDB donne l'ordre et les titres, vos sources disent lesquels garder. Les listes sont lues au moment où une page en a
 * besoin, juste assez loin pour la remplir. Ce qui a été lu est retenu : à la visite suivante, rien n'est redemandé
 * avant le lendemain, et alors sans faire attendre.
 */
class Demand(private val shelf: Shelf, private val scope: CoroutineScope, private val fetch: () -> FetchJson?, private val grown: () -> Unit = {}, private val changed: () -> Unit = {}) {
    /** Une même liste n'est jamais lue deux fois en même temps. */
    private val locks = ConcurrentHashMap<String, Mutex>()
    /** Titres dont tous les noms ont déjà été cherchés dans vos sources. */
    private val gathered: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val searched: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Univers dont tous les titres ont été comparés à vos sources. */
    private val visited = ConcurrentHashMap<String, Job>()

    /** Vos titres ont changé : ce qui a été cherché peut maintenant se trouver. */
    fun renewed() {
        gathered.clear()
        searched.clear()
        visited.clear()
    }

    private suspend fun load(feed: Feed, from: Int, count: Int): Pair<List<TitleRecord>, Int>? {
        val get = fetch() ?: return null
        val answers = (from until from + count).toList().mapAsync { page ->
            get("/discover/${feed.type.id}", mapOf<String, Any>("language" to LANGUAGE, "include_adult" to false) + feed.params + ("page" to page))
        }
        return withContext(Dispatchers.Default) {
            toList(answers.flatMap { it.objects("results") }, feed.type) to minOf(LAST_PAGE, answers.minOf { it.int("total_pages") ?: 1 })
        }
    }

    private fun renew(feed: Feed) {
        scope.launch {
            orElse(Unit) {
                locks.getOrPut(feed.key) { Mutex() }.withLock {
                    val state = shelf.read { feed(feed.key) }
                    if (System.currentTimeMillis() - state.at < DAY) return@withLock
                    val (records) = load(feed, 1, state.page.coerceIn(1, RENEWED)) ?: return@withLock
                    shelf.read {
                        recognize(records)
                        saveFeed(feed.key, feed(feed.key).copy(at = System.currentTimeMillis()))
                    }
                }
            }
        }
    }

    /** Lit la suite jusqu'à `want` titres possédés, sans dépasser la page `cap`. */
    private suspend fun fill(feed: Feed, want: Int, cap: Int): FeedState {
        fun enough(s: FeedState): Boolean = s.done || s.found >= want || s.page >= cap
        val known = shelf.read { feed(feed.key) }
        if (enough(known)) {
            if (System.currentTimeMillis() - known.at > DAY) renew(feed)
            return known
        }
        return locks.getOrPut(feed.key) { Mutex() }.withLock {
            var (state, generation) = shelf.read { feed(feed.key) to generation }
            while (!enough(state)) {
                val stride = minOf(if (state.page < 4) 2 else if (state.page < 20) 5 else 10, cap - state.page)
                // La clé est partie : on garde ce qu'on a.
                val (records, total) = load(feed, state.page + 1, stride) ?: return@withLock state
                var (keys, unsure) = shelf.read { recognize(records) to doubts.isNotEmpty() }
                if (state.found + keys.size < SCARCE && unsure) {
                    // Une source sans identifiant ni année : TMDB tranche avant de lire plus loin.
                    settle()
                    keys = shelf.read { recognize(records) }
                }
                val barren = if (keys.isEmpty()) state.barren + stride else 0
                val page = state.page + stride
                val next = FeedState(page, state.found + keys.size, barren, page >= total || barren >= BARREN, System.currentTimeMillis())
                // Vos sources ont changé entre-temps : ce qui a été compté ne vaut plus.
                if (!shelf.read { (generation == this.generation).also { if (it) saveFeed(feed.key, next) } }) return@withLock state
                state = next
            }
            state
        }
    }

    suspend fun browse(q: Browse): BrowseResult {
        if (q.search.isNotBlank()) {
            seek(q.search)
            return shelf.read { browse(q) }
        }
        val feeds = feedsOf(q)
        var result: BrowseResult
        var want = q.offset + q.limit
        var failure: SeanceError? = null
        while (true) {
            val states = try {
                feeds.mapAsync { fill(it, want, if (q.whole) LAST_PAGE else ROW_PAGES) }
            } catch (error: SeanceError) {
                failure = error
                null
            }
            result = shelf.read { browse(q) }
            if (states == null || !q.whole || fetch() == null) break
            val done = states.all { it.done || it.page >= LAST_PAGE }
            if (done || result.items.size >= q.limit) {
                // On ne connaît pas la fin d'avance : la grille s'allonge tant qu'il reste des pages à lire.
                result = result.copy(more = !done)
                break
            }
            want += q.limit
        }
        settleLater()
        // Rien à montrer, et TMDB en est la cause : autant le dire.
        if (failure != null && result.total == 0 && shelf.read { sources() }.isNotEmpty()) throw failure
        return result
    }

    suspend fun pick(p: Pick): List<Title> {
        val want = minOf(p.limit, ROW_WANT)
        val reading = scope.async(Dispatchers.Default) { orElse(Unit) { fill(feedOf(p), want, ROW_PAGES); settleLater() } }
        val known = shelf.read { pick(p) }
        // Déjà de quoi remplir la rangée : la suite servira la prochaine fois.
        if (known.size >= want) return known
        reading.await()
        return shelf.read { pick(p) }
    }

    suspend fun recognize(records: List<TitleRecord>): Set<String> = shelf.read { recognize(records) }.also { settleLater() }

    /** Cherche chez TMDB et dans les noms de vos sources à la fois. */
    private suspend fun seek(text: String) {
        val query = text.trim()
        val get = fetch() ?: return
        if (query.length < 2 || !searched.add(query)) return
        var failed = false
        suspend fun attempt(action: suspend () -> Unit) = try {
            action()
        } catch (error: CancellationException) {
            // Une lettre de plus a été tapée : ce mot-ci reste à chercher.
            searched.remove(query)
            throw error
        } catch (_: Exception) {
            failed = true
        }
        coroutineScope {
            for (type in MediaType.entries) launch {
                attempt {
                    val found = toList(get("/search/${type.id}", mapOf("query" to query, "language" to LANGUAGE, "include_adult" to false)).objects("results"), type)
                    shelf.read { recognize(found) }
                }
            }
            if (query.length > 2) launch { attempt { resolve(shelf.read { sought(query, SOUGHT) }) } }
        }
        attempt { settle() }
        // Hors ligne, les titres déjà connus répondent seuls ; on redemandera la prochaine fois.
        if (failed) searched.remove(query)
    }

    suspend fun recentlyAdded(limit: Int): List<Title> {
        orElse(Unit) { resolve(shelf.read { arrivals(ARRIVALS) }) }
        return shelf.read { recentlyAdded(limit) }
    }

    suspend fun universe(key: String): Universe {
        val (collections, titles, picks) = shelf.read { missingFrom(key) }
        if (fetch() != null && (titles.isNotEmpty() || shelf.read { nameless() } > 0)) {
            val before = shelf.read { linked }
            val late = AtomicBoolean()
            val visit = visited.getOrPut(key) {
                scope.launch(Dispatchers.Default) {
                    try {
                        visit(collections, picks, deep = true)
                        // Trouvé après l'ouverture : la page se recompose.
                        if (late.get() && shelf.read { linked } != before) grown()
                    } catch (_: SeanceError) {
                        visited.remove(key)
                    }
                }
            }
            withTimeoutOrNull(PATIENCE) { visit.join() }
            late.set(true)
            orElse(Unit) { resolve(Lacking(titles = shelf.read { missingFrom(key) }.second)) }
        }
        return shelf.read { universe(key) }
    }

    /** Cherche dans vos sources tous les titres d'un univers. `deep` : sous tous leurs noms, y compris ceux des films de ses sagas. */
    private suspend fun visit(collections: List<Int>, picks: List<String>, deep: Boolean) {
        val parallel = if (deep) PARALLEL else LEISURE
        val slots = Semaphore(parallel)
        val films = collections.mapAsync { id ->
            slots.withPermit {
                val get = fetch() ?: return@withPermit emptyList()
                val found = try {
                    val saga = get("/collection/$id", mapOf("language" to LANGUAGE))
                    // Un film entré dans la saga depuis la sortie de l'app en fait partie aussi.
                    toList(saga.objects("parts"), MediaType.MOVIE).map { it.copy(collection = id to (saga.text("name") ?: "")) }
                } catch (error: SeanceError) {
                    if (error.failure == Failure.NOT_FOUND) emptyList() else throw error
                }
                shelf.read { recognize(found) }
                found
            }
        }.flatten()
        settle(parallel)
        val wanted = (picks + films.filter { deep && it.title.date != null }.map { it.title.key }).distinct()
        val left = shelf.read { if (nameless() == 0) emptyList() else wanted - ownedAmong(wanted) }
        left.mapAsync { key -> slots.withPermit { splitKey(key).let { (type, id) -> gather(type, id) } } }
        // Retrouvés sous un autre nom : leur fiche est déjà là.
        if (deep) shelf.read { recognize(films) }
    }

    /**
     * Un univers n'a sa tuile que si ses titres sont reconnus. Ceux des univers préparés sont donc comparés une fois à vos
     * noms sans identifiant, discrètement. `films` : ceux des sagas livrées avec l'app, reconnus sans rien demander.
     */
    suspend fun survey(edition: String, films: () -> Sequence<SagaFilm>, idle: suspend () -> Unit) {
        val key = "univers/${FRANCHISES.size}/${FRANCHISES.sumOf { it.titles.size }}/$edition"
        var before = shelf.read { linked }
        suspend fun report() {
            val now = shelf.read { linked }
            if (now != before) grown()
            before = now
        }
        try {
            again@ while (fetch() != null) {
                val last = shelf.read { nameless() }
                if (last == 0) return
                var (state, generation) = shelf.read { feed(key) to generation }
                // `found` : le dernier nom déjà comparé.
                if (last > state.found) state = FeedState(found = last)
                if (state.done) return
                if (state.page == 0) for (part in films().chunked(FILMS)) {
                    idle()
                    if (!shelf.read { (generation == this.generation).also { if (it) linkFilms(part) } }) continue@again
                }
                // Déjà trouvés sur place : ils n'attendent pas la suite.
                report()
                while (state.page < FRANCHISES.size) {
                    idle()
                    val franchise = FRANCHISES[state.page]
                    visit(franchise.collections, franchise.titles, deep = false)
                    if (fetch() == null) return
                    val next = state.copy(page = state.page + 1, done = state.page + 1 == FRANCHISES.size, at = System.currentTimeMillis())
                    if (!shelf.read { (generation == this.generation).also { if (it) saveFeed(key, next) } }) continue@again
                    state = next
                }
                return
            }
        } catch (_: SeanceError) {
            // Personne n'attend ce travail : il reprendra d'ici à la prochaine ouverture.
        } finally {
            withContext(NonCancellable) { report() }
        }
    }

    /** `wait` : on ne sait pas encore quoi lire, les autres noms du titre comptent. */
    suspend fun versions(type: MediaType, id: Int, wait: Boolean = true): List<Version> {
        val work = scope.launch(Dispatchers.Default) { gather(type, id) }
        if (wait) withTimeoutOrNull(PATIENCE) { work.join() }
        return shelf.read { versions(type, id) }
    }

    /** Retrouve les versions sans identifiant sous tous les noms du titre, y compris anglais ou d'origine. */
    private suspend fun gather(type: MediaType, id: Int) {
        val get = fetch() ?: return
        val key = "${type.id}-$id"
        if (!gathered.add(key)) return
        try {
            val (names, year) = knownNames(get, type, id)
            val (sure, unsure) = shelf.read { namesakes(type, names, year) }
            if (sure.isNotEmpty()) shelf.read { linkTo(sure, type, id) }
            resolve(Lacking(works = unsure))
        } catch (error: Exception) {
            gathered.remove(key)
            if (error is CancellationException) throw error
        }
    }

    /** Demande à TMDB les fiches qui manquent, une par une. */
    suspend fun resolve(lacking: Lacking, parallel: Int = PARALLEL) = withContext(Dispatchers.Default) {
        coroutineScope {
            launch {
                drain(lacking.titles, parallel, { get, (type, id) ->
                    Reading(type, id, try {
                        fetchTitle(get, type, id)
                    } catch (error: SeanceError) {
                        if (error.failure == Failure.NOT_FOUND) null else throw error
                    })
                }) { saveReads(it) }
            }
            launch {
                val clues = lacking.works.map { it.id to clueOf(it.name, it.year) }
                val left = if (clues.isEmpty()) emptyList() else shelf.read { saveClues(clues); adoptTwins(lacking.works) }
                drain(left, parallel, { get, work -> work.id to matchWork(get, work) }) { saveMatches(it) }
            }
        }
    }

    /** Traite une liste à plusieurs et enregistre ce qui a abouti, même si le reste échoue. S'arrête si la clé est retirée. */
    private suspend fun <T, R> drain(items: List<T>, parallel: Int, load: suspend (FetchJson, T) -> R, save: Store.(List<R>) -> Unit) {
        val slots = Semaphore(parallel)
        for (batch in items.chunked(BATCH)) {
            var failure: Exception? = null
            val results = batch.mapAsync { item ->
                slots.withPermit {
                    val get = fetch()
                    if (failure != null || get == null) return@withPermit null
                    try {
                        Result.success(load(get, item))
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        failure = error
                        null
                    }
                }
            }
            shelf.read { save(results.mapNotNull { it?.getOrNull() }) }
            changed()
            failure?.let { throw it as? SeanceError ?: SeanceError(Failure.UNKNOWN, it) }
        }
    }

    /** Fait trancher par TMDB les noms croisés dans une page. */
    private suspend fun settle(parallel: Int = PARALLEL) {
        val works = shelf.read { works(doubts).also { doubts.clear() } }
        if (works.isNotEmpty()) resolve(Lacking(works = works), parallel)
    }

    @Volatile private var settling: Job? = null
    /** Une fois les pages affichées, pour ne pas les retarder. */
    private fun settleLater() {
        settling?.cancel()
        settling = scope.launch {
            delay(SETTLE_AFTER)
            // Déjà commencé, ce travail va au bout.
            scope.launch { orElse(Unit) { settle(LEISURE) } }
        }
    }
}
