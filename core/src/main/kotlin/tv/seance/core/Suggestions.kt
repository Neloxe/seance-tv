package tv.seance.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.sqrt

/** Les titres possédés. Toutes les pages en partent : TMDB ne fait que les classer et les illustrer. */
class Shelf(open: () -> Store, private val dispatcher: CoroutineDispatcher) {
    constructor(store: Store, dispatcher: CoroutineDispatcher) : this({ store }, dispatcher)

    /** Ouvert sur son propre fil : mettre à niveau une grande bibliothèque prend quelques secondes. */
    private val store by lazy(open)
    /** null : on se contente de ce qui est déjà enregistré. */
    var demand: Demand? = null

    /** Toutes les lectures et écritures passent par le même fil. */
    suspend fun <T> read(action: Store.() -> T): T = withContext(dispatcher) { store.action() }

    /** Le cœur de Séance : TMDB propose, et vos sources disent ce que vous pouvez regarder. */
    suspend fun owned(records: List<TitleRecord>): List<Title> {
        val keys = demand?.recognize(records) ?: read { recognize(records) }
        return records.map { it.title }.filter { it.key in keys }
    }

    suspend fun browse(q: Browse): BrowseResult = demand?.browse(q) ?: read { browse(q) }
    suspend fun pick(p: Pick): List<Title> = demand?.pick(p) ?: read { pick(p) }
    suspend fun recentlyAdded(limit: Int): List<Title> = demand?.recentlyAdded(limit) ?: read { recentlyAdded(limit) }
    suspend fun universe(key: String): Universe = demand?.universe(key) ?: read { universe(key) }
}

/** En dessous, une rangée paraît cassée : on la masque. */
const val MIN_ROW = 4
const val ROW_SIZE = 20
/** Assez pour remplir une rangée une fois retirés les titres déjà montrés plus haut. */
const val POOL = 80
private const val SAGA_CANDIDATES = 14
private const val MAX_MISSING = 2
/** Films de départ comparés pour une rétrospective. */
const val PORTRAIT_SEEDS = 8
/** L'accueil en consomme deux séries : réalisateur et acteur. */
const val HOME_SEEDS = 2 * PORTRAIT_SEEDS
/** On tourne entre les meilleurs, sinon les mêmes noms reviendraient chaque jour. */
private const val FINALISTS = 3

fun today(): LocalDate = LocalDate.now(ZoneId.systemDefault())
/** Les rangées changent à minuit, pas à chaque ouverture. */
val LocalDate.number: Int get() = toEpochDay().toInt()

/** Mélange reproductible : même graine, même ordre. */
fun <T> shuffle(items: List<T>, seed: Int): List<T> = items.shuffled(kotlin.random.Random(seed.toLong() * 2_654_435_761))

/** Remplace un échec de TMDB par une valeur de repli, et le retient. */
class Attempts {
    @Volatile var failed = false
        private set

    suspend fun <T> of(empty: T, load: suspend () -> T): T = try {
        load()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        failed = true
        empty
    }
}

private class Mood(val heading: String, val pick: Pick)

/** Du lundi au dimanche. */
private val MOODS = listOf(
    Mood("Lundi, on se détend", Pick(genres = listOf(35), not = listOf(27))),
    Mood("Mardi mystère", Pick(genres = listOf(9648))),
    Mood("Mercredi, grands classiques", Pick(to = "1989-12-31", sort = Sort.RATING)),
    Mood("Jeudi, direction ailleurs", Pick(genres = listOf(878, 14))),
    Mood("Vendredi frissons", Pick(genres = listOf(27))),
    Mood("Samedi grand spectacle", Pick(genres = listOf(28, 12))),
    Mood("Dimanche en famille", Pick(genres = listOf(10751)))
)

/** Périodes au format MMJJ. */
private class Season(val from: Int, val to: Int, val heading: String, val discover: Params)

