package tv.seance.core

import kotlinx.serialization.json.JsonObject
import kotlin.math.abs

data class MatchResult(val status: MatchStatus, val score: Double, val title: TitleRecord?)
data class Work(val id: Long, val type: MediaType, val name: String, val year: Int?, val providerId: Int?)

private fun titlesOf(raw: JsonObject): List<String> = listOf("title", "name", "original_title", "original_name").mapNotNull { raw.filled(it) }
private fun yearOf(raw: JsonObject): Int? = (raw.filled("release_date") ?: raw.filled("first_air_date"))?.take(4)?.toIntOrNull()

private suspend fun byId(fetch: FetchJson, type: MediaType, id: Int): JsonObject? = try {
    fetch("/${type.id}/$id", mapOf("language" to LANGUAGE))
} catch (error: SeanceError) {
    if (error.failure == Failure.NOT_FOUND) null else throw error
}

suspend fun fetchTitle(fetch: FetchJson, type: MediaType, id: Int): TitleRecord =
    toRecord(byId(fetch, type, id) ?: throw SeanceError(Failure.NOT_FOUND), type)

/** En dessous, l'identifiant d'un fournisseur désigne peut-être autre chose. */
private const val CLOSE = 0.45
fun isClose(name: String, titles: List<String>): Boolean = cleanName(name).any { q -> titles.any { similarity(q.title, it) >= CLOSE } }

/** Ressemblance exigée d'un titre alternatif, faute de quoi l'identifiant reste à vérifier. */
private const val KNOWN_NAME = 0.75
/** Fiches dont on lit les autres titres quand aucun titre principal ne convient. */
private const val DEEPER = 2
private val ALL_NAMES = mapOf("language" to LANGUAGE, "append_to_response" to "alternative_titles,translations")
private val HALF = Regex("^(.{3,}?)\\s*(?:\\s[\\-–|]|:)\\s")

/** Tous les noms connus de TMDB : titres alternatifs, et traductions en français et en anglais. */
private fun allNames(raw: JsonObject, extra: JsonObject?): List<String> {
    val alternatives = extra.child("alternative_titles")
    val others = (alternatives.objects("titles") + alternatives.objects("results")).mapNotNull { it.filled("title") } +
        extra.child("translations").objects("translations").filter { it.text("iso_639_1") == "fr" || it.text("iso_639_1") == "en" }
            .mapNotNull { it.child("data").filled("title") ?: it.child("data").filled("name") }
    val main = titlesOf(raw)
    // « Game of Thrones : Le Trône de fer » : le titre et sa traduction, l'un après l'autre.
    return (main + others + main.flatMap { a -> others.filter { it != a }.flatMap { b -> listOf("$a $b", "$b $a") } }).distinct()
}

private suspend fun namesOf(fetch: FetchJson, type: MediaType, raw: JsonObject): List<String> = allNames(raw, try {
    fetch("/${type.id}/${raw.int("id")}", ALL_NAMES)
} catch (error: SeanceError) {
    if (error.failure == Failure.NOT_FOUND) null else throw error
})

/** Tous les noms d'un titre, et son année. */
suspend fun knownNames(fetch: FetchJson, type: MediaType, id: Int): Pair<List<String>, String> =
    fetch("/${type.id}/$id", ALL_NAMES).let { allNames(it, it) to (yearOf(it)?.toString() ?: "") }

suspend fun matchWork(fetch: FetchJson, work: Work): MatchResult {
    val type = work.type
    val queries = cleanName(work.name).map { it.copy(year = it.year ?: work.year) }

    // L'identifiant du fournisseur fait foi, sauf s'il désigne manifestement autre chose.
    var provided: TitleRecord? = null
    if (work.providerId != null) byId(fetch, type, work.providerId)?.let { raw ->
        provided = toRecord(raw, type)
        if (isClose(work.name, titlesOf(raw))) return MatchResult(MatchStatus.MATCHED, 1.0, provided)
        val names = namesOf(fetch, type, raw)
        if (queries.any { q -> names.any { similarity(q.title, it) >= KNOWN_NAME } }) return MatchResult(MatchStatus.MATCHED, 1.0, provided)
    }

    var best: Triple<Verdict, JsonObject, String>? = null
    val seen = LinkedHashMap<Int, JsonObject>()
    fun candidate(raw: JsonObject, names: List<String> = titlesOf(raw)) = Candidate(raw.int("id")!!, names, yearOf(raw), raw.int("vote_count") ?: 0)
    suspend fun attempt(q: NameQuery, language: String, filter: Boolean): Boolean {
        val params = mutableMapOf<String, Any>("query" to q.title, "language" to language, "include_adult" to false)
        if (filter && q.year != null) params[if (type == MediaType.MOVIE) "year" else "first_air_date_year"] = q.year
        val results = fetch("/search/${type.id}", params).objects("results")
        if (language == LANGUAGE) results.forEach { seen.putIfAbsent(it.int("id")!!, it) }
        val verdict = judge(q, results.map { candidate(it) })
        if (verdict != null && verdict.score > (best?.first?.score ?: 0.0)) best = Triple(verdict, results.first { it.int("id") == verdict.id }, language)
        // Des homonymes au bon titre méritent une vérification, pas une recherche moins précise.
        return (best?.first?.score ?: 0.0) >= ACCEPT
    }
    /** TMDB cherche aussi dans les titres alternatifs, mais ne dit pas lequel a répondu : on relit ceux des premiers résultats. */
    suspend fun deeper(q: NameQuery): Boolean {
        val names = seen.values.take(DEEPER).mapAsync { it.int("id")!! to namesOf(fetch, type, it) }.toMap()
        val verdict = judge(q, seen.values.map { raw -> names[raw.int("id")]?.let { candidate(raw, it) } ?: candidate(raw) }) ?: return false
        if (verdict.score <= (best?.first?.score ?: 0.0)) return false
        best = Triple(verdict, seen.getValue(verdict.id), LANGUAGE)
        return verdict.score >= ACCEPT
    }
    suspend fun search() {
        for (q in queries) if (attempt(q, LANGUAGE, true)) return
        val main = queries.firstOrNull() ?: return
        // « Titre : sous-titre » : la première moitié sert à trouver des candidats, jamais à les accepter.
        if (seen.isEmpty()) HALF.find(main.title)?.groupValues?.get(1)?.let { half ->
            val before = best
            attempt(NameQuery(half, main.year), LANGUAGE, true)
            best = before
        }
        if (seen.isNotEmpty() && deeper(main)) return
        // Les fournisseurs utilisent souvent le titre anglais d'un film qui n'est ni français ni anglais.
        if (attempt(main, "en-US", true)) return
        if (main.year != null) attempt(main, LANGUAGE, false)
    }
    search()

    val found = best
    val own = provided
    if (own != null && found?.first?.status != MatchStatus.MATCHED) {
        // Aucune autre fiche ne convient mieux : l'identifiant l'emporte, sauf si l'année le contredit.
        val year = queries.firstNotNullOfOrNull { it.year }
        val known = own.title.year.toIntOrNull()
        val doubt = year != null && known != null && abs(year - known) > (if (type == MediaType.TV) 3 else 1)
        return MatchResult(if (doubt) MatchStatus.REVIEW else MatchStatus.MATCHED, 0.5, own)
    }
    if (found == null) return MatchResult(MatchStatus.NONE, 0.0, null)
    val (verdict, raw, language) = found
    return MatchResult(verdict.status, verdict.score, if (language == LANGUAGE) toRecord(raw, type) else fetchTitle(fetch, type, verdict.id))
}
