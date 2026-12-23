package tv.seance.core

import java.text.Normalizer
import java.time.Year

/** Recherche à essayer chez TMDB. */
data class NameQuery(val title: String, val year: Int?)

private val MAX_YEAR = Year.now().value + 2
private const val I = "(?i)"
private const val CODE =
    "(?:FRENCH|FRANCE|FRAN[CÇ]AIS|ENGLISH|FR|FRA|VF|VFF|VFQ|VO|VOST|VOSTFR|MULTI|EN|ENG|UK|US|USA|DE|GER|ES|ESP|SP|IT|ITA|PT|BR|NL|BE|CH|CA|QC|AR|ARA|TR|PL|RO|RU|AL|EX-?YU|SE|SW|NO|DK|FI|GR|IN|HI|LAT?|AF|4K|8K|UHD|FHD|HD|SD|HDR|3D|VIP|NF|NETFLIX|AMZ|AMAZON|PRIME|DISNEY\\+?|D\\+|HBO|MAX|APPLE\\+?|A\\+|VOD|SRS|FILMS?|S[EÉ]RIES?)"
private const val GROUP = "$CODE(?:[\\s/+_\\-]+$CODE)*"
private val PREFIX = Regex("^\\s*(?:[|\\[(]\\s*$GROUP\\s*[|\\])]|$GROUP\\s*(?:[|:]|-\\s)|(?:FR|FRA|VF|VFF|VOSTFR|MULTI|EN)-(?=\\p{L}{2}))\\s*[\\-:|]?\\s*")
private const val TAG =
    "(?:2160p|1440p|1080[pi]|720p|576p|480p|4K|8K|UHD|FHD|HDR10\\+?|HDR|DV|DOLBY ?VISION|[xh] ?\\.?26[45]|HEVC|AVC|10 ?bits?|WEB[ \\-]?DL|WEB[ \\-]?RIP|WEB|BLU-?RAY|BD-?RIP|BR-?RIP|DVD-?RIP|HD-?RIP|HDLIGHT|4KLIGHT|HDTV|HD-?CAM|HD-?TS|CAM|TS|MULTI|DUAL|VFF|VFQ|VFI|VF2?|VOSTFR|VOSTA?|VO|SUB-?FRENCH|TRUEFRENCH|FRENCH|FR|EN|E?AC-?3|DTS(?:-HD)?|AAC|DDP?5? ?1?|ATMOS|REMUX|REPACK|PROPER|IMAX|EXTENDED|UNRATED|INT[EÉeé]GRALE|HQ|LQ|HD|SD|3D)"
private val TRAILING_TAG = Regex("$I(?:^|[\\s|,:\\-]+)$TAG\\s*$")
private val ONLY_TAGS = Regex("$I^\\s*$TAG(?:[\\s,/+|\\-]+$TAG)*\\s*$")

/** S01E02, S01 E02, 1x02, Saison 1… : l'épisode et tout ce qui suit. */
private val EPISODE = Regex("$I[\\s._|\\-]*(?:\\bS\\d{1,2}[\\s._\\-]*E\\d{1,4}\\b|\\b\\d{1,2}x\\d{2,3}\\b|\\b(?:Saison|Season)\\s*\\d{1,2}\\b|\\bS\\d{2}\\s*$).*$")
private val NUMBERS = Regex("$I\\bS(\\d{1,2})[\\s._\\-]*E(\\d{1,4})\\b|\\b(\\d{1,2})x(\\d{2,3})\\b")

fun isEpisode(name: String): Boolean = EPISODE.containsMatchIn(name)

/** Nom de la série, commun à tous ses épisodes. */
fun seriesName(name: String): String = EPISODE.replaceFirst(name, "").trim().ifEmpty { name }

fun episodeOf(name: String): Pair<Int, Int>? = NUMBERS.find(name)?.groupValues?.let { (_, s, e, season, episode) ->
    s.ifEmpty { season }.toInt() to e.ifEmpty { episode }.toInt()
}

