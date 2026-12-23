package tv.seance.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Univers préparés, écrits dans univers.json (tiré de l'app Mac). Une collection TMDB ne contient que des films et
 * oublie souvent les dérivés : chaque recette réunit donc des collections et des titres choisis.
 */
@Serializable
data class Franchise(
    val id: String, val name: String, val look: UniverseLook, val collections: List<Int> = emptyList(),
    val movies: List<Int> = emptyList(), val tv: List<Int> = emptyList()
) {
    val titles: List<String> get() = movies.map { "movie-$it" } + tv.map { "tv-$it" }
}

@Serializable
data class StoryGroup(val name: String, val keys: List<String>, val detail: String = "")

@Serializable
data class StoryChapter(val key: String, val name: String, val mark: String, val part: String? = null)

@Serializable
data class Story(
    val kind: Kind, val eras: List<StoryGroup> = emptyList(), val views: List<StoryGroup> = emptyList(),
    val heading: String = "", val chapters: List<StoryChapter> = emptyList(), val groups: List<StoryGroup> = emptyList()
) {
    @Serializable
    enum class Kind { @SerialName("timeline") TIMELINE, @SerialName("eras") ERAS, @SerialName("chapters") CHAPTERS }
}

@Serializable
private data class Recipes(val franchises: List<Franchise>, val stories: Map<String, Story>)

private val recipes: Recipes by lazy {
    json.decodeFromString(Recipes.serializer(), Franchise::class.java.getResourceAsStream("/univers.json")!!.bufferedReader().readText())
}
val FRANCHISES: List<Franchise> get() = recipes.franchises
val STORIES: Map<String, Story> get() = recipes.stories

/** Film de saga assez connu pour que son nom et son année suffisent à le reconnaître. */
data class SagaFilm(val id: Int, val year: String, val names: List<String>)

/** « 11|1977|La Guerre des étoiles|Star Wars », après les six premières colonnes d'une ligne de sagas.txt. */
fun filmsOf(line: String): List<SagaFilm> = line.split('\t').drop(6).map { film ->
    film.split('|').let { SagaFilm(it[0].toInt(), it[1], it.drop(2)) }
}

/** Titre possédé, réduit à ce qui sert à former les univers. */
data class Member(val key: String, val collectionId: Int?, val collectionName: String?, val popularity: Double, val backdrop: String?)

data class Group(
    val key: String, val name: String, val kind: UniverseKind, val franchise: Franchise?, val collections: List<Int>,
    /** Du plus au moins populaire. */
    val members: List<Member>,
    val logo: UniverseLogo? = franchise?.look?.logo
)

private const val MIN_PREPARED = 2
private const val MIN_SAGA = 3
private val SAGA_SUFFIX = Regex("(?i)\\s*(?:[\\-–:]\\s*|\\()?(?:la\\s+)?(?:saga|collection)\\)?\\s*$")

/** « Le Parrain - Saga » → « Le Parrain ». */
fun sagaName(name: String): String = SAGA_SUFFIX.replace(name, "").trim().ifEmpty { name }

/** Une saga livrée avec l'app ; `total` : ses films, possédés ou non ; `logo` : celui d'un film qui porte le même nom. */
class Saga(val popularity: Double, val total: Int, val logo: String? = null)

/** Les sagas les plus connues d'abord. À notoriété proche, une saga complète passe devant une saga entamée. */
private fun weightOf(group: Group, saga: Saga?): Double =
    if (saga == null) group.members.first().popularity * 2
    else saga.popularity * (1 + minOf(1.0, group.members.size.toDouble() / saga.total))

fun buildUniverses(owned: List<Member>, franchises: List<Franchise>, sagasById: Map<Int, Saga> = emptyMap()): List<Group> {
    val sorted = owned.sortedByDescending { it.popularity }
    val byKey = sorted.associateBy { it.key }
    val byCollection = sorted.filter { it.collectionId != null }.groupBy { it.collectionId!! }
    val prepared = franchises.map { f ->
        val members = (f.titles.mapNotNull { byKey[it] } + f.collections.flatMap { byCollection[it].orEmpty() }).distinct().sortedByDescending { it.popularity }
        Group("franchise-${f.id}", f.name, UniverseKind.FRANCHISE, f, f.collections, members)
    }
    // Une collection déjà couverte par un univers préparé ne donne pas une seconde tuile.
    val covered = prepared.flatMap { it.collections }.toSet()
    val sagas = byCollection.filterKeys { it !in covered }.map { (id, members) ->
        Group("saga-$id", sagaName(members.first().collectionName ?: ""), UniverseKind.SAGA, null, listOf(id), members, sagasById[id]?.logo?.let { UniverseLogo(it) })
    }
    return prepared.filter { it.members.size >= MIN_PREPARED } + sagas.filter { it.members.size >= MIN_SAGA }.sortedByDescending { weightOf(it, sagasById[it.collections.first()]) }
}

/** Une image par tuile, sans la répéter quand deux univers partagent des films. */
fun pickBackdrops(universes: List<Group>): Map<String, String?> {
    val used = HashSet<String>()
    return universes.associate { universe ->
        // Un film représente mieux un univers que sa série dérivée du moment.
        val images = universe.members.sortedBy { !it.key.startsWith("movie-") }.mapNotNull { it.backdrop }
        val image = images.firstOrNull { it !in used } ?: images.firstOrNull()
        if (image != null) used += image
        universe.key to image
    }
}

private const val REST = "Autres récits"

/**
 * Présentation d'un univers. Les titres manquants y tiennent leur place, sauf dans un groupe dont on ne possède rien.
 * `saga` : son nom, pour le présenter même sans récit écrit.
 */
fun layoutOf(story: Story?, items: List<Title>, missing: List<Title> = emptyList(), saga: String? = null): UniverseLayout? {
    if (story == null) return saga?.let { layoutFrom(it, items + missing) }
    val mine = items.map { it.key }.toSet()
    val all = (items + missing).associateBy { it.key }
    val left = LinkedHashMap(all)
    fun group(g: StoryGroup, from: Map<String, Title>): UniverseGroup =
        UniverseGroup(g.name, g.keys.mapNotNull { from[it] }.also { g.keys.forEach(left::remove) }, g.detail)
    fun filled(groups: List<UniverseGroup>): List<UniverseGroup> = groups.filter { g -> g.items.any { it.key in mine } }
    fun rest(): UniverseGroup = UniverseGroup(REST, left.values.toList())
    return when (story.kind) {
        Story.Kind.TIMELINE -> {
            val eras = story.eras.map { group(it, left.toMap()) }
            UniverseLayout.Timeline(filled(eras + rest()), filled(story.views.map { group(it, all) }))
        }
        Story.Kind.ERAS -> UniverseLayout.Eras(filled(story.eras.map { group(it, left.toMap()) }.let { it + rest() }))
        Story.Kind.CHAPTERS -> {
            val chapters = story.chapters.mapNotNull { c -> left.remove(c.key)?.let { Chapter(it, c.name, c.mark, c.part) } }
            if (chapters.none { it.title.key in mine }) return null
            UniverseLayout.Chapters(story.heading, chapters, filled(story.groups.map { group(it, left.toMap()) }.let { it + rest() }))
        }
    }
}
