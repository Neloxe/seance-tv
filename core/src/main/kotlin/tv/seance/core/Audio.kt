package tv.seance.core

import java.util.Locale

/** Langues proposées pour le son, avec leur article pour les phrases. */
enum class AudioChoice(val id: String, val label: String, val noun: String) {
    FR("fr", "Français", "Le français"),
    ORIGINAL("original", "Version originale", "La version originale"),
    EN("en", "Anglais", "L’anglais"),
    ES("es", "Espagnol", "L’espagnol"),
    DE("de", "Allemand", "L’allemand"),
    IT("it", "Italien", "L’italien"),
    PT("pt", "Portugais", "Le portugais"),
    NL("nl", "Néerlandais", "Le néerlandais"),
    AR("ar", "Arabe", "L’arabe"),
    TR("tr", "Turc", "Le turc"),
    PL("pl", "Polonais", "Le polonais"),
    RU("ru", "Russe", "Le russe");

    companion object {
        fun of(id: String?): AudioChoice = entries.firstOrNull { it.id == id } ?: FR
    }
}

private val UNKNOWN = setOf("", "und", "mul", "mis", "zxx", "qaa", "xx")
private val CHINESE = setOf("cn", "cmn", "yue", "chi", "zho")
private val SHORT: Map<String, String> by lazy {
    Locale.getISOLanguages().filter { it.length == 2 }.associateBy { Locale.forLanguageTag(it).isO3Language } + OLD_CODES
}

/** « fre », « fra » et « fr-CA » donnent « fr » ; null si rien n'est dit. */
fun codeOf(language: String?): String? {
    val code = language.orEmpty().lowercase().substringBefore('-')
    return if (code in UNKNOWN) null else if (code in CHINESE) "zh" else SHORT[code] ?: code
}

/** Son voulu. `target` : code de la langue ; null si l'on veut la version originale sans savoir laquelle c'est. */
data class Wish(val choice: AudioChoice, val target: String?, /** Langue d'origine du titre, si on la connaît. */ val original: String?) {
    /** Version originale demandée : les sous-titres restent en français. */
    val subtitled: Boolean get() = choice == AudioChoice.ORIGINAL
}

fun wishFor(choice: AudioChoice, original: String?): Wish = codeOf(original).let { Wish(choice, if (choice == AudioChoice.ORIGINAL) it else choice.id, it) }

/** Langue d'une piste sans étiquette, d'après ce que la source annonce ; null si elle ne tranche pas. */
fun impliedBy(announced: String?, original: String?): String? = when (announced) {
    "vost", "vo" -> codeOf(original)
    "multi" -> null
    else -> codeOf(announced)
}

/** Donne cette langue aux pistes sans étiquette, sauf si une autre piste la porte déjà. */
fun presume(languages: List<String?>, implied: String?): List<String?> {
    val codes = languages.map(::codeOf)
    return if (implied == null || implied in codes) codes else codes.map { it ?: implied }
}

/** 0 si la langue voulue y est ; 1 si une piste n'a pas de langue connue ; puis de 2 à 4, du moins gênant au pire. */
fun lack(languages: List<String?>, wish: Wish): Int {
    val codes = languages.map(::codeOf)
    return when {
        wish.target == null || codes.isEmpty() || wish.target in codes -> 0
        null in codes -> 1
        wish.original != null && wish.original in codes -> 2
        "en" in codes -> 3
        else -> 4
    }
}

/**
 * La langue voulue manque dans ce fichier : vaut-il la peine d'en ouvrir un autre ? `others` : ce qu'on a entendu
 * dans chacune des autres versions, null pour celles jamais ouvertes. `stop` : on a assez cherché, on se contente du moindre mal.
 */
fun worthLeaving(languages: List<String?>, wish: Wish, others: List<List<String?>?>, stop: Boolean): Boolean {
    val here = lack(languages, wish)
    return here > 0 && (!stop && null in others || others.any { it != null && lack(it, wish) < here })
}

/** Ce qu'une source annonce : 0 pour la langue voulue, puis de moins en moins probable. */
private fun promise(language: String?, wish: Wish): Double {
    // Pour une version originale étrangère, les sous-titres français comptent aussi.
    val vost = wish.subtitled && wish.target != "fr"
    return when {
        wish.target == null -> when (language) { "vost" -> 0.0; "multi", "vo" -> 10.0; "en", null -> 20.0; else -> 30.0 }
        language == wish.target -> if (vost) 1.0 else 0.0
        // Chez un fournisseur français, « MULTI » contient presque toujours le français.
        language == "multi" -> if (wish.target == "fr") 0.5 else 10.0
        language == null -> 20.0
        language == "vost" || language == "vo" -> (if (wish.target != wish.original) 30.0 else if (vost) 0.0 else 5.0) + if (language == "vo") 0.5 else 0.0
        else -> if (language == "en") 40.0 else 50.0
    }
}

/**
 * Toutes les versions, de la plus à la moins prometteuse. `heard` : langues déjà entendues dans un fichier. `picture` : défaut d'image connu.
 * `uhd` : sur une télé 4K, à langue égale, la meilleure image d'abord.
 */
fun rankVersions(versions: List<Version>, wish: Wish, last: String? = null, uhd: Boolean = false, picture: (Version) -> Picture? = ::pictureOf, heard: (String) -> List<String?>? = { null }): List<Choice> {
    val ideal = versions.firstOrNull { it.key == last && picture(it) == null }?.let { qualityOf(it.name) } ?: if (uhd) 3 else 2
    return versions.map { v ->
        val known = heard(v.key)
        val missing = known?.let { lack(it, wish) } ?: 0
        val base = when {
            missing > 0 -> ABSENT + missing * 3.0
            known != null && wish.target != null && known.any { codeOf(it) == wish.target } -> 0.0
            else -> promise(v.language, wish)
        }
        Choice(v.key, base + pictureGap(v.name, picture(v), ideal) - if (v.key == last) 0.75 else 0.0)
    }.sortedBy { it.rank }
}

/** « L’allemand n’est pas disponible pour le moment. Lecture en anglais. » */
fun missingText(choice: AudioChoice, heard: String?): String {
    val code = codeOf(heard) ?: return "La langue de cette vidéo n’est pas indiquée."
    return "${choice.noun} n’est pas disponible pour le moment.\nLecture en ${Locale.forLanguageTag(code).getDisplayLanguage(Locale.FRENCH)}."
}
