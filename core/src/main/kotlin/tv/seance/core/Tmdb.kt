package tv.seance.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

typealias Params = Map<String, Any>
typealias FetchJson = suspend (path: String, params: Params) -> JsonObject

const val TMDB_API = "https://api.themoviedb.org/3"
private const val IMAGES = "https://image.tmdb.org/t/p"
private const val REGION = "FR"
const val LANGUAGE = "fr-FR"
private const val MIN_VOTES = 20
private const val ANIMATION = 16
private const val DOCUMENTARY = 99

/**
 * TMDB délivre deux identifiants : une clé v3 (32 caractères) ou un jeton v4 (JWT).
 * Les réponses sont gardées sur le disque quelques heures : l'app se rouvre sans tout redemander.
 */
fun httpFetch(client: OkHttpClient, key: String, cached: Boolean = true, api: String = TMDB_API): FetchJson {
    val token = key.startsWith("eyJ")
    val http = client.newBuilder().connectTimeout(12, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (cached && response.isSuccessful) response.newBuilder().removeHeader("Pragma").header("Cache-Control", "max-age=21600").build() else response
        }.build()
    val slots = Semaphore(8)
    suspend fun load(path: String, params: Params, attempt: Int): JsonObject {
        val url = (api + path).toHttpUrl().newBuilder().apply {
            for ((name, value) in params) addQueryParameter(name, value.toString())
            if (!token) addQueryParameter("api_key", key)
        }.build()
        val request = Request.Builder().url(url).apply {
            if (token) header("Authorization", "Bearer $key")
            if (!cached) cacheControl(CacheControl.Builder().noStore().build())
        }.build()
        return try { slots.withPermit {
            withContext(Dispatchers.IO) {
                try {
                    http.newCall(request).execute().use { response ->
                        when {
                            response.code == 401 -> throw SeanceError(Failure.INVALID_KEY)
                            response.code == 404 -> throw SeanceError(Failure.NOT_FOUND)
                            response.code == 429 -> throw SeanceError(Failure.RATE_LIMIT)
                            !response.isSuccessful -> throw SeanceError(Failure.UNKNOWN)
                        }
                        json.parseToJsonElement(response.body!!.string()).obj ?: throw SeanceError(Failure.UNKNOWN)
                    }
                } catch (error: IOException) {
                    throw SeanceError(Failure.NETWORK)
                }
            }
        } } catch (error: SeanceError) {
            // Une page en demande beaucoup d'un coup : TMDB fait parfois patienter un instant.
            if (error.failure != Failure.RATE_LIMIT || !cached || attempt == 3) throw error
            delay(1000L * (attempt + 1))
            load(path, params, attempt + 1)
        }
    }
    return { path, params -> load(path, params, 0) }
}

/** Demandes envoyées d'un coup : après un moment de calme, c'est une page que l'on attend. */
private const val BURST = 30

/** Espace les requêtes (environ 30 par seconde) et patiente quand TMDB demande de ralentir. */
fun throttled(fetch: FetchJson, intervalMs: Long = 33): FetchJson {
    val next = AtomicLong(0)
    return { path, params ->
        var attempt = 0
        var result: JsonObject? = null
        while (result == null) {
            val now = System.currentTimeMillis()
            val at = next.updateAndGet { maxOf(now - BURST * intervalMs, it) + intervalMs } - intervalMs
            delay(maxOf(0, at - now))
            try {
                result = fetch(path, params)
            } catch (error: SeanceError) {
                if (error.failure != Failure.RATE_LIMIT || attempt >= 5) throw error
                attempt++
                next.updateAndGet { maxOf(it, System.currentTimeMillis() + 2000L * attempt) }
            }
        }
        result
    }
}

private fun image(path: String?, size: String): String? = path?.let { "$IMAGES/$size$it" }

/** Même image, à une autre taille. */
fun String.sized(size: String): String = replace(Regex("/t/p/[^/]+/"), "/t/p/$size/")

