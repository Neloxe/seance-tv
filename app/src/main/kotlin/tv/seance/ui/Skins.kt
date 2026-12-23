package tv.seance.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import tv.seance.R
import tv.seance.core.UniverseLook

/** Ambiance d'un univers : couleur, police, cadre des affiches et décor derrière le titre. */
class Skin(
    val accent: Color = Lamp, val font: FontFamily = Display, val corner: Dp = 8.dp,
    val frame: (DrawScope.() -> Unit)? = null,
    /** Couleur de la sélection : elle doit trancher sur les cadres et les affiches de l'univers. */
    val ring: Color = accent,
    /** `t` va et vient lentement de 0 à 1. */
    val aura: (DrawScope.(t: Float) -> Unit)? = null,
    /** Décor en plusieurs couches, de l'arrière à l'avant. */
    val decor: Decor? = null
)

val LocalSkin = compositionLocalOf { Skin() }

internal fun family(font: Int) = FontFamily(Font(font))
private fun hex(text: String) = Color(android.graphics.Color.parseColor(text))

fun skinOf(look: UniverseLook?, franchise: String?): Skin {
    val accent = look?.let { hex(it.accent) } ?: Lamp
    val chosen = HORROR[franchise] ?: LEGENDS[franchise] ?: return Skin(accent)
    return Skin(accent, chosen.font, chosen.corner, chosen.frame, chosen.ring, chosen.aura, chosen.decor)
}

@Composable
fun Aura(skin: Skin, modifier: Modifier) {
    skin.decor?.let { DecorView(it, modifier) }
    val aura = skin.aura ?: return
    val t by rememberInfiniteTransition("décor").animateFloat(0f, 1f, infiniteRepeatable(tween(5000, easing = LinearEasing), RepeatMode.Reverse), "décor")
    Canvas(modifier) { aura(t) }
}

internal fun DrawScope.border(color: Color, width: Float, radius: Dp = 0.dp, inset: Float = 0f, effect: PathEffect? = null) = drawRoundRect(
    color, Offset(inset + width / 2, inset + width / 2), Size(size.width - 2 * inset - width, size.height - 2 * inset - width), CornerRadius(radius.toPx()), Stroke(width, pathEffect = effect)
)

private fun DrawScope.glow(color: Color, x: Float, y: Float, radius: Float) {
    val center = Offset(size.width * x, size.height * y)
    drawCircle(Brush.radialGradient(listOf(color, Color.Transparent), center, size.width * radius), size.width * radius, center)
}

private fun DrawScope.blade(color: Color, a: Float, b: Float) = drawPath(Path().apply {
    moveTo(size.width * a, 0f); lineTo(size.width * b, 0f); lineTo(size.width * 0.66f, size.height * 0.8f); close()
}, color)

private val BRANCHES = listOf(
    13f to "M720 330C640 318 590 250 500 262M720 60C640 92 600 70 520 118",
    7f to "M500 262C450 268 424 300 372 292M600 280C572 236 540 220 522 178M640 312C600 340 560 330 530 372M520 118C480 142 452 130 410 164M600 82C580 50 548 40 536 0",
    3.5f to "M372 292C340 288 322 306 290 300M430 288C410 262 384 258 372 232M522 178C518 158 498 150 490 134M530 372C510 392 484 388 466 414M410 164C384 184 360 176 332 198M462 138C446 116 420 112 408 88"
).map { (width, path) -> width to PathParser().parsePathString(path).toPath() }

