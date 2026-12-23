package tv.seance.core

import java.util.concurrent.ConcurrentHashMap

/** Langue annoncée par un fournisseur : « fr », « multi », « vost », « vo », ou un code de pays. */
private const val FRENCH = "FR|FRA|FRE|VFF?|VFQ|VFI|VF2|TRUEFRENCH|FRENCH|FRANCE|FRAN[CÇ]AISE?S?|QC|QU[EÉ]BEC"
private val OTHERS = mapOf(
    "en" to "EN|ENG|UK|USA?|ENGLISH|ANGLAISE?S?",
    "de" to "DE|GER|GERMANY?|DEUTSCH|ALLEMANDE?S?",
    "es" to "ES|ESP|SP|LAT|LATINO|SPANISH|SPAIN|ESPA[NÑ]OL|ESPAGNOLE?S?",
    "it" to "IT|ITA|ITALIANO?|ITALIA|ITALY|ITALIENN?E?S?",
    "pt" to "PT|BR|PORTUGUESE|PORTUGAL|BRA[SZ]IL|PORTUGAISE?S?",
    "nl" to "NL|DUTCH|NETHERLANDS|N[EÉ]ERLANDAISE?S?",
    "ar" to "AR|ARA|ARAB|ARABIC|ARABES?",
    "tr" to "TR|TURK|TURKISH|TURKEY|TURKIYE|TURCS?|TURQUES?",
    "pl" to "PL|POLISH|POLAND|POLSKA|POLONAISE?S?",
    "ru" to "RU|RUSSIAN?|RUSSES?",
    "ro" to "RO|ROMANIAN?|ROUMAINE?S?",
    "sv" to "SE|SW|SWEDISH|SWEDEN",
    "no" to "NO|NORWEGIAN|NORWAY",
    "da" to "DK|DANISH|DENMARK",
    "fi" to "FI|FINNISH|FINLAND",
    "el" to "GR|GREEK|GREECE",
    "hi" to "IN|HI|HINDI|INDIAN?",
    "sq" to "AL|ALBANIAN?"
)
private const val EDGE_START = "(?<![\\p{L}\\d])"
private const val EDGE_END = "(?![\\p{L}\\d])"
private fun exact(list: String): Regex = Regex("$EDGE_START(?:$list)$EDGE_END")
private fun loose(list: String): Regex = Regex("$EDGE_START(?:$list)$EDGE_END", RegexOption.IGNORE_CASE)
private val EXTRA = Regex("\\W|[A-Z]\\?")
private fun long(list: String): String = list.split('|').filter { EXTRA.replace(it, "").length > 3 }.joinToString("|")

private val VOST = loose("VOSTA?|VOSTFR|VOST-?FR|STFR|SUB-?FRENCH")
// « MULTI SUB » ne parle que des sous-titres.
private val MULTI = Regex("${EDGE_START}MULTI(?:LANGUE)?S?$EDGE_END(?![\\s_\\-]*SUB)", RegexOption.IGNORE_CASE)
private val VO = exact("VO")
private val FRENCH_CODE = exact(FRENCH)
private val FRENCH_WORD = loose(long(FRENCH))
private val ENGLISH_START = Regex("^\\s*(?:UK|USA?|ENG)\\s")

private class Spoken(val language: String, val words: Regex, val code: Regex)
private val OTHER = OTHERS.map { (language, list) ->
    // « SÉRIES DE NOËL » n'est pas allemand : un code court ne compte qu'isolé par des séparateurs.
    Spoken(language, loose(long(list)), Regex("(?:^|[|:\\[(/•\\-])\\s*(?:$list)\\s*(?:$|[|:\\])/•\\-])"))
}

private const val REMEMBERED = 4000
private val known = ConcurrentHashMap<String, String>()

/**
 * Langue dite par une catégorie, ou par les étiquettes qui entourent un titre. Jamais à appliquer au titre lui-même.
 * Les mêmes étiquettes reviennent sur des milliers de titres : la réponse est retenue, une télé calcule lentement.
 */
fun languageIn(text: String): String? {
    known[text]?.let { return it.ifEmpty { null } }
    return find(text).also { if (known.size < REMEMBERED) known[text] = it.orEmpty() }
}

private fun find(text: String): String? = when {
    VOST.containsMatchIn(text) -> "vost"
    MULTI.containsMatchIn(text) -> "multi"
    FRENCH_CODE.containsMatchIn(text) || FRENCH_WORD.containsMatchIn(text) -> "fr"
    else -> OTHER.firstOrNull { it.code.containsMatchIn(text) || it.words.containsMatchIn(text) }?.language
        ?: if (ENGLISH_START.containsMatchIn(text)) "en" else if (VO.containsMatchIn(text)) "vo" else null
}

/** Pour l'affichage ; null si l'on ne sait pas. */
fun languageLabel(language: String?): String? = when (language) {
    null -> null
    "multi" -> "Plusieurs langues"
    "vost" -> "Version originale sous-titrée"
    "vo" -> "Version originale"
    else -> java.util.Locale.forLanguageTag(language).getDisplayLanguage(java.util.Locale.FRENCH).replaceFirstChar { it.uppercase() }
}