fun toTitle(raw: JsonObject, fallback: MediaType): Title = Title(
    id = raw.int("id")!!,
    type = when (raw.text("media_type")) { "tv" -> MediaType.TV; "movie" -> MediaType.MOVIE; else -> fallback },
    title = raw.text("title") ?: raw.text("name") ?: "",
    overview = raw.text("overview") ?: "",
    poster = image(raw.text("poster_path"), "w342"),
    backdrop = image(raw.text("backdrop_path"), "w1280"),
    date = raw.filled("release_date") ?: raw.filled("first_air_date"),
    rating = raw.number("vote_average").takeIf { (raw.int("vote_count") ?: 0) >= MIN_VOTES }
)

/** Fiche telle que la bibliothèque l'enregistre. */
data class TitleRecord(
    val title: Title, val originalTitle: String = "", val votes: Int = 0, val popularity: Double = 0.0, val genres: List<Int> = emptyList(),
    val collection: Pair<Int, String>? = null,
    /** Vient d'une fiche complète : les résultats de recherche ne donnent pas la collection des films. */
    val complete: Boolean = false
)

fun toRecord(raw: JsonObject, type: MediaType): TitleRecord = TitleRecord(
    title = toTitle(raw, type).copy(type = type),
    originalTitle = raw.text("original_title") ?: raw.text("original_name") ?: "",
    votes = raw.int("vote_count") ?: 0,
    popularity = raw.number("popularity") ?: 0.0,
    genres = (raw["genre_ids"] as? kotlinx.serialization.json.JsonArray)?.map { it.toString().toInt() } ?: raw.objects("genres").mapNotNull { it.int("id") },
    collection = raw.child("belongs_to_collection")?.let { c -> c.int("id")?.let { it to (c.text("name") ?: "") } },
    complete = type == MediaType.TV || raw.containsKey("genres")
)

fun toList(raw: List<JsonObject>, fallback: MediaType): List<TitleRecord> = raw
    .filter { it.text("media_type") != "person" && (it.text("poster_path") != null || it.text("backdrop_path") != null) }
    .map { toRecord(it, when (it.text("media_type")) { "tv" -> MediaType.TV; "movie" -> MediaType.MOVIE; else -> fallback }) }.distinctBy { it.title.key }

private val HARD_SUBTITLES = Regex("(?i)vost")
private fun pickTrailer(videos: List<JsonObject>): String? = videos
    .filter { it.text("site") == "YouTube" && (it.text("type") == "Trailer" || it.text("type") == "Teaser") }
    .maxByOrNull { v ->
        (if (v.text("type") == "Trailer") 4.0 else 0.0) + (if (v.text("iso_639_1") == "fr") 2.0 else 0.0) + (if (v.text("official") == "true") 1.0 else 0.0) -
            // Sous-titres incrustés : une autre version française passe devant, pas l'anglaise.
            (if (HARD_SUBTITLES.containsMatchIn(v.text("name") ?: "")) 1.5 else 0.0)
    }?.text("key")

/** Un logo de France, sinon celui de la version anglaise : le titre québécois est souvent différent. */
private fun pickLogo(logos: List<JsonObject>): String? {
    val usable = logos.filter { it.text("file_path")?.endsWith(".svg") == false }
    val logo = usable.firstOrNull { it.text("iso_639_1") == "fr" && it.text("iso_3166_1") != "CA" } ?: usable.firstOrNull { it.text("iso_639_1") == "en" }
    return image(logo.text("file_path"), "w500")
}

/** Sans sortie numérique connue, on ne parle plus de film « en salle » au-delà. */
private const val THEATERS_ONLY = 120 * 86_400_000L

/** Vrai si le film n'est sorti qu'au cinéma, tous pays confondus : aucune vraie copie n'existe encore. */
fun onlyInTheaters(raw: JsonObject, now: Long = System.currentTimeMillis()): Boolean {
    val all = raw.child("release_dates").objects("results").flatMap { it.objects("release_dates") }.mapNotNull { r ->
        val at = runCatching { java.time.LocalDate.parse(r.text("release_date")!!.take(10)).toEpochDay() * 86_400_000L }.getOrNull() ?: return@mapNotNull null
        (r.int("type") ?: return@mapNotNull null) to at
    }
    val first = all.filter { it.first in 2..3 }.minOfOrNull { it.second } ?: return false
    return first > now - THEATERS_ONLY && all.none { it.first > 3 && it.second <= now }
}