private val SEASONS = listOf(
    // 207317 : mot-clé « christmas » de TMDB.
    Season(1201, 1231, "Films de Noël", mapOf("with_keywords" to 207317)),
    Season(207, 214, "Pour la Saint-Valentin", mapOf("with_genres" to 10749, "vote_average.gte" to 6.5)),
    Season(1015, 1101, "Halloween approche", mapOf("with_genres" to 27, "vote_average.gte" to 6)),
    Season(701, 831, "Grand spectacle d’été", mapOf("with_genres" to "28,12", "vote_average.gte" to 6.3))
)
private const val SHORT = 99
private val DECADES = listOf(1970, 1980, 1990, 2000, 2010)
fun decadeName(decade: Int): Int = if (decade < 2000) decade - 1900 else decade

class Suggestions(
    val season: Row, val digital: Row, val mood: Row, val gems: Row, val short: Row, val director: Row, val actor: Row, val decade: Row,
    val liked: List<Row>, val sagas: List<UniverseCard>
)

suspend fun <A, B> Collection<A>.mapAsync(action: suspend (A) -> B): List<B> = coroutineScope { map { async { action(it) } }.awaitAll() }
fun <T> CoroutineScope.later(action: suspend () -> T): Deferred<T> = async { action() }

/**
 * Rangées qui changent chaque jour. Celles qui dépendent de TMDB croisent ses listes avec les titres possédés :
 * durée, thème ou date de sortie numérique n'ont donc pas à être lues fiche par fiche.
 */
suspend fun composeSuggestions(
    catalog: Catalog, shelf: Shelf, universes: List<UniverseCard>, likedTitles: List<Title>, now: LocalDate, attempts: Attempts
): Suggestions = coroutineScope {
    val day = now.number
    suspend fun discover(pages: Int, params: Params): List<Title> = attempts.of(emptyList()) { shelf.owned(catalog.discover(params, pages)) }
    val date = now.monthValue * 100 + now.dayOfMonth
    val season = SEASONS.firstOrNull { date in it.from..it.to }
    val mood = MOODS[now.dayOfWeek.value - 1]
    val decade = DECADES[Math.floorMod(day / 7, DECADES.size)]

    val seasonal = later { season?.let { discover(6, it.discover + ("vote_count.gte" to 50)) } ?: emptyList() }
    val digital = later {
        discover(4, mapOf(
            "region" to "FR", "with_release_type" to 4, "release_date.gte" to now.minusDays(75), "release_date.lte" to now,
            // Sans quoi les rééditions de vieux films passent pour des nouveautés.
            "primary_release_date.gte" to now.minusDays(500)
        ))
    }
    val short = later {
        attempts.of(emptyList()) {
            val filters = mapOf("with_runtime.gte" to 60, "with_runtime.lte" to SHORT, "vote_count.gte" to 300, "vote_average.gte" to 6.2)
            lasting(shuffle(shelf.owned(catalog.discover(filters, 6)), day), SHORT, ROW_SIZE + 6, catalog)
        }
    }
    val moodOf = later { shelf.pick(mood.pick.copy(minVotes = 200)) }
    val gems = later { shelf.pick(Pick(minRating = 7.2, minVotes = 40, maxVotes = 1200, sort = Sort.RATING, limit = 120)) }
    val ofDecade = later { shelf.pick(Pick(from = "$decade-01-01", to = "${decade + 9}-12-31", minVotes = 200)) }

    val seeds = shuffle(bestFilms(shelf), day)
    val director = later { attempts.of(null) { portrait(Role.DIRECTOR, seeds.take(PORTRAIT_SEEDS), day, catalog, shelf) } }
    val actor = later { attempts.of(null) { portrait(Role.ACTOR, seeds.drop(PORTRAIT_SEEDS).take(PORTRAIT_SEEDS), day, catalog, shelf) } }
    val liked = later {
        shuffle(likedTitles, day).take(2).mapAsync { title ->
            val alike = shelf.read { alike(title.type, title.id, ROW_SIZE) }
            Row("liked-${title.key}", "Parce que vous avez aimé « ${title.title} »", attempts.of(alike) { similarTo(title, catalog, shelf) })
        }
    }
    val sagas = later { attempts.of(emptyList()) { almostComplete(universes, day, now, catalog, shelf) } }

    Suggestions(
        season = Row("season", season?.heading ?: "", shuffle(seasonal.await(), day)),
        digital = Row("digital", "Tout juste sortis en numérique", digital.await()),
        mood = Row("mood", mood.heading, shuffle(moodOf.await(), day)),
        gems = Row("gems", "Pépites méconnues", shuffle(gems.await(), day)),
        short = Row("short", "Ce soir, moins de 1 h 40", short.await()),
        director = director.await() ?: Row("director", "", emptyList()),
        actor = actor.await() ?: Row("actor", "", emptyList()),
        decade = Row("decade", "Les années ${decadeName(decade)}", shuffle(ofDecade.await(), day)),
        liked = liked.await(), sagas = sagas.await()
    )
}

