package tv.seance.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

/** La salle du logo : un écran, quatre fauteuils au fond, trois devant, et le vôtre éclairé. Repère du dessin : 212 à 812. */
private val SEATS = listOf(311f to 622f, 445f to 622f, 579f to 622f, 713f to 622f, 344f to 765f, 512f to 765f, 680f to 765f)
private const val BACK_ROW = 4
private const val YOU = 5
const val COUNTDOWN = 8

private val Seat = Color(0xFF4A6268)
private val Dark = Color(0xFF25363B)
private val Off = Color(0xFF1B2B30)

private fun clamp(x: Float) = x.coerceIn(0f, 1f)
private fun mix(a: Float, b: Float, k: Float) = a + (b - a) * k
private fun smooth(x: Float) = if (x < 0.5f) 4 * x * x * x else 1 - (-2 * x + 2).pow(3) / 2
private fun slow(x: Float) = 1 - (1 - x).pow(3)
private fun spring(x: Float) = if (x <= 0) 0f else if (x >= 1) 1f else 1 - cos(x * 9) * exp(-x * 5.5f)
private fun ramp(t: Float, from: Float, to: Float, ease: (Float) -> Float = ::smooth) = ease(clamp((t - from) / (to - from)))
private fun tint(a: Color, b: Color, k: Float) = lerp(a, b, clamp(k))
private fun own(i: Int) = if (i == YOU) Lamp else Seat

/** Une image de la salle. Les scènes n'animent que les formes du logo. */
class Frame {
    class Part(var color: Color) {
        var alpha = 1f; var dx = 0f; var dy = 0f; var sx = 1f; var sy = 1f; var angle = 0f
        /** Échelle depuis la base du fauteuil plutôt que son centre. */
        var fromBase = false
    }
    val screen = Part(Lamp)
    val seats = List(SEATS.size) { Part(own(it)) }
    /** Amorce de film : part du disque, et son opacité. */
    var sector = 0f; var sectorAlpha = 0f; var cross = 0f
    var torch: Offset? = null; var torchPower = 0f
}

/** `input` : avancement ou secondes restantes selon la scène. Rend true quand elle est finie. */
typealias Scene = Frame.(t: Float, input: Float) -> Boolean

private fun Frame.light(i: Int, on: Float, bounce: Float = 1f) = seats[i].run {
    color = tint(Dark, own(i), on); fromBase = true; sy = mix(0.78f, 1f, bounce)
}

/** Halo de la lampe torche : il touche aussi les fauteuils voisins. */
private fun Frame.shine(x: Float, y: Float, power: Float, base: Color) {
    torch = Offset(x, y - 6)
    torchPower = 0.13f * power
    seats.forEachIndexed { i, seat ->
        val (sx, sy) = SEATS[i]
        seat.color = tint(base, Lamp, exp(-((sx - x).pow(2) + (sy - y).pow(2)) / (105f * 105f)) * power)
    }
}

object Scenes {
    /** Au lancement : les fauteuils arrivent, l'écran s'ouvre et les éclaire. */
    val opening: Scene = { t, _ ->
        val glow = ramp(t, 0.8f, 1.3f, ::slow) - ramp(t, 1.55f, 1.9f)
        seats.forEachIndexed { i, seat ->
            val up = spring(clamp((t - i * 0.06f) / 0.7f))
            seat.dy = (1 - up) * 70
            seat.alpha = clamp(up * 2)
            seat.color = if (i == YOU) tint(Seat, Lamp, ramp(t, 1.3f, 1.6f)) else tint(Seat, Color(0xFFB39A78), glow * (if (i < BACK_ROW) 0.6f else 0.25f))
        }
        val line = ramp(t, 0.6f, 0.75f)
        screen.alpha = line
        screen.sx = mix(0.5f, 1f, line)
        screen.sy = maxOf(0.02f, ramp(t, 0.8f, 1.25f, ::spring))
        t > 2
    }

    val loading: Scene = { t, _ ->
        val u = (t / 2.8f) % 1
        val back = u < 0.5f
        val sweep = ((1 - cos((if (back) u * 2 else u * 2 - 1) * PI)) / 2).toFloat()
        shine(if (back) mix(270f, 750f, sweep) else mix(750f, 270f, sweep), mix(622f, 765f, ramp(u, 0.44f, 0.56f) - ramp(u, 0.94f, 1f)), 1f, Seat)
        screen.alpha = 0.4f
        false
    }

    /** Avant le film : le noir se fait, puis l'amorce tourne tant que la vidéo n'est pas prête. */
    val leader: Scene = { t, _ ->
        seats.forEachIndexed { i, seat ->
            val from = if (i == YOU) 0.6f else if (i < BACK_ROW) 0.05f else 0.3f
            seat.color = tint(own(i), Off, ramp(t, from, from + 0.55f))
        }
        val on = ramp(t, 0.8f, 1.1f)
        sector = (t * 0.8f) % 1
        sectorAlpha = 0.9f * on
        cross = 0.45f * on
        false
    }

    private val ARRIVING = listOf(1, 2, 0, 3, 4, 6, YOU)

    /** Import : le total n'est pas connu, la salle se remplit et recommence. */
    val arriving: Scene = { time, _ ->
        val t = time % 6.4f
        val gone = ramp(t, 5.8f, 6.3f)
        ARRIVING.forEachIndexed { k, i ->
            val from = 0.2f + k * 0.65f
            light(i, ramp(t, from, from + 0.3f) - gone, spring(clamp((t - from) / 0.7f)))
        }
        false
    }

    /** La salle se remplit selon l'avancement, de 0 à 1. */
    val filling: Scene = { _, ratio ->
        ARRIVING.forEachIndexed { k, i -> light(i, clamp(ratio * SEATS.size - k)) }
        false
    }