private val SPACES = Regex("\\s+")
private val EDGES = Regex("^[\\s|:,._\\-]+|[\\s|:,_\\-]+$")
private fun tidy(text: String): String = text.replace(SPACES, " ").replace(EDGES, "").trim()

private val TRAILING_FRENCH = Regex("[\\s|,:\\-]+FRAN[CÇ]AISE?\\s*$")
/** « Game of Thrones FRANCAIS » : en capitales seulement, car « Un Français » est aussi un titre. */
private fun dropFrench(text: String): String {
    val found = TRAILING_FRENCH.find(text) ?: return text
    val before = text.substring(0, found.range.first)
    return if (before.any { it.isLowerCase() }) before else text
}

private val FLAG = Regex("[\\x{1F1E6}-\\x{1F1FF}]{2}")
private val ORNAMENTS = Regex("[\\u2500-\\u25FF\\u2605\\u2606\\u2758-\\u275A\\u4E28\\uFF5C\\u2022\\u2726\\u2756]+")

/** Exposants, barres, puces, étoiles et drapeaux décoratifs, ramenés à des lettres et à un séparateur ordinaires. */
private fun plain(raw: String): String {
    if (raw.all { it.code < 0xA0 || it in 'À'..'ÿ' }) return raw.trim()
    val text = FLAG.replace(Normalizer.normalize(raw, Normalizer.Form.NFKC)) { flag ->
        val text = flag.value
        "${'A' + (text.codePointAt(0) - 0x1F1E6)}${'A' + (text.codePointAt(2) - 0x1F1E6)} | "
    }
    return ORNAMENTS.replace(text, "|").trim()
}

private val BRACKET_TEXT = Regex("\\([^()]*\\)|\\[[^\\[\\]]*\\]")
private val SOFT_DOTS = Regex("[._]")
/** Après le numéro vient souvent le titre de l'épisode : seule une étiquette finale en capitales compte. */
private val AFTER_EPISODE = Regex("(?:^|[\\s|(\\[\\-])(VOSTFR|VOST|MULTI|TRUEFRENCH|FRENCH|VFF|VFQ|VF|FR|VO|ENG?)[\\])\\s]*$")

/** Langue annoncée autour du titre : « FR | … », « … (VOSTFR) », « … S01 E02 VF ». Le titre lui-même ne compte pas. */
fun languageOfName(raw: String): String? {
    val text = plain(raw).replace('_', ' ')
    val episode = EPISODE.find(text)
    val head = if (episode == null) text else text.substring(0, episode.range.first)
    var rest = head
    repeat(3) { rest = PREFIX.replaceFirst(rest, "") }
    val brackets = BRACKETS.findAll(rest).map { m -> (m.groups[1] ?: m.groups[2])!!.value.trim() }.filter { b -> b.length <= 30 && b.any { it.isLetter() } }.toList()
    val bare = SOFT_DOTS.replace(BRACKET_TEXT.replace(rest, " ").trimEnd(), " ")
    val tail = bare.substring(stripTrailingTags(bare).length)
    val tags = (listOf(head.substring(0, head.length - rest.length), tail) + brackets).filter { it.isNotBlank() }
    return (if (tags.isEmpty()) null else languageIn(tags.joinToString(" | ")))
        ?: episode?.let { AFTER_EPISODE.find(it.value)?.groupValues?.get(1)?.let(::languageIn) }
}

private tailrec fun stripTrailingTags(text: String): String {
    val next = dropFrench(TRAILING_TAG.replaceFirst(text, ""))
    return if (next == text || tidy(next).isEmpty()) text else stripTrailingTags(next)
}

