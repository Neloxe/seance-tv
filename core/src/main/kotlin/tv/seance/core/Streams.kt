package tv.seance.core

import java.util.concurrent.ConcurrentHashMap

data class EpisodeStream(val season: Int, val episode: Int, val url: String, val added: Long?)

private const val KEPT = 10 * 60_000L
private val EXTENSION = Regex("\\w{2,5}")
private fun extension(value: String?): String = value?.takeIf { EXTENSION.matches(it) } ?: "mp4"

/** Adresses des vidéos. Évite de redemander la même liste au fournisseur à chaque ouverture de fiche. */
class Streams(private val client: SourceClient) {
    private val cache = ConcurrentHashMap<String, Pair<Long, Any>>()

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T : Any> remember(key: String, load: suspend () -> T): T {
        cache[key]?.let { (at, value) -> if (System.currentTimeMillis() - at < KEPT) return value as T }
        return load().also { cache[key] = System.currentTimeMillis() to it }
    }

    suspend fun movie(input: SourceInput, ref: String, key: String): String = remember(key) {
        when (input) {
            is SourceInput.Xtream -> {
                val info = client.call(input, "action" to "get_vod_info", "vod_id" to ref)
                client.file(input, "movie", ref, extension(info.child("movie_data").text("container_extension")))
            }
            is SourceInput.M3u -> client.m3u(input) { lines ->
                var other: String? = null
                m3uEntries(lines).firstOrNull { entry ->
                    val match = matchesRef(entry, MediaType.MOVIE, ref)
                    if (match == 1 && other == null) other = entry.url
                    match == 2
                }?.url ?: other
            } ?: throw SeanceError(Failure.STREAM_MISSING)
        }
    }

    /** Épisodes dans l'ordre ; un épisode proposé plusieurs fois n'est gardé qu'une fois. */
    suspend fun episodes(input: SourceInput, ref: String, key: String): List<EpisodeStream> = remember(key) {
        val found = when (input) {
            is SourceInput.Xtream -> client.call(input, "action" to "get_series_info", "series_id" to ref)?.get("episodes")
                .let { episodes ->
                    // Saisons en liste de listes ou en objet, selon le serveur.
                    when (episodes) {
                        is kotlinx.serialization.json.JsonArray -> episodes.flatMap { (it as? kotlinx.serialization.json.JsonArray)?.items() ?: listOfNotNull(it.obj) }
                        is kotlinx.serialization.json.JsonObject -> episodes.values.flatMap { it.items() }
                        else -> emptyList()
                    }
                }.mapNotNull { raw ->
                    val id = raw.filled("id") ?: return@mapNotNull null
                    val episode = positive(raw.number("episode_num")) ?: return@mapNotNull null
                    EpisodeStream(raw.int("season") ?: 0, episode, client.file(input, "series", id, extension(raw.text("container_extension"))),
                        positive(raw.number("added"))?.let { it * 1000L })
                }
            is SourceInput.M3u -> client.m3u(input) { lines ->
                val found = m3uEntries(lines).mapNotNull { entry ->
                    val match = matchesRef(entry, MediaType.TV, ref)
                    if (match == 0) null else episodeOf(entry.name)?.let { (season, episode) -> match to EpisodeStream(season, episode, entry.url, null) }
                }.toList()
                (found.filter { it.first == 2 }.ifEmpty { found }).map { it.second }
            }
        }
        found.distinctBy { it.season to it.episode }.sortedWith(compareBy({ it.season }, { it.episode }))
    }
}

private val IN_FRENCH = mapOf("fr" to 6, "multi" to 6, null to 3, "vost" to 2, "vo" to 1, "en" to 1)
private val IN_ORIGINAL = mapOf("vost" to 6, "multi" to 4, "vo" to 4, null to 3, "en" to 3, "fr" to 3)
private val HEAVY = Regex("(?i)\\b(?:4K|UHD|2160p)\\b")

/** La langue demandée d'abord, puis la moins lourde ou, sur une télé 4K, la plus fine. */
fun preferred(versions: List<Version>, original: Boolean = false, uhd: Boolean = false): Version? = versions.maxByOrNull { v ->
    ((if (original) IN_ORIGINAL else IN_FRENCH)[v.language] ?: 0) + (if (HEAVY.containsMatchIn(v.name)) (if (uhd) 0.5 else -0.5) else 0.0)
}
