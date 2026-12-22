package tv.seance.core

import java.time.LocalDate

/** Rangées par chargement : à peu près un écran. */
private const val BATCH_ROWS = 3
/** Passé ce délai, on rend ce qu'on a trouvé plutôt que de faire attendre un écran plein. */
private const val PATIENCE_MS = 1000
/** Thèmes préparés à la fois ; certains ne donnent rien. */
private const val PARALLEL = 4
private const val PERSON_THEMES = 8
private const val ALIKE_THEMES = 40
/** On puise large, puis on ne mélange que les meilleurs encore à montrer. */
private const val DEPTH = 300
private const val MIX = 50

private val GENRE_ROWS = mapOf(
    MediaType.MOVIE to listOf(
        28 to "Films d’action", 878 to "Films de science-fiction", 27 to "Films d’horreur", 35 to "Comédies", 12 to "Films d’aventure",
        53 to "Thrillers", 14 to "Films fantastiques", 16 to "Films d’animation", 80 to "Films policiers", 18 to "Drames",
        10751 to "Films familiaux", 10749 to "Films romantiques", 9648 to "Films à mystère", 10752 to "Films de guerre",
        36 to "Films historiques", 37 to "Westerns", 10402 to "Films musicaux", 99 to "Documentaires"
    ),
    MediaType.TV to listOf(
        10759 to "Séries d’action et d’aventure", 10765 to "Séries de science-fiction et fantastiques", 80 to "Séries policières",
        35 to "Séries comiques", 18 to "Séries dramatiques", 9648 to "Séries à mystère", 16 to "Séries animées", 10751 to "Séries familiales",
        10762 to "Séries pour enfants", 10768 to "Séries de guerre et de politique", 99 to "Séries documentaires"
    )
)
private val DECADES = 1960..2020 step 10

/** Mots-clés de TMDB, cherchés par leur nom exact. */
private val KEYWORDS = listOf(
    "time travel" to "Voyages dans le temps", "heist" to "Braquages", "dystopia" to "Dystopies", "zombie" to "Zombies",
    "vampire" to "Vampires", "serial killer" to "Tueurs en série", "based on true story" to "Tirés d’une histoire vraie",
    "post-apocalyptic future" to "Après l’apocalypse", "superhero" to "Super-héros", "spy" to "Espions", "boxing" to "Sur le ring",
    "prison" to "Derrière les barreaux", "alien" to "Extraterrestres", "road trip" to "Sur la route", "high school" to "Années lycée",
    "dinosaur" to "Dinosaures", "pirate" to "Pirates", "revenge" to "Vengeances", "martial arts" to "Arts martiaux",
    "haunted house" to "Maisons hantées", "based on novel or book" to "Adaptés d’un livre", "survival" to "Survivre",
    "mafia" to "Mafia", "robot" to "Robots", "magic" to "Magie", "conspiracy" to "Complots"
)
private val LANGUAGES = listOf(
    "fr" to "Cinéma français", "ko" to "Cinéma coréen", "ja" to "Cinéma japonais", "it" to "Cinéma italien",
    "es" to "Cinéma en espagnol", "de" to "Cinéma allemand", "da" to "Cinéma danois", "hi" to "Cinéma indien"
)

private typealias Theme = suspend () -> Row?

/**
 * Rangées suivantes de l'accueil, demandées en arrivant en bas : aucun titre déjà montré (`shown`) n'y revient.
 * Même ordre toute la journée : la position `from` dans la liste des thèmes suffit pour reprendre où l'on en était.
 */
suspend fun composeMore(from: Int, rows: Set<String>, shown: Set<String>, catalog: Catalog, shelf: Shelf, now: LocalDate = today()): MoreRows {
    val day = now.number
    val all = themes(shuffle(bestFilms(shelf), day), day, rows, shown, catalog, shelf)
    val refused = (shown + shelf.read { opinions() }.disliked).toHashSet()
    val ids = rows.toHashSet()
    val found = mutableListOf<Row>()
    var next = from
    val started = System.currentTimeMillis()
    while (next < all.size && found.size < BATCH_ROWS && (found.isEmpty() || System.currentTimeMillis() - started < PATIENCE_MS)) {
        // Un thème sans réponse de TMDB est sauté : les rangées locales continuent.
        val batch = all.drop(next).take(PARALLEL).mapAsync { theme -> orElse(null) { theme() } }
        next += PARALLEL
        for (candidate in batch) {
            if (candidate == null || candidate.id in ids) continue
            val row = withoutRepeats(listOf(candidate), refused).firstOrNull() ?: continue
            ids += row.id
            refused += row.items.map { it.key }
            found += row
        }
    }
    return MoreRows(found, next.takeIf { it < all.size })
}

private fun themes(best: List<Title>, day: Int, rows: Set<String>, shown: Set<String>, catalog: Catalog, shelf: Shelf): List<Theme> {
    fun fresh(titles: List<Title>, seed: Int): List<Title> = shuffle(titles.filter { it.key !in shown }.take(MIX), seed)
    fun genre(type: MediaType, decade: Int? = null): List<Theme> = GENRE_ROWS.getValue(type).map { (id, name) ->
        {
            val pool = shelf.read {
                pick(Pick(type, listOf(id), minVotes = 50, limit = DEPTH, from = decade?.let { "$it-01-01" }, to = decade?.let { "${it + 9}-12-31" }))
            }
            Row("genre-${type.id}-$id-${decade ?: "all"}", decade?.let { "$name des années ${decadeName(it)}" } ?: name, fresh(pool, day + id))
        }
    }
    val keywords: List<Theme> = KEYWORDS.map { (name, heading) ->
        {
            val found = catalog.keyword(name)?.let { catalog.discover(mapOf("with_keywords" to it, "vote_count.gte" to 100), 6) }.orEmpty()
            Row("keyword-$name", heading, fresh(shelf.owned(found), day))
        }
    }
    val languages: List<Theme> = LANGUAGES.map { (code, heading) ->
        {
            val found = catalog.discover(mapOf("with_original_language" to code, "vote_count.gte" to 50), 8)
            Row("language-$code", heading, fresh(shelf.owned(found), day))
        }
    }
    val people: List<Theme> = List(PERSON_THEMES) { i ->
        { portrait(if (i % 2 == 1) Role.DIRECTOR else Role.ACTOR, best.drop(HOME_SEEDS + i * PORTRAIT_SEEDS).take(PORTRAIT_SEEDS), day, catalog, shelf, rows) }
    }
    val alike: List<Theme> = best.takeLast(ALIKE_THEMES).map { title ->
        { Row("alike-${title.key}", "Dans l’esprit de « ${title.title} »", similarTo(title, catalog, shelf)) }
    }
    val kinds = listOf(
        shuffle(genre(MediaType.MOVIE), day), people, shuffle(keywords, day), shuffle(genre(MediaType.TV), day),
        shuffle(DECADES.flatMap { genre(MediaType.MOVIE, it) }, day), shuffle(languages, day), alike
    )
    return (0 until kinds.maxOf { it.size }).flatMap { i -> kinds.mapNotNull { it.getOrNull(i) } }
}