/** Les mêmes gestes que sur l'app Mac, avec des polices libres : celles du Mac ne peuvent pas être copiées sur la télé. */
private val HORROR: Map<String, Skin> by lazy {
    mapOf(
        // La bougie et l'album de photos des Warren.
        "conjuring" to Skin(font = family(R.font.baskerville_italic), corner = 2.dp, frame = {
            val w = 5.dp.toPx()
            border(Color(0xFFE2D6BB), w)
            drawRect(Color(0xFFE2D6BB), Offset(0f, size.height - 3 * w), Size(size.width, 3 * w))
        }, aura = { t -> glow(Color(0xFFFFB254).copy(alpha = 0.22f + 0.12f * kotlin.math.abs(kotlin.math.sin(t * 9))), 0.74f, 0.75f, 0.3f) }),
        // Le coup de couteau.
        "scream" to Skin(font = family(R.font.barlow_condensed), corner = 0.dp, aura = {
            blade(Color(0xFFE3273A), 0.94f, 0.953f)
            blade(Color(0xFFF5F3F4), 0.953f, 0.958f)
        }),
        // La lueur de la citrouille.
        "halloween" to Skin(font = family(R.font.zilla_slab), ring = Ink, corner = 6.dp, frame = { border(Color(0xFFFF8C26), 3.dp.toPx(), 6.dp) }, aura = { t -> glow(Color(0xFFFF8414).copy(alpha = 0.3f + 0.12f * t), 0.72f, 0.7f, 0.36f) }),
        // La brume du lac.
        "vendredi-13" to Skin(font = family(R.font.special_elite), corner = 3.dp, frame = { border(Color(0xFF5B3F28), 5.dp.toPx()) }, aura = { t ->
            val fog = Color(0xFFC4DEE2)
            glow(fog.copy(alpha = 0.16f), 0.42f + t * 0.1f, 0.8f, 0.24f)
            glow(fog.copy(alpha = 0.14f), 0.78f - t * 0.12f, 0.72f, 0.28f)
        }),
        // Le carrelage de la salle de bains.
        "saw" to Skin(font = family(R.font.courier_prime), corner = 0.dp, aura = {
            val step = 36.dp.toPx()
            val color = Color(0x1FD6DEB4)
            var x = 0f
            while (x < size.width) { drawLine(color, Offset(x, 0f), Offset(x, size.height), 2f); x += step }
            var y = 0f
            while (y < size.height) { drawLine(color, Offset(0f, y), Offset(size.width, y), 2f); y += step }
        }),
        // La grille laser et l'écran de surveillance.
        "resident-evil" to Skin(font = family(R.font.share_tech_mono), corner = 0.dp, frame = {
            val c = Color(0xFFFF5A60)
            val inset = 5.dp.toPx()
            val arm = 12.dp.toPx()
            for ((x, dx) in listOf(inset to arm, size.width - inset to -arm)) for ((y, dy) in listOf(inset to arm, size.height - inset to -arm)) {
                drawLine(c, Offset(x, y), Offset(x + dx, y), 3f)
                drawLine(c, Offset(x, y), Offset(x, y + dy), 3f)
            }
        }, aura = { t ->
            val step = 60.dp.toPx()
            for (i in 6..16) for (side in listOf(1f, -1f)) {
                val x = i * step + if (side < 0) size.height * 0.67f else 0f
                drawLine(Color(0xFFFF343C).copy(alpha = (i - 5) * 0.045f * (0.7f + 0.3f * t)), Offset(x, 0f), Offset(x - side * size.height * 0.67f, size.height), 2f)
            }
        }),
        // Le pull rayé et les points de suture.
        "chucky" to Skin(font = family(R.font.patrick_hand), corner = 12.dp, frame = {
            border(Color(0xFFC5282F), 3.dp.toPx(), 12.dp)
            border(Color(0xFFF3ECD9), 1.5.dp.toPx(), 9.dp, 6.dp.toPx(), PathEffect.dashPathEffect(floatArrayOf(10f, 8f)))
        }, aura = {
            var x = size.width
            for ((color, width) in listOf(0xFFC5282F to 8, 0xFF2F6FB0 to 6, 0xFFE9E2CF to 4, 0xFF3F8B4C to 6, 0xFFC5282F to 8)) {
                x -= width.dp.toPx()
                drawRect(Color(color), Offset(x, 0f), Size(width.dp.toPx(), size.height * 1.5f))
            }
        }),
        // Les branches et la reliure du livre.
        "evil-dead" to Skin(font = family(R.font.metamorphous), corner = 10.dp, frame = { border(Color(0xFF4A2A1C), 6.dp.toPx(), 10.dp) }, aura = {
            val k = size.height / 440
            translate(size.width - 700 * k) {
                scale(k, k, Offset.Zero) { for ((width, path) in BRANCHES) drawPath(path, Color(0xFF070302), style = Stroke(width, cap = StrokeCap.Round)) }
            }
        }),
        // Le plan de vol.
        "destination-finale" to Skin(font = family(R.font.barlow_condensed), corner = 8.dp, frame = {
            drawLine(Color(0xFFDDE6E8), Offset(0f, size.height * 0.86f), Offset(size.width, size.height * 0.86f), 3f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f)))
        }, aura = {
            val color = Color(0xCCE8F3F7)
            val from = Offset(size.width * 0.5f, size.height * 0.7f)
            val to = Offset(size.width * 0.93f, size.height * 0.42f)
            drawPath(Path().apply { moveTo(from.x, from.y); quadraticTo(size.width * 0.7f, size.height * 0.02f, to.x, to.y) }, color, style = Stroke(3f, cap = StrokeCap.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 14f))))
            drawCircle(color, 7f, from)
            val r = 14f
            drawLine(Color(0xFFFF6A5C), to + Offset(-r, -r), to + Offset(r, r), 6f)
            drawLine(Color(0xFFFF6A5C), to + Offset(r, -r), to + Offset(-r, r), 6f)
        }),
        // La porte rouge.
        "insidious" to Skin(font = family(R.font.playfair), corner = 2.dp, frame = { border(Color(0xFFFF4A5C), 1.5.dp.toPx()) }, aura = { t ->
            glow(Color(0xFFD60E22).copy(alpha = 0.3f + 0.2f * t), 0.86f, 0.55f, 0.22f)
            val w = 74.dp.toPx()
            val h = 150.dp.toPx()
            val left = size.width * 0.86f - w / 2
            val top = size.height * 0.86f - h
            drawRect(Color(0xFF22040A), Offset(left - 8, top - 8), Size(w + 16, h + 8))
            drawRect(Brush.verticalGradient(listOf(Color(0xFFC21427), Color(0xFF76101C)), top, top + h), Offset(left, top), Size(w, h))
            for (y in listOf(0.08f, 0.54f)) drawRect(Color(0xFF5E0612), Offset(left + w * 0.17f, top + h * y), Size(w * 0.66f, h * 0.36f))
            drawCircle(Color(0xFFFFD9A0), 5f, Offset(left + w * 0.9f, top + h * 0.52f))
        }),
        // L'alerte officielle.
        "american-nightmare" to Skin(font = family(R.font.anton), corner = 0.dp, frame = {
            listOf(0xFFC81F30, 0xFFF2F0FA, 0xFF3454C4).forEachIndexed { i, c -> drawRect(Color(c), Offset(size.width * i / 3, 0f), Size(size.width / 3 + 1, 5.dp.toPx())) }
        }, aura = { t ->
            glow(Color(0xFFFF2230).copy(alpha = 0.2f + 0.22f * t), 0.98f, 0.4f, 0.3f)
            glow(Color(0xFF325CFF).copy(alpha = 0.42f - 0.22f * t), 0.55f, 0f, 0.28f)
        })
    )
}
