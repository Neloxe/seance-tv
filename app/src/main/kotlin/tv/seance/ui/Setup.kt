package tv.seance.ui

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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tv.seance.BuildConfig
import tv.seance.Layer
import tv.seance.Pairing
import tv.seance.Updates
import tv.seance.core.LibraryEntry
import tv.seance.core.MatchStatus
import tv.seance.core.MediaType
import tv.seance.core.SeanceError
import tv.seance.core.SourceInfo
import tv.seance.core.Title
import tv.seance.core.cleanName
import tv.seance.message

private fun qr(text: String): Bitmap {
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M))
    return Bitmap.createBitmap(IntArray(matrix.width * matrix.height) { if (matrix[it % matrix.width, it / matrix.width]) 0xFF0C1518.toInt() else 0xFFEDF1EA.toInt() }, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
}

/** Connexion : au téléphone par QR code, ou avec le clavier de la télé. */
@Composable
fun ConnectScreen(needsSource: Boolean, onDone: () -> Unit = {}) {
    val app = LocalApp.current
    var typing by remember { mutableStateOf(false) }
    var pairing by remember { mutableStateOf<Pairing?>(null) }
    val needsKey = remember { app.settings.tmdbKey == null }
    DisposableEffect(Unit) {
        val opened = Pairing(app, needsKey, onDone)
        pairing = opened
        onDispose { opened.close() }
    }
    if (typing) return CompositionLocalProvider(LocalMemory provides remember { Memory() }) { TypeForm(needsSource, needsKey, { typing = false }, onDone) }
    Row(Modifier.fillMaxSize().padding(horizontal = 96.dp), Arrangement.spacedBy(64.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Hall(64.dp)
            T(if (needsSource) "Connectez votre abonnement" else "Votre clé TMDB", Type.hero, Modifier.padding(top = 20.dp))
            T("Scannez ce code avec votre téléphone, relié au même Wi-Fi que la télé. Vous y taperez vos identifiants tranquillement ; ils vont droit à la télé et y restent, chiffrés.", modifier = Modifier.padding(top = 12.dp, bottom = 24.dp), color = Muted)
            Button("Écrire avec la télécommande", { typing = true }, initial = true)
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
private fun TypeForm(needsSource: Boolean, needsKey: Boolean, onBack: () -> Unit, onDone: () -> Unit) {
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
                        error = message(failure.failure)
                    } finally {
                        busy = false
                    }
                }
            }, Modifier.padding(top = 10.dp), primary = true)
        }
    }
}

