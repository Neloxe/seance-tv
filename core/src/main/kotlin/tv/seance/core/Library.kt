package tv.seance.core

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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

private const val BATCH = 200
/** Une petite bibliothèque est lue en entier : elle tient en quelques secondes, et TMDB la mettrait peu en avant. */
private const val SMALL = 500
private const val KEEP_FEEDS = 7 * 86_400_000L
private const val STATUS_INTERVAL = 700L
/** Une lecture ne doit pas attendre plus que ça l'état de l'abonnement. */
private const val ACCOUNT_PATIENCE = 1500L
/** Avec une autre version sous la main, on n'attend pas longtemps une source muette. */
private const val QUICK_ADDRESS = 8000L
/** Le temps pendant lequel le fournisseur peut encore compter une lecture arrêtée. */
private const val STILL_COUNTED = 60_000L
private const val SURVEY_AFTER = 3000L
/** Le temps d'apprendre la langue d'origine ; sans elle, on lit quand même. */
private const val ORIGINAL_PATIENCE = 2500L
/** Un fournisseur peut remplacer un fichier : ce qu'on y a entendu s'oublie. */
private const val HEARD_FOR = 6 * 3_600_000L

/** Sagas livrées avec l'app : la première ligne change avec leur contenu. */
private fun sagas() = Library::class.java.getResourceAsStream("/sagas.txt")!!.bufferedReader()

