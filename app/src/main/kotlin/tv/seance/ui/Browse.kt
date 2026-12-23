package tv.seance.ui

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import tv.seance.Layer
import tv.seance.core.Browse
import tv.seance.core.SeanceError
import tv.seance.core.Sort
import tv.seance.core.Title
import tv.seance.core.UniverseCard
import tv.seance.core.UniverseKind
import tv.seance.core.findUniverses
import tv.seance.core.normalize
import tv.seance.core.sortTitle
import tv.seance.message

private const val PAGE = 60

/** Titres chargés par morceaux à mesure qu'on descend. On ne connaît pas la fin d'avance : il en vient tant qu'on descend. */
private class Titles(val query: Browse) {
    val items = mutableStateListOf<Title>()
    /** Connu pour une recherche seulement. */
    var total by mutableStateOf<Int?>(null)
    var wanted by mutableStateOf(PAGE)
    var done by mutableStateOf(false)
    var error by mutableStateOf<SeanceError?>(null)
    var attempt by mutableStateOf(0)
    fun reach(shown: Int) { if (shown + PAGE / 2 > wanted) wanted += PAGE }
    fun retry() {
        error = null
        attempt++
    }
}

@Composable
private fun rememberTitles(query: Browse): Titles {
    val shelf = LocalApp.current.library.shelf
    val titles = remember(query) { Titles(query) }
    LaunchedEffect(titles, titles.wanted, titles.attempt) {
        try {
            while (titles.items.size < titles.wanted && !titles.done) {
                val found = shelf.browse(query.copy(offset = titles.items.size, limit = PAGE))
                val known = titles.items.map { it.key }.toSet()
                titles.items += found.items.filter { it.key !in known }
                titles.done = if (query.whole) !found.more && found.items.size < PAGE else titles.items.size >= found.total || found.items.isEmpty()
                titles.total = found.total
                if (found.items.isEmpty()) break
            }
        } catch (error: SeanceError) {
            titles.error = error
        }
    }
    return titles
}

private val SORTS = listOf(Sort.POPULARITY to "Populaires", Sort.DATE to "Récents", Sort.RATING to "Mieux notés")

