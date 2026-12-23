package tv.seance.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.dp
import tv.seance.R

/** Univers majeurs : l'image du film reste seule derrière le titre ; seuls changent la police et les cadres. */
internal val LEGENDS: Map<String, Skin> by lazy {
    mapOf(
        "star-wars" to Skin(corner = 4.dp, frame = { border(Color(0xFFFFE14D), 1.5.dp.toPx(), 4.dp) }),
        "marvel" to Skin(font = family(R.font.anton), corner = 0.dp, ring = Color(0xFFFFD84A), frame = {
            border(Color(0xFFF8F4EA), 4.dp.toPx())
            border(Color(0xFFD3202A), 1.5.dp.toPx(), inset = 4.dp.toPx())
        }),
        "dc" to Skin(font = family(R.font.barlow_condensed), corner = 0.dp, frame = {
            val w = 2.dp.toPx()
            val cut = 12.dp.toPx()
            val color = Color(0xFF8FC0FF)
            border(color, w)
            for ((x, y, d) in listOf(Triple(0f, 0f, 1), Triple(size.width, size.height, -1))) {
                drawPath(Path().apply { moveTo(x, y); lineTo(x + d * cut, y); lineTo(x, y + d * cut); close() }, Night)
                drawLine(color, Offset(x + d * cut, y), Offset(x, y + d * cut), w)
            }
        }),
        "harry-potter" to Skin(font = family(R.font.baskerville_italic), corner = 3.dp, frame = {
            border(Color(0xFFD8C08A), 4.dp.toPx())
            border(Color(0xFF6B4F22), 1.dp.toPx(), inset = 4.dp.toPx())
        }),
        "james-bond" to Skin(font = family(R.font.playfair), corner = 0.dp, frame = {
            border(Color(0xFF08080A), 5.dp.toPx())
            border(Color(0xFFE3C25C), 1.dp.toPx())
        }),
        "middle-earth" to Skin(font = family(R.font.metamorphous), corner = 3.dp, frame = {
            border(Color(0xFFD9B45A), 1.5.dp.toPx(), 3.dp)
            border(Color(0xFFD9B45A), 1.5.dp.toPx(), 2.dp, 4.dp.toPx())
        }),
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
        }),
        "matrix" to Skin(font = family(R.font.share_tech_mono), corner = 0.dp, frame = {
            var y = 0f
            while (y < size.height) { drawLine(Color(0x57001408), Offset(0f, y), Offset(size.width, y), 1.5f); y += 6f }
            border(Color(0xFF2BD96B), 1.dp.toPx())
        })
    )
}
