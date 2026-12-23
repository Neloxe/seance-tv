package tv.seance.core

import kotlinx.serialization.Serializable

enum class MediaType(val id: String) {
    MOVIE("movie"), TV("tv");

    companion object {
        fun of(id: String): MediaType = if (id == "tv") TV else MOVIE
    }
}

enum class Failure {
    INVALID_KEY, NETWORK, RATE_LIMIT, NOT_FOUND, UNKNOWN,
    SOURCE_AUTH, SOURCE_UNREACHABLE, SOURCE_ADDRESS, SOURCE_UNSAFE, SOURCE_REFUSING, SOURCE_INVALID, SOURCE_EMPTY, SOURCE_PARTIAL, SOURCE_TOO_BIG, BUSY,
    STREAM_MISSING, STREAM_REFUSED, STREAM_LIMIT, STREAM_FAILED, ACCOUNT_EXPIRED,
    HOME_OFFLINE, HOME_OUTDATED, HOME_WAIT, HOME_EMAIL, HOME_CODE, HOME_EXPIRED, HOME_REMOVED, HOME_FULL, HOME_UNINVITED
}

class SeanceError(val failure: Failure, cause: Throwable? = null, /** Précise un refus de lecture. */ val account: Account? = null, /** Réponse exacte du fournisseur, sans adresse ni identifiant. */ val detail: String? = null) : Exception(failure.name, cause)

enum class AccountState { ACTIVE, EXPIRED, REFUSED }

/** Ce que le fournisseur dit de l'abonnement ; null pour ce qu'il ne dit pas. */
data class Account(val max: Int?, val active: Int?, val expires: Long?, val state: AccountState)

@Serializable
data class Title(
    val id: Int,
    val type: MediaType,
    val title: String,
    val overview: String = "",
    val poster: String? = null,
    val backdrop: String? = null,
    /** Date ISO (AAAA-MM-JJ), ou null si TMDB ne la connaît pas. */
    val date: String? = null,
    /** Note sur 10, ou null s'il y a trop peu de votes pour être parlante. */
    val rating: Double? = null
) {
    val key: String get() = "${type.id}-$id"
    val year: String get() = date?.take(4) ?: ""
}

/** « movie-123 » → film 123. */
fun splitKey(key: String): Pair<MediaType, Int> = MediaType.of(key.substringBefore('-')) to key.substringAfter('-').toInt()

data class Person(val id: Int, val name: String, val role: String, val photo: String?)

@Serializable
data class Opinion(val listed: Boolean = false, val taste: Taste? = null)

@Serializable
enum class Taste { LIKE, DISLIKE }

data class Details(
    val title: Title,
    val logo: String?,
    val genres: List<String>,
    val runtime: Int?,
    val trailerKey: String?,
    val originalTitle: String?,
    val originalLanguage: String?,
    val tagline: String,
    val certification: String?,
    val seasons: Int?,
    /** Réalisation pour un film, création pour une série. */
    val authors: List<String>,
    val cast: List<Person>,
    /** Gardent de quoi être reconnus dans vos sources. */
    val similar: List<TitleRecord>,
    /** Affiche sans texte. */
    val art: String?,
    /** Sorti au cinéma depuis peu, et nulle part ailleurs. */
    val inTheaters: Boolean = false
)

@Serializable
data class Row(val id: String, val heading: String, val items: List<Title>, /** Rangée de genre. */ val genre: Int? = null)

/** Titre présenté en grand, et pourquoi. */
@Serializable
data class Headline(val title: Title, val reason: String)

@Serializable
data class Progress(/** En secondes. */ val position: Double, val duration: Double, /** Vu jusqu'au générique. */ val done: Boolean) {
    val share: Float get() = if (done) 1f else if (duration > 0) (position / duration).toFloat().coerceIn(0f, 1f) else 0f
}

/** Tuile de « Reprendre » ou de « Nouveaux épisodes ». */
@Serializable
data class ContinueItem(
    val title: Title, val season: Int, val episode: Int, val progress: Progress? = null,
    /** Nombre d'épisodes arrivés depuis la dernière fois. */
    val arrived: Int = 0
)

/** Une page ne contient que des titres présents dans la bibliothèque. */
@Serializable
data class Page(
    val headlines: List<Headline> = emptyList(),
    val rows: List<Row> = emptyList(),
    val resume: List<ContinueItem> = emptyList(),
    val fresh: List<ContinueItem> = emptyList(),
    val universes: List<UniverseCard> = emptyList(),
    /** Sagas auxquelles il manque un ou deux films. */
    val sagas: List<UniverseCard> = emptyList(),
    /** Des rangées manquent parce que TMDB n'a pas répondu. */
    val incomplete: Boolean = false
)

data class MoreRows(val rows: List<Row>, /** null : plus rien à charger. */ val next: Int?)

@Serializable
enum class UniverseKind { FRANCHISE, SAGA }

@Serializable
data class UniverseLogo(val src: String, /** Part du haut à garder. */ val keep: Double? = null, val clip: String? = null)

@Serializable
data class UniverseLook(
    val color: String, val accent: String, /** Rangée de la page Univers ; null : grandes marques. */ val theme: String? = null,
    val logo: UniverseLogo? = null
)

@Serializable
data class UniverseCard(
    val key: String, val name: String, val kind: UniverseKind, val count: Int, val backdrop: String?,
    val collections: List<Int>, val look: UniverseLook?, val logo: UniverseLogo?, val seen: Int,
    /** Films sortis dans ces collections : possédés, puis total. */
    val films: Pair<Int, Int>? = null
)

