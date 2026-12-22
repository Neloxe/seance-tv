package tv.seance.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

private const val PARALLEL = 8
/** Écrits ensemble : une mémoire de télé est lente à chaque validation. */
private const val BATCH = 40
private const val STATUS_INTERVAL = 700L

/** Import, identification en arrière-plan et choix des vidéos. */
class Library(
    path: String,
    private val scope: CoroutineScope,
    private val sources: SourceClient,
    /** Chiffre et déchiffre les réglages d'une source, seule forme écrite sur le disque. */
    private val seal: (SourceInput) -> ByteArray,
    private val unseal: (ByteArray) -> SourceInput,
    /** Télé 4K : à langue égale, on lance la meilleure image. */
    private val uhd: Boolean = false
) {
    private val dispatcher = Executors.newSingleThreadExecutor { Thread(it, "bibliothèque") }.asCoroutineDispatcher()
    val shelf = Shelf(Store(path), dispatcher)
    private val streams = Streams(sources)

    /** Requêtes d'identification : espacées, sans copie sur le disque. */
    private var fetch: FetchJson? = null
    private var catalog: Catalog? = null
    private var imported = 0
    private var importing = false
    private var matching: Activity? = null
    private var error: Failure? = null
    private var job: Job? = null
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val state = MutableStateFlow<LibraryStatus?>(null)
    /** null : pas encore lu. */
    val status: StateFlow<LibraryStatus?> get() = state
    /** Une lecture est en cours : l'identification attend, pour lui laisser le réseau et le processeur. */
    val playing = MutableStateFlow(false)

    init {
        changes.trySend(Unit)
        scope.launch {
            for (change in changes) {
                state.value = shelf.read {
                    LibraryStatus(if (importing) Activity.IMPORT else matching, imported, error, sources(), counts(), toEnrich())
                }
                delay(STATUS_INTERVAL)
            }
        }
    }

    fun use(fetch: FetchJson?, catalog: Catalog?) {
        this.fetch = fetch
        this.catalog = catalog
        resume()
    }

    suspend fun add(name: String, input: SourceInput) = import(null, name, input)
    suspend fun refresh(id: Long) = import(id, "", unseal(sealed(id)))
    private suspend fun sealed(id: Long): ByteArray = shelf.read { sealedSource(id) }?.second ?: throw SeanceError(Failure.NOT_FOUND)

    private suspend fun import(id: Long?, name: String, input: SourceInput) {
        if (importing) throw SeanceError(Failure.BUSY)
        importing = true
        imported = 0
        changes.trySend(Unit)
        try {
            val items = sources.import(input) { count ->
                imported = count
                changes.trySend(Unit)
            }
            shelf.read { saveImport(id, name, seal(input), items) }
        } finally {
            importing = false
            changes.trySend(Unit)
        }
        resume()
    }

    suspend fun remove(id: Long) {
        shelf.read { removeSource(id) }
        changes.trySend(Unit)
    }

    /** Reprend l'identification là où elle s'était arrêtée. */
    fun resume() {
        if (job?.isActive == true || fetch == null) return
        job = scope.launch { match() }
    }

    private suspend fun match() {
        error = null
        matching = Activity.MATCH
        changes.trySend(Unit)
        try {
            // L'identification passe avant la lecture des détails, y compris pour un import arrivé entre-temps.
            while (true) {
                playing.first { !it }
                val fetch = fetch ?: break
                val works = shelf.read { pending(BATCH) }
                if (works.isNotEmpty()) {
                    matching = Activity.MATCH
                    drain(works, { it.id to matchWork(fetch, it) }) { saveMatches(it) }
                    continue
                }
                val titles = shelf.read { incomplete(BATCH) }
                if (titles.isEmpty()) break
                matching = Activity.ENRICH
                drain(titles, { (type, id) ->
                    try {
                        fetchTitle(fetch, type, id)
                    } catch (error: SeanceError) {
                        if (error.failure != Failure.NOT_FOUND) throw error
                        shelf.read { markComplete(type, id) }
                        null
                    }
                }) { saveTitles(it.filterNotNull()) }
            }
        } catch (failure: SeanceError) {
            // Les œuvres restent « à identifier » : la reprise repart d'où l'on s'est arrêté.
            error = failure.failure
        } finally {
            matching = null
            changes.trySend(Unit)
        }
    }

    /** Traite une liste à plusieurs et enregistre ce qui a abouti, même si le reste échoue. */
    private suspend fun <T, R> drain(items: List<T>, load: suspend (T) -> R, save: Store.(List<R>) -> Unit) {
        val slots = Semaphore(PARALLEL)
        var failure: Exception? = null
        val results = items.mapAsync { item ->
            slots.withPermit {
                if (failure != null) return@withPermit null
                try {
                    Result.success(load(item))
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    failure = error
                    null
                }
            }
        }
        shelf.read { save(results.mapNotNull { it?.getOrNull() }) }
        changes.trySend(Unit)
        failure?.let { throw it as? SeanceError ?: SeanceError(Failure.UNKNOWN, it) }
    }

    suspend fun search(type: MediaType, query: String): List<Title> =
        toList(requireFetch()("/search/${type.id}", mapOf("query" to query, "language" to LANGUAGE, "include_adult" to false)).objects("results"), type)

    private fun requireFetch(): FetchJson = fetch ?: throw SeanceError(Failure.INVALID_KEY)

    /** Correction à la main ; `tmdbId` null : ce n'est ni un film ni une série connus. */
    suspend fun assign(workId: Long, tmdbId: Int?) {
        val type = shelf.read { workType(workId) } ?: throw SeanceError(Failure.NOT_FOUND)
        val title = tmdbId?.let { fetchTitle(requireFetch(), type, it) }
        shelf.read { saveMatches(listOf(workId to MatchResult(if (title != null) MatchStatus.MATCHED else MatchStatus.NONE, 1.0, title)), manual = true) }
        changes.trySend(Unit)
    }

    private class Chosen(val version: String, val input: SourceInput, val ref: String)

    private suspend fun choose(type: MediaType, id: Int, wanted: String?, original: Boolean): Chosen {
        val versions = shelf.read { versions(type, id) }
        val version = wanted?.takeIf { w -> versions.any { it.key == w } } ?: shelf.read { lastVersion(type, id) } ?: preferred(versions, original, uhd)?.key
            ?: throw SeanceError(Failure.STREAM_MISSING)
        val input = unseal(sealed(version.substringBefore('/').toLong()))
        return Chosen(version, input, version.substringAfter('/'))
    }

    suspend fun episodes(id: Int, wanted: String? = null, original: Boolean = false): EpisodeList {
        val chosen = choose(MediaType.TV, id, wanted, original)
        val list = streams.episodes(chosen.input, chosen.ref, chosen.version).ifEmpty { throw SeanceError(Failure.STREAM_MISSING) }
        shelf.read { saveEpisodes(id, list) }
        // Titres et images de TMDB si possible : ceux du fournisseur se résument souvent à un numéro.
        val known = list.map { it.season }.distinct().mapAsync { season -> season to orElse(emptyMap()) { catalog?.season(id, season) ?: emptyMap() } }.toMap()
        val seen = shelf.read { progressOf(MediaType.TV, id) }
        val progress = seen.associateBy { it.season to it.episode }
        val episodes = list.map { e ->
            val record = known[e.season]?.get(e.episode)
            Episode(
                e.season, e.episode, record?.title?.ifEmpty { null } ?: "Épisode ${e.episode}", record?.overview ?: "", record?.still, record?.runtime,
                progress[e.season to e.episode]?.progress
            )
        }
        val last = episodes.indexOfFirst { it.season == seen.firstOrNull()?.season && it.episode == seen.first().episode }
        val next = when {
            last < 0 -> episodes.firstOrNull { it.season > 0 } ?: episodes.first()
            episodes[last].progress!!.done -> episodes.getOrNull(last + 1)
            else -> episodes[last]
        }
        return EpisodeList(chosen.version, episodes, next)
    }

    suspend fun play(target: PlayTarget, wanted: String?, original: Boolean): PlayInfo {
        val (type, id, season, episode) = target
        val title = shelf.read { titleOf("${type.id}-$id") }
        val progress = shelf.read { progressOf(type, id) }.firstOrNull { it.season == season && it.episode == episode }?.progress
        val start = if (progress == null || progress.done) 0.0 else maxOf(0.0, progress.position - 3)
        if (type == MediaType.MOVIE) {
            val chosen = choose(type, id, wanted, original)
            return PlayInfo(target, chosen.version, streams.movie(chosen.input, chosen.ref, chosen.version), start, title?.title ?: "", "", null, title?.backdrop)
        }
        val list = episodes(id, wanted, original)
        val chosen = choose(type, id, list.version, original)
        val at = list.episodes.indexOfFirst { it.season == season && it.episode == episode }
        val url = streams.episodes(chosen.input, chosen.ref, chosen.version).firstOrNull { it.season == season && it.episode == episode }?.url
        if (at < 0 || url == null) throw SeanceError(Failure.STREAM_MISSING)
        return PlayInfo(target, list.version, url, start, title?.title ?: "", "${list.episodes[at].code} : ${list.episodes[at].title}", list.episodes.getOrNull(at + 1), title?.backdrop)
    }

    /** Cherche les nouveaux épisodes des séries suivies. */
    suspend fun checkSeries() {
        for (id in shelf.read { followed() }) orElse(Unit) {
            val chosen = choose(MediaType.TV, id, null, false)
            // Une liste M3U devrait être relue en entier pour chaque série.
            if (chosen.input is SourceInput.Xtream) {
                val list = streams.episodes(chosen.input, chosen.ref, chosen.version)
                shelf.read { saveEpisodes(id, list) }
            }
        }
    }

    suspend fun close() = withContext(dispatcher) { shelf.store.close() }
}
