package tv.seance.ui

import androidx.compose.ui.graphics.Color
import tv.seance.core.Activity
import tv.seance.core.Failure
import tv.seance.core.noticeOf
import tv.seance.core.Trouble
import tv.seance.core.Notice
import tv.seance.core.Checkup
import androidx.compose.foundation.lazy.items
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn

import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tv.seance.BuildConfig
import tv.seance.Layer
import tv.seance.Pairing
import tv.seance.Updates
import tv.seance.core.AudioChoice
import tv.seance.core.Account
import tv.seance.core.AccountState
import tv.seance.core.HomeState
import tv.seance.core.HomeStatus
import tv.seance.core.LibraryEntry
import tv.seance.core.LibraryStatus
import tv.seance.core.MatchStatus
import tv.seance.core.MediaType
import tv.seance.core.SeanceError
import tv.seance.core.SourceInfo
import tv.seance.core.Title
import tv.seance.core.TitleCount
import tv.seance.core.cleanName
import tv.seance.message

fun qr(text: String): Bitmap {
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M))
    return Bitmap.createBitmap(IntArray(matrix.width * matrix.height) { if (matrix[it % matrix.width, it / matrix.width]) 0xFF0C1518.toInt() else 0xFFEDF1EA.toInt() }, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
}

/** La page servie au téléphone vit autant que l'écran. */
@Composable
fun rememberPairing(step: () -> Pairing.Step, choice: Boolean = false, onDone: () -> Unit): Pairing? {
    val app = LocalApp.current
    var pairing by remember { mutableStateOf<Pairing?>(null) }
    DisposableEffect(Unit) {
        val opened = Pairing(app, step, choice, onDone)
        pairing = opened
        onDispose { opened.close() }
    }
    return pairing
}

/** Ses propres sources : au téléphone par QR code, ou avec le clavier de la télé. */
@Composable
fun ConnectScreen(needsSource: Boolean, needsKey: Boolean, first: Boolean = false, shared: Pairing? = null, onDone: () -> Unit = {}) {
    val app = LocalApp.current
    var typing by remember { mutableStateOf(false) }
    val pairing = shared ?: rememberPairing({ Pairing.Step.Source(needsSource, needsKey) }, onDone = onDone)
    if (typing) return CompositionLocalProvider(LocalMemory provides remember { Memory() }) { TypeForm(needsSource, needsKey, { typing = false }, onDone) }
    Row(Modifier.fillMaxSize().padding(horizontal = 96.dp), Arrangement.spacedBy(64.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Hall(64.dp)
            T(if (needsSource) "Connectez votre abonnement" else "Votre clé TMDB", Type.hero, Modifier.padding(top = 20.dp))
            T(
                if (needsSource) "Scannez le code avec votre téléphone pour taper vos identifiants. Ils restent chiffrés sur la télé."
                else "Scannez le code avec votre téléphone pour coller votre clé, gratuite sur themoviedb.org.",
                modifier = Modifier.padding(top = 12.dp, bottom = 24.dp), color = Muted
            )
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(if (needsSource) "Les entrer ici" else "L’entrer ici", { typing = true }, initial = true)
                if (first && app.foyer.enabled) Button("Entrer avec mon e-mail", { app.door.alone = false })
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val url = pairing?.url
            if (url != null) {
                Image(remember(url) { qr(url).asImageBitmap() }, "Code à scanner", Modifier.size(260.dp).background(Ink, RoundedCornerShape(16.dp)).padding(8.dp), filterQuality = FilterQuality.None)
                T("ou ouvrez cette adresse", Type.small, Modifier.padding(top = 14.dp), Muted)
                T(url.removePrefix("http://"), Type.strong)
            } else if (pairing != null) T("La télé n’est reliée à aucun réseau.", Type.strong, Modifier.width(260.dp))
        }
    }
}

