@file:OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)

package tv.seance.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.request.transformations
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import tv.seance.core.Details
import tv.seance.core.Progress
import tv.seance.core.Title
import tv.seance.core.Universe
import tv.seance.core.UniverseCard
import tv.seance.core.UniverseLogo
import tv.seance.core.sized

/** Ce qu'une rangée peut contenir. */
sealed interface Cell {
    val key: String

    class Poster(
        val title: Title, val reason: String? = null,
        /** « vu », « en cours ». */
        val note: String? = null,
        /** Titre qui manque à la bibliothèque : « Absent », « À venir ». Il tient sa place, en grisé. */
        val absent: String? = null,
        /** Époque qui commence à ce titre, sur une frise ; vide au milieu d'une époque. */
        val era: String? = null,
        /** Nombre de titres de cette époque. */
        val span: Int = 1
    ) : Cell {
        override val key get() = title.key
    }
    /** Panneau numéroté. */
    class Panel(val title: Title, val name: String, val mark: String, val part: String?, val art: String?, val reason: String?, val absent: Boolean) : Cell {
        override val key get() = title.key
    }
    /** Image en largeur, avec sa légende et l'avancement. */
    class Wide(val title: Title, val caption: String, val reason: String?, val progress: Progress? = null, val image: String? = title.backdrop, val heading: String = title.title, val onClick: (() -> Unit)? = null, override val key: String = title.key) : Cell
    class World(val card: UniverseCard, val caption: String? = null) : Cell {
        override val key get() = card.key
    }
    class Link(
        override val key: String, val label: String, val primary: Boolean = false,
        /** Ce que contient la page ouverte ; le haut de l'écran l'annonce alors. */
        val detail: String? = null, val onClick: () -> Unit
    ) : Cell
}

class Band(val id: String, val heading: String, val cells: List<Cell>)

/** Ce que montre le haut de l'écran. */
private fun shownBy(cell: Cell): Shown? = when (cell) {
    is Cell.Poster -> Shown.OfTitle(cell.title, cell.reason)
    is Cell.Wide -> Shown.OfTitle(cell.title, cell.reason)
    is Cell.World -> Shown.OfWorld(cell.card)
    is Cell.Panel -> Shown.OfTitle(cell.title, cell.reason)
    is Cell.Link -> cell.detail?.let { Shown.OfPage(cell.label, it) }
}

private sealed interface Shown {
    data class OfTitle(val title: Title, val reason: String?) : Shown
    data class OfPage(val name: String, val detail: String) : Shown
    data class OfWorld(val card: UniverseCard, val summary: String? = null) : Shown
}

@Composable
fun Picture(url: String?, modifier: Modifier = Modifier, scale: ContentScale = ContentScale.Crop, fade: Boolean = true, onState: ((AsyncImagePainter.State) -> Unit)? = null) = AsyncImage(
    ImageRequest.Builder(LocalContext.current).data(url).crossfade(if (fade) 200 else 0).build(), null, modifier, contentScale = scale, onState = onState
)

/** Titre stylisé fourni par TMDB, ou le texte s'il n'y en a pas. */
@Composable
fun TitleLogo(title: String, logo: String?, modifier: Modifier = Modifier) = LogoOr(logo, null, modifier.widthIn(max = 320.dp).height(88.dp), Alignment.BottomStart) {
    T(title, Type.hero.copy(fontFamily = LocalSkin.current.font), modifier.widthIn(max = 460.dp), lines = 2)
}

@Composable
fun LogoOr(src: String?, shape: UniverseLogo?, modifier: Modifier, alignment: Alignment, fallback: @Composable () -> Unit) {
    var failed by remember(src) { mutableStateOf(false) }
    if (src == null || failed) return fallback()
    val request = ImageRequest.Builder(LocalContext.current).data(src).transformations(LogoShape(shape)).crossfade(150).build()
    AsyncImage(request, null, modifier, onError = { failed = true }, alignment = alignment, contentScale = ContentScale.Fit)
}

