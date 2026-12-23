package tv.seance

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import tv.seance.core.Details
import tv.seance.core.Failure
import tv.seance.core.LibraryStatus
import tv.seance.core.MediaType
import tv.seance.core.Opinion
import tv.seance.core.Page
import tv.seance.core.PlayTarget
import tv.seance.core.Row
import tv.seance.core.SeanceError
import tv.seance.core.Sort
import tv.seance.core.SourceInput
import tv.seance.core.Taste
import tv.seance.core.Title
import tv.seance.core.UniverseCard
import tv.seance.core.UniverseHub
import tv.seance.core.composeHome
import tv.seance.core.composeMore
import tv.seance.core.composeType
import tv.seance.core.composeUniverses
import tv.seance.core.json
import tv.seance.core.today
import tv.seance.ui.Memory
import java.util.Collections

enum class Section(val label: String) {
    SEARCH("Recherche"), HOME("Accueil"), MOVIES("Films"), SERIES("Séries"), UNIVERSES("Univers"), SETTINGS("Réglages")
}

/** Écran posé par-dessus un autre ; Retour le retire. */
sealed class Layer {
    val memory = Memory()

    class Sheet(val title: Title) : Layer()
    class Universe(val card: UniverseCard) : Layer()
    class Sagas : Layer()
    class Grid(val type: MediaType, val genre: Int?, val name: String, val sort: Sort = Sort.POPULARITY) : Layer()
    class Play(val target: PlayTarget, val version: String?) : Layer()
    class Trailer(val key: String) : Layer()
    class Match(val workId: Long, val type: MediaType, val name: String) : Layer()
    class Review : Layer()
    class Connect(val source: Boolean) : Layer()
    class Home : Layer()
}

class Loader<T : Any>(private val app: SeanceApp, private val load: suspend () -> T) {
    var value by mutableStateOf<T?>(null)
    var error by mutableStateOf<Failure?>(null)
        private set
    private var job: Job? = null

    fun clear() {
        job?.cancel()
        value = null
        error = null
    }

    fun reload() {
        job?.cancel()
        job = app.scope.launch {
            try {
                value = withContext(Dispatchers.Default) { load() }
                error = null
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                android.util.Log.w("seance", "page", failure)
                error = (failure as? SeanceError)?.failure ?: Failure.UNKNOWN
            }
        }
    }
}

/** Une page composée : ses rangées, et pour l'accueil celles ajoutées en arrivant en bas. */
class Feed(page: Page, val home: Boolean = false) {
    var page by mutableStateOf(page)
    var more by mutableStateOf<List<Row>>(emptyList())
    var from: Int? = 0
    var loading = false
}

/** Ce que l'interface affiche ; survit à la fermeture de la fenêtre. */
class AppState(private val app: SeanceApp) {
    private val library get() = app.library
    private val shelf get() = library.shelf

    var section by mutableStateOf(Section.HOME)
    val memories = Section.entries.associateWith { Memory() }
    val layers = mutableStateListOf<Layer>()
    val top: Memory get() = layers.lastOrNull()?.memory ?: memories.getValue(section)
    /** Le menu de gauche a la main. */
    var menuOpen by mutableStateOf(false)
    var menu by mutableStateOf<Title?>(null)

    val home = Loader(app) { Feed(composeHome(app.catalog!!, shelf).also(::keep), home = true) }
    /** La page à l'écran : elle peut attendre avant de laisser la place à une plus récente. */
    var shown: Feed? = null
    val movies = Loader(app) { Feed(composeType(MediaType.MOVIE, app.catalog!!, shelf)) }
    val series = Loader(app) { Feed(composeType(MediaType.TV, app.catalog!!, shelf)) }
    val universes: Loader<UniverseHub> = Loader(app) { composeUniverses(shelf) }

    /** Message bref en bas de l'écran. */
    var notice by mutableStateOf<String?>(null)
        private set
    private var noticeJob: Job? = null