@Composable
fun TypeForm(needsSource: Boolean, needsKey: Boolean, onBack: () -> Unit, onDone: () -> Unit) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val values = remember { mutableStateMapOf<String, String>() }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(onBack = onBack)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 200.dp, end = 200.dp, top = EdgeY, bottom = 200.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { T(if (needsSource) "Votre abonnement" else "Votre clé TMDB", Type.title) }
        error?.let { item { T(it, Type.strong, color = Lamp) } }
        if (needsSource) {
            item { Field("Adresse du serveur", values["server"], KeyboardType.Uri, initial = true) { values["server"] = it } }
            item { Field("Nom d’utilisateur", values["username"]) { values["username"] = it } }
            item { Field("Mot de passe", values["password"], KeyboardType.Password) { values["password"] = it } }
            item { Field("Ou un lien M3U", values["m3u"], KeyboardType.Uri) { values["m3u"] = it } }
        }
        if (needsKey) item { Field("Clé TMDB, gratuite sur themoviedb.org", values["key"], initial = !needsSource) { values["key"] = it } }
        item {
            Button(if (busy) "Vérification…" else "Connecter", {
                if (!busy) scope.launch {
                    busy = true
                    try {
                        Pairing.connect(app, values.mapValues { it.value.trim() })
                        onDone()
                    } catch (failure: SeanceError) {
                        error = message(failure)
                    } finally {
                        busy = false
                    }
                }
            }, Modifier.padding(top = 10.dp), primary = true)
        }
    }
}

@Composable
fun Field(label: String, value: String?, type: KeyboardType = KeyboardType.Text, initial: Boolean = false, onChange: (String) -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val requester = remember { androidx.compose.ui.focus.FocusRequester() }
    if (initial) LaunchedEffect(Unit) {
        delay(100)
        runCatching { requester.requestFocus() }
    }
    Column {
        T(label, Type.small, Modifier.padding(bottom = 4.dp), Muted)
        BasicTextField(
            value ?: "", onChange, Modifier.fillMaxWidth().focusRequester(requester).onFocusChanged { focused = it.isFocused },
            textStyle = Type.body.copy(color = Ink), singleLine = true, cursorBrush = SolidColor(Lamp),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = type, imeAction = ImeAction.Next),
            keyboardActions = KeyboardActions(onNext = { focus.moveFocus(FocusDirection.Down) }),
            visualTransformation = if (type == KeyboardType.Password) PasswordVisualTransformation() else VisualTransformation.None
        ) { inner ->
            Box(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(10.dp)).border(if (focused) 3.dp else 1.dp, if (focused) Lamp else Line, RoundedCornerShape(10.dp)).padding(14.dp, 12.dp)) { inner() }
        }
    }
}

@Composable
fun Group(heading: String, content: @Composable () -> Unit) = Column(Modifier.widthIn(max = 620.dp).padding(bottom = 22.dp)) {
    T(heading, Type.heading, Modifier.padding(start = 14.dp, bottom = 4.dp))
    content()
}

private enum class Ask { SOURCE, ORIGINS, ERASE, AUDIO }

