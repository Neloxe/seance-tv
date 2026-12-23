package tv.seance.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import java.time.LocalDate

private const val SIMILAR_COUNT = 12
private const val UNIVERSE_COUNT = 16
private const val GENRE_POOL = 30

/** Identifiants de genres TMDB, dans l'ordre d'affichage. Films et séries n'ont pas la même liste. */
val GENRES: Map<MediaType, List<Pair<Int, String>>> = mapOf(
    MediaType.MOVIE to listOf(
        28 to "Action", 878 to "Science-fiction", 27 to "Horreur", 35 to "Comédie", 12 to "Aventure", 53 to "Thriller", 14 to "Fantastique",
        16 to "Animation", 80 to "Crime", 18 to "Drame", 10751 to "Famille", 10749 to "Romance", 9648 to "Mystère", 10752 to "Guerre",
        36 to "Histoire", 37 to "Western", 10402 to "Musique", 99 to "Documentaire", 10770 to "Téléfilm"
    ),
    MediaType.TV to listOf(
        10759 to "Action et aventure", 10765 to "Science-fiction et fantastique", 80 to "Crime", 35 to "Comédie", 18 to "Drame", 9648 to "Mystère",
        16 to "Animation", 10751 to "Famille", 10762 to "Enfants", 10768 to "Guerre et politique", 37 to "Western", 99 to "Documentaire",
        10764 to "Téléréalité", 10766 to "Feuilleton", 10767 to "Talk-show", 10763 to "Actualités"
    )
)

suspend fun <T> orElse(fallback: T, load: suspend () -> T): T = try {
    load()
} catch (error: CancellationException) {
    throw error
} catch (_: Exception) {
    fallback
}

/** Au-delà, un film n'est plus une nouveauté, même dans une petite bibliothèque. */
private const val RECENT = 365L

/** Ceux qui passent en salle d'abord, puis les dernières sorties, du plus récent au plus ancien. */
private fun recentFilms(nowPlaying: List<Title>, newest: List<Title>, now: LocalDate): Row {
    val playing = nowPlaying.sortedByDescending { it.date.orEmpty() }
    val known = playing.map { it.key }.toSet()
    val dates = "${now.minusDays(RECENT)}".."$now"
    return Row("recent", "Nouveautés et films au cinéma", playing + newest.filter { t -> t.key !in known && t.date.let { it != null && it in dates } })
}

suspend fun composeHome(catalog: Catalog, shelf: Shelf, now: LocalDate = today()): Page = coroutineScope {
    val popular = shelf.browse(Browse(limit = POOL)).items
    // Rien d'identifié pour l'instant : inutile d'interroger TMDB.
    if (popular.isEmpty()) return@coroutineScope Page()

    // Sans TMDB, les rangées locales s'affichent quand même.
    val attempts = Attempts()
    val opinions = shelf.read { opinions() }
    val universes = shelf.read { universes() }
    val trendingNow = later { attempts.of(emptyList()) { shelf.owned(catalog.trending()) } }
    val nowPlaying = later { attempts.of(emptyList()) { shelf.owned(catalog.nowPlaying()) } }
    val suggestions = later { composeSuggestions(catalog, shelf, universes, opinions.liked, now, attempts) }
    val added = later { shelf.recentlyAdded(ROW_SIZE) }
    val movies = later { attempts.of(BrowseResult(0, emptyList())) { shelf.browse(Browse(MediaType.MOVIE, sort = Sort.DATE, limit = POOL)) }.items }
    val series = later { attempts.of(BrowseResult(0, emptyList())) { shelf.browse(Browse(MediaType.TV, sort = Sort.DATE, limit = POOL)) }.items }
    val best = later { attempts.of(BrowseResult(0, emptyList())) { shelf.browse(Browse(sort = Sort.RATING, limit = POOL)) }.items }
    val trending = trendingNow.await()

    val s = suggestions.await()
    val rows = withoutRepeats(
        listOf(Row("trending", "Tendances de la semaine", trending), Row("listed", "Ma liste", opinions.listed), recentFilms(nowPlaying.await(), movies.await(), now), s.season) + s.liked + listOf(
            s.digital,
            // Avant les rangées plus larges, qui lui prendraient ses quelques films.
            s.director,
            s.mood,
            Row("added", "Ajoutés récemment", added.await()),
            s.gems,
            s.short,
            Row("series", "Séries les plus récentes", series.await()),
            s.decade,
            s.actor,
            Row("best", "Les mieux notés", best.await()),
            Row("popular", "Les plus populaires", popular)
        ),
        opinions.disliked
    )
    val season = if (s.season.items.isEmpty()) null else s.season.heading to s.season.items
    Page(
        headlines = composeHeadlines(null, trending, season, catalog, shelf, now),
        // Petite bibliothèque : une seule rangée vaut mieux qu'une page vide.
        rows = rows.ifEmpty { listOf(Row("popular", "Tous vos titres", popular.take(ROW_SIZE))) },
        resume = shelf.read { resumeList() },
        fresh = shelf.read { fresh() },
        universes = universes.take(UNIVERSE_COUNT),
        sagas = s.sagas,
        incomplete = attempts.failed
    )
}