    fun push(layer: Layer) { layers.add(layer) }
    fun pop() { layers.removeLastOrNull() }

    fun say(text: String) {
        notice = text
        noticeJob?.cancel()
        noticeJob = app.scope.launch {
            delay(3000)
            notice = null
        }
    }

    private val cached = app.filesDir.resolve("accueil.json")
    private fun keep(page: Page) {
        runCatching { cached.writeText(json.encodeToString(Page.serializer(), page)) }
    }

    /** Dernier état des titres dont les pages tiennent compte. */
    private var composed = -1
    private var day = today()

    /** Les pages se recomposent quand vos titres ont changé, ou que le jour a changé. */
    suspend fun follow(status: LibraryStatus) {
        if (app.catalog == null || status.size.total == 0) return
        if (composed < 0 && home.value == null) {
            // L'accueil de la dernière fois s'affiche tout de suite ; le nouveau prend sa place une fois prêt.
            home.value = withContext(Dispatchers.IO) { runCatching { Feed(json.decodeFromString(Page.serializer(), cached.readText()), home = true) }.getOrNull() }
        }
        if (status.revision != composed || day != today()) {
            composed = status.revision
            day = today()
            reloadAll()
        }
    }

    fun reloadAll() = listOf(home, movies, series, universes).forEach { it.reload() }

    fun loadMore(feed: Feed) {
        val from = feed.from ?: return
        if (feed.loading) return
        feed.loading = true
        app.scope.launch {
            try {
                val rows = feed.page.rows + feed.more
                val found = withContext(Dispatchers.Default) {
                    composeMore(from, rows.map { it.id }.toSet(), rows.flatMap { r -> r.items.map { it.key } }.toSet(), app.catalog!!, shelf)
                }
                feed.more = feed.more + found.rows
                feed.from = found.next
            } catch (_: SeanceError) {
                feed.from = null
            } finally {
                feed.loading = false
            }
        }
    }

    /** Après une lecture ou un avis : seules quelques rangées changent, inutile de tout recomposer. */
    fun touch() {
        app.scope.launch {
            val opinions = shelf.read { opinions() }
            fun kept(rows: List<Row>) = rows.map { row -> row.copy(items = row.items.filter { it.key !in opinions.disliked }) }.filter { it.items.isNotEmpty() }
            fun kept(page: Page) = page.copy(headlines = page.headlines.filter { it.title.key !in opinions.disliked }, rows = kept(page.rows))
            val resume = shelf.read { resumeList() }
            val fresh = shelf.read { fresh() }
            val listed = opinions.listed.takeIf { it.isNotEmpty() }?.let { listOf(Row("listed", "Ma liste", it)) }.orEmpty()
            // La page affichée peut être celle d'avant, en attendant que la nouvelle prenne sa place.
            for (feed in setOfNotNull(home.value, movies.value, series.value, shown)) {
                val page = kept(feed.page)
                feed.page = page
                if (!feed.home) continue
                val rows = page.rows.filter { it.id != "listed" }
                feed.page = page.copy(resume = resume, fresh = fresh, rows = rows.take(1) + listed + rows.drop(1))
                feed.more = kept(feed.more)
            }
            home.value?.page?.let { page -> withContext(Dispatchers.IO) { keep(page) } }
            universes.reload()
        }
    }

    suspend fun opinionOf(title: Title): Opinion = shelf.read { opinionOf(title.type, title.id) }

    fun setOpinion(title: Title, opinion: Opinion, message: String) {
        app.scope.launch {
            shelf.read { setOpinion(title.type, title.id, opinion) }
            say(message)
            touch()
        }
    }

    fun hideFromResume(title: Title) {
        app.scope.launch {
            shelf.read { hideFromResume(title.type, title.id) }
            touch()
        }
    }