    private val LEAVING = listOf(0, 3, 4, 6, 1, 2)

    /** Avant l'épisode suivant : les autres fauteuils s'éteignent, le vôtre reste allumé. */
    val emptying: Scene = { t, _ ->
        sector = clamp(1 - t / COUNTDOWN)
        sectorAlpha = 0.75f
        seats.indices.forEach { i ->
            val turn = LEAVING.indexOf(i)
            light(i, if (turn < 0) 1f else 1 - ramp(t, 0.6f + turn * 1.05f, 1.1f + turn * 1.05f))
        }
        false
    }

    /** Erreur : l'image saute, puis l'écran s'éteint. Seule votre veilleuse respire encore. */
    val broken: Scene = { t, _ ->
        val jammed = t > 0.3f && t < 1.3f
        val off = ramp(t, 1.25f, 1.45f)
        screen.alpha = if (jammed) 0.6f + 0.4f * sin(t * 39) else 1 - off * 0.86f
        screen.dx = if (jammed) sin(t * 61) * 7 else 0f
        screen.dy = if (jammed) ((t * 3.1f) % 1) * 20 - 10 else 0f
        screen.sy = mix(1f, 0.04f, ramp(t, 1.35f, 1.6f))
        seats.forEachIndexed { i, seat ->
            seat.color = if (i == YOU) tint(Lamp, Color(0xFF5D4A35), if (t > 1.6f) 0.5f - 0.3f * cos((t - 1.6f) * 2) else off * 0.2f) else tint(Seat, Dark, off)
        }
        false
    }

    /** Rien trouvé : la lampe fouille une salle vide, revient, et votre fauteuil hausse les épaules. */
    val nothing: Scene = { time, _ ->
        // Le départ différé évite un clignotement pendant la frappe.
        val t = time - 0.35f
        val stops = listOf(0f to 0, 0.8f to 3, 1.2f to 6, 1.8f to 4, 2.4f to YOU)
        val at = stops.indexOfLast { t >= it.first }.coerceIn(0, stops.size - 2)
        val k = ramp(t, stops[at].first, stops[at + 1].first)
        val (from, to) = SEATS[stops[at].second] to SEATS[stops[at + 1].second]
        shine(mix(from.first, to.first, k), mix(from.second, to.second, k), ramp(t, -0.2f, 0.1f) - ramp(t, 2.4f, 2.7f), Dark)
        screen.alpha = 0.14f
        seats[YOU].run {
            fromBase = true
            if (t > 2.6f && t < 3.5f) angle = sin((t - 2.6f) * 14) * 7 * (1 - (t - 2.6f) / 0.9f)
            if (t > 2.2f) color = tint(Dark, Lamp, ramp(t, 2.2f, 2.5f))
        }
        t > 3.6f
    }
}

private val ScreenPath = Path().apply {
    moveTo(227f, 280f); quadraticTo(222f, 250f, 252f, 250f); lineTo(772f, 250f); quadraticTo(802f, 250f, 797f, 280f)
    lineTo(763f, 470f); quadraticTo(758f, 500f, 728f, 500f); lineTo(296f, 500f); quadraticTo(266f, 500f, 261f, 470f); close()
}
private val SeatPaths = SEATS.mapIndexed { i, (x, _) ->
    val (half, top, middle, base) = if (i < BACK_ROW) listOf(48f, 574f, 622f, 672f) else listOf(60f, 704f, 764f, 826f)
    Path().apply {
        moveTo(x - half, base); lineTo(x - half, middle); quadraticTo(x - half, top, x, top)
        quadraticTo(x + half, top, x + half, middle); lineTo(x + half, base); close()
    }
}

private fun DrawScope.part(part: Frame.Part, path: Path, pivot: Offset) = withTransform({
    translate(part.dx, part.dy)
    rotate(part.angle, pivot)
    scale(part.sx, part.sy, pivot)
}) { drawPath(path, part.color, clamp(part.alpha)) }

private fun DrawScope.hall(frame: Frame) = withTransform({
    scale(size.width / 600, size.height / 600, Offset.Zero)
    translate(-212f, -212f)
}) {
    part(frame.screen, ScreenPath, Offset(512f, 375f))
    if (frame.sectorAlpha > 0) drawArc(Night, -90f, frame.sector * 360, true, Offset(416f, 279f), Size(192f, 192f), clamp(frame.sectorAlpha))
    if (frame.cross > 0) {
        drawLine(Night, Offset(512f, 262f), Offset(512f, 488f), 6f, StrokeCap.Butt, alpha = clamp(frame.cross))
        drawLine(Night, Offset(400f, 375f), Offset(624f, 375f), 6f, StrokeCap.Butt, alpha = clamp(frame.cross))
    }
    frame.seats.forEachIndexed { i, seat ->
        val (x, y) = SEATS[i]
        part(seat, SeatPaths[i], Offset(x, if (!seat.fromBase) y else if (i < BACK_ROW) 672f else 826f))
    }
    frame.torch?.let { drawCircle(Lamp, 105f, it, clamp(frame.torchPower)) }
}

/** Sans scène, la salle est fixe : c'est le logo. */
@Composable
fun Hall(size: Dp, modifier: Modifier = Modifier, scene: Scene? = null, input: Float = 0f) {
    var time by remember(scene) { mutableFloatStateOf(0f) }
    val latest by rememberUpdatedState(input)
    if (scene != null) LaunchedEffect(scene) {
        val start = withFrameNanos { it }
        do {
            val t = withFrameNanos { it - start } / 1e9f
            time = t
        } while (!Frame().scene(t, latest))
    }
    Canvas(modifier.size(size).aspectRatio(1f)) { hall(Frame().also { f -> scene?.let { f.it(time, latest) } }) }
}