/** Tout un genre : le tri en haut, et le nom du titre choisi toujours lisible au même endroit. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun GridScreen(layer: Layer.Grid) {
    var sort by remember { mutableStateOf(Sort.POPULARITY) }
    val list = rememberTitles(remember(sort) { Browse(layer.type, layer.genre, sort, whole = true) })
    val titles = list.items
    var chosen by remember { mutableStateOf<Title?>(null) }
    val density = LocalDensity.current
    val pinned = remember(density) { Pinned(with(density) { 12.dp.toPx() }) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = Edge, end = Edge, top = EdgeY), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Column(Modifier.weight(1f).height(56.dp)) {
                T(chosen?.title ?: layer.name, Type.title, lines = 1)
                T(chosen?.let { facts(it, null) } ?: "", Type.strong, color = Muted, lines = 1)
            }
            Row(Modifier.focusRestorer().focusGroup(), Arrangement.spacedBy(8.dp)) {
                SORTS.forEach { (value, label) -> Button(label, { sort = value }, lit = sort == value, initial = value == sort, onFocus = { chosen = null }) }
            }
        }
        if (titles.isEmpty()) return@Column when {
            list.error != null -> Message(Scenes.broken, "La liste n’a pas pu s’afficher", message(list.error!!), "Réessayer", list::retry)
            list.total != null -> Message(Scenes.nothing, "Rien dans ce genre", "Vos films et séries n’en contiennent pas pour l’instant.")
            else -> Waiting()
        }
        CompositionLocalProvider(LocalBringIntoViewSpec provides pinned) {
            LazyVerticalGrid(GridCells.Fixed(7), Modifier.fillMaxSize().padding(top = 16.dp).focusRestorer().focusGroup(), rememberLazyGridState(), PaddingValues(Edge, 12.dp, Edge, 60.dp), verticalArrangement = Arrangement.spacedBy(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                items(titles.size, { titles[it].key }) { i ->
                    LaunchedEffect(i, list) { list.reach(i) }
                    PosterTile(titles[i], Modifier, onFocus = { chosen = titles[i] })
                }
            }
        }
    }
}

/** Toutes les sagas : le nom et le compte de celle qu'on regarde restent lisibles en haut. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SagasScreen() {
    val shelf = LocalApp.current.library.shelf
    var known by remember { mutableStateOf<List<UniverseCard>?>(null) }
    LaunchedEffect(Unit) { known = shelf.read { universes() }.filter { it.kind == UniverseKind.SAGA } }
    val all = known ?: return Waiting()
    var byName by remember { mutableStateOf(false) }
    val sagas = remember(all, byName) { if (byName) all.sortedBy { sortTitle(it.name) } else all }
    var chosen by remember { mutableStateOf<UniverseCard?>(null) }
    val density = LocalDensity.current
    val pinned = remember(density) { Pinned(with(density) { 12.dp.toPx() }) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = Edge, end = Edge, top = EdgeY), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Column(Modifier.weight(1f).height(56.dp)) {
                T(chosen?.name ?: "Toutes les sagas", Type.title, lines = 1)
                T(chosen?.let(::worldFacts) ?: plural(all.size, "saga"), Type.strong, color = Muted, lines = 1)
            }
            Row(Modifier.focusRestorer().focusGroup(), Arrangement.spacedBy(8.dp)) {
                listOf(false to "Les plus connues", true to "De A à Z").forEach { (value, label) -> Button(label, { byName = value }, lit = byName == value, initial = value == byName, onFocus = { chosen = null }) }
            }
        }
        CompositionLocalProvider(LocalBringIntoViewSpec provides pinned) {
            // Un autre ordre se lit depuis le début.
            val grid = remember(byName) { LazyGridState() }
            LazyVerticalGrid(GridCells.Fixed(4), Modifier.fillMaxSize().padding(top = 16.dp).focusRestorer().focusGroup(), grid, PaddingValues(Edge, 12.dp, Edge, 60.dp), verticalArrangement = Arrangement.spacedBy(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                items(sagas.size, { sagas[it].key }) { i -> WorldTile(sagas[i], Modifier, false) { chosen = sagas[i] } }
            }
        }
    }
}

private val KEYS = "abcdefghijklmnopqrstuvwxyz0123456789"

/** Clavier dans l'ordre alphabétique : au plus cinq appuis d'une lettre à l'autre, et les résultats restent visibles. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SearchScreen() {
    val app = LocalApp.current
    val context = LocalContext.current
    var text by rememberSaveable { mutableStateOf("") }
    var settled by remember { mutableStateOf(text) }
    LaunchedEffect(text) {
        delay(250)
        settled = text
    }
    val status by app.library.status.collectAsState()
    val voice = remember { Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM).putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fr-FR") }
    val canSpeak = remember { voice.resolveActivity(context.packageManager) != null }
    val listen = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { text = it.lowercase() }
    }
    val list = rememberTitles(remember(settled) { Browse(search = settled, limit = PAGE) })
    val titles = list.items
    val total = list.total
    var universes by remember { mutableStateOf<List<UniverseCard>>(emptyList()) }
    LaunchedEffect(settled) {
        universes = if (normalize(settled).length < 2) emptyList() else findUniverses(app.library.shelf.read { universes() }, settled).take(3)
    }

    Row(
        Modifier.fillMaxSize().padding(start = Start, top = EdgeY).onPreviewKeyEvent { event ->
            // Un vrai clavier, ou celui du téléphone, écrit directement.
            val native = event.nativeKeyEvent
            val char = native.unicodeChar.toChar()
            when {
                native.action != android.view.KeyEvent.ACTION_DOWN -> false
                native.keyCode == android.view.KeyEvent.KEYCODE_DEL -> { text = text.dropLast(1); true }
                char.isLetterOrDigit() || char == ' ' && text.isNotEmpty() -> { text += char.lowercase(); true }
                else -> false
            }
        }
    ) {
        Column(Modifier.width(258.dp).focusRestorer().focusGroup()) {
            Box(Modifier.fillMaxWidth().height(48.dp), Alignment.CenterStart) {
                T(text.ifEmpty { "Film, série ou univers" }, if (text.isEmpty()) Type.body else Type.title, color = if (text.isEmpty()) Muted else Ink, lines = 1)
            }
            Box(Modifier.fillMaxWidth().height(2.dp).background(Lamp))
            KEYS.chunked(6).forEachIndexed { r, row ->
                Row(Modifier.padding(top = if (r == 0) 14.dp else 4.dp), Arrangement.spacedBy(4.dp)) {
                    row.forEachIndexed { c, key -> Key(key.uppercase(), { text += key }, Modifier.size(39.dp), initial = r == 0 && c == 0) }
                }
            }
            Row(Modifier.padding(top = 4.dp), Arrangement.spacedBy(4.dp)) {
                Key("Espace", { if (text.isNotEmpty() && !text.endsWith(' ')) text += ' ' }, Modifier.width(82.dp).height(39.dp))
                Key("Effacer", { text = text.dropLast(1) }, Modifier.width(82.dp).height(39.dp), onLongClick = { text = "" })
                if (canSpeak) Key("Parler", { runCatching { listen.launch(voice) } }, Modifier.width(82.dp).height(39.dp))
                else Key("Vider", { text = "" }, Modifier.width(82.dp).height(39.dp))
            }
        }
        Column(Modifier.weight(1f).padding(start = 32.dp)) {
            T(if (settled.isEmpty()) "Les plus populaires" else if (total == null) "Recherche…" else plural(total, "résultat"), Type.heading, Modifier.height(36.dp), lines = 1)
            if (total == 0 && universes.isEmpty()) {
                Column(Modifier.fillMaxSize().padding(end = Edge, bottom = 80.dp), Arrangement.Center, Alignment.CenterHorizontally) {
                    Hall(120.dp, scene = Scenes.nothing)
                    T("Rien à ce nom", Type.heading, Modifier.padding(top = 14.dp))
                    T(if (status?.activity != null) "Vos films et séries arrivent encore." else "Essayez quelques lettres seulement, ou le titre original.", color = Muted)
                }
                return@Column
            }
            val density = LocalDensity.current
            val pinned = remember(density) { Pinned(with(density) { 12.dp.toPx() }) }
            if (universes.isNotEmpty()) Row(Modifier.padding(start = 6.dp, top = 6.dp, bottom = 10.dp).focusRestorer().focusGroup(), Arrangement.spacedBy(14.dp)) {
                universes.forEach { WorldTile(it, Modifier.width(150.dp), false) {} }
            }
            CompositionLocalProvider(LocalBringIntoViewSpec provides pinned) {
                LazyVerticalGrid(GridCells.Fixed(5), Modifier.fillMaxSize().focusRestorer().focusGroup(), contentPadding = PaddingValues(6.dp, 12.dp, Edge, 60.dp), verticalArrangement = Arrangement.spacedBy(14.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    items(titles.size, { titles[it].key }) { i ->
                        LaunchedEffect(i, list) { list.reach(i) }
                        PosterTile(titles[i], Modifier)
                    }
                }
            }
        }
    }
}

@Composable
private fun Key(label: String, onClick: () -> Unit, modifier: Modifier, initial: Boolean = false, onLongClick: (() -> Unit)? = null) =
    Tile(onClick, modifier, label, ring = Color.Transparent, initial = initial, onLongClick = onLongClick, align = Alignment.Center) { focused ->
        Box(Modifier.fillMaxSize().background(if (focused) Lamp else Panel), Alignment.Center) { T(label, if (label.length == 1) Type.heading else Type.small, color = if (focused) LampInk else Ink) }
    }
