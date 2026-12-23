package tv.seance.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import tv.seance.Layer
import tv.seance.Loader
import tv.seance.core.ContinueItem
import tv.seance.core.GENRES
import tv.seance.core.Headline
import tv.seance.core.MatchStatus
import tv.seance.core.MediaType
import tv.seance.core.PlayTarget
import tv.seance.core.Row
import tv.seance.message

private fun headlines(list: List<Headline>): List<Band> =
    if (list.isEmpty()) emptyList() else listOf(Band("une", "À la une", list.map { Cell.Wide(it.title, it.reason, it.reason) }))

private fun posters(row: Row): Band = Band(row.id, row.heading, row.items.map { Cell.Poster(it) })

private fun caption(item: ContinueItem): String {
    val code = "S${item.season} É${item.episode}"
    if (item.arrived > 1) return "${item.arrived} nouveaux épisodes"
    if (item.arrived == 1) return "Nouvel épisode : $code"
    val left = item.progress?.let(::formatLeft) ?: "Épisode suivant"
    return if (item.title.type == MediaType.TV) "$code · $left" else left
}

/** Reprendre et Nouveaux épisodes lancent la lecture d'un seul appui. */
@Composable
private fun resume(items: List<ContinueItem>, reason: String): List<Cell> {
    val state = LocalApp.current.state
    return items.map { item ->
        Cell.Wide(item.title, caption(item), reason, item.progress, onClick = { state.push(Layer.Play(PlayTarget(item.title.type, item.title.id, item.season, item.episode), null)) })
    }
}

/**
 * Une page recomposée n'en remplace pas une autre sous les doigts : elle attend que le menu soit ouvert,
 * que l'on revienne dans la rubrique, ou que la première, presque vide, ne soit plus parcourue.
 */
@Composable
fun <T : Any> settled(latest: T?, thin: (T) -> Boolean): T? {
    val state = LocalApp.current.state
    val memory = LocalMemory.current
    var shown by remember { mutableStateOf(latest) }
    LaunchedEffect(latest, state.menuOpen) {
        if (latest == null || latest === shown) return@LaunchedEffect
        val now = shown
        if (now != null && !state.menuOpen) {
            if (!thin(now)) return@LaunchedEffect
            while (System.currentTimeMillis() - memory.moved < 4000) delay(500)
        }
        if (now != null && !state.menuOpen) memory.lose()
        shown = latest
    }
    return shown
}

@Composable
fun HomeScreen() {
    val app = LocalApp.current
    val state = app.state
    val feed = settled(state.home.value) { it.page.rows.size < 5 }
    SideEffect { state.shown = feed }
    if (feed == null || feed.page.rows.isEmpty()) return Empty(state.home, feed != null)
    val page = feed.page
    val resume = resume(page.resume, "Reprendre")
    val fresh = resume(page.fresh, "Nouvel épisode")
    val bands = remember(page, feed.more) {
        buildList {
            // Ce qu'on a commencé passe avant tout le reste : c'est le geste le plus fréquent devant une télé.
            if (resume.isNotEmpty()) add(Band("reprendre", "Reprendre", resume))
            addAll(headlines(page.headlines))
            if (fresh.isNotEmpty()) add(Band("episodes", "Nouveaux épisodes", fresh))
            addAll(page.rows.take(3).map(::posters))
            if (page.universes.isNotEmpty()) add(Band("univers", "Vos univers", page.universes.map { Cell.World(it) }))
            addAll(page.rows.drop(3).map(::posters))
            if (page.sagas.isNotEmpty()) add(Band("sagas", "Sagas presque complètes", page.sagas.map { Cell.World(it, "${it.films!!.first} films sur ${it.films!!.second}") }))
            addAll(feed.more.map(::posters))
        }
    }
    key(feed) { Stage(bands, { state.loadMore(feed) }) }
}

@Composable
fun TypeScreen(type: MediaType) {
    val app = LocalApp.current
    val state = app.state
    val loader = if (type == MediaType.MOVIE) state.movies else state.series
    val feed = settled(loader.value) { it.page.rows.size < 5 }
    SideEffect { state.shown = feed }
    if (feed == null || feed.page.rows.isEmpty()) return Empty(loader, feed != null)
    val page = feed.page
    val bands = remember(page) {
        val all = Cell.Link("tout", if (type == MediaType.MOVIE) "Tous les films" else "Toutes les séries") { state.push(Layer.Grid(type, null, if (type == MediaType.MOVIE) "Tous les films" else "Toutes les séries")) }
        val genres = page.rows.mapNotNull { row -> row.genre?.let { id -> Cell.Link("genre-$id", row.heading) { state.push(Layer.Grid(type, id, row.heading)) } } }
        headlines(page.headlines) + Band("genres", "Parcourir par genre", listOf(all) + genres) + page.rows.map { row ->
            Band(row.id, row.heading, row.items.map { Cell.Poster(it) } + Cell.Link("suite-${row.id}", "Tout voir") { state.push(if (row.genre != null) Layer.Grid(type, row.genre, row.heading) else Layer.Grid(type, null, "Tous les films", tv.seance.core.Sort.DATE)) })
        }
    }
    key(feed) { Stage(bands) }
}

/** Rien à montrer : chargement, panne, ou identification qui commence à peine. */
@Composable
private fun Empty(loader: Loader<*>, loaded: Boolean) {
    val status by LocalApp.current.library.status.collectAsState()
    val error = loader.error ?: status?.error?.takeIf { status?.counts?.get(MatchStatus.MATCHED) == 0 }
    val app = LocalApp.current
    when {
        error != null -> Message(Scenes.broken, "La page n’a pas pu s’afficher", message(error), "Réessayer") {
            app.library.resume()
            loader.reload()
        }
        status?.activity != null -> Message(Scenes.arriving, "Vos films et séries arrivent", "Les premiers s’affichent dans un instant. ${progress(status!!)}.")
        loaded -> Message(Scenes.nothing, "Rien à montrer pour l’instant", "Aucun titre d’ici n’a été reconnu. Certains sont peut-être à vérifier dans les réglages.")
        else -> Waiting()
    }
}
