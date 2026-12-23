package tv.seance.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tv.seance.AppState
import tv.seance.Layer
import tv.seance.core.Episode
import tv.seance.core.EpisodeList
import tv.seance.core.HomeState
import tv.seance.core.MediaType
import tv.seance.core.Opinion
import tv.seance.core.Picture
import tv.seance.core.PlayTarget
import tv.seance.core.Progress
import tv.seance.core.SeanceError
import tv.seance.core.Taste
import tv.seance.core.Title
import tv.seance.core.TitleSheet
import tv.seance.core.Version
import tv.seance.core.composeDetails
import tv.seance.core.languageLabel
import tv.seance.core.sized
import tv.seance.message

/** Fiche d'un titre : l'essentiel et les boutons d'abord, le reste en descendant. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SheetScreen(title: Title) {
    val app = LocalApp.current
    val state = app.state
    val shelf = app.library.shelf
    val active = LocalActive.current
    var sheet by remember { mutableStateOf<TitleSheet?>(null) }
    var opinion by remember { mutableStateOf(Opinion()) }
    var versions by remember { mutableStateOf<List<Version>>(emptyList()) }
    var progress by remember { mutableStateOf<Progress?>(null) }
    var episodes by remember { mutableStateOf<EpisodeList?>(null) }
    var trouble by remember { mutableStateOf<String?>(null) }
    var version by remember { mutableStateOf<String?>(null) }
    var trailer by remember { mutableStateOf<String?>(null) }
    var picture by remember { mutableStateOf<Picture?>(null) }
    var choosing by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf(false) }

    LaunchedEffect(active, version) {
        if (!active) return@LaunchedEffect
        opinion = state.opinionOf(title)
        versions = shelf.read { versions(title.type, title.id) }
        if (title.type == MediaType.MOVIE) progress = shelf.read { progressOf(title.type, title.id) }.firstOrNull()?.progress
        ready = true
        // Les versions connues d'abord ; celles rangées sous un autre nom du titre suivent.
        launch { runCatching { app.library.versions(title.type, title.id) }.getOrNull()?.let { versions = it } }
        if (sheet == null) sheet = runCatching { composeDetails(title.type, title.id, app.catalog!!, shelf) }.getOrNull()
        if (title.type == MediaType.TV) try {
            episodes = app.library.episodes(title.id, version, app.settings.audio)
            trouble = null
        } catch (error: SeanceError) {
            trouble = message(error)
        }
    }
    // Relu au retour du lecteur : ouvrir le fichier a pu révéler une petite image.
    LaunchedEffect(active, version, versions, app.settings.audio) {
        if (active && versions.isNotEmpty()) picture = runCatching { app.library.picture(title.type, title.id, version, app.settings.audio) }.getOrNull()
    }
    val details = sheet?.details
    val list = rememberLazyListState()
    val atTop by remember { derivedStateOf { list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset < 80 } }
    var onButtons by remember { mutableStateOf(false) }
    LaunchedEffect(onButtons) { if (onButtons) list.animateScrollToItem(0) }
    LaunchedEffect(details, active, atTop, choosing) {
        trailer = null
        val key = details?.trailerKey ?: return@LaunchedEffect
        if (!active || !atTop || choosing || !app.settings.trailers) return@LaunchedEffect
        delay(1200)
        trailer = key
    }

    Box(Modifier.fillMaxSize()) {
        Backdrop(title.backdrop, Modifier.fillMaxSize(), trailer) { trailer = null }
        if (!atTop) Box(Modifier.fillMaxSize().background(Night.copy(alpha = 0.72f)))
        val density = LocalDensity.current
        val pinned = remember(density) { Pinned(with(density) { 90.dp.toPx() }) }
        CompositionLocalProvider(LocalBringIntoViewSpec provides pinned) {
            LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = 80.dp)) {
                item("tête") {
                    Column(Modifier.fillMaxWidth().height(if (title.type == MediaType.TV) 400.dp else 452.dp).padding(start = Edge, bottom = 14.dp), Arrangement.Bottom) {
                        TitleLogo(title.title, details?.logo, Modifier)
                        T(facts(title, details), Type.strong, Modifier.padding(top = 12.dp), lines = 1)
                        details?.tagline?.ifEmpty { null }?.let { T(it, Type.body, Modifier.padding(top = 4.dp).widthIn(max = 480.dp), LocalSkin.current.accent, 1) }
                        T(title.overview, Type.body, Modifier.padding(top = 8.dp, bottom = 18.dp).width(500.dp), Muted, 4)
                        picture?.let { StateMark(Mark(it.label, true), Modifier.padding(bottom = 14.dp)) }
                        if (ready) Row(Modifier.onFocusChanged { onButtons = it.hasFocus }.focusRestorer().focusGroup(), Arrangement.spacedBy(12.dp)) {
                            val next = episodes?.next
                            val label = when {
                                title.type == MediaType.TV && next != null -> "${if (next.progress != null) "Reprendre" else "Lire"} ${next.code}"
                                progress?.done == false -> "Reprendre · ${formatLeft(progress!!).lowercase()}"
                                progress?.done == true -> "Revoir"
                                else -> "Lire"
                            }
                            Button(label, {
                                if (next != null) state.push(Layer.Play(PlayTarget(title.type, title.id, next.season, next.episode), version)) else state.play(title, version)
                            }, icon = Icon.PLAY, primary = true, initial = true)
                            details?.trailerKey?.let { key -> Button("Bande-annonce", { state.push(Layer.Trailer(key)) }, icon = Icon.TRAILER) }
                            Button("Ma liste", { opinion = state.toggleListed(title, opinion) }, icon = if (opinion.listed) Icon.CHECK else Icon.PLUS, lit = opinion.listed)
                            Button("", { opinion = state.toggle(title, opinion, Taste.LIKE) }, icon = Icon.LIKE, lit = opinion.taste == Taste.LIKE)
                            Button("", { opinion = state.toggle(title, opinion, Taste.DISLIKE) }, icon = Icon.DISLIKE, lit = opinion.taste == Taste.DISLIKE)
                            Button(if (versions.size > 1) "${versions.size} versions" else "Version", { choosing = true }, icon = Icon.LAYERS)
                        }
                    }
                }
                if (title.type == MediaType.TV) item("épisodes") { Episodes(title, episodes, version, trouble) }
                details?.cast?.takeIf { it.isNotEmpty() }?.let { cast ->
                    item("distribution") {
                        Column {
                            Heading(if (details.authors.isEmpty()) "Distribution" else "${if (title.type == MediaType.MOVIE) "Réalisé" else "Créé"} par ${details.authors.take(2).joinToString(" et ")}, avec")
                            PinnedRow { items(cast, { it.id }) { person -> PersonTile(person.name, person.role, person.photo) } }
                        }
                    }
                }
                sheet?.universes?.takeIf { it.isNotEmpty() }?.let { cards -> item("univers") { BandRow(Band("univers", "Fait partie de", cards.map { Cell.World(it, worldFacts(it)) }), start = Edge) } }
                sheet?.similar?.takeIf { it.isNotEmpty() }?.let { similar -> item("proches") { BandRow(Band("proches", "Dans le même esprit", similar.map { Cell.Poster(it) }), start = Edge) } }
            }
        }
        Aside(choosing) {
            VersionPanel(title, versions, episodes?.version ?: version, { choosing = false }) { chosen ->
                choosing = false
                if (title.type == MediaType.TV) version = chosen else state.play(title, chosen)
            }
        }
    }
}

@Composable
private fun Heading(text: String) = T(text, Type.heading, Modifier.padding(start = Edge, top = 8.dp).height(34.dp).widthIn(max = 760.dp), lines = 1)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PinnedRow(content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit) {
    val density = LocalDensity.current
    val pinned = remember(density) { Pinned(with(density) { Edge.toPx() }) }
    CompositionLocalProvider(LocalBringIntoViewSpec provides pinned) {
        LazyRow(Modifier.focusRestorer().focusGroup(), contentPadding = PaddingValues(start = Edge, end = Edge, bottom = 20.dp), horizontalArrangement = Arrangement.spacedBy(16.dp), content = content)
    }
}

@Composable
private fun PersonTile(name: String, role: String, photo: String?) = Tile({}, Modifier.width(110.dp), "$name, $role", corner = 10.dp) {
    Column(Modifier.padding(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(76.dp).background(Panel, CircleShape), Alignment.Center) {
            T(name.split(' ').mapNotNull { it.firstOrNull() }.take(2).joinToString(""), Type.heading, color = Muted)
            if (photo != null) Picture(photo, Modifier.fillMaxSize().then(Modifier.clipCircle()))
        }
        T(name, Type.small.copy(fontWeight = Type.strong.fontWeight), Modifier.padding(top = 8.dp), lines = 1, align = TextAlign.Center)
        T(role, Type.small, color = Muted, lines = 1, align = TextAlign.Center)
    }
}

/** Les saisons en onglets, puis les épisodes en rangée : la fiche s'ouvre sur celui à suivre. */
@Composable
private fun Episodes(title: Title, list: EpisodeList?, /** Choisie à la main. */ version: String?, trouble: String?) {
    val state = LocalApp.current.state
    if (list == null) return Box(Modifier.fillMaxWidth().height(250.dp).padding(horizontal = Edge), Alignment.CenterStart) {
        if (trouble != null) T(trouble, color = Muted) else Hall(64.dp, scene = Scenes.loading)
    }
    val seasons = remember(list) { list.episodes.map { it.season }.distinct() }
    var season by remember { mutableStateOf(list.next?.season ?: seasons.last()) }
    val shown = list.episodes.filter { it.season == season }
    val row = rememberLazyListState((shown.indexOfFirst { it === list.next }).coerceAtLeast(0))
    Column {
        if (seasons.size > 1) LazyRow(Modifier.focusRestorer().focusGroup(), contentPadding = PaddingValues(start = Edge, end = Edge, top = 8.dp, bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(seasons) { s ->
                // S'arrêter sur une saison suffit à la montrer.
                Tile({ season = s }, Modifier.height(36.dp), corner = 10.dp, onFocus = { season = s }, align = Alignment.Center) { focused ->
                    val chosen = s == season
                    T(if (s == 0) "Hors saison" else "Saison $s", Type.strong, Modifier.height(36.dp).background(if (focused) Ink else if (chosen) Line else Color.Transparent).padding(14.dp, 8.dp), if (focused) Night else if (chosen) Ink else Muted, 1)
                }
            }
        } else Heading(if (seasons.single() == 0) "Épisodes" else "Saison ${seasons.single()}")
        val density = LocalDensity.current
        val pinned = remember(density) { Pinned(with(density) { Edge.toPx() }) }
        @OptIn(ExperimentalFoundationApi::class)
        CompositionLocalProvider(LocalBringIntoViewSpec provides pinned) {
            LazyRow(Modifier.focusRestorer().focusGroup(), row, contentPadding = PaddingValues(start = Edge, end = Edge, bottom = 20.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                itemsIndexed(shown, { _, e -> e.code }) { _, episode -> EpisodeTile(title, episode) { state.push(Layer.Play(PlayTarget(MediaType.TV, title.id, episode.season, episode.episode), version)) } }
            }
        }
    }
}

@Composable
private fun EpisodeTile(title: Title, episode: Episode, onClick: () -> Unit) = Column(Modifier.width(230.dp)) {
    Tile(onClick, Modifier.fillMaxWidth().aspectRatio(16 / 9f), "${episode.code}, ${episode.title}") {
        Box(Modifier.fillMaxSize().background(Panel))
        Picture(episode.still?.sized("w780") ?: title.backdrop?.sized("w780"), Modifier.fillMaxSize())
        if (episode.progress?.done == true) Box(Modifier.align(Alignment.TopEnd).padding(8.dp).background(Night, CircleShape).padding(5.dp)) { Glyph(Icon.CHECK, 14.dp, Lamp) }
        else episode.progress?.let { ProgressLine(it.share, Modifier.align(Alignment.BottomStart).padding(8.dp)) }
    }
    T("${episode.episode}. ${episode.title}", Type.strong, Modifier.padding(top = 10.dp), lines = 1)
    T(listOfNotNull(episode.runtime?.let(::formatRuntime), episode.overview.ifEmpty { null }).joinToString(" · "), Type.small, color = Muted, lines = 2)
}

/** Volet de droite : Retour le referme. */
@Composable
fun SidePanel(heading: String, onClose: () -> Unit, content: @Composable () -> Unit) {
    BackHandler(onBack = onClose)
    Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0.3f to Color.Transparent, 0.62f to Night.copy(alpha = 0.9f)))) {
        Column(
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(380.dp).background(Panel)
                .focusTrap().padding(top = EdgeY + 8.dp, start = 28.dp, end = Edge)
        ) {
            T(heading, Type.title, Modifier.padding(bottom = 18.dp), lines = 2)
            content()
        }
    }
}

