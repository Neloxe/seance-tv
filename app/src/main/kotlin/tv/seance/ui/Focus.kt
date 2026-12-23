package tv.seance.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Mémoire d'un écran : le dernier élément choisi, à retrouver en y revenant. */
class Memory {
    var last: FocusRequester? = null
    /** Un nouvel écran prend la main dès que son premier élément est prêt, sauf si l'on est déjà parti ailleurs. */
    var waiting = true
    /** Dernier déplacement. */
    var moved = 0L
    /** Augmente quand l'élément choisi disparaît (film terminé, titre refusé) : le premier de la page prend le relais. */
    var lost by mutableIntStateOf(0)
        private set
    private var lostAt = 0L
    /** On est au menu : la page peut changer sans reprendre la main. */
    var away = false

    fun lose() {
        last = null
        held = null
        waiting = true
        lostAt = System.currentTimeMillis()
        lost++
    }

    /** L'arrivée sur le menu vaut choix, sauf quand le système s'y réfugie après une disparition. */
    fun leave() {
        away = true
        if (System.currentTimeMillis() - lostAt > 600) waiting = false
    }

    /** On demande la page : son premier élément prend la main dès qu'il existe, même si elle charge encore. */
    fun enter() {
        last = null
        held = null
        waiting = true
        lost++
    }

    /** Élément retiré pendant qu'on était au menu : plus rien ne doit y renvoyer. */
    fun forget(gone: FocusRequester) {
        if (last === gone) last = null
        if (held === gone) held = null
    }

    private var held: FocusRequester? = null

    /** Un écran se pose par-dessus : retient l'élément quitté, car le système donne d'abord la main au premier venu au retour. */
    fun hold() { held = last }

    /** Faux si l'élément n'est plus là. */
    suspend fun restore(): Boolean {
        val last = held ?: last ?: return false
        // La cible peut n'être placée qu'à l'image suivante.
        repeat(20) {
            withFrameNanos {}
            if (runCatching { last.requestFocus() }.getOrDefault(false)) return true
        }
        return false
    }
}

/** Position d'une page qui défile. Elle remonte quand son premier élément doit prendre la main : hors de l'écran, il n'existe pas et le menu resterait ouvert. */
@Composable
fun rememberPageList(): LazyListState {
    val list = rememberLazyListState()
    val memory = LocalMemory.current
    LaunchedEffect(memory.lost) { if (memory.lost > 0) list.scrollToItem(0) }
    return list
}

val LocalMemory = compositionLocalOf { Memory() }
/** Faux quand un autre écran est posé par-dessus : ni bande-annonce ni chargement. */
val LocalActive = compositionLocalOf { true }

/**
 * Élément sur lequel la télécommande s'arrête. Le choix se voit à un anneau franc, sans mouvement :
 * c'est l'écran autour qui répond.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Tile(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    corner: Dp = 8.dp,
    ring: Color = LocalSkin.current.accent,
    shape: Shape = RoundedCornerShape(corner),
    onLongClick: (() -> Unit)? = null,
    initial: Boolean = false,
    onFocus: () -> Unit = {},
    align: Alignment = Alignment.TopStart,
    content: @Composable BoxScope.(focused: Boolean) -> Unit
) {
    val requester = remember { FocusRequester() }
    val memory = LocalMemory.current
    var focused by remember { mutableStateOf(false) }
    // Selon les cas, le système annonce la perte juste avant de retirer l'élément.
    var left by remember { mutableLongStateOf(0) }
    if (initial) LaunchedEffect(memory.lost) {
        // Autant d'images qu'il faut : une télé occupée à charger peut tarder à placer la page.
        while (memory.waiting) {
            withFrameNanos {}
            if (memory.waiting && runCatching { requester.requestFocus() }.getOrDefault(false)) break
        }
    }
    DisposableEffect(Unit) { onDispose { if ((focused || !memory.away && System.currentTimeMillis() - left < 150) && memory.last === requester) memory.lose() else memory.forget(requester) } }
    Box(
        modifier
            .drawWithContent {
                drawContent()
                // À l'intérieur du bord : l'élément choisi garde sa taille et ne déborde sur rien.
                if (focused && ring != Color.Transparent) {
                    val width = 4.dp.toPx()
                    val line = 1.5.dp.toPx()
                    val radius = corner.toPx()
                    fun edge(color: Color, inset: Float, thick: Float) = drawRoundRect(
                        color, Offset(inset, inset), Size(size.width - 2 * inset, size.height - 2 * inset), CornerRadius((radius - inset).coerceAtLeast(0f)), Stroke(thick)
                    )
                    // Filet sombre : l'anneau reste net sur une affiche claire ou de sa couleur.
                    edge(Night, width + line / 2, line)
                    edge(ring, width / 2, width)
                }
            }
            .focusRequester(requester)
            .onFocusChanged {
                if (it.isFocused && !focused) {
                    memory.last = requester
                    memory.waiting = false
                    memory.away = false
                    memory.moved = System.currentTimeMillis()
                    onFocus()
                }
                if (focused && !it.isFocused) left = System.currentTimeMillis()
                focused = it.isFocused
            }
            .combinedClickable(remember { MutableInteractionSource() }, null, onLongClick = onLongClick, onClick = onClick)
            .then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier)
            .clip(shape),
        align
    ) { content(focused) }
}

/** L'élément choisi se cale toujours au même endroit : l'œil ne cherche pas, c'est le contenu qui défile. */
@OptIn(ExperimentalFoundationApi::class)
class Pinned(var at: Float) : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float = offset - at
}

@Composable
fun Modifier.clickableQuiet(onClick: () -> Unit): Modifier =
    clickable(remember { MutableInteractionSource() }, null, onClick = onClick)

/** Les flèches ne sortent pas de cet élément. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
fun Modifier.focusTrap(): Modifier = focusProperties { onExit = { if (requestedFocusDirection != androidx.compose.ui.focus.FocusDirection.Enter) cancelFocusChange() } }.focusGroup()

fun Modifier.clipCircle(): Modifier = clip(androidx.compose.foundation.shape.CircleShape)

@Composable
fun Modifier.focusableQuiet(): Modifier = focusable(interactionSource = remember { MutableInteractionSource() })

fun kotlinx.coroutines.CoroutineScope.launch0(action: suspend () -> Unit) = launch { action() }

/** Pose un volet sur la page, puis rend la main à l'élément qui l'avait ouvert. */
@Composable
fun Aside(open: Boolean, content: @Composable () -> Unit) {
    val before = LocalMemory.current
    var was by remember { mutableStateOf(false) }
    LaunchedEffect(open) {
        // L'action du volet a pu retirer la ligne d'où l'on venait.
        if (open) before.hold() else if (was && !before.restore()) before.enter()
        was = open
    }
    if (open) CompositionLocalProvider(LocalMemory provides remember { Memory() }, content = content)
}