/** Un titre n'apparaît que dans la première rangée qui le propose. « Ma liste » reste toujours entière, et les nouveautés ne perdent que les titres refusés. */
fun withoutRepeats(rows: List<Row>, refused: Set<String>): List<Row> {
    val shown = refused.toHashSet()
    return rows.mapNotNull { candidate ->
        val listed = candidate.id == "listed"
        val items = candidate.items.filter { listed || it.key !in (if (candidate.id == "recent") refused else shown) }.distinctBy { it.key }.let { if (listed) it else it.take(ROW_SIZE) }
        // Une rangée masquée ne prive pas les suivantes de ses titres.
        if (items.size < if (listed) 1 else MIN_ROW) return@mapNotNull null
        shown += items.map { it.key }
        candidate.copy(items = items)
    }
}

suspend fun composeType(type: MediaType, catalog: Catalog, shelf: Shelf, now: LocalDate = today()): Page {
    val refused = shelf.read { opinions() }.disliked
    val recent = if (type != MediaType.MOVIE) null else coroutineScope {
        val playing = later { orElse(emptyList()) { shelf.owned(catalog.nowPlaying()) } }
        val newest = orElse(emptyList()) { shelf.browse(Browse(type, sort = Sort.DATE, limit = POOL)).items }
        recentFilms(playing.await(), newest, now).let { row -> row.copy(items = row.items.filter { it.key !in refused }.distinctBy { it.key }.take(ROW_SIZE)) }
    }
    val (trending, pools) = coroutineScope {
        val trending = later { orElse(emptyList()) { shelf.owned(catalog.trending()) } }
        val pools = GENRES.getValue(type).mapAsync { (id) -> shelf.browse(Browse(type, id, limit = GENRE_POOL)).items.filter { it.key !in refused } }
        trending.await() to pools
    }
    // Un film d'action et de science-fiction n'ouvre qu'une seule rangée ; les suivantes le renvoient à la fin.
    val shown = HashSet<String>()
    val rows = GENRES.getValue(type).zip(pools) { (id, label), pool ->
        val items = (pool.filter { it.key !in shown } + pool.filter { it.key in shown }).take(ROW_SIZE)
        shown += items.map { it.key }
        Row("genre-$id", label, items, id)
    }
    return Page(composeHeadlines(type, trending, null, catalog, shelf, now), (listOfNotNull(recent) + rows).filter { it.items.size >= MIN_ROW })
}

data class TitleSheet(val details: Details, val similar: List<Title>, val universes: List<UniverseCard>, val opinion: Opinion)