@Composable
fun SettingsScreen() {
    val app = LocalApp.current
    val state = app.state
    val status by app.library.status.collectAsState()
    val s = status ?: return Waiting()
    val home = app.foyer.status.collectAsState().value ?: HomeStatus()
    var asking by remember { mutableStateOf<Ask?>(null) }
    var chosen by remember { mutableStateOf<SourceInfo?>(null) }
    // Prête, la mise à jour passe en tête : deux touches suffisent depuis le menu.
    val due = app.updates.step.let { it is Updates.Step.Ready || it is Updates.Step.Installing }
    /** Le foyer s'occupe de tout : ni source, ni clé à montrer. */
    val member = home.state == HomeState.ON && !home.admin
    val toSolve = home.requests.isNotEmpty() || home.state == HomeState.EXPIRED || home.state == HomeState.ACCEPTED || s.error != null
    var images by remember { mutableStateOf<Long?>(null) }
    var base by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(s.sources, s.activity) {
        withContext(Dispatchers.IO) {
            images = imageCache(app)?.size
            val file = app.getDatabasePath("library.db")
            base = listOf("", "-wal").sumOf { file.resolveSibling(file.name + it).length() }
        }
    }
    // Un même film en deux versions ne compte qu'une fois, ici comme dans le total.
    var sizes by remember { mutableStateOf(emptyMap<Long, TitleCount>()) }
    LaunchedEffect(s.revision, s.sources.size) { sizes = app.library.shelf.read { s.sources.associate { it.id to size(listOf(it.id)) } } }
    var checkups by remember { mutableStateOf(emptyMap<Long, Checkup>()) }
    // Relu aussi après un échec : la source ne répond peut-être plus.
    LaunchedEffect(s.sources.map { it.id to it.importedAt }, state.outcomes.filterValues { it != null }) {
        // Sans connexion, on n'accuse pas les fournisseurs.
        if (!online(app)) return@LaunchedEffect
        s.sources.forEach { source -> launch { runCatching { app.library.checkup(source.id) }.getOrNull()?.let { checkups = checkups + (source.id to it) } } }
    }
    fun notice(source: SourceInfo) = noticeOf(source.importedAt, checkups[source.id])
    val open = { state.push(Layer.Home()) }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), rememberPageList(), contentPadding = PaddingValues(start = Start - 14.dp, end = Edge, top = EdgeY, bottom = 60.dp)) {
            item { T("Réglages", Type.hero, Modifier.padding(start = 14.dp, bottom = 20.dp)) }
            if (due) item { Group("Mise à jour") { UpdateChoice(true) } }
            if (toSolve) item {
                Group("À voir") {
                    if (home.requests.isNotEmpty()) Choice(plural(home.requests.size, "demande d’accès", "demandes d’accès"), open, home.requests.joinToString(", ") { it.email }, icon = Icon.PLUS, initial = !due)
                    if (home.state == HomeState.EXPIRED) Choice("Reconnecter la télé au foyer", open, "La connexion a expiré. Un code par e-mail suffit.", icon = Icon.RESTART, initial = !due)
                    if (home.state == HomeState.ACCEPTED) Choice("Entrer dans le foyer", open, "Votre adresse est acceptée", icon = Icon.CHECK, initial = !due)
                    s.error?.let { Choice("Réessayer", { app.library.resume() }, message(it), icon = Icon.RESTART, initial = !due) }
                }
            }
            if (app.foyer.enabled) item {
                Group("Mon foyer") {
                    val first = !due && !toSolve
                    if (home.state == HomeState.ON) Choice("Mon foyer", open, listOfNotNull(home.email, if (home.admin) plural(home.members.size, "personne") else null).joinToString(", "), icon = Icon.HOME, initial = first)
                    else Choice(if (home.state == HomeState.WAITING) "Demande en attente" else "Rejoindre un foyer", open, if (home.state == HomeState.WAITING) "L’administrateur doit accepter ${home.email}" else "Les mêmes films et séries sur tous vos appareils, sans rien régler", icon = Icon.HOME, initial = first)
                }
            }
            item {
                val (given, own) = s.sources.partition { member && it.id in home.managed }
                // Un membre voit d'abord des films et des séries ; le détail par source est derrière OK.
                Group(if (given.isNotEmpty()) "Films et séries" else "Sources") {
                    // Renouveler l'abonnement du foyer ne regarde pas un membre.
                    val down = given.any { source -> notice(source).let { it != null && it.trouble != Trouble.SOON } }
                    if (given.isNotEmpty()) Choice(formatSize(s.size), { asking = Ask.ORIGINS }, "Relus tous les jours. OK pour voir le détail.", icon = Icon.LAYERS, mark = if (down) Mark("Certains titres risquent de ne pas se lancer", false) else null)
                    own.forEachIndexed { i, source ->
                        val count = formatSize(sizes[source.id] ?: TitleCount(source.movies, source.series))
                        val sync = syncOf(source, s)
                        Choice(source.name, { chosen = source; asking = Ask.SOURCE }, "$count${if (source.id in home.managed) ", dans tout le foyer" else ""}\n${sync.line}", sync.done, icon = Icon.LAYERS, busy = sync.busy, initial = i == 0 && !due && !toSolve && !app.foyer.enabled,
                            mark = sync.mark ?: notice(source)?.let { Mark(describe(it, source, checkups[source.id]?.account), it.trouble == Trouble.SOON) })
                    }
                    // Une source du foyer absente d'ici explique des titres en moins.
                    if (home.admin) home.failed.filter { it.missing }.forEach { (name, failure, _, detail) ->
                        Choice(name, open, message(failure, detail), icon = Icon.LAYERS, mark = Mark("Pas encore reçue sur cette télé", false))
                    }
                    Choice("Ajouter une source", { state.push(Layer.Connect(true)) }, if (home.admin) "Tous les appareils du foyer la recevront" else if (home.state == HomeState.ON) "Pour cette télé seulement" else null, icon = Icon.PLUS)
                    val review = (s.counts[MatchStatus.REVIEW] ?: 0) + (s.counts[MatchStatus.NONE] ?: 0)
                    if (review > 0) Choice("Titres à vérifier", { state.push(Layer.Review()) }, "${plural(review, "titre")} dont l’affiche reste à confirmer", icon = Icon.SEARCH)
                    if (s.sources.size > 1 && given.isEmpty()) T("En tout, ${formatSize(s.size)}", Type.small, Modifier.padding(start = 14.dp, top = 6.dp), Muted)
                }
            }
            item {
                Group("Lecture") {
                    Choice("Langue du son", { asking = Ask.AUDIO }, app.settings.audio.let { if (it == AudioChoice.ORIGINAL) "${it.label}, sous-titrée en français" else it.label }, icon = Icon.SPEECH)
                    Choice("Enchaîner les épisodes", { app.settings.chain = !app.settings.chain }, if (app.settings.chain) "Le suivant démarre tout seul" else "Séance attend votre accord", app.settings.chain, Icon.NEXT)
                    Choice("Bandes-annonces automatiques", { app.settings.trailers = !app.settings.trailers }, if (app.settings.trailers) "Elles démarrent quand vous vous arrêtez sur un titre" else "Seulement depuis la fiche", app.settings.trailers, Icon.TRAILER)
                }
            }
            item {
                Group("Affiches et fiches") {
                    if (!member || home.sharedKey != true) Choice("Changer la clé TMDB", { state.push(Layer.Connect(false)) }, if (home.admin) "Le foyer recevra la nouvelle" else null, icon = Icon.SETTINGS)
                    T("Affiches, résumés et bandes-annonces viennent de themoviedb.org. Séance n’est ni approuvée ni certifiée par TMDB.", Type.small, Modifier.padding(start = 14.dp, top = 6.dp), Muted)
                }
            }
            item {
                Group("Données sur cette télé") {
                    Choice("Vider les images gardées", {
                        app.scope.launch {
                            withContext(Dispatchers.IO) {
                                imageCache(app)?.clear()
                                app.http.cache?.evictAll()
                            }
                            images = 0
                            state.say("Images effacées. Elles reviendront au fil de vos visites.")
                        }
                    }, images?.let(::formatSize), icon = Icon.ERASE)
                    if (s.sources.isNotEmpty()) Choice("Effacer les films et les séries", { asking = Ask.ERASE }, base?.let(::formatSize), icon = Icon.ERASE)
                }
                if (app.updates.enabled && !due) Group("Application") { UpdateChoice(false) }
                else T("Séance ${BuildConfig.VERSION_NAME}", Type.small, Modifier.padding(start = 14.dp), Muted)
            }
        }
        Aside(asking != null) {
            val close = { asking = null }
            if (asking == Ask.ERASE) ErasePanel(s, home, close)
            else if (asking == Ask.AUDIO) AudioPanel(close)
            else if (asking == Ask.ORIGINS) OriginsPanel(s, s.sources.filter { it.id in home.managed }, sizes, checkups, home, close)
            else chosen?.let { SourcePanel(s, s.sources.firstOrNull { now -> now.id == it.id } ?: it, sizes[it.id] ?: TitleCount(it.movies, it.series), home, close) }
        }
    }
}