private val WORD_DOTS = Regex("\\p{L}{2}[._]")
private val DOTS = Regex("[._]+")
private val INNER_DOTS = Regex("(?<=[\\p{L}\\d]{2})[._](?=[\\p{L}\\d])|(?<=\\d)\\.(?=\\p{L})")
private val BRACKETS = Regex("\\(([^()]*)\\)|\\[([^\\[\\]]*)\\]")
private val YEAR = Regex("(?:19|20)\\d{2}")
private val FOUR_DIGITS = Regex("\\d{4}")
private val BARE_YEAR = Regex("^(.+?)[\\s,|\\-]+((?:19|20)\\d{2})\\b(.*)$")
private val FROM_BRACKET = Regex("[(\\[].*$")

/** Même indice, même recherche TMDB : sert à ne pas refaire celle d'un titre déjà reconnu dans une autre source. */
fun clueOf(name: String, year: Int?): String =
    cleanName(name).firstOrNull()?.let { "${normalize(it.title)}|${it.year ?: year ?: ""}" } ?: ""

/** « FR | Dune.Part.Two (2024) 4K MULTI » → recherches TMDB, de la plus à la moins probable. */
fun cleanName(raw: String): List<NameQuery> {
    val normalized = plain(raw)
    // « Comme.des.betes.2.2019.MULTi » : sans aucune espace, les points en tiennent lieu.
    val dotted = normalized.none { it.isWhitespace() } && WORD_DOTS.findAll(normalized).count() >= 2
    var text = (if (dotted) normalized.replace(DOTS, " ") else normalized).replace(INNER_DOTS, " ").replace('_', ' ')
    text = tidy(EPISODE.replaceFirst(text, "")).ifEmpty { tidy(text) }

    val extras = mutableListOf<String>()
    var year: Int? = null
    var bare = text
    repeat(3) { bare = PREFIX.replaceFirst(bare, "") }
    if (tidy(bare).isEmpty()) bare = text

    // Après l'année entre parenthèses, il ne reste que des étiquettes : on garde ce qui précède.
    val body = BRACKETS.replace(bare) { found ->
        val round = found.groups[1] != null
        val content = (found.groups[1] ?: found.groups[2])!!.value.trim()
        if (YEAR.matches(content) && content.toInt() <= MAX_YEAR) year = content.toInt()
        else if (round && content.length > 2 && !ONLY_TAGS.containsMatchIn(content) && !FOUR_DIGITS.containsMatchIn(content)) extras += content
        " | "
    }
    val light = tidy(body.split(" | ").firstOrNull { tidy(it).isNotEmpty() } ?: bare)
    var title = tidy(stripTrailingTags(light))

    val queries = LinkedHashSet<NameQuery>()
    fun add(candidate: String, y: Int?) {
        val value = tidy(candidate)
        if (value.isNotEmpty()) queries += NameQuery(value, y)
    }
    if (year == null) {
        // « Titre 2024 MULTI 1080p » : l'année nue peut aussi appartenir au titre (« Wonder Woman 1984 »).
        BARE_YEAR.find(light)?.destructured?.let { (before, digits, after) ->
            val rest = tidy(after)
            if (digits.toInt() <= MAX_YEAR && (rest.isEmpty() || ONLY_TAGS.containsMatchIn(rest) || TRAILING_TAG.containsMatchIn(rest))) {
                add(stripTrailingTags(before), digits.toInt())
                title = tidy(if (rest.isNotEmpty()) "$before $digits" else light)
            }
        }
    }
    // « Maman, j'ai raté l'avion ! (Ça recommence) » : la parenthèse peut distinguer deux films.
    if (extras.isNotEmpty()) add("$title ${extras.joinToString(" ")}", year)
    add(title, year)
    add(light, year)
    for (extra in extras) add(extra, year)
    // « IT: Welcome to Derry » : le préfixe retiré faisait peut-être partie du titre.
    if (bare != text) add(stripTrailingTags(tidy(FROM_BRACKET.replaceFirst(text, ""))), year)
    return queries.take(5)
}
