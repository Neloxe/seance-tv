package tv.seance.core

import kotlinx.serialization.json.JsonObject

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

suspend fun matchWork(fetch: FetchJson, work: Work): MatchResult {
    val type = work.type
    val queries = cleanName(work.name).map { it.copy(year = it.year ?: work.year) }

    // L'identifiant du fournisseur fait foi, sauf s'il désigne manifestement autre chose.
    var provided: TitleRecord? = null
    if (work.providerId != null) byId(fetch, type, work.providerId)?.let { raw ->
        provided = toRecord(raw, type)
        if (queries.any { q -> titlesOf(raw).any { similarity(q.title, it) >= 0.45 } }) return MatchResult(MatchStatus.MATCHED, 1.0, provided)
    }

    var best: Triple<Verdict, JsonObject, String>? = null
    suspend fun attempt(q: NameQuery, language: String, filter: Boolean): Boolean {
        val params = mutableMapOf<String, Any>("query" to q.title, "language" to language, "include_adult" to false)
        if (filter && q.year != null) params[if (type == MediaType.MOVIE) "year" else "first_air_date_year"] = q.year
        val results = fetch("/search/${type.id}", params).objects("results")
        val verdict = judge(q, results.map { Candidate(it.int("id")!!, titlesOf(it), yearOf(it), it.int("vote_count") ?: 0) })
        if (verdict != null && verdict.score > (best?.first?.score ?: 0.0)) best = Triple(verdict, results.first { it.int("id") == verdict.id }, language)
        // Des homonymes au bon titre méritent une vérification, pas une recherche moins précise.
        return (best?.first?.score ?: 0.0) >= ACCEPT
    }
    suspend fun search() {
        for (q in queries) if (attempt(q, LANGUAGE, true)) return
        // Les fournisseurs utilisent souvent le titre anglais d'un film qui n'est ni français ni anglais.
        val main = queries.firstOrNull() ?: return
        if (attempt(main, "en-US", true)) return
        if (main.year != null) attempt(main, LANGUAGE, false)
    }
    search()

    val found = best
    if (provided != null && found?.first?.status != MatchStatus.MATCHED) return MatchResult(MatchStatus.REVIEW, 0.5, provided)
    if (found == null) return MatchResult(MatchStatus.NONE, 0.0, null)
    val (verdict, raw, language) = found
    return MatchResult(verdict.status, verdict.score, if (language == LANGUAGE) toRecord(raw, type) else fetchTitle(fetch, type, verdict.id))
}