@Composable
private fun Field(label: String, value: String?, type: KeyboardType = KeyboardType.Text, initial: Boolean = false, onChange: (String) -> Unit) {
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
private fun Group(heading: String, content: @Composable () -> Unit) = Column(Modifier.widthIn(max = 620.dp).padding(bottom = 22.dp)) {
    T(heading, Type.heading, Modifier.padding(start = 14.dp, bottom = 4.dp))
    content()
}

@Composable
fun SettingsScreen() {
    val app = LocalApp.current
    val state = app.state
    val status by app.library.status.collectAsState()
    val s = status ?: return Waiting()
    var asking by remember { mutableStateOf<SourceInfo?>(null) }
    // Prête, la mise à jour passe en tête : deux touches suffisent depuis le menu.
    val due = app.updates.step.let { it is Updates.Step.Ready || it is Updates.Step.Installing }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = Start - 14.dp, end = Edge, top = EdgeY, bottom = 60.dp)) {
            item { T("Réglages", Type.hero, Modifier.padding(start = 14.dp, bottom = 20.dp)) }
            if (due) item { Group("Mise à jour") { UpdateChoice(true) } }
            item {
                Group("Bibliothèque") {
                    s.sources.forEachIndexed { i, source ->
                        val count = listOfNotNull(if (source.movies > 0) plural(source.movies, "film") else null, if (source.series > 0) plural(source.series, "série") else null).joinToString(" et ")
                        Choice(source.name, { asking = source }, "$count, relu tous les jours", icon = Icon.LAYERS, initial = i == 0 && !due)
                    }
                    Choice("Ajouter une source", { state.push(Layer.Connect(true)) }, icon = Icon.PLUS)
                    val review = (s.counts[MatchStatus.REVIEW] ?: 0) + (s.counts[MatchStatus.NONE] ?: 0)
                    if (review > 0) Choice("Titres à vérifier", { state.push(Layer.Review()) }, "${plural(review, "titre")} dont la fiche reste à confirmer", icon = Icon.SEARCH)
                    val detail = s.activity?.let { progress(s) } ?: s.error?.let(::message) ?: "${plural(s.matched, "vidéo reconnue", "vidéos reconnues")} sur ${formatCount(s.total)}"
                    Choice(if (s.error != null) "Reprendre l’identification" else "Identification", { app.library.resume() }, detail, icon = Icon.UNIVERSES)
                }
            }
            item {
                Group("Lecture") {
                    Choice(if (app.settings.original) "Version originale sous-titrée" else "Version française", { app.settings.original = !app.settings.original }, "Langue choisie d’office. OK pour changer.", icon = Icon.SPEECH)
                    Choice("Bandes-annonces automatiques", { app.settings.trailers = !app.settings.trailers }, if (app.settings.trailers) "Elles démarrent quand vous vous arrêtez sur un titre" else "Seulement depuis la fiche", app.settings.trailers, Icon.TRAILER)
                }
            }
            item {
                Group("TMDB") { Choice("Changer la clé", { app.settings.tmdbKey = null; app.state.section = tv.seance.Section.HOME; app.library.use(null, null) }, "Affiches, résumés et bandes-annonces viennent de themoviedb.org. Séance n’est ni approuvée ni certifiée par TMDB.", icon = Icon.SETTINGS) }
                if (app.updates.enabled && !due) Group("Application") { UpdateChoice(false) }
                else T("Séance ${BuildConfig.VERSION_NAME}", Type.small, Modifier.padding(start = 14.dp), Muted)
            }
        }
        Aside(asking != null) {
            val source = asking ?: return@Aside
            val close = { asking = null }
            var sure by remember { mutableStateOf(false) }
            CompositionLocalProvider(LocalMemory provides remember(sure) { Memory() }) {
                SidePanel(if (sure) "Retirer ${source.name} ?" else source.name, close) {
                    if (!sure) {
                        Choice("Actualiser maintenant", { state.refresh(source.id); close() }, "Dernière lecture le ${java.text.SimpleDateFormat("d MMMM à HH:mm", java.util.Locale.FRENCH).format(source.importedAt)}", icon = Icon.RESTART, initial = true)
                        Choice("Retirer cette source", { sure = true }, icon = Icon.CLOSE)
                    } else {
                        T("Ses films et ses séries quittent la télé. Vos avis, vos reprises et vos corrections sont gardés.", modifier = Modifier.padding(bottom = 14.dp), color = Muted)
                        key(sure) { Choice("Garder", close, icon = Icon.CHECK, initial = true) }
                        Choice("Retirer", { state.remove(source.id); close() }, icon = Icon.CLOSE)
                    }
                }
            }
        }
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
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(Edge, EdgeY, Edge, 60.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
                            state.say(message(error.failure))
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
            state.say(message(error.failure))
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
            state.say(message(error.failure))
        }
    }
    Column(Modifier.fillMaxSize().padding(start = Edge, top = EdgeY, end = Edge)) {
        T("Quelle est la bonne fiche ?", Type.title)
        T(layer.name, color = Muted, lines = 1)
        Row(Modifier.padding(top = 14.dp, bottom = 16.dp), Arrangement.spacedBy(14.dp), Alignment.Bottom) {
            Box(Modifier.width(420.dp)) { Field("Rechercher sur TMDB", query) { query = it } }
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