private fun imageCache(app: tv.seance.SeanceApp) = coil3.SingletonImageLoader.get(app).diskCache

/** Où en est l'actualisation d'une source. */
private class Sync(val busy: Boolean, val done: Boolean, val line: String, val mark: Mark?)

@Composable
private fun syncOf(source: SourceInfo, s: LibraryStatus): Sync {
    val state = LocalApp.current.state
    val importing = s.activity == Activity.IMPORT
    val reading = importing && s.reading == source.id
    val failure = state.outcomes[source.id]
    val busy = reading || source.id in state.asked
    return Sync(busy, !busy && source.id in state.outcomes && failure == null, when {
        reading && s.imported > 0 -> "Actualisation : ${formatCount(s.imported)} titres lus"
        busy && importing && !reading -> "En attente, une autre source est en cours…"
        busy -> "Actualisation…"
        failure != null -> failure
        else -> "Mise à jour le ${formatMoment(source.importedAt)}"
    }, if (!busy && failure != null) Mark("Actualisation échouée", false) else null)
}

private fun describe(notice: Notice, source: SourceInfo, account: Account?): String = when (notice.trouble) {
    Trouble.SOON -> "Expire ${when (notice.days) { 0 -> "aujourd’hui"; 1 -> "demain"; else -> "dans ${notice.days} jours" }}"
    Trouble.DOWN -> "Ne répond pas"
    Trouble.EXPIRED -> "Expiré${account?.expires?.let { " depuis le ${formatDay(it)}" } ?: ""}"
    Trouble.REFUSED -> "Identifiants refusés"
    Trouble.LATE -> "Pas actualisée depuis le ${formatDay(source.importedAt)}"
}