/** Image de fond : elle se perd dans la nuit à gauche et en bas. La bande-annonce prend sa place, sans changer le cadre. */
@Composable
fun BoxScope.Backdrop(url: String?, modifier: Modifier, trailer: String?, onEnd: () -> Unit = {}) {
    var playing by remember(trailer) { mutableStateOf(false) }
    val veil by animateFloatAsState(if (playing) 0f else 1f, tween(500), label = "fondu")
    // Le fondu finit là où finit l'image de la bande-annonce : sa bande noire du bas se perd dans la nuit.
    var bottom by remember(trailer) { mutableFloatStateOf(1f) }
    val end by animateFloatAsState(if (playing) bottom else 1f, tween(500), label = "fin de l'image")
    Box(
        modifier.align(Alignment.TopEnd).drawWithContent {
            drawContent()
            drawRect(Brush.horizontalGradient(0f to Night, 0.45f to Night.copy(alpha = 0.45f), 0.75f to Color.Transparent))
            drawRect(Brush.verticalGradient(0.45f * end to Color.Transparent, (if (end < 1f) 0.99f * end else 1f) to Night, 1f to Night))
        }
    ) {
        if (trailer != null) TrailerView(trailer, Modifier.fillMaxSize(), onPlaying = { playing = true }, onEnd = onEnd, onFraming = { bottom = it.coerceIn(0.5f, 1f) })
        Crossfade(url, Modifier.alpha(veil), tween(350), "image") { Picture(it, Modifier.fillMaxSize(), fade = true) }
    }
}

/**
 * Écran d'accueil d'une rubrique : en haut le titre choisi, en grand ; en bas les rangées. La rangée active
 * reste à la même hauteur et la tuile active au même bord : seul le contenu défile.
 */
