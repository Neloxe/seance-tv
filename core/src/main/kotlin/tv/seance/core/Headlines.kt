package tv.seance.core

import java.time.LocalDate

private const val COUNT = 5
/** On tourne parmi les premiers de chaque source : la une change chaque jour. */
private const val ROTATION = 10
private const val MIN_RATING = 6.5

private class Source(val reason: String, val titles: List<Title>)

/**
 * Titres présentés en grand. Chaque source en donne un à tour de rôle, en commençant par vos goûts ;
 * ce que vous avez commencé, vu ou refusé n'y figure jamais.
 */
suspend fun composeHeadlines(
    type: MediaType?, trending: List<Title>, season: Pair<String, List<Title>>?, catalog: Catalog, shelf: Shelf, now: LocalDate
): List<Headline> {
    val day = now.number
    val types = type?.let(::listOf) ?: MediaType.entries
    val today = now.toString()
    val lastYear = now.minusDays(400).toString()
    val opinions = shelf.read { opinions() }
    val watched = shelf.read { watched() }
    val recent = shelf.read { types.flatMap { pick(Pick(it, from = lastYear, to = today, minRating = 6.8, minVotes = 100, limit = 30)) } }
    val acclaimed = shelf.read { types.flatMap { pick(Pick(it, to = lastYear, minRating = 7.6, minVotes = 1000, limit = 30)) } }

    val liked = opinions.liked.map { it.key }.toSet()
    val seeds = (opinions.liked + watched).distinctBy { it.key }.filter { it.key !in opinions.disliked }
    val tastes = shuffle(seeds.take(6), day).take(2).mapAsync { seed ->
        val alike = shelf.read { alike(seed.type, seed.id, ROTATION) }
        // Sans TMDB, restent les titres possédés de mêmes genres.
        Source("Parce que vous avez ${if (seed.key in liked) "aimé" else "regardé"} « ${seed.title} »", orElse(alike) { similarTo(seed, catalog, shelf) })
    }

    val listed = opinions.listed.map { it.key }.toSet()
    val used = (opinions.disliked + watched.map { it.key }).toHashSet()
    fun usable(t: Title): Boolean =
        t.backdrop != null && t.overview.isNotEmpty() && t.date != null && t.date <= today && (type == null || t.type == type) && t.key !in used
    fun queue(titles: List<Title>, quality: Double = MIN_RATING): List<Title> =
        shuffle(titles.filter { usable(it) && it.key !in listed && (it.rating ?: 0.0) >= quality }.take(ROTATION), day)

    val chosen = mutableListOf<Headline>()
    fun take(from: List<Source>) {
        do {
            var left = false
            for (source in from) {
                val title = source.titles.firstOrNull { it.key !in used }
                if (title == null || chosen.size == COUNT) continue
                used += title.key
                chosen += Headline(title, source.reason)
                left = true
            }
        } while (left)
    }
    take(listOfNotNull(
        tastes.getOrNull(0)?.let { Source(it.reason, queue(it.titles)) },
        Source("Sorti récemment et bien noté", queue(recent)),
        Source("Dans votre liste", shuffle(opinions.listed.filter(::usable), day)),
        tastes.getOrNull(1)?.let { Source(it.reason, queue(it.titles)) },
        season?.let { Source(it.first, queue(it.second)) },
        Source("Tendance de la semaine", queue(trending, 7.0)),
        Source("Très bien noté", queue(acclaimed))
    ))
    // Petite bibliothèque : on complète avec ce qu'il y a, sans exigence de note.
    if (chosen.size < COUNT) take(listOf(Source("Dans votre bibliothèque", shelf.read { browse(Browse(type, limit = 40)) }.items.filter(::usable))))
    return chosen
}
