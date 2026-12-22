@file:OptIn(ExperimentalTextApi::class)

package tv.seance.ui

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tv.seance.R

val Night = Color(0xFF0C1518)
val Panel = Color(0xFF142125)
val Line = Color(0xFF2A3B40)
val Ink = Color(0xFFEDF1EA)
val Muted = Color(0xFFA3B3B2)
val Lamp = Color(0xFFFFBD73)
val LampInk = Color(0xFF2A1703)

private fun variable(font: Int, vararg weights: Int) = FontFamily(
    weights.map { Font(font, FontWeight(it), variationSettings = FontVariation.Settings(FontVariation.weight(it))) }
)
val Display = variable(R.font.bricolage, 650, 750)
private val Body = variable(R.font.instrument, 400, 600)

/** Tailles lisibles à trois mètres. */
object Type {
    val hero = TextStyle(fontFamily = Display, fontWeight = FontWeight(750), fontSize = 36.sp, lineHeight = 38.sp, letterSpacing = (-0.5).sp)
    val title = TextStyle(fontFamily = Display, fontWeight = FontWeight(650), fontSize = 28.sp, lineHeight = 32.sp)
    val heading = TextStyle(fontFamily = Display, fontWeight = FontWeight(650), fontSize = 18.sp, lineHeight = 22.sp)
    val body = TextStyle(fontFamily = Body, fontWeight = FontWeight(400), fontSize = 15.sp, lineHeight = 21.sp)
    val strong = body.copy(fontWeight = FontWeight(600))
    val small = body.copy(fontSize = 13.sp, lineHeight = 17.sp)
}

/** Marges qui restent visibles sur les téléviseurs qui rognent les bords. */
val Edge = 48.dp
val EdgeY = 27.dp
/** Bord gauche du contenu, à droite du menu réduit. */
val Start = 88.dp

@Composable
fun T(text: String, style: TextStyle = Type.body, modifier: Modifier = Modifier, color: Color = Ink, lines: Int = Int.MAX_VALUE, align: TextAlign = TextAlign.Unspecified) =
    BasicText(text, modifier, style.copy(color = color, textAlign = align), maxLines = lines, overflow = TextOverflow.Ellipsis)
