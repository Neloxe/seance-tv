package tv.seance.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import tv.seance.Layer
import tv.seance.core.MediaType
import tv.seance.core.PlayTarget
import tv.seance.core.SAGAS
import tv.seance.core.SeanceError
import tv.seance.core.Seen
import tv.seance.core.Title
import tv.seance.core.Universe
import tv.seance.core.UniverseCard
import tv.seance.core.UniverseLayout
import tv.seance.core.composeUniverse
import tv.seance.core.sized
import tv.seance.core.today
import tv.seance.message

fun worldFacts(card: UniverseCard): String = card.films?.let { (owned, total) -> "$owned films sur $total" }
    ?: listOfNotNull(plural(card.count, "titre"), if (card.seen == 0) null else if (card.seen == card.count) "tout est vu" else plural(card.seen, "vu")).joinToString("  ·  ")

/** « 8 films et 3 séries, 2 vus » */
fun worldSummary(u: Universe): String {
    val series = u.items.count { it.type == MediaType.TV }
    val films = u.items.size - series
    val owned = listOfNotNull(if (films > 0) plural(films, "film") else null, if (series > 0) plural(series, "série") else null).joinToString(" et ")
    return if (u.card.seen == 0) owned else "$owned, ${if (u.card.seen == u.items.size) "tout est vu" else plural(u.card.seen, "vu")}"
}

@Composable
fun WorldTitle(card: UniverseCard, height: Int) = LogoOr(card.look?.logo?.src, card.look?.logo, Modifier.widthIn(max = 340.dp).height(height.dp), Alignment.BottomStart) {
    T(card.name, Type.hero.copy(fontFamily = LocalSkin.current.font), lines = 2)
}

@Composable
fun WorldProgress(card: UniverseCard, modifier: Modifier) {
    if (card.seen > 0) ProgressLine(card.seen.toFloat() / card.count, modifier.width(200.dp))
}

@Composable
fun WorldTile(card: UniverseCard, modifier: Modifier, initial: Boolean, onFocus: () -> Unit) {
    val state = LocalApp.current.state
    val tint = card.look?.let { Color(android.graphics.Color.parseColor(it.color)) } ?: Line
    Tile({ state.push(Layer.Universe(card)) }, modifier.aspectRatio(16 / 9f), "${card.name}, ${worldFacts(card)}", initial = initial, onFocus = onFocus) {
        Box(Modifier.fillMaxSize().background(tint))
        AsyncImage(card.backdrop?.sized("w780"), null, Modifier.fillMaxSize().alpha(0.34f), contentScale = ContentScale.Crop, colorFilter = if (card.look == null) null else Grey)
        Box(Modifier.align(Alignment.Center).padding(12.dp)) {
            LogoOr(card.look?.logo?.src, card.look?.logo, Modifier.width(156.dp).height(66.dp), Alignment.Center) {
                T(card.name, Type.heading, lines = 2, align = TextAlign.Center)
            }
        }
        if (card.seen > 0) ProgressLine(card.seen.toFloat() / card.count, Modifier.align(Alignment.BottomStart).padding(8.dp, 6.dp))
    }
}

@Composable
fun UniversesScreen() {
    val state = LocalApp.current.state
    val hub = settled(state.universes.value) { it.brands.size + it.shelves.sumOf { s -> s.second.size } < 5 }
    if (hub == null) {
        state.universes.error?.let { return Message(Scenes.broken, "Les univers n’ont pas pu s’afficher", message(it), "Réessayer") { state.universes.reload() } }
        return Waiting()
    }
    if (hub.brands.isEmpty() && hub.shelves.isEmpty()) return Message(Scenes.nothing, "Pas encore d’univers", "Une saga apparaît ici dès que vous possédez trois de ses films.")
    val bands = remember(hub) {
        buildList {
            hub.featured?.let { featured ->
                val others = hub.brands.filter { it.key != featured.card.key }
                add(Band("marques", "Les grands univers", (listOf(featured.card) + others).map { Cell.World(it) }))
            } ?: add(Band("marques", "Les grands univers", hub.brands.map { Cell.World(it) }))
            hub.shelves.forEach { (heading, cards) ->
                // En tête : au bout de la rangée, il faudrait la parcourir en entier.
                val more = if (heading == SAGAS && hub.sagas > cards.size) listOf(Cell.Link("sagas", "Toutes les sagas", detail = plural(hub.sagas, "saga")) { state.push(Layer.Sagas()) }) else emptyList()
                add(Band(heading, heading, more + cards.map { Cell.World(it) }))
            }
        }.filter { it.cells.isNotEmpty() }
    }
    key(hub) { Stage(bands) }
}