private fun online(context: android.content.Context): Boolean =
    runCatching { context.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork != null }.getOrDefault(true)

@Composable
private fun AudioPanel(close: () -> Unit) = SidePanel("Langue du son", close) {
    val settings = LocalApp.current.settings
    LazyColumn(contentPadding = PaddingValues(bottom = 40.dp)) {
        item { T("Séance cherche d’abord cette langue. Si un film ne l’a pas, il démarre dans une autre et vous êtes prévenu.", Type.small, Modifier.padding(bottom = 12.dp), Muted) }
        items(AudioChoice.entries) { c ->
            Choice(c.label, { settings.audio = c; close() }, if (c == AudioChoice.ORIGINAL) "Sous-titrée en français" else null, c == settings.audio, initial = c == settings.audio)
        }
    }
}

/** D'où viennent les titres, pour un membre : il consulte et actualise, sans rien pouvoir retirer. */
@Composable
private fun OriginsPanel(s: LibraryStatus, sources: List<SourceInfo>, sizes: Map<Long, TitleCount>, checkups: Map<Long, Checkup>, home: HomeStatus, close: () -> Unit) {
    val app = LocalApp.current
    val state = app.state
    val scope = rememberCoroutineScope()
    var fetching by remember { mutableStateOf(false) }
    SidePanel("Films et séries", close) {
        LazyColumn(contentPadding = PaddingValues(bottom = 40.dp)) {
            itemsIndexed(sources, { _, it -> it.id }) { i, source ->
                val sync = syncOf(source, s)
                val account = checkups[source.id]?.account?.takeIf { it.state == AccountState.ACTIVE }
                val facts = listOfNotNull(
                    formatSize(sizes[source.id] ?: TitleCount(source.movies, source.series)),
                    account?.expires?.let { "Valable jusqu’au ${formatDay(it)}" },
                    account?.max?.let { max -> account.active?.let { "Lectures en cours : $it sur $max" } ?: "${plural(max, "lecture")} à la fois" },
                    sync.line
                )
                Choice(source.name, { state.refresh(source.id) }, facts.joinToString("\n"), sync.done, icon = Icon.LAYERS, initial = i == 0, lines = facts.size + 3, busy = sync.busy,
                    mark = sync.mark ?: noticeOf(source.importedAt, checkups[source.id])?.let { Mark(describe(it, source, checkups[source.id]?.account), it.trouble == Trouble.SOON) })
            }
            items(home.failed.filter { it.missing }) { (name, failure, _, detail) ->
                Choice(name, {
                    if (!fetching) scope.launch {
                        fetching = true
                        // Dans la portée de l'app : quitter ce volet n'interrompt pas la réception.
                        app.scope.launch { app.foyer.refresh(true) }.join()
                        // Un échec immédiat laisserait croire que rien ne s'est passé.
                        delay(800)
                        fetching = false
                    }
                }, if (fetching) "Nouvel essai…" else message(failure, detail), icon = Icon.LAYERS, lines = 4, busy = fetching, mark = Mark("Pas encore reçue sur cette télé", false))
            }
            item { T("OK sur une source pour l’actualiser.", Type.small, Modifier.padding(start = 14.dp, top = 10.dp), Muted) }
        }
    }
}