/** Un point de couleur et quelques mots. Jaune, à prévoir ; rouge, ça ne marche plus. */
class Mark(val text: String, val soon: Boolean)

/** `lit` : posé sur le fond clair d'une ligne choisie. */
@Composable
internal fun StateMark(mark: Mark, modifier: Modifier = Modifier, lit: Boolean = false, lines: Int = 1, style: TextStyle = Type.small) = Row(modifier, Arrangement.spacedBy(8.dp)) {
    Box(Modifier.padding(top = (style.lineHeight.value / 2 - 3.5f).dp).size(7.dp).background(if (!mark.soon) Color(if (lit) 0xFFC8332A else 0xFFFF6557) else Color(if (lit) 0xFFB88400 else 0xFFF7D154), CircleShape))
    T(mark.text, style, color = if (lit) Night else Ink, lines = lines)
}

/** Ligne d'un volet. */
@Composable
fun Choice(label: String, onClick: () -> Unit, detail: String? = null, chosen: Boolean = false, icon: Icon? = null, initial: Boolean = false, mark: Mark? = null, lines: Int = 2, busy: Boolean = false) =
    Tile(onClick, Modifier.fillMaxWidth().padding(vertical = 4.dp), corner = 10.dp, ring = Color.Transparent, initial = initial) { focused ->
        val front = if (focused) Night else Ink
        Row(Modifier.fillMaxWidth().background(if (focused) Ink else Color.Transparent, RoundedCornerShape(10.dp)).padding(14.dp, 11.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
            if (icon != null) Glyph(icon, 20.dp, front)
            Column(Modifier.weight(1f)) {
                T(label, Type.strong, color = front, lines = 2)
                detail?.let { T(it, Type.small, color = if (focused) Line else Muted, lines = lines) }
                mark?.let { StateMark(it, Modifier.padding(top = 3.dp), focused) }
            }
            if (busy) Ring(18.dp, if (focused) Night else LocalSkin.current.accent)
            else if (chosen) Glyph(Icon.CHECK, 18.dp, if (focused) Night else LocalSkin.current.accent)
        }
    }

/** Petit cercle qui tourne tant qu'un travail est en cours. */
@Composable
internal fun Ring(size: Dp, color: Color) {
    val angle by rememberInfiniteTransition().animateFloat(0f, 360f, infiniteRepeatable(tween(900, easing = LinearEasing)))
    Canvas(Modifier.size(size)) {
        val line = Stroke(2.dp.toPx(), cap = StrokeCap.Round)
        val inset = line.width / 2
        val area = Size(this.size.width - line.width, this.size.height - line.width)
        drawArc(color.copy(alpha = 0.22f), 0f, 360f, false, Offset(inset, inset), area, style = line)
        drawArc(color, angle, 90f, false, Offset(inset, inset), area, style = line)
    }
}

@Composable
private fun VersionPanel(title: Title, versions: List<Version>, current: String?, onClose: () -> Unit, onChoose: (String) -> Unit) {
    val app = LocalApp.current
    val state = app.state
    // Le nom d'une source ne parle qu'à la personne qui les gère, et seulement s'il y en a plusieurs.
    val home = app.foyer.status.collectAsState().value
    val named = (home?.state != HomeState.ON || home.admin) && versions.distinctBy { it.source }.size > 1
    var pictures by remember { mutableStateOf(emptyMap<String, Picture?>()) }
    LaunchedEffect(versions) { pictures = runCatching { app.library.pictures(title.type, title.id, versions) }.getOrDefault(emptyMap()) }
    SidePanel(if (title.type == MediaType.TV) "Quelle version suivre ?" else "Quelle version lancer ?", onClose) {
        LazyColumn(contentPadding = PaddingValues(bottom = 40.dp)) {
            itemsIndexed(versions, { _, v -> v.key }) { i, v ->
                Choice(languageLabel(v.language) ?: v.name, { onChoose(v.key) }, listOfNotNull(if (v.language != null) v.name else null, v.category, if (named) v.source else null).joinToString(" · ").ifEmpty { null }, v.key == current, Icon.PLAY, i == 0, pictures[v.key]?.let { Mark(it.label, true) })
            }
            itemsIndexed(versions.distinctBy { it.workId }, { _, v -> "corriger-${v.workId}" }) { i, v ->
                if (i == 0) T("Ce n’est pas le bon titre ?", Type.heading, Modifier.padding(top = 20.dp, bottom = 6.dp))
                Choice("Corriger la fiche", { onClose(); state.push(Layer.Match(v.workId, title.type, v.name)) }, v.name)
            }
        }
    }
}

/** Appui long sur une affiche : les gestes courants, sans passer par la fiche. */
@Composable
fun QuickMenu(title: Title) {
    val app = LocalApp.current
    val state: AppState = app.state
    var opinion by remember { mutableStateOf<Opinion?>(null) }
    var resuming by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        resuming = app.library.shelf.read { resumeList(Int.MAX_VALUE) }.any { it.title.key == title.key }
        opinion = state.opinionOf(title)
    }
    val close = { state.menu = null }
    val o = opinion ?: return
    SidePanel(title.title, close) {
        Choice(if (resuming) "Reprendre" else "Lire", { close(); state.play(title) }, icon = Icon.PLAY, initial = true)
        Choice("Voir la fiche", { close(); state.push(Layer.Sheet(title)) }, icon = Icon.MOVIES)
        Choice(if (o.listed) "Retirer de Ma liste" else "Ajouter à Ma liste", { close(); state.toggleListed(title, o) }, icon = if (o.listed) Icon.CHECK else Icon.PLUS)
        Choice("J’aime", { close(); state.toggle(title, o, Taste.LIKE) }, icon = Icon.LIKE, chosen = o.taste == Taste.LIKE)
        Choice("Pas pour moi", { close(); state.toggle(title, o, Taste.DISLIKE) }, icon = Icon.DISLIKE, chosen = o.taste == Taste.DISLIKE)
        if (resuming) Choice("Retirer de Reprendre", { close(); state.hideFromResume(title) }, icon = Icon.CLOSE)
    }
}