private fun toDetails(raw: JsonObject, type: MediaType): Details {
    val releases = raw.child("release_dates").objects("results").firstOrNull { it.text("iso_3166_1") == REGION }.objects("release_dates")
    val base = toTitle(raw, type)
    // Types de sortie TMDB : 2 et 3 = salles.
    val french = releases.filter { it.int("type") in 2..3 }.mapNotNull { it.text("release_date")?.take(10) }.minOrNull()
    val original = raw.text("original_title") ?: raw.text("original_name")
    return Details(
        title = base.copy(date = french ?: base.date),
        logo = pickLogo(raw.child("images").objects("logos")),
        genres = raw.objects("genres").mapNotNull { it.text("name") },
        runtime = raw.int("runtime")?.takeIf { it > 0 },
        trailerKey = pickTrailer(raw.child("videos").objects("results")),
        originalTitle = original.takeIf { it != base.title },
        originalLanguage = raw.text("original_language"),
        inTheaters = type == MediaType.MOVIE && onlyInTheaters(raw),
        tagline = raw.text("tagline") ?: "",
        certification = if (type == MediaType.MOVIE) releases.firstNotNullOfOrNull { it.filled("certification") }
        else raw.child("content_ratings").objects("results").firstOrNull { it.text("iso_3166_1") == REGION }.filled("rating"),
        seasons = raw.int("number_of_seasons"),
        authors = if (type == MediaType.MOVIE) raw.child("credits").objects("crew").filter { it.text("job") == "Director" }.mapNotNull { it.text("name") }
        else raw.objects("created_by").mapNotNull { it.text("name") },
        cast = raw.child("credits").objects("cast").take(12).map {
            Person(it.int("id")!!, it.text("name") ?: "", it.text("character") ?: "", image(it.text("profile_path"), "w185"))
        },
        similar = toList(raw.child("recommendations").objects("results"), type),
        art = image(raw.child("images").objects("posters").firstOrNull { it.text("iso_639_1") == null }.text("file_path"), "w780")
    )
}

data class EpisodeRecord(val title: String, val overview: String, val still: String?, val runtime: Int?)
enum class Role(val id: String) { DIRECTOR("director"), ACTOR("actor") }
data class Lead(val id: Int, val name: String)

interface Catalog {
    suspend fun check()
    suspend fun details(type: MediaType, id: Int): Details
    suspend fun trending(): List<TitleRecord>
    suspend fun nowPlaying(): List<TitleRecord>
    /** Les plus populaires d'abord, selon les filtres de recherche de TMDB. */
    suspend fun discover(filters: Params, pages: Int): List<TitleRecord>
    suspend fun collection(id: Int): List<TitleRecord>
    suspend fun runtime(id: Int): Int?
    suspend fun season(id: Int, season: Int): Map<Int, EpisodeRecord>
    /** Identifiant du mot-clé qui porte exactement ce nom, en anglais. */
    suspend fun keyword(name: String): Int?
    /** Réalisation, ou têtes d'affiche présentes à l'écran. */
    suspend fun leads(type: MediaType, id: Int, role: Role): List<Lead>
    /** Films connus d'une personne, les plus populaires d'abord, sans ses rôles de voix ; puis sa notoriété. */
    suspend fun filmography(personId: Int, role: Role): Pair<List<TitleRecord>, Int>
}

private val VOICE = Regex("(?i)\\((voice|voix)")
private fun isVoice(credit: JsonObject): Boolean = VOICE.containsMatchIn(credit.text("character") ?: "")

