package tv.seance.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tv.seance.Layer
import tv.seance.SeanceApp
import tv.seance.Updates.Step
import tv.seance.Section
import tv.seance.core.Activity

val LocalApp = staticCompositionLocalOf<SeanceApp> { error("app") }

@Composable
fun App(app: SeanceApp) = CompositionLocalProvider(LocalApp provides app) {
    val state = app.state
    val status by app.library.status.collectAsState()
    LaunchedEffect(status) { status?.let { state.follow(it) } }
    Box(Modifier.fillMaxSize().background(Night)) {
        val known = status
        var over by remember { mutableStateOf(false) }
        val watching = state.layers.any { it is Layer.Play || it is Layer.Trailer }
        val release = app.updates.due?.takeIf { over && !watching }
        if (known == null) Waiting()
        else {
            if (known.sources.isEmpty() && known.activity == null || app.settings.tmdbKey == null) {
                // Première ouverture : rien d'autre à montrer que la connexion.
                // Une seule page pour le téléphone, quel que soit le chemin choisi.
                val pairing = rememberPairing({ doorStep(app) }, true) { }
                val alone = !app.foyer.enabled || app.door.alone
                Level(release == null, true, remember(alone) { Memory() }) {
                    if (alone) ConnectScreen(known.sources.isEmpty(), app.settings.tmdbKey == null, first = true, shared = pairing) else DoorScreen(true, pairing)
                }
            } else Levels(app, release == null)
        }
        if (over && !watching) UpdateNews(Modifier.align(Alignment.BottomEnd))
        release?.let { UpdatePopup(it) }
        Notice(state.notice, Modifier.align(Alignment.BottomCenter))
        if (!over) Opening { over = true }
    }
}