    /** Film : lance ou reprend. Série : l'épisode à suivre. */
    fun play(title: Title, version: String? = null) {
        if (title.type == MediaType.MOVIE) push(Layer.Play(PlayTarget(MediaType.MOVIE, title.id), version))
        else app.scope.launch {
            try {
                val list = library.episodes(title.id, version, app.settings.audio)
                val next = list.next ?: list.episodes.first()
                push(Layer.Play(PlayTarget(MediaType.TV, title.id, next.season, next.episode), version))
            } catch (error: SeanceError) {
                say(message(error))
            }
        }
    }

    fun import(name: String, input: SourceInput) = attempt {
        library.add(name, input)
        app.foyer.sourceAdded(input)
    }

    /** Sources à actualiser, demandées à la télécommande : une à la fois, bien des fournisseurs refusent deux connexions. */
    val asked = mutableStateListOf<Long>()
    /** Ce que la dernière demande a donné ; null : tout va bien. */
    val outcomes = mutableStateMapOf<Long, String?>()
    private val turn = Mutex()

    fun refresh(id: Long) {
        if (id in asked) return
        asked += id
        outcomes -= id
        app.scope.launch {
            try {
                turn.withLock { inTurn(id) }
                outcomes[id] = null
            } catch (error: SeanceError) {
                outcomes[id] = message(error)
                // Dans les réglages, la ligne de la source le dit déjà.
                if (section != Section.SETTINGS || layers.isNotEmpty()) say(message(error))
            } finally {
                asked -= id
            }
            delay(6000)
            if (id in outcomes && outcomes[id] == null) outcomes -= id
        }
    }

    private suspend fun inTurn(id: Long) {
        while (true) {
            library.playing.first { !it }
            try {
                return library.refresh(id)
            } catch (error: SeanceError) {
                // Une autre source est en cours de lecture : on attend la suite.
                if (error.failure != Failure.BUSY) throw error
                delay(700)
            }
        }
    }

    fun remove(id: Long) = attempt {
        library.inputs().firstOrNull { it.first == id }?.let { app.foyer.sourceRemoved(it.second) }
        library.remove(id)
        reloadAll()
        app.foyer.refresh()
    }

    /** Efface les films et les séries de cette télé, puis les redemande au foyer ou le quitte. */
    fun erase(leave: Boolean) = attempt {
        app.foyer.settle()
        try {
            library.eraseSources()
        } catch (error: SeanceError) {
            app.scope.launch { app.foyer.refresh() }
            throw error
        }
        layers.clear()
        section = Section.HOME
        cached.delete()
        composed = -1
        listOf(home, movies, series, universes).forEach { it.clear() }
        if (leave) app.foyer.signOut() else app.foyer.refresh(true)
    }

    fun attempt(action: suspend () -> Unit): Job = app.scope.launch {
        try {
            action()
        } catch (error: SeanceError) {
            say(message(error))
        }
    }

    private val sheets = Collections.synchronizedMap(object : LinkedHashMap<String, Details>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Details>) = size > 60
    })

    /** Fiche gardée en mémoire : l'accueil la demande à chaque titre survolé. */
    suspend fun details(title: Title): Details? = sheets[title.key] ?: try {
        app.catalog?.details(title.type, title.id)?.also { sheets[title.key] = it }
    } catch (_: SeanceError) {
        null
    }

    fun toggle(title: Title, opinion: Opinion, taste: Taste): Opinion = opinion.copy(taste = if (opinion.taste == taste) null else taste).also {
        setOpinion(title, it, when {
            it.taste == null -> "Avis retiré"
            taste == Taste.LIKE -> "Noté : l’accueil en tiendra compte"
            else -> "Ce titre ne sera plus proposé"
        })
    }

    fun toggleListed(title: Title, opinion: Opinion): Opinion = opinion.copy(listed = !opinion.listed).also {
        setOpinion(title, it, if (it.listed) "Ajouté à Ma liste" else "Retiré de Ma liste")
    }
}
