package tv.seance.core

import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.min

data class Candidate(val id: Int, val titles: List<String>, val year: Int?, val votes: Int)
data class Verdict(val id: Int, val score: Double, val status: MatchStatus)

const val ACCEPT = 0.86
private const val REVIEW = 0.6
private val ROMAN = mapOf("ii" to "2", "iii" to "3", "iv" to "4", "vi" to "6", "vii" to "7", "viii" to "8", "ix" to "9")
private val MARKS = Regex("\\p{M}")
private val SYMBOLS = Regex("[^\\p{L}\\d]+")
private val DIGITS = Regex("\\d+")
private val ARTICLE = Regex("^(?:the|an?|le|la|les|l|un|une) (?=.)")

fun normalize(text: String): String =
    Normalizer.normalize(text.lowercase().replace("œ", "oe").replace("æ", "ae"), Normalizer.Form.NFD)
        .replace(MARKS, "").replace('&', ' ').replace(SYMBOLS, " ").trim().split(' ')
        .filter { it != "and" && it != "et" }.joinToString(" ") { ROMAN[it] ?: it }

fun sortTitle(title: String): String = ARTICLE.replaceFirst(normalize(title), "")

/** 1 si les titres sont identiques une fois normalisés, un peu moins à un article près, sinon coefficient de Dice sur les bigrammes. */
fun similarity(left: String, right: String): Double {
    val a = normalize(left)
    val b = normalize(right)
    val x = a.replace(" ", "")
    val y = b.replace(" ", "")
    if (x.isEmpty() || y.isEmpty()) return 0.0
    if (x == y) return 1.0
    // « Conjuring » pour « The Conjuring ».
    if (ARTICLE.replaceFirst(a, "") == ARTICLE.replaceFirst(b, "")) return 0.94
    if (x.length < 2 || y.length < 2) return 0.0
    val counts = HashMap<String, Int>()
    for (pair in x.windowed(2)) counts[pair] = (counts[pair] ?: 0) + 1
    var shared = 0
    for (pair in y.windowed(2)) {
        val left2 = counts[pair] ?: 0
        if (left2 > 0) {
            shared++
            counts[pair] = left2 - 1
        }
    }
    val dice = 2.0 * shared / (x.length + y.length - 2)
    // « Rocky 2 » et « Rocky 3 » se ressemblent beaucoup, mais ce sont deux films.
    val numbers = { s: String -> s.split(' ').filter { DIGITS.matches(it) } }
    return if (numbers(a) == numbers(b)) dice else min(dice, 0.65)
}

private fun yearFactor(wanted: Int?, found: Int?): Double = when {
    wanted == null -> 0.95
    found == null -> 0.8
    else -> when (abs(wanted - found)) { 0 -> 1.0; 1 -> 0.96; 2 -> 0.8; else -> 0.62 }
}

fun judge(wanted: NameQuery, candidates: List<Candidate>): Verdict? {
    val ranked = candidates
        .map { c -> c to (c.titles.maxOfOrNull { similarity(wanted.title, it) } ?: 0.0) * yearFactor(wanted.year, c.year) }
        .sortedWith(compareByDescending<Pair<Candidate, Double>> { it.second }.thenByDescending { it.first.votes })
    val best = ranked.firstOrNull() ?: return null
    if (best.second < REVIEW) return null
    // Homonymes : à score proche, on ne tranche que si l'un est nettement plus connu.
    val close = listOf(best) + ranked.drop(1).filter { best.second - it.second < 0.05 }
    val pick = if (wanted.year == null) close.maxBy { it.first.votes } else best
    val ratio = if (wanted.year == null) 8 else 3
    val contested = close.any { it.first.id != pick.first.id && it.first.votes * ratio >= pick.first.votes }
    return Verdict(pick.first.id, pick.second, if (pick.second >= ACCEPT && !contested) MatchStatus.MATCHED else MatchStatus.REVIEW)
}
