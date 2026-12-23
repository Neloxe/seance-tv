package tv.seance.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Tracés au trait, sur une grille de 24. */
enum class Icon(val path: String, val filled: Boolean = false) {
    SEARCH("M10.5 4a6.5 6.5 0 1 0 0 13a6.5 6.5 0 1 0 0-13M15.5 15.5L20.5 20.5"),
    HOME("M4 11L12 4L20 11V20H14.5V14.5H9.5V20H4Z"),
    MOVIES("M4 5H20V19H4ZM8 5V19M16 5V19M4 9.6H8M4 14.4H8M16 9.6H20M16 14.4H20"),
    SERIES("M3.5 7.5H20.5V19.5H3.5ZM8 3.5L12 7.5L16 3.5"),
    UNIVERSES("M12 7.5a4.5 4.5 0 1 0 0 9a4.5 4.5 0 1 0 0-9M4.2 16.5C2 19.5 6 19 11 15.6S21.8 7 19.8 5.4C18.7 4.5 16.6 5.3 14.6 6.5"),
    SETTINGS("M4 7H13M17.5 7H20M4 17H6.5M11 17H20M15.2 4.8a2.2 2.2 0 1 0 0 4.4a2.2 2.2 0 1 0 0-4.4M8.8 14.8a2.2 2.2 0 1 0 0 4.4a2.2 2.2 0 1 0 0-4.4"),
    PLAY("M7 4.5V19.5L19.5 12Z", true),
    PAUSE("M6.5 4.5H10V19.5H6.5ZM14 4.5H17.5V19.5H14Z", true),
    MINUS("M5 12H19"),
    PLUS("M12 5V19M5 12H19"),
    CHECK("M4.5 12.5L10 18L20 6.5"),
    LIKE("M7.5 10.5V20M7.5 10.5L11.5 3.5C13.6 3.5 14.4 5 14 7L13.3 10H18.6C20 10 20.8 11.2 20.5 12.5L19 18C18.6 19.3 17.8 20 16.5 20H3.5V10.5Z"),
    DISLIKE("M16.5 13.5V4M16.5 13.5L12.5 20.5C10.4 20.5 9.6 19 10 17L10.7 14H5.4C4 14 3.2 12.8 3.5 11.5L5 6C5.4 4.7 6.2 4 7.5 4H20.5V13.5Z"),
    TRAILER("M4 6.5H20V17.5H4ZM10.3 9.5V14.5L14.5 12Z"),
    LAYERS("M12 4L20.5 8.7L12 13.4L3.5 8.7ZM3.5 13.3L12 18L20.5 13.3"),
    NEXT("M5.5 5V19L15.5 12ZM18.5 5V19"),
    RESTART("M5 5V10H10M5.5 10A7.5 7.5 0 1 1 5 14.5"),
    SPEECH("M4 5H20V16.5H12.5L8 20.5V16.5H4ZM8 9.3H16M8 12.5H13"),
    MIC("M12 3.5a2.8 2.8 0 0 0-2.8 2.8V11.5a2.8 2.8 0 1 0 5.6 0V6.3A2.8 2.8 0 0 0 12 3.5M5.8 11.5a6.2 6.2 0 0 0 12.4 0M12 17.7V21"),
    ERASE("M8 6H20.5V18H8L3 12ZM11.5 9.5L16.5 14.5M16.5 9.5L11.5 14.5"),
    CLOSE("M6 6L18 18M18 6L6 18"),
    STAR("M12 3.8L14.5 9.2L20.4 9.9L16 13.9L17.2 19.8L12 16.8L6.8 19.8L8 13.9L3.6 9.9L9.5 9.2Z", true)
}

@Composable
fun Glyph(icon: Icon, size: Dp = 20.dp, color: Color = Ink, modifier: Modifier = Modifier) {
    val vector = remember(icon) {
        ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f).addPath(
            addPathNodes(icon.path), fill = if (icon.filled) SolidColor(Color.White) else null, stroke = SolidColor(Color.White),
            strokeLineWidth = if (icon.filled) 1f else 1.8f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round
        ).build()
    }
    Image(rememberVectorPainter(vector), null, modifier.size(size), colorFilter = ColorFilter.tint(color))
}