@Composable
private fun SourcePanel(s: LibraryStatus, source: SourceInfo, size: TitleCount, home: HomeStatus, close: () -> Unit) {
    val app = LocalApp.current
    val state = app.state
    var sure by remember { mutableStateOf(false) }
    var account by remember { mutableStateOf<String?>("Vérification de l’abonnement…") }
    val sync = syncOf(source, s)
    LaunchedEffect(source.id, source.importedAt, sync.mark != null) {
        account = try {
            app.library.checkup(source.id).let { if (it.down) "Le fournisseur ne répond pas." else it.account?.let(::describe) }
        } catch (error: SeanceError) {
            message(error)
        }
    }
    val given = source.id in home.managed
    CompositionLocalProvider(LocalMemory provides remember(sure) { Memory() }) {
        SidePanel(if (sure) "Retirer ${source.name} ?" else source.name, close) {
            if (!sure) {
                account?.let { T(it, modifier = Modifier.padding(bottom = 14.dp), color = Muted) }
                Choice("Actualiser maintenant", { state.refresh(source.id) }, "${formatSize(size)}\n${sync.line}", sync.done, Icon.RESTART, true, sync.mark, 5, sync.busy)
                if (given && !home.admin) T("Fournie par le foyer : seul son administrateur peut la retirer.", Type.small, Modifier.padding(start = 14.dp, top = 8.dp), Muted)
                else Choice("Retirer cette source", { sure = true }, icon = Icon.CLOSE)
            } else {
                T(if (given) "Elle quitte aussi le foyer et tous ses appareils. Vos avis, vos reprises et vos corrections sont gardés." else "Ses films et ses séries quittent la télé. Vos avis, vos reprises et vos corrections sont gardés.", modifier = Modifier.padding(bottom = 14.dp), color = Muted)
                key(sure) { Choice("Garder", close, icon = Icon.CHECK, initial = true) }
                Choice("Retirer", { state.remove(source.id); close() }, icon = Icon.CLOSE)
            }
        }
    }
}

