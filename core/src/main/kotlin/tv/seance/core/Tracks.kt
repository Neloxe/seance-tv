package tv.seance.core

import java.util.Locale

/** Ce qu'un fichier dit d'une piste, presque toujours à moitié. `codec` : nom lisible, il ne sert qu'à départager. */
class RawTrack(
    val language: String?, val title: String? = null, val channels: Int = 0, val codec: String? = null,
    val forced: Boolean = false, val impaired: Boolean = false, val described: Boolean = false, val commentary: Boolean = false
)
data class TrackName(val name: String, val detail: String)

private val UNSPOKEN = setOf("und", "mul", "mis", "zxx", "qaa")
private val VARIANTS = listOf("VFQ" to "VFQ|QU[EÉ]B[EÉ]C\\w*|CANAD\\w*", "VFI" to "VFI", "VFF" to "VFF|TRUE-?FRENCH|EUROP\\w*")
    .map { (name, words) -> name to Regex("(?<![\\p{L}\\d])(?:$words)(?![\\p{L}\\d])", RegexOption.IGNORE_CASE) }
private fun word(text: String) = Regex("(?<![\\p{L}\\d])(?:$text)(?![\\p{L}\\d])", RegexOption.IGNORE_CASE)
private val FORCED = word("FORC[EÉ]E?S?|FORCED")
private val IMPAIRED = word("SDH|CC|HI|SME|MALENTENDANTS?|SOURDS?|HEARING.IMPAIRED")
private val DESCRIBED = word("AUDIO.?DESCRIPTIONS?|AD|AUDIOVISION|DESCRIPTIVE")
private val COMMENTARY = word("COMMENTA\\w+")

/** Le code de langue d'abord ; sinon, ce que dit le titre de la piste. */
fun trackLanguage(code: String?, title: String?): String? {
    val known = code?.lowercase()?.substringBefore('-')?.takeIf { it.isNotEmpty() && it !in UNSPOKEN }
    return known ?: title?.let(::languageIn)?.takeIf { it.length == 2 && it != "vo" }
}

private fun spoken(code: String): String? = Locale.forLanguageTag(OLD_CODES[code] ?: code).getDisplayLanguage(Locale.FRENCH)
    .takeIf { it.isNotEmpty() && !it.equals(code, ignoreCase = true) }?.replaceFirstChar { it.uppercase() }
/** Anciens codes à trois lettres, que Java ne traduit pas. */
internal val OLD_CODES = mapOf(
    "fre" to "fr", "fra" to "fr", "ger" to "de", "deu" to "de", "dut" to "nl", "chi" to "zh", "cze" to "cs", "gre" to "el", "rum" to "ro",
    "per" to "fa", "slo" to "sk", "ice" to "is", "alb" to "sq", "arm" to "hy", "baq" to "eu", "bur" to "my", "geo" to "ka", "mac" to "mk", "may" to "ms", "tib" to "bo", "wel" to "cy"
)

/**
 * « Français (VFF) » et « 5.1 » : le texte du fichier n'est jamais montré tel quel, on le recompose.
 * Deux pistes qui porteraient le même nom sont départagées par leur format, puis par leur numéro.
 */
fun nameTracks(tracks: List<RawTrack>): List<TrackName> {
    val names = tracks.mapIndexed { i, t ->
        val title = t.title.orEmpty().replace('_', ' ')
        val language = trackLanguage(t.language, title)
        val french = language in setOf("fr", "fre", "fra")
        val variant = if (!french) null else VARIANTS.firstOrNull { it.second.containsMatchIn(title) }?.first ?: if (t.language?.endsWith("-ca", true) == true) "VFQ" else null
        val name = language?.let(::spoken)?.let { if (variant != null) "$it ($variant)" else it } ?: "Piste ${i + 1}"
        TrackName(name, listOfNotNull(
            when {
                t.commentary || COMMENTARY.containsMatchIn(title) -> "commentaires"
                t.described || DESCRIBED.containsMatchIn(title) -> "audiodescription"
                else -> null
            },
            if (t.channels == 0 && (t.forced || FORCED.containsMatchIn(title))) "forcés" else null,
            if (t.channels == 0 && (t.impaired || IMPAIRED.containsMatchIn(title))) "malentendants" else null,
            when (t.channels) { 0 -> null; 1 -> "mono"; 2 -> "stéréo"; 6 -> "5.1"; 8 -> "7.1"; else -> "${t.channels} canaux" }
        ).joinToString(", "))
    }
    fun apart(list: List<TrackName>, extra: (Int) -> String?) = list.mapIndexed { i, n ->
        if (list.count { it == n } == 1) n else n.copy(detail = listOfNotNull(n.detail.ifEmpty { null }, extra(i)).joinToString(", "))
    }
    return apart(apart(names) { tracks[it].codec }) { "piste ${it + 1}" }
}