class TmdbCatalog(private val fetch: FetchJson) : Catalog {
    private suspend fun pages(path: String, count: Int, params: Params = emptyMap()): List<TitleRecord> = coroutineScope {
        val load: suspend (Int) -> JsonObject = { page -> fetch(path, mapOf("language" to LANGUAGE, "page" to page) + params) }
        val first = load(1)
        val rest = (2..minOf(count, first.int("total_pages") ?: 1)).map { async { load(it) } }.awaitAll()
        toList((listOf(first) + rest).flatMap { it.objects("results") }, MediaType.MOVIE)
    }

    private suspend fun full(type: MediaType, id: Int): JsonObject = fetch(
        "/${type.id}/$id",
        mapOf(
            "language" to LANGUAGE,
            "append_to_response" to "videos,credits,images,recommendations,${if (type == MediaType.MOVIE) "release_dates" else "content_ratings"}",
            "include_image_language" to "fr,en,null", "include_video_language" to "fr,en"
        )
    )

    override suspend fun check() {
        fetch("/configuration", emptyMap())
    }
    override suspend fun details(type: MediaType, id: Int): Details = full(type, id).let { withContext(Dispatchers.Default) { toDetails(it, type) } }
    override suspend fun trending(): List<TitleRecord> = pages("/trending/all/week", 10)
    override suspend fun nowPlaying(): List<TitleRecord> = pages("/movie/now_playing", 5, mapOf("region" to REGION))
    override suspend fun discover(filters: Params, pages: Int): List<TitleRecord> =
        pages("/discover/movie", pages, mapOf("sort_by" to "popularity.desc", "include_adult" to false) + filters)
    override suspend fun collection(id: Int): List<TitleRecord> = toList(fetch("/collection/$id", mapOf("language" to LANGUAGE)).objects("parts"), MediaType.MOVIE)
    override suspend fun runtime(id: Int): Int? = fetch("/movie/$id", mapOf("language" to LANGUAGE)).int("runtime")?.takeIf { it > 0 }
    override suspend fun season(id: Int, season: Int): Map<Int, EpisodeRecord> =
        fetch("/tv/$id/season/$season", mapOf("language" to LANGUAGE)).objects("episodes").associate {
            (it.int("episode_number") ?: 0) to
                EpisodeRecord(it.text("name") ?: "", it.text("overview") ?: "", image(it.text("still_path"), "w300"), it.int("runtime")?.takeIf { m -> m > 0 })
        }
    override suspend fun keyword(name: String): Int? =
        fetch("/search/keyword", mapOf("query" to name)).objects("results").firstOrNull { it.text("name")?.lowercase() == name }.int("id")

    override suspend fun leads(type: MediaType, id: Int, role: Role): List<Lead> {
        val raw = full(type, id)
        val credits = raw.child("credits")
        val people = when (role) {
            Role.DIRECTOR -> credits.objects("crew").filter { it.text("job") == "Director" }.take(1)
            Role.ACTOR -> if (raw.objects("genres").any { it.int("id") == ANIMATION }) emptyList() else credits.objects("cast").take(2).filterNot(::isVoice)
        }
        return people.map { Lead(it.int("id")!!, it.text("name") ?: "") }
    }

    override suspend fun filmography(personId: Int, role: Role): Pair<List<TitleRecord>, Int> {
        val raw = fetch("/person/$personId/movie_credits", mapOf("language" to LANGUAGE))
        val credits = when (role) {
            Role.DIRECTOR -> raw.objects("crew").filter { it.text("job") == "Director" }
            Role.ACTOR -> raw.objects("cast").filter { c ->
                val genres = toRecord(c, MediaType.MOVIE).genres
                (c.int("order") ?: 99) < 5 && !isVoice(c) && ANIMATION !in genres && DOCUMENTARY !in genres
            }
        }
        val known = credits.filter { (it.int("vote_count") ?: 0) >= 50 }.sortedByDescending { it.number("popularity") ?: 0.0 }
        return toList(known, MediaType.MOVIE) to known.sumOf { it.int("vote_count") ?: 0 }
    }
}