private fun describe(account: Account): String = when (account.state) {
    AccountState.EXPIRED -> "Abonnement expiré${account.expires?.let { " le ${formatDay(it)}" } ?: ""}."
    AccountState.REFUSED -> "Le fournisseur refuse cet abonnement."
    AccountState.ACTIVE -> listOfNotNull(
        account.max?.let { "${plural(it, "lecture")} à la fois${account.active?.let { n -> ", $n en cours" } ?: ""}" },
        account.expires?.let { "valable jusqu’au ${formatDay(it)}" }
    ).joinToString(", ").ifEmpty { "Abonnement actif" }.replaceFirstChar { it.uppercase() } + "."
}

@Composable
private fun ErasePanel(s: LibraryStatus, home: HomeStatus, close: () -> Unit) {
    val state = LocalApp.current.state
    val joined = home.state == HomeState.ON || home.state == HomeState.EXPIRED
    val member = home.state == HomeState.ON && !home.admin
    val own = s.sources.filter { it.id !in home.managed }
    SidePanel("Effacer les films et les séries ?", close) {
        T(
            "Ils quittent cette télé${if (member) "" else ", avec les identifiants des sources"}. Vos reprises, Ma liste et vos avis sont gardés." +
                if (joined && own.isNotEmpty()) " ${own.joinToString(", ") { it.name }} ne vient pas du foyer : il faudra la ressaisir." else "",
            modifier = Modifier.padding(bottom = 14.dp), color = Muted
        )
        Choice("Garder", close, icon = Icon.CHECK, initial = true)
        if (joined) {
            if (home.state == HomeState.ON) Choice("Effacer et recevoir à nouveau", { close(); state.erase(false) }, "Le foyer renvoie tout aussitôt", icon = Icon.RESTART)
            Choice("Effacer et quitter le foyer", { close(); state.erase(true) }, icon = Icon.CLOSE)
        } else Choice("Effacer", { close(); state.erase(false) }, icon = Icon.ERASE)
    }
}

@Composable
private fun UpdateChoice(first: Boolean) {
    val updates = LocalApp.current.updates
    val step = updates.step
    // Une seule ligne dont le texte change : la télécommande y reste.
    Choice(
        when (step) {
            is Updates.Step.Ready -> "Passer à Séance ${step.release.name}"
            is Updates.Step.Installing -> "Installation de Séance ${step.release.name}…"
            else -> "Séance ${BuildConfig.VERSION_NAME}"
        },
        { if (step is Updates.Step.Ready) updates.install() else updates.check(asked = true) },
        when (step) {
            is Updates.Step.Ready -> step.release.notes.ifEmpty { "Vos réglages et vos reprises sont gardés" }
            is Updates.Step.Installing -> "Séance va se fermer. Rouvrez-la dans quelques secondes."
            is Updates.Step.Loading -> "Séance ${step.release.name} se télécharge : ${(step.share * 100).toInt()} %"
            Updates.Step.Checking -> "Recherche d’une nouvelle version…"
            Updates.Step.Unreachable -> "Impossible de vérifier. Regardez la connexion, puis OK pour réessayer."
            Updates.Step.UpToDate -> "À jour. OK pour chercher une nouvelle version."
        },
        icon = Icon.RESTART, initial = first
    )
}