/** Titres rangés sous un nom, dans l'ordre où les regarder. */
data class UniverseGroup(val name: String, val items: List<Title>, val detail: String = "")

data class Chapter(val title: Title, val name: String, val mark: String, val part: String?, val art: String? = null, val runtime: Int? = null)

sealed interface UniverseLayout {
    data class Timeline(val eras: List<UniverseGroup>, val views: List<UniverseGroup>) : UniverseLayout
    data class Chapters(val heading: String, val chapters: List<Chapter>, val groups: List<UniverseGroup>) : UniverseLayout
    data class Eras(val eras: List<UniverseGroup>) : UniverseLayout
}

/** `sagas` : combien il y en a en tout, car leur rangée ne montre que les premières. */
data class UniverseHub(val featured: Universe?, val brands: List<UniverseCard>, val shelves: List<Pair<String, List<UniverseCard>>>, val sagas: Int = 0)

enum class Seen { SEEN, STARTED }

data class Universe(
    val card: UniverseCard,
    /** Univers préparé d'origine : choisit aussi son ambiance. */
    val franchise: String?,
    val states: Map<String, Seen>,
    /** À reprendre, ou premier titre jamais vu (saison 0 pour une série pas commencée). */
    val next: ContinueItem?,
    val layout: UniverseLayout?,
    val items: List<Title>,
    /** Titres datés que la bibliothèque ne contient pas. */
    val missing: List<Title> = emptyList()
)

enum class Sort { POPULARITY, DATE, RATING }

data class Browse(
    val type: MediaType? = null, val genre: Int? = null, val sort: Sort = Sort.POPULARITY,
    val search: String = "", val offset: Int = 0, val limit: Int = 20,
    /** Une grille lit les listes de TMDB aussi loin qu'il faut ; une rangée se contente des premières pages. */
    val whole: Boolean = false
)

data class BrowseResult(val total: Int, val items: List<Title>, /** Il reste sans doute des titres plus loin. */ val more: Boolean = false)

@Serializable
sealed interface SourceInput {
    @Serializable
    data class Xtream(val server: String, val username: String, val password: String) : SourceInput

    @Serializable
    data class M3u(val url: String) : SourceInput
}

data class SourceInfo(val id: Long, val name: String, val importedAt: Long, val movies: Int, val series: Int,
    /** Lue par une version de Séance qui en retenait moins : à relire. */
    val outdated: Boolean = false
)

/** Films et séries différents : deux versions, ou deux sources, n'en font qu'un. */
data class TitleCount(val movies: Int = 0, val series: Int = 0) {
    val total: Int get() = movies + series
}

/** PENDING : encore sans fiche. REVIEW : une correspondance plausible, à confirmer par l'utilisateur. */
enum class MatchStatus { PENDING, MATCHED, REVIEW, NONE }

/** MATCH : une petite bibliothèque est lue en entier ; une grande se découvre au fil des pages. */
enum class Activity { IMPORT, MATCH }

data class LibraryStatus(
    val activity: Activity? = null,
    /** Titres lus pendant un import. */
    val imported: Int = 0,
    val error: Failure? = null,
    val sources: List<SourceInfo> = emptyList(),
    val counts: Map<MatchStatus, Int> = emptyMap(),
    val size: TitleCount = TitleCount(),
    /** Change quand les pages sont à recomposer. */
    val revision: Int = 0,
    /** Source en cours de lecture ; null si elle est nouvelle. */
    val reading: Long? = null
) {
    val total: Int get() = counts.values.sum()
    val pending: Int get() = counts[MatchStatus.PENDING] ?: 0
}

/** Un nom fourni par une source, et la fiche proposée. */
data class LibraryEntry(val workId: Long, val type: MediaType, val sourceName: String, val tmdb: Title?)

data class Version(/** Source et référence dans cette source. */ val key: String, val workId: Long, val name: String, val source: String,
    /** « fr », « multi », « vost », « vo », un code de pays ; null si rien ne la dit. */
    val language: String? = languageOfName(name), val category: String? = null
)

/** Un film, ou un épisode ; saison et épisode valent 0 pour un film. */
@Serializable
data class PlayTarget(val type: MediaType, val id: Int, val season: Int = 0, val episode: Int = 0)

data class Episode(
    val season: Int, val episode: Int, val title: String, val overview: String, val still: String?, val runtime: Int?, val progress: Progress?
) {
    val code: String get() = "S$season É$episode"
}

data class EpisodeList(val version: String, val episodes: List<Episode>, /** Celui à lancer. */ val next: Episode?)

data class PlayInfo(
    val target: PlayTarget, val version: String, val url: String, val start: Double,
    val title: String, /** « S2 É4 : Titre », vide pour un film. */ val label: String, val next: Episode?, val backdrop: String?,
    /** Autres versions capables de prendre le relais. */
    val spares: Int = 0,
    /** Choisie à la main : elle passera d'abord la prochaine fois. */
    val picked: Boolean = false,
    /** Son voulu ; null pour une version choisie à la main, qu'on lit telle quelle. */
    val wish: Wish? = null,
    /** On sait déjà que la langue voulue n'y est pas, et rien de mieux ne répond. */
    val settled: Boolean = false,
    /** Langue des pistes sans étiquette, d'après la source. */
    val implied: String? = null,
    /** Défaut d'image annoncé par le fournisseur. */
    val picture: Picture? = null,
    /** Choisie à l'instant dans la liste, où son nom prévenait déjà. */
    val warned: Boolean = false
)
