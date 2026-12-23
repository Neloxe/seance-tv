package tv.seance.ui

import android.graphics.Paint
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import tv.seance.R

/** Une couche est dessinée une seule fois, sur 960 × 360 ; la télé ne fait ensuite que la déplacer. `wide` : elle dépasse de ce cadre. */
class Layer(val move: (GraphicsLayerScope.(t: Float) -> Unit)? = null, val wide: Boolean = false, val draw: DrawScope.() -> Unit)

/** `loop` : le temps repart de zéro au lieu de revenir en arrière. */
class Decor(val period: Int, val loop: Boolean, vararg val layers: Layer)

private const val WIDTH = 960f
/** Rien ne se voit à gauche de LEFT ni sous BOTTOM : on ne calcule que le reste. */
private const val LEFT = 0.34f
private const val BOTTOM = 0.86f

@Composable
fun DecorView(decor: Decor, modifier: Modifier) {
    val time = rememberInfiniteTransition("décor").animateFloat(0f, 1f, infiniteRepeatable(tween(decor.period, easing = LinearEasing), if (decor.loop) RepeatMode.Restart else RepeatMode.Reverse), "décor")
    // Trente images par seconde suffisent à ces mouvements lents.
    val t = remember(decor) { (decor.period / 33).let { steps -> derivedStateOf { (time.value * steps).toInt() / steps.toFloat() } } }
    BoxWithConstraints(modifier) {
        val width = maxWidth * (1 - LEFT)
        val height = maxHeight
        // Le décor s'efface sous le titre, à gauche, et sous les rangées, en bas.
        Box(Modifier.align(Alignment.TopEnd).size(width, height * BOTTOM).graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen; clip = true }.drawWithContent {
            drawContent()
            drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), 0f, size.width * 0.4f), size = Size(size.width * 0.4f, size.height), blendMode = BlendMode.DstIn)
            val top = size.height * 0.81f
            drawRect(Brush.verticalGradient(listOf(Color.Black, Color.Transparent), top, size.height), Offset(0f, top), Size(size.width, size.height - top), blendMode = BlendMode.DstIn)
        }) {
            decor.layers.forEach { layer ->
                Canvas(Modifier.wrapContentSize(Alignment.TopStart, unbounded = true).size(width, height).graphicsLayer {
                    if (!layer.wide) compositingStrategy = CompositingStrategy.Offscreen
                    layer.move?.invoke(this, t.value)
                }) {
                    val unit = size.width / (WIDTH * (1 - LEFT))
                    scale(unit, unit, Offset.Zero) { translate(-LEFT * WIDTH, 0f) { layer.draw(this) } }
                }
            }
        }
    }
}

private fun path(text: String): Path = PathParser().parsePathString(text).toPath()

private fun DrawScope.halo(color: Color, center: Offset, radius: Float) = drawCircle(Brush.radialGradient(listOf(color, color.copy(alpha = 0f)), center, radius), radius, center)

private fun DrawScope.candle(x: Float, y: Float, s: Float) = translate(x, y) {
    scale(s, s, Offset.Zero) {
        halo(Color(0xBFFFB84D), Offset(0f, -16f), 46f)
        drawRoundRect(Color(0xFFF3E6C8), Offset(-7f, -2f), Size(14f, 58f), androidx.compose.ui.geometry.CornerRadius(3f))
        drawRect(Color(0x8CC9AD7C), Offset(2f, 0f), Size(5f, 55f))
        drawPath(FLAME, Color(0xFFFFD36B))
        drawPath(FLAME_CORE, Color(0xFFFFF6D8))
    }
}
private val FLAME by lazy { path("M0-30C7-18 7-10 0-4-7-10-7-18 0-30Z") }
private val FLAME_CORE by lazy { path("M0-19c3 6 3 10 0 14-3-4-3-8 0-14Z") }

private fun DrawScope.mist(vararg spots: Triple<Float, Float, Float>) = spots.forEach { (x, y, r) -> halo(Color(0x57CEE2C4), Offset(x, y), r) }

private const val GLYPHS = "アイウエオカキクケコサシスセソタチツテトナニヌネノハヒフヘホマミムメモヤユヨラリルレロワ0123456789"