/** Fiches plausibles à confirmer, et noms sans fiche. */
@Composable
fun ReviewScreen() {
    val app = LocalApp.current
    val state = app.state
    val active = LocalActive.current
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<LibraryEntry>?>(null) }
    LaunchedEffect(active) { if (active) entries = app.library.shelf.read { entries(MatchStatus.REVIEW, 200) + entries(MatchStatus.NONE, 200) } }
    val list = entries ?: return Waiting()
    if (list.isEmpty()) return Message(Scenes.nothing, "Tout est vérifié", "Aucun titre n’attend votre avis.", "Retour") { state.pop() }
    LazyColumn(Modifier.fillMaxSize(), rememberPageList(), contentPadding = PaddingValues(Edge, EdgeY, Edge, 60.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            T("Titres à vérifier", Type.title)
            T("À gauche, le nom donné par votre fournisseur ; à droite, la fiche proposée.", color = Muted)
        }
        itemsIndexed(list, { _, e -> e.workId }) { i, entry ->
            Row(Modifier.focusGroup().fillMaxWidth(), Arrangement.spacedBy(20.dp), Alignment.CenterVertically) {
                T(entry.sourceName, Type.strong, Modifier.weight(1f), lines = 2)
                Box(Modifier.size(48.dp, 72.dp).background(Panel, RoundedCornerShape(4.dp))) { Picture(entry.tmdb?.poster, Modifier.fillMaxSize()) }
                Column(Modifier.width(230.dp)) {
                    T(entry.tmdb?.title ?: "Aucune fiche trouvée", Type.strong, lines = 2)
                    entry.tmdb?.let { T(it.year, Type.small, color = Muted) }
                }
                if (entry.tmdb != null) Button("C’est lui", {
                    scope.launch {
                        try {
                            app.library.assign(entry.workId, entry.tmdb!!.id)
                            entries = entries?.filter { it.workId != entry.workId }
                        } catch (error: SeanceError) {
                            state.say(message(error))
                        }
                    }
                }, icon = Icon.CHECK, initial = i == 0)
                Button("Chercher", { state.push(Layer.Match(entry.workId, entry.type, entry.sourceName)) }, icon = Icon.SEARCH, initial = i == 0 && entry.tmdb == null)
            }
        }
    }
}

/** Associe à la main un nom du fournisseur à la bonne fiche. */
@Composable
fun MatchScreen(layer: Layer.Match) {
    val app = LocalApp.current
    val state = app.state
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf(cleanName(layer.name).firstOrNull()?.title ?: layer.name) }
    var found by remember { mutableStateOf<List<Title>?>(null) }
    LaunchedEffect(query) {
        delay(400)
        found = try {
            if (query.isBlank()) emptyList() else app.library.search(layer.type, query.trim())
        } catch (error: SeanceError) {
            state.say(message(error))
            emptyList()
        }
    }
    fun assign(id: Int?) = scope.launch {
        try {
            app.library.assign(layer.workId, id)
            state.pop()
            state.say(if (id == null) "Ce nom n’a plus de fiche" else "Fiche corrigée")
            state.touch()
        } catch (error: SeanceError) {
            state.say(message(error))
        }
    }
    Column(Modifier.fillMaxSize().padding(start = Edge, top = EdgeY, end = Edge)) {
        T("Quelle est la bonne fiche ?", Type.title)
        T(layer.name, color = Muted, lines = 1)
        Row(Modifier.padding(top = 14.dp, bottom = 16.dp), Arrangement.spacedBy(14.dp), Alignment.Bottom) {
            Box(Modifier.width(420.dp)) { Field("Titre à chercher", query) { query = it } }
            Button(if (layer.type == MediaType.MOVIE) "Ce n’est pas un film" else "Ce n’est pas une série", { assign(null) })
        }
        val titles = found
        if (titles == null) Waiting()
        else if (titles.isEmpty()) T("Rien à ce nom. Essayez le titre original.", color = Muted)
        else androidx.compose.foundation.lazy.LazyRow(contentPadding = PaddingValues(6.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            itemsIndexed(titles, { _, t -> t.key }) { i, title ->
                Column(Modifier.width(130.dp)) {
                    Tile({ assign(title.id) }, Modifier.size(130.dp, 195.dp), "${title.title}, ${title.year}", initial = i == 0) {
                        Box(Modifier.fillMaxSize().background(Panel))
                        Picture(title.poster, Modifier.fillMaxSize())
                    }
                    T(title.title, Type.strong, Modifier.padding(top = 10.dp), lines = 2)
                    T(title.year, Type.small, color = Muted)
                }
            }
        }
    }
}