@Composable
fun Stage(
    bands: List<Band>, onEnd: () -> Unit = {},
    /** Univers dont c'est la page : montré tant qu'aucun titre n'est choisi. */
    cover: Universe? = null
) {
    val app = LocalApp.current
    val state = app.state
    val density = LocalDensity.current
    val active = LocalActive.current
    val skin = LocalSkin.current
    // Le premier titre tient le haut de la page tant que le choix est encore dans le menu.
    val home = remember(cover, bands.firstOrNull()?.id) { cover?.let { Shown.OfWorld(it.card, worldSummary(it)) } ?: bands.firstOrNull()?.cells?.firstNotNullOfOrNull(::shownBy) }
    var target by remember { mutableStateOf<Shown?>(home) }
    var shown by remember { mutableStateOf<Pair<Shown, Details?>?>(null) }
    var trailer by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(target, active, state.menuOpen) {
        trailer = null
        val wanted = target ?: return@LaunchedEffect
        // En parcourant vite, on n'affiche que l'endroit où l'on s'arrête.
        delay(if (shown == null) 0 else 160)
        if (wanted !is Shown.OfTitle) {
            shown = wanted to null
            return@LaunchedEffect
        }
        var details: Details? = null
        val loading = launch { details = state.details(wanted.title) }
        // Le logo arrive le plus souvent à temps : le titre ne change alors pas d'allure sous les yeux.
        withTimeoutOrNull(450) { loading.join() }
        shown = wanted to details
        loading.join()
        shown = wanted to details
        val key = details?.trailerKey ?: return@LaunchedEffect
        if (!app.settings.trailers || !active || state.menuOpen) return@LaunchedEffect
        delay(2200)
        trailer = key
    }

    val list = rememberPageList()
    val memory = LocalMemory.current
    val nearEnd by remember(bands.size) { derivedStateOf { (list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= bands.size - 3 } }
    LaunchedEffect(nearEnd, bands.size) { if (nearEnd) onEnd() }

    Box(Modifier.fillMaxSize()) {
        val now = shown
        val image = when (val s = now?.first) {
            is Shown.OfTitle -> s.title.backdrop
            is Shown.OfWorld -> s.card.backdrop
            is Shown.OfPage, null -> null
        }
        Backdrop(image, Modifier.width(640.dp).height(360.dp), trailer) { trailer = null }
        Aura(skin, Modifier.fillMaxWidth().height(360.dp))
        if (now != null) Crossfade(now, animationSpec = tween(220), label = "titre", modifier = Modifier.padding(start = Start, top = EdgeY + 10.dp).height(222.dp).width(480.dp)) { (what, details) ->
            Column(Modifier.fillMaxSize(), Arrangement.Bottom) {
                when (what) {
                    is Shown.OfTitle -> {
                        what.reason?.let { T(it, Type.small.copy(fontWeight = Type.strong.fontWeight), Modifier.padding(bottom = 8.dp), LocalSkin.current.accent, 1) }
                        TitleLogo(what.title.title, details?.logo)
                        T(facts(what.title, details), Type.strong.copy(fontSize = Type.small.fontSize), Modifier.padding(top = 10.dp), lines = 1)
                        T(what.title.overview, Type.body, Modifier.padding(top = 6.dp).heightIn(min = 63.dp), Muted, 3)
                    }
                    is Shown.OfPage -> {
                        T(what.name, Type.hero, lines = 2)
                        T(what.detail, Type.strong, Modifier.padding(top = 12.dp), lines = 1)
                    }
                    is Shown.OfWorld -> {
                        WorldTitle(what.card, 92)
                        T(what.summary ?: worldFacts(what.card), Type.strong, Modifier.padding(top = 12.dp), lines = 1)
                        WorldProgress(what.card, Modifier.padding(top = 10.dp, bottom = 30.dp))
                    }
                }
            }
        }
        // Une rangée : son titre, puis ses tuiles. La suivante dépasse, pour qu'on sache qu'il y en a d'autres.
        val pinned = remember(density) { Pinned(with(density) { HEADING.toPx() }) }
        CompositionLocalProvider(LocalBringIntoViewSpec provides pinned) {
            LazyColumn(Modifier.fillMaxWidth().padding(top = 272.dp).fillMaxHeight(), list, contentPadding = PaddingValues(bottom = 60.dp)) {
                itemsIndexed(bands, { _, band -> band.id }, { _, band -> band.cells.first()::class }) { i, band ->
                    BandRow(band, initial = i == 0, onFocus = { cell ->
                        // Une frise garde aussi ses époques à l'écran.
                        pinned.at = with(density) { (if (cell is Cell.Poster && cell.era != null) HEADING + ERA + STEP else HEADING).toPx() }
                        target = shownBy(cell) ?: home ?: target
                    })
                }
            }
        }
    }
}

@Composable
fun BandRow(band: Band, initial: Boolean = false, start: androidx.compose.ui.unit.Dp = Start, onFocus: (Cell) -> Unit = {}) {
    val density = LocalDensity.current
    val pinned = remember(density, start) { Pinned(with(density) { start.toPx() }) }
    val memory = LocalMemory.current
    val focus = LocalFocusManager.current
    var cells by remember { mutableStateOf(band.cells) }
    var inside by remember { mutableStateOf(false) }
    // Dernier élément choisi dans cette rangée, et ce que la page en a retenu.
    var chosen by remember { mutableStateOf<Pair<String, FocusRequester?>?>(null) }
    LaunchedEffect(band.cells) {
        val (key, held) = chosen ?: (null to null)
        // Un titre refusé laisse la main à son voisin avant de partir, sinon la page remonterait tout en haut.
        if (key != null && held === memory.last && band.cells.none { it.key == key }) {
            withTimeoutOrNull(700) { snapshotFlow { inside }.first { it } }
            if (inside && !focus.moveFocus(FocusDirection.Right)) focus.moveFocus(FocusDirection.Left)
        }
        cells = band.cells
    }
    Column {
        T(band.heading, Type.heading.copy(fontFamily = LocalSkin.current.font), Modifier.padding(start = start, top = 8.dp).height(34.dp).semantics { heading() }, lines = 1)
        CompositionLocalProvider(LocalBringIntoViewSpec provides pinned) {
            LazyRow(
                Modifier.onFocusChanged { inside = it.hasFocus }.focusRestorer().focusGroup(), contentPadding = PaddingValues(start = start, end = Edge, bottom = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                itemsIndexed(cells, { _, cell -> cell.key }, { _, cell -> cell::class }) { i, cell ->
                    CellView(cell, initial && i == 0) {
                        chosen = cell.key to memory.last
                        onFocus(cell)
                    }
                }
            }
        }
    }
}

/** Hauteur du nom d'une rangée, de celui des époques, puis de leurs étapes. */
private val HEADING = 42.dp
private val ERA = 34.dp
private val STEP = 20.dp
val PosterWidth = 108.dp
val WideWidth = 212.dp

@Composable
fun CellView(cell: Cell, initial: Boolean, onFocus: () -> Unit) {
    val state = LocalApp.current.state
    when (cell) {
        is Cell.Poster -> PosterCell(cell, initial, onFocus)
        is Cell.Panel -> PanelTile(cell, initial, onFocus)
        is Cell.Wide -> Column(Modifier.width(WideWidth)) {
            Tile(cell.onClick ?: { state.push(tv.seance.Layer.Sheet(cell.title)) }, Modifier.fillMaxWidth().aspectRatio(16 / 9f), "${cell.heading}, ${cell.caption}", onLongClick = { state.menu = cell.title }, initial = initial, onFocus = onFocus) {
                Box(Modifier.fillMaxSize().background(Panel))
                Picture(cell.image?.sized("w780") ?: cell.title.poster, Modifier.fillMaxSize())
                cell.progress?.let { ProgressLine(it.share, Modifier.align(Alignment.BottomStart).padding(8.dp)) }
            }
            T(cell.heading, Type.strong, Modifier.padding(top = 10.dp), lines = 1)
            T(cell.caption, Type.small, color = Muted, lines = 1)
        }
        is Cell.World -> Column(Modifier.width(WideWidth)) {
            WorldTile(cell.card, Modifier.fillMaxWidth(), initial, onFocus)
            cell.caption?.let { T(it, Type.small, Modifier.padding(top = 10.dp), Muted, 1) }
        }
        is Cell.Link -> Tile(cell.onClick, Modifier.height(48.dp), initial = initial, onFocus = onFocus, align = Alignment.Center, corner = 12.dp) { focused ->
            val color = if (focused) Ink else if (cell.primary) LocalSkin.current.accent else Panel
            T(cell.label, Type.strong, Modifier.widthIn(min = 100.dp).height(48.dp).background(color).padding(horizontal = 20.dp, vertical = 13.dp), if (focused || cell.primary) Night else Ink, 1, align = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }
}

@Composable
private fun PosterCell(cell: Cell.Poster, initial: Boolean, onFocus: () -> Unit) {
    val skin = LocalSkin.current
    if (cell.era == null) return PosterTile(cell.title, Modifier.width(PosterWidth), initial, onFocus, cell.note, cell.absent)
    // Frise : le nom de l'époque court au-dessus de ses titres, une étape marque chacun.
    Column(Modifier.width(PosterWidth)) {
        Box(Modifier.height(ERA).fillMaxWidth(), Alignment.BottomStart) {
            // Le nom dispose de la largeur de son époque, jamais de celle de la suivante.
            val width = (PosterWidth + 16.dp) * cell.span - 16.dp
            if (cell.era.isNotEmpty()) T(
                cell.era, Type.small.copy(fontWeight = Type.strong.fontWeight, lineHeight = 15.sp),
                Modifier.wrapContentWidth(Alignment.Start, unbounded = true).widthIn(max = width), skin.accent, 2
            )
        }
        Canvas(Modifier.fillMaxWidth().height(STEP)) {
            val y = 9.dp.toPx()
            drawLine(Line, Offset(0f, y), Offset(size.width + 16.dp.toPx(), y), 2.dp.toPx())
            drawCircle(if (cell.note == null) Night else skin.accent, 5.dp.toPx(), Offset(6.dp.toPx(), y))
            drawCircle(if (cell.absent == null) skin.accent else Line, 5.dp.toPx(), Offset(6.dp.toPx(), y), style = Stroke(2.dp.toPx()))
        }
        PosterTile(cell.title, Modifier.fillMaxWidth(), initial, onFocus, cell.note, cell.absent)
    }
}

@Composable
fun PosterTile(title: Title, modifier: Modifier, initial: Boolean = false, onFocus: () -> Unit = {}, note: String? = null, absent: String? = null) {
    val state = LocalApp.current.state
    val skin = LocalSkin.current
    val missing = { state.say(if (absent == "À venir") "Sort le ${formatDate(title.date!!)}" else "Votre fournisseur ne propose pas ce titre") }
    Tile(
        { if (absent == null) state.push(tv.seance.Layer.Sheet(title)) else missing() }, modifier.aspectRatio(2 / 3f), listOfNotNull(title.title, note, absent).joinToString(),
        onLongClick = { if (absent == null) state.menu = title else missing() }, corner = skin.corner, initial = initial, onFocus = onFocus,
        ring = skin.ring
    ) { focused ->
        var loaded by remember(title.poster) { mutableStateOf(false) }
        Box(Modifier.fillMaxSize().background(Panel))
        if (!loaded) T(title.title, Type.small, Modifier.align(Alignment.BottomStart).padding(8.dp), Muted, 4)
        if (title.poster != null) AsyncImage(
            title.poster, null, Modifier.fillMaxSize().alpha(if (absent == null) 1f else 0.38f), onSuccess = { loaded = true }, contentScale = ContentScale.Crop,
            colorFilter = if (absent == null) null else Grey
        )
        // Choisie, l'affiche quitte son cadre pour l'anneau.
        if (absent == null && !focused) skin.frame?.let { frame -> Canvas(Modifier.fillMaxSize()) { frame() } }
        (absent ?: note)?.let { T(it, Type.small, Modifier.align(Alignment.TopEnd).padding(6.dp).background(Night.copy(alpha = 0.85f), RoundedCornerShape(5.dp)).padding(6.dp, 2.dp), if (absent == null) skin.accent else Ink, 1) }
    }
}

val Grey = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })

/** Grand panneau numéroté d'une saga racontée en chapitres. */
@Composable
private fun PanelTile(cell: Cell.Panel, initial: Boolean, onFocus: () -> Unit) {
    val state = LocalApp.current.state
    val skin = LocalSkin.current
    Tile(
        { if (cell.absent) state.say(cell.reason!!) else state.push(tv.seance.Layer.Sheet(cell.title)) }, Modifier.width(150.dp).height(172.dp), setOf(cell.name, cell.title.title).joinToString(", "),
        onLongClick = { if (!cell.absent) state.menu = cell.title }, initial = initial, onFocus = onFocus
    ) {
        Box(Modifier.fillMaxSize().background(Panel))
        AsyncImage(cell.art ?: cell.title.poster, null, Modifier.fillMaxSize().alpha(if (cell.absent) 0.38f else 1f), contentScale = ContentScale.Crop, alignment = Alignment.TopCenter, colorFilter = if (cell.absent) Grey else null)
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.35f to Color.Transparent, 1f to Night)))
        if (!cell.absent && !it) skin.frame?.let { frame -> Canvas(Modifier.fillMaxSize()) { frame() } }
        Column(Modifier.align(Alignment.BottomStart).padding(10.dp)) {
            T(cell.mark, (if (cell.mark.length > 2) Type.title else Type.hero).copy(fontFamily = skin.font), color = skin.accent, lines = 1)
            cell.part?.let { T(it, Type.small, lines = 1) }
        }
    }
}