/** Colonnes de code sur 360 de haut : deux copies l'une au-dessus de l'autre défilent sans raccord. */
private fun DrawScope.code(seed: Int, size: Float, strength: Float) {
    val random = Random(seed)
    val rows = (360 / size).toInt()
    val step = 360f / rows
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size }
    var x = 330f
    while (x < WIDTH) {
        val length = random.nextInt(rows / 2, rows - 2)
        val start = random.nextInt(rows)
        for (i in 0 until length) {
            val last = i == length - 1
            paint.color = if (last) 0xFFE6FFEE.toInt() else 0xFF2BFF7A.toInt()
            paint.alpha = (255 * strength * (0.12f + 0.88f * Math.pow(i / length.toDouble(), 1.6).toFloat())).toInt()
            drawContext.canvas.nativeCanvas.drawText(GLYPHS[random.nextInt(GLYPHS.length)].toString(), x, ((start + i) % rows + 1) * step - 2, paint)
        }
        x += size * 1.25f
    }
}

/** Univers majeurs : les mêmes décors que sur l'app Mac, entièrement dessinés. */
internal val LEGENDS: Map<String, Skin> by lazy {
    val city = path(CITY)
    val windows = path(WINDOWS)
    val barrel = path(BARREL)
    val claws = path(CLAWS)
    val ferns = FERNS.map { (color, text) -> Color(color) to path(text) }
    val peaks = Triple(path(FAR_PEAKS), path(PEAK_LIGHT), path(NEAR_PEAKS))
    mapOf(
        // Deux soleils couchants sous les étoiles.
        "star-wars" to Skin(corner = 4.dp, frame = { border(Color(0xFFFFE14D), 1.5.dp.toPx(), 4.dp) }, decor = Decor(5000, false,
            Layer({ t -> alpha = 0.6f + 0.4f * t }) {
                STARS.split(' ').forEach { star -> star.split(',').map { it.toFloat() }.let { (x, y, r, a) -> drawCircle(Color.White.copy(alpha = a), r * 0.8f, Offset(320 + x * 0.72f, y * 0.5f)) } }
            },
            Layer {
                drawRect(Brush.verticalGradient(0f to Color.Transparent, 1f to Color(0x99FF8A42), startY = 60f, endY = 280f), size = Size(WIDTH, 360f))
                halo(Color(0xA6FFBE5C), Offset(700f, 128f), 92f)
                drawCircle(Color(0xFFFFF3D0), 27f, Offset(700f, 128f))
                halo(Color(0xB3FF6E3A), Offset(806f, 160f), 68f)
                drawCircle(Color(0xFFFFD9B0), 17f, Offset(806f, 160f))
                drawPath(path("M0 360V236C170 200 290 254 450 222S730 176 960 214V360Z"), Color(0xFF2B1A22))
                drawPath(path("M0 360V262C210 240 370 278 580 250S850 226 960 244V360Z"), Color(0xFF140D16))
            }
        )),
        // La trame des vieux comics.
        "marvel" to Skin(font = family(R.font.anton), corner = 0.dp, ring = Color(0xFFFFD84A), frame = {
            border(Color(0xFFF8F4EA), 4.dp.toPx())
            border(Color(0xFFD3202A), 1.5.dp.toPx(), inset = 4.dp.toPx())
        }, decor = Decor(6000, false,
            Layer({ t -> alpha = 0.7f + 0.3f * t }) {
                val center = Offset(740f, 118f)
                val rays = Path().apply {
                    for (i in 0 until 20) {
                        val a = i * Math.PI / 10
                        moveTo(center.x, center.y)
                        for (edge in listOf(a, a + 0.122)) lineTo(center.x + 420 * cos(edge).toFloat(), center.y + 420 * sin(edge).toFloat())
                        close()
                    }
                }
                drawPath(rays, Brush.radialGradient(0.1f to Color.Transparent, 0.28f to Color(0xB3FF3C30), 1f to Color.Transparent, center = center, radius = 330f))
            },
            Layer {
                for (x in 380..960 step 11) for (y in 4..310 step 11) {
                    val share = ((x - 480) / 480f + y / 270f - 0.9f).coerceIn(0f, 1f)
                    if (share > 0.05f) drawCircle(Color(0xFFFFD84A).copy(alpha = 0.8f * share), 2.6f, Offset(x.toFloat(), y.toFloat()))
                }
            }
        )),
        // Les toits de la ville et le projecteur.
        "dc" to Skin(font = family(R.font.barlow_condensed), corner = 0.dp, frame = {
            val w = 2.dp.toPx()
            val cut = 12.dp.toPx()
            val color = Color(0xFF8FC0FF)
            border(color, w)
            for ((x, y, d) in listOf(Triple(0f, 0f, 1), Triple(size.width, size.height, -1))) {
                drawPath(Path().apply { moveTo(x, y); lineTo(x + d * cut, y); lineTo(x, y + d * cut); close() }, Night)
                drawLine(color, Offset(x + d * cut, y), Offset(x, y + d * cut), w)
            }
        }, decor = Decor(12000, false,
            Layer { drawRect(Brush.verticalGradient(0f to Color.Transparent, 1f to Color(0xC7143C82), startY = 0f, endY = 270f), size = Size(WIDTH, 360f)) },
            Layer({ t -> transformOrigin = TransformOrigin((0.76f - LEFT) / (1 - LEFT), 0.66f); rotationZ = -20f + 32f * t }, wide = true) {
                drawPath(path("M727 238H733L830-160H630Z"), Brush.verticalGradient(0f to Color(0x0FAAD0FF), 1f to Color(0x99E2F0FF), startY = -60f, endY = 238f))
            },
            Layer { translate(396f, 134f) { scale(0.47f, 0.47f, Offset.Zero) {
                drawPath(city, Color(0xFF040A16))
                drawRect(Color(0xFF040A16), Offset(0f, 318f), Size(1300f, 200f))
                drawPath(windows, Color(0xCCFFD98A))
            } } }
        )),
        // Les bougies de la Grande Salle.
        "harry-potter" to Skin(font = family(R.font.baskerville_italic), corner = 3.dp, frame = {
            border(Color(0xFFD8C08A), 4.dp.toPx())
            border(Color(0xFF6B4F22), 1.dp.toPx(), inset = 4.dp.toPx())
        }, decor = Decor(9000, false,
            Layer({ t -> translationY = (t - 0.5f) * 14.dp.toPx() }) { candle(545f, 40f, 0.6f); candle(650f, 48f, 0.6f); candle(806f, 200f, 0.6f); candle(905f, 140f, 0.55f) },
            Layer({ t -> translationY = (0.5f - t) * 18.dp.toPx() }) { candle(575f, 200f, 0.8f); candle(600f, 96f, 0.75f); candle(735f, 120f, 1.15f); candle(860f, 70f, 0.85f) }
        )),
        // Le canon et ses ronds blancs.
        "james-bond" to Skin(font = family(R.font.playfair), corner = 0.dp, frame = {
            border(Color(0xFF08080A), 5.dp.toPx())
            border(Color(0xFFE3C25C), 1.dp.toPx())
        }, decor = Decor(9000, true,
            Layer {
                drawRect(Brush.horizontalGradient(0.4f to Color.Transparent, 0.75f to Color(0xD1060608), startX = 0f, endX = WIDTH), size = Size(WIDTH, 360f))
                translate(684f, 26f) { scale(0.54f, 0.54f, Offset.Zero) {
                    val center = Offset(200f, 200f)
                    drawCircle(Color(0xFF0A0A0C), 197f, center)
                    drawPath(barrel, Brush.radialGradient(0.45f to Color(0xFF26272B), 0.72f to Color(0xFF8D8F95), 1f to Color(0xFF1A1B1E), center = center, radius = 196f))
                    drawCircle(Color(0xFF0A0A0C), 92f, center)
                    drawCircle(Color(0xFFF6F4EE), 80f, center)
                } }
            },
            Layer({ t ->
                val step = (t * 9).toInt()
                alpha = if (step in 1..3) 0.95f else 0f
                translationX = (step - 1).coerceIn(0, 2) * 62.dp.toPx()
            }) { drawCircle(Color(0xFFF6F4EE), 22f, Offset(520f, 134f)) }
        )),
        // L'anneau de feu au-dessus des montagnes.
        "middle-earth" to Skin(font = family(R.font.metamorphous), corner = 3.dp, frame = {
            border(Color(0xFFD9B45A), 1.5.dp.toPx(), 3.dp)
            border(Color(0xFFD9B45A), 1.5.dp.toPx(), 2.dp, 4.dp.toPx())
        }, decor = Decor(4500, false,
            Layer({ t -> alpha = 0.6f + 0.4f * t }) {
                val center = Offset(752f, 96f)
                halo(Color(0x70FF781E), center, 190f)
                for (i in 1..7) drawOval(Color(0x1FFF6A14), Offset(center.x - 66, center.y - 60), Size(132f, 120f), style = Stroke(12f + i * 5))
            },
            Layer {
                val box = Offset(752f - 66, 96f - 60)
                val oval = Size(132f, 120f)
                drawOval(Brush.linearGradient(listOf(Color(0xFFFFF0B0), Color(0xFFE0A030), Color(0xFFFFDF85), Color(0xFFA8661A)), box, box + Offset(110f, 130f)), box, oval, style = Stroke(12f))
                drawOval(Color(0xCCFF5A10), box, oval, style = Stroke(2f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 3f, 2f, 4f, 10f, 3f, 4f, 2f))))
                translate(0f, 62f) { scale(0.8f, 0.72f, Offset.Zero) {
                    drawPath(peaks.first, Color(0xFF2A2C1C))
                    drawPath(peaks.second, Brush.verticalGradient(listOf(Color(0xFF5A4825), Color(0x005A4825)), 110f, 250f))
                    drawPath(peaks.third, Color(0xFF12150D))
                } }
                drawRect(Color(0xFF12150D), Offset(0f, 320f), Size(WIDTH, 40f))
            }
        )),
        // La jungle, les griffes et la clôture.
        "jurassic" to Skin(font = family(R.font.zilla_slab), corner = 4.dp, frame = {
            val h = 7.dp.toPx()
            clipRect(bottom = h) {
                drawRect(Color(0xFF15150F))
                var x = -h
                while (x < size.width) {
                    drawPath(Path().apply { moveTo(x, h); lineTo(x + h, 0f); lineTo(x + 2 * h, 0f); lineTo(x + h, h); close() }, Color(0xFFFFC72E))
                    x += 2 * h
                }
            }
        }, decor = Decor(20000, false,
            Layer {
                translate(414f, 0f) { scale(0.68f, 0.68f, Offset.Zero) { ferns.forEach { (color, leaf) -> drawPath(leaf, color) } } }
                translate(560f, 30f) { scale(0.62f, 0.62f, Offset.Zero) {
                    drawPath(claws, Color(0x40FF6A1E), style = Stroke(12f))
                    drawPath(claws, Color(0xFF0A0703))
                    drawPath(claws, Color(0xFFFF8A2E), style = Stroke(2.5f))
                } }
            },
            Layer({ t -> translationX = (t - 0.5f) * 130.dp.toPx() }, wide = true) { mist(Triple(520f, 250f, 170f), Triple(840f, 262f, 190f)) },
            Layer({ t -> translationX = (0.5f - t) * 170.dp.toPx() }, wide = true) { mist(Triple(690f, 270f, 200f)) }
        )),
        // La pluie de code.
        "matrix" to Skin(font = family(R.font.share_tech_mono), corner = 0.dp, frame = {
            var y = 0f
            while (y < size.height) { drawLine(Color(0x57001408), Offset(0f, y), Offset(size.width, y), 1.5f); y += 6f }
            border(Color(0xFF2BD96B), 1.dp.toPx())
        }, decor = Decor(16000, true,
            Layer { drawRect(Brush.horizontalGradient(0.34f to Color.Transparent, 0.7f to Color(0xC7000C05), startX = 0f, endX = WIDTH), size = Size(WIDTH, 360f)) },
            *listOf(0, 1).flatMap { copy ->
                listOf(
                    Layer({ t -> translationY = (t - copy) * size.height }) { code(5, 10f, 0.5f) },
                    Layer({ t -> translationY = ((t * 2) % 1 - copy) * size.height }) { code(3, 15f, 1f) }
                )
            }.toTypedArray()
        ))
    )
}