/** Import, reconnaissance des titres et choix des vidéos. */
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
    val shelf = Shelf({ Store(path) }, dispatcher)
    private val demand = Demand(shelf, scope, { fetch }, ::grown) { changes.trySend(Unit) }
    private val streams = Streams(sources)

    /** Requêtes d'identification : espacées, sans copie sur le disque. */
    private var fetch: FetchJson? = null
    private var catalog: Catalog? = null
    private var imported = 0
    private var importing = false
    private var reading: Long? = null
    /** Une petite bibliothèque est en cours de lecture : le seul travail annoncé. */
    private var matching = false
    private var size: TitleCount? = null
    private var revision = 0
    private var error: Failure? = null
    private var job: Job? = null
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val state = MutableStateFlow<LibraryStatus?>(null)
    /** null : pas encore lu. */
    val status: StateFlow<LibraryStatus?> get() = state
    /** Une lecture est en cours : l'identification attend, pour lui laisser le réseau et le processeur. */
    val playing = MutableStateFlow(false)

    init {
        shelf.demand = demand
        changes.trySend(Unit)
        scope.launch {
            shelf.read {
                forgetFeeds(System.currentTimeMillis() - KEEP_FEEDS)
                loadSagas(sagas().use { it.readLine() }) { sagas().lineSequence().drop(1) }
            }
            for (change in changes) {
                val revision = revision
                state.value = shelf.read {
                    val count = size ?: size().also { size = it }
                    LibraryStatus(if (importing) Activity.IMPORT else if (matching) Activity.MATCH else null, imported, error, sources(), counts(), count, revision, reading)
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
    suspend fun checkup(id: Long): Checkup = sources.checkup(unseal(sealed(id)), 8000)
    private suspend fun sealed(id: Long): ByteArray = shelf.read { sealedSource(id) }?.second ?: throw SeanceError(Failure.NOT_FOUND)

    private suspend fun import(id: Long?, name: String, input: SourceInput, quiet: Boolean = false) {
        if (importing) throw SeanceError(Failure.BUSY)
        importing = true
        reading = id
        imported = 0
        changes.trySend(Unit)
        try {
            val items = sources.import(input) { count ->
                imported = count
                changes.trySend(Unit)
            }
            if (quiet) refusePartial(id, items)
            shelf.read { saveImport(id, name, seal(input), items) }
            fillClues(MatchStatus.PENDING)
            renewed()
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
        renewed()
        changes.trySend(Unit)
    }

    suspend fun remove(id: Long) {
        shelf.read { removeSource(id) }
        renewed()
        changes.trySend(Unit)
    }

    /** Vos titres ont changé : les pages sont à recomposer. */
    private fun renewed() {
        size = null
        revision++
        demand.renewed()
    }

    /** Des univers ont gagné des titres : les pages sont à recomposer, mais rien n'est à rechercher de nouveau. */
    private fun grown() {
        revision++
        changes.trySend(Unit)
    }

    /** Une fois les pages affichées, pour ne pas les retarder. Une lecture passe toujours avant. */
    private var survey: Job? = null
    private fun surveyLater() {
        if (survey?.isActive == true) return
        survey = scope.launch {
            delay(SURVEY_AFTER)
            val edition = withContext(Dispatchers.IO) { sagas().use { it.readLine() } }
            withContext(Dispatchers.Default) { demand.survey(edition, { sagas().lineSequence().drop(1).flatMap(::filmsOf) }) { playing.first { !it } } }
        }
    }

    /** Reprend la reconnaissance là où elle s'était arrêtée. */
    fun resume() {
        if (job?.isActive == true || fetch == null) return
        job = scope.launch { match() }
    }

    private suspend fun match() {
        error = null
        changes.trySend(Unit)
        try {
            shelf.read { link() }
            if (fillClues(MatchStatus.PENDING)) {
                shelf.read { outdateFeeds(true) }
                renewed()
                changes.trySend(Unit)
            }
            // Chaque tour repart du plus utile, y compris pour un import arrivé entre-temps.
            do playing.first { !it } while (fetch != null && step())
        } catch (failure: SeanceError) {
            // Les œuvres restent « à identifier » : la reprise repart d'où l'on s'est arrêté.
            error = failure.failure
        } finally {
            if (matching) {
                matching = false
                renewed()
            }
            changes.trySend(Unit)
        }
        surveyLater()
        refreshOutdated()
        fillClues(MatchStatus.MATCHED)
    }

    /**
     * Ce qui ne peut pas attendre d'être affiché, et rien d'autre : les titres que vous suivez, et les identifiants douteux
     * déjà croisés. Une petite bibliothèque, elle, est lue en entier. Faux quand tout est fait.
     */
    private suspend fun step(): Boolean {
        if (shelf.read { checkKnown(BATCH) }) return true
        val urgent = shelf.read { Lacking(cherished(), doubted(BATCH)) }
        if (!urgent.isEmpty) {
            demand.resolve(urgent)
            return true
        }
        val left = shelf.read { counts() }[MatchStatus.PENDING] ?: 0
        if (left == 0 || !matching && left > SMALL) return false
        matching = true
        changes.trySend(Unit)
        demand.resolve(shelf.read { Lacking(unread(BATCH), pending(BATCH)) })
        return true
    }

    /** Calcule à part ce que chaque nom désigne : trop long pour le faire attendre à l'enregistrement. */
    private suspend fun fillClues(status: MatchStatus): Boolean {
        var any = false
        while (true) {
            if (status == MatchStatus.MATCHED) playing.first { !it }
            val works = shelf.read { withoutClue(status, 4 * BATCH) }
            if (works.isEmpty()) return any
            val clues = withContext(Dispatchers.Default) { works.chunked(BATCH).mapAsync { part -> part.map { it.id to clueOf(it.name, it.year) } }.flatten() }
            shelf.read { saveClues(clues) }
            any = true
        }
    }

    /** Listes lues par une version de Séance qui en retenait moins, comme la langue : une nouvelle tentative par ouverture. */
    private val retried = HashSet<Long>()
    private suspend fun refreshOutdated() {
        val source = shelf.read { sources() }.firstOrNull { it.outdated && retried.add(it.id) } ?: return
        playing.first { !it }
        // Un import relance la reconnaissance, qui passera à la source suivante.
        scope.launch {
            job?.join()
            runCatching { refresh(source.id, quiet = true) }.onFailure { resume() }
        }
    }

    suspend fun search(type: MediaType, query: String): List<Title> =
        toList(requireFetch()("/search/${type.id}", mapOf("query" to query, "language" to LANGUAGE, "include_adult" to false)).objects("results"), type).map { it.title }

    private fun requireFetch(): FetchJson = fetch ?: throw SeanceError(Failure.INVALID_KEY)

    /** Correction à la main ; `tmdbId` null : ce n'est ni un film ni une série connus. */
    suspend fun assign(workId: Long, tmdbId: Int?) {
        val type = shelf.read { workType(workId) } ?: throw SeanceError(Failure.NOT_FOUND)
        val title = tmdbId?.let { fetchTitle(requireFetch(), type, it) }
        shelf.read { saveMatches(listOf(workId to MatchResult(if (title != null) MatchStatus.MATCHED else MatchStatus.NONE, 1.0, title)), manual = true) }
        changes.trySend(Unit)
    }

    suspend fun versions(type: MediaType, id: Int): List<Version> = demand.versions(type, id)

    /** Langues entendues dans les fichiers ouverts. */
    private val heard = ConcurrentHashMap<String, Pair<List<String?>, Long>>()
    private fun recall(version: String): List<String?>? = heard[version]?.takeIf { System.currentTimeMillis() - it.second < HEARD_FOR }?.first

    /** Petites images rencontrées en ouvrant les fichiers. */
    private val small = ConcurrentHashMap.newKeySet<String>()
    /** Défauts d'image déjà signalés, sur la fiche ou au démarrage : une fois suffit. */
    private val told = ConcurrentHashMap.newKeySet<String>()
    /** Ce qu'en dit le fournisseur ; à défaut, ce qu'on a vu. */
    private fun seen(version: Version, inTheaters: Boolean = false): Picture? = judge(version, version.key in small, inTheaters)

    /** Défaut d'image de chaque version, pour la liste. */
    suspend fun pictures(type: MediaType, id: Int, versions: List<Version>): Map<String, Picture?> {
        val inTheaters = type == MediaType.MOVIE && orElse(null) { catalog?.details(type, id)?.inTheaters } == true
        return versions.associate { it.key to seen(it, inTheaters) }
    }

    /** Défaut d'image de la version que lancerait « Lire », pour le dire sur la fiche. */
    suspend fun picture(type: MediaType, id: Int, wanted: String?, audio: AudioChoice): Picture? {
        val film = if (type == MediaType.MOVIE) orElse(null) { catalog?.details(type, id) } else null
        val choice = choose(type, id, wanted, wishFor(audio, film?.originalLanguage), film?.inTheaters == true)
        return choice.pictures[choice.candidates.first().version]?.also { told += "${type.id}-$id-$it" }
    }

    /** Taille réelle de l'image, une fois le fichier ouvert. Rend ce qu'il faut signaler ; null si c'est déjà fait. */
    fun look(info: PlayInfo, width: Int, height: Int): Picture? {
        if (isLow(width, height)) small += info.version
        val found = info.picture ?: Picture.LOW.takeIf { info.version in small } ?: return null
        return found.takeIf { told.add("${info.target.type.id}-${info.target.id}-$it") && !(info.warned && info.picture == Picture.CAM) }
    }

    private class Chosen(/** Choisie à la main. */ val picked: String?, val candidates: List<Choice>, /** Langue annoncée par chacune. */ val announced: Map<String, String?>, val pictures: Map<String, Picture?>)

    /** Versions à essayer, dans l'ordre. Une version choisie à la main garde sa langue ; sinon, la langue préférée décide. */
    private suspend fun choose(type: MediaType, id: Int, wanted: String?, wish: Wish, inTheaters: Boolean = false): Chosen {
        val versions = demand.versions(type, id, wait = false).ifEmpty { versions(type, id) }
        val last = shelf.read { lastVersion(type, id) }
        val picked = wanted?.takeIf { key -> versions.any { it.key == key } } ?: last?.takeIf { it.second }?.first
        val candidates = if (picked != null) candidatesFor(versions, picked) else rankVersions(versions, wish, last?.first, uhd, { seen(it) }, ::recall)
        return Chosen(picked, candidates.ifEmpty { throw SeanceError(Failure.STREAM_MISSING) }, versions.associate { it.key to it.language }, versions.associate { it.key to seen(it, inTheaters) })
    }

    /** Langues trouvées en ouvrant un fichier. Vrai s'il vaut la peine de relancer, pour en trouver un meilleur. */
    fun listen(info: PlayInfo, languages: List<String?>, stop: Boolean): Boolean {
        heard[info.version] = languages to System.currentTimeMillis()
        if (info.wish == null || info.settled) return false
        // Une source en panne n'apprendra rien de plus.
        val others = rivals.filter { it.version != info.version && !health.tired(it) }.map { recall(it.version) }
        return worthLeaving(languages, info.wish, others, stop)
    }

    /** Versions qui pouvaient répondre à la dernière lecture. */
    private var rivals: List<Choice> = emptyList()

    suspend fun episodes(id: Int, wanted: String? = null, audio: AudioChoice = AudioChoice.FR): EpisodeList {
        val choice = choose(MediaType.TV, id, wanted, wishFor(audio, null))
        val chosen = choice.picked
        val candidates = choice.candidates
        // Une source en panne laisse répondre une autre : la liste des épisodes est la même.
        val (version, list) = firstWorking(if (chosen != null && wanted == chosen) candidates else health.order(candidates), { Room(0) }) { choice, last ->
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
     * Adresse à lire. Une source en panne ou pleine laisse sa place à une autre, dans la langue voulue si possible.
     * `stop` : ne plus chercher cette langue parmi les fichiers jamais ouverts.
     * `failed` : version qui vient de casser, et comment. `force` : lire même si l'abonnement semble complet.
     */
    suspend fun play(target: PlayTarget, wanted: String?, audio: AudioChoice, failed: Pair<String, Failure>? = null, force: Boolean = false, stop: Boolean = false): PlayInfo {
        released()
        val (type, id, season, episode) = target
        failed?.let { (version, failure) -> health.failed(version, failure) }
        val film = withTimeoutOrNull(ORIGINAL_PATIENCE) { orElse(null) { catalog?.details(type, id) } }
        val wish = wishFor(audio, film?.originalLanguage)
        val choice = choose(type, id, wanted, wish, type == MediaType.MOVIE && film?.inTheaters == true)
        val chosen = choice.picked
        val candidates = choice.candidates.let { list -> if (stop) list.sortedBy { recall(it.version) == null } else list }
        rivals = candidates
        val rooms = HashMap<Long, Room>()
        val (version, url) = firstWorking(
            // Une version choisie passe d'abord, sauf si elle vient de casser.
            if (chosen != null && wanted == chosen && failed == null) candidates else health.order(candidates.filter { it.version != failed?.first }.ifEmpty { candidates }),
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
        val own = version == chosen
        val settled = recall(version)?.let { lack(it, wish) > 0 } == true
        val implied = impliedBy(choice.announced[version], wish.original)
        val picture = choice.pictures[version]
        if (type == MediaType.MOVIE) return PlayInfo(target, version, url, start, title?.title ?: "", "", null, title?.backdrop, spares, own, wish.takeIf { chosen == null }, settled, implied, picture, version == wanted)
        val list = episodes(id, version, audio).episodes
        val at = list.indexOfFirst { it.season == season && it.episode == episode }
        return PlayInfo(target, version, url, start, title?.title ?: "", list.getOrNull(at)?.let { "${it.code} : ${it.title}" }.orEmpty(), if (at < 0) null else list.getOrNull(at + 1), title?.backdrop, spares, own, wish.takeIf { chosen == null }, settled, implied, picture, version == wanted)
    }

    /** Cherche les nouveaux épisodes des séries suivies. */
    suspend fun checkSeries() {
        for (id in shelf.read { followed() }) orElse(Unit) {
            val chosen = choose(MediaType.TV, id, null, wishFor(AudioChoice.FR, null)).candidates.first()
            val input = unseal(sealed(chosen.source))
            // Une liste M3U devrait être relue en entier pour chaque série.
            if (input is SourceInput.Xtream) {
                val list = streams.episodes(input, chosen.ref, chosen.version)
                shelf.read { saveEpisodes(id, list) }
            }
        }
    }

    suspend fun close() = withContext(dispatcher) { shelf.read { close() } }
}
