package tv.seance.core

import java.text.Normalizer

private const val BINS = 24
private const val STEP = 360.0 / BINS
/** En dessous, un point est presque gris : il ne dit rien de la couleur de l'image. */
private const val GREY = 0.12
/** Part minimale de couleur : une image en noir et blanc garde les teintes de l'app. */
private const val ENOUGH = 0.02
/** Les visages sont orangés dans presque tous les films : ils comptent moitié moins. */
private val SKIN = 12.0..42.0

/** Teinte et repères tirés d'une image, pour une saga dont personne n'a choisi les couleurs. `pixels` : 0xAARRGGBB. */
fun lookOf(pixels: IntArray): UniverseLook? {
    val weights = DoubleArray(BINS)
    for (p in pixels) {
        val r = p shr 16 and 255
        val g = p shr 8 and 255
        val b = p and 255
        val max = maxOf(r, g, b)
        val spread = (max - minOf(r, g, b)).toDouble()
        if (spread / 255 < GREY) continue
        val sector = when (max) { r -> ((g - b) / spread + 6) % 6; g -> (b - r) / spread + 2; else -> (r - g) / spread + 4 }
        val hue = sector * 60
        weights[(hue / STEP).toInt() % BINS] += spread / 255 * if (hue in SKIN) 0.5 else 1.0
    }
    fun at(i: Int) = weights[Math.floorMod(i, BINS)]
    fun sum(i: Int) = at(i - 1) + at(i) + at(i + 1)
    val best = weights.indices.maxBy(::sum)
    if (sum(best) < ENOUGH * pixels.size) return null
    val hue = ((best + 0.5 + (at(best + 1) - at(best - 1)) / sum(best)) * STEP + 360) % 360
    return UniverseLook(hsl(hue, 0.50, 0.21), hsl(hue, 0.85, 0.74))
}

private fun hsl(hue: Double, saturation: Double, light: Double): String {
    val a = saturation * minOf(light, 1 - light)
    fun channel(n: Int): Int {
        val k = (n + hue / 30) % 12
        return Math.round(255 * (light - a * maxOf(-1.0, minOf(k - 3, 9 - k, 1.0)))).toInt()
    }
    return "#%02x%02x%02x".format(channel(0), channel(8), channel(4))
}

/** Au-delà, la rangée de panneaux serait trop longue : les films se rangent par décennie. */
private const val MAX_CHAPTERS = 8
private val COUNTS = listOf("", "", "deux", "trois", "quatre", "cinq", "six", "sept", "huit")
private val ROMANS = listOf("I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X")
private val LEAD = Regex("^(?:l['’]|(?:les?|la|the) )", RegexOption.IGNORE_CASE)
private val NOT_WORD = Regex("[^\\p{L}\\d]+")
private val LETTERS = Regex("\\p{L}{2}")

private fun composed(text: String) = Normalizer.normalize(text, Normalizer.Form.NFC)
/** Sans accents, lettre pour lettre : les positions restent celles du titre. */
private fun fold(text: String) = composed(text).map { if (it.isLetter()) Normalizer.normalize(it.toString(), Normalizer.Form.NFD)[0] else it }.joinToString("")

/** « Jumanji 2 : Bienvenue dans la jungle » → « Bienvenue dans la jungle », numéro 2. Sans sous-titre, le titre entier. */
fun chapterName(title: String, saga: String): Pair<String, Int?> {
    val words = LEAD.replace(fold(saga), "").split(NOT_WORD).filter { it.isNotEmpty() }
    val end = "(?![\\p{L}\\d])"
    val found = if (words.isEmpty()) null else Regex(
        "^(?:l['’]|(?:les?|la|the) )?${words.joinToString("[^\\p{L}\\d]+")}$end\\P{L}*?(?:(\\d{1,2}|[IVX]+)$end)?\\s*(?:[:,–—-]\\s*(.+))?$", RegexOption.IGNORE_CASE
    ).find(fold(title))
    val number = found?.groupValues?.get(1)?.uppercase()?.ifEmpty { null }?.let { mark -> (mark.toIntOrNull() ?: (ROMANS.indexOf(mark) + 1)).takeIf { it > 0 } }
    val rest = found?.groupValues?.get(2)?.takeIf { LETTERS.containsMatchIn(it) }?.let { composed(title).takeLast(it.length) } ?: title
    return rest.replaceFirstChar { it.uppercase() } to number
}

/**
 * Présentation d'un univers dont personne n'a écrit le récit : un panneau par film, ou les décennies d'une longue saga.
 * Les titres manquants y gardent tous leur place.
 */
fun layoutFrom(saga: String, titles: List<Title>): UniverseLayout? {
    val all = titles.sortedBy { it.date ?: "9999" }
    val films = all.filter { it.type == MediaType.MOVIE }
    if (films.size < 2) return null
    if (films.size <= MAX_CHAPTERS) {
        val named = films.map { it to chapterName(it.title, saga) }
        // « Ocean's 8 » n'est pas le huitième film : l'année remplace alors le rang.
        val ranked = named.withIndex().all { (i, film) -> film.second.second.let { it == null || it == i + 1 } }
        val series = all.filter { it.type == MediaType.TV }
        return UniverseLayout.Chapters(
            "La saga en ${COUNTS[films.size]} films",
            named.mapIndexed { i, (title, name) -> Chapter(title, name.first, if (ranked) "${i + 1}" else title.date?.take(4) ?: "…", null) },
            if (series.isEmpty()) emptyList() else listOf(UniverseGroup("Séries", series))
        )
    }
    return UniverseLayout.Eras(all.groupBy { t -> t.date?.let { "Années ${it.take(3)}0" } ?: "Sans date" }.map { (name, items) -> UniverseGroup(name, items) })
}