@Composable
fun ProgressLine(share: Float, modifier: Modifier = Modifier) = Box(modifier.fillMaxWidth().height(4.dp).background(Color(0x66000000), androidx.compose.foundation.shape.CircleShape)) {
    Box(Modifier.fillMaxWidth(share).fillMaxHeight().background(LocalSkin.current.accent, androidx.compose.foundation.shape.CircleShape))
}

/** Attente, avec la lampe torche ; n'apparaît que si elle dure. */
@Composable
fun Waiting(modifier: Modifier = Modifier) {
    var late by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(500)
        late = true
    }
    Box(modifier.fillMaxSize(), Alignment.Center) { if (late) Hall(96.dp, scene = Scenes.loading) }
}

/** Panne ou page vide : la scène, une phrase et ce qu'on peut faire. */
@Composable
fun Message(scene: Scene, title: String, text: String, action: String? = null, onClick: () -> Unit = {}) =
    Column(Modifier.fillMaxSize().padding(horizontal = 160.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Hall(140.dp, scene = scene)
        T(title, Type.title, Modifier.padding(top = 18.dp), align = androidx.compose.ui.text.style.TextAlign.Center)
        T(text, Type.body, Modifier.padding(top = 6.dp, bottom = 20.dp).widthIn(max = 460.dp), Muted, align = androidx.compose.ui.text.style.TextAlign.Center)
        if (action != null) Button(action, onClick, primary = true, initial = true)
    }

@Composable
fun Button(
    label: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: Icon? = null, primary: Boolean = false, initial: Boolean = false, lit: Boolean = false, onFocus: () -> Unit = {}
) = Tile(onClick, modifier.height(44.dp), corner = 10.dp, initial = initial, onFocus = onFocus, align = Alignment.Center) { focused ->
    // Le bouton choisi se remplit : à trois mètres, l'anneau seul ne suffirait pas sur une petite forme.
    val back = if (focused) Ink else if (primary) LocalSkin.current.accent else Color(0x29EDF1EA)
    val front = if (focused) Night else if (primary) LampInk else if (lit) LocalSkin.current.accent else Ink
    Row(Modifier.height(44.dp).background(back).padding(horizontal = 18.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        if (icon != null) Glyph(icon, 18.dp, front)
        if (label.isNotEmpty()) T(label, Type.strong, color = front, lines = 1)
    }
}