@Composable
fun UniverseScreen(card: UniverseCard) {
    val app = LocalApp.current
    val state = app.state
    val active = LocalActive.current
    var universe by remember { mutableStateOf<Universe?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableStateOf(0) }
    val revision = app.library.status.collectAsState().value?.revision
    // Relu en revenant d'une lecture : « vu » et « Continuer » ont pu changer. Ou quand d'autres titres ont été reconnus.
    LaunchedEffect(active, attempt, revision) {
        if (active) try {
            universe = composeUniverse(card.key, app.catalog!!, app.library.shelf)
            error = null
        } catch (failure: SeanceError) {
            error = message(failure.failure)
        }
    }
    val u = universe ?: return if (error != null) Message(Scenes.broken, "Cet univers n’est plus disponible", error!!, "Réessayer") { attempt++ } else Waiting()
    val skin = remember(card.key) { skinOf(card.look, u.franchise) }
    val bands = remember(u) { bandsOf(u, state) }
    CompositionLocalProvider(LocalSkin provides skin) { Stage(bands, cover = u) }
}

private fun bandsOf(u: Universe, state: tv.seance.AppState): List<Band> {
    val missing = u.missing.map { it.key }.toSet()
    val today = today().toString()
    fun absent(t: Title): String? = if (t.key !in missing) null else if (t.date!! > today) "À venir" else "Absent"
    fun release(t: Title): String = "${if (t.date!! > today) "Sort" else "Sorti"} le ${formatDate(t.date!!)}, absent de votre bibliothèque"
    fun poster(t: Title, reason: String?, era: String? = null, span: Int = 1) = Cell.Poster(
        t, if (absent(t) != null) release(t) else reason, when (u.states[t.key]) { Seen.SEEN -> "vu"; Seen.STARTED -> "en cours"; null -> null }, absent(t), era, span
    )
    // Quand il manque plus de titres qu'il n'y en a, ils noieraient les autres.
    val all = (if (missing.size > u.items.size) u.items else u.items + u.missing).sortedBy { it.date ?: "9999" }
    val films = all.filter { it.type == MediaType.MOVIE }
    val series = all.filter { it.type == MediaType.TV }
    return buildList {
        u.next?.let { next ->
            val code = if (next.season > 0) ", S${next.season} É${next.episode}" else ""
            add(Band("suite", if (u.states.isEmpty()) "Par où commencer" else "La suite", listOf(Cell.Link("suite", "${if (u.states.isEmpty()) "Commencer" else "Continuer"} : ${next.title.title}$code", true) {
                if (next.title.type == MediaType.TV && next.season == 0) state.play(next.title)
                else state.push(Layer.Play(PlayTarget(next.title.type, next.title.id, next.season, next.episode), null))
            })))
        }
        when (val layout = u.layout) {
            is UniverseLayout.Timeline -> {
                add(Band("frise", "Chronologie", layout.eras.flatMap { era -> era.items.mapIndexed { i, t -> poster(t, era.name, if (i == 0) era.name else "", era.items.size) } }))
                add(Band("sortie", "Ordre de sortie", all.map { poster(it, null) }))
                layout.views.forEach { v -> add(Band("vue-${v.name}", v.name, v.items.map { poster(it, null) })) }
            }
            is UniverseLayout.Eras -> layout.eras.forEach { era -> add(Band("ère-${era.name}", era.name, era.items.map { poster(it, era.detail.ifEmpty { null }) })) }
            is UniverseLayout.Chapters -> {
                add(Band("chapitres", layout.heading, layout.chapters.map { c ->
                    val gone = c.title.key in missing
                    Cell.Panel(c.title, c.name, c.mark, c.part, c.art, if (gone) release(c.title) else c.name, gone)
                }))
                layout.groups.forEach { g -> add(Band("groupe-${g.name}", g.name, g.items.map { poster(it, null) })) }
            }
            null -> {
                add(Band("films", "Films, par ordre de sortie", films.map { poster(it, null) }))
                add(Band("series", "Séries, par ordre de sortie", series.map { poster(it, null) }))
            }
        }
    }.filter { it.cells.isNotEmpty() }
}
