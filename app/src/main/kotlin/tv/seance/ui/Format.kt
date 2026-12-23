package tv.seance.ui

import tv.seance.core.Details
import tv.seance.core.MediaType
import tv.seance.core.Progress
import tv.seance.core.Title
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private val LONG = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.FRENCH)
fun formatDate(iso: String): String = runCatching { LocalDate.parse(iso).format(LONG).replace(Regex("^1 "), "1er ") }.getOrDefault(iso)
fun formatCount(n: Int): String = "%,d".format(Locale.FRENCH, n)
fun formatRating(rating: Double): String = "%.1f".format(Locale.FRENCH, rating)
fun formatRuntime(minutes: Int): String = when {
    minutes < 60 -> "$minutes min"
    minutes % 60 == 0 -> "${minutes / 60} h"
    else -> "${minutes / 60} h ${"%02d".format(minutes % 60)}"
}
fun formatClock(ms: Long): String {
    val s = ms.coerceAtLeast(0) / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
}
fun formatLeft(p: Progress): String = "Reste ${formatRuntime(((p.duration - p.position) / 60).roundToInt().coerceAtLeast(1))}"
fun plural(n: Int, one: String, many: String = one + "s"): String = "${formatCount(n)} ${if (n > 1) many else one}"

/** « 2024 · 2 h 46 · ★ 8,2 · Science-fiction · 12 ans » */
fun facts(title: Title, details: Details?): String = listOfNotNull(
    title.year.ifEmpty { null },
    details?.runtime?.takeIf { title.type == MediaType.MOVIE }?.let(::formatRuntime),
    details?.seasons?.let { plural(it, "saison") } ?: if (title.type == MediaType.TV && details == null) "Série" else null,
    title.rating?.let { "★ ${formatRating(it)}" },
    details?.genres?.take(2)?.joinToString(", ")?.ifEmpty { null },
    details?.certification?.let { if (it.toIntOrNull() != null) "$it ans" else if (it == "U") "Tous publics" else it }
).joinToString("  ·  ")
fun formatDay(ms: Long): String = java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()).toLocalDate().format(LONG).replace(Regex("^1 "), "1er ")
fun formatMoment(ms: Long): String = java.text.SimpleDateFormat("d MMMM 'à' HH:mm", Locale.FRENCH).format(ms)
fun formatSize(bytes: Long): String = if (bytes < 1 shl 20) "moins de 1 Mo" else "${formatCount((bytes shr 20).toInt())} Mo"

/** « 802 films et 269 séries ». */
fun formatSize(size: tv.seance.core.TitleCount): String =
    listOfNotNull(if (size.movies > 0) plural(size.movies, "film") else null, if (size.series > 0) plural(size.series, "série") else null).joinToString(" et ").ifEmpty { "Aucun film ni série" }
