package tv.seance.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import coil3.size.Size
import coil3.transform.Transformation
import tv.seance.core.UniverseLogo

/** En dessous, un logo se perd sur le fond nuit de l'app. */
private const val DARK = 0.225

/** Prépare un logo : garde la partie utile, retire ses marges vides, et le passe en blanc s'il est trop sombre. */
class LogoShape(private val logo: UniverseLogo?) : Transformation() {
    override val cacheKey = "logo-${logo?.keep}-${logo?.clip}"

    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        val kept = (input.height * (logo?.keep ?: 1.0)).toInt().coerceAtLeast(1)
        val clipped = Bitmap.createBitmap(input.width, kept, Bitmap.Config.ARGB_8888)
        Canvas(clipped).run {
            logo?.clip?.let { clipPath(polygon(it, input.width, input.height)) }
            drawBitmap(input, 0f, 0f, null)
        }
        val pixels = IntArray(clipped.width * kept).also { clipped.getPixels(it, 0, clipped.width, 0, 0, clipped.width, kept) }
        var left = clipped.width
        var right = -1
        var top = kept
        var bottom = -1
        var light = 0.0
        var opaque = 0.0
        pixels.forEachIndexed { i, p ->
            val alpha = p ushr 24
            if (alpha > 24) {
                val x = i % clipped.width
                val y = i / clipped.width
                if (x < left) left = x
                if (x > right) right = x
                if (y < top) top = y
                if (y > bottom) bottom = y
                light += alpha * (0.2126 * (p shr 16 and 255) + 0.7152 * (p shr 8 and 255) + 0.0722 * (p and 255))
                opaque += alpha
            }
        }
        if (right < left) return clipped
        val paint = if (light / opaque / 255 < DARK) Paint().apply { colorFilter = PorterDuffColorFilter(0xFFEDF1EA.toInt(), PorterDuff.Mode.SRC_IN) } else null
        val result = Bitmap.createBitmap(right - left + 1, bottom - top + 1, Bitmap.Config.ARGB_8888)
        Canvas(result).drawBitmap(clipped, -left.toFloat(), -top.toFloat(), paint)
        return result
    }

    /** « polygon(0 0, 100% 0, 46.5% 74%) » */
    private fun polygon(text: String, width: Int, height: Int) = Path().apply {
        text.removePrefix("polygon(").removeSuffix(")").split(',').forEachIndexed { i, point ->
            val (x, y) = point.trim().split(' ').map { it.removeSuffix("%").toFloat() / 100 }
            if (i == 0) moveTo(x * width, y * height) else lineTo(x * width, y * height)
        }
        close()
    }
}