/** Le menu et sa page, puis les écrans posés dessus. Ceux du dessous restent en place mais ne reçoivent plus rien. */
@Composable
private fun Levels(app: SeanceApp, free: Boolean) {
    val state = app.state
    // De retour de l'écran d'entrée : les éléments d'avant n'existent plus, le premier de la page prend la main.
    // Avant que la page se compose : après, elle croirait encore attendre et reprendrait la main au menu.
    remember { state.memories.values.forEach { it.enter() } }
    Level(free && state.layers.isEmpty() && state.menu == null, state.layers.isEmpty(), state.memories.getValue(state.section)) { Shell(app) }
    state.layers.forEachIndexed { i, layer ->
        key(layer) {
            val top = i == state.layers.lastIndex
            Level(free && top && state.menu == null, top, layer.memory) {
                BackHandler(top) { state.pop() }
                when (layer) {
                    is Layer.Sheet -> SheetScreen(layer.title)
                    is Layer.Universe -> UniverseScreen(layer.card)
                    is Layer.Sagas -> SagasScreen()
                    is Layer.Grid -> GridScreen(layer)
                    is Layer.Play -> PlayerScreen(layer)
                    is Layer.Trailer -> TrailerScreen(layer.key)
                    is Layer.Match -> MatchScreen(layer)
                    is Layer.Review -> ReviewScreen()
                    is Layer.Connect -> ConnectScreen(layer.source, !layer.source) { state.pop() }
                    is Layer.Home -> HouseholdScreen()
                }
            }
        }
    }
    state.menu?.let { title -> key(title) { Level(free, true, remember { Memory() }, false) { QuickMenu(title) } } }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Level(active: Boolean, visible: Boolean, memory: Memory, opaque: Boolean = true, content: @Composable () -> Unit) {
    var was by remember { mutableStateOf(active) }
    LaunchedEffect(active) {
        if (!active) memory.hold() else if (!was) memory.restore()
        was = active
    }
    Box(
        Modifier.fillMaxSize().graphicsLayer { alpha = if (visible) 1f else 0f }
            .then(if (opaque) Modifier.background(Night) else Modifier)
            // Les flèches ne sortent jamais de l'écran du dessus.
            .focusProperties { onExit = { if (active) cancelFocusChange() } }.focusGroup()
    ) { CompositionLocalProvider(LocalMemory provides memory, LocalActive provides active, content = content) }
}

private val RAIL = 64.dp

/** Menu de gauche : réduit à ses icônes, il s'ouvre quand on y entre. Retour y ramène de partout. */
@Composable
private fun Shell(app: SeanceApp) {
    val state = app.state
    val memory = LocalMemory.current
    val holder = rememberSaveableStateHolder()
    var open by remember { mutableStateOf(false) }
    val rail = remember { Section.entries.associateWith { FocusRequester() } }
    val asked = app.foyer.status.collectAsState().value?.requests?.isNotEmpty() == true
    val active = LocalActive.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    BackHandler(active && !open) { runCatching { rail.getValue(state.section).requestFocus() } }
    BackHandler(active && open && state.section != Section.HOME) {
        state.section = Section.HOME
        rail.getValue(Section.HOME).requestFocus()
    }
    Box(Modifier.fillMaxSize()) {
        holder.SaveableStateProvider(state.section) {
            when (state.section) {
                Section.SEARCH -> SearchScreen()
                Section.HOME -> HomeScreen()
                Section.MOVIES -> TypeScreen(tv.seance.core.MediaType.MOVIE)
                Section.SERIES -> TypeScreen(tv.seance.core.MediaType.TV)
                Section.UNIVERSES -> UniversesScreen()
                Section.SETTINGS -> SettingsScreen()
            }
        }
        Box(Modifier.fillMaxHeight().width(if (open) 440.dp else Start - 6.dp).background(Brush.horizontalGradient(0f to Night, 0.6f to Night.copy(alpha = if (open) 0.96f else 0.85f), 1f to Color.Transparent)))
        Column(
            Modifier.fillMaxHeight().padding(vertical = EdgeY).width(if (open) 230.dp else RAIL)
                .onFocusChanged {
                    open = it.hasFocus
                    state.menuOpen = it.hasFocus
                }
                .focusProperties { onEnter = { rail.getValue(state.section).requestFocus() } }.focusGroup()
        ) {
            Row(Modifier.padding(start = 18.dp).height(36.dp), verticalAlignment = Alignment.CenterVertically) {
                Hall(30.dp)
                if (open) T("Séance", Type.heading, Modifier.padding(start = 14.dp))
            }
            Column(Modifier.weight(1f), Arrangement.Center) {
                Section.entries.forEach { section ->
                    val current = section == state.section
                    var focused by remember { mutableStateOf(false) }
                    Row(
                        Modifier.padding(horizontal = 8.dp, vertical = 3.dp).fillMaxWidth().height(44.dp)
                            .background(if (focused) Lamp else Color.Transparent, RoundedCornerShape(10.dp))
                            .focusRequester(rail.getValue(section))
                            .onFocusChanged {
                                focused = it.isFocused
                                if (it.isFocused) memory.leave()
                            }
                            .onPreviewKeyEvent {
                                // Droite revient dans la page, comme OK.
                                val right = it.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT
                                if (right && it.nativeKeyEvent.action == android.view.KeyEvent.ACTION_DOWN && it.nativeKeyEvent.repeatCount == 0) scope.launch { if (!memory.restore()) memory.enter() }
                                right
                            }
                            .semantics { selected = current }
                            .clickableQuiet {
                                if (current) scope.launch { if (!memory.restore()) memory.enter() }
                                else {
                                    state.section = section
                                    state.memories.getValue(section).enter()
                                }
                            }
                            .padding(start = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val color = if (focused) LampInk else if (current) Lamp else Muted
                        Box {
                            Glyph(Icon.valueOf(section.name), 20.dp, color)
                            // Pastille : une mise à jour ou une demande d'accès attend dans les réglages.
                            if (section == Section.SETTINGS && (app.updates.step is tv.seance.Updates.Step.Ready || asked)) Box(Modifier.align(Alignment.TopEnd).offset(3.dp, (-3).dp).size(8.dp).background(if (focused) LampInk else Lamp, androidx.compose.foundation.shape.CircleShape))
                        }
                        if (open) T(section.label, Type.strong, Modifier.padding(start = 18.dp), if (focused) LampInk else Ink, 1)
                    }
                }
            }
            LibraryBadge(open)
        }
        LibraryPopup(Modifier.align(Alignment.TopEnd))
    }
}

/** Pendant l'identification, la salle se remplit en bas du menu : discret, visible partout. */
@Composable
private fun LibraryBadge(open: Boolean) {
    val status by LocalApp.current.library.status.collectAsState()
    val s = status
    Row(Modifier.height(36.dp).padding(start = 18.dp), verticalAlignment = Alignment.CenterVertically) {
        if (s?.activity != null && !(s.quiet && s.activity == Activity.IMPORT)) {
            val done = if (s.total == 0) 0f else 1 - s.pending.toFloat() / s.total
            Hall(28.dp, scene = if (s.activity == Activity.IMPORT) Scenes.arriving else Scenes.filling, input = done)
            if (open) T(progress(s), Type.small, Modifier.padding(start = 14.dp), Muted, 2)
        }
    }
}

fun progress(s: tv.seance.core.LibraryStatus): String = when (s.activity) {
    Activity.IMPORT -> if (s.imported > 0) "${formatCount(s.imported)} titres lus" else "Lecture de la liste…"
    Activity.MATCH -> "${formatCount(s.total - s.pending)} titres reconnus sur ${formatCount(s.total)}"
    null -> ""
}

/** Annonce chaque étape quelques secondes, puis laisse la place au menu. */
@Composable
private fun LibraryPopup(modifier: Modifier) {
    val status by LocalApp.current.library.status.collectAsState()
    val s = status ?: return
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(s.activity) {
        shown = s.activity == Activity.IMPORT && !s.quiet || s.activity == Activity.MATCH && s.pending > 100
        if (shown) {
            delay(if (s.activity == Activity.IMPORT) 60_000 else 9000)
            shown = false
        }
    }
    AnimatedVisibility(shown, modifier.padding(top = EdgeY, end = Edge), fadeIn(), fadeOut()) {
        Row(Modifier.background(Panel, RoundedCornerShape(14.dp)).padding(14.dp, 12.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
            Hall(48.dp, scene = if (s.activity == Activity.IMPORT) Scenes.arriving else Scenes.filling, input = if (s.total == 0) 0f else 1 - s.pending.toFloat() / s.total)
            Column {
                T(if (s.activity == Activity.IMPORT) "Vos films et séries arrivent" else "Vous pouvez déjà choisir un film", Type.strong)
                T(progress(s), Type.small, color = Muted)
            }
        }
    }
}

/** À l'ouverture : la version, et la recherche qui se fait toute seule. S'efface d'elle-même, il n'y a rien à choisir. */
@Composable
private fun UpdateNews(modifier: Modifier) {
    val updates = LocalApp.current.updates
    val step = updates.step
    var done by remember { mutableStateOf(!updates.enabled) }
    val busy = step is Step.Checking || step is Step.Loading
    LaunchedEffect(busy) {
        if (busy) done = false else {
            delay(4000)
            done = true
        }
    }
    AnimatedVisibility(!done && updates.due == null, modifier.padding(end = Edge, bottom = EdgeY), fadeIn(), fadeOut()) {
        Row(Modifier.background(Panel, RoundedCornerShape(14.dp)).padding(14.dp, 12.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
            if (step is Step.Loading) Hall(40.dp, scene = Scenes.filling, input = step.share)
            else if (busy) Hall(40.dp, scene = Scenes.loading)
            else Hall(40.dp)
            Column {
                T("Séance ${tv.seance.BuildConfig.VERSION_NAME}", Type.strong)
                T(
                    when (step) {
                        is Step.Loading -> "La version ${step.release.name} se télécharge : ${(step.share * 100).toInt()} %"
                        Step.Checking -> "Recherche d’une mise à jour…"
                        Step.Unreachable -> "Recherche impossible pour le moment"
                        else -> "Vous avez la dernière version"
                    }, Type.small, color = Muted
                )
            }
        }
    }
}

/** Obligatoire : la page reste visible derrière, mais rien n'y répond. L'installation part seule ; un bouton n'apparaît que si elle s'arrête. */
@Composable
private fun UpdatePopup(release: tv.seance.Release) {
    val updates = LocalApp.current.updates
    LaunchedEffect(release.code) {
        // Le temps de lire qu'il faudra la rouvrir : Android interdit à l'app de le faire elle-même.
        delay(4000)
        updates.installOnce()
    }
    val trouble = updates.trouble
    val stopped = updates.stopped
    val holder = remember { FocusRequester() }
    BackHandler { }
    Level(true, true, remember(stopped, trouble) { Memory() }, false) {
        // Sans bouton, la fenêtre garde elle-même la télécommande.
        LaunchedEffect(stopped) { if (!stopped) holder.requestFocus() }
        Box(Modifier.fillMaxSize().background(Night.copy(alpha = 0.78f)).focusRequester(holder).focusable(!stopped), Alignment.Center) {
            Column(Modifier.width(430.dp).background(Panel, RoundedCornerShape(18.dp)).padding(28.dp, 26.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Hall(96.dp, scene = if (trouble != null) Scenes.broken else Scenes.arriving)
                T(if (trouble != null) "La mise à jour n’a pas abouti" else "Séance passe en version ${release.name}", Type.heading, Modifier.padding(top = 14.dp))
                T(
                    trouble ?: if (stopped) "Cette mise à jour est nécessaire pour continuer. Acceptez-la si la télé vous le demande." else "Rien à faire. Séance va se fermer pour l’installer : rouvrez-la dans quelques secondes.",
                    Type.body, Modifier.padding(top = 6.dp), Muted, align = androidx.compose.ui.text.style.TextAlign.Center
                )
                if (stopped) Row(Modifier.padding(top = 18.dp), Arrangement.spacedBy(12.dp)) {
                    Button(if (trouble == null) "Installer" else "Réessayer", updates::install, primary = true, initial = true)
                    if (trouble != null) Button("Continuer sans", updates::skip)
                }
            }
        }
    }
}

@Composable
private fun Notice(text: String?, modifier: Modifier) {
    var last by remember { mutableStateOf("") }
    if (text != null) last = text
    AnimatedVisibility(text != null, modifier.padding(bottom = 40.dp), fadeIn(), fadeOut()) {
        T(last, Type.strong, Modifier.background(Ink, RoundedCornerShape(10.dp)).padding(18.dp, 11.dp), Night)
    }
}

/** Au lancement : la salle s'allume pendant que l'accueil se prépare dessous, puis rejoint le menu. */
@Composable
private fun Opening(onEnd: () -> Unit) {
    val flight = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        delay(1900)
        flight.animateTo(1f, tween(600, easing = FastOutSlowInEasing))
        onEnd()
    }
    val k = flight.value
    Box(Modifier.fillMaxSize().background(Night.copy(alpha = 1 - k))) {
        Hall(
            200.dp,
            // Du centre jusqu'à la place exacte du logo dans le menu.
            Modifier.offset(lerp(380.dp, 18.dp, k), lerp(140.dp, EdgeY + 3.dp, k)).graphicsLayer {
                val scale = 1 + (30f / 200 - 1) * k
                scaleX = scale
                scaleY = scale
                transformOrigin = TransformOrigin(0f, 0f)
            },
            Scenes.opening
        )
        T("Séance", Type.hero, Modifier.align(Alignment.Center).offset(y = 118.dp).alpha((1 - k * 3).coerceAtLeast(0f)))
    }
}