/** Le filtre de durée de TMDB laisse passer des films trop longs : on relit la vraie durée, dans l'ordre, jusqu'au compte. */
private suspend fun lasting(films: List<Title>, max: Int, count: Int, catalog: Catalog): List<Title> {
    val kept = mutableListOf<Title>()
    for (batch in films.chunked(count)) {
        kept += batch.zip(batch.mapAsync { catalog.runtime(it.id) }).filter { (_, runtime) -> runtime != null && runtime <= max }.map { it.first }
        if (kept.size >= count) break
    }
    return kept.take(count)
}

/** Films bien notés et connus, d'où partent les rétrospectives. */
suspend fun bestFilms(shelf: Shelf): List<Title> = shelf.pick(Pick(minVotes = 1000, sort = Sort.RATING, limit = 150))

/**
 * Compare les réalisateurs ou acteurs de quelques films possédés, et garde l'un des plus présents :
 * nombre de films possédés, pondéré par la notoriété (votes reçus par toute la filmographie).
 */
suspend fun portrait(role: Role, seeds: List<Title>, day: Int, catalog: Catalog, shelf: Shelf, known: Set<String> = emptySet()): Row? {
    val people = seeds.mapAsync { catalog.leads(it.type, it.id, role) }.flatten().distinctBy { it.id }.filter { "${role.id}-${it.id}" !in known }
    val compared = people.mapAsync { person ->
        val (films, fame) = catalog.filmography(person.id, role)
        val items = shelf.owned(films)
        Triple(person, items, items.size * sqrt(fame.toDouble()))
    }
    val top = compared.filter { it.second.size > MIN_ROW }.sortedByDescending { it.third }.take(FINALISTS)
    val (person, items) = shuffle(top, day).firstOrNull() ?: return null
    return Row("${role.id}-${person.id}", if (role == Role.DIRECTOR) "Rétrospective ${person.name}" else "Avec ${person.name}", items)
}

/** Recommandations de TMDB, complétées par les titres possédés de mêmes genres. */
suspend fun similarTo(title: Title, catalog: Catalog, shelf: Shelf): List<Title> =
    shelf.owned(catalog.details(title.type, title.id).similar) + shelf.read { alike(title.type, title.id, 2 * ROW_SIZE) }

private suspend fun almostComplete(universes: List<UniverseCard>, day: Int, now: LocalDate, catalog: Catalog, shelf: Shelf): List<UniverseCard> =
    shuffle(universes.filter { it.collections.size in 1..2 }, day).take(SAGA_CANDIDATES).mapAsync { universe ->
        // Films déjà sortis, possédés ou non.
        val films = universe.collections.mapAsync { catalog.collection(it) }.flatten().filter { r -> r.title.date?.let { it <= now.toString() } == true }
        universe.copy(films = shelf.owned(films).size to films.size)
    }.filter { (it.films!!.first > 0) && it.films.second - it.films.first in 1..MAX_MISSING }
