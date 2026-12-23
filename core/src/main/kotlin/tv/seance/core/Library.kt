package tv.seance.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors

private const val PARALLEL = 8
/** Écrits ensemble : une mémoire de télé est lente à chaque validation. */
private const val BATCH = 40
private const val STATUS_INTERVAL = 700L
/** Une lecture ne doit pas attendre plus que ça l'état de l'abonnement. */
private const val ACCOUNT_PATIENCE = 1500L
/** Avec une autre version sous la main, on n'attend pas longtemps une source muette. */
private const val QUICK_ADDRESS = 8000L
/** Le temps pendant lequel le fournisseur peut encore compter une lecture arrêtée. */
private const val STILL_COUNTED = 60_000L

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
    private var quiet = false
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
                    LibraryStatus(if (importing) Activity.IMPORT else matching, imported, error, sources(), counts(), toEnrich(), quiet)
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
    /** `quiet` : personne ne l'a demandé, on reste discret et prudent. */
    suspend fun refresh(id: Long, quiet: Boolean = false) = import(id, "", unseal(sealed(id)), quiet)
    /** Les identifiants d'une source ont changé. */
    suspend fun replace(id: Long, input: SourceInput) = import(id, "", input)
    /** Une source illisible n'empêche pas de lire les autres. */
    suspend fun inputs(): List<Pair<Long, SourceInput>> = shelf.read { sealedSources() }.mapNotNull { (id, sealed) -> runCatching { id to unseal(sealed) }.getOrNull() }
    suspend fun account(id: Long): Account? = sources.account(unseal(sealed(id)), 15_000)
    private suspend fun sealed(id: Long): ByteArray = shelf.read { sealedSource(id) }?.second ?: throw SeanceError(Failure.NOT_FOUND)

    private suspend fun import(id: Long?, name: String, input: SourceInput, quiet: Boolean = false) {
        if (importing) throw SeanceError(Failure.BUSY)
        importing = true
        this.quiet = quiet
        imported = 0
        changes.trySend(Unit)
        try {
            val items = sources.import(input) { count ->
                imported = count
                changes.trySend(Unit)
            }
            if (quiet) refusePartial(id, items)
            shelf.read { saveImport(id, name, seal(input), items) }
        } finally {
            importing = false
            changes.trySend(Unit)
        }
        resume()
    }

    /** Un fournisseur en difficulté peut répondre à moitié : sans personne devant l'écran, on garde l'ancienne liste. */
    private suspend fun refusePartial(id: Long?, items: List<ImportedItem>) {
        val before = shelf.read { sources() }.firstOrNull { it.id == id } ?: return
        val movies = items.count { it.type == MediaType.MOVIE }
        if (movies < before.movies / 2 || items.size - movies < before.series / 2) throw SeanceError(Failure.SOURCE_PARTIAL)
    }

    suspend fun eraseSources() {
        // Un import en cours écrirait dans une source qui n'existe plus.
        if (importing) throw SeanceError(Failure.BUSY)
        shelf.read { eraseSources() }
        changes.trySend(Unit)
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
                // Les titres déjà reconnus servent aux nouveaux : leurs indices d'abord.
                val old = shelf.read { withoutClue(5 * BATCH) }
                if (old.isNotEmpty()) {
                    val clues = clues(old)
                    shelf.read { saveClues(clues) }
                    continue
                }
                if (works.isNotEmpty()) {
                    matching = Activity.MATCH
                    val clues = clues(works)
                    val left = shelf.read {
                        saveClues(clues)
                        adoptTwins(works)
                    }
                    changes.trySend(Unit)
                    if (left.isNotEmpty()) drain(left, { it.id to matchWork(fetch, it) }) { saveMatches(it) }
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

    private suspend fun clues(works: List<Work>): List<Pair<Long, String>> = withContext(Dispatchers.Default) { works.map { it.id to clueOf(it.name, it.year) } }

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
        val chosen = choose(MediaType.TV, id, wanted, original).version
        val candidates = candidatesFor(shelf.read { versions(MediaType.TV, id) }, chosen)
        // Une source en panne laisse répondre une autre : la liste des épisodes est la même.
        val (version, list) = firstWorking(if (wanted == chosen) candidates else health.order(candidates), { Room(0) }) { choice, last ->
            try {
                val load = suspend { streams.episodes(unseal(sealed(choice.source)), choice.ref, choice.version).ifEmpty { throw SeanceError(Failure.STREAM_MISSING) } }
                choice.version to if (last) load() else withTimeoutOrNull(QUICK_ADDRESS) { load() } ?: throw SeanceError(Failure.SOURCE_UNREACHABLE)
            } catch (error: SeanceError) {
                health.failed(choice.version, error.failure)
                throw error
            }
        }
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
        return EpisodeList(version, episodes, next)
    }

    private val health = Health()
    /** Source en cours de lecture, et dernière lecture arrêtée ici pour chacune. */
    private var using: Long? = null
    private val lastUse = HashMap<Long, Long>()

    fun released() {
        using?.let { lastUse[it] = System.currentTimeMillis() }
        using = null
    }

    /** Places libres, d'après le fournisseur. S'il tarde ou se tait, on lit : avertir, jamais bloquer. */
    private suspend fun room(source: Long): Room {
        val known = orElse(null) { sources.account(unseal(sealed(source)), ACCOUNT_PATIENCE) } ?: return Room(0)
        if (known.state != AccountState.ACTIVE) return Room(-1)
        val own = System.currentTimeMillis() - (lastUse[source] ?: 0) < STILL_COUNTED
        if (known.isFull(own)) return Room(0, SeanceError(Failure.STREAM_LIMIT, account = known))
        return Room(if (known.max != null && known.active != null) known.max - known.active else 0)
    }

    private suspend fun addressOf(target: PlayTarget, choice: Choice): String {
        val input = unseal(sealed(choice.source))
        if (target.type == MediaType.MOVIE) return streams.movie(input, choice.ref, choice.version)
        return streams.episodes(input, choice.ref, choice.version).firstOrNull { it.season == target.season && it.episode == target.episode }?.url
            ?: throw SeanceError(Failure.STREAM_MISSING)
    }

    /** Le fournisseur refuse sans dire pourquoi : l'état de l'abonnement l'explique souvent. */
    suspend fun refusal(version: String): SeanceError = refusalOf(orElse(null) { sources.account(unseal(sealed(sourceOf(version))), 2 * ACCOUNT_PATIENCE) })

    /**
     * Adresse à lire. Une source en panne ou pleine laisse sa place à une autre, dans la même langue.
     * `failed` : version qui vient de casser, et comment. `force` : lire même si l'abonnement semble complet.
     */
    suspend fun play(target: PlayTarget, wanted: String?, original: Boolean, failed: Pair<String, Failure>? = null, force: Boolean = false): PlayInfo {
        released()
        val (type, id, season, episode) = target
        failed?.let { (version, failure) -> health.failed(version, failure) }
        val versions = shelf.read { versions(type, id) }
        val chosen = choose(type, id, wanted, original).version
        val candidates = candidatesFor(versions, chosen)
        val rooms = HashMap<Long, Room>()
        val (version, url) = firstWorking(
            // Une version choisie passe d'abord, sauf si elle vient de casser.
            if (wanted == chosen && failed == null) candidates else health.order(candidates.filter { it.version != failed?.first }.ifEmpty { candidates }),
            { choice -> if (force) Room(0) else rooms.getOrPut(choice.source) { room(choice.source) } }
        ) { choice, last ->
            try {
                choice.version to if (last) addressOf(target, choice)
                else withTimeoutOrNull(QUICK_ADDRESS) { addressOf(target, choice) } ?: throw SeanceError(Failure.SOURCE_UNREACHABLE)
            } catch (error: SeanceError) {
                health.failed(choice.version, error.failure)
                throw error
            }
        }
        using = sourceOf(version)
        val title = shelf.read { titleOf("${type.id}-$id") }
        val progress = shelf.read { progressOf(type, id) }.firstOrNull { it.season == season && it.episode == episode }?.progress
        val start = if (progress == null || progress.done) 0.0 else maxOf(0.0, progress.position - 3)
        val spares = candidates.size - 1
        if (type == MediaType.MOVIE) return PlayInfo(target, version, url, start, title?.title ?: "", "", null, title?.backdrop, spares)
        val list = episodes(id, version, original).episodes
        val at = list.indexOfFirst { it.season == season && it.episode == episode }
        return PlayInfo(target, version, url, start, title?.title ?: "", list.getOrNull(at)?.let { "${it.code} : ${it.title}" }.orEmpty(), if (at < 0) null else list.getOrNull(at + 1), title?.backdrop, spares)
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