suspend fun composeDetails(type: MediaType, id: Int, catalog: Catalog, shelf: Shelf): TitleSheet {
    val details = catalog.details(type, id)
    // Les recommandations de TMDB d'abord, complétées par les titres possédés aux genres les plus proches.
    val similar = (shelf.owned(details.similar) + shelf.read { alike(type, id, SIMILAR_COUNT) }).distinctBy { it.key }.take(SIMILAR_COUNT)
    return shelf.read { TitleSheet(details, similar, universesOf(details.title.key), opinionOf(type, id)) }
}

/** Rangées de la page Univers. */
private val THEMES = listOf(
    "Séries cultes", "Action et aventure", "Galaxies et futurs", "Mondes fantastiques", "Frissons", "Animation japonaise",
    "Pour toute la famille", "Comédies françaises", "Enquêtes"
)
/** Univers en cours parmi lesquels tourne celui du jour. */
private const val FOLLOWED = 3
/** Sagas de la rangée ; les autres ont leur page. */
private const val SAGA_ROW = 24
const val SAGAS = "Sagas"

suspend fun composeUniverses(shelf: Shelf, now: LocalDate = today()): UniverseHub {
    val cards = shelf.read { universes() }
    val followed = shelf.read { watched().take(8).flatMap { universesOf(it.key) }.filter { it.seen < it.count }.map { it.key }.distinct().take(FOLLOWED) }
    val pool = followed.ifEmpty { cards.filter { it.look != null && it.backdrop != null && it.count > 2 }.map { it.key } }
    val sagas = cards.filter { it.kind == UniverseKind.SAGA }
    val shelves = THEMES.map { theme -> theme to cards.filter { it.look?.theme == theme } } + (SAGAS to sagas.take(SAGA_ROW))
    return UniverseHub(
        featured = pool.getOrNull(if (pool.isEmpty()) 0 else Math.floorMod(now.number, pool.size))?.let { shelf.universe(it) },
        brands = cards.filter { it.look != null && it.look.theme == null },
        shelves = shelves.filter { it.second.isNotEmpty() },
        sagas = sagas.size
    )
}

/** Univers dont le nom contient tous les mots cherchés ; ceux qui commencent ainsi d'abord. */
fun findUniverses(cards: List<UniverseCard>, search: String): List<UniverseCard> {
    val wanted = normalize(search)
    val words = wanted.split(' ').filter { it.isNotEmpty() }
    return cards.map { it to normalize(it.name) }.filter { (_, name) -> words.all { it in name } }.sortedByDescending { it.second.startsWith(wanted) }.map { it.first }
}

/** Complète un univers avec les titres que la bibliothèque n'a pas. Sans TMDB, il s'affiche avec les seuls titres possédés. */
suspend fun composeUniverse(key: String, catalog: Catalog, shelf: Shelf): Universe {
    val universe = shelf.universe(key)
    val have = universe.items.map { it.key }.toSet()
    val picked = FRANCHISES.firstOrNull { it.id == universe.franchise }?.titles.orEmpty().filter { it !in have }
    val known = universe.card.collections.mapAsync { id -> orElse(emptyList()) { catalog.collection(id) } }.flatten().map { it.title } +
        picked.mapAsync { orElse(null) { splitKey(it).let { (type, id) -> catalog.details(type, id).title } } }.filterNotNull()
    val dated = known.distinctBy { it.key }.filter { it.date != null }
    // Un titre à vous dont la fiche arrive encore reste affiché parmi les absents, au lieu de disparaître un moment.
    val owned = shelf.read { ownedAmong(dated.map { it.key }, shown = true) }
    val missing = dated.filter { it.key !in owned }.sortedBy { it.date }
    val layout = layoutOf(STORIES[universe.franchise], universe.items, missing, universe.card.name)
    if (layout !is UniverseLayout.Chapters) return universe.copy(missing = missing, layout = layout)
    val chapters = layout.chapters.mapAsync { c ->
        orElse(c) { catalog.details(c.title.type, c.title.id).let { c.copy(art = it.art, runtime = it.runtime) } }
    }
    return universe.copy(missing = missing, layout = layout.copy(chapters = chapters))
}
